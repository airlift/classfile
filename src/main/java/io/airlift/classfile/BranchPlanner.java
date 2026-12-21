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

import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.airlift.classfile.Identity.different;
import static io.airlift.classfile.Identity.same;
import static io.airlift.classfile.LocalAccessAnalysis.liveAtStart;
import static io.airlift.classfile.LocalAccessAnalysis.readsBeforeWrite;
import static io.airlift.classfile.LocalAccessAnalysis.readsIncomingValue;
import static io.airlift.classfile.LocalAccessAnalysis.writesOrExitsBeforeRead;
import static io.airlift.classfile.StatementPlanner.MAX_GENERATED_CALL_DEPTH;
import static io.airlift.classfile.StatementPlanner.TINY_BRANCH_ESTIMATE;
import static io.airlift.classfile.StatementPlanner.callThenReturn;
import static io.airlift.classfile.StatementPlanner.collectDeclarations;
import static io.airlift.classfile.StatementPlanner.collectWrittenVariables;
import static io.airlift.classfile.StatementPlanner.containsRawJump;
import static io.airlift.classfile.StatementPlanner.endsAbruptly;
import static io.airlift.classfile.StatementPlanner.isExtractableBranch;
import static io.airlift.classfile.StatementPlanner.isExtractableBranchBlock;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.util.Objects.requireNonNull;

// Splits oversized single-output and returning if/else trees and flat else-if chains across helper methods.
final class BranchPlanner
{
    private final StatementPlanner.Planner planner;

    BranchPlanner(StatementPlanner.Planner planner)
    {
        this.planner = requireNonNull(planner, "planner is null");
    }

    CodeBlock extractBranches(
            MethodDefinition.Model method,
            CodeBlock body,
            int triggerBudget,
            int continuationDepth,
            int softDepthBudget)
    {
        BranchContext context = BranchContext.topLevel(
                triggerBudget,
                containsRawJump(body),
                continuationDepth,
                softDepthBudget);
        return extractBranches(method, body, context);
    }

    // Walks straight-line blocks forward, tracking outer declarations and definite assignments
    // in place without per-statement set copies.
    private CodeBlock extractBranches(MethodDefinition.Model method, CodeBlock block, BranchContext context)
    {
        if (ExpressionPlanner.estimate(block) <= context.triggerBudget() ||
                context.continuationDepth() >= MAX_GENERATED_CALL_DEPTH) {
            return block;
        }
        List<Statement> source = block.statements();
        HashSet<Variable> blockDeclared = new HashSet<>(context.declaredOuter());
        HashSet<Variable> blockAssigned = new HashSet<>(context.assignedBefore());
        boolean changed = false;
        ArrayList<Statement> statements = new ArrayList<>(source.size());
        for (int index = 0; index < source.size(); index++) {
            Statement statement = source.get(index);
            switch (statement) {
                case CodeBlock nested -> {
                    if (ExpressionPlanner.estimate(nested) <= context.triggerBudget()) {
                        statements.add(nested);
                        break;
                    }
                    BranchContext statementContext = statementContext(source, index, context, blockDeclared, blockAssigned);
                    CodeBlock rewritten = extractBranches(method, nested, statementContext);
                    statements.add(rewritten);
                    changed |= different(rewritten, nested);
                }
                case IfStatement ifStatement -> {
                    if (ExpressionPlanner.estimate(ifStatement) <= context.triggerBudget()) {
                        statements.add(ifStatement);
                        break;
                    }
                    BranchContext statementContext = statementContext(source, index, context, blockDeclared, blockAssigned);
                    Statement rewritten = splitIfStatement(method, ifStatement, statementContext);
                    statements.add(rewritten);
                    changed |= different(rewritten, statement);
                }
                case BytecodeExpression _,
                     Statements.Expression _,
                     Statements.Declaration _,
                     Statements.InitializedDeclaration _,
                     Statements.ConstructorInvocation _,
                     Statements.Comment _,
                     Statements.Jump _,
                     Statements.LabelBinding _,
                     ForLoop _,
                     WhileLoop _,
                     DoWhileLoop _,
                     LoopJump _,
                     SwitchStatement _,
                     TryCatch _ -> statements.add(statement);
            }
            recordAssignments(statement, blockDeclared, blockAssigned, context.hasRawJumps());
        }
        return changed ? block.withStatements(statements) : block;
    }

