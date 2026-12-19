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

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestScopedBlockOutputSplitting
{
    private static final CompilationPolicy SPLITTING_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .hardMethodCodeLimit(1_000)
            .build();

    private static final int BLOCKS = 100;
    private static final int BLOCK_SUM = BLOCKS * (BLOCKS - 1) / 2;

    @Test
    void testWideScope512FitsJitTargetAfterSplitting()
    {
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(7_200).build();
        CompiledUnit unit = ClassCompiler.forTarget(CompilationTarget.forLookup(MethodHandles.lookup()))
                .policy(policy)
                .compileUnit(BenchmarkClassfileGeneration.wideScopeModel(512));

        assertThat(unit.report().classes().stream().flatMap(info -> info.methods().stream()))
                .anyMatch(method -> method.name().contains("$blocks$"))
                .allSatisfy(method -> {
                    assertThat(method.codeBytes()).isLessThanOrEqualTo(policy.targetMethodCodeLimit());
                    // One array reference and up to three two-slot long values.
                    assertThat(method.maxLocals()).isLessThanOrEqualTo(7);
                });
    }

    @Test
    void testFlatTemporariesReuseSlotsAndKeepLaterReferencesLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        MethodDefinition sum = definition.method("sum", int.class, input).access(PUBLIC, STATIC);
        Variable result = sum.body().declare("result", constantInt(0));
        Variable shared = sum.body().declare("shared", input.add(constantInt(1)));
        sum.body().append(result.set(result.add(shared)));
        for (int index = 0; index < 60; index++) {
            Variable delta = sum.body().declare("delta" + index, input.add(constantInt(index)));
            sum.body().append(result.set(result.add(delta)));
        }
        sum.body().append(block(result.set(result.add(shared)))).ret(result);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).policy(SPLITTING_POLICY).compileUnit(definition.build());
        assertThat(unit.report().classes().stream().flatMap(info -> info.methods().stream()))
                .anyMatch(method -> method.name().contains("$blocks$"))
                // At most three parameters, a writable result and one live delta.
                .allSatisfy(method -> assertThat(method.maxLocals()).isLessThanOrEqualTo(5));
        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("sum", int.class).invoke(null, 3)).isEqualTo(2 * 4 + 60 * 3 + 59 * 60 / 2);
    }

    @Test
    void testInferredScopesSurviveWithoutHelpers()
    {
        // The hidden owner cannot appear in the descriptor of an extracted helper.
        ClassDesc owner = ClassDesc.of("test.HiddenOwner");
        ClassDefinition definition = ClassDefinition.define(owner).access(PUBLIC, FINAL);
        Parameter input = arg("input", owner);
        CodeBlock.Builder body = definition.method("identity", owner, input).access(PUBLIC, STATIC).body();
        Variable shared = body.declare("shared", input.invoke("hashCode", int.class));
        body.append(shared.increment());
        for (int index = 0; index < 20; index++) {
            Variable hash = body.declare("hash" + index, input.invoke("hashCode", int.class));
            body.append(hash.increment());
        }
        // Even a later write with no subsequent read keeps the first pair in the outer scope.
        body.append(block(shared.set(constantInt(0)))).ret(input);

        StatementPlanner.Result planned = StatementPlanner.plan(definition.build(), SPLITTING_POLICY, Set.of(), true);
        assertThat(planned.generatedMethods()).isEmpty();
        List<Statement> statements = planned.model().methods().getFirst().body().statements();
        assertThat(statements.getFirst()).isInstanceOf(Statements.InitializedDeclaration.class);
        assertThat(statements).hasSize(24);
        assertThat(statements.subList(2, 22)).allMatch(CodeBlock.class::isInstance);
    }

    @Test
    void testTemporaryAtStructuredNestingLimit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        CodeBlock.Builder body = definition.method("sum", int.class, input).access(PUBLIC, STATIC).body();
        Variable result = body.declare("result", constantInt(0));
        Variable first = body.declare("first", input.add(constantInt(1)));
        Statement update = result.set(result.add(first));
        // The method body and the conditional already account for two levels.
        for (int level = 0; level < StructuredDepth.MAX_NESTING - 2; level++) {
            update = block(update);
        }
        body.append(IfStatement.builder().condition(input.notEqual(constantInt(0))).then(update).build());
        for (int index = 0; index < 12; index++) {
            Variable delta = body.declare("delta" + index, input.add(constantInt(index)));
            body.append(result.set(result.add(delta)));
        }
        body.ret(result);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).policy(SPLITTING_POLICY).compileUnit(definition.build());
        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("sum", int.class).invoke(null, 1)).isEqualTo(2 + 12 * 13 / 2);
    }

    @Test
    void testTemporaryOneLevelBelowNestingLimitInTailHelper()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        CodeBlock.Builder body = definition.method("evaluate", int.class).access(PUBLIC, STATIC).body();
        Variable first = body.declare("first", constantInt(0));
        Variable second = body.declare("second", constantInt(0));
        for (int index = 1; index <= 5; index++) {
            Variable delta = body.declare("delta" + index, constantInt(index));
            Statement updates = block(first.set(first.add(delta)), second.set(second.add(delta)));
            // The method body, conditional and then block put the updates at depth three.
            for (int depth = 3; depth < StructuredDepth.MAX_NESTING - 1; depth++) {
                updates = block(updates);
            }
            body.append(IfStatement.builder().condition(delta.notEqual(constantInt(0))).then(updates).build());
        }
        // Two live outputs and a statement before the return force the general tail planner.
        body.append(first.set(first.add(second))).ret(first);

        assertOnlyTailContinuations(definition, 2 * (1 + 2 + 3 + 4 + 5));
    }

    @Test
    void testInferredScopesFallBackWhenContinuationChainIsTooDeep()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        CodeBlock.Builder body = definition.method("sum", int.class, input).access(PUBLIC, STATIC).body();
        Variable even = body.declare("even", constantInt(4));
        Variable odd = body.declare("odd", constantInt(10));
        for (int index = 0; index < 260; index++) {
            Variable delta = body.declare("delta" + index, input.add(constantInt(index)));
            Variable result = index % 2 == 0 ? even : odd;
            body.append(result.set(result.add(delta)));
        }
        body.ret(even.add(odd));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(new CompilationPolicy(85, 40, 10, 20, false))
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream().flatMap(info -> info.methods().stream()))
                .hasSizeGreaterThan(1)
                .allSatisfy(method -> assertThat(method.codeBytes()).isLessThanOrEqualTo(85));
        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("sum", int.class).invoke(null, 1)).isEqualTo(4 + 10 + 260 * 261 / 2);
    }

    @Test
    void testScopedBlocksWithOneOutputSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntUnaryOperator.class);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition increment = definition.field("increment", int.class).access(PRIVATE).build();

        Parameter input = arg("input", int.class);
        MethodDefinition apply = definition.method("applyAsInt", int.class, input).access(PUBLIC);
        Variable result = apply.body().declare("result", input);
        for (int index = 0; index < 100; index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable delta = field.declare("delta", apply.thisVariable().getField(increment).add(constantInt(1)));
            field.append(IfStatement.builder()
                    .condition(input.greaterThanOrEqual(constantInt(0)))
                    .then(block(result.set(result.add(delta))))
                    .build());
            apply.body().append(field.build());
        }
        apply.body().ret(result);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$blocks$")))
                .isNotEmpty()
                .allSatisfy(method -> assertThat(method.type().returnType()).isEqualTo(CD_int));
        assertThat(ClassFile.of().parse(unit.classfile(unit.primaryType())).methods().stream()
                .filter(method -> method.methodName().stringValue().contains("$blocks$")))
                .isNotEmpty()
                .allSatisfy(method -> {
                    assertThat(method.flags().flags()).doesNotContain(STATIC);
                    assertThat(method.methodTypeSymbol().parameterList()).doesNotContain(unit.primaryType());
                });
        DefinedUnit definedUnit = definer.defineUnit(unit);
        IntUnaryOperator operator = definedUnit.primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        assertThat(operator.applyAsInt(0)).isEqualTo(100);
        assertThat(operator.applyAsInt(-1)).isEqualTo(-1);
    }

    @Test
    void testUninitializedScratchLocalDoesNotBlockSplit()
            throws ReflectiveOperationException
    {
        assertScratchSplit(false);
    }

    @Test
    void testUninitializedScratchLocalDoesNotBlockTrailingContinuation()
            throws ReflectiveOperationException
    {
        assertScratchSplit(true);
    }

    private static void assertScratchSplit(boolean twoOutputs)
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntUnaryOperator.class);
        definition.defaultConstructor().access(PUBLIC);

        Parameter input = arg("input", int.class);
        MethodDefinition apply = definition.method("applyAsInt", int.class, input).access(PUBLIC);
        Variable first = apply.body().declare("first", input);
        Variable second = apply.body().declare("second", input);
        // assigned in every block before it is read, so it can become a helper-local value
        Variable scratch = apply.body().declare(int.class, "scratch");
        for (int index = 0; index < 100; index++) {
            CodeBlock.Builder field = blockBuilder();
            field.append(scratch.set(input.add(constantInt(index))));
            field.append(first.set(first.add(scratch)));
            if (twoOutputs) {
                field.append(second.set(second.add(scratch).add(scratch)));
            }
            apply.body().append(field.build());
        }
        apply.body().ret(twoOutputs ? first.multiply(constantInt(31)).add(second) : first);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains(twoOutputs ? "$continuation$" : "$blocks$")))
                .isNotEmpty();
        IntUnaryOperator operator = definer.defineUnit(unit)
                .primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        // first = 3 + sum(3 + index) = 5253 and second = 3 + 2 * sum(3 + index) = 10503
        assertThat(operator.applyAsInt(3)).isEqualTo(twoOutputs ? 173_346 : 5_253);
    }

    @Test
    void testTrailingScopedBlocksWithMultipleOutputsSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntUnaryOperator.class);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition increment = definition.field("increment", int.class).access(PRIVATE).build();

        Parameter input = arg("input", int.class);
        MethodDefinition apply = definition.method("applyAsInt", int.class, input).access(PUBLIC);
        Variable first = apply.body().declare("first", input);
        Variable second = apply.body().declare("second", input);
        for (int index = 0; index < 100; index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable delta = field.declare("delta", apply.thisVariable().getField(increment).add(constantInt(1)));
            field.append(IfStatement.builder()
                    .condition(input.greaterThanOrEqual(constantInt(0)))
                    .then(block(
                            first.set(first.add(delta)),
                            second.set(second.add(delta))))
                    .build());
            apply.body().append(field.build());
        }
        apply.body().ret(first.add(second));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$continuation$")))
                .hasSizeGreaterThan(1)
                .allSatisfy(method -> assertThat(method.type().returnType()).isEqualTo(CD_int));
        assertThat(ClassFile.of().parse(unit.classfile(unit.primaryType())).methods().stream()
                .filter(method -> method.methodName().stringValue().contains("$continuation$")))
                .isNotEmpty()
                .allSatisfy(method -> {
                    assertThat(method.flags().flags()).doesNotContain(STATIC);
                    assertThat(method.methodTypeSymbol().parameterList()).doesNotContain(unit.primaryType());
                });
        DefinedUnit definedUnit = definer.defineUnit(unit);
        IntUnaryOperator operator = definedUnit.primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        assertThat(operator.applyAsInt(0)).isEqualTo(200);
        assertThat(operator.applyAsInt(-1)).isEqualTo(-2);
    }

    @Test
    void testUninitializedOutputSplitsOnlyBlocksThatLaterBlocksOverwrite()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare(int.class, "result");
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(result.set(constantInt(index))));
        }
        evaluate.body().ret(result);

        assertThat(evaluate(definition, "$blocks$")).isEqualTo(99);
    }

    @Test
    void testScopedBlocksWithOneLiveOutputAndOverwrittenScratchSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        Variable scratch = evaluate.body().declare("scratch", constantInt(0));
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(
                    scratch.set(constantInt(index)),
                    result.set(result.add(scratch))));
        }
        evaluate.body().append(scratch.set(constantInt(7)));
        evaluate.body().ret(result.add(scratch));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$blocks$")))
                .isNotEmpty()
                .allSatisfy(method -> assertThat(method.type().returnType()).isEqualTo(CD_int));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(4_957);
    }

    @Test
    void testLoopBreakBeforeOverwriteKeepsOutputLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(result.set(constantInt(index))));
        }
        DoWhileLoop.Builder loop = DoWhileLoop.builder();
        evaluate.body().append(loop
                .body(block(
                        IfStatement.builder()
                                .condition(BytecodeExpressions.constantTrue())
                                .then(loop.breakLoop())
                                .build(),
                        result.set(constantInt(999))))
                .condition(BytecodeExpressions.constantFalse())
                .build());
        evaluate.body().ret(result);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$blocks$")))
                .isNotEmpty()
                .anySatisfy(method -> assertThat(method.type().returnType()).isEqualTo(CD_int));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(99);
    }

    @Test
    void testJumpBeforeOverwriteKeepsOutputLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(result.set(constantInt(index))));
        }
        CodeLabel afterOverwrite = evaluate.body().label("afterOverwrite");
        evaluate.body().jump(afterOverwrite);
        evaluate.body().append(result.set(constantInt(999)));
        evaluate.body().mark(afterOverwrite);
        evaluate.body().ret(result);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$blocks$")))
                .isNotEmpty()
                .anySatisfy(method -> assertThat(method.type().returnType()).isEqualTo(CD_int));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(99);
    }

    @Test
    void testNonTrailingScopedBlocksWithMultipleOutputsUseTailContinuations()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable first = evaluate.body().declare("first", constantInt(0));
        Variable second = evaluate.body().declare("second", constantInt(0));
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(
                    first.set(first.add(constantInt(1))),
                    second.set(second.add(constantInt(1)))));
        }
        evaluate.body().append(first.add(second).pop());
        evaluate.body().ret(first.add(second));

        assertOnlyTailContinuations(definition, 200);
    }

    @Test
    void testTrailingMultipleOutputsWithUninitializedFirstOutputKeepFinalValues()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable first = evaluate.body().declare(int.class, "first");
        Variable second = evaluate.body().declare("second", constantInt(0));
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(
                    first.set(constantInt(index)),
                    second.set(second.add(constantInt(1)))));
        }
        evaluate.body().ret(first.add(second));

        assertThat(evaluate(definition, "$blocks$")).isEqualTo(199);
    }

    @Test
    void testScratchLocalReadBeforeWriteIsNotSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        Variable carry = evaluate.body().declare(int.class, "carry");
        evaluate.body().append(carry.set(constantInt(0)));
        // each block reads the value the previous block left in carry, so it is not scratch
        for (int index = 0; index < 100; index++) {
            evaluate.body().append(block(result.set(result.add(carry)), carry.set(constantInt(index))));
        }
        evaluate.body().ret(result);

        // sum of 0..98
        assertThat(evaluateUnsplit(definition)).isEqualTo(4_851);
    }

    @Test
    void testBackwardJumpFromLoopKeepsScratchLocalLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        Variable round = evaluate.body().declare("round", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        evaluate.body().append(scratch.set(constantInt(1_000)));
        CodeLabel top = evaluate.body().label("top");
        evaluate.body().mark(top);
        evaluate.body().append(result.set(result.add(scratch)));
        for (int index = 0; index < BLOCKS; index++) {
            evaluate.body().append(block(scratch.set(constantInt(index)), result.set(result.add(scratch))));
        }
        // the loop jumps back above the blocks, where scratch is read again
        CodeBlock.Builder jump = blockBuilder();
        jump.append(round.increment());
        jump.jump(top);
        evaluate.body().append(WhileLoop.builder()
                .condition(round.lessThan(constantInt(1)))
                .body(jump.build())
                .build());
        evaluate.body().ret(result);

        // 1000 + 4950, then the jump re-reads scratch = 99 and the blocks run again: + 99 + 4950
        assertThat(evaluate(definition, "$blocks$")).isEqualTo(1_000 + 2 * BLOCK_SUM + (BLOCKS - 1));
    }

    @Test
    void testForwardJumpFromLoopKeepsScratchLocalLive()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        Variable scratch = evaluate.body().declare(int.class, "scratch");
        for (int index = 0; index < BLOCKS; index++) {
            evaluate.body().append(block(scratch.set(constantInt(index)), result.set(result.add(scratch))));
        }
        CodeLabel end = evaluate.body().label("end");
        CodeBlock.Builder jump = blockBuilder();
        jump.jump(end);
        evaluate.body().append(WhileLoop.builder()
                .condition(BytecodeExpressions.constantTrue())
                .body(jump.build())
                .build());
        // skipped by the jump, so scratch still holds 99 at the return
        evaluate.body().append(scratch.set(constantInt(7)));
        evaluate.body().mark(end);
        evaluate.body().ret(result.add(scratch));

        assertThat(evaluate(definition, "$blocks$")).isEqualTo(BLOCK_SUM + (BLOCKS - 1));
    }

    // Compiles with the splitting policy, checks that a helper with the marker exists, and runs `evaluate`.
    private static Object evaluate(ClassDefinition definition, String helperMarker)
            throws ReflectiveOperationException
    {
        return run(definition, names -> assertThat(names).anyMatch(name -> name.contains(helperMarker)));
    }

    private static Object evaluateUnsplit(ClassDefinition definition)
            throws ReflectiveOperationException
    {
        return run(definition, names -> assertThat(names).noneMatch(name -> name.contains("$blocks$") || name.contains("$continuation$")));
    }

    private static Object run(ClassDefinition definition, Consumer<List<String>> helperCheck)
            throws ReflectiveOperationException
    {
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(definition.build());
        helperCheck.accept(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name)
                .filter(name -> name.contains("$"))
                .toList());
        return definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null);
    }

    @Test
    void testTailContinuationsRespectParameterSlotLimit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        ArrayList<Variable> values = new ArrayList<>();
        for (int index = 0; index < 256; index++) {
            values.add(evaluate.body().declare("value" + index, constantInt(index)));
        }
        for (int index = 0; index < 2; index++) {
            CodeBlock.Builder region = blockBuilder();
            values.forEach(value -> region.append(value.pop()));
            region.append(values.get(0).set(values.get(0).add(constantInt(1))));
            region.append(values.get(1).set(values.get(1).add(constantInt(1))));
            evaluate.body().append(region.build());
        }
        evaluate.body().ret(values.get(0).add(values.get(1)));

        ClassModel model = definition.build();
        StatementPlanner.Result planned = StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), true);
        assertThat(planned.model().methods().stream().filter(method -> planned.generatedMethods().contains(method.name())))
                .isNotEmpty()
                .allSatisfy(method -> assertThat(method.methodType().parameterList().stream().mapToInt(ExpressionPlanner::slotSize).sum())
                        .isLessThanOrEqualTo(255));

        // a carried-argument call plus an indivisible 256-read block cannot fit this test's 1,000-byte hard limit
        CompilationPolicy policy = CompilationPolicy.builder().targetMethodCodeLimit(100).build();
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).policy(policy).compileUnit(model);
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(5);
    }

    // The scoped-block passes cannot extract these shapes, so only the tail continuations split them.
    private static void assertOnlyTailContinuations(ClassDefinition definition, int expected)
            throws ReflectiveOperationException
    {
        ClassModel model = definition.build();
        assertThat(StatementPlanner.plan(model, SPLITTING_POLICY, Set.of(), true).generatedMethods())
                .isNotEmpty()
                .allSatisfy(name -> assertThat(name).containsAnyOf("$tail$", "$segment$"));
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SPLITTING_POLICY)
                .compileUnit(model);
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(expected);
    }

    @Test
    void testHiddenMultiOutputContinuationHelpersCanBeSharded()
            throws ReflectiveOperationException
    {
        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(10)
                .hardMethodCodeLimit(1_000)
                .build();
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(multiOutputContinuationModel("HiddenBoundedContinuations"));
        assertBoundedContinuationUnit(unit);
        DefinedUnit definedUnit = definer.defineUnit(unit);
        assertThat(definedUnit.types())
                .allSatisfy(type -> assertThat(definedUnit.definedClass(type).isHidden()).isTrue());
        IntUnaryOperator operator = definedUnit.primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        assertThat(operator.applyAsInt(1)).isEqualTo(4_002);
    }

    @Test
    void testStandardMultiOutputContinuationHelpersCanBeSharded()
            throws ReflectiveOperationException
    {
        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(10)
                .hardMethodCodeLimit(1_000)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(multiOutputContinuationModel("StandardBoundedContinuations"));
        assertBoundedContinuationUnit(unit);
        DefinedUnit definedUnit = definer.defineUnit(unit);
        assertThat(definedUnit.types())
                .allSatisfy(type -> assertThat(definedUnit.definedClass(type).isHidden()).isFalse());
        IntUnaryOperator operator = definedUnit.primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        assertThat(operator.applyAsInt(1)).isEqualTo(4_002);
    }

    private static ClassModel multiOutputContinuationModel(String name)
    {
        ClassDesc type = ClassDesc.of(TestScopedBlockOutputSplitting.class.getPackageName() + "." + name);
        ClassDefinition definition = ClassDefinition.define(type)
                .access(PUBLIC, FINAL)
                .addInterface(IntUnaryOperator.class);
        definition.defaultConstructor().access(PUBLIC);

        Parameter input = arg("input", int.class);
        MethodDefinition apply = definition.method("applyAsInt", int.class, input).access(PUBLIC);
        Variable first = apply.body().declare("first", input);
        Variable second = apply.body().declare("second", input);
        for (int index = 0; index < 2_000; index++) {
            apply.body().append(block(
                    first.set(first.add(constantInt(1))),
                    second.set(second.add(constantInt(1)))));
        }
        apply.body().ret(first.add(second));
        return definition.build();
    }

    private static void assertBoundedContinuationUnit(CompiledUnit unit)
    {
        assertThat(unit.report().classes()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains("$continuation$")))
                .hasSizeBetween(2, 256)
                .allSatisfy(method -> assertThat(method.codeBytes()).isLessThan(1_000));
    }

    @Test
    void testMultiOutputContinuationFailsWhenBoundedHelpersCannotFit()
    {
        ClassDefinition definition = ClassDefinition.define(TestScopedBlockOutputSplitting.class).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable first = evaluate.body().declare("first", constantInt(0));
        Variable second = evaluate.body().declare("second", constantInt(0));
        for (int index = 0; index < 300; index++) {
            evaluate.body().append(block(
                    first.set(first.add(constantInt(1))),
                    second.set(second.add(constantInt(1)))));
        }
        evaluate.body().ret(first.add(second));

        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(10)
                .hardMethodCodeLimit(100)
                .maxInlineSize(10)
                .frequentInlineSize(20)
                .build();
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

        assertThatThrownBy(() -> ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build()))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("requested target for method evaluate()I would create 300 continuation helpers")
                .hasMessageContaining("limits generated continuation depth to 256")
                .hasMessageContaining("cannot coarsen the helpers within the hard method limit");
    }
}
