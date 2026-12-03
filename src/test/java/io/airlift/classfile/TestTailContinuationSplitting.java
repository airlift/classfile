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
        assertThat(helpers(model, policy, "$tail$")).isLessThanOrEqualTo(1);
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
        List<String> generated = StatementPlanner.plan(model, policy, Set.of(), false).generatedMethods();
        assertThat(generated)
                .hasSizeGreaterThan(1)
                .allSatisfy(name -> assertThat(name).containsAnyOf("$tail$", "$segment$"));

        List<Class<?>> classes = new ArrayList<>();
        StandardClassDefiner nominal = StandardClassDefiner.builder(TestTailContinuationSplitting.class.getClassLoader()).build();
        classes.add(nominal.defineUnit(ClassCompiler.forTarget(nominal.compilationTarget()).policy(policy).compileUnit(model)).primaryClass());
        HiddenClassDefiner hidden = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        classes.add(hidden.defineUnit(ClassCompiler.forTarget(hidden.compilationTarget()).policy(policy).compileUnit(model)).primaryClass());
        return classes;
    }
}