    private static BranchContext statementContext(
            List<Statement> source,
            int index,
            BranchContext context,
            Set<Variable> blockDeclared,
            Set<Variable> blockAssigned)
    {
        List<Statement> localRemaining = index + 1 < source.size() ? source.subList(index + 1, source.size()) : List.of();
        List<Statement> nextLiveAfter = combineLiveAfter(localRemaining, context.liveAfter());
        return context.withBlockState(nextLiveAfter, blockDeclared, blockAssigned);
    }

    // Flattens an oversized if/else-if chain, shrinks individually large branches first, and
    // partitions any remaining oversized chain into helpers chained through the trailing else.
    private Statement splitIfStatement(
            MethodDefinition.Model method,
            IfStatement ifStatement,
            BranchContext context)
    {
        if (context.hardDepth() <= 0) {
            return ifStatement;
        }

        List<IfStatement> clauses = ifStatement.clauses();
        int clauseCount = clauses.size();
        CodeBlock originalElse = clauses.getLast().ifFalse();

        // Shrink individually oversized branches first without extracting tiny leaf branches.
        int branchBudget = Math.max(TINY_BRANCH_ESTIMATE, Math.min(planner.regionBudget(), context.triggerBudget()) / 2);
        boolean singleClauseWithoutElse = clauseCount == 1 && originalElse.isEmpty();
        CodeBlock[] rewrittenTrues = new CodeBlock[clauseCount];
        boolean[] armAttempted = new boolean[clauseCount];
        boolean branchesChanged = false;
        for (int index = 0; index < clauseCount; index++) {
            CodeBlock branch = clauses.get(index).ifTrue();
            int branchEstimate = ExpressionPlanner.estimate(branch);
            CodeBlock rewritten = branch;
            if (branchEstimate > branchBudget || (singleClauseWithoutElse && branchEstimate > TINY_BRANCH_ESTIMATE)) {
                armAttempted[index] = true;
                rewritten = extractBranch(method, branch, context, true)
                        .orElseGet(() -> extractBranches(method, branch, context));
            }
            rewrittenTrues[index] = rewritten;
            branchesChanged |= different(rewritten, branch);
        }
        CodeBlock rewrittenElse = originalElse;
        ElseStatus elseStatus = ElseStatus.UNTRIED;
        if (!originalElse.isEmpty() && ExpressionPlanner.estimate(originalElse) > branchBudget) {
            Optional<CodeBlock> extractedElse = extractBranch(method, originalElse, context, true);
            if (extractedElse.isPresent()) {
                rewrittenElse = extractedElse.orElseThrow();
                elseStatus = ElseStatus.EXTRACTED;
            }
            else {
                rewrittenElse = extractBranches(method, originalElse, context);
                elseStatus = ElseStatus.FAILED;
            }
            branchesChanged |= different(rewrittenElse, originalElse);
        }

        int[] itemEstimates = new int[originalElse.isEmpty() ? clauseCount : clauseCount + 1];
        long totalEstimate = 0;
        for (int index = 0; index < clauseCount; index++) {
            int clauseEstimate = ExpressionPlanner.IF_CLAUSE_ESTIMATE +
                    ExpressionPlanner.estimate(clauses.get(index).condition()) +
                    ExpressionPlanner.estimate(rewrittenTrues[index]);
            itemEstimates[index] = clauseEstimate;
            totalEstimate += clauseEstimate;
        }
        if (!originalElse.isEmpty()) {
            int elseEstimate = ExpressionPlanner.estimate(rewrittenElse);
            itemEstimates[clauseCount] = elseEstimate;
            totalEstimate += elseEstimate;
        }

        if (totalEstimate > context.triggerBudget() && itemEstimates.length >= 2) {
            Optional<IfStatement> chunked = chunkBranchChain(
                    method,
                    clauses,
                    rewrittenTrues,
                    rewrittenElse,
                    armAttempted,
                    elseStatus,
                    itemEstimates,
                    context);
            if (chunked.isPresent()) {
                return chunked.orElseThrow();
            }
            branchesChanged |= shrinkInlineBranches(method, rewrittenTrues, armAttempted, 0, clauseCount, context);
            if (elseStatus == ElseStatus.UNTRIED && !rewrittenElse.isEmpty() && ExpressionPlanner.estimate(rewrittenElse) > TINY_BRANCH_ESTIMATE) {
                Optional<CodeBlock> shrunkElse = extractBranch(method, rewrittenElse, context, true);
                if (shrunkElse.isPresent()) {
                    rewrittenElse = shrunkElse.orElseThrow();
                    branchesChanged = true;
                }
            }
        }

        if (!branchesChanged) {
            return ifStatement;
        }
        return rebuildIfChain(clauses, rewrittenTrues, 0, clauseCount, rewrittenElse);
    }

