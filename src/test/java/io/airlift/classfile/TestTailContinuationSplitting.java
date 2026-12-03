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

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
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
