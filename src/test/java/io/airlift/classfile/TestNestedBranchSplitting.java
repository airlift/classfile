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
import java.lang.classfile.CodeElement;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.inlineIf;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.constant.ConstantDescs.CD_Throwable;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestNestedBranchSplitting
{
    private static final int CHANNELS = 7;
    private static final CompilationPolicy SMALL_SPLITTING_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .hardMethodCodeLimit(1_000)
            .build();
    private static final CompilationPolicy WARNING_POLICY = CompilationPolicy.builder()
            .targetMethodCodeLimit(100)
            .hardMethodCodeLimit(65_535)
            .build();

    @Test
    void testNestedTernaryDispatcherSplits()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedNestedBranchDispatcher");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);

        Parameter result = arg("result", int[].class);
        ArrayList<Parameter> channels = new ArrayList<>();
        for (int channel = 0; channel < CHANNELS; channel++) {
            channels.add(arg("channel" + channel, Object.class));
        }
        ArrayList<Parameter> parameters = new ArrayList<>();
        parameters.add(result);
        parameters.addAll(channels);
        MethodDefinition invoke = definition.method("invoke", void.class, parameters.toArray(Parameter[]::new)).access(PUBLIC, STATIC);
        AtomicInteger nextLeaf = new AtomicInteger();
        invoke.body().append(dispatcher(definition, result, channels, 0, nextLeaf)).ret();
        assertThat(nextLeaf).hasValue(2_187);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        assertThat(defined.primaryClass().isHidden()).isTrue();
        MethodType methodType = MethodType.methodType(void.class, int[].class, Object.class, Object.class, Object.class, Object.class, Object.class, Object.class, Object.class);
        MethodHandle dispatcher = defined.primaryLookup().orElseThrow().findStatic(defined.primaryClass(), "invoke", methodType);

        int[] selected = new int[1];
        dispatcher.invokeExact(selected, (Object) "value", (Object) 1, (Object) 2L, (Object) "value", (Object) 1, (Object) 2L, (Object) "value");
        assertThat(selected[0]).isEqualTo(baseThreeIndex(0, 1, 2, 0, 1, 2, 0));

        assertThatThrownBy(() -> dispatcher.invokeWithArguments(selected, new Object(), 1, 2L, "value", 1, 2L, "value"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("unsupported value");
    }

    @Test
    void testNestedBranchHelperUsesHiddenReceiver()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedNestedReceiverDispatcher");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition selected = definition.field("selected", int.class).access(PRIVATE).build();

        Parameter selector = arg("selector", int.class);
        MethodDefinition select = definition.method("select", int.class, selector).access(PUBLIC);
        AtomicInteger nextLeaf = new AtomicInteger();
        select.body()
                .append(fieldDispatcher(select.thisVariable(), selected, selector, 0, 5, nextLeaf))
                .ret(select.thisVariable().getField(selected));
        assertThat(nextLeaf).hasValue(243);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SMALL_SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(ClassFile.of().parse(unit.classfile(unit.primaryType())).methods().stream()
                .filter(method -> method.methodName().stringValue().contains("$branches$")))
                .isNotEmpty()
                .allSatisfy(method -> {
                    assertThat(method.flags().flags()).doesNotContain(STATIC);
                    assertThat(method.methodTypeSymbol().parameterList()).doesNotContain(unit.primaryType());
                });

        DefinedUnit defined = definer.defineUnit(unit);
        Object instance = defined.primaryClass().getConstructor().newInstance();
        MethodHandle selectMethod = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "select", MethodType.methodType(int.class, int.class));
        assertThat((int) selectMethod.invoke(instance, 0)).isEqualTo(baseThreeIndex(0, 2, 2, 2, 2));
    }

    @Test
    void testNestedBranchesWithSingleOuterWriteSplit()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedLocalWriteDispatcher");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter selector = arg("selector", int.class);
        MethodDefinition select = definition.method("select", int.class, selector).access(PUBLIC, STATIC);
        Variable selected = select.body().declare("selected", constantInt(0));
        AtomicInteger nextLeaf = new AtomicInteger();
        select.body()
                .append(localDispatcher(selected, selector, 0, 5, nextLeaf))
                .ret(selected);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SMALL_SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle method = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "select", MethodType.methodType(int.class, int.class));
        assertThat((int) method.invokeExact(0)).isEqualTo(baseThreeIndex(0, 2, 2, 2, 2));
        assertThat((int) method.invokeExact(10)).isEqualTo(baseThreeIndex(1, 2, 2, 2, 2));
        assertThat((int) method.invokeExact(99)).isEqualTo(baseThreeIndex(2, 2, 2, 2, 2));
    }

    @Test
    void testIneligibleIfTreeStaysWholeWithHugeMethodWarning()
            throws Throwable
    {
        CompiledUnit unit = compileCaseUnit("IneligibleTryBranches", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(-1));
            Statement chain = block();
            for (int index = 39; index >= 0; index--) {
                long value = index * 11L;
                TryCatch tryBranch = TryCatch.builder()
                        .tryBlock(result.set(constantLong(value)))
                        .catching(CD_Throwable, "ignored", (body, _) -> body.append(result.set(constantLong(-2))))
                        .build();
                chain = IfStatement.builder()
                        .condition(input.equal(constantLong(index)))
                        .then(tryBranch)
                        .otherwise(chain)
                        .build();
            }
            method.body().append(chain).ret(result);
        }, WARNING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isEmpty();
        assertThat(unit.report().warnings())
                .anySatisfy(warning -> assertThat(warning.category()).isEqualTo(CompilationWarning.Category.HUGE_METHOD));

        MethodHandle method = defineEvaluate(unit);
        assertThat((long) method.invokeExact(0L)).isEqualTo(0L);
        assertThat((long) method.invokeExact(25L)).isEqualTo(275L);
        assertThat((long) method.invokeExact(99L)).isEqualTo(-1L);
    }

    @Test
    void testSearchedCaseTreeWritingLocalSplits()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        CompiledUnit unit = compileCaseUnit("CaseTreeWritingLocal", (method, input) -> writeCaseResult(method, input, tree));
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertCaseEvaluates(unit, tree);
    }

    @Test
    void testLargerSearchedCaseTreeWritingLocalSplitsAndShards()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 6);
        CompiledUnit unit = compileCaseUnit("LargerCaseTreeWritingLocal", (method, input) -> writeCaseResult(method, input, tree));
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));
        assertAllMethodsWithinTarget(unit);
        assertCaseEvaluates(unit, tree);
    }

    @Test
    void testSearchedCaseTreeWithEarlyReturnsSplits()
            throws Throwable
    {
        CaseNode tree = caseTree(6, 5);
        CompiledUnit unit = compileCaseUnit("CaseTreeWithEarlyReturns", (method, input) -> method.body().append(earlyReturnCase(tree, input)));
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertCaseEvaluates(unit, tree);
    }

    @Test
    void testFlatSearchedCaseChainsSplit()
            throws Throwable
    {
        CaseNode smallChain = caseTree(256, 1);
        CompiledUnit smallUnit = compileCaseUnit("FlatCaseChain256", (method, input) -> writeCaseResult(method, input, smallChain), SMALL_SPLITTING_POLICY);
        assertThat(helperMethods(smallUnit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(smallUnit);
        assertCaseEvaluates(smallUnit, smallChain);

        CaseNode largeChain = caseTree(2_000, 1);
        CompiledUnit largeUnit = compileCaseUnit("FlatCaseChain2000", (method, input) -> writeCaseResult(method, input, largeChain));
        assertThat(helperMethods(largeUnit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(largeUnit);
        assertCaseEvaluates(largeUnit, largeChain);
    }

    @Test
    void testFlatSearchedCaseChainCoarsensAndEnforcesContinuationLimit()
            throws Throwable
    {
        // At SMALL_SPLITTING_POLICY (region budget 200, hard budget 900), 1,500 clauses exceed
        // 256 helpers at the initial region budget and must coarsen within the hard budget.
        CaseNode coarsenedTree = caseTree(1_500, 1);
        CompiledUnit coarsened = compileCaseUnit("FlatCaseChainCoarsened", (method, input) -> writeCaseResult(method, input, coarsenedTree), SMALL_SPLITTING_POLICY);
        assertThat(helperMethods(coarsened, "$branches$"))
                .hasSizeBetween(1, 256);
        assertCaseEvaluates(coarsened, coarsenedTree);

        // Disable coarsening (regionBudget >= continuationHardEstimateBudget) so chunk counts are exact.
        CompilationPolicy exactChunkPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(200)
                .hardMethodCodeLimit(400)
                .build();
        int regionBudget = Math.max(64, exactChunkPolicy.targetMethodCodeLimit() * StatementPlanner.REGION_ESTIMATE_TO_CODE_BUDGET_RATIO);
        Parameter probeInput = arg("input", long.class);
        Variable probeResult = CodeBlock.blockBuilder().declare("result", constantLong(-1));
        IfStatement sampleClause = IfStatement.builder()
                .condition(probeInput.equal(constantLong(1_000)))
                .then(probeResult.set(constantLong(7_000)))
                .build();
        int clauseEstimate = ExpressionPlanner.IF_CLAUSE_ESTIMATE +
                ExpressionPlanner.estimate(sampleClause.condition()) +
                ExpressionPlanner.estimate(sampleClause.ifTrue());
        int clausesPerChunk = Math.max(1, regionBudget / clauseEstimate);

        // 257 chunks require 256 helpers (chunk 0 stays inline) and must succeed.
        int exactBoundaryClauses = 257 * clausesPerChunk;
        CompiledUnit boundary = compileCaseUnit("FlatCaseChainExact256Helpers", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(-1));
            method.body().append(flatEqualityChain(input, result, exactBoundaryClauses)).ret(result);
        }, exactChunkPolicy);
        assertThat(helperMethods(boundary, "$branches$")).hasSize(256);
        MethodHandle evaluate = defineEvaluate(boundary);
        assertThat((long) evaluate.invokeExact(0L)).isEqualTo(0L);
        assertThat((long) evaluate.invokeExact((long) (exactBoundaryClauses - 1))).isEqualTo((exactBoundaryClauses - 1) * 7L);
        assertThat((long) evaluate.invokeExact((long) exactBoundaryClauses)).isEqualTo(-1L);

        // One more clause creates a 258th chunk (257 helpers), exceeding the 256-helper limit.
        assertThatThrownBy(() -> compileCaseUnit("FlatCaseChainExceeds256Helpers", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(-1));
            method.body().append(flatEqualityChain(input, result, exactBoundaryClauses + 1)).ret(result);
        }, exactChunkPolicy))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("would create 257 continuation helpers")
                .hasMessageContaining("256");
    }

    @Test
    void testPartialBranchChainExtractionKeepsWorkingChunks()
            throws Throwable
    {
        CompiledUnit unit = compileCaseUnit("PartialBranchChain", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(-1));
            Statement chain = block();
            for (int index = 59; index >= 0; index--) {
                Statement arm;
                if (index == 10) {
                    arm = TryCatch.builder()
                            .tryBlock(result.set(constantLong(10 * 7L)))
                            .catching(CD_Throwable, "ignored", (body, _) -> body.append(result.set(constantLong(-2))))
                            .build();
                }
                else {
                    arm = result.set(constantLong(index * 7L));
                }
                chain = IfStatement.builder()
                        .condition(input.equal(constantLong(index)))
                        .then(arm)
                        .otherwise(chain)
                        .build();
            }
            method.body().append(chain).ret(result);
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        MethodHandle evaluate = defineEvaluate(unit);
        assertThat((long) evaluate.invokeExact(0L)).isEqualTo(0L);
        assertThat((long) evaluate.invokeExact(10L)).isEqualTo(70L);
        assertThat((long) evaluate.invokeExact(59L)).isEqualTo(413L);
        assertThat((long) evaluate.invokeExact(99L)).isEqualTo(-1L);
    }

    @Test
    void testLargeChainWithBlockerNearEndAndMiddleShrinksAroundBlocker()
            throws Throwable
    {
        for (int blockerIndex : new int[] {30, 58}) {
            // Single-output chain where every arm is under branchBudget (~44 KB unsplit total)
            // so a single try/catch blocker must not leave earlier arms inline and exceed targets.
            CompiledUnit outputUnit = compileCaseUnit("LargeChainOutputBlocker" + blockerIndex, (method, input) -> {
                Variable result = method.body().declare("result", constantLong(-1));
                Statement chain = block();
                for (int index = 59; index >= 0; index--) {
                    CodeBlock.Builder arm = CodeBlock.blockBuilder();
                    arm.append(result.set(constantLong(index)));
                    for (int step = 0; step < 90; step++) {
                        arm.append(result.set(result.add(input.add(constantLong(step)))));
                    }
                    Statement body = index == blockerIndex
                            ? TryCatch.builder()
                              .tryBlock(arm.build())
                              .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(result.set(constantLong(-2))))
                              .build()
                            : arm.build();
                    chain = IfStatement.builder()
                            .condition(input.equal(constantLong(index)))
                            .then(body)
                            .otherwise(chain)
                            .build();
                }
                method.body().append(chain).ret(result);
            });
            assertThat(helperMethods(outputUnit, "$branches$")).isNotEmpty();
            assertAllMethodsWithinTarget(outputUnit);
            MethodHandle evaluate = defineEvaluate(outputUnit);
            long stepSum = 89L * 90L / 2L;
            assertThat((long) evaluate.invokeExact(0L)).isEqualTo(stepSum);
            assertThat((long) evaluate.invokeExact((long) blockerIndex)).isEqualTo(blockerIndex + 90L * blockerIndex + stepSum);
            assertThat((long) evaluate.invokeExact(59L)).isEqualTo(59L + 90L * 59L + stepSum);
            assertThat((long) evaluate.invokeExact(99L)).isEqualTo(-1L);

            // Void side-effect chain with blocker exercises boolean-guarded prefix chunking as well.
            ClassDesc voidType = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".LargeChainVoidBlocker" + blockerIndex);
            ClassDefinition definition = ClassDefinition.define(voidType).access(PUBLIC, FINAL);
            Parameter input = arg("input", int.class);
            Parameter out = arg("out", long[].class);
            MethodDefinition run = definition.method("run", void.class, input, out).access(PUBLIC, STATIC);
            Statement voidChain = block();
            for (int index = 59; index >= 0; index--) {
                CodeBlock.Builder arm = CodeBlock.blockBuilder();
                arm.append(out.setElement(0, constantLong(index)));
                for (int step = 0; step < 80; step++) {
                    arm.append(out.setElement(0, out.getElement(0).add(constantLong(step))));
                }
                Statement body = index == blockerIndex
                        ? TryCatch.builder()
                          .tryBlock(arm.build())
                          .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(out.setElement(0, constantLong(-2))))
                          .build()
                        : arm.build();
                voidChain = IfStatement.builder()
                        .condition(input.equal(constantInt(index)))
                        .then(body)
                        .otherwise(voidChain)
                        .build();
            }
            run.body().append(voidChain).ret();
            HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
            CompiledUnit voidUnit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
            assertThat(helperMethods(voidUnit, "$branches$")).isNotEmpty();
            assertThat(helperMethods(voidUnit, "$branches$"))
                    .as("void blocker chain should extract boolean-guarded prefix helper")
                    .anyMatch(method -> method.type().returnType().equals(CD_boolean));
            assertAllMethodsWithinTarget(voidUnit);
            DefinedUnit defined = definer.defineUnit(voidUnit);
            MethodHandle runHandle = defined.primaryLookup().orElseThrow()
                    .findStatic(defined.primaryClass(), "run", MethodType.methodType(void.class, int.class, long[].class));
            long expectedDelta = 79L * 80L / 2L;
            long[] slot = {-1L};
            runHandle.invokeExact(0, slot);
            assertThat(slot[0]).isEqualTo(expectedDelta);
            runHandle.invokeExact(blockerIndex, slot);
            assertThat(slot[0]).isEqualTo(blockerIndex + expectedDelta);
            runHandle.invokeExact(59, slot);
            assertThat(slot[0]).isEqualTo(59L + expectedDelta);
        }
    }

    @Test
    void testMethodWithRawJumpFallsBackToReadOnlyBranchExtraction()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedRawJumpBranches");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        Parameter out = arg("out", long[].class);
        MethodDefinition evaluate = definition.method("evaluate", long.class, input, out).access(PUBLIC, STATIC);
        Variable base = evaluate.body().declare("base", constantLong(100));
        CodeLabel start = evaluate.body().label("start");
        evaluate.body()
                .jump(start)
                .mark(start);

        Statement chain = block();
        Variable liveWritten = evaluate.body().declare("liveWritten", constantLong(0));
        for (int index = 59; index >= 0; index--) {
            CodeBlock.Builder arm = CodeBlock.blockBuilder();
            if (index == 30) {
                arm.append(liveWritten.set(base.add(constantLong(index))));
                for (int step = 0; step < 85; step++) {
                    arm.append(liveWritten.set(liveWritten.add(base).add(constantLong(step))));
                }
                arm.append(out.setElement(0, liveWritten));
            }
            else {
                arm.append(out.setElement(0, base.add(constantLong(index))));
                for (int step = 0; step < 85; step++) {
                    arm.append(out.setElement(0, out.getElement(0).add(base).add(constantLong(step))));
                }
            }
            chain = IfStatement.builder()
                    .condition(input.equal(constantInt(index)))
                    .then(arm.build())
                    .otherwise(chain)
                    .build();
        }
        evaluate.body().append(chain).ret(out.getElement(0).add(liveWritten));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        // Raw jumps disable outer-write tracking, so only read-only (void / boolean-prefix) branch helpers may be extracted.
        assertThat(helperMethods(unit, "$branches$"))
                .allSatisfy(method -> assertThat(method.type().returnType()).isIn(CD_void, CD_boolean));
        assertAllMethodsWithinTarget(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle handle = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "evaluate", MethodType.methodType(long.class, int.class, long[].class));
        long expectedDelta = 85L * 100L + 84L * 85L / 2L;
        long[] slot = {-1L};
        assertThat((long) handle.invokeExact(0, slot)).isEqualTo(100L + expectedDelta);
        assertThat((long) handle.invokeExact(30, slot)).isEqualTo(2L * (130L + expectedDelta));
        assertThat((long) handle.invokeExact(59, slot)).isEqualTo(159L + expectedDelta);
    }

    @Test
    void testPrefixChunkDeclinesSyntheticConditionWithSetup()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedPrefixSyntheticSetup");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        Parameter out = arg("out", long[].class);
        MethodDefinition run = definition.method("run", void.class, input, out).access(PUBLIC, STATIC);
        Variable sideState = run.body().declare("sideState", constantLong(32));

        Statement chain = block();
        for (int index = 59; index >= 0; index--) {
            CodeBlock.Builder arm = CodeBlock.blockBuilder();
            if (index == 58) {
                // Blocker near the end forces prefix-chunk consideration for earlier clauses;
                // sideState is dead after clause 10 so only canRewriteValue blocks prefix extraction.
                arm.append(out.setElement(0, constantLong(60)));
                for (int step = 0; step < 80; step++) {
                    arm.append(out.setElement(0, out.getElement(0).add(constantLong(0))));
                }
                Statement blocker = TryCatch.builder()
                        .tryBlock(arm.build())
                        .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(out.setElement(0, constantLong(-2))))
                        .build();
                chain = IfStatement.builder()
                        .condition(input.equal(constantInt(index)))
                        .then(blocker)
                        .otherwise(chain)
                        .build();
                continue;
            }
            arm.append(out.setElement(0, constantLong(index)));
            for (int step = 0; step < 80; step++) {
                arm.append(out.setElement(0, out.getElement(0).add(constantLong(step))));
            }
            BytecodeExpression condition = index == 10
                    ? new SetupWritingCondition(sideState, input.equal(constantInt(index)))
                    : input.equal(constantInt(index));
            chain = IfStatement.builder()
                    .condition(condition)
                    .then(arm.build())
                    .otherwise(chain)
                    .build();
        }
        run.body().append(chain).ret();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertAllMethodsWithinTarget(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle handle = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "run", MethodType.methodType(void.class, int.class, long[].class));
        long[] slot = {-1L};
        handle.invokeExact(58, slot);
        assertThat(slot[0]).isEqualTo(60L);
        handle.invokeExact(0, slot);
        assertThat(slot[0]).isEqualTo(79L * 80L / 2L);
    }

    @Test
    void testPrefixChunkPreservesLiveWritesWhenRemainingArmsOverwrite()
            throws Throwable
    {
        // A 100-clause chain where every arm and the else assign `result`, one late arm contains a
        // try blocker that does not reference `result` (assigning `result` afterwards), and
        // `result` is read after the chain must not treat moved arms' writes as dead just because
        // the remaining arms overwrite `result`.
        for (boolean initializeResult : new boolean[] {true, false}) {
            String className = initializeResult
                    ? "PrefixChunkPreservesLiveWritesInitialized"
                    : "PrefixChunkPreservesLiveWritesUninitialized";
            CompiledUnit unit = compileCaseUnit(className, (method, input) -> {
                Variable result = initializeResult
                        ? method.body().declare("result", constantLong(-1))
                        : method.body().declare(long.class, "result");
                Statement chain = result.set(constantLong(9_999));
                for (int index = 99; index >= 0; index--) {
                    CodeBlock.Builder arm = blockBuilder();
                    arm.append(result.set(constantLong(index * 100L)));
                    for (int step = 0; step < 12; step++) {
                        arm.append(result.set(result.add(constantLong(step))));
                    }
                    Statement armStatement = arm.build();
                    if (index == 85) {
                        CodeBlock.Builder blocker = blockBuilder();
                        blocker.append(TryCatch.builder()
                                .tryBlock(invokeStatic(TestNestedBranchSplitting.class, "noop", void.class, input))
                                .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(invokeStatic(TestNestedBranchSplitting.class, "noop", void.class, constantLong(-85))))
                                .build());
                        blocker.append(armStatement);
                        armStatement = blocker.build();
                    }
                    chain = IfStatement.builder()
                            .condition(input.equal(constantLong(index)))
                            .then(armStatement)
                            .otherwise(chain)
                            .build();
                }
                method.body().append(chain).ret(result);
            });

            MethodHandle evaluate = defineEvaluate(unit);
            long stepSum = 11L * 12L / 2L;
            for (long candidate = -2; candidate <= 102; candidate++) {
                long expected = (candidate >= 0 && candidate < 100) ? candidate * 100L + stepSum : 9_999L;
                assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expected);
            }
        }
    }

    @Test
    void testChainWithMultiLocalExtractedElseStaysClean()
            throws Throwable
    {
        // A 240-clause chain whose ELSE writes 130 live ints read afterwards: once the large ELSE
        // is extracted into a helper, its multi-local call must keep the chain clean instead of
        // dirtying the tail and replacing every tiny arm with a 130-local call.
        int clauseCount = 240;
        int localCount = 130;
        BiConsumer<MethodDefinition, Parameter> body = (method, input) -> {
            Variable[] locals = new Variable[localCount];
            for (int index = 0; index < localCount; index++) {
                locals[index] = method.body().declare("v" + index, constantInt(index));
            }
            CodeBlock.Builder elseBlock = blockBuilder();
            for (int index = 0; index < localCount; index++) {
                elseBlock.append(locals[index].set(locals[index].add(constantInt(index + 1))));
            }
            Statement chain = elseBlock.build();
            for (int clause = clauseCount - 1; clause >= 0; clause--) {
                CodeBlock.Builder arm = blockBuilder();
                for (int step = 0; step < 4; step++) {
                    Variable target = locals[(clause + step) % localCount];
                    arm.append(target.set(target.add(constantInt(clause + step + 1))));
                }
                chain = IfStatement.builder()
                        .condition(input.equal(constantLong(clause)))
                        .then(arm.build())
                        .otherwise(chain)
                        .build();
            }
            method.body().append(chain);
            Variable sum = method.body().declare("sum", constantLong(0));
            for (int index = 0; index < localCount; index++) {
                method.body().append(sum.set(sum.add(locals[index].cast(long.class))));
            }
            method.body().ret(sum);
        };

        CompilationPolicy unsplitPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(65_535)
                .hardMethodCodeLimit(65_535)
                .build();
        CompiledUnit unsplitUnit = compileCaseUnit("MultiLocalExtractedElseUnsplit", body, unsplitPolicy);
        int unsplitMaxBytes = unsplitUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow();

        CompiledUnit unit = compileCaseUnit("MultiLocalExtractedElseClean", body);
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        int splitMaxBytes = unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow();
        assertThat(splitMaxBytes).isLessThanOrEqualTo(unsplitMaxBytes);

        MethodHandle evaluate = defineEvaluate(unit);
        long baseSum = (long) localCount * (localCount - 1L) / 2L;
        for (long clause : new long[] {0L, 120L, 239L}) {
            long expected = baseSum + 4L * clause + 10L;
            assertThat((long) evaluate.invokeExact(clause)).isEqualTo(expected);
        }
        long expectedElse = baseSum + (long) localCount * (localCount + 1L) / 2L;
        assertThat((long) evaluate.invokeExact(-1L)).isEqualTo(expectedElse);
        assertThat((long) evaluate.invokeExact(500L)).isEqualTo(expectedElse);
    }

    @Test
    void testPrefixChunkWithAllThrowingArmsRunsRemainderUnconditionally()
            throws Throwable
    {
        // When every moved prefix arm writes another local and throws, the prefix helper returns
        // void and runs unconditionally before the remainder so definite assignment of an
        // uninitialized result assigned in the remaining arms and else still succeeds.
        CompiledUnit unit = compileCaseUnit("PrefixChunkAllThrowingArms", (method, input) -> {
            Variable result = method.body().declare(long.class, "result");
            Variable scratch = method.body().declare("scratch", constantLong(0));
            Statement chain = result.set(constantLong(999));
            for (int index = 69; index >= 0; index--) {
                CodeBlock.Builder arm = blockBuilder();
                if (index < 50) {
                    arm.append(scratch.set(constantLong(index)));
                    for (int step = 0; step < 25; step++) {
                        arm.append(scratch.set(scratch.add(constantLong(step))));
                    }
                    arm.append(BytecodeExpressions.newInstance(IllegalArgumentException.class, constantString("bad:" + index)).throwObject());
                }
                else {
                    arm.append(result.set(constantLong(index * 10L)));
                    for (int step = 0; step < 10; step++) {
                        arm.append(result.set(result.add(constantLong(step))));
                    }
                }
                Statement armStatement = arm.build();
                if (index == 50) {
                    armStatement = TryCatch.builder()
                            .tryBlock(armStatement)
                            .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(result.set(constantLong(-50))))
                            .build();
                }
                chain = IfStatement.builder()
                        .condition(input.equal(constantLong(index)))
                        .then(armStatement)
                        .otherwise(chain)
                        .build();
            }
            method.body().append(chain).ret(result);
        });

        assertThat(helperMethods(unit, "$branches$"))
                .isNotEmpty()
                .anySatisfy(helper -> assertThat(helper.type().returnType()).isEqualTo(CD_void));

        MethodHandle evaluate = defineEvaluate(unit);
        long stepSum = 9L * 10L / 2L;
        assertThatThrownBy(() -> evaluate.invokeWithArguments(0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad:0");
        assertThatThrownBy(() -> evaluate.invokeWithArguments(49L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad:49");
        assertThat((long) evaluate.invokeExact(50L)).isEqualTo(500L + stepSum);
        assertThat((long) evaluate.invokeExact(65L)).isEqualTo(650L + stepSum);
        assertThat((long) evaluate.invokeExact(100L)).isEqualTo(999L);
    }

    @Test
    void testDeeplyNestedUnextractableArmsPlanLinearly()
            throws Throwable
    {
        // 25 nested if/else levels around an unextractable arm (reading a local assigned inside try/catch)
        // must reach BranchPlanner (which extracts an independent sibling arm) and reuse the planned
        // arm instead of re-planning exponentially (2^25).
        int nestingLevels = 25;
        CompiledUnit unit = compileCaseUnit("DeepUnextractableArms25", (method, input) -> {
            Variable uninitialized = method.body().declare(long.class, "fromTry");
            method.body().append(TryCatch.builder()
                    .tryBlock(uninitialized.set(input.add(constantLong(1))))
                    .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(uninitialized.set(constantLong(-1))))
                    .build());
            Variable result = method.body().declare("result", constantLong(0));
            CodeBlock.Builder leaf = CodeBlock.blockBuilder();
            leaf.append(result.set(uninitialized));
            for (int step = 0; step < 300; step++) {
                leaf.append(result.set(result.add(uninitialized).add(constantLong(step))));
            }
            Statement nested = leaf.build();
            for (int level = nestingLevels - 1; level >= 0; level--) {
                CodeBlock.Builder fallback = CodeBlock.blockBuilder();
                fallback.append(result.set(uninitialized.add(constantLong(level))));
                nested = IfStatement.builder()
                        .condition(input.greaterThanOrEqual(constantLong(level)))
                        .then(nested)
                        .otherwise(fallback.build())
                        .build();
            }
            CodeBlock.Builder extractableSibling = CodeBlock.blockBuilder();
            for (int step = 0; step < 120; step++) {
                extractableSibling.append(result.set(result.add(input).add(constantLong(step))));
            }
            Statement root = IfStatement.builder()
                    .condition(input.equal(constantLong(-100)))
                    .then(extractableSibling.build())
                    .otherwise(nested)
                    .build();
            method.body().append(root).ret(result);
        }, WARNING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(unit.report().warnings()).isNotEmpty();
        MethodHandle evaluate = defineEvaluate(unit);
        assertThat((long) evaluate.invokeExact(-100L)).isEqualTo(-12_000L + 119L * 120L / 2L);
        assertThat((long) evaluate.invokeExact(-1L)).isEqualTo(0L);
        long expectedLeaf = 301L * 101L + 299L * 300L / 2L;
        assertThat((long) evaluate.invokeExact(100L)).isEqualTo(expectedLeaf);
    }

    @Test
    void testNominalClassSingleOwnerOutputBranchSplits()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedNominalOwnerOutput");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition tag = definition.field("tag", int.class).access(PUBLIC, FINAL).build();
        Parameter tagParam = arg("tag", int.class);
        MethodDefinition ctor = definition.constructor(tagParam).access(PUBLIC);
        ctor.body().invokeSuperConstructor().append(ctor.thisVariable().setField(tag, tagParam)).ret();

        Parameter selector = arg("selector", int.class);
        Parameter first = arg("first", type);
        Parameter second = arg("second", type);
        MethodDefinition pick = definition.method("pick", type, selector, first, second).access(PUBLIC, STATIC);
        Variable chosen = pick.body().declare("chosen", first);
        Statement chain = block();
        for (int index = 39; index >= 0; index--) {
            chain = IfStatement.builder()
                    .condition(selector.equal(constantInt(index)))
                    .then(chosen.set(index % 2 == 0 ? first : second))
                    .otherwise(chain)
                    .build();
        }
        pick.body().append(chain).ret(chosen);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SMALL_SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        Object a = generated.getConstructor(int.class).newInstance(1);
        Object b = generated.getConstructor(int.class).newInstance(2);
        Method pickMethod = generated.getMethod("pick", int.class, generated, generated);
        assertThat(pickMethod.invoke(null, 0, a, b)).isSameAs(a);
        assertThat(pickMethod.invoke(null, 39, a, b)).isSameAs(b);
    }

    @Test
    void testDeeplyNestedIfsCompileOnSmallStack()
            throws Throwable
    {
        for (CompilationPolicy policy : List.of(CompilationPolicy.defaults(), SMALL_SPLITTING_POLICY)) {
            AtomicReference<CompiledUnit> compiled = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(null, () -> {
                try {
                    compiled.set(compileCaseUnit("DeepNestedIfs250_" + policy.targetMethodCodeLimit(), (method, input) -> {
                        Variable result = method.body().declare("result", constantLong(-1));
                        Statement nested = result.set(constantLong(250));
                        for (int depth = 249; depth >= 0; depth--) {
                            nested = IfStatement.builder()
                                    .condition(input.greaterThanOrEqual(constantLong(depth)))
                                    .then(nested)
                                    .otherwise(result.set(constantLong(depth)))
                                    .build();
                        }
                        method.body().append(nested).ret(result);
                    }, policy));
                }
                catch (Throwable error) {
                    failure.set(error);
                }
            }, "small-stack-planner", 512 * 1024);
            worker.start();
            worker.join();
            if (failure.get() != null) {
                throw failure.get();
            }
            if (policy.equals(SMALL_SPLITTING_POLICY)) {
                int callDepth = maxPhysicalCallDepth(compiled.get(), "evaluate");
                assertThat(callDepth).isPositive().isLessThanOrEqualTo(256);
            }
            MethodHandle evaluate = defineEvaluate(compiled.get());
            assertThat((long) evaluate.invokeExact(0L)).isEqualTo(1L);
            assertThat((long) evaluate.invokeExact(100L)).isEqualTo(101L);
            assertThat((long) evaluate.invokeExact(300L)).isEqualTo(250L);
        }
    }

    @Test
    void testUninitializedOutputAndDeadScratchLocalSplit()
            throws Throwable
    {
        CaseNode tree = caseTree(4, 3);
        CompiledUnit unit = compileCaseUnit("UninitializedOutputAndScratch", (method, input) -> {
            Variable result = method.body().declare(long.class, "result");
            Variable scratch = method.body().declare("scratch", constantLong(0));
            method.body()
                    .append(caseAssignmentsWithScratch(tree, input, result, scratch))
                    .ret(result);
        }, SMALL_SPLITTING_POLICY);
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertCaseEvaluates(unit, tree);
    }

    @Test
    void testElseIfChainWithoutFinalElsePreservesInitialValue()
            throws Throwable
    {
        int clauses = 400;
        CompiledUnit unit = compileCaseUnit("GeneratedNoElseCaseChain", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(-99));
            method.body().append(flatEqualityChain(input, result, clauses)).ret(result);
        }, SMALL_SPLITTING_POLICY);
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();

        MethodHandle method = defineEvaluate(unit);
        assertThat((long) method.invokeExact(0L)).isEqualTo(0L);
        assertThat((long) method.invokeExact(250L)).isEqualTo(1_750L);
        assertThat((long) method.invokeExact(399L)).isEqualTo(2_793L);
        assertThat((long) method.invokeExact(999L)).isEqualTo(-99L);
    }

    @Test
    void testMethodReassigningReceiverDeclinesBranchExtraction()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedReceiverReassignment");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition tag = definition.field("tag", int.class).access(PRIVATE, FINAL).build();

        Parameter initialTag = arg("tag", int.class);
        MethodDefinition constructor = definition.constructor(initialTag).access(PUBLIC);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(tag, initialTag))
                .ret();

        Parameter selector = arg("selector", int.class);
        Parameter other = arg("other", type);
        MethodDefinition evaluate = definition.method("evaluate", int.class, selector, other).access(PUBLIC);
        Variable receiver = evaluate.thisVariable();
        Variable result = evaluate.body().declare("result", constantInt(0));
        Statement chain = block();
        for (int index = 49; index >= 0; index--) {
            Statement arm = index == 25
                    ? receiver.set(other)
                    : result.set(constantInt(index));
            chain = IfStatement.builder()
                    .condition(selector.equal(constantInt(index)))
                    .then(arm)
                    .otherwise(chain)
                    .build();
        }
        evaluate.body().append(chain).ret(receiver.getField(tag).add(result));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(WARNING_POLICY)
                .compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isEmpty();

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        Constructor<?> ctor = generated.getConstructor(int.class);
        Object first = ctor.newInstance(10);
        Object second = ctor.newInstance(20);
        Method evaluateMethod = generated.getMethod("evaluate", int.class, generated);
        assertThat(evaluateMethod.invoke(first, 25, second)).isEqualTo(20);
        assertThat(evaluateMethod.invoke(first, 10, second)).isEqualTo(20);
        assertThat(evaluateMethod.invoke(first, 99, second)).isEqualTo(10);
    }

    @Test
    void testLoopReassigningReceiverDeclinesBranchExtraction()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedLoopReceiverReassignment");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition tag = definition.field("tag", int.class).access(PRIVATE, FINAL).build();

        Parameter initialTag = arg("tag", int.class);
        MethodDefinition constructor = definition.constructor(initialTag).access(PUBLIC);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(tag, initialTag))
                .ret();

        Parameter selector = arg("selector", int.class);
        Parameter other = arg("other", type);
        MethodDefinition evaluate = definition.method("evaluate", int.class, selector, other).access(PUBLIC);
        Variable receiver = evaluate.thisVariable();
        Variable total = evaluate.body().declare("total", constantInt(0));
        Variable matched = evaluate.body().declare("matched", constantFalse());

        CodeBlock.Builder init = blockBuilder();
        Variable iteration = init.declare("iteration", constantInt(0));
        CodeBlock.Builder loopBody = blockBuilder();
        Statement chain = block(total.set(total.add(receiver.getField(tag))), matched.set(constantFalse()));
        for (int index = 49; index >= 0; index--) {
            Statement arm = index == 25
                    ? block(receiver.set(other), matched.set(constantTrue()))
                    : block(total.set(total.add(constantInt(index))), matched.set(constantTrue()));
            chain = IfStatement.builder()
                    .condition(selector.equal(constantInt(index)))
                    .then(arm)
                    .otherwise(chain)
                    .build();
        }
        loopBody.append(chain);
        evaluate.body()
                .append(ForLoop.builder()
                        .initialize(init.build())
                        .condition(iteration.lessThan(constantInt(2)))
                        .update(iteration.increment())
                        .body(loopBody.build())
                        .build())
                .ret(inlineIf(matched, receiver.getField(tag).add(total), receiver.getField(tag)));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(WARNING_POLICY)
                .compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isEmpty();

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        Constructor<?> ctor = generated.getConstructor(int.class);
        Object first = ctor.newInstance(10);
        Object second = ctor.newInstance(20);
        Method evaluateMethod = generated.getMethod("evaluate", int.class, generated);
        assertThat(evaluateMethod.invoke(first, 25, second)).isEqualTo(20);
        assertThat(evaluateMethod.invoke(first, 5, second)).isEqualTo(20);
        assertThat(evaluateMethod.invoke(first, 99, second)).isEqualTo(10);
    }

    @Test
    void testMultiOutputSearchedCaseTreeInlinesSmallTail()
            throws Throwable
    {
        for (int depth : new int[] {5, 6}) {
            CaseNode tree = caseTree(5, depth);
            CompiledUnit unit = compileCaseUnit("MultiOutputCaseTreeDepth" + depth, (method, input) -> {
                Variable result = method.body().declare("result", constantLong(0));
                Variable wasNull = method.body().declare("wasNull", constantFalse());
                method.body()
                        .append(nullableCaseAssignments(tree, input, result, wasNull, false))
                        .ret(inlineIf(wasNull, constantLong(-1), result));
            });
            if (depth == 6) {
                assertThat(unit.types()).hasSizeGreaterThan(1);
            }
            assertThat(unit.report().classes())
                    .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));
            assertAllMethodsWithinTarget(unit);
            assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
            assertThat(helperMethods(unit, "$tail$")).isEmpty();
            assertNoArrayAllocations(unit);

            MethodHandle method = defineEvaluate(unit);
            for (long input : CASE_INPUTS) {
                assertThat((long) method.invokeExact(input)).isEqualTo(expectedNullableValue(evaluateCase(tree, input), -1L));
            }
        }
    }

    @Test
    void testMultiOutputSearchedCaseWithNontrivialVoidSuffixCreatesSingleTailHelper()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedMultiOutputVoidSuffix");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", long.class);
        Parameter outValues = arg("outValues", long[].class);
        Parameter outNulls = arg("outNulls", boolean[].class);
        MethodDefinition evaluate = definition.method("evaluate", void.class, input, outValues, outNulls).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantLong(0));
        Variable wasNull = evaluate.body().declare("wasNull", constantFalse());
        Variable adjusted = evaluate.body().declare(long.class, "adjusted");
        evaluate.body()
                .append(nullableCaseAssignments(tree, input, result, wasNull, false))
                .append(IfStatement.builder()
                        .condition(wasNull)
                        .then(block(
                                outNulls.setElement(0, constantTrue()),
                                outValues.setElement(0, constantLong(-1))))
                        .otherwise(block(
                                adjusted.set(result.add(constantLong(7))),
                                outNulls.setElement(0, constantFalse()),
                                outValues.setElement(0, adjusted)))
                        .build())
                .ret();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).hasSize(1);
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle method = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "evaluate", MethodType.methodType(void.class, long.class, long[].class, boolean[].class));
        long[] values = new long[1];
        boolean[] nulls = new boolean[1];
        for (long candidate : CASE_INPUTS) {
            method.invokeExact(candidate, values, nulls);
            long expected = evaluateCase(tree, candidate);
            boolean expectedNull = isNullCase(expected);
            assertThat(nulls[0]).isEqualTo(expectedNull);
            assertThat(values[0]).isEqualTo(expectedNull ? -1L : expected + 7L);
        }
    }

    @Test
    void testMultiOutputSearchedCaseWrappedInNestedCodeBlockUsesTailContinuation()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        CompiledUnit unit = compileCaseUnit("NestedBlockMultiOutputCase", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(0));
            Variable wasNull = method.body().declare("wasNull", constantFalse());
            CodeBlock.Builder nested = blockBuilder();
            Variable offset = nested.declare("offset", constantLong(10));
            nested.append(nullableCaseAssignments(tree, input, result, wasNull, false));
            Variable adjusted = nested.declare("adjusted", result.add(offset));
            nested.append(IfStatement.builder()
                    .condition(wasNull)
                    .then(result.set(constantLong(-1)))
                    .otherwise(result.set(adjusted.add(constantLong(5))))
                    .build());
            method.body()
                    .append(nested.build())
                    .ret(result);
        });
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).hasSize(1);
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        MethodHandle method = defineEvaluate(unit);
        for (long candidate : CASE_INPUTS) {
            long expected = evaluateCase(tree, candidate);
            assertThat((long) method.invokeExact(candidate)).isEqualTo(isNullCase(expected) ? -1L : expected + 15L);
        }
    }

    @Test
    void testMultiOutputSearchedCaseWithMixedEarlyReturnsSplits()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        CompiledUnit unit = compileCaseUnit("MixedEarlyReturnMultiOutputCase", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(0));
            Variable wasNull = method.body().declare("wasNull", constantFalse());
            method.body()
                    .append(nullableCaseAssignments(tree, input, result, wasNull, true))
                    .ret(inlineIf(wasNull, constantLong(-1), result));
        });
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        MethodHandle method = defineEvaluate(unit);
        for (long candidate : CASE_INPUTS) {
            long expected = evaluateCase(tree, candidate);
            long expectedResult = expected >= 0 && expected % 7 == 0
                    ? -777L
                    : expectedNullableValue(expected, -1L);
            assertThat((long) method.invokeExact(candidate)).isEqualTo(expectedResult);
        }
    }

    @Test
    void testUninitializedMultiOutputFlatElseIfChainSplits()
            throws Throwable
    {
        CaseNode tree = caseTree(1_500, 1);
        CompiledUnit unit = compileCaseUnit("UninitializedMultiOutputFlatChain", (method, input) -> {
            Variable result = method.body().declare(long.class, "result");
            Variable wasNull = method.body().declare(boolean.class, "wasNull");
            method.body()
                    .append(nullableCaseAssignments(tree, input, result, wasNull, false))
                    .ret(inlineIf(wasNull, constantLong(-1), result));
        });
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        MethodHandle method = defineEvaluate(unit);
        for (long candidate : new long[] {-1, 0, 1, 5, 100, 750, 1_499, 5_000}) {
            assertThat((long) method.invokeExact(candidate)).isEqualTo(expectedNullableValue(evaluateCase(tree, candidate), -1L));
        }
    }

    @Test
    void testMultiOutputSearchedCaseInsideForLoopSplitsAndHoistsCarrier()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedLoopPageProjection");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter inputs = arg("inputs", long[].class);
        Parameter outValues = arg("outValues", long[].class);
        Parameter outNulls = arg("outNulls", boolean[].class);
        MethodDefinition project = definition.method("project", void.class, inputs, outValues, outNulls).access(PUBLIC, STATIC);

        CodeBlock.Builder init = blockBuilder();
        Variable index = init.declare("index", constantInt(0));
        CodeBlock.Builder loopBody = blockBuilder();
        Variable input = loopBody.declare("input", inputs.getElement(index));
        Variable result = loopBody.declare("result", constantLong(0));
        Variable wasNull = loopBody.declare("wasNull", constantFalse());
        loopBody.append(partialNullCaseAssignments(tree, input, result, wasNull));
        loopBody.append(outValues.setElement(index, result));
        loopBody.append(outNulls.setElement(index, wasNull));
        project.body()
                .append(ForLoop.builder()
                        .initialize(init.build())
                        .condition(index.lessThan(inputs.length()))
                        .update(index.increment())
                        .body(loopBody.build())
                        .build())
                .ret();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);

        // Verify exactly one primitive array carrier is hoisted before the loop header and no helper allocates arrays.
        assertSingleHoistedPrimitiveArrayAllocation(unit, "project");

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle handle = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "project", MethodType.methodType(void.class, long[].class, long[].class, boolean[].class));
        // Interleave null-producing and non-null rows to verify carrier state never leaks across iterations.
        long[] batch = {19_000L, -3L, 19_000L, 0L, 1L, 5L, 30L, 1_000L, 1_561L, 5_000L, 7_811L};
        long[] actualValues = new long[batch.length];
        boolean[] actualNulls = new boolean[batch.length];
        handle.invokeExact(batch, actualValues, actualNulls);
        for (int i = 0; i < batch.length; i++) {
            long expected = evaluateCase(tree, batch[i]);
            boolean expectedNull = isNullCase(expected);
            assertThat(actualNulls[i]).isEqualTo(expectedNull);
            assertThat(actualValues[i]).isEqualTo(expectedNull ? 0L : expected);
        }
    }

    @Test
    void testHiddenClassMultiOutputCaseOutsideLoopUsesZeroAllocationTail()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 5);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedHiddenOutsideLoopTail");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition lastResult = definition.field("lastResult", long.class).access(PRIVATE).build();
        FieldDefinition lastNull = definition.field("lastNull", boolean.class).access(PRIVATE).build();

        Parameter input = arg("input", long.class);
        MethodDefinition evaluate = definition.method("evaluate", void.class, input).access(PUBLIC);
        Variable result = evaluate.body().declare("result", constantLong(0));
        Variable wasNull = evaluate.body().declare("wasNull", constantFalse());
        evaluate.body()
                .append(nullableCaseAssignments(tree, input, result, wasNull, false))
                .append(evaluate.thisVariable().setField(lastResult, result))
                .append(evaluate.thisVariable().setField(lastNull, wasNull))
                .ret();
        MethodDefinition getLastResult = definition.method("getLastResult", long.class).access(PUBLIC);
        getLastResult.body().ret(getLastResult.thisVariable().getField(lastResult));
        MethodDefinition getLastNull = definition.method("getLastNull", boolean.class).access(PUBLIC);
        getLastNull.body().ret(getLastNull.thisVariable().getField(lastNull));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).isEmpty();
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        Object instance = defined.primaryClass().getConstructor().newInstance();
        MethodHandle evalHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "evaluate", MethodType.methodType(void.class, long.class));
        MethodHandle resultHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "getLastResult", MethodType.methodType(long.class));
        MethodHandle nullHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "getLastNull", MethodType.methodType(boolean.class));
        for (long candidate : CASE_INPUTS) {
            evalHandle.invoke(instance, candidate);
            long expected = evaluateCase(tree, candidate);
            boolean expectedNull = isNullCase(expected);
            assertThat((boolean) nullHandle.invoke(instance)).isEqualTo(expectedNull);
            assertThat((long) resultHandle.invoke(instance)).isEqualTo(expectedNull ? 0L : expected);
        }
    }

    @Test
    void testHiddenClassMultiOutputCaseInsideLoopHoistsCarriersAndShards()
            throws Throwable
    {
        CaseNode tree = caseTree(5, 6);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedHiddenLoopMultiOutput");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);
        FieldDefinition lastResult = definition.field("lastResult", long.class).access(PRIVATE).build();
        FieldDefinition lastNull = definition.field("lastNull", boolean.class).access(PRIVATE).build();

        Parameter inputs = arg("inputs", long[].class);
        MethodDefinition evaluateAll = definition.method("evaluateAll", void.class, inputs).access(PUBLIC);
        CodeBlock.Builder init = blockBuilder();
        Variable index = init.declare("index", constantInt(0));
        CodeBlock.Builder loopBody = blockBuilder();
        Variable input = loopBody.declare("input", inputs.getElement(index));
        Variable result = loopBody.declare("result", constantLong(0));
        Variable wasNull = loopBody.declare("wasNull", constantFalse());
        loopBody.append(nullableCaseAssignments(tree, input, result, wasNull, false));
        loopBody.append(evaluateAll.thisVariable().setField(lastResult, result));
        loopBody.append(evaluateAll.thisVariable().setField(lastNull, wasNull));
        evaluateAll.body()
                .append(ForLoop.builder()
                        .initialize(init.build())
                        .condition(index.lessThan(inputs.length()))
                        .update(index.increment())
                        .body(loopBody.build())
                        .build())
                .ret();
        MethodDefinition getLastResult = definition.method("getLastResult", long.class).access(PUBLIC);
        getLastResult.body().ret(getLastResult.thisVariable().getField(lastResult));
        MethodDefinition getLastNull = definition.method("getLastNull", boolean.class).access(PUBLIC);
        getLastNull.body().ret(getLastNull.thisVariable().getField(lastNull));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));
        assertAllMethodsWithinTarget(unit);
        assertSingleHoistedPrimitiveArrayAllocation(unit, "evaluateAll");

        DefinedUnit defined = definer.defineUnit(unit);
        Object instance = defined.primaryClass().getConstructor().newInstance();
        MethodHandle evalHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "evaluateAll", MethodType.methodType(void.class, long[].class));
        MethodHandle resultHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "getLastResult", MethodType.methodType(long.class));
        MethodHandle nullHandle = defined.primaryLookup().orElseThrow()
                .findVirtual(defined.primaryClass(), "getLastNull", MethodType.methodType(boolean.class));
        for (long candidate : CASE_INPUTS) {
            evalHandle.invoke(instance, new long[] {candidate});
            long expected = evaluateCase(tree, candidate);
            boolean expectedNull = isNullCase(expected);
            assertThat((boolean) nullHandle.invoke(instance)).isEqualTo(expectedNull);
            assertThat((long) resultHandle.invoke(instance)).isEqualTo(expectedNull ? 0L : expected);
        }
    }

    @Test
    void testLoopWithRawJumpDeclinesCarrierAllocation()
            throws Throwable
    {
        CaseNode tree = caseTree(4, 3);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedRawJumpLoopNoCarriers");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter inputs = arg("inputs", long[].class);
        Parameter outputs = arg("outputs", long[].class);
        MethodDefinition run = definition.method("run", void.class, inputs, outputs).access(PUBLIC, STATIC);
        CodeLabel done = run.body().label("done");
        run.body().append(IfStatement.builder()
                .condition(inputs.length().equal(constantInt(0)))
                .then(blockBuilder().jump(done).build())
                .build());

        CodeBlock.Builder init = blockBuilder();
        Variable index = init.declare("index", constantInt(0));
        CodeBlock.Builder loopBody = blockBuilder();
        Variable input = loopBody.declare("input", inputs.getElement(index));
        Variable result = loopBody.declare("result", constantLong(0));
        Variable wasNull = loopBody.declare("wasNull", constantFalse());
        loopBody.append(nullableCaseAssignments(tree, input, result, wasNull, false));
        loopBody.append(outputs.setElement(index, inlineIf(wasNull, constantLong(-1), result)));
        run.body()
                .append(ForLoop.builder()
                        .initialize(init.build())
                        .condition(index.lessThan(inputs.length()))
                        .update(index.increment())
                        .body(loopBody.build())
                        .build())
                .mark(done)
                .ret();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(WARNING_POLICY)
                .compileUnit(definition.build());
        assertNoArrayAllocations(unit);

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle handle = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "run", MethodType.methodType(void.class, long[].class, long[].class));
        long[] batch = {-3, 0, 1, 5, 20, 100};
        long[] actual = new long[batch.length];
        handle.invokeExact(batch, actual);
        for (int i = 0; i < batch.length; i++) {
            assertThat(actual[i]).isEqualTo(expectedNullableValue(evaluateCase(tree, batch[i]), -1L));
        }
    }

    @Test
    void testWhileLoopMultiOutputCaseWithReferenceAndIncrementCarriers()
            throws Throwable
    {
        CaseNode tree = caseTree(4, 3);
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedWhileLoopCarriers");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter inputs = arg("inputs", long[].class);
        Parameter labels = arg("labels", String[].class);
        Parameter totals = arg("totals", long[].class);
        MethodDefinition run = definition.method("run", int.class, inputs, labels, totals).access(PUBLIC, STATIC);

        Variable index = run.body().declare("index", constantInt(0));
        Variable hits = run.body().declare("hits", constantInt(0));
        Variable narrowCount = run.body().declare(byte.class, "narrowCount");
        run.body().append(narrowCount.set(constantInt(0).cast(byte.class)));
        CodeBlock.Builder loopBody = blockBuilder();
        Variable input = loopBody.declare("input", inputs.getElement(index));
        Variable result = loopBody.declare("result", constantLong(0));
        Variable label = loopBody.declare("label", constantNull(String.class));
        loopBody.append(referenceAndIncrementCase(tree, input, result, label, hits, narrowCount));
        loopBody.append(totals.setElement(index, result));
        loopBody.append(labels.setElement(index, label));
        loopBody.append(index.increment());

        run.body()
                .append(WhileLoop.builder()
                        .condition(index.lessThan(inputs.length()))
                        .body(loopBody.build())
                        .build())
                .ret(hits.multiply(constantInt(1_000)).add(narrowCount.cast(int.class)));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SMALL_SPLITTING_POLICY)
                .compileUnit(definition.build());
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        // result is the primary return value; hits (int), narrowCount (byte), and label (String -> Object[])
        // are hoisted as 1-element typed array carriers outside the while loop.
        assertHoistedArrayAllocations(unit, "run", 2, 1);

        DefinedUnit defined = definer.defineUnit(unit);
        MethodHandle handle = defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "run", MethodType.methodType(int.class, long[].class, String[].class, long[].class));
        long[] batch = {-5L, 0L, 1L, 10L, 50L, 999L};
        String[] actualLabels = new String[batch.length];
        long[] actualTotals = new long[batch.length];
        int summary = (int) handle.invokeExact(batch, actualLabels, actualTotals);

        int expectedHits = 0;
        byte expectedNarrow = 0;
        for (int i = 0; i < batch.length; i++) {
            long expected = evaluateCase(tree, batch[i]);
            assertThat(actualTotals[i]).isEqualTo(expected);
            assertThat(actualLabels[i]).isEqualTo(expected < 0 ? "miss" : "hit:" + expected);
            if (expected >= 0) {
                expectedHits++;
                expectedNarrow++;
            }
        }
        assertThat(summary).isEqualTo(expectedHits * 1_000 + expectedNarrow);
    }

    @Test
    void testSequentialMultiOutputCasesAtTopLevelAndInDoWhileLoop()
            throws Throwable
    {
        CaseNode firstTree = caseTree(4, 3);
        CaseNode secondTree = caseTree(4, 3);

        // Top-level sequential multi-output CASEs chain via a tail helper without array allocations.
        CompiledUnit topLevelUnit = compileCaseUnit("SequentialTopLevelMultiOutput", (method, input) -> {
            Variable result = method.body().declare(long.class, "result");
            Variable wasNull = method.body().declare(boolean.class, "wasNull");
            Variable secondInput = method.body().declare("secondInput", input.add(constantLong(1)));
            Variable secondResult = method.body().declare(long.class, "secondResult");
            Variable secondNull = method.body().declare(boolean.class, "secondNull");
            method.body()
                    .append(nullableCaseAssignments(firstTree, input, result, wasNull, false))
                    .append(nullableCaseAssignments(secondTree, secondInput, secondResult, secondNull, false))
                    .ret(inlineIf(wasNull, constantLong(-1), result)
                            .add(inlineIf(secondNull, constantLong(-1), secondResult)));
        }, SMALL_SPLITTING_POLICY);
        assertThat(helperMethods(topLevelUnit, "$branches$")).isNotEmpty();
        assertNoArrayAllocations(topLevelUnit);

        MethodHandle topLevelHandle = defineEvaluate(topLevelUnit);
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        for (long candidate : new long[] {-3, 0, 1, 5, 20, 100}) {
            long expected = expectedNullableValue(evaluateCase(firstTree, candidate), -1L) +
                    expectedNullableValue(evaluateCase(secondTree, candidate + 1), -1L);
            assertThat((long) topLevelHandle.invokeExact(candidate)).isEqualTo(expected);
        }

        // Sequential multi-output CASEs with uninitialized locals inside a DoWhileLoop use hoisted carriers.
        ClassDesc loopType = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".GeneratedDoWhileSequentialCases");
        ClassDefinition loopDef = ClassDefinition.define(loopType).access(PUBLIC, FINAL);
        Parameter inputs = arg("inputs", long[].class);
        Parameter outputs = arg("outputs", long[].class);
        MethodDefinition run = loopDef.method("run", void.class, inputs, outputs).access(PUBLIC, STATIC);
        Variable index = run.body().declare("index", constantInt(0));
        CodeBlock.Builder loopBody = blockBuilder();
        Variable input = loopBody.declare("input", inputs.getElement(index));
        Variable result = loopBody.declare(long.class, "result");
        Variable wasNull = loopBody.declare(boolean.class, "wasNull");
        Variable secondInput = loopBody.declare("secondInput", input.add(constantLong(1)));
        Variable secondResult = loopBody.declare(long.class, "secondResult");
        Variable secondNull = loopBody.declare(boolean.class, "secondNull");
        loopBody.append(nullableCaseAssignments(firstTree, input, result, wasNull, false));
        loopBody.append(nullableCaseAssignments(secondTree, secondInput, secondResult, secondNull, false));
        loopBody.append(outputs.setElement(
                index,
                inlineIf(wasNull, constantLong(-1), result)
                        .add(inlineIf(secondNull, constantLong(-1), secondResult))));
        loopBody.append(index.increment());
        run.body()
                .append(DoWhileLoop.builder()
                        .body(loopBody.build())
                        .condition(index.lessThan(inputs.length()))
                        .build())
                .ret();

        CompiledUnit loopUnit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(SMALL_SPLITTING_POLICY)
                .compileUnit(loopDef.build());
        assertThat(helperMethods(loopUnit, "$branches$")).isNotEmpty();
        // Each of the two sequential multi-output trees hoists one boolean[1] carrier before the do/while loop.
        assertHoistedArrayAllocations(loopUnit, "run", 2, 0);

        DefinedUnit definedLoop = definer.defineUnit(loopUnit);
        MethodHandle loopHandle = definedLoop.primaryLookup().orElseThrow()
                .findStatic(definedLoop.primaryClass(), "run", MethodType.methodType(void.class, long[].class, long[].class));
        long[] batch = {-3, 0, 1, 5, 20, 100};
        long[] actual = new long[batch.length];
        loopHandle.invokeExact(batch, actual);
        for (int i = 0; i < batch.length; i++) {
            long expected = expectedNullableValue(evaluateCase(firstTree, batch[i]), -1L) +
                    expectedNullableValue(evaluateCase(secondTree, batch[i] + 1), -1L);
            assertThat(actual[i]).isEqualTo(expected);
        }
    }

    @Test
    void testSequentialUnextractableIfsAvoidExponentialTailPlanning()
            throws Throwable
    {
        // Each if reads a local assigned only inside a preceding try/catch so branch extraction
        // declines, while both accumulator and flag remain live across every tree so each if
        // exercises the multi-output abandoned-tail path.
        int count = 20;
        CompiledUnit unit = compileCaseUnit("SequentialUnextractableIfs", (method, input) -> {
            Variable accumulator = method.body().declare("accumulator", constantLong(0));
            Variable flag = method.body().declare("flag", constantFalse());
            for (int index = 0; index < count; index++) {
                Variable fromTry = method.body().declare(long.class, "fromTry" + index);
                long offset = index + 1L;
                method.body().append(TryCatch.builder()
                        .tryBlock(fromTry.set(input.add(constantLong(offset))))
                        .catching(CD_Throwable, "ignored", (body, _) -> body.append(fromTry.set(constantLong(0))))
                        .build());
                BytecodeExpression bonus = inlineIf(flag, constantLong(1), constantLong(0));
                Statement chain = block(
                        accumulator.set(accumulator.add(fromTry).add(bonus)),
                        flag.set(flag.not()));
                for (int clause = 15; clause >= 0; clause--) {
                    chain = IfStatement.builder()
                            .condition(input.equal(constantLong(clause)))
                            .then(block(
                                    accumulator.set(accumulator.add(fromTry.add(constantLong(clause))).add(bonus)),
                                    flag.set(flag.not())))
                            .otherwise(chain)
                            .build();
                }
                method.body().append(chain);
            }
            method.body().ret(inlineIf(flag, accumulator.add(constantLong(1)), accumulator));
        }, WARNING_POLICY);

        MethodHandle evaluate = defineEvaluate(unit);
        long expectedForFive = 0;
        boolean flagFive = false;
        for (int index = 0; index < count; index++) {
            expectedForFive += (5L + index + 1L) + 5L + (flagFive ? 1L : 0L);
            flagFive = !flagFive;
        }
        assertThat((long) evaluate.invokeExact(5L)).isEqualTo(flagFive ? expectedForFive + 1L : expectedForFive);
        long expectedForMiss = 0;
        boolean flagMiss = false;
        for (int index = 0; index < count; index++) {
            expectedForMiss += (100L + index + 1L) + (flagMiss ? 1L : 0L);
            flagMiss = !flagMiss;
        }
        assertThat((long) evaluate.invokeExact(100L)).isEqualTo(flagMiss ? expectedForMiss + 1L : expectedForMiss);
    }

    @Test
    void testManySequentialMultiOutputTreesExceedMethodLimitAfterDepthCap()
            throws Throwable
    {
        // 257 sequential multi-output trees fill the 256-frame tail-continuation cap cleanly,
        // while 258 trees exceed the cap and fail cleanly on the JVM method-size limit.
        CaseNode tree = caseTree(4, 2);
        CompiledUnit fittingUnit = compileCaseUnit("SequentialMultiOutputTreesAtDepthCap257", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            for (int index = 0; index < 257; index++) {
                method.body().append(twoAccumulatorCaseAssignments(tree, input.add(constantLong(index)), total, checksum));
            }
            method.body().ret(total.add(checksum));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(fittingUnit, "$tail$")).hasSize(256);
        assertThat(maxPhysicalCallDepth(fittingUnit, "evaluate")).isEqualTo(256);
        long expectedTotal = 0;
        long expectedChecksum = 1;
        for (int index = 0; index < 257; index++) {
            long value = evaluateCase(tree, 5L + index);
            expectedTotal += value;
            expectedChecksum = expectedChecksum * 31L + value;
        }
        assertThat((long) defineEvaluate(fittingUnit).invokeExact(5L)).isEqualTo(expectedTotal + expectedChecksum);

        assertThatThrownBy(() -> compileCaseUnit("ManySequentialMultiOutputTrees258", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            for (int index = 0; index < 258; index++) {
                method.body().append(twoAccumulatorCaseAssignments(tree, input.add(constantLong(index)), total, checksum));
            }
            method.body().ret(total.add(checksum));
        }, SMALL_SPLITTING_POLICY))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("above the JVM limit of 65535 bytes");
    }

    @Test
    void testSequentialMultiOutputTreesAtDefaultPolicyCompileLinearly()
            throws Throwable
    {
        // 160 sequential two-output trees (~14 KB each) above the default method trigger budget
        // cannot afford a 2-frame branch + tail split for every tree within 256 frames; earlier
        // trees split with $branches$ helpers and remaining trees fall back to 1-frame whole-tree
        // $tail$ helpers in linear time and heap without exceeding 256 frames.
        int treeCount = 160;
        CaseNode tree = caseTree(3, 5);
        CompiledUnit unit = compileCaseUnit("SequentialMultiOutputDefaultPolicy", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            for (int index = 0; index < treeCount; index++) {
                method.body().append(twoAccumulatorCaseAssignments(tree, input.add(constantLong(index)), total, checksum));
            }
            method.body().ret(total.add(checksum));
        });
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).hasSizeGreaterThan(50);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> {
                    assertThat(classInfo.constantPoolCount()).isLessThan(65_535);
                    assertThat(classInfo.methods())
                            .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(65_535));
                });
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isPositive().isLessThanOrEqualTo(256);

        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-5L, 0L, 42L, 500L}) {
            long expectedTotal = 0;
            long expectedChecksum = 1;
            for (int index = 0; index < treeCount; index++) {
                long value = evaluateCase(tree, candidate + index);
                expectedTotal += value;
                expectedChecksum = expectedChecksum * 31L + value;
            }
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedTotal + expectedChecksum);
        }
    }

    @Test
    void testSequentialMultiOutputTreesAtSmallTargetBoundCallDepthAndRunOnSmallStack()
            throws Throwable
    {
        // 100 sequential two-output trees at a small target must keep total generated call depth
        // (counting $tail$, nested $branches$, and spine chunks) <= 256 and run on a 256 KB stack.
        int treeCount = 100;
        CaseNode tree = caseTree(3, 2);
        CompiledUnit unit = compileCaseUnit("SequentialMultiOutputSmallTarget100", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            for (int index = 0; index < treeCount; index++) {
                method.body().append(twoAccumulatorCaseAssignments(tree, input.add(constantLong(index)), total, checksum));
            }
            method.body().ret(total.add(checksum));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isPositive().isLessThanOrEqualTo(256);

        MethodHandle evaluate = defineEvaluate(unit);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(null, () -> {
            try {
                for (long candidate : new long[] {-5L, 0L, 5L, 50L}) {
                    long expectedTotal = 0;
                    long expectedChecksum = 1;
                    for (int index = 0; index < treeCount; index++) {
                        long value = evaluateCase(tree, candidate + index);
                        expectedTotal += value;
                        expectedChecksum = expectedChecksum * 31L + value;
                    }
                    assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedTotal + expectedChecksum);
                }
            }
            catch (Throwable error) {
                failure.set(error);
            }
        }, "small-stack-runner", 256 * 1024);
        worker.start();
        worker.join();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    @Test
    void testManyLocalDeclarationsBeforeMultiOutputIfPlanWithoutQuadraticSnapshots()
            throws Throwable
    {
        // Wide projections can declare thousands of temporaries inside a loop before an oversized
        // multi-output if tree so all 5,000 declarations reach BranchPlanner directly; outer-variable
        // state must update in place instead of copying N^2/2 entries.
        int declarationCount = 5_000;
        CaseNode tree = caseTree(4, 5);
        CompiledUnit unit = compileCaseUnit("ManyLocalDeclarationsBeforeIf", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            CodeBlock.Builder init = blockBuilder();
            Variable iter = init.declare("iter", constantInt(0));
            CodeBlock.Builder loopBody = blockBuilder();
            Variable last = loopBody.declare("temp0", constantInt(0));
            for (int index = 1; index < declarationCount; index++) {
                last = loopBody.declare("temp" + index, constantInt(index == declarationCount - 1 ? 1 : 0));
            }
            loopBody.append(total.set(input.add(last.cast(long.class))));
            loopBody.append(twoAccumulatorCaseAssignments(tree, input, total, checksum));
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(iter.lessThan(constantInt(1)))
                            .update(iter.increment())
                            .body(loopBody.build())
                            .build())
                    .ret(total.add(checksum));
        });

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(65_535)));
        MethodHandle evaluate = defineEvaluate(unit);
        long value = evaluateCase(tree, 5L);
        long expectedTotal = 6L + value;
        long expectedChecksum = 31L + value;
        assertThat((long) evaluate.invokeExact(5L)).isEqualTo(expectedTotal + expectedChecksum);
    }

    @Test
    void testMultiOutputIfFollowedByTopLevelDeclarationAndOver64KbSuffixSplitsTail()
            throws Throwable
    {
        // A top-level declaration after a multi-output if must be rebound directly into the $tail$
        // helper scope so later continuation splitting can cut inside a >64 KB suffix.
        CaseNode tree = caseTree(4, 5);
        int suffixStatements = 3_500;
        CompiledUnit unit = compileCaseUnit("MultiOutputTopLevelDeclOver64KbSuffix", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(0));
            Variable wasNull = method.body().declare("wasNull", constantFalse());
            method.body().append(nullableCaseAssignments(tree, input, result, wasNull, false));
            Variable running = method.body().declare("running", inlineIf(wasNull, constantLong(-1), result));
            for (int step = 0; step < suffixStatements; step++) {
                method.body().append(IfStatement.builder()
                        .condition(wasNull)
                        .then(running.set(running.add(constantLong(1))))
                        .otherwise(running.set(running.add(input.add(constantLong(step)))))
                        .build());
            }
            method.body().ret(running);
        });

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> {
                    assertThat(classInfo.constantPoolCount()).isLessThan(65_535);
                    assertThat(classInfo.methods())
                            .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(65_535));
                });
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isPositive().isLessThanOrEqualTo(256);

        MethodHandle evaluate = defineEvaluate(unit);
        long stepSum = (long) suffixStatements * (suffixStatements - 1) / 2L;
        for (long candidate : new long[] {-3L, 0L, 1L, 5L, 30L, 1_000L}) {
            long expected = evaluateCase(tree, candidate);
            long expectedResult = isNullCase(expected)
                    ? -1L + suffixStatements
                    : expected + candidate * suffixStatements + stepSum;
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedResult);
        }
    }

    @Test
    void testManySequentialTreesWithOver255LiveSlotsExceedMethodLimitCleanly()
    {
        // 130 sequential trees each reading and writing 300 outer long locals (> 255 parameter slots)
        // cannot be split into helpers; planning declines cleanly without scanning the suffix per
        // variable and fails on the JVM 65,535-byte hard method limit.
        int treeCount = 130;
        int localCount = 300;
        assertThatThrownBy(() -> compileCaseUnit("ManyTreesOver255Slots", (method, input) -> {
            Variable[] locals = new Variable[localCount];
            for (int index = 0; index < localCount; index++) {
                locals[index] = method.body().declare("v" + index, input.add(constantLong(index)));
            }
            for (int tree = 0; tree < treeCount; tree++) {
                CodeBlock.Builder thenBlock = blockBuilder();
                CodeBlock.Builder elseBlock = blockBuilder();
                for (int index = 0; index < localCount; index++) {
                    thenBlock.append(locals[index].set(locals[index].add(constantLong(1))));
                    elseBlock.append(locals[index].set(locals[index].add(constantLong(2))));
                }
                method.body().append(IfStatement.builder()
                        .condition(input.equal(constantLong(tree)))
                        .then(thenBlock.build())
                        .otherwise(elseBlock.build())
                        .build());
            }
            BytecodeExpression sum = locals[0];
            for (int index = 1; index < localCount; index++) {
                sum = sum.add(locals[index]);
            }
            method.body().ret(sum);
        }))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("above the JVM limit of 65535 bytes");
    }

    @Test
    void testNestedTreesInsideArmsAndReplannedTailsBoundCallDepth()
            throws Throwable
    {
        // Nested oversized trees inside arms at a small target must derive depth from the generated
        // call graph rather than letting nested branch chains exceed 256 frames.
        CaseNode innerTree = caseTree(3, 3);
        CompiledUnit nestedUnit = compileCaseUnit("NestedTreesInsideArmsSmallTarget", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            Statement outer = block();
            for (int outerIndex = 0; outerIndex <= 24; outerIndex++) {
                Statement mid = block();
                for (int midIndex = 12; midIndex >= 0; midIndex--) {
                    mid = IfStatement.builder()
                            .condition(input.equal(constantLong(outerIndex * 100L + midIndex)))
                            .then(twoAccumulatorCaseAssignments(innerTree, input.add(constantLong(outerIndex + midIndex)), total, checksum))
                            .otherwise(mid)
                            .build();
                }
                outer = IfStatement.builder()
                        .condition(input.greaterThanOrEqual(constantLong(outerIndex * 100L)))
                        .then(mid)
                        .otherwise(outer)
                        .build();
            }
            method.body()
                    .append(outer)
                    .ret(total.add(checksum));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(nestedUnit, "$branches$")).isNotEmpty();
        assertThat(maxPhysicalCallDepth(nestedUnit, "evaluate")).isPositive().isLessThanOrEqualTo(256);

        MethodHandle nestedEval = defineEvaluate(nestedUnit);
        for (long candidate : new long[] {-1L, 0L, 105L, 1_205L, 2_412L}) {
            long expectedTotal = 0;
            long expectedChecksum = 1;
            if (candidate >= 0) {
                int outerIndex = (int) Math.min(24, candidate / 100L);
                long offset = candidate - outerIndex * 100L;
                if (offset >= 0 && offset <= 12) {
                    long value = evaluateCase(innerTree, candidate + outerIndex + offset);
                    expectedTotal += value;
                    expectedChecksum = expectedChecksum * 31L + value;
                }
            }
            assertThat((long) nestedEval.invokeExact(candidate)).isEqualTo(expectedTotal + expectedChecksum);
        }

        // Re-planned $tail$ whose suffix already sits near 253 frames must account for existing
        // helper call depth inside the tail body and stay <= 256 frames.
        CaseNode smallTree = caseTree(3, 2);
        int tailChainTrees = 125;
        CompiledUnit tailUnit = compileCaseUnit("ReplannedTailNearMaxDepth", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            // Leading oversized tree followed by a non-trivial prefix before the deep tail chain so
            // its $tail$ helper is queued for re-planning with a deep existing call graph inside it.
            method.body().append(twoAccumulatorCaseAssignments(innerTree, input, total, checksum));
            for (int step = 0; step < 25; step++) {
                method.body().append(total.set(total.add(constantLong(step + 1L))));
            }
            for (int index = 0; index < tailChainTrees; index++) {
                method.body().append(twoAccumulatorCaseAssignments(smallTree, input.add(constantLong(index)), total, checksum));
            }
            method.body().ret(total.add(checksum));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(tailUnit, "$branches$")).isNotEmpty();
        assertThat(maxPhysicalCallDepth(tailUnit, "evaluate")).isPositive().isLessThanOrEqualTo(256);

        MethodHandle tailEval = defineEvaluate(tailUnit);
        long prefixSum = 25L * 26L / 2L;
        for (long candidate : new long[] {-5L, 0L, 5L, 50L}) {
            long first = evaluateCase(innerTree, candidate);
            long expectedTotal = first + prefixSum;
            long expectedChecksum = 31L + first;
            for (int index = 0; index < tailChainTrees; index++) {
                long value = evaluateCase(smallTree, candidate + index);
                expectedTotal += value;
                expectedChecksum = expectedChecksum * 31L + value;
            }
            assertThat((long) tailEval.invokeExact(candidate)).isEqualTo(expectedTotal + expectedChecksum);
        }
    }

    @Test
    void testConditionalWriteToUninitializedLocalInRegionAndTail()
            throws Throwable
    {
        // Shape 1: direct uninitialized local written in only one arm of an inline conditional inside
        // an extractable statement run must not be passed into a $statements$ helper unassigned.
        CompiledUnit directUnit = compileCaseUnit("DirectConditionalWriteUninitialized", (method, input) -> {
            Variable unassigned = method.body().declare(int.class, "v0");
            for (int index = 0; index < 30; index++) {
                method.body().append(inlineIf(
                        input.lessThan(constantLong(-5)).not(),
                        unassigned.set(constantInt(23 + index)),
                        invokeStatic(TestNestedBranchSplitting.class, "noop", void.class, input.add(constantLong(index)))));
            }
            method.body().ret(input.add(constantLong(1)));
        }, WARNING_POLICY);
        MethodHandle directEvaluate = defineEvaluate(directUnit);
        assertThat((long) directEvaluate.invokeExact(-10L)).isEqualTo(-9L);
        assertThat((long) directEvaluate.invokeExact(10L)).isEqualTo(11L);

        // Shape 2: dead local written in conditionals inside an if with an early return, followed by
        // a $tail$ continuation containing conditional writes to that redeclared local.
        CaseNode tree = caseTree(4, 3);
        ClassDesc tailType = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".TailConditionalWriteUninitialized");
        ClassDefinition tailDefinition = ClassDefinition.define(tailType).access(PUBLIC, FINAL);
        Parameter tailInput = arg("input", long.class);
        MethodDefinition tailMethod = tailDefinition.method("evaluate", long.class, tailInput).access(PUBLIC, STATIC);
        Variable result = tailMethod.body().declare("result", constantLong(0));
        Variable v0State = tailMethod.body().declare(int.class, "v0State");
        tailMethod.body().append(IfStatement.builder()
                .condition(tailInput.equal(constantLong(-999)))
                .then(blockBuilder().ret(constantLong(-999)).build())
                .otherwise(block(
                        inlineIf(tailInput.greaterThan(constantLong(0)), v0State.set(constantInt(1)), invokeStatic(TestNestedBranchSplitting.class, "noop", void.class, tailInput)),
                        caseAssignments(tree, tailInput, result)))
                .build());
        for (int index = 0; index < 25; index++) {
            tailMethod.body().append(inlineIf(
                    tailInput.lessThan(constantLong(-5)).not(),
                    v0State.set(constantInt(23 + index)),
                    invokeStatic(TestNestedBranchSplitting.class, "noop", void.class, tailInput.add(constantLong(index)))));
        }
        tailMethod.body().ret(result);
        ClassModel tailModel = tailDefinition.build();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit tailUnit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(WARNING_POLICY)
                .compileUnit(tailModel);
        assertThat(helperMethods(tailUnit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(tailUnit, "$tail$")).isNotEmpty();
        MethodHandle tailEvaluate = defineEvaluate(tailUnit);
        assertThat((long) tailEvaluate.invokeExact(-999L)).isEqualTo(-999L);
        assertThat((long) tailEvaluate.invokeExact(-10L)).isEqualTo(evaluateCase(tree, -10L));
        assertThat((long) tailEvaluate.invokeExact(5L)).isEqualTo(evaluateCase(tree, 5L));
    }

    @Test
    void testTwoOutputIfFollowedByDoWhileAssigningLocal()
            throws Throwable
    {
        // Two live outputs (result, other) trigger a $tail$ helper, while uninitialized scratch is
        // also assigned on every path of the if and its first use afterward is a do-while whose
        // body assigns scratch before reading it. branchAccess and firstAccess must agree that
        // scratch is dead at the tail entry instead of passing it unassigned.
        CaseNode tree = caseTree(4, 3);
        CompiledUnit unit = compileCaseUnit("TwoOutputIfBeforeDoWhileAssign", (method, input) -> {
            Variable result = method.body().declare(long.class, "result");
            Variable other = method.body().declare(long.class, "other");
            Variable scratch = method.body().declare(long.class, "scratch");
            Variable counter = method.body().declare("counter", constantInt(0));
            method.body()
                    .append(IfStatement.builder()
                            .condition(input.greaterThanOrEqual(constantLong(0)))
                            .then(block(
                                    caseAssignments(tree, input, result),
                                    other.set(input.add(constantLong(10))),
                                    scratch.set(constantLong(11))))
                            .otherwise(block(
                                    result.set(constantLong(-1)),
                                    other.set(constantLong(20)),
                                    scratch.set(constantLong(22))))
                            .build())
                    .append(DoWhileLoop.builder()
                            .body(block(
                                    scratch.set(result.add(other).add(counter.cast(long.class))),
                                    counter.increment()))
                            .condition(counter.lessThan(constantInt(3)))
                            .build())
                    .ret(result.add(other).add(scratch));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).isNotEmpty();
        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-5L, 0L, 1L, 5L, 20L, 100L}) {
            long expectedResult = candidate >= 0 ? evaluateCase(tree, candidate) : -1L;
            long expectedOther = candidate >= 0 ? candidate + 10L : 20L;
            long expectedScratch = expectedResult + expectedOther + 2L;
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedResult + expectedOther + expectedScratch);
        }
    }

    @Test
    void testBranchTailHelperHandlesConditionalFirstWriteToUninitializedOutput()
            throws Throwable
    {
        CaseNode tree = caseTree(4, 3);
        CompiledUnit unit = compileCaseUnit("BranchTailConditionalFirstWrite", (method, input) -> {
            Variable result = method.body().declare("result", constantLong(0));
            Variable wasNull = method.body().declare("wasNull", constantFalse());
            Variable scale = method.body().declare(long.class, "scale");
            method.body()
                    .append(nullableCaseAssignments(tree, input, result, wasNull, false))
                    .append(inlineIf(wasNull, scale.set(constantLong(2)), scale.set(constantLong(3))).pop());
            for (int index = 0; index < 20; index++) {
                method.body().append(scale.set(scale.add(constantLong(index + 1L))));
            }
            method.body().ret(inlineIf(wasNull, scale.negate(), result.add(scale)));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$").stream()
                .filter(method -> !method.name().contains("$statements$")))
                .hasSize(1);
        assertThat(helperMethods(unit, "$statements$")).isNotEmpty();
        assertNoArrayAllocations(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        long sum = 20L * 21L / 2L;
        for (long candidate : new long[] {-3, 0, 1, 5, 20, 100}) {
            long expected = evaluateCase(tree, candidate);
            long expectedResult = isNullCase(expected) ? -(2L + sum) : expected + 3L + sum;
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedResult);
        }
    }

    @Test
    void testTwoSequentialLoopsWithOversizedCasesSplitBothLoopsWithSmallCallDepth()
            throws Throwable
    {
        // Re-queued $tail$ helpers whose body is a CodeBlock containing an oversized loop must be
        // flattened so both loops get $branches$ helpers and call depth stays small.
        int clauses = 100;
        int stepsPerArm = 8;
        CompiledUnit unit = compileCaseUnit("TwoSequentialLoopsOversizedCases", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            for (int loopIndex = 0; loopIndex < 2; loopIndex++) {
                long offset = loopIndex * 1_000L;
                CodeBlock.Builder init = blockBuilder();
                Variable index = init.declare("index", constantInt(0));
                CodeBlock.Builder body = blockBuilder();
                Variable value = body.declare("value", input.add(index.cast(long.class)));
                Statement chain = block(
                        total.set(total.add(constantLong(offset - 1L))),
                        checksum.set(checksum.multiply(constantLong(31)).add(constantLong(offset - 1L))));
                for (int clause = clauses - 1; clause >= 0; clause--) {
                    CodeBlock.Builder arm = blockBuilder();
                    for (int step = 0; step < stepsPerArm; step++) {
                        arm.append(total.set(total.add(constantLong(offset + clause + step))));
                        arm.append(checksum.set(checksum.multiply(constantLong(31)).add(constantLong(clause + step))));
                    }
                    chain = IfStatement.builder()
                            .condition(value.equal(constantLong(clause)))
                            .then(arm.build())
                            .otherwise(chain)
                            .build();
                }
                body.append(chain);
                method.body().append(ForLoop.builder()
                        .initialize(init.build())
                        .condition(index.lessThan(constantInt(3)))
                        .update(index.increment())
                        .body(body.build())
                        .build());
            }
            method.body().ret(total.add(checksum));
        });

        assertThat(helperMethods(unit, "$branches$")).hasSizeGreaterThanOrEqualTo(4);
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isPositive().isLessThanOrEqualTo(10);
        assertAllMethodsWithinTarget(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-5L, 0L, 15L, 80L, 500L}) {
            long expectedTotal = 0;
            long expectedChecksum = 1;
            for (int loopIndex = 0; loopIndex < 2; loopIndex++) {
                long offset = loopIndex * 1_000L;
                for (int index = 0; index < 3; index++) {
                    long value = candidate + index;
                    if (value >= 0 && value < clauses) {
                        for (int step = 0; step < stepsPerArm; step++) {
                            expectedTotal += offset + value + step;
                            expectedChecksum = expectedChecksum * 31L + (value + step);
                        }
                    }
                    else {
                        expectedTotal += offset - 1L;
                        expectedChecksum = expectedChecksum * 31L + (offset - 1L);
                    }
                }
            }
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expectedTotal + expectedChecksum);
        }
    }

    @Test
    void testSequentialDeclareIfAssignUseTriplesUseSegmentHelpers()
            throws Throwable
    {
        // Many sequential "declare u; if/else assign u; use u" triples should cut after the use
        // into flat $segment$ helpers instead of cutting between the if/else and the use and
        // exhausting nested $tail$ continuations.
        int tripleCount = 400;
        CompiledUnit unit = compileCaseUnit("SequentialDeclareIfAssignUseTriples", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            for (int index = 0; index < tripleCount; index++) {
                Variable value = method.body().declare(long.class, "u" + index);
                method.body().append(IfStatement.builder()
                        .condition(input.equal(constantLong(index)))
                        .then(value.set(constantLong(index * 3L + 1L)))
                        .otherwise(value.set(constantLong(index * 2L + 5L)))
                        .build());
                method.body().append(total.set(total.add(value)));
            }
            method.body().ret(total);
        });

        assertThat(helperMethods(unit, "$segment$")).isNotEmpty();
        assertThat(helperMethods(unit, "$tail$")).hasSizeLessThanOrEqualTo(2);
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isPositive().isLessThanOrEqualTo(4);
        assertAllMethodsWithinTarget(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-1L, 0L, 17L, 399L, 500L}) {
            long expected = 0;
            for (int index = 0; index < tripleCount; index++) {
                expected += (candidate == index) ? (index * 3L + 1L) : (index * 2L + 5L);
            }
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expected);
        }
    }

    @Test
    void testLoopMultiOutputRetriesWithoutCarriersWhenCarrierExceedsHardLimit()
            throws Throwable
    {
        // Carrier array loads and stores inflate an unsplittable arm; when the carried helper
        // exceeds the configured hard limit, compilation retries that method without carriers so
        // it fits within the limit.
        int thenPairs = 475;
        int elsePairs = 18;
        CompilationPolicy tightHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(400)
                .hardMethodCodeLimit(8_500)
                .build();
        CompilationPolicy wideHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(400)
                .hardMethodCodeLimit(65_535)
                .build();
        BiConsumer<MethodDefinition, Parameter> body = carrierBloatLoopBody(thenPairs, elsePairs);

        // Confirm the first pass with carriers actually exceeds 8,500 bytes before retry.
        CompiledUnit carriedUnit = compileCaseUnit("LoopMultiOutputCarriedWide", body, wideHardPolicy);
        assertThat(carriedUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow())
                .isGreaterThan(8_500);

        CompiledUnit unit = compileCaseUnit("LoopMultiOutputHardLimitCarrierFallback", body, tightHardPolicy);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(8_500)));
        assertNoArrayAllocations(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        assertThat((long) evaluate.invokeExact(0L)).isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, true));
        assertThat((long) evaluate.invokeExact(-10L)).isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, false));
    }

    @Test
    void testLoopMultiOutputRollsBackSingleMonolithicCarrierHelperOnFirstPass()
            throws Throwable
    {
        // When carrier rewriting moves a single monolithic arm into one helper at least as large
        // as the original if, BranchPlanner rolls the helper back on pass 1 without relying on retry.
        int thenPairs = 475;
        int elsePairs = 18;
        CompilationPolicy policy = CompilationPolicy.builder()
                .targetMethodCodeLimit(4_000)
                .hardMethodCodeLimit(8_500)
                .build();
        ClassModel model = buildCaseModel("LoopMultiOutputCarrierRollback", carrierBloatLoopBody(thenPairs, elsePairs));

        StatementPlanner.Result planned = StatementPlanner.plan(model, policy, Set.of(), false);
        assertThat(planned.usedLoopCarriers()).isFalse();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(model);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(8_500)));
        assertNoArrayAllocations(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        assertThat((long) evaluate.invokeExact(0L)).isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, true));
        assertThat((long) evaluate.invokeExact(-10L)).isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, false));
    }

    @Test
    void testMethodNeedingBothCarriersAndLeadingInliningDisabledCompilesAcrossAllEntryPoints()
            throws Throwable
    {
        // A short prefix before a loop with an unsplittable multi-output arm exceeds the hard limit
        // with carriers enabled (carried helper too large), with carriers off but leading inlining
        // on (prefix + unsplit loop inline too large), and with leading inlining off but carriers
        // on (carried helper inside $tail$ too large); only disabling both heuristics succeeds.
        int prefixSteps = 10;
        int thenSteps = 85;
        int elseSteps = 12;
        int hardLimit = 2_920;
        CompilationPolicy tightPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(500)
                .hardMethodCodeLimit(hardLimit)
                .build();
        BiConsumer<MethodDefinition, Parameter> body = (method, input) -> {
            Variable pad = method.body().declare("pad", constantLong(1));
            Variable first = method.body().declare("first", pad);
            Variable second = method.body().declare("second", constantLong(2));
            Variable third = method.body().declare("third", constantLong(3));
            for (int step = 0; step < prefixSteps; step++) {
                method.body().append(first.set(first.add(constantLong(step + 100L))));
                method.body().append(second.set(second.add(first)));
                method.body().append(third.set(third.add(second)));
            }
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            CodeBlock.Builder thenArm = blockBuilder();
            for (int step = 0; step < thenSteps; step++) {
                thenArm.append(first.set(first.add(constantLong(step + 1L))));
                thenArm.append(second.set(second.add(first).add(constantLong(step))));
                thenArm.append(third.set(third.add(second).add(constantLong(step + 2L))));
            }
            CodeBlock.Builder elseArm = blockBuilder();
            for (int step = 0; step < elseSteps; step++) {
                elseArm.append(first.set(first.add(constantLong(step + 7L))));
                elseArm.append(second.set(second.add(constantLong(step + 11L))));
                elseArm.append(third.set(third.add(constantLong(step + 13L))));
            }
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(2)))
                            .update(index.increment())
                            .body(block(IfStatement.builder()
                                    .condition(input.add(index.cast(long.class)).greaterThanOrEqual(constantLong(0)))
                                    .then(block(thenArm.build()))
                                    .otherwise(block(elseArm.build()))
                                    .build()))
                            .build())
                    .ret(first.add(second).add(third));
        };

        ClassModel probeModel = buildCaseModel("BothHeuristicsOffProbe", body);
        StatementPlanner.MethodKey evaluateKey = StatementPlanner.MethodKey.of(probeModel.methods().getFirst());
        CompilationPolicy unsplitPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(65_535)
                .hardMethodCodeLimit(65_535)
                .build();
        StandardClassDefiner probeDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        StatementPlanner.Result defaultPlan = StatementPlanner.plan(probeModel, tightPolicy, Set.of(), false);
        assertThat(defaultPlan.usedLoopCarriers()).isTrue();
        assertThat(defaultPlan.inlinedLeadingOversized()).isTrue();
        for (StatementPlanner.MethodPlanningOptions options : List.of(
                new StatementPlanner.MethodPlanningOptions(true, true),
                new StatementPlanner.MethodPlanningOptions(false, true),
                new StatementPlanner.MethodPlanningOptions(true, false))) {
            StatementPlanner.Result planned = StatementPlanner.plan(probeModel, tightPolicy, Set.of(), false, Map.of(evaluateKey, options));
            CompiledClass compiled = ClassCompiler.forTarget(probeDefiner.compilationTarget())
                    .policy(unsplitPolicy)
                    .compileClass(planned.model());
            int maxBytes = CompilationReport.measure(ClassFile.of(), planned.model(), compiled.classfile()).methods().stream()
                    .mapToInt(CompilationReport.MethodInfo::codeBytes)
                    .max()
                    .orElseThrow();
            assertThat(maxBytes).as("options=%s should exceed hard limit", options).isGreaterThan(hardLimit);
        }
        StatementPlanner.Result bothOffPlan = StatementPlanner.plan(
                probeModel,
                tightPolicy,
                Set.of(),
                false,
                Map.of(evaluateKey, new StatementPlanner.MethodPlanningOptions(false, false)));
        CompiledClass bothOffCompiled = ClassCompiler.forTarget(probeDefiner.compilationTarget())
                .policy(unsplitPolicy)
                .compileClass(bothOffPlan.model());
        int bothOffMaxBytes = CompilationReport.measure(ClassFile.of(), bothOffPlan.model(), bothOffCompiled.classfile()).methods().stream()
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow();
        assertThat(bothOffMaxBytes).as("options=(false, false) should fit within hard limit").isLessThanOrEqualTo(hardLimit);

        long expectedPos = expectedThreeVarPrefixAndLoopResult(prefixSteps, thenSteps, elseSteps, true);
        long expectedNeg = expectedThreeVarPrefixAndLoopResult(prefixSteps, thenSteps, elseSteps, false);

        // Entry point 1: compileUnit
        CompiledUnit unit = compileCaseUnit("BothHeuristicsOffUnit", body, tightPolicy);
        assertNoArrayAllocations(unit);
        MethodHandle unitEval = defineEvaluate(unit);
        assertThat((long) unitEval.invokeExact(0L)).isEqualTo(expectedPos);
        assertThat((long) unitEval.invokeExact(-10L)).isEqualTo(expectedNeg);

        // Entry point 2: compileClass
        StandardClassDefiner classDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel singleModel = buildCaseModel("BothHeuristicsOffClass", body);
        CompiledClass compiledClass = ClassCompiler.forTarget(classDefiner.compilationTarget())
                .policy(tightPolicy)
                .compileClass(singleModel);
        Class<?> singleGenerated = classDefiner.defineCompiledClass(compiledClass);
        assertThat((long) singleGenerated.getMethod("evaluate", long.class).invoke(null, 0L)).isEqualTo(expectedPos);
        assertThat((long) singleGenerated.getMethod("evaluate", long.class).invoke(null, -10L)).isEqualTo(expectedNeg);

        // Entry point 3: compileClassBundle
        StandardClassDefiner bundleDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel bundleModel = buildCaseModel("BothHeuristicsOffBundle", body);
        CompiledClassBundle bundle = ClassCompiler.forTarget(bundleDefiner.compilationTarget())
                .policy(tightPolicy)
                .compileClassBundle(List.of(bundleModel));
        Class<?> bundleGenerated = bundleDefiner.defineCompiledClasses(bundle).definedClass(bundleModel.type());
        assertThat((long) bundleGenerated.getMethod("evaluate", long.class).invoke(null, 0L)).isEqualTo(expectedPos);
        assertThat((long) bundleGenerated.getMethod("evaluate", long.class).invoke(null, -10L)).isEqualTo(expectedNeg);
    }

    @Test
    void testScopedPerMethodRetryCompilesMixedBundleAndSkipsNonMethodLimits()
            throws Throwable
    {
        CompilationPolicy tightHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(400)
                .hardMethodCodeLimit(8_500)
                .build();
        CaseNode tree = caseTree(4, 4);
        BiConsumer<MethodDefinition, Parameter> needsCarriersBody = (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            Variable checksum = method.body().declare("checksum", constantLong(1));
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(3)))
                            .update(index.increment())
                            .body(block(twoAccumulatorCaseAssignments(tree, input.add(index.cast(long.class)), total, checksum)))
                            .build())
                    .ret(total.add(checksum));
        };
        int thenPairs = 475;
        int elsePairs = 18;
        BiConsumer<MethodDefinition, Parameter> failsWithCarriersBody = carrierBloatLoopBody(thenPairs, elsePairs);

        // Confirm classA requires carriers at hard=8,500 (fails when carriers are disabled).
        ClassModel classA = buildCaseModel("ScopedRetryNeedsCarriers", needsCarriersBody);
        ClassModel classB = buildCaseModel("ScopedRetryFailsWithCarriers", failsWithCarriersBody);
        StatementPlanner.MethodKey evalKey = StatementPlanner.MethodKey.of(classA.methods().getFirst());
        StatementPlanner.Result classANoCarriers = StatementPlanner.plan(
                classA,
                tightHardPolicy,
                Set.of(),
                false,
                Map.of(evalKey, new StatementPlanner.MethodPlanningOptions(false, true)));
        StandardClassDefiner probeDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledClass probeCompiled = ClassCompiler.forTarget(probeDefiner.compilationTarget())
                .policy(CompilationPolicy.builder().targetMethodCodeLimit(65_535).hardMethodCodeLimit(65_535).build())
                .compileClass(classANoCarriers.model());
        assertThat(CompilationReport.measure(ClassFile.of(), classANoCarriers.model(), probeCompiled.classfile()).methods().stream()
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow())
                .isGreaterThan(8_500);

        // In one bundle, classA keeps carriers while only classB's failing method disables them.
        StandardClassDefiner bundleDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledClassBundle bundle = ClassCompiler.forTarget(bundleDefiner.compilationTarget())
                .policy(tightHardPolicy)
                .compileClassBundle(List.of(classA, classB));
        DefinedClasses defined = bundleDefiner.defineCompiledClasses(bundle);
        long expectedATotal = 0;
        long expectedAChecksum = 1;
        for (int index = 0; index < 3; index++) {
            long value = evaluateCase(tree, 5L + index);
            expectedATotal += value;
            expectedAChecksum = expectedAChecksum * 31L + value;
        }
        assertThat((long) defined.definedClass(classA.type()).getMethod("evaluate", long.class).invoke(null, 5L))
                .isEqualTo(expectedATotal + expectedAChecksum);
        assertThat((long) defined.definedClass(classB.type()).getMethod("evaluate", long.class).invoke(null, 0L))
                .isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, true));
        assertThat((long) defined.definedClass(classB.type()).getMethod("evaluate", long.class).invoke(null, -10L))
                .isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, false));

        // Same-class mixed methods: methodA keeps carriers while methodB retries without them.
        ClassDesc mixedType = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".ScopedRetryMixedClass");
        ClassDefinition mixedDef = ClassDefinition.define(mixedType).access(PUBLIC, FINAL);
        Parameter inputA = arg("input", long.class);
        needsCarriersBody.accept(mixedDef.method("needsCarriers", long.class, inputA).access(PUBLIC, STATIC), inputA);
        Parameter inputB = arg("input", long.class);
        failsWithCarriersBody.accept(mixedDef.method("failsWithCarriers", long.class, inputB).access(PUBLIC, STATIC), inputB);
        HiddenClassDefiner unitDefiner = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit mixedUnit = ClassCompiler.forTarget(unitDefiner.compilationTarget())
                .policy(tightHardPolicy)
                .compileUnit(mixedDef.build());
        DefinedUnit definedMixed = unitDefiner.defineUnit(mixedUnit);
        MethodHandle handleA = definedMixed.primaryLookup().orElseThrow()
                .findStatic(definedMixed.primaryClass(), "needsCarriers", MethodType.methodType(long.class, long.class));
        MethodHandle handleB = definedMixed.primaryLookup().orElseThrow()
                .findStatic(definedMixed.primaryClass(), "failsWithCarriers", MethodType.methodType(long.class, long.class));
        assertThat((long) handleA.invokeExact(5L)).isEqualTo(expectedATotal + expectedAChecksum);
        assertThat((long) handleB.invokeExact(0L)).isEqualTo(expectedCarrierBloatResult(thenPairs, elsePairs, true));

        // Non-method-code-size limits (constant-pool overflow) carry no exceeded method and never retry.
        ClassDesc poolOverflowType = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".ScopedRetryPoolOverflow");
        ClassDefinition poolOverflow = ClassDefinition.define(poolOverflowType).access(PUBLIC, FINAL);
        Parameter carrierParam = arg("input", long.class);
        needsCarriersBody.accept(poolOverflow.method("withCarriers", long.class, carrierParam).access(PUBLIC, STATIC), carrierParam);
        int nextConst = 0;
        for (int methodIndex = 0; methodIndex < 400; methodIndex++) {
            MethodDefinition m = poolOverflow.method("consts" + methodIndex, long.class).access(PUBLIC, STATIC);
            Variable acc = m.body().declare("acc", constantLong(0));
            for (int c = 0; c < 85; c++) {
                m.body().append(acc.set(acc.add(constantLong(100_000L + nextConst++))));
            }
            m.body().ret(acc);
        }
        StandardClassDefiner overflowDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        assertThatThrownBy(() -> ClassCompiler.forTarget(overflowDefiner.compilationTarget())
                .policy(tightHardPolicy)
                .compileClass(poolOverflow.build()))
                .isInstanceOf(CompilationLimitException.class)
                .satisfies(error -> {
                    CompilationLimitException limit = (CompilationLimitException) error;
                    assertThat(limit.getMessage()).contains("constant-pool");
                    assertThat(limit.exceededMethod()).isEmpty();
                });
    }

    @Test
    void testAuthoredParameterCopyBeforeOversizedTryIfRetriesNearHardLimit()
            throws Throwable
    {
        // An authored method that only copies a parameter before an oversized if with a try arm
        // must still record leading-oversized inlining so a hard-limit retry can move the if into
        // a $tail$ helper where the copied local sits in a lower slot (shorter load instructions).
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + ".AuthoredParamCopyBeforeTryIf");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter pad0 = arg("pad0", long.class);
        Parameter pad1 = arg("pad1", long.class);
        Parameter input = arg("input", long.class);
        MethodDefinition evaluate = definition.method("evaluate", long.class, pad0, pad1, input).access(PUBLIC, STATIC);
        Variable copy = evaluate.body().declare("copy", input);
        CodeBlock.Builder armTry = blockBuilder();
        for (int step = 0; step < 500; step++) {
            armTry.append(copy.set(copy.add(constantLong(1))));
        }
        evaluate.body()
                .append(IfStatement.builder()
                        .condition(copy.greaterThanOrEqual(constantLong(0)))
                        .then(TryCatch.builder()
                                .tryBlock(armTry.build())
                                .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(copy.set(constantLong(-1))))
                                .build())
                        .otherwise(copy.set(copy.add(constantLong(10))))
                        .build())
                .ret(copy);
        ClassModel model = definition.build();

        CompilationPolicy widePolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(500)
                .hardMethodCodeLimit(65_535)
                .build();
        StatementPlanner.Result firstPass = StatementPlanner.plan(model, widePolicy, Set.of(), false);
        assertThat(firstPass.inlinedLeadingOversized()).isTrue();

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit inlinedUnit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(widePolicy)
                .compileUnit(model);
        int inlineBytes = inlinedUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow();

        // Moving the if to a $tail$ helper drops pad0/pad1 and shrinks every lload/lstore on `copy`
        // from 2 bytes (slot 6) to 1 byte (slot 0), saving > 500 bytes.
        CompilationPolicy tightPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(500)
                .hardMethodCodeLimit(inlineBytes - 100)
                .build();
        CompiledUnit retriedUnit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(tightPolicy)
                .compileUnit(model);
        assertThat(helperMethods(retriedUnit, "$tail$")).isNotEmpty();
        assertThat(retriedUnit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(inlineBytes - 100)));

        Class<?> generated = definer.defineUnit(retriedUnit).primaryClass();
        Method method = generated.getMethod("evaluate", long.class, long.class, long.class);
        assertThat((long) method.invoke(null, 0L, 0L, 5L)).isEqualTo(505L);
        assertThat((long) method.invoke(null, 0L, 0L, -5L)).isEqualTo(5L);
    }

    @Test
    void testLoopWithManyWrittenLocalsAtSmallTargetDoesNotNestTails()
            throws Throwable
    {
        // A loop writing 250 outer locals while holding an oversized value+null chain at target
        // 1,000 has a state-copy preamble larger than regionBudget; re-planned tail helpers must
        // keep their preamble + loop together so BranchPlanner splits the chain without nesting
        // 256 tail helpers or overflowing a 512 KB thread stack.
        int localCount = 250;
        CaseNode tree = caseTree(3, 3);
        CompilationPolicy smallTargetPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(1_000)
                .build();
        CompiledUnit unit = compileCaseUnit("Loop250LocalsSmallTarget", (method, input) -> {
            Variable[] locals = new Variable[localCount];
            for (int index = 0; index < localCount; index++) {
                locals[index] = method.body().declare("v" + index, constantInt(index));
            }
            Variable value = method.body().declare("value", constantLong(0));
            Variable wasNull = method.body().declare("wasNull", constantFalse());
            CodeBlock.Builder init = blockBuilder();
            Variable iter = init.declare("iter", constantInt(0));
            CodeBlock.Builder loopBody = blockBuilder();
            loopBody.append(nullableCaseAssignments(tree, input.add(iter.cast(long.class)), value, wasNull, false));
            for (int index = 0; index < localCount; index++) {
                loopBody.append(locals[index].set(locals[index].add(constantInt(1))));
            }
            method.body().append(ForLoop.builder()
                    .initialize(init.build())
                    .condition(iter.lessThan(constantInt(2)))
                    .update(iter.increment())
                    .body(loopBody.build())
                    .build());
            Variable total = method.body().declare("total", inlineIf(wasNull, constantLong(-1), value));
            for (int index = 0; index < localCount; index++) {
                method.body().append(total.set(total.add(locals[index].cast(long.class))));
            }
            method.body().ret(total);
        }, smallTargetPolicy);

        assertThat(helperMethods(unit, "$tail$")).hasSizeLessThanOrEqualTo(4);
        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertThat(maxPhysicalCallDepth(unit, "evaluate")).isLessThanOrEqualTo(16);

        MethodHandle evaluate = defineEvaluate(unit);
        long localSumAfterTwoIters = (long) localCount * (localCount - 1L) / 2L + 2L * localCount;
        long expectedHit = evaluateCase(tree, 6L) + localSumAfterTwoIters;
        long expectedMiss = -1L + localSumAfterTwoIters;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(null, () -> {
            try {
                assertThat((long) evaluate.invokeExact(5L)).isEqualTo(expectedHit);
                assertThat((long) evaluate.invokeExact(1_000L)).isEqualTo(expectedMiss);
            }
            catch (Throwable error) {
                failure.set(error);
            }
        }, "loop-250-locals-512k", 512 * 1024);
        worker.start();
        worker.join();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    @Test
    void testPlainLargeLoopBehindShortPrefixMovesToTailOnFirstPass()
            throws Throwable
    {
        CompilationPolicy tightHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(4_000)
                .hardMethodCodeLimit(7_500)
                .build();
        int prefixPairs = 120;
        int atomicSteps = 800;

        // A plain large atomic loop (no oversized if) behind a short prefix moves to a $tail$
        // helper on the first pass without recording leading-oversized inlining or needing retry.
        ClassModel model = buildCaseModel("PlainLargeLoopBehindShortPrefix", (method, input) -> {
            Variable other = method.body().declare("other", constantLong(1));
            Variable total = method.body().declare("total", input);
            for (int step = 0; step < prefixPairs; step++) {
                method.body().append(total.set(total.add(constantLong(step + 1L))));
                method.body().append(other.set(other.add(total)));
            }
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            CodeBlock.Builder loopTry = blockBuilder();
            for (int step = 0; step < atomicSteps; step++) {
                loopTry.append(total.set(total.add(constantLong(step + 2L))));
            }
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(2)))
                            .update(index.increment())
                            .body(TryCatch.builder()
                                    .tryBlock(loopTry.build())
                                    .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(total.set(constantLong(-1))))
                                    .build())
                            .build())
                    .ret(total.add(other));
        });

        StatementPlanner.Result firstPass = StatementPlanner.plan(model, tightHardPolicy, Set.of(), false);
        assertThat(firstPass.inlinedLeadingOversized()).isFalse();
        assertThat(firstPass.generatedMethods()).anyMatch(name -> name.contains("$tail$"));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit plainLoopUnit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(tightHardPolicy)
                .compileUnit(model);
        assertThat(helperMethods(plainLoopUnit, "$tail$")).isNotEmpty();
        assertThat(plainLoopUnit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(7_500)));
        long prefixTotalPos = 5L;
        long prefixOtherPos = 1L;
        for (int step = 0; step < prefixPairs; step++) {
            prefixTotalPos += step + 1L;
            prefixOtherPos += prefixTotalPos;
        }
        long atomicSum = (long) atomicSteps * (2L + atomicSteps + 1L) / 2L;
        assertThat((long) defineEvaluate(plainLoopUnit).invokeExact(5L)).isEqualTo(prefixTotalPos + 2L * atomicSum + prefixOtherPos);
    }

    @Test
    void testUnextractableIfBehindShortPrefixRetriesWithoutLeadingInlining()
            throws Throwable
    {
        CompilationPolicy tightHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(4_000)
                .hardMethodCodeLimit(7_500)
                .build();
        CompilationPolicy wideHardPolicy = CompilationPolicy.builder()
                .targetMethodCodeLimit(4_000)
                .hardMethodCodeLimit(65_535)
                .build();
        int prefixPairs = 120;
        int atomicSteps = 800;

        BiConsumer<MethodDefinition, Parameter> ifBody = (method, input) -> {
            Variable other = method.body().declare("other", constantLong(1));
            Variable total = method.body().declare("total", input);
            for (int step = 0; step < prefixPairs; step++) {
                method.body().append(total.set(total.add(constantLong(step + 1L))));
                method.body().append(other.set(other.add(total)));
            }
            CodeBlock.Builder armTry = blockBuilder();
            for (int step = 0; step < atomicSteps; step++) {
                armTry.append(total.set(total.add(constantLong(step + 2L))));
            }
            method.body()
                    .append(IfStatement.builder()
                            .condition(input.greaterThanOrEqual(constantLong(0)))
                            .then(TryCatch.builder()
                                    .tryBlock(armTry.build())
                                    .catching(CD_Throwable, "ignored", (catchBody, _) -> catchBody.append(total.set(constantLong(-1))))
                                    .build())
                            .otherwise(total.set(total.add(constantLong(10))))
                            .build())
                    .ret(total.add(other));
        };

        ClassModel wideModel = buildCaseModel("UnextractableIfBehindShortPrefixWide", ifBody);
        assertThat(StatementPlanner.plan(wideModel, tightHardPolicy, Set.of(), false).inlinedLeadingOversized()).isTrue();

        CompiledUnit inlinedUnit = compileCaseUnit("UnextractableIfBehindShortPrefixWide", ifBody, wideHardPolicy);
        assertThat(inlinedUnit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .mapToInt(CompilationReport.MethodInfo::codeBytes)
                .max()
                .orElseThrow())
                .isGreaterThan(7_500);

        CompiledUnit unextractableIfUnit = compileCaseUnit("UnextractableIfBehindShortPrefix", ifBody, tightHardPolicy);
        assertThat(helperMethods(unextractableIfUnit, "$tail$")).isNotEmpty();
        assertThat(unextractableIfUnit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.methods())
                        .allSatisfy(methodInfo -> assertThat(methodInfo.codeBytes()).isLessThanOrEqualTo(7_500)));
        MethodHandle ifEvaluate = defineEvaluate(unextractableIfUnit);
        long prefixTotalPos = 5L;
        long prefixOtherPos = 1L;
        for (int step = 0; step < prefixPairs; step++) {
            prefixTotalPos += step + 1L;
            prefixOtherPos += prefixTotalPos;
        }
        long atomicSum = (long) atomicSteps * (2L + atomicSteps + 1L) / 2L;
        assertThat((long) ifEvaluate.invokeExact(5L)).isEqualTo(prefixTotalPos + atomicSum + prefixOtherPos);
        long prefixTotalNeg = -5L;
        long prefixOtherNeg = 1L;
        for (int step = 0; step < prefixPairs; step++) {
            prefixTotalNeg += step + 1L;
            prefixOtherNeg += prefixTotalNeg;
        }
        assertThat((long) ifEvaluate.invokeExact(-5L)).isEqualTo(prefixTotalNeg + 10L + prefixOtherNeg);
    }

    @Test
    void testSingleOutputCaseInsideForLoopSplitsWithoutCarriers()
            throws Throwable
    {
        CaseNode tree = caseTree(3, 3);
        CompiledUnit unit = compileCaseUnit("SingleOutputCaseInsideForLoop", (method, input) -> {
            Variable total = method.body().declare("total", constantLong(0));
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            CodeBlock.Builder loopBody = blockBuilder();
            Variable rowInput = loopBody.declare("rowInput", input.add(index.cast(long.class)));
            Variable result = loopBody.declare("result", constantLong(0));
            loopBody.append(caseAssignments(tree, rowInput, result));
            loopBody.append(total.set(total.add(result)));
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(4)))
                            .update(index.increment())
                            .body(loopBody.build())
                            .build())
                    .ret(total);
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-3, 0, 1, 5, 15, 25, 39, 100}) {
            long expected = 0;
            for (int index = 0; index < 4; index++) {
                expected += evaluateCase(tree, candidate + index);
            }
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(expected);
        }
    }

    @Test
    void testEarlyReturningCaseInsideForLoopSplitsWithoutCarriers()
            throws Throwable
    {
        CaseNode tree = caseTree(3, 3);
        CompiledUnit unit = compileCaseUnit("EarlyReturningCaseInsideForLoop", (method, input) -> {
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            CodeBlock.Builder loopBody = blockBuilder();
            Variable rowInput = loopBody.declare("rowInput", input.add(index.cast(long.class)));
            loopBody.append(IfStatement.builder()
                    .condition(index.equal(constantInt(2)))
                    .then(earlyReturnCase(tree, rowInput))
                    .build());
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(4)))
                            .update(index.increment())
                            .body(loopBody.build())
                            .build())
                    .ret(constantLong(-999));
        }, SMALL_SPLITTING_POLICY);

        assertThat(helperMethods(unit, "$branches$")).isNotEmpty();
        assertAllMethodsWithinTarget(unit);
        assertNoArrayAllocations(unit);

        MethodHandle evaluate = defineEvaluate(unit);
        for (long candidate : new long[] {-3, 0, 1, 5, 15, 25, 39, 100}) {
            assertThat((long) evaluate.invokeExact(candidate)).isEqualTo(evaluateCase(tree, candidate + 2L));
        }
    }

    private static BiConsumer<MethodDefinition, Parameter> carrierBloatLoopBody(int thenPairs, int elsePairs)
    {
        return (method, input) -> {
            Variable first = method.body().declare("first", constantLong(1));
            Variable second = method.body().declare("second", constantLong(2));
            CodeBlock.Builder init = blockBuilder();
            Variable index = init.declare("index", constantInt(0));
            CodeBlock.Builder thenArm = blockBuilder();
            for (int step = 0; step < thenPairs; step++) {
                thenArm.append(first.set(first.add(constantLong(step + 1L))));
                thenArm.append(second.set(second.add(first).add(constantLong(step))));
            }
            CodeBlock.Builder elseArm = blockBuilder();
            for (int step = 0; step < elsePairs; step++) {
                elseArm.append(first.set(first.add(constantLong(step + 7L))));
                elseArm.append(second.set(second.add(constantLong(step + 11L))));
            }
            CodeBlock.Builder loopBody = blockBuilder();
            loopBody.append(IfStatement.builder()
                    .condition(input.add(index.cast(long.class)).greaterThanOrEqual(constantLong(0)))
                    .then(block(thenArm.build()))
                    .otherwise(block(elseArm.build()))
                    .build());
            method.body()
                    .append(ForLoop.builder()
                            .initialize(init.build())
                            .condition(index.lessThan(constantInt(2)))
                            .update(index.increment())
                            .body(loopBody.build())
                            .build())
                    .ret(first.add(second));
        };
    }

    private static long expectedCarrierBloatResult(int thenPairs, int elsePairs, boolean takeThen)
    {
        long first = 1;
        long second = 2;
        for (int iter = 0; iter < 2; iter++) {
            if (takeThen) {
                for (int step = 0; step < thenPairs; step++) {
                    first += step + 1L;
                    second += first + step;
                }
            }
            else {
                for (int step = 0; step < elsePairs; step++) {
                    first += step + 7L;
                    second += step + 11L;
                }
            }
        }
        return first + second;
    }

    private static long expectedThreeVarPrefixAndLoopResult(int prefixSteps, int thenSteps, int elseSteps, boolean takeThen)
    {
        long first = 1;
        long second = 2;
        long third = 3;
        for (int step = 0; step < prefixSteps; step++) {
            first += step + 100L;
            second += first;
            third += second;
        }
        for (int iter = 0; iter < 2; iter++) {
            if (takeThen) {
                for (int step = 0; step < thenSteps; step++) {
                    first += step + 1L;
                    second += first + step;
                    third += second + step + 2L;
                }
            }
            else {
                for (int step = 0; step < elseSteps; step++) {
                    first += step + 7L;
                    second += step + 11L;
                    third += step + 13L;
                }
            }
        }
        return first + second + third;
    }

    private static final long[] CASE_INPUTS = {-3, 0, 1, 5, 30, 1_000, 1_561, 5_000, 7_811, 19_000};

    private sealed interface CaseNode
            permits CaseLeaf, CaseBranch {}

    private record CaseLeaf(long value)
            implements CaseNode {}

    private record CaseBranch(List<Long> bounds, List<CaseNode> results)
            implements CaseNode {}

    private static CaseNode caseTree(int width, int depth)
    {
        return caseTree(width, depth, new long[1]);
    }

    private static CaseNode caseTree(int width, int depth, long[] next)
    {
        if (depth == 0) {
            return new CaseLeaf(1_000_000 + next[0]++);
        }
        ArrayList<Long> bounds = new ArrayList<>(width);
        ArrayList<CaseNode> results = new ArrayList<>(width);
        for (int index = 0; index < width; index++) {
            results.add(caseTree(width, depth - 1, next));
            bounds.add(next[0]++);
        }
        return new CaseBranch(List.copyOf(bounds), List.copyOf(results));
    }

    private static long evaluateCase(CaseNode node, long input)
    {
        return switch (node) {
            case CaseLeaf leaf -> leaf.value();
            case CaseBranch branch -> {
                for (int index = 0; index < branch.bounds().size(); index++) {
                    if (input < branch.bounds().get(index)) {
                        yield evaluateCase(branch.results().get(index), input);
                    }
                }
                yield -1;
            }
        };
    }

    private static void writeCaseResult(MethodDefinition method, Parameter input, CaseNode tree)
    {
        Variable result = method.body().declare("result", constantLong(0));
        method.body().append(caseAssignments(tree, input, result)).ret(result);
    }

    private static Statement buildCaseChain(
            CaseBranch branch,
            BytecodeExpression input,
            Function<CaseNode, Statement> childBuilder,
            Statement defaultStatement)
    {
        Statement statement = defaultStatement;
        for (int index = branch.bounds().size() - 1; index >= 0; index--) {
            statement = IfStatement.builder()
                    .condition(input.lessThan(constantLong(branch.bounds().get(index))))
                    .then(childBuilder.apply(branch.results().get(index)))
                    .otherwise(statement)
                    .build();
        }
        return statement;
    }

    private static Statement flatEqualityChain(Parameter input, Variable result, int clauses)
    {
        Statement chain = block();
        for (int index = clauses - 1; index >= 0; index--) {
            chain = IfStatement.builder()
                    .condition(input.equal(constantLong(index)))
                    .then(result.set(constantLong(index * 7L)))
                    .otherwise(chain)
                    .build();
        }
        return chain;
    }

    private static Statement caseAssignments(CaseNode node, BytecodeExpression input, Variable result)
    {
        return switch (node) {
            case CaseLeaf leaf -> result.set(constantLong(leaf.value()));
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> caseAssignments(child, input, result),
                    result.set(constantLong(-1)));
        };
    }

    private static Statement caseAssignmentsWithScratch(CaseNode node, Parameter input, Variable result, Variable scratch)
    {
        return switch (node) {
            case CaseLeaf leaf -> block(
                    scratch.set(constantLong(leaf.value())),
                    result.set(scratch));
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> caseAssignmentsWithScratch(child, input, result, scratch),
                    block(
                            scratch.set(constantLong(-1)),
                            result.set(scratch)));
        };
    }

    private static Statement earlyReturnCase(CaseNode node, BytecodeExpression input)
    {
        return switch (node) {
            case CaseLeaf leaf -> CodeBlock.blockBuilder().ret(constantLong(leaf.value())).build();
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> earlyReturnCase(child, input),
                    CodeBlock.blockBuilder().ret(constantLong(-1)).build());
        };
    }

    private static boolean isNullCase(long expected)
    {
        return expected < 0 || expected % 3 == 0;
    }

    private static long expectedNullableValue(long expected, long nullSentinel)
    {
        return isNullCase(expected) ? nullSentinel : expected;
    }

    private static Statement nullableCaseAssignments(CaseNode node, BytecodeExpression input, Variable result, Variable wasNull, boolean mixedEarlyReturns)
    {
        return switch (node) {
            case CaseLeaf leaf -> {
                if (mixedEarlyReturns && leaf.value() % 7 == 0) {
                    yield blockBuilder().ret(constantLong(-777)).build();
                }
                if (leaf.value() % 3 == 0) {
                    yield block(result.set(constantLong(0)), wasNull.set(constantTrue()));
                }
                yield block(result.set(constantLong(leaf.value())), wasNull.set(constantFalse()));
            }
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> nullableCaseAssignments(child, input, result, wasNull, mixedEarlyReturns),
                    block(result.set(constantLong(0)), wasNull.set(constantTrue())));
        };
    }

    private static Statement partialNullCaseAssignments(CaseNode node, LocalValue input, Variable result, Variable wasNull)
    {
        return switch (node) {
            case CaseLeaf leaf -> leaf.value() % 3 == 0
                    ? block(result.set(constantLong(0)), wasNull.set(constantBoolean(true)))
                    : block(result.set(constantLong(leaf.value())));
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> partialNullCaseAssignments(child, input, result, wasNull),
                    block(result.set(constantLong(0)), wasNull.set(constantTrue())));
        };
    }

    private static Statement referenceAndIncrementCase(CaseNode node, LocalValue input, Variable result, Variable label, Variable hits, Variable narrowCount)
    {
        return switch (node) {
            case CaseLeaf leaf -> block(
                    result.set(constantLong(leaf.value())),
                    label.set(constantString("hit:" + leaf.value())),
                    hits.increment(),
                    narrowCount.increment());
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> referenceAndIncrementCase(child, input, result, label, hits, narrowCount),
                    block(
                            result.set(constantLong(-1)),
                            label.set(constantString("miss"))));
        };
    }

    private static Statement twoAccumulatorCaseAssignments(CaseNode node, BytecodeExpression input, Variable total, Variable checksum)
    {
        return switch (node) {
            case CaseLeaf leaf -> block(
                    total.set(total.add(constantLong(leaf.value()))),
                    checksum.set(checksum.multiply(constantLong(31)).add(constantLong(leaf.value()))));
            case CaseBranch branch -> buildCaseChain(
                    branch,
                    input,
                    child -> twoAccumulatorCaseAssignments(child, input, total, checksum),
                    block(
                            total.set(total.add(constantLong(-1))),
                            checksum.set(checksum.multiply(constantLong(31)).add(constantLong(-1)))));
        };
    }

    private static int maxPhysicalCallDepth(CompiledUnit unit, String entryMethodName)
    {
        record MethodId(ClassDesc owner, String name, String descriptor) {}

        Set<ClassDesc> unitTypes = Set.copyOf(unit.types());
        Map<MethodId, List<MethodId>> edges = new HashMap<>();
        MethodId entry = null;
        for (ClassDesc classType : unit.types()) {
            Map<MethodHandle, CompiledUnit.LinkedMethod> markerToLinked = new IdentityHashMap<>();
            List<Object> bindings = unit.runtimeData(classType, linked -> {
                MethodHandle marker = MethodHandles.constant(Object.class, linked);
                markerToLinked.put(marker, linked);
                return marker;
            }).bindings();
            for (MethodModel methodModel : ClassFile.of().parse(unit.classfile(classType)).methods()) {
                MethodId id = new MethodId(classType, methodModel.methodName().stringValue(), methodModel.methodType().stringValue());
                if (classType.equals(unit.primaryType()) && id.name().equals(entryMethodName)) {
                    entry = id;
                }
                List<MethodId> callees = new ArrayList<>();
                for (CodeElement element : methodModel.code().orElseThrow().elementList()) {
                    if (element instanceof InvokeInstruction invoke) {
                        ClassDesc targetOwner = invoke.owner().asSymbol();
                        if (unitTypes.contains(targetOwner)) {
                            callees.add(new MethodId(targetOwner, invoke.name().stringValue(), invoke.type().stringValue()));
                        }
                    }
                    else if (element instanceof ConstantInstruction.LoadConstantInstruction load &&
                            load.constantValue() instanceof DynamicConstantDesc<?> dynamic) {
                        List<?> args = dynamic.bootstrapArgsList();
                        if (args.size() == 1 && args.getFirst() instanceof Integer linkIndex && linkIndex >= 0 && linkIndex < bindings.size()) {
                            CompiledUnit.LinkedMethod linked = markerToLinked.get(bindings.get(linkIndex));
                            if (linked != null) {
                                callees.add(new MethodId(linked.owner(), linked.name(), linked.type().descriptorString()));
                            }
                        }
                    }
                }
                edges.put(id, callees);
            }
        }
        assertThat(entry).isNotNull();
        Map<MethodId, Integer> depthCache = new HashMap<>();
        Set<MethodId> visiting = new HashSet<>();
        return computeCallDepth(entry, edges, depthCache, visiting);
    }

    private static <T> int computeCallDepth(T node, Map<T, List<T>> edges, Map<T, Integer> cache, Set<T> visiting)
    {
        Integer cached = cache.get(node);
        if (cached != null) {
            return cached;
        }
        assertThat(visiting.add(node)).as("cyclic helper call graph at %s", node).isTrue();
        int maxChild = 0;
        for (T callee : edges.getOrDefault(node, List.of())) {
            maxChild = Math.max(maxChild, 1 + computeCallDepth(callee, edges, cache, visiting));
        }
        visiting.remove(node);
        cache.put(node, maxChild);
        return maxChild;
    }

    private record SetupWritingCondition(Variable target, BytecodeExpression predicate)
            implements SyntheticExpression
    {
        @Override
        public ClassDesc type()
        {
            return CD_boolean;
        }

        @Override
        public ExpressionPlan expansion(ExpansionContext context)
        {
            return new ExpressionPlan(block(target.set(constantLong(60))), predicate);
        }
    }

    private static void assertSingleHoistedPrimitiveArrayAllocation(CompiledUnit unit, String methodName)
    {
        assertHoistedArrayAllocations(unit, methodName, 1, 0);
    }

    private static void assertHoistedArrayAllocations(CompiledUnit unit, String methodName, int expectedPrimitiveArrays, int expectedReferenceArrays)
    {
        MethodModel targetMethod = ClassFile.of().parse(unit.classfile(unit.primaryType())).methods().stream()
                .filter(method -> method.methodName().stringValue().equals(methodName))
                .findFirst()
                .orElseThrow();
        List<CodeElement> instructions = targetMethod.code().orElseThrow().elementList();
        Map<Label, Integer> labelPositions = new HashMap<>();
        for (int elementIndex = 0; elementIndex < instructions.size(); elementIndex++) {
            if (instructions.get(elementIndex) instanceof LabelTarget target) {
                labelPositions.put(target.label(), elementIndex);
            }
        }
        int primitiveArrayCount = 0;
        int referenceArrayCount = 0;
        int lastArrayIndex = -1;
        int earliestLoopHeader = Integer.MAX_VALUE;
        int firstInvokeIndex = -1;
        for (int elementIndex = 0; elementIndex < instructions.size(); elementIndex++) {
            CodeElement element = instructions.get(elementIndex);
            if (element instanceof NewPrimitiveArrayInstruction) {
                primitiveArrayCount++;
                lastArrayIndex = elementIndex;
            }
            if (element instanceof NewReferenceArrayInstruction) {
                referenceArrayCount++;
                lastArrayIndex = elementIndex;
            }
            if (element instanceof BranchInstruction branch) {
                Integer targetPosition = labelPositions.get(branch.target());
                if (targetPosition != null && targetPosition < elementIndex) {
                    earliestLoopHeader = Math.min(earliestLoopHeader, targetPosition);
                }
            }
            if (firstInvokeIndex < 0 && (element instanceof InvokeInstruction ||
                    element instanceof InvokeDynamicInstruction ||
                    (element instanceof ConstantInstruction.LoadConstantInstruction load &&
                            load.constantValue() instanceof DynamicConstantDesc<?>))) {
                firstInvokeIndex = elementIndex;
            }
        }
        assertThat(primitiveArrayCount).isEqualTo(expectedPrimitiveArrays);
        assertThat(referenceArrayCount).isEqualTo(expectedReferenceArrays);
        int loopStartIndex = earliestLoopHeader < Integer.MAX_VALUE ? earliestLoopHeader : firstInvokeIndex;
        assertThat(loopStartIndex).isGreaterThan(lastArrayIndex);
        for (ClassDesc classType : unit.types()) {
            for (MethodModel methodModel : ClassFile.of().parse(unit.classfile(classType)).methods()) {
                if (methodModel.methodName().stringValue().equals(methodName)) {
                    continue;
                }
                assertThat(methodModel.code().orElseThrow().elementList())
                        .noneMatch(element -> element instanceof NewPrimitiveArrayInstruction || element instanceof NewReferenceArrayInstruction);
            }
        }
    }

    private static void assertNoArrayAllocations(CompiledUnit unit)
    {
        for (ClassDesc classType : unit.types()) {
            for (MethodModel methodModel : ClassFile.of().parse(unit.classfile(classType)).methods()) {
                assertThat(methodModel.code().orElseThrow().elementList())
                        .noneMatch(element -> element instanceof NewPrimitiveArrayInstruction || element instanceof NewReferenceArrayInstruction);
            }
        }
    }

    public static void noop(long ignored) {}

    private static List<CompilationReport.MethodInfo> helperMethods(CompiledUnit unit, String marker)
    {
        return unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .filter(method -> method.name().contains(marker))
                .toList();
    }

    private static void assertAllMethodsWithinTarget(CompiledUnit unit)
    {
        int target = unit.report().policy().targetMethodCodeLimit();
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream()))
                .allSatisfy(method -> assertThat(method.codeBytes()).isLessThanOrEqualTo(target));
    }

    private static ClassModel buildCaseModel(String name, BiConsumer<MethodDefinition, Parameter> body)
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + "." + name);
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", long.class);
        MethodDefinition method = definition.method("evaluate", long.class, input).access(PUBLIC, STATIC);
        body.accept(method, input);
        return definition.build();
    }

    private static CompiledUnit compileCaseUnit(String name, BiConsumer<MethodDefinition, Parameter> body)
    {
        return compileCaseUnit(name, body, CompilationPolicy.defaults());
    }

    private static CompiledUnit compileCaseUnit(String name, BiConsumer<MethodDefinition, Parameter> body, CompilationPolicy policy)
    {
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        return ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(buildCaseModel(name, body));
    }

    private static MethodHandle defineEvaluate(CompiledUnit unit)
            throws Exception
    {
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        DefinedUnit defined = definer.defineUnit(unit);
        return defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "evaluate", MethodType.methodType(long.class, long.class));
    }

    private static void assertCaseEvaluates(CompiledUnit unit, CaseNode tree)
            throws Throwable
    {
        MethodHandle evaluate = defineEvaluate(unit);
        for (long input : CASE_INPUTS) {
            assertThat((long) evaluate.invokeExact(input)).isEqualTo(evaluateCase(tree, input));
        }
    }

    private static CodeBlock dispatcher(
            ClassDefinition definition,
            Parameter result,
            List<Parameter> channels,
            int channel,
            AtomicInteger nextLeaf)
    {
        if (channel == channels.size()) {
            int leafIndex = nextLeaf.getAndIncrement();
            Parameter leafResult = arg("result", int[].class);
            ArrayList<Parameter> leafChannels = new ArrayList<>();
            for (int leafChannel = 0; leafChannel < channels.size(); leafChannel++) {
                leafChannels.add(arg("channel" + leafChannel, Object.class));
            }
            ArrayList<Parameter> leafParameters = new ArrayList<>();
            leafParameters.add(leafResult);
            leafParameters.addAll(leafChannels);
            MethodDefinition leaf = definition.method("leaf" + leafIndex, void.class, leafParameters.toArray(Parameter[]::new)).access(PRIVATE, STATIC);
            leaf.body().append(leafResult.setElement(0, constantInt(leafIndex))).ret();
            ArrayList<BytecodeExpression> arguments = new ArrayList<>();
            arguments.add(result);
            arguments.addAll(channels);
            return block(invokeStatic(leaf, arguments.toArray(BytecodeExpression[]::new)));
        }

        Parameter value = channels.get(channel);
        return block(IfStatement.builder()
                .condition(value.instanceOf(String.class))
                .then(dispatcher(definition, result, channels, channel + 1, nextLeaf))
                .otherwise(block(IfStatement.builder()
                        .condition(value.instanceOf(Integer.class))
                        .then(dispatcher(definition, result, channels, channel + 1, nextLeaf))
                        .otherwise(block(IfStatement.builder()
                                .condition(value.instanceOf(Long.class))
                                .then(dispatcher(definition, result, channels, channel + 1, nextLeaf))
                                .otherwise(BytecodeExpressions.newInstance(UnsupportedOperationException.class, constantString("unsupported value")).throwObject())
                                .build()))
                        .build()))
                .build());
    }

    private static CodeBlock fieldDispatcher(
            Variable receiver,
            FieldDefinition selected,
            Parameter selector,
            int depth,
            int maxDepth,
            AtomicInteger nextLeaf)
    {
        if (depth == maxDepth) {
            return block(receiver.setField(selected, constantInt(nextLeaf.getAndIncrement())));
        }
        return block(IfStatement.builder()
                .condition(selector.equal(constantInt(depth)))
                .then(fieldDispatcher(receiver, selected, selector, depth + 1, maxDepth, nextLeaf))
                .otherwise(block(IfStatement.builder()
                        .condition(selector.equal(constantInt(depth + 10)))
                        .then(fieldDispatcher(receiver, selected, selector, depth + 1, maxDepth, nextLeaf))
                        .otherwise(fieldDispatcher(receiver, selected, selector, depth + 1, maxDepth, nextLeaf))
                        .build()))
                .build());
    }

    private static CodeBlock localDispatcher(
            Variable selected,
            Parameter selector,
            int depth,
            int maxDepth,
            AtomicInteger nextLeaf)
    {
        if (depth == maxDepth) {
            return block(selected.set(constantInt(nextLeaf.getAndIncrement())));
        }
        return block(IfStatement.builder()
                .condition(selector.equal(constantInt(depth)))
                .then(localDispatcher(selected, selector, depth + 1, maxDepth, nextLeaf))
                .otherwise(block(IfStatement.builder()
                        .condition(selector.equal(constantInt(depth + 10)))
                        .then(localDispatcher(selected, selector, depth + 1, maxDepth, nextLeaf))
                        .otherwise(localDispatcher(selected, selector, depth + 1, maxDepth, nextLeaf))
                        .build()))
                .build());
    }

    private static int baseThreeIndex(int... choices)
    {
        int result = 0;
        for (int choice : choices) {
            result = result * 3 + choice;
        }
        return result;
    }
}