    // Partitions an oversized else-if chain from tail to head into branch helpers chained through
    // the trailing else, isolating clean trailing slices and shrinking earlier clauses around blockers.
    private Optional<IfStatement> chunkBranchChain(
            MethodDefinition.Model method,
            List<IfStatement> clauses,
            CodeBlock[] rewrittenTrues,
            CodeBlock rewrittenElse,
            boolean[] armAttempted,
            ElseStatus elseStatus,
            int[] itemEstimates,
            BranchContext context)
    {
        int maxArmDepth = planner.maxGeneratedCallDepth(rewrittenElse);
        for (CodeBlock arm : rewrittenTrues) {
            maxArmDepth = Math.max(maxArmDepth, planner.maxGeneratedCallDepth(arm));
        }
        int hardMaxChunks = context.hardDepth() - maxArmDepth;
        if (hardMaxChunks <= 0) {
            return Optional.empty();
        }
        int remainingSoftChunks = context.softDepth() - maxArmDepth;
        if (remainingSoftChunks <= 0) {
            long remainingEstimate = 0;
            for (int estimate : itemEstimates) {
                remainingEstimate += estimate;
            }
            if (remainingEstimate <= planner.continuationHardEstimateBudget()) {
                return Optional.empty();
            }
        }
        int softMaxChunks = Math.max(1, Math.min(hardMaxChunks, remainingSoftChunks));
        StatementPlanner.PartitionResult partition = planner.partitionWithCoarsening(itemEstimates, softMaxChunks + 1);
        if (partition.exceededLimit() && softMaxChunks < hardMaxChunks) {
            partition = planner.partitionWithCoarsening(itemEstimates, hardMaxChunks + 1);
        }
        if (partition.exceededLimit()) {
            if (context.continuationDepth() == 0 && maxArmDepth == 0 && hardMaxChunks == MAX_GENERATED_CALL_DEPTH) {
                throw StatementPlanner.continuationDepthException(method, partition.desiredPartitions() - 1);
            }
            return Optional.empty();
        }
        List<Integer> starts = partition.starts();
        if (starts.size() < 2) {
            return Optional.empty();
        }

        int clauseCount = clauses.size();
        CodeBlock continuation = rewrittenElse;
        boolean tailClean = true;
        boolean extractedAny = false;
        for (int chunkIndex = starts.size() - 1; chunkIndex >= 1; chunkIndex--) {
            int start = starts.get(chunkIndex);
            int end = chunkIndex + 1 < starts.size() ? starts.get(chunkIndex + 1) : itemEstimates.length;
            if (start == clauseCount) {
                if (ExpressionPlanner.estimate(rewrittenElse) <= TINY_BRANCH_ESTIMATE) {
                    continue;
                }
                switch (elseStatus) {
                    case EXTRACTED -> {}
                    case FAILED -> tailClean = false;
                    case UNTRIED -> {
                        Optional<CodeBlock> extracted = extractBranch(method, rewrittenElse, context, false);
                        if (extracted.isPresent()) {
                            continuation = extracted.orElseThrow();
                            extractedAny = true;
                        }
                        else {
                            tailClean = false;
                        }
                    }
                }
                continue;
            }
            int clauseEnd = Math.min(end, clauseCount);
            if (tailClean) {
                CodeBlock chunkBody = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, start, clauseEnd, continuation));
                Optional<BranchPlan> plan = planBranch(method, chunkBody, context);
                if (plan.isPresent()) {
                    continuation = emitBranchHelper(method, plan.orElseThrow(), false, 0);
                    extractedAny = true;
                    continue;
                }

                // Isolate the earliest clean trailing sub-slice after the blocker inside [start..clauseEnd).
                int lo = start + 1;
                int hi = clauseEnd;
                BranchPlan trailingPlan = null;
                int split = clauseEnd;
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1;
                    CodeBlock suffixBody = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, mid, clauseEnd, continuation));
                    Optional<BranchPlan> candidatePlan = planBranch(method, suffixBody, context);
                    if (candidatePlan.isPresent()) {
                        trailingPlan = candidatePlan.orElseThrow();
                        split = mid;
                        hi = mid;
                    }
                    else {
                        lo = mid + 1;
                    }
                }
                if (trailingPlan != null && ExpressionPlanner.estimate(trailingPlan.branch()) > TINY_BRANCH_ESTIMATE) {
                    continuation = emitBranchHelper(method, trailingPlan, false, 0);
                    extractedAny = true;
                }
                else {
                    split = clauseEnd;
                }

                if (split - start >= 3) {
                    CodeBlock blockerChain = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, split - 1, split, continuation));
                    Optional<PrefixChunk> prefixed = extractPrefixChunk(
                            method,
                            clauses,
                            rewrittenTrues,
                            start,
                            split - 1,
                            blockerChain,
                            context);
                    if (prefixed.isPresent()) {
                        CodeBlock remainder = shrinkInlineBranches(method, rewrittenTrues, armAttempted, split - 1, split, context)
                                ? CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, split - 1, split, continuation))
                                : blockerChain;
                        continuation = prefixed.orElseThrow().wrap(remainder);
                        extractedAny = true;
                        tailClean = false;
                        continue;
                    }
                }
                extractedAny |= shrinkInlineBranches(method, rewrittenTrues, armAttempted, start, split, context);
                continuation = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, start, split, continuation));
                tailClean = false;
                continue;
            }

            Optional<PrefixChunk> prefixed = extractPrefixChunk(method, clauses, rewrittenTrues, start, clauseEnd, continuation, context);
            if (prefixed.isPresent()) {
                continuation = prefixed.orElseThrow().wrap(continuation);
                extractedAny = true;
            }
            else {
                extractedAny |= shrinkInlineBranches(method, rewrittenTrues, armAttempted, start, clauseEnd, context);
                continuation = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, start, clauseEnd, continuation));
            }
        }

        int headEnd = starts.get(1);
        if (!tailClean) {
            IfStatement preliminary = rebuildIfChain(clauses, rewrittenTrues, 0, headEnd, continuation);
            if (ExpressionPlanner.estimate(preliminary) > planner.regionBudget()) {
                extractedAny |= shrinkInlineBranches(method, rewrittenTrues, armAttempted, 0, headEnd, context);
            }
        }
        if (!extractedAny) {
            return Optional.empty();
        }
        return Optional.of(rebuildIfChain(clauses, rewrittenTrues, 0, headEnd, continuation));
    }

    private boolean shrinkInlineBranches(
            MethodDefinition.Model method,
            CodeBlock[] rewrittenTrues,
            boolean[] armAttempted,
            int start,
            int end,
            BranchContext context)
    {
        boolean changed = false;
        for (int index = start; index < end; index++) {
            if (armAttempted[index]) {
                continue;
            }
            CodeBlock branch = rewrittenTrues[index];
            if (ExpressionPlanner.estimate(branch) <= TINY_BRANCH_ESTIMATE) {
                continue;
            }
            armAttempted[index] = true;
            Optional<CodeBlock> rewritten = extractBranch(method, branch, context, true);
            if (rewritten.isPresent()) {
                rewrittenTrues[index] = rewritten.orElseThrow();
                changed = true;
            }
        }
        return changed;
    }

    // Extracts a zero-live-output slice [start..end) before a blocker into a helper. When every
    // moved arm exits abruptly, the helper returns void and the caller runs `remaining`
    // unconditionally; otherwise the helper returns true on a match and false to run `remaining`.
    private Optional<PrefixChunk> extractPrefixChunk(
            MethodDefinition.Model method,
            List<IfStatement> clauses,
            CodeBlock[] rewrittenTrues,
            int start,
            int end,
            CodeBlock remaining,
            BranchContext context)
    {
        if (end - start < 2) {
            return Optional.empty();
        }
        boolean[] armAbrupt = new boolean[end - start];
        boolean allArmsAbrupt = true;
        for (int index = start; index < end; index++) {
            if (!ExpressionPlanner.canRewriteValue(clauses.get(index).condition())) {
                return Optional.empty();
            }
            boolean abrupt = endsAbruptly(rewrittenTrues[index]);
            armAbrupt[index - start] = abrupt;
            allArmsAbrupt &= abrupt;
        }
        IfStatement slice = rebuildIfChain(clauses, rewrittenTrues, start, end, CodeBlock.block());
        CodeBlock sliceBlock = CodeBlock.block(slice);
        if (context.continuationDepth() + 1 + planner.maxGeneratedCallDepth(sliceBlock) > MAX_GENERATED_CALL_DEPTH ||
                !isExtractableBranch(slice, false)) {
            return Optional.empty();
        }

        LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
        collectDeclarations(slice, declarations);
        LinkedHashSet<Variable> conditionWrites = new LinkedHashSet<>();
        LinkedHashSet<Variable> armWrites = new LinkedHashSet<>();
        LinkedHashSet<Variable> normalArmWrites = new LinkedHashSet<>();
        for (int index = start; index < end; index++) {
            collectWrittenVariables(clauses.get(index).condition(), conditionWrites);
            collectWrittenVariables(rewrittenTrues[index], armWrites);
            if (!armAbrupt[index - start]) {
                collectWrittenVariables(rewrittenTrues[index], normalArmWrites);
            }
        }
        conditionWrites.removeAll(declarations);
        armWrites.removeAll(declarations);
        normalArmWrites.removeAll(declarations);
        LinkedHashSet<Variable> writes = new LinkedHashSet<>(conditionWrites);
        writes.addAll(armWrites);

        // Writes in conditions fall through to `remaining`, while writes in normally completing arms
        // bypass `remaining` and reach only the code after the entire if/else chain. Abrupt arms
        // never reach the caller at all.
        if (!conditionWrites.isEmpty()) {
            List<Statement> liveAfterConditions = combineLiveAfter(remaining.statements(), context.liveAfter());
            if (!liveAtStart(liveAfterConditions, List.of(), conditionWrites, 1).isEmpty()) {
                return Optional.empty();
            }
        }
        if (!normalArmWrites.isEmpty() &&
                !liveAtStart(context.liveAfter(), List.of(), normalArmWrites, 1).isEmpty()) {
            return Optional.empty();
        }

        Optional<BranchLocals> branchLocals = analyzeBranchLocals(method, sliceBlock, declarations, writes, Optional.empty(), context);
        if (branchLocals.isEmpty()) {
            return Optional.empty();
        }
        BranchLocals resolved = branchLocals.orElseThrow();

        String methodName = planner.helperName(baseSourceName(method.name()), "branches");
        StatementPlanner.PreparedHelper prepared = planner.prepareHelper(
                methodName,
                allArmsAbrupt ? CD_void : CD_boolean,
                resolved.locals(),
                resolved.receiver(),
                "structured branch prefix extracted from " + method.name());
        MethodDefinition helper = prepared.definition();
        IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();
        planner.declareHelperLocals(helper, replacements, resolved.redeclared(), writes);

        CodeBlock returnTrue = CodeBlock.blockBuilder().ret(BytecodeExpressions.constantTrue()).build();
        CodeBlock fallthroughReturn = allArmsAbrupt
                ? CodeBlock.block(BytecodeExpressions.ret())
                : CodeBlock.blockBuilder().ret(BytecodeExpressions.constantFalse()).build();
        CodeBlock[] helperTrues = new CodeBlock[end - start];
        for (int index = start; index < end; index++) {
            CodeBlock rewritten = ExpressionPlanner.rewrite(rewrittenTrues[index], local -> replacements.getOrDefault(local, local));
            if (armAbrupt[index - start]) {
                helperTrues[index - start] = rewritten;
            }
            else {
                ArrayList<Statement> statements = new ArrayList<>(rewritten.statements().size() + 1);
                statements.addAll(rewritten.statements());
                statements.addAll(returnTrue.statements());
                helperTrues[index - start] = rewritten.withStatements(statements);
            }
        }
        IfStatement last = clauses.get(end - 1);
        IfStatement helperChain = last.rewrite(
                ExpressionPlanner.rewrite(last.condition(), local -> replacements.getOrDefault(local, local)),
                helperTrues[end - start - 1],
                fallthroughReturn);
        for (int index = end - 2; index >= start; index--) {
            IfStatement item = clauses.get(index);
            helperChain = item.rewrite(
                    ExpressionPlanner.rewrite(item.condition(), local -> replacements.getOrDefault(local, local)),
                    helperTrues[index - start],
                    item.ifFalse().withStatements(List.of(helperChain)));
        }
        helper.body().append(helperChain);
        planner.registerHelper(methodName, helper.build());
        BytecodeExpression call = planner.invokeHelper(methodName, helper.methodType(), resolved.locals(), resolved.receiver());
        return Optional.of(new PrefixChunk(call, allArmsAbrupt));
    }

    private static CodeBlock prependStatement(Statement first, CodeBlock rest)
    {
        ArrayList<Statement> statements = new ArrayList<>(1 + rest.statements().size());
        statements.add(first);
        statements.addAll(rest.statements());
        return rest.withStatements(statements);
    }

    // Extracts a single eligible branch block into a helper when it ends abruptly or modifies
    // at most one live outer local.
    private Optional<CodeBlock> extractBranch(
            MethodDefinition.Model method,
            CodeBlock branch,
            BranchContext context,
            boolean planRecursively)
    {
        return planBranch(method, branch, context)
                .map(plan -> emitBranchHelper(method, plan, planRecursively, context.softDepth()));
    }

    private Optional<BranchPlan> planBranch(
            MethodDefinition.Model method,
            CodeBlock branch,
            BranchContext context)
    {
        if (branch.isEmpty()) {
            return Optional.empty();
        }

        boolean abrupt = endsAbruptly(branch);
        if (context.continuationDepth() + 1 + planner.maxGeneratedCallDepth(branch) > MAX_GENERATED_CALL_DEPTH) {
            return Optional.empty();
        }

        if (!isExtractableBranchBlock(branch, abrupt)) {
            return Optional.empty();
        }
        if (abrupt && isUnsupportedHiddenType(method.returnType())) {
            return Optional.empty();
        }

        LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
        collectDeclarations(branch, declarations);
        LinkedHashSet<Variable> writes = new LinkedHashSet<>();
        collectWrittenVariables(branch, writes);
        writes.removeAll(declarations);

        Optional<Variable> output = Optional.empty();
        if (!abrupt && !writes.isEmpty()) {
            Set<Variable> liveWrites = liveAtStart(context.liveAfter(), List.of(), writes, 2);
            if (liveWrites.size() > 1) {
                return Optional.empty();
            }
            output = liveWrites.stream().findFirst();
            if (output.map(Variable::type).filter(this::isUnsupportedHiddenType).isPresent()) {
                return Optional.empty();
            }
        }

        Optional<BranchLocals> branchLocals = analyzeBranchLocals(method, branch, declarations, writes, output, context);
        if (branchLocals.isEmpty()) {
            return Optional.empty();
        }
        BranchLocals resolved = branchLocals.orElseThrow();
        return Optional.of(new BranchPlan(branch, abrupt, output, resolved.locals(), writes, resolved.redeclared(), resolved.receiver()));
    }

    private Optional<BranchLocals> analyzeBranchLocals(
            MethodDefinition.Model method,
            CodeBlock branch,
            Set<Variable> declarations,
            Set<Variable> writes,
            Optional<Variable> liveOutput,
            BranchContext context)
    {
        if (!method.isStatic() && writes.stream().anyMatch(variable -> same(variable, method.thisVariable()))) {
            return Optional.empty();
        }
        // With raw jumps in the method, liveness and definite assignment are not tracked across
        // labels; fall back to read-only branch extraction (no outer local writes).
        if (context.hasRawJumps() && !writes.isEmpty()) {
            return Optional.empty();
        }
        LinkedHashSet<LocalValue> locals = new LinkedHashSet<>(ExpressionPlanner.locals(branch));
        locals.removeAll(declarations);
        LinkedHashSet<Variable> redeclared = new LinkedHashSet<>();
        for (Variable variable : writes) {
            boolean liveAtExit = liveOutput.filter(value -> same(value, variable)).isPresent();
            boolean readsIncoming = liveAtExit
                    ? readsIncomingValue(branch, variable)
                    : readsBeforeWrite(branch, variable);
            if (!readsIncoming) {
                redeclared.add(variable);
                locals.remove(variable);
            }
        }
        if (!context.hasRawJumps() && hasUnassignedLocal(method, locals, context.assignedBefore())) {
            return Optional.empty();
        }
        Optional<Variable> receiver = planner.hiddenReceiver(method, locals);
        if (planner.hasUnsupportedOwnerLocal(locals, receiver) || parameterSlots(locals) > 255) {
            return Optional.empty();
        }
        return Optional.of(new BranchLocals(locals, redeclared, receiver));
    }

    private boolean isUnsupportedHiddenType(ClassDesc type)
    {
        return planner.hiddenClass() && planner.referencesOwner(type);
    }

    private CodeBlock emitBranchHelper(
            MethodDefinition.Model method,
            BranchPlan plan,
            boolean planRecursively,
            int softDepthBudget)
    {
        String methodName = planner.helperName(baseSourceName(method.name()), "branches");
        ClassDesc returnType = plan.abrupt() ? method.returnType() : plan.output().map(Variable::type).orElse(CD_void);
        StatementPlanner.PreparedHelper prepared = planner.prepareHelper(
                methodName,
                returnType,
                plan.locals(),
                plan.receiver(),
                "structured branch extracted from " + method.name());
        MethodDefinition helper = prepared.definition();
        IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();
        planner.declareHelperLocals(helper, replacements, plan.redeclared(), plan.writes());

        helper.body().append(ExpressionPlanner.rewrite(plan.branch(), local -> replacements.getOrDefault(local, local)));
        if (!plan.abrupt()) {
            if (plan.output().isPresent()) {
                helper.body().ret(replacements.get(plan.output().orElseThrow()));
            }
            else {
                helper.body().ret();
            }
        }
        int helperIndex = planner.registerHelper(methodName, helper.build());
        if (planRecursively) {
            planner.queuePendingHelper(helperIndex, Math.max(0, softDepthBudget - 1));
        }

        BytecodeExpression call = planner.invokeHelper(methodName, helper.methodType(), plan.locals(), plan.receiver());
        if (plan.abrupt()) {
            return callThenReturn(call, method.returnType());
        }
        return CodeBlock.block(plan.output().map(variable -> variable.set(call)).orElse(call));
    }

    private static IfStatement rebuildIfChain(
            List<IfStatement> clauses,
            CodeBlock[] rewrittenTrues,
            int start,
            int end,
            CodeBlock trailingElse)
    {
        IfStatement last = clauses.get(end - 1);
        IfStatement result = last.rewrite(last.condition(), rewrittenTrues[end - 1], trailingElse);
        for (int index = end - 2; index >= start; index--) {
            IfStatement item = clauses.get(index);
            result = item.rewrite(item.condition(), rewrittenTrues[index], item.ifFalse().withStatements(List.of(result)));
        }
        return result;
    }

    private static List<Statement> combineLiveAfter(List<Statement> localRemaining, List<Statement> outerLiveAfter)
    {
        if (localRemaining.isEmpty()) {
            return outerLiveAfter;
        }
        if (outerLiveAfter.isEmpty()) {
            return localRemaining;
        }
        ArrayList<Statement> combined = new ArrayList<>(localRemaining.size() + outerLiveAfter.size());
        combined.addAll(localRemaining);
        combined.addAll(outerLiveAfter);
        return combined;
    }

    private static void recordAssignments(
            Statement statement,
            Set<Variable> declaredOuter,
            Set<Variable> assignedBefore,
            boolean hasRawJumps)
    {
        switch (statement) {
            case Statements.Declaration declaration -> declaredOuter.add(declaration.variable());
            case Statements.InitializedDeclaration declaration -> {
                declaredOuter.add(declaration.variable());
                if (!hasRawJumps) {
                    assignedBefore.add(declaration.variable());
                }
            }
            case BytecodeExpression _,
                 Statements.Expression _,
                 Statements.ConstructorInvocation _,
                 CodeBlock _,
                 IfStatement _,
                 ForLoop _,
                 WhileLoop _,
                 DoWhileLoop _,
                 SwitchStatement _,
                 TryCatch _ -> {
                if (hasRawJumps || assignedBefore.size() >= declaredOuter.size()) {
                    return;
                }
                LinkedHashSet<Variable> writes = new LinkedHashSet<>();
                collectWrittenVariables(statement, writes);
                for (Variable variable : writes) {
                    if (declaredOuter.contains(variable) &&
                            !assignedBefore.contains(variable) &&
                            writesOrExitsBeforeRead(statement, variable)) {
                        assignedBefore.add(variable);
                    }
                }
            }
            case Statements.Comment _,
                 Statements.Jump _,
                 Statements.LabelBinding _,
                 LoopJump _ -> {}
        }
    }

    private static boolean hasUnassignedLocal(MethodDefinition.Model method, Set<LocalValue> locals, Set<Variable> assignedBefore)
    {
        for (LocalValue local : locals) {
            if (local instanceof Variable variable &&
                    (method.isStatic() || different(variable, method.thisVariable())) &&
                    !assignedBefore.contains(variable)) {
                return true;
            }
        }
        return false;
    }

    private static int parameterSlots(Set<LocalValue> locals)
    {
        int slots = 0;
        for (LocalValue local : locals) {
            slots += ExpressionPlanner.slotSize(local.type());
        }
        return slots;
    }

    private static String baseSourceName(String methodName)
    {
        int branchSuffix = methodName.indexOf("$branches$");
        return branchSuffix >= 0 ? methodName.substring(0, branchSuffix) : methodName;
    }

    private enum ElseStatus
    {
        UNTRIED,
        EXTRACTED,
        FAILED,
    }

    private record PrefixChunk(BytecodeExpression call, boolean allArmsAbrupt)
    {
        private CodeBlock wrap(CodeBlock remainder)
        {
            if (allArmsAbrupt) {
                return prependStatement(new Statements.Expression(call), remainder);
            }
            return CodeBlock.block(IfStatement.builder()
                    .condition(call)
                    .otherwise(remainder)
                    .build());
        }
    }

    private record BranchContext(
            int triggerBudget,
            List<Statement> liveAfter,
            Set<Variable> declaredOuter,
            Set<Variable> assignedBefore,
            boolean hasRawJumps,
            int continuationDepth,
            int softDepthBudget)
    {
        private static BranchContext topLevel(int triggerBudget, boolean hasRawJumps, int continuationDepth, int softDepthBudget)
        {
            return new BranchContext(
                    triggerBudget,
                    List.of(),
                    Set.of(),
                    Set.of(),
                    hasRawJumps,
                    continuationDepth,
                    softDepthBudget);
        }

        private BranchContext withBlockState(
                List<Statement> liveAfter,
                Set<Variable> declaredOuter,
                Set<Variable> assignedBefore)
        {
            return new BranchContext(
                    triggerBudget,
                    liveAfter,
                    declaredOuter,
                    assignedBefore,
                    hasRawJumps,
                    continuationDepth,
                    softDepthBudget);
        }

        private int hardDepth()
        {
            return MAX_GENERATED_CALL_DEPTH - continuationDepth;
        }

        private int softDepth()
        {
            return Math.min(hardDepth(), softDepthBudget);
        }
    }

    private record BranchLocals(
            LinkedHashSet<LocalValue> locals,
            LinkedHashSet<Variable> redeclared,
            Optional<Variable> receiver) {}

    private record BranchPlan(
            CodeBlock branch,
            boolean abrupt,
            Optional<Variable> output,
            LinkedHashSet<LocalValue> locals,
            LinkedHashSet<Variable> writes,
            LinkedHashSet<Variable> redeclared,
            Optional<Variable> receiver) {}
}
