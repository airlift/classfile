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
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSwitchRangeSplitting
{
    private static final CompilationPolicy SPLITTING_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .hardMethodCodeLimit(1_000)
            .build();
    // Keeps range helpers called directly from eval so descriptor checks inspect the leaf calls.
    private static final CompilationPolicy SINGLE_LEVEL_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(1_200)
            .hardMethodCodeLimit(4_000)
            .build();
    // the hard limit is left at the JVM limit for tests that compile an unsplit method
    private static final CompilationPolicy UNSPLIT_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .build();

    @Test
    void testSwitchWhoseCasesReturnSplitsIntoRanges()
            throws ReflectiveOperationException
    {
        int cases = 3_000;
        ClassModel model = returningSwitch(cases, _ -> block(constantInt(-1).ret()), "GeneratedReturningSwitch");
        for (Class<?> generated : defineNominalAndHidden(model, SPLITTING_POLICY)) {
            Method eval = generated.getMethod("eval", int.class);
            for (int index = 0; index < cases; index += 37) {
                assertThat(eval.invoke(null, index * 7)).isEqualTo(index * 7 * index + index);
                assertThat(eval.invoke(null, index * 7 + 1)).isEqualTo(-1);
            }
            assertThat(eval.invoke(null, (cases - 1) * 7)).isEqualTo((cases - 1) * 7 * (cases - 1) + (cases - 1));
            assertThat(eval.invoke(null, Integer.MIN_VALUE)).isEqualTo(-1);
            assertThat(eval.invoke(null, Integer.MAX_VALUE)).isEqualTo(-1);
        }
    }

    @Test
    void testVoidSwitchWhoseCasesReturnOrThrowSplitsIntoRanges()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedVoidSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter out = arg("out", int[].class);
        MethodDefinition method = definition.method("eval", void.class, x, out).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index * 3, index % 2 == 0
                    ? block(out.setElement(0, constantInt(index)), BytecodeExpressions.ret())
                    : block(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject()));
        }
        builder.defaultCase(block(out.setElement(0, constantInt(-1)), BytecodeExpressions.ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            Method eval = generated.getMethod("eval", int.class, int[].class);
            int[] out0 = new int[1];
            eval.invoke(null, 300 * 3, out0);
            assertThat(out0[0]).isEqualTo(300);
            eval.invoke(null, 1, out0);
            assertThat(out0[0]).isEqualTo(-1);
            assertThatThrownBy(() -> eval.invoke(null, 301 * 3, new int[1])).cause().isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void testSelectorIsEvaluatedOnce()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedCountingSwitch")).access(PUBLIC, FINAL);
        Parameter counter = arg("counter", AtomicInteger.class);
        MethodDefinition method = definition.method("eval", int.class, counter).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(counter.invoke("incrementAndGet", int.class));
        for (int index = 1; index <= cases; index++) {
            builder.caseValue(index, block(constantInt(index * 2).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            AtomicInteger calls = new AtomicInteger(1_000);
            assertThat(generated.getMethod("eval", AtomicInteger.class).invoke(null, calls)).isEqualTo(2_002);
            assertThat(calls).hasValue(1_001);
        }
    }

    @Test
    void testSwitchThatCompletesNormallyContinuesAfterRanges()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedCompletingSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter out = arg("out", int[].class);
        MethodDefinition method = definition.method("eval", void.class, x, out).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            // each case declares and updates its own local, which is not a write to a local from before the switch
            CodeBlock.Builder caseBody = blockBuilder();
            Variable local = caseBody.declare("local", x.multiply(constantInt(index)));
            caseBody.append(local.increment());
            caseBody.append(out.setElement(0, local));
            builder.caseValue(index * 5, caseBody.build());
        }
        builder.defaultCase(block(out.setElement(0, constantInt(-1))));
        method.body().append(builder.build()).append(out.setElement(1, out.getElement(0).add(constantInt(1_000)))).ret();

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            Method eval = generated.getMethod("eval", int.class, int[].class);
            for (int index = 0; index < cases; index += 41) {
                int[] result = new int[2];
                eval.invoke(null, index * 5, result);
                assertThat(result).containsExactly(index * 5 * index + 1, index * 5 * index + 1 + 1_000);
            }
            int[] result = new int[2];
            eval.invoke(null, 3, result);
            assertThat(result).containsExactly(-1, 999);
        }
    }

    @Test
    void testRangeHelpersReadVariablesWrittenInsideCases()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedCarriedSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        Variable scratch = method.body().declare("scratch", x.add(constantInt(1)));
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, block(scratch.set(scratch.add(constantInt(index))), scratch.multiply(constantInt(2)).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            Method eval = generated.getMethod("eval", int.class);
            for (int index = 0; index < cases; index += 31) {
                assertThat(eval.invoke(null, index)).isEqualTo((index + 1 + index) * 2);
            }
            assertThat(eval.invoke(null, cases)).isEqualTo(-1);
        }
    }

    @Test
    void testSwitchWithManySmallConstantArmsStaysWithinTarget()
            throws ReflectiveOperationException
    {
        int cases = 4_000;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedConstantSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index * 2, block(constantInt(index + 100_000).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.report().classes().stream().flatMap(classInfo -> classInfo.methods().stream()))
                .allSatisfy(info -> assertThat(info.codeBytes()).isLessThanOrEqualTo(unit.report().policy().targetMethodCodeLimit()));
        Method eval = definer.defineUnit(unit).primaryClass().getMethod("eval", int.class);
        assertThat(eval.invoke(null, 1_234 * 2)).isEqualTo(1_234 + 100_000);
        assertThat(eval.invoke(null, 1)).isEqualTo(-1);
    }

    @Test
    void testSwitchBeyondJvmMethodLimitCompilesUnderDefaultPolicy()
            throws ReflectiveOperationException
    {
        int cases = 8_000;
        ClassModel model = returningSwitch(cases, _ -> block(constantInt(-1).ret()), "GeneratedHugeSwitch");
        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(model);
        assertThat(unit.report().classes().stream().flatMap(classInfo -> classInfo.methods().stream()))
                .allSatisfy(info -> assertThat(info.codeBytes()).isLessThanOrEqualTo(unit.report().policy().targetMethodCodeLimit()));
        Method eval = definer.defineUnit(unit).primaryClass().getMethod("eval", int.class);
        assertThat(eval.invoke(null, 1_234 * 7)).isEqualTo(1_234 * 7 * 1_234 + 1_234);
        assertThat(eval.invoke(null, 1)).isEqualTo(-1);
    }

    @Test
    void testSwitchWithLargeDefaultIsNotSplit()
    {
        // several small statements, so expression splitting cannot shrink the default first
        ClassModel model = returningSwitch(1_500, x -> {
            CodeBlock.Builder defaultCase = blockBuilder();
            Variable sum = defaultCase.declare("sum", constantInt(0));
            for (int index = 0; index < 100; index++) {
                defaultCase.append(sum.set(sum.add(x.multiply(constantInt(index)))));
            }
            defaultCase.append(sum.ret());
            return defaultCase.build();
        }, "GeneratedLargeDefaultSwitch");
        assertThat(switchHelpers(model, UNSPLIT_POLICY)).isEmpty();
    }

    @Test
    void testSwitchWithReturningAndCompletingCasesIsNotSplit()
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedMixedSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter out = arg("out", int[].class);
        MethodDefinition method = definition.method("eval", int.class, x, out).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < 1_500; index++) {
            builder.caseValue(index, index % 2 == 0 ? block(constantInt(index).ret()) : block(out.setElement(0, constantInt(index))));
        }
        method.body().append(builder.build()).append(constantInt(-1).ret());
        assertThat(switchHelpers(definition.build(), UNSPLIT_POLICY)).isEmpty();
    }

    @Test
    void testCompletingSwitchWritingLocalReadAfterwardsIsNotSplit()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedWritingSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantInt(-1));
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, block(result.set(constantInt(index * 3))));
        }
        method.body().append(builder.build()).append(result.ret());

        ClassModel model = definition.build();
        // splitting it would lose the writes, so it stays whole
        assertThat(switchHelpers(model, UNSPLIT_POLICY)).isEmpty();
        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        Method eval = definer.defineUnit(ClassCompiler.forTarget(definer.compilationTarget()).policy(UNSPLIT_POLICY).compileUnit(model)).primaryClass().getMethod("eval", int.class);
        assertThat(eval.invoke(null, 700)).isEqualTo(2_100);
    }

    @Test
    void testSwitchInMethodWithLabelIsNotSplit()
            throws ReflectiveOperationException
    {
        // a label after the switch would be unbound in the range helpers
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedLabelSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        CodeLabel done = method.body().label("done");
        method.body().append(IfStatement.builder().condition(x.lessThan(constantInt(0))).then(blockBuilder().jump(done).build()).build());
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, block(constantInt(index * 2).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());
        method.body().mark(done);
        method.body().ret(constantInt(-2));

        ClassModel model = definition.build();
        assertThat(switchHelpers(model, UNSPLIT_POLICY)).isEmpty();
        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        Method eval = definer.defineUnit(ClassCompiler.forTarget(definer.compilationTarget()).policy(UNSPLIT_POLICY).compileUnit(model)).primaryClass().getMethod("eval", int.class);
        assertThat(eval.invoke(null, -5)).isEqualTo(-2);
        assertThat(eval.invoke(null, 40)).isEqualTo(80);
    }

    @Test
    void testSwitchAfterForwardJumpOverAssignmentIsNotSplit()
            throws ReflectiveOperationException
    {
        // the jump skips `base = 2`, so the switch cannot assume it ran
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedForwardJumpSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter flag = arg("flag", boolean.class);
        MethodDefinition method = definition.method("eval", int.class, x, flag).access(PUBLIC, STATIC);
        Variable base = method.body().declare(int.class, "base");
        CodeLabel skip = method.body().label("skip");
        method.body().append(IfStatement.builder()
                .condition(flag)
                .then(blockBuilder().append(base.set(constantInt(1))).jump(skip).build())
                .build());
        method.body().append(base.set(constantInt(2)));
        method.body().mark(skip);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, block(base.add(constantInt(index)).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        ClassModel model = definition.build();
        assertThat(switchHelpers(model, UNSPLIT_POLICY)).isEmpty();
        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        Method eval = definer.defineUnit(ClassCompiler.forTarget(definer.compilationTarget()).policy(UNSPLIT_POLICY).compileUnit(model)).primaryClass().getMethod("eval", int.class, boolean.class);
        assertThat(eval.invoke(null, 10, true)).isEqualTo(11);
        assertThat(eval.invoke(null, 10, false)).isEqualTo(12);
    }

    @Test
    void testSwitchWhoseCasesThrowInTryFinallyIsSplitAsReturning()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedThrowingSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter out = arg("out", int[].class);
        MethodDefinition method = definition.method("eval", int.class, x, out).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, index % 2 == 0
                    ? block(TryCatch.builder()
                            .tryBlock(block(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject()))
                            .finallyBlock(block(out.setElement(0, constantInt(index))))
                            .build())
                    : block(constantInt(index).ret(), out.setElement(0, constantInt(-5))));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            Method eval = generated.getMethod("eval", int.class, int[].class);
            int[] out0 = new int[1];
            assertThatThrownBy(() -> eval.invoke(null, 400, out0)).cause().isInstanceOf(IllegalStateException.class);
            assertThat(out0[0]).isEqualTo(400);
            assertThat(eval.invoke(null, 401, out0)).isEqualTo(401);
        }
    }

    @Test
    void testCaseLoopsWithBreakAreSplit()
            throws ReflectiveOperationException
    {
        int cases = 1_500;
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedLoopSwitch")).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            WhileLoop.Builder loop = WhileLoop.builder();
            builder.caseValue(index, block(
                    loop.condition(BytecodeExpressions.constantTrue()).body(block(loop.breakLoop())).build(),
                    x.multiply(constantInt(index)).add(constantInt(index)).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(definition.build(), SPLITTING_POLICY)) {
            assertThat(generated.getMethod("eval", int.class).invoke(null, 700)).isEqualTo(700 * 700 + 700);
        }
    }

    @Test
    void testParameterSelectorIsReused()
            throws ReflectiveOperationException
    {
        int cases = 481;
        int[] baseKeys = {Integer.MIN_VALUE, Integer.MAX_VALUE - (cases - 1)};
        for (int baseIndex = 0; baseIndex < baseKeys.length; baseIndex++) {
            int baseKey = baseKeys[baseIndex];
            ClassDefinition definition = ClassDefinition.define(
                            ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedReusedParameterSwitch_" + baseIndex))
                    .access(PUBLIC, FINAL);
            Parameter x = arg("x", int.class);
            MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
            SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
            for (int offset = 0; offset < cases; offset++) {
                int key = baseKey + offset;
                builder.caseValue(key, block(x.multiply(constantInt(offset + 1)).add(constantInt(offset)).ret()));
            }
            builder.defaultCase(block(constantInt(-1).ret()));
            method.body().append(builder.build());

            // Each range helper receives the selector once.
            List<Class<?>> classes = defineNominalAndHidden(
                    definition.build(),
                    SINGLE_LEVEL_POLICY,
                    unit -> assertSwitchHelperDescriptors(unit, "eval", "(I)I"));
            for (Class<?> generated : classes) {
                Method eval = generated.getMethod("eval", int.class);
                for (int offset = 0; offset < cases; offset += 17) {
                    int key = baseKey + offset;
                    assertThat(eval.invoke(null, key)).isEqualTo(key * (offset + 1) + offset);
                }
                int maxKey = baseKey + cases - 1;
                assertThat(eval.invoke(null, baseKey)).isEqualTo(baseKey);
                assertThat(eval.invoke(null, maxKey)).isEqualTo(maxKey * cases + (cases - 1));
                if (baseKey > Integer.MIN_VALUE) {
                    assertThat(eval.invoke(null, baseKey - 1)).isEqualTo(-1);
                }
                if (maxKey < Integer.MAX_VALUE) {
                    assertThat(eval.invoke(null, maxKey + 1)).isEqualTo(-1);
                }
            }
        }
    }

    @Test
    void testLocalVariableSelectors()
            throws ReflectiveOperationException
    {
        int cases = 513;

        // Top-level local variable read by cases is reused directly.
        ClassDefinition readOnlyDef = ClassDefinition.define(
                        ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedReadOnlyLocalSelectorSwitch"))
                .access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition readOnlyMethod = readOnlyDef.method("eval", int.class, x).access(PUBLIC, STATIC);
        Variable selector = readOnlyMethod.body().declare("selector", x.add(constantInt(1)));
        SwitchStatement.Builder readOnlyBuilder = SwitchStatement.builder().expression(selector);
        for (int index = 0; index < cases; index++) {
            readOnlyBuilder.caseValue(index, block(selector.multiply(constantInt(2)).add(constantInt(index)).ret()));
        }
        readOnlyBuilder.defaultCase(block(constantInt(-1).ret()));
        readOnlyMethod.body().append(readOnlyBuilder.build());

        for (Class<?> generated : defineNominalAndHidden(
                readOnlyDef.build(),
                SINGLE_LEVEL_POLICY,
                unit -> assertSwitchHelperDescriptors(unit, "eval", "(I)I"))) {
            Method eval = generated.getMethod("eval", int.class);
            assertThat(eval.invoke(null, 99)).isEqualTo(100 * 2 + 100);
            assertThat(eval.invoke(null, -2)).isEqualTo(-1);
        }

        // Top-level local variable written inside cases is also reused directly; each helper gets its own state copy.
        ClassDefinition writtenDef = ClassDefinition.define(
                        ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedWrittenLocalSelectorSwitch"))
                .access(PUBLIC, FINAL);
        Parameter y = arg("y", int.class);
        MethodDefinition writtenMethod = writtenDef.method("eval", int.class, y).access(PUBLIC, STATIC);
        Variable mutable = writtenMethod.body().declare("mutable", y);
        SwitchStatement.Builder writtenBuilder = SwitchStatement.builder().expression(mutable);
        for (int index = 0; index < cases; index++) {
            writtenBuilder.caseValue(index, block(mutable.set(mutable.add(constantInt(index + 10))), mutable.multiply(constantInt(3)).ret()));
        }
        writtenBuilder.defaultCase(block(constantInt(-1).ret()));
        writtenMethod.body().append(writtenBuilder.build());

        for (Class<?> generated : defineNominalAndHidden(
                writtenDef.build(),
                SINGLE_LEVEL_POLICY,
                unit -> assertSwitchHelperDescriptors(unit, "eval", "(I)I"))) {
            Method eval = generated.getMethod("eval", int.class);
            for (int key = 0; key < cases; key += 29) {
                assertThat(eval.invoke(null, key)).isEqualTo((key + key + 10) * 3);
            }
            assertThat(eval.invoke(null, -1)).isEqualTo(-1);
            assertThat(eval.invoke(null, cases)).isEqualTo(-1);
        }

        // Local assigned only inside branches (not at top level) falls back to a top-level copy so the switch still splits.
        ClassDefinition branchedDef = ClassDefinition.define(
                        ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedBranchAssignedSelectorSwitch"))
                .access(PUBLIC, FINAL);
        Parameter z = arg("z", int.class);
        Parameter flag = arg("flag", boolean.class);
        MethodDefinition branchedMethod = branchedDef.method("eval", int.class, z, flag).access(PUBLIC, STATIC);
        Variable branchKey = branchedMethod.body().declare(int.class, "branchKey");
        branchedMethod.body().append(IfStatement.builder()
                .condition(flag)
                .then(block(branchKey.set(z)))
                .otherwise(block(branchKey.set(z.add(constantInt(1)))))
                .build());
        SwitchStatement.Builder branchedBuilder = SwitchStatement.builder().expression(branchKey);
        for (int index = 0; index < cases; index++) {
            branchedBuilder.caseValue(index, block(constantInt(index * 5 + 3).ret()));
        }
        branchedBuilder.defaultCase(block(constantInt(-1).ret()));
        branchedMethod.body().append(branchedBuilder.build());

        for (Class<?> generated : defineNominalAndHidden(
                branchedDef.build(),
                SINGLE_LEVEL_POLICY,
                unit -> assertSwitchHelperDescriptors(unit, "eval", "(I)I"))) {
            Method eval = generated.getMethod("eval", int.class, boolean.class);
            assertThat(eval.invoke(null, 100, true)).isEqualTo(100 * 5 + 3);
            assertThat(eval.invoke(null, 100, false)).isEqualTo(101 * 5 + 3);
            assertThat(eval.invoke(null, -1, true)).isEqualTo(-1);
            assertThat(eval.invoke(null, -1, false)).isEqualTo(3);
        }
    }

    @Test
    void testReusedSelectorParameterNameCollision()
            throws ReflectiveOperationException
    {
        // Parameters `x` and `x2` plus a local also named `x` would collide on `x2` without skipping used names.
        int cases = 513;
        ClassDefinition definition = ClassDefinition.define(
                        ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + ".GeneratedParameterCollisionSwitch"))
                .access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        Parameter x2 = arg("x2", int.class);
        MethodDefinition method = definition.method("eval", int.class, x, x2).access(PUBLIC, STATIC);
        Variable localX = method.body().declare("x", x.add(x2));
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index, block(x.add(x2).add(localX).add(constantInt(index)).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());

        for (Class<?> generated : defineNominalAndHidden(
                definition.build(),
                SINGLE_LEVEL_POLICY,
                unit -> assertSwitchHelperDescriptors(unit, "eval", "(III)I"))) {
            Method eval = generated.getMethod("eval", int.class, int.class);
            assertThat(eval.invoke(null, 42, 7)).isEqualTo(42 + 7 + (42 + 7) + 42);
            assertThat(eval.invoke(null, -1, 7)).isEqualTo(-1);
        }
    }

    @Test
    void testSwitchEstimateReflectsKeySpan()
            throws ReflectiveOperationException
    {
        int cases = 200;
        ClassModel strideOne = constantReturningSwitch(cases, 1, "GeneratedStrideOneSwitch");
        ClassModel strideTwo = constantReturningSwitch(cases, 2, "GeneratedStrideTwoSwitch");

        // Trigger budget is 6,600 (= 3 * 2,200). Stride-1 tableswitch estimates to ~6,054 (unsplit)
        // while stride-2 tableswitch estimates to ~7,646 (split), pinning the 4 * span term.
        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(2_200)
                .build();
        assertThat(switchHelpers(strideOne, policy)).isEmpty();
        assertThat(switchHelpers(strideTwo, policy)).isNotEmpty();

        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        Method strideOneEval = definer.defineUnit(ClassCompiler.forTarget(definer.compilationTarget()).policy(policy).compileUnit(strideOne))
                .primaryClass()
                .getMethod("eval", int.class);
        Method strideTwoEval = definer.defineUnit(ClassCompiler.forTarget(definer.compilationTarget()).policy(policy).compileUnit(strideTwo))
                .primaryClass()
                .getMethod("eval", int.class);
        assertThat(strideOneEval.invoke(null, 50)).isEqualTo(100_050);
        assertThat(strideOneEval.invoke(null, cases)).isEqualTo(-1);
        assertThat(strideTwoEval.invoke(null, 50 * 2)).isEqualTo(100_050);
        assertThat(strideTwoEval.invoke(null, 50 * 2 + 1)).isEqualTo(-1);
    }

    @Test
    void testSparseSwitchNearHugeMethodLimitSplitsUnderDefaultPolicy()
            throws ReflectiveOperationException
    {
        int cases = 700;
        ClassModel dense = constantReturningSwitch(cases, 1, "GeneratedDense700Switch");
        ClassModel sparse = constantReturningSwitch(cases, 10, "GeneratedSparse700Switch");

        StandardClassDefiner definer = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        CompiledUnit denseUnit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(dense);
        CompiledUnit sparseUnit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(sparse);

        // Dense 700-case tableswitch fits under the default target in one method; sparse 700-case
        // lookupswitch would exceed HugeMethodLimit without range splitting.
        assertThat(denseUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .noneMatch(name -> name.contains("$switch$"));
        assertThat(sparseUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .anyMatch(name -> name.contains("$switch$"));
        assertThat(denseUnit.report().classes().stream().flatMap(classInfo -> classInfo.methods().stream()))
                .allSatisfy(info -> assertThat(info.codeBytes()).isLessThanOrEqualTo(denseUnit.report().policy().targetMethodCodeLimit()));
        assertThat(sparseUnit.report().classes().stream().flatMap(classInfo -> classInfo.methods().stream()))
                .allSatisfy(info -> assertThat(info.codeBytes()).isLessThanOrEqualTo(sparseUnit.report().policy().targetMethodCodeLimit()));

        Method denseEval = definer.defineUnit(denseUnit).primaryClass().getMethod("eval", int.class);
        Method sparseEval = definer.defineUnit(sparseUnit).primaryClass().getMethod("eval", int.class);
        assertThat(denseEval.invoke(null, 350)).isEqualTo(100_350);
        assertThat(denseEval.invoke(null, -1)).isEqualTo(-1);
        assertThat(sparseEval.invoke(null, 350 * 10)).isEqualTo(100_350);
        assertThat(sparseEval.invoke(null, 350 * 10 + 1)).isEqualTo(-1);
    }

    private static ClassModel constantReturningSwitch(int cases, int stride, String name)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + "." + name)).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index * stride, block(constantInt(index + 100_000).ret()));
        }
        builder.defaultCase(block(constantInt(-1).ret()));
        method.body().append(builder.build());
        return definition.build();
    }

    private static void assertSwitchHelperDescriptors(CompiledUnit unit, String methodName, String expectedDescriptor)
    {
        CodeModel code = findMethodCode(unit, methodName);
        assertThat(code.elementList().stream()
                .filter(InvokeInstruction.class::isInstance)
                .map(InvokeInstruction.class::cast)
                .filter(invoke -> invoke.name().stringValue().contains("$switch$"))
                .toList())
                .isNotEmpty()
                .allSatisfy(invoke -> assertThat(invoke.type().stringValue()).isEqualTo(expectedDescriptor));
    }

    private static CodeModel findMethodCode(CompiledUnit unit, String methodName)
    {
        for (ClassDesc type : unit.types()) {
            for (MethodModel method : ClassFile.of().parse(unit.classfile(type)).methods()) {
                if (method.methodName().equalsString(methodName)) {
                    return method.code().orElseThrow();
                }
            }
        }
        throw new AssertionError("Method not found: " + methodName);
    }

    private static ClassModel returningSwitch(int cases, Function<Parameter, CodeBlock> defaultCase, String name)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(TestSwitchRangeSplitting.class.getPackageName() + "." + name)).access(PUBLIC, FINAL);
        Parameter x = arg("x", int.class);
        MethodDefinition method = definition.method("eval", int.class, x).access(PUBLIC, STATIC);
        SwitchStatement.Builder builder = SwitchStatement.builder().expression(x);
        for (int index = 0; index < cases; index++) {
            builder.caseValue(index * 7, block(x.multiply(constantInt(index)).add(constantInt(index)).ret()));
        }
        builder.defaultCase(defaultCase.apply(x));
        method.body().append(builder.build());
        return definition.build();
    }

    private static List<String> switchHelpers(ClassModel model, CompilationPolicy policy)
    {
        return ClassCompiler.forTarget(HiddenClassDefiner.builder(MethodHandles.lookup()).build().compilationTarget())
                .policy(policy)
                .compileUnit(model)
                .report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name)
                .filter(name -> name.contains("$switch$"))
                .toList();
    }

    // Defines the model on both targets, checking each target's own compilation produced range helpers.
    private static List<Class<?>> defineNominalAndHidden(ClassModel model, CompilationPolicy policy)
    {
        return defineNominalAndHidden(model, policy, _ -> {});
    }

    private static List<Class<?>> defineNominalAndHidden(ClassModel model, CompilationPolicy policy, Consumer<CompiledUnit> inspect)
    {
        List<Class<?>> classes = new ArrayList<>();
        StandardClassDefiner nominal = StandardClassDefiner.builder(TestSwitchRangeSplitting.class.getClassLoader()).build();
        CompiledUnit nominalUnit = ClassCompiler.forTarget(nominal.compilationTarget()).policy(policy).compileUnit(model);
        assertHasSwitchHelper(nominalUnit);
        inspect.accept(nominalUnit);
        classes.add(nominal.defineUnit(nominalUnit).primaryClass());
        HiddenClassDefiner hidden = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit hiddenUnit = ClassCompiler.forTarget(hidden.compilationTarget()).policy(policy).compileUnit(model);
        assertHasSwitchHelper(hiddenUnit);
        inspect.accept(hiddenUnit);
        classes.add(hidden.defineUnit(hiddenUnit).primaryClass());
        return classes;
    }

    private static void assertHasSwitchHelper(CompiledUnit unit)
    {
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .anyMatch(name -> name.contains("$switch$"));
    }
}
