/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.classfile;

import org.junit.jupiter.api.Test;

import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestTailContinuationSplitting
{
    private static final CompilationPolicy SPLITTING_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .hardMethodCodeLimit(1_000)
            .build();
    private static final int ROUNDS = 40;

    @Test
    void testLoopsAndEarlyReturnsMoveIntoContinuations()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter limit = arg("limit", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, limit).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, total, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(total.greaterThan(limit))
                    .then(block(constantInt(-round).ret()))
                    .build());
        }
        evaluate.body().ret(total);

        // every chunk can return early, so the chain is still needed
        assertThat(helpers(definition.build(), SPLITTING_POLICY, "$tail$")).isPositive();
        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            for (int value : new int[] {0, 50, 1_000, 100_000}) {
                assertThat(generated.getMethod("evaluate", int[].class, int.class).invoke(null, new int[] {1, 2, 3}, value))
                        .isEqualTo(expectedLoopResult(new int[] {1, 2, 3}, value));
            }
        }
    }

    @Test
    void testVoidInstanceMethodWithTryCatchMovesIntoContinuations()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition step = definition.field("step", int.class).access(PRIVATE).build();
        Parameter state = arg("state", int[].class);
        MethodDefinition update = definition.method("update", void.class, state).access(PUBLIC);
        for (int round = 0; round < ROUNDS; round++) {
            BytecodeExpression next = state.getElement(constantInt(0)).add(update.thisVariable().getField(step)).add(constantInt(round));
            update.body().append(TryCatch.builder()
                    .tryBlock(block(
                            state.setElement(0, next),
                            IfStatement.builder()
                                    .condition(state.getElement(constantInt(0)).greaterThan(constantInt(100)))
                                    .then(block(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject()))
                                    .build()))
                    .catching(IllegalStateException.class, "failure", (body, _) ->
                            body.append(state.setElement(1, state.getElement(constantInt(1)).add(constantInt(1)))))
                    .build());
        }
        update.body().ret();
        assertThat(helpers(definition.build(), SPLITTING_POLICY, "$tail$")).isLessThan(helpers(definition.build(), SPLITTING_POLICY, "$segment$"));

        int[] expected = new int[2];
        for (int round = 0; round < ROUNDS; round++) {
            expected[0] += round;
            if (expected[0] > 100) {
                expected[1]++;
            }
        }
        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            int[] actual = new int[2];
            generated.getMethod("update", int[].class).invoke(generated.getConstructor().newInstance(), (Object) actual);
            assertThat(actual).containsExactly(expected);
        }
    }

    @Test
    void testContinuationChainWithLoopsCanBeSharded()
            throws ReflectiveOperationException
    {
        int rounds = 150;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < rounds; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total);

        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(10)
                .hardMethodCodeLimit(1_000)
                .build();
        ClassModel model = definition.build();
        // a tiny policy fits two calls per caller, so nesting halves instead of tracking every chunk
        assertThat(helpers(model, policy, "$tail$")).isLessThan(helpers(model, policy, "$segment$"));
        for (CompilationTarget target : List.of(
                StandardClassDefiner.builder(TestTailContinuationSplitting.class.getClassLoader()).build().compilationTarget(),
                HiddenClassDefiner.builder(MethodHandles.lookup()).build().compilationTarget())) {
            assertThat(ClassCompiler.forTarget(target).policy(policy).compileUnit(model).report().classes()).hasSizeGreaterThan(1);
        }
        // 150 rounds of 6 + 3 * round
        int expected = 150 * 6 + 3 * (149 * 150 / 2);
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testOrdinaryPolicyCallsChunksSequentially()
            throws ReflectiveOperationException
    {
        int rounds = 400;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < rounds; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total);

        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(1_000).build();
        ClassModel model = definition.build();
        assertThat(helpers(model, policy, "$segment$")).isGreaterThan(1);
        // only the chunk holding the final return uses the tail form
        assertThat(helpers(model, policy, "$tail$")).isEqualTo(1);
        int expected = rounds * 6 + 3 * ((rounds - 1) * rounds / 2);
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testFinalChunkEndingInThrowIsNotCalledSequentially()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        evaluate.body().append(IfStatement.builder()
                .condition(values.length().equal(constantInt(0)))
                .then(block(constantInt(-1).ret()))
                .build());
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        // the last chunk cannot complete normally, so it must not become a plain call
        evaluate.body().throwObject(BytecodeExpressions.newInstance(
                IllegalStateException.class,
                BytecodeExpressions.invokeStatic(Integer.class, "toString", String.class, total)));

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            Method method = generated.getMethod("evaluate", int[].class);
            assertThat(method.invoke(null, (Object) new int[0])).isEqualTo(-1);
            assertThatThrownBy(() -> method.invoke(null, (Object) new int[] {1, 2, 3}))
                    .cause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(String.valueOf(expectedLoopResult(new int[] {1, 2, 3}, Integer.MAX_VALUE)));
        }
    }

    @Test
    void testMoreChunksThanNestingBoundSplitWhenCalledSequentially()
            throws ReflectiveOperationException
    {
        int rounds = 600;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < rounds; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total);

        ClassModel model = definition.build();
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(100).build();
        // more chunks than the nesting bound, but only the tail helpers nest
        assertThat(helpers(model, policy, "$segment$") + helpers(model, policy, "$tail$")).isGreaterThan(256);
        assertThat(helpers(model, policy, "$tail$")).isPositive().isLessThanOrEqualTo(256);
        int expected = rounds * 6 + 3 * ((rounds - 1) * rounds / 2);
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testNestingBeyondBoundLeavesMethodUnsplit()
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter limit = arg("limit", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, limit).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        // every chunk can return early, so every chunk nests
        for (int round = 0; round < 300; round++) {
            evaluate.body().append(sumLoop(values, total, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(total.greaterThan(limit))
                    .then(block(constantInt(-round).ret()))
                    .build());
        }
        evaluate.body().ret(total);

        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(10).build();
        assertThat(StatementPlanner.plan(definition.build(), policy, Set.of(), false).generatedMethods())
                .noneMatch(name -> name.contains("$tail$") || name.contains("$segment$"));
    }

    @Test
    void testCutsWhereCarriedVariableMayBeUnassignedAreSkipped()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        // Unassigned at every cut between these loops; the planner cannot prove the loops write it
        // first, so it must not pass it to a continuation.
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int round = 0; round < ROUNDS; round++) {
            CodeBlock.Builder initializer = blockBuilder();
            Variable index = initializer.declare("index", constantInt(0));
            evaluate.body().append(ForLoop.builder()
                    .initialize(initializer.build())
                    .condition(index.lessThan(values.length()))
                    .update(block(index.increment()))
                    .body(block(
                            scratch.set(values.getElement(index)),
                            total.set(total.add(scratch).add(constantInt(round)))))
                    .build());
        }
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total);

        int expected = 2 * expectedLoopResult(new int[] {1, 2, 3}, Integer.MAX_VALUE);
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(100).build();
        // the later loops are still cut, but no helper is handed the possibly unassigned local
        assertThat(helpers(definition.build(), policy, "$")).isPositive();
        assertThat(StatementPlanner.plan(definition.build(), policy, Set.of(), false).model().methods().stream()
                .filter(method -> method.name().contains("$"))
                .flatMap(method -> method.parameters().stream()))
                .noneMatch(parameter -> parameter.name().equals("scratch"));
        for (Class<?> generated : defineNominalAndHidden(definition.build(), policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testMethodWithJumpsIsNotCut()
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter flag = arg("flag", boolean.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, flag).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        CodeLabel done = evaluate.body().label("done");
        evaluate.body().append(IfStatement.builder()
                .condition(flag)
                .then(blockBuilder().jump(done).build())
                .build());
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().mark(done);
        evaluate.body().ret(total);

        assertThat(StatementPlanner.plan(definition.build(), SPLITTING_POLICY, Set.of(), false).generatedMethods())
                .noneMatch(name -> name.contains("$tail$") || name.contains("$segment$"));
    }

    @Test
    void testChunkDeclaringLaterUsedVariableIsCalledSequentially()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        ArrayList<Variable> partials = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            Variable partial = evaluate.body().declare("partial" + round, constantInt(0));
            evaluate.body().append(sumLoop(values, partial, round));
            partials.add(partial);
        }
        BytecodeExpression sum = constantInt(0);
        for (Variable partial : partials) {
            sum = sum.add(partial);
        }
        evaluate.body().ret(sum);

        ClassModel model = definition.build();
        assertThat(StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false).generatedMethods())
                .anyMatch(name -> name.contains("$segment$"));
        int expected = expectedLoopResult(new int[] {1, 2, 3}, Integer.MAX_VALUE);
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(100).build();
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testSegmentOutputWrittenInSwitchIsReturnedToCaller()
            throws ReflectiveOperationException
    {
        for (int key : new int[] {1, 2}) {
            assertSegmentOutput(key, (out, _, keyParameter) -> SwitchStatement.builder()
                    .expression(keyParameter)
                    .caseValue(1, block(out.set(out.add(constantInt(11)))))
                    .defaultCase(block(out.set(out.add(constantInt(13)))))
                    .build(), 5 + (key == 1 ? 11 : 13));
        }
    }

    @Test
    void testSegmentOutputWrittenInWhileLoopIsReturnedToCaller()
            throws ReflectiveOperationException
    {
        assertSegmentOutput(0, (out, counter, _) -> WhileLoop.builder()
                .condition(counter.lessThan(constantInt(3)))
                .body(block(out.set(out.add(constantInt(1))), counter.increment()))
                .build(), 5 + 3);
    }

    @Test
    void testSegmentOutputWrittenInDoWhileLoopIsReturnedToCaller()
            throws ReflectiveOperationException
    {
        assertSegmentOutput(0, (out, counter, _) -> DoWhileLoop.builder()
                .body(block(out.set(out.add(constantInt(2))), counter.increment()))
                .condition(counter.lessThan(constantInt(3)))
                .build(), 5 + 6);
    }

    @Test
    void testSegmentOutputWrittenInCatchIsReturnedToCaller()
            throws ReflectiveOperationException
    {
        assertSegmentOutput(0, (out, _, _) -> TryCatch.builder()
                .tryBlock(block(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject()))
                .catching(IllegalStateException.class, "failure", (body, _) -> body.append(out.set(out.add(constantInt(5)))))
                .build(), 5 + 5);
    }

    @Test
    void testSegmentOutputWrittenInFinallyIsReturnedToCaller()
            throws ReflectiveOperationException
    {
        assertSegmentOutput(0, (out, counter, _) -> TryCatch.builder()
                .tryBlock(block(counter.increment()))
                .finallyBlock(block(out.set(out.add(constantInt(7)))))
                .build(), 5 + 7);
    }

    @Test
    void testBreakThroughSwitchKeepsOutputWrittenBeforeLoop()
            throws ReflectiveOperationException
    {
        // with key 1 the break leaves the loop before it overwrites out
        for (int key : new int[] {1, 2}) {
            assertSegmentOutput(key, (out, _, keyParameter) -> {
                DoWhileLoop.Builder loop = DoWhileLoop.builder();
                return loop
                        .body(block(
                                SwitchStatement.builder()
                                        .expression(keyParameter)
                                        .caseValue(1, block(loop.breakLoop()))
                                        .build(),
                                out.set(constantInt(1))))
                        .condition(BytecodeExpressions.constantFalse())
                        .build();
            }, key == 1 ? 5 : 1);
        }
    }

    @Test
    void testStatementsAfterReturnAreKeptWithTheReturn()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total);
        // dead code: a chunk made only of this could not complete the method
        CodeBlock.Builder dead = blockBuilder();
        for (int index = 0; index < 80; index++) {
            dead.append(total.set(total.add(constantInt(index))));
        }
        evaluate.body().append(dead.build());

        int expected = expectedLoopResult(new int[] {1, 2, 3}, Integer.MAX_VALUE);
        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testTinyFinalChunkStaysWithThePreviousOne()
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        // each loop alone is larger than a region, so the return would start a chunk of its own
        for (int round = 0; round < 3; round++) {
            CodeBlock.Builder initializer = blockBuilder();
            Variable index = initializer.declare("index", constantInt(0));
            CodeBlock.Builder body = blockBuilder();
            for (int step = 0; step < 60; step++) {
                body.append(total.set(total.add(values.getElement(index)).add(constantInt(step))));
            }
            evaluate.body().append(ForLoop.builder()
                    .initialize(initializer.build())
                    .condition(index.lessThan(values.length()))
                    .update(block(index.increment()))
                    .body(body.build())
                    .build());
        }
        evaluate.body().ret(total);

        ClassCompiler compiler = ClassCompiler.forTarget(HiddenClassDefiner.builder(MethodHandles.lookup()).build().compilationTarget())
                .policy(CompilationPolicy.builder().targetMethodCodeLimit(100).build());
        // a helper holding only `return total` would be a few bytes
        assertThat(compiler.compileUnit(definition.build()).report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$")))
                .isNotEmpty()
                .allSatisfy(method -> assertThat(method.codeBytes()).isGreaterThan(20));
    }

    @Test
    void testSharedUninitializedLocalDoesNotBlockLongMethods()
            throws ReflectiveOperationException
    {
        int statements = 2_000;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int index = 0; index < statements; index++) {
            evaluate.body().append(block(scratch.set(values.getElement(constantInt(index % 3))), total.set(total.add(scratch))));
        }
        evaluate.body().ret(total);

        // every statement writes scratch before reading it, so cuts between them are possible
        assertThat(helpers(definition.build(), SPLITTING_POLICY, "$segment$")).isPositive();
        int expected = 0;
        for (int index = 0; index < statements; index++) {
            expected += index % 3 + 1;
        }
        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3})).isEqualTo(expected);
        }
    }

    @Test
    void testDeepChainIsRejectedOnSmallStack()
            throws InterruptedException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter limit = arg("limit", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, limit).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < 5_000; round++) {
            evaluate.body().append(sumLoop(values, total, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(total.greaterThan(limit))
                    .then(block(constantInt(-round).ret()))
                    .build());
        }
        evaluate.body().ret(total);

        ClassModel model = definition.build();
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(10).build();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                assertThat(StatementPlanner.plan(model, policy, Set.of(), false).generatedMethods())
                        .noneMatch(name -> name.contains("$tail$"));
            }
            catch (Throwable e) {
                failure.set(e);
            }
        }, "small-stack-planner", 256 * 1024);
        thread.start();
        thread.join();
        assertThat(failure.get()).isNull();
    }

    // Exceeds a single 64-bit live-set word (90 accumulators plus shared and scratch) and forces both
    // segment helpers (first loop updating only `shared`) and tail helpers (periodic never-taken early
    // returns in the second loop).
    @Test
    void testSplittingPreservesMoreThan64LiveLocals()
            throws ReflectiveOperationException
    {
        int variableCount = 90;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        ArrayList<Variable> accumulators = new ArrayList<>(variableCount);
        for (int index = 0; index < variableCount; index++) {
            accumulators.add(evaluate.body().declare("acc" + index, constantInt(index)));
        }
        Variable shared = evaluate.body().declare("shared", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int index = 0; index < variableCount; index++) {
            evaluate.body().append(block(
                    scratch.set(values.getElement(constantInt(index % 3)).add(constantInt(index))),
                    shared.set(shared.add(scratch))));
        }
        for (int index = 0; index < variableCount; index++) {
            Variable acc = accumulators.get(index);
            evaluate.body().append(block(
                    scratch.set(values.getElement(constantInt(index % 3)).add(constantInt(index))),
                    acc.set(acc.add(scratch))));
            if (index % 25 == 24) {
                evaluate.body().append(IfStatement.builder()
                        .condition(acc.lessThan(constantInt(-1)))
                        .then(block(constantInt(-1).ret()))
                        .build());
            }
        }
        BytecodeExpression sum = shared;
        for (Variable acc : accumulators) {
            sum = sum.add(acc);
        }
        evaluate.body().ret(sum);

        ClassModel model = definition.build();
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(100).build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, policy, Set.of(), false);
        assertThat(helperCount(planned, "$segment$")).isPositive();
        assertThat(helperCount(planned, "$tail$")).isPositive();
        assertNoHelperParameter(planned, "scratch");

        int[] input = {1, 2, 3};
        int expected = 0;
        for (int index = 0; index < variableCount; index++) {
            expected += input[index % 3] + index;
            expected += index + input[index % 3] + index;
        }
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) input)).isEqualTo(expected);
        }
    }

    // Both branches of each if/else write `scratch` before the following statement reads it, so cuts
    // between iterations are safe and `scratch` is redeclared inside helpers instead of passed in.
    @Test
    void testIfElseDefiniteWriteAllowsCutForUninitializedLocal()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter flag = arg("flag", boolean.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, flag).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(IfStatement.builder()
                    .condition(flag)
                    .then(block(scratch.set(values.getElement(constantInt(round % 3)).add(constantInt(round)))))
                    .otherwise(block(scratch.set(values.getElement(constantInt(round % 3)).add(constantInt(round * 2)))))
                    .build());
            evaluate.body().append(total.set(total.add(scratch)));
        }
        evaluate.body().ret(total);

        ClassModel model = definition.build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false);
        assertThat(helperCount(planned, "$segment$")).isPositive();
        assertNoHelperParameter(planned, "scratch");

        int[] input = {1, 2, 3};
        int expectedTrue = 0;
        int expectedFalse = 0;
        for (int round = 0; round < ROUNDS; round++) {
            expectedTrue += input[round % 3] + round;
            expectedFalse += input[round % 3] + round * 2;
        }
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            Method method = generated.getMethod("evaluate", int[].class, boolean.class);
            assertThat(method.invoke(null, input, true)).isEqualTo(expectedTrue);
            assertThat(method.invoke(null, input, false)).isEqualTo(expectedFalse);
        }
    }

    // Declares parameters out of order (`third, first, second`) and mixes segment and tail chunks so
    // helper parameter lists must follow each chunk's first-encounter order rather than declaration order.
    @Test
    void testParameterOrderMatchesFirstEncounterInSegmentsAndTails()
            throws ReflectiveOperationException
    {
        int rounds = 12;
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter third = arg("third", int[].class);
        Parameter first = arg("first", int.class);
        Parameter second = arg("second", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, third, first, second).access(PUBLIC, STATIC);
        Variable alpha = evaluate.body().declare("alpha", constantInt(1));
        Variable beta = evaluate.body().declare("beta", constantInt(2));
        for (int round = 0; round < rounds; round++) {
            evaluate.body().append(sumLoop(third, alpha, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(second.greaterThan(first))
                    .then(block(alpha.set(alpha.add(second).add(first).add(beta))))
                    .build());
        }
        for (int round = 0; round < rounds; round++) {
            evaluate.body().append(sumLoop(third, alpha, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(alpha.greaterThan(constantInt(1_000_000)))
                    .then(block(beta.add(first).add(second).ret()))
                    .build());
        }
        evaluate.body().ret(alpha.add(beta));

        ClassModel model = definition.build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false);
        List<MethodDefinition.Model> segments = planned.model().methods().stream()
                .filter(method -> method.name().contains("$segment$"))
                .toList();
        List<MethodDefinition.Model> tails = planned.model().methods().stream()
                .filter(method -> method.name().contains("$tail$"))
                .toList();
        assertThat(segments).isNotEmpty();
        assertThat(tails).isNotEmpty();
        // Verify every helper's full parameter order against its body by stripping leading state-copy
        // declarations (`alphaState = alpha`) and mapping uses of each state local back to its parameter.
        for (MethodDefinition.Model helper : planned.model().methods()) {
            if (!helper.name().contains("$segment$") && !helper.name().contains("$tail$")) {
                continue;
            }
            IdentityHashMap<LocalValue, Parameter> stateToParameter = new IdentityHashMap<>();
            List<Statement> bodyStatements = helper.body().statements();
            int bodyStart = 0;
            while (bodyStart < bodyStatements.size() &&
                    bodyStatements.get(bodyStart) instanceof Statements.InitializedDeclaration declaration &&
                    declaration.initializer() instanceof Parameter parameter) {
                stateToParameter.put(declaration.variable(), parameter);
                bodyStart++;
            }
            LinkedHashSet<Parameter> expectedOrder = new LinkedHashSet<>();
            List<Statement> chunkStatements = bodyStatements.subList(bodyStart, bodyStatements.size()).stream()
                    .flatMap(statement -> statement instanceof CodeBlock block ? block.statements().stream() : Stream.of(statement))
                    .toList();
            for (Statement statement : chunkStatements) {
                List<LocalValue> locals;
                if (statement instanceof Statements.Expression expression &&
                        expression.expression() instanceof CoreExpression core &&
                        core.node() instanceof ExpressionNode.SetVariable setVariable &&
                        setVariable.value() instanceof CoreExpression rhs &&
                        rhs.node() instanceof ExpressionNode.Invoke) {
                    ArrayList<LocalValue> ordered = new ArrayList<>(ExpressionPlanner.locals(setVariable.value()));
                    ordered.add(setVariable.variable());
                    locals = ordered;
                }
                else {
                    locals = ExpressionPlanner.locals(statement);
                }
                for (LocalValue local : locals) {
                    if (local instanceof Parameter parameter) {
                        expectedOrder.add(parameter);
                    }
                    else if (stateToParameter.containsKey(local)) {
                        expectedOrder.add(stateToParameter.get(local));
                    }
                }
            }
            assertThat(helper.parameters()).containsExactlyElementsOf(expectedOrder);
        }
        assertThat(segments.getFirst().parameters())
                .extracting(Parameter::name)
                .containsExactly("second", "first", "alpha", "beta", "third");
        assertThat(tails.getFirst().parameters())
                .extracting(Parameter::name)
                .containsExactly("alpha", "beta", "first", "second");

        int expected = 1;
        for (int round = 0; round < rounds; round++) {
            expected += 6 + 3 * round;
            expected += 5 + 3 + 2;
        }
        for (int round = 0; round < rounds; round++) {
            expected += 6 + 3 * round;
        }
        expected += 2;
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class, int.class, int.class)
                    .invoke(null, new int[] {1, 2, 3}, 3, 5))
                    .isEqualTo(expected);
        }
    }

    // Reassigning `this` inside a split chunk must be tracked as a write on both targets: nominal
    // classes carry the new receiver back as a segment output and hidden classes keep it in a tail helper.
    @Test
    void testReassigningReceiverTracksWriteOnNominalAndHiddenTargets()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC);
        Variable original = evaluate.body().declare("original", evaluate.thisVariable().cast(Object.class));
        Variable total = evaluate.body().declare("total", constantInt(0));
        for (int round = 0; round < 3; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        CodeBlock.Builder reassign = blockBuilder();
        Variable index = reassign.declare("index", constantInt(0));
        evaluate.body().append(ForLoop.builder()
                .initialize(reassign.build())
                .condition(index.lessThan(values.length()))
                .update(block(index.increment()))
                .body(block(evaluate.thisVariable().set(BytecodeExpressions.newInstance(definition.type(), MethodTypeDesc.of(CD_void)))))
                .build());
        for (int round = 3; round < 6; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(BytecodeExpressions.inlineIf(
                evaluate.thisVariable().cast(Object.class).notEqual(original),
                total.add(constantInt(1_000)),
                total));

        ClassModel model = definition.build();
        StatementPlanner.Result nominalPlanned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false);
        assertThat(nominalPlanned.model().methods())
                .anyMatch(method -> method.name().contains("$segment$") && method.returnType().equals(definition.type()));

        int expected = 1_000;
        for (int round = 0; round < 6; round++) {
            expected += 6 + 3 * round;
        }
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            Object instance = generated.getConstructor().newInstance();
            assertThat(generated.getMethod("evaluate", int[].class).invoke(instance, (Object) new int[] {1, 2, 3}))
                    .isEqualTo(expected);
        }
    }

    // Capturing parameters `x` and `x2` alongside a top-level local `x` must pick the next unused
    // suffix (`x3`) instead of colliding with `x2`.
    @Test
    void testDuplicateCapturedParameterNamesAvoidSuffixCollision()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter x2 = arg("x2", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, x, x2).access(PUBLIC, STATIC);
        Variable localX = evaluate.body().declare("x", x.add(x2));
        for (int round = 0; round < 3; round++) {
            DoWhileLoop.Builder loop = DoWhileLoop.builder();
            evaluate.body().append(loop
                    .body(block(
                            localX.set(localX.add(x2).add(x)),
                            IfStatement.builder()
                                    .condition(localX.greaterThan(constantInt(1_000)))
                                    .then(block(loop.breakLoop()))
                                    .build()))
                    .condition(BytecodeExpressions.constantFalse())
                    .build());
        }
        evaluate.body().ret(localX);

        ClassModel model = definition.build();
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(64).build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, policy, Set.of(), true);
        assertThat(planned.model().methods().stream()
                .filter(method -> method.name().contains("$"))
                .map(helper -> helper.parameters().stream().map(Parameter::name).toList()))
                .isNotEmpty()
                .allSatisfy(names -> assertThat(names).doesNotHaveDuplicates())
                .anySatisfy(names -> assertThat(names).containsExactlyInAnyOrder("x", "x2", "x3"));

        // localX starts at (3 + 5) = 8 and adds (3 + 5) three times => 32
        for (Class<?> generated : defineNominalAndHidden(model, policy)) {
            assertThat(generated.getMethod("evaluate", int.class, int.class).invoke(null, 3, 5))
                    .isEqualTo(32);
        }
    }

    // A top-level do/while with a `break` that does not reference an uninitialized local no longer
    // keeps that local live across the loop, so the tail helper redeclares it instead of aborting.
    @Test
    void testDoWhileBreakDoesNotKeepUnassignedLocalLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int round = 0; round < 3; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        DoWhileLoop.Builder loop = DoWhileLoop.builder();
        evaluate.body().append(loop
                .body(block(
                        total.set(total.add(values.getElement(constantInt(0)))),
                        IfStatement.builder()
                                .condition(total.greaterThan(constantInt(0)))
                                .then(block(loop.breakLoop()))
                                .build()))
                .condition(BytecodeExpressions.constantFalse())
                .build());
        evaluate.body().append(scratch.set(values.getElement(constantInt(1)).multiply(constantInt(10))));
        evaluate.body().ret(total.add(scratch));

        ClassModel model = definition.build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false);
        assertThat(helperCount(planned, "$segment$")).isPositive();
        assertThat(planned.model().methods().stream()
                .filter(method -> method.name().contains("$"))
                .flatMap(method -> method.body().statements().stream())
                .flatMap(statement -> statement instanceof CodeBlock block ? block.statements().stream() : Stream.of(statement)))
                .anyMatch(DoWhileLoop.class::isInstance);
        assertNoHelperParameter(planned, "scratch");

        int expected = 1 + 2 * 10;
        for (int round = 0; round < 3; round++) {
            expected += 6 + 3 * round;
        }
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1, 2, 3}))
                    .isEqualTo(expected);
        }
    }

    // Verifies the 250-, 500-, and 1,000-statement benchmark shapes split into both segments and tails
    // under a pinned policy, exercising both fall-through and early-return paths on nominal and hidden targets.
    @Test
    void testTailSplitBenchmarkShapesCompileAndExecute()
            throws ReflectiveOperationException
    {
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(7_200).build();
        int[] flags = {0, 1, 2, 3, 0, 1, 2, 3};
        long threshold = 25;
        long[] fallThroughValues = {10, 20, 30, 40, 50, 60, 70, 80};
        // Triggers the early return at statement 149 (returns 978; the next update is at statement 861,
        // so the 1,000-statement shape distinguishes taking the return from continuing to 3,819).
        long[] earlyReturnValues = {0, 0, 0, 0, 0, 86, 0, 0};
        for (int statements : new int[] {250, 500, 1_000}) {
            ClassModel model = BenchmarkClassfileGeneration.tailSplitModel(statements);
            StatementPlanner.Result planned = StatementPlanner.plan(model, policy, Set.of(), true);
            assertThat(helperCount(planned, "$segment$")).isPositive();
            assertThat(helperCount(planned, "$tail$")).isPositive();

            long expectedFallThrough = expectedTailSplitResult(statements, fallThroughValues, flags, threshold);
            long expectedEarlyReturn = expectedTailSplitResult(statements, earlyReturnValues, flags, threshold);
            assertThat(expectedEarlyReturn).isEqualTo(978L);
            for (Class<?> generated : defineNominalAndHidden(model, policy)) {
                Method evaluate = generated.getMethod("evaluate", long[].class, int[].class, long.class);
                assertThat(evaluate.invoke(null, fallThroughValues, flags, threshold)).isEqualTo(expectedFallThrough);
                assertThat(evaluate.invoke(null, earlyReturnValues, flags, threshold)).isEqualTo(expectedEarlyReturn);
            }
        }
    }

    private static long expectedTailSplitResult(int statements, long[] values, int[] flags, long threshold)
    {
        long total = 0;
        for (int index = 0; index < statements; index++) {
            int slot = index & 7;
            if (flags[slot] == (index & 3) && values[slot] > threshold && total < threshold + index + 100L) {
                long delta = (values[slot] + index) * 3L;
                total += delta;
                if ((index + 1) % 150 == 0 && total > threshold * 10L) {
                    return total;
                }
            }
        }
        return total;
    }

    private static long helperCount(StatementPlanner.Result planned, String category)
    {
        return planned.generatedMethods().stream()
                .filter(name -> name.contains(category))
                .count();
    }

    private static void assertNoHelperParameter(StatementPlanner.Result planned, String parameterName)
    {
        assertThat(planned.model().methods().stream()
                .filter(method -> method.name().contains("$"))
                .flatMap(method -> method.parameters().stream()))
                .extracting(Parameter::name)
                .doesNotContain(parameterName);
    }

    // out starts at 5; `structure` updates it between filler loops, after which only the return reads it
    private static void assertSegmentOutput(int keyValue, StructureFactory structure, int expectedOut)
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter key = arg("key", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, key).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", constantInt(0));
        Variable out = evaluate.body().declare("out", constantInt(5));
        Variable counter = evaluate.body().declare("counter", constantInt(0));
        for (int round = 0; round < 3; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().append(structure.create(out, counter, key));
        for (int round = 3; round < 6; round++) {
            evaluate.body().append(sumLoop(values, total, round));
        }
        evaluate.body().ret(total.add(out.multiply(constantInt(1_000))));

        ClassModel model = definition.build();
        assertThat(helpers(model, SPLITTING_POLICY, "$segment$")).isPositive();
        int expectedTotal = 0;
        for (int round = 0; round < 6; round++) {
            expectedTotal += 6 + 3 * round;
        }
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class, int.class).invoke(null, new int[] {1, 2, 3}, keyValue))
                    .isEqualTo(expectedTotal + expectedOut * 1_000);
        }
    }

    @Test
    void testRegionExtractionHandlesUninitializedConditionalOutputs()
            throws ReflectiveOperationException
    {
        // Uninitialized local written in only one arm of an inlineIf inside a statement run must
        // not be passed into a $statements$ helper unassigned.
        ClassDefinition partialDefinition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter partialFlag = arg("flag", boolean.class);
        Parameter partialSink = arg("sink", int[].class);
        MethodDefinition partialEvaluate = partialDefinition.method("evaluate", int.class, partialFlag, partialSink).access(PUBLIC, STATIC);
        Variable partialValue = partialEvaluate.body().declare(int.class, "v0");
        partialEvaluate.body().append(BytecodeExpressions.inlineIf(partialFlag, partialValue.set(constantInt(23)), partialSink.setElement(0, constantInt(1))));
        for (int index = 0; index < 20; index++) {
            partialEvaluate.body().append(partialSink.setElement(0, partialSink.getElement(0).add(constantInt(index))));
        }
        partialEvaluate.body().ret(partialSink.getElement(0));

        ClassModel partialModel = partialDefinition.build();
        StandardClassDefiner partialDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit partialUnit = ClassCompiler.forTarget(partialDefiner.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(partialModel);
        Class<?> partialClass = partialDefiner.defineUnit(partialUnit).primaryClass();
        int[] partialArray = {0};
        assertThat(partialClass.getMethod("evaluate", boolean.class, int[].class).invoke(null, true, partialArray)).isEqualTo(190);
        partialArray[0] = 0;
        assertThat(partialClass.getMethod("evaluate", boolean.class, int[].class).invoke(null, false, partialArray)).isEqualTo(191);

        // Uninitialized local written on BOTH arms of an inlineIf definitely initializes the output
        // and may be extracted into a $statements$ helper.
        ClassDefinition definiteDefinition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter definiteFlag = arg("flag", boolean.class);
        Parameter definiteSink = arg("sink", int[].class);
        MethodDefinition definiteEvaluate = definiteDefinition.method("evaluate", int.class, definiteFlag, definiteSink).access(PUBLIC, STATIC);
        Variable definiteValue = definiteEvaluate.body().declare(int.class, "v0");
        definiteEvaluate.body().append(BytecodeExpressions.inlineIf(definiteFlag, definiteValue.set(constantInt(23)), definiteValue.set(constantInt(11))));
        for (int index = 0; index < 20; index++) {
            definiteEvaluate.body().append(definiteSink.setElement(0, definiteSink.getElement(0).add(constantInt(index))));
        }
        definiteEvaluate.body().ret(definiteValue.add(definiteSink.getElement(0)));

        ClassModel definiteModel = definiteDefinition.build();
        StatementPlanner.Result definitePlanned = StatementPlanner.plan(definiteModel, SPLITTING_POLICY, Set.of(), false);
        assertThat(definitePlanned.model().methods().stream()
                .filter(method -> method.name().contains("$statements$")))
                .as("conditional first write should be extracted into a $statements$ helper returning v0")
                .anySatisfy(method -> {
                    assertThat(method.returnType().descriptorString()).isEqualTo("I");
                    assertThat(method.parameters()).noneMatch(parameter -> parameter.name().equals("v0"));
                });
        StandardClassDefiner definiteDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit definiteUnit = ClassCompiler.forTarget(definiteDefiner.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definiteModel);
        Class<?> definiteClass = definiteDefiner.defineUnit(definiteUnit).primaryClass();
        int[] definiteArray = {0};
        assertThat(definiteClass.getMethod("evaluate", boolean.class, int[].class).invoke(null, true, definiteArray)).isEqualTo(213);
        definiteArray[0] = 0;
        assertThat(definiteClass.getMethod("evaluate", boolean.class, int[].class).invoke(null, false, definiteArray)).isEqualTo(201);
    }

    @Test
    void testTailHelperDoesNotDuplicateStateSuffix()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestTailContinuationSplitting.class).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        Parameter limit = arg("limit", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, values, limit).access(PUBLIC, STATIC);
        Variable totalState = evaluate.body().declare("totalState", constantInt(0));
        for (int round = 0; round < ROUNDS; round++) {
            evaluate.body().append(sumLoop(values, totalState, round));
            evaluate.body().append(IfStatement.builder()
                    .condition(totalState.greaterThan(limit))
                    .then(block(constantInt(-round).ret()))
                    .build());
        }
        evaluate.body().ret(totalState);

        ClassModel model = definition.build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), false);
        assertThat(planned.generatedMethods()).anyMatch(name -> name.contains("$tail$"));
        List<String> tailDeclaredNames = planned.model().methods().stream()
                .filter(method -> method.name().contains("$tail$"))
                .flatMap(method -> declaredVariableNames(method).stream())
                .toList();
        assertThat(tailDeclaredNames)
                .contains("totalState")
                .noneMatch(name -> name.contains("StateState"));

        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            assertThat(generated.getMethod("evaluate", int[].class, int.class).invoke(null, new int[] {1, 2, 3}, 100_000))
                    .isEqualTo(expectedLoopResult(new int[] {1, 2, 3}, 100_000));
        }
    }

    private static List<String> declaredVariableNames(MethodDefinition.Model method)
    {
        List<String> names = new ArrayList<>();
        if (method.hasBody()) {
            collectDeclaredVariableNames(method.body(), names);
        }
        return names;
    }

    private static void collectDeclaredVariableNames(Statement statement, List<String> names)
    {
        switch (statement) {
            case Statements.Declaration declaration -> names.add(declaration.variable().name());
            case Statements.InitializedDeclaration declaration -> names.add(declaration.variable().name());
            case CodeBlock block -> block.statements().forEach(child -> collectDeclaredVariableNames(child, names));
            case IfStatement ifStatement -> {
                for (IfStatement clause : ifStatement.clauses()) {
                    collectDeclaredVariableNames(clause.ifTrue(), names);
                }
                collectDeclaredVariableNames(ifStatement.clauses().getLast().ifFalse(), names);
            }
            case ForLoop loop -> {
                collectDeclaredVariableNames(loop.initializer(), names);
                collectDeclaredVariableNames(loop.update(), names);
                collectDeclaredVariableNames(loop.body(), names);
            }
            case WhileLoop loop -> collectDeclaredVariableNames(loop.body(), names);
            case DoWhileLoop loop -> collectDeclaredVariableNames(loop.body(), names);
            case SwitchStatement switchStatement -> {
                switchStatement.cases().forEach(item -> collectDeclaredVariableNames(item.body(), names));
                collectDeclaredVariableNames(switchStatement.defaultCase(), names);
            }
            case TryCatch tryCatch -> {
                collectDeclaredVariableNames(tryCatch.tryBlock(), names);
                tryCatch.catches().forEach(clause -> {
                    names.add(clause.variable().name());
                    collectDeclaredVariableNames(clause.body(), names);
                });
                tryCatch.finallyBlock().ifPresent(block -> collectDeclaredVariableNames(block, names));
            }
            case BytecodeExpression _,
                 Statements.Expression _,
                 Statements.Comment _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _,
                 LoopJump _ -> {}
        }
    }

    private interface StructureFactory
    {
        Statement create(Variable out, Variable counter, Parameter key);
    }

    private static long helpers(ClassModel model, CompilationPolicy policy, String category)
    {
        return StatementPlanner.plan(model, policy, Set.of(), false).generatedMethods().stream()
                .filter(name -> name.contains(category))
                .count();
    }

    // for (int index = 0; index < values.length; index++) total = total + values[index] + round;
    private static ForLoop sumLoop(Parameter values, Variable total, int round)
    {
        CodeBlock.Builder initializer = blockBuilder();
        Variable index = initializer.declare("index", constantInt(0));
        return ForLoop.builder()
                .initialize(initializer.build())
                .condition(index.lessThan(values.length()))
                .update(block(index.increment()))
                .body(block(total.set(total.add(values.getElement(index)).add(constantInt(round)))))
                .build();
    }

    private static int expectedLoopResult(int[] values, int limit)
    {
        int total = 0;
        for (int round = 0; round < ROUNDS; round++) {
            for (int value : values) {
                total = total + value + round;
            }
            if (total > limit) {
                return -round;
            }
        }
        return total;
    }

    private static List<Class<?>> defineNominalAndHidden(ClassModel model, CompilationPolicy policy)
    {
        List<Class<?>> classes = new ArrayList<>();
        StandardClassDefiner nominal = StandardClassDefiner.builder(TestTailContinuationSplitting.class.getClassLoader()).build();
        classes.add(define(nominal.compilationTarget(), model, policy, unit -> nominal.defineUnit(unit).primaryClass()));
        HiddenClassDefiner hidden = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        classes.add(define(hidden.compilationTarget(), model, policy, unit -> hidden.defineUnit(unit).primaryClass()));
        return classes;
    }

    // The target's own compilation must produce continuation helpers.
    private static Class<?> define(CompilationTarget target, ClassModel model, CompilationPolicy policy, Function<CompiledUnit, Class<?>> definer)
    {
        CompiledUnit unit = ClassCompiler.forTarget(target).policy(policy).compileUnit(model);
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .anyMatch(name -> name.contains("$tail$") || name.contains("$segment$"));
        return definer.apply(unit);
    }
}
