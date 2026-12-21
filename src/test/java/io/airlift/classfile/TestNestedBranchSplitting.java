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
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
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

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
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
        // A 100-clause chain where every arm and the else assign `result`, one arm contains a try
        // blocker, and `result` is read after the chain must not treat moved arms' writes as dead
        // just because the remaining arms overwrite `result`.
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
                    CodeBlock.Builder arm = CodeBlock.blockBuilder();
                    arm.append(result.set(constantLong(index * 100L)));
                    for (int step = 0; step < 12; step++) {
                        arm.append(result.set(result.add(constantLong(step))));
                    }
                    Statement armStatement = arm.build();
                    if (index == 85) {
                        CodeBlock.Builder blocker = CodeBlock.blockBuilder();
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
                CodeBlock.Builder arm = CodeBlock.blockBuilder();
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
            Parameter input,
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

    private static Statement caseAssignments(CaseNode node, Parameter input, Variable result)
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

    private static Statement earlyReturnCase(CaseNode node, Parameter input)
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

    private static CompiledUnit compileCaseUnit(String name, BiConsumer<MethodDefinition, Parameter> body)
    {
        return compileCaseUnit(name, body, CompilationPolicy.defaults());
    }

    private static CompiledUnit compileCaseUnit(String name, BiConsumer<MethodDefinition, Parameter> body, CompilationPolicy policy)
    {
        ClassDesc type = ClassDesc.of(TestNestedBranchSplitting.class.getPackageName() + "." + name);
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", long.class);
        MethodDefinition method = definition.method("evaluate", long.class, input).access(PUBLIC, STATIC);
        body.accept(method, input);

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        return ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());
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
