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
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static io.airlift.classfile.HelperNames.sanitize;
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
import static io.airlift.classfile.StatementPlanner.containsReturn;
import static io.airlift.classfile.StatementPlanner.endsAbruptly;
import static io.airlift.classfile.StatementPlanner.hasOversizedBranchStatement;
import static io.airlift.classfile.StatementPlanner.isExtractableBranch;
import static io.airlift.classfile.StatementPlanner.isExtractableBranchBlock;
import static io.airlift.classfile.StatementPlanner.isExtractableBranchStatement;
import static io.airlift.classfile.StatementPlanner.isInlineableTail;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.util.Objects.requireNonNull;

// Splits oversized if/else trees and flat else-if chains across helper methods.
//
// Top-level multi-output and mixed-return trees leverage an inlineable abrupt suffix (either tiny
// statements or a direct $tail$ continuation call emitted by StatementPlanner.extractTailContinuations).
// Normally completing multi-output trees inside hoistable loops without raw jumps keep one primary
// output as the helper return value and hoist 1-element typed out-array carriers outside the loop.
final class BranchPlanner
{
    private final StatementPlanner.Planner planner;
    private int nextOutCarrier;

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

    // Walks straight-line blocks and loop bodies forward, tracking outer declarations and
    // definite assignments in place without per-statement set copies.
    private CodeBlock extractBranches(MethodDefinition.Model method, CodeBlock block, BranchContext context)
    {
        if (ExpressionPlanner.estimate(block) <= context.triggerBudget() ||
                context.continuationDepth() >= MAX_GENERATED_CALL_DEPTH) {
            return block;
        }
        List<Statement> source = block.statements();
        int loopBudget = Math.min(context.triggerBudget(), planner.regionBudget());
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
                    CodeBlock rewritten = extractBranches(method, nested, statementContext.withoutTail());
                    statements.add(rewritten);
                    changed |= different(rewritten, nested);
                }
                case ForLoop loop -> changed |= extractLoopStatement(
                        method,
                        block.scope(),
                        loopBudget,
                        loop,
                        loop.body(),
                        loop.initializer().statements(),
                        List.of(loop.update(), loop.condition(), loop.body()),
                        source,
                        index,
                        context,
                        blockDeclared,
                        blockAssigned,
                        statements,
                        body -> loop.rewrite(loop.initializer(), loop.condition(), loop.update(), body));
                case WhileLoop loop -> changed |= extractLoopStatement(
                        method,
                        block.scope(),
                        loopBudget,
                        loop,
                        loop.body(),
                        List.of(),
                        List.of(loop.condition(), loop.body()),
                        source,
                        index,
                        context,
                        blockDeclared,
                        blockAssigned,
                        statements,
                        body -> loop.rewrite(loop.condition(), body));
                case DoWhileLoop loop -> changed |= extractLoopStatement(
                        method,
                        block.scope(),
                        loopBudget,
                        loop,
                        loop.body(),
                        List.of(),
                        List.of(loop.condition(), loop.body()),
                        source,
                        index,
                        context,
                        blockDeclared,
                        blockAssigned,
                        statements,
                        body -> loop.rewrite(loop.condition(), body));
                case IfStatement ifStatement -> {
                    if (ExpressionPlanner.estimate(ifStatement) <= context.triggerBudget()) {
                        statements.add(ifStatement);
                        break;
                    }
                    List<Statement> localRemaining = index + 1 < source.size() ? source.subList(index + 1, source.size()) : List.of();
                    List<Statement> nextLiveAfter = combineLiveAfter(localRemaining, context.liveAfter());
                    BranchContext statementContext = context.withBlockState(nextLiveAfter, blockDeclared, blockAssigned);
                    // Multi-output or mixed-return top-level trees inline a tiny abrupt suffix or a
                    // direct $tail$ call produced by extractTailContinuations with zero allocations.
                    if (context.tailEligible() &&
                            !localRemaining.isEmpty() &&
                            !endsAbruptly(ifStatement) &&
                            isExtractableBranchStatement(ifStatement, true) &&
                            !isUnsupportedHiddenType(method.returnType()) &&
                            (containsReturn(ifStatement) || hasAtLeastTwoLiveOuterWrites(ifStatement, nextLiveAfter, context.liveAfterBody())) &&
                            isInlineableTail(localRemaining)) {
                        Optional<List<Statement>> tailed = splitWithInlineTail(method, ifStatement, localRemaining, statementContext);
                        if (tailed.isPresent()) {
                            statements.addAll(tailed.orElseThrow());
                            return block.withStatements(statements);
                        }
                    }
                    // Out-array carriers are limited to hoistable loops so allocation stays O(1) per carrier per call.
                    if (planner.allowLoopCarriers() &&
                            !endsAbruptly(ifStatement) &&
                            context.hoistSink().isPresent() &&
                            isExtractableBranchStatement(ifStatement, false)) {
                        Set<Variable> ifLiveWrites = liveOuterWrites(ifStatement, nextLiveAfter, context.liveAfterBody());
                        if (ifLiveWrites.size() >= 2) {
                            Optional<List<Statement>> carried = splitMultiOutputWithCarriers(method, ifStatement, ifLiveWrites, statementContext);
                            if (carried.isPresent()) {
                                statements.addAll(carried.orElseThrow());
                                changed = true;
                                break;
                            }
                        }
                    }
                    Statement rewritten = splitIfStatement(method, ifStatement, statementContext, Optional.empty());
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
        return context.withBlockState(combineLiveAfter(localRemaining, context.liveAfter()), blockDeclared, blockAssigned);
    }

    // Appends an already-inlineable abrupt suffix (tiny statements or a direct $tail$ call) to
    // branches of a multi-output or mixed-return if statement, sharing depth fairly across any
    // downstream pending helpers reachable through the tail call.
    private Optional<List<Statement>> splitWithInlineTail(
            MethodDefinition.Model method,
            IfStatement ifStatement,
            List<Statement> tailSuffix,
            BranchContext context)
    {
        CodeBlock tailCallBlock = CodeBlock.block(tailSuffix.toArray(Statement[]::new));
        int tailCallHeight = planner.maxGeneratedCallDepth(tailCallBlock);
        int hardBranchBudget = context.hardDepthWithTail(tailCallHeight);
        if (hardBranchBudget <= 0) {
            return Optional.empty();
        }
        int downstreamPending = planner.downstreamPendingCount(tailCallBlock);
        int softBranchBudget = downstreamPending == 0
                ? Math.min(hardBranchBudget, Math.max(0, context.softDepth() - tailCallHeight))
                : Math.max(1, hardBranchBudget / (1 + downstreamPending));

        int branchMark = planner.helperCount();
        BranchContext tailContext = context.forTail(tailSuffix, tailCallHeight, softBranchBudget);
        Statement rewrittenIf = splitIfStatement(method, ifStatement, tailContext, Optional.of(tailCallBlock));
        if (planner.helperCount() == branchMark) {
            return Optional.empty();
        }
        if (endsAbruptly(rewrittenIf)) {
            return Optional.of(List.of(rewrittenIf));
        }
        ArrayList<Statement> combined = new ArrayList<>(1 + tailCallBlock.statements().size());
        combined.add(rewrittenIf);
        combined.addAll(tailCallBlock.statements());
        return Optional.of(combined);
    }

    // Keeps one primary live output as the helper return value and demotes additional live
    // outputs into 1-element typed array carriers hoisted outside the enclosing loop.
    private Optional<List<Statement>> splitMultiOutputWithCarriers(
            MethodDefinition.Model method,
            IfStatement ifStatement,
            Set<Variable> ifLiveWrites,
            BranchContext context)
    {
        HoistSink hoistSink = context.hoistSink().orElseThrow();
        Optional<Variable> primaryOutput = ifLiveWrites.stream()
                .filter(variable -> !isUnsupportedHiddenType(variable.type()))
                .filter(variable -> !variable.type().equals(ConstantDescs.CD_boolean))
                .findFirst()
                .or(() -> ifLiveWrites.stream()
                        .filter(variable -> !isUnsupportedHiddenType(variable.type()))
                        .findFirst());

        LinkedHashMap<Variable, Variable> carriers = new LinkedHashMap<>();
        LinkedHashMap<Variable, Boolean> overwrites = new LinkedHashMap<>();
        for (Variable variable : ifLiveWrites) {
            if (primaryOutput.filter(primary -> same(primary, variable)).isPresent()) {
                continue;
            }
            boolean variableOverwrites = writesOrExitsBeforeRead(ifStatement, variable);
            if (!variableOverwrites && !context.assignedBefore().contains(variable)) {
                return Optional.empty();
            }
            ClassDesc carrierType = variable.type().isPrimitive()
                    ? variable.type().arrayType()
                    : ConstantDescs.CD_Object.arrayType();
            Variable carrier = new Variable(sanitize(variable.name()) + "$out$" + ++nextOutCarrier, carrierType, hoistSink.scope());
            carriers.put(variable, carrier);
            overwrites.put(variable, variableOverwrites);
        }

        int originalEstimate = ExpressionPlanner.estimate(ifStatement);
        IfStatement rewrittenIf = rewriteOutCarriers(ifStatement, carriers);
        HashSet<Variable> splitDeclared = new HashSet<>(context.declaredOuter());
        splitDeclared.addAll(carriers.values());
        HashSet<Variable> splitAssigned = new HashSet<>(context.assignedBefore());
        splitAssigned.addAll(carriers.values());

        int helperMark = planner.helperCount();
        Statement splitIf = splitIfStatement(
                method,
                rewrittenIf,
                context.withoutTail(splitDeclared, splitAssigned),
                Optional.empty());
        int createdHelpers = planner.helperCount() - helperMark;
        if (createdHelpers == 0) {
            return Optional.empty();
        }
        // If carrier rewriting moved a single monolithic arm into one helper that cannot split
        // further and is at least as large as the original if, drop carriers to avoid code bloat.
        if (createdHelpers == 1) {
            CodeBlock helperBody = planner.helperBody(helperMark);
            if (!hasOversizedBranchStatement(helperBody, planner.regionBudget()) &&
                    ExpressionPlanner.estimate(helperBody) >= originalEstimate) {
                planner.rollBack(helperMark);
                return Optional.empty();
            }
        }

        planner.markUsedLoopCarriers();
        for (Variable carrier : carriers.values()) {
            hoistSink.declarations().add(new Statements.InitializedDeclaration(carrier, BytecodeExpressions.newArray(carrier.type(), 1)));
        }
        ArrayList<Statement> replacement = new ArrayList<>();
        for (Map.Entry<Variable, Variable> entry : carriers.entrySet()) {
            Variable variable = entry.getKey();
            if (!overwrites.get(variable)) {
                replacement.add(new Statements.Expression(entry.getValue().setElement(0, variable)));
            }
        }
        replacement.add(splitIf);
        for (Map.Entry<Variable, Variable> entry : carriers.entrySet()) {
            Variable variable = entry.getKey();
            replacement.add(new Statements.Expression(variable.set(readCarrier(entry.getValue(), variable.type()))));
        }
        return Optional.of(replacement);
    }

    // Rewrites oversized if/else trees inside a loop body, enabling loop-hoisted out-array
    // carriers when the method has no raw jumps.
    private boolean extractLoopStatement(
            MethodDefinition.Model method,
            Object blockScope,
            int loopBudget,
            Statement loop,
            CodeBlock loopBody,
            List<Statement> initializerStatements,
            List<Statement> nextIteration,
            List<Statement> source,
            int index,
            BranchContext context,
            Set<Variable> blockDeclared,
            Set<Variable> blockAssigned,
            List<Statement> statements,
            Function<CodeBlock, Statement> rebuildLoop)
    {
        if (ExpressionPlanner.estimate(loopBody) <= loopBudget) {
            statements.add(loop);
            return false;
        }
        BranchContext statementContext = statementContext(source, index, context, blockDeclared, blockAssigned);
        Set<Variable> loopDeclared = statementContext.declaredOuter();
        Set<Variable> loopAssigned = statementContext.assignedBefore();
        if (!initializerStatements.isEmpty()) {
            HashSet<Variable> declared = new HashSet<>(loopDeclared);
            HashSet<Variable> assigned = new HashSet<>(loopAssigned);
            for (Statement initStatement : initializerStatements) {
                recordAssignments(initStatement, declared, assigned, statementContext.hasRawJumps());
            }
            loopDeclared = declared;
            loopAssigned = assigned;
        }
        List<LocalValue> loopLiveAfterBody = loopLiveAfterBody(
                statementContext.declaredOuter(),
                loopDeclared,
                statementContext.liveAfter(),
                statementContext.liveAfterBody(),
                nextIteration);
        Optional<HoistSink> activeSink = statementContext.hasRawJumps()
                ? Optional.empty()
                : Optional.of(statementContext.hoistSink().orElseGet(() -> new HoistSink(blockScope, new ArrayList<>())));
        boolean ownsSink = statementContext.hoistSink().isEmpty() && activeSink.isPresent();
        BranchContext loopContext = statementContext.forLoop(loopBudget, loopLiveAfterBody, loopDeclared, loopAssigned, activeSink);
        CodeBlock rewrittenBody = extractBranches(method, loopBody, loopContext);
        Statement rewrittenLoop = rebuildLoop.apply(rewrittenBody);
        List<Statement> hoisted = ownsSink ? activeSink.orElseThrow().declarations() : List.of();
        statements.addAll(hoisted);
        statements.add(rewrittenLoop);
        return !hoisted.isEmpty() || different(rewrittenLoop, loop);
    }

    // Flattens an oversized if/else-if chain, shrinks individually large branches first, and
    // partitions any remaining oversized chain into helpers chained through the trailing else.
    private Statement splitIfStatement(
            MethodDefinition.Model method,
            IfStatement ifStatement,
            BranchContext context,
            Optional<CodeBlock> tailContinuation)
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
        BranchContext nestedContext = context.withoutTail();
        for (int index = 0; index < clauseCount; index++) {
            CodeBlock branch = clauses.get(index).ifTrue();
            int branchEstimate = ExpressionPlanner.estimate(branch);
            CodeBlock rewritten = branch;
            if (branchEstimate > branchBudget || (singleClauseWithoutElse && branchEstimate > TINY_BRANCH_ESTIMATE)) {
                armAttempted[index] = true;
                rewritten = extractBranch(method, branch, context, true, tailContinuation)
                        .orElseGet(() -> extractBranches(method, branch, nestedContext));
            }
            rewrittenTrues[index] = rewritten;
            branchesChanged |= different(rewritten, branch);
        }
        CodeBlock rewrittenElse = originalElse;
        ElseStatus elseStatus = ElseStatus.UNTRIED;
        if (!originalElse.isEmpty() && ExpressionPlanner.estimate(originalElse) > branchBudget) {
            Optional<CodeBlock> extractedElse = extractBranch(method, originalElse, context, true, tailContinuation);
            if (extractedElse.isPresent()) {
                rewrittenElse = extractedElse.orElseThrow();
                elseStatus = ElseStatus.EXTRACTED;
            }
            else {
                rewrittenElse = extractBranches(method, originalElse, nestedContext);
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
                    context,
                    tailContinuation);
            if (chunked.isPresent()) {
                return chunked.orElseThrow();
            }
            branchesChanged |= shrinkInlineBranches(
                    method,
                    rewrittenTrues,
                    armAttempted,
                    0,
                    clauseCount,
                    context,
                    tailContinuation);
            if (elseStatus == ElseStatus.UNTRIED && !rewrittenElse.isEmpty() && ExpressionPlanner.estimate(rewrittenElse) > TINY_BRANCH_ESTIMATE) {
                Optional<CodeBlock> shrunkElse = extractBranch(method, rewrittenElse, context, true, tailContinuation);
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
            BranchContext context,
            Optional<CodeBlock> tailContinuation)
    {
        int maxArmDepth = planner.maxGeneratedCallDepth(rewrittenElse);
        for (CodeBlock arm : rewrittenTrues) {
            maxArmDepth = Math.max(maxArmDepth, planner.maxGeneratedCallDepth(arm));
        }
        int extraArmDepth = Math.max(0, maxArmDepth - context.tailCallHeight());
        int hardMaxChunks = context.hardDepth() - extraArmDepth;
        if (hardMaxChunks <= 0) {
            return Optional.empty();
        }
        int remainingSoftChunks = context.softDepth() - extraArmDepth;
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
            if (context.continuationDepth() == 0 && maxArmDepth == 0 && context.tailCallHeight() == 0 && hardMaxChunks == MAX_GENERATED_CALL_DEPTH) {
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
                        Optional<CodeBlock> extracted = extractBranch(method, rewrittenElse, context, false, tailContinuation);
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
                Optional<BranchPlan> plan = planBranch(method, chunkBody, context, tailContinuation);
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
                    Optional<BranchPlan> candidatePlan = planBranch(method, suffixBody, context, tailContinuation);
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

                if (tailContinuation.isEmpty() && split - start >= 3) {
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
                        CodeBlock remainder = shrinkInlineBranches(method, rewrittenTrues, armAttempted, split - 1, split, context, tailContinuation)
                                ? CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, split - 1, split, continuation))
                                : blockerChain;
                        continuation = prefixed.orElseThrow().wrap(remainder);
                        extractedAny = true;
                        tailClean = false;
                        continue;
                    }
                }
                extractedAny |= shrinkInlineBranches(
                        method,
                        rewrittenTrues,
                        armAttempted,
                        start,
                        split,
                        context,
                        tailContinuation);
                continuation = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, start, split, continuation));
                tailClean = false;
                continue;
            }

            Optional<PrefixChunk> prefixed = tailContinuation.isEmpty()
                    ? extractPrefixChunk(method, clauses, rewrittenTrues, start, clauseEnd, continuation, context)
                    : Optional.empty();
            if (prefixed.isPresent()) {
                continuation = prefixed.orElseThrow().wrap(continuation);
                extractedAny = true;
            }
            else {
                extractedAny |= shrinkInlineBranches(
                        method,
                        rewrittenTrues,
                        armAttempted,
                        start,
                        clauseEnd,
                        context,
                        tailContinuation);
                continuation = CodeBlock.block(rebuildIfChain(clauses, rewrittenTrues, start, clauseEnd, continuation));
            }
        }

        int headEnd = starts.get(1);
        if (!tailClean) {
            IfStatement preliminary = rebuildIfChain(clauses, rewrittenTrues, 0, headEnd, continuation);
            if (ExpressionPlanner.estimate(preliminary) > planner.regionBudget()) {
                extractedAny |= shrinkInlineBranches(
                        method,
                        rewrittenTrues,
                        armAttempted,
                        0,
                        headEnd,
                        context,
                        tailContinuation);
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
            BranchContext context,
            Optional<CodeBlock> tailContinuation)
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
            Optional<CodeBlock> rewritten = extractBranch(method, branch, context, true, tailContinuation);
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
            if (!liveAtStart(liveAfterConditions, context.liveAfterBody(), conditionWrites, 1).isEmpty()) {
                return Optional.empty();
            }
        }
        if (!normalArmWrites.isEmpty() &&
                !liveAtStart(context.liveAfter(), context.liveAfterBody(), normalArmWrites, 1).isEmpty()) {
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

    // Extracts a single eligible branch block (optionally followed by tailContinuation) into a
    // helper when it ends abruptly or modifies at most one live outer local.
    private Optional<CodeBlock> extractBranch(
            MethodDefinition.Model method,
            CodeBlock branch,
            BranchContext context,
            boolean planRecursively,
            Optional<CodeBlock> tailContinuation)
    {
        return planBranch(method, branch, context, tailContinuation)
                .map(plan -> emitBranchHelper(method, plan, planRecursively, context.softDepth()));
    }

    private Optional<BranchPlan> planBranch(
            MethodDefinition.Model method,
            CodeBlock branch,
            BranchContext context,
            Optional<CodeBlock> tailContinuation)
    {
        if (branch.isEmpty()) {
            return Optional.empty();
        }

        boolean alreadyAbrupt = endsAbruptly(branch);
        boolean appendsTail = !alreadyAbrupt && tailContinuation.isPresent();
        boolean abrupt = alreadyAbrupt || tailContinuation.isPresent();
        CodeBlock effectiveBranch = appendsTail
                ? appendBlock(branch, tailContinuation.orElseThrow())
                : branch;
        int childDepth = planner.maxGeneratedCallDepth(effectiveBranch);
        if (appendsTail) {
            childDepth = Math.max(childDepth, context.tailCallHeight());
        }
        if (context.continuationDepth() + 1 + childDepth > MAX_GENERATED_CALL_DEPTH) {
            return Optional.empty();
        }

        if (!isExtractableBranchBlock(effectiveBranch, abrupt)) {
            return Optional.empty();
        }
        if (abrupt && isUnsupportedHiddenType(method.returnType())) {
            return Optional.empty();
        }

        LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
        collectDeclarations(effectiveBranch, declarations);
        LinkedHashSet<Variable> writes = new LinkedHashSet<>();
        collectWrittenVariables(effectiveBranch, writes);
        writes.removeAll(declarations);

        Optional<Variable> output = Optional.empty();
        if (!abrupt && !writes.isEmpty()) {
            Set<Variable> liveWrites = liveAtStart(context.liveAfter(), context.liveAfterBody(), writes, 2);
            if (liveWrites.size() > 1) {
                return Optional.empty();
            }
            output = liveWrites.stream().findFirst();
            if (output.map(Variable::type).filter(this::isUnsupportedHiddenType).isPresent()) {
                return Optional.empty();
            }
        }

        Optional<BranchLocals> branchLocals = analyzeBranchLocals(method, effectiveBranch, declarations, writes, abrupt ? Optional.empty() : output, context);
        if (branchLocals.isEmpty()) {
            return Optional.empty();
        }
        BranchLocals resolved = branchLocals.orElseThrow();
        return Optional.of(new BranchPlan(effectiveBranch, abrupt, output, resolved.locals(), writes, resolved.redeclared(), resolved.receiver()));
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

    private static List<LocalValue> loopLiveAfterBody(
            Set<Variable> outerDeclared,
            Set<Variable> loopDeclared,
            List<Statement> afterLoop,
            List<? extends LocalValue> liveAfterOuter,
            List<Statement> nextIteration)
    {
        LinkedHashSet<LocalValue> live = new LinkedHashSet<>(liveAfterOuter);
        Set<Variable> liveAfterLoop = liveAtStart(afterLoop, liveAfterOuter, outerDeclared, Integer.MAX_VALUE);
        Set<Variable> liveNextIteration = liveAtStart(nextIteration, List.of(), loopDeclared, Integer.MAX_VALUE);
        for (Variable variable : loopDeclared) {
            if (liveAfterLoop.contains(variable) || liveNextIteration.contains(variable)) {
                live.add(variable);
            }
        }
        return List.copyOf(live);
    }

    private static Set<Variable> liveOuterWrites(
            Statement statement,
            List<Statement> liveAfter,
            List<? extends LocalValue> liveAfterBody)
    {
        Set<Variable> writes = outerWrites(statement);
        return liveAtStart(liveAfter, liveAfterBody, writes, Integer.MAX_VALUE);
    }

    private static boolean hasAtLeastTwoLiveOuterWrites(
            Statement statement,
            List<Statement> liveAfter,
            List<? extends LocalValue> liveAfterBody)
    {
        Set<Variable> writes = outerWrites(statement);
        if (writes.size() < 2) {
            return false;
        }
        return liveAtStart(liveAfter, liveAfterBody, writes, 2).size() >= 2;
    }

    private static Set<Variable> outerWrites(Statement statement)
    {
        LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
        collectDeclarations(statement, declarations);
        LinkedHashSet<Variable> writes = new LinkedHashSet<>();
        collectWrittenVariables(statement, writes);
        writes.removeAll(declarations);
        return writes;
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
        int tailSuffix = methodName.indexOf("$tail$");
        int cut = branchSuffix < 0 ? tailSuffix : (tailSuffix < 0 ? branchSuffix : Math.min(branchSuffix, tailSuffix));
        return cut >= 0 ? methodName.substring(0, cut) : methodName;
    }

    private static CodeBlock appendBlock(CodeBlock branch, CodeBlock tail)
    {
        ArrayList<Statement> combined = new ArrayList<>(branch.statements().size() + tail.statements().size());
        combined.addAll(branch.statements());
        combined.addAll(tail.statements());
        return branch.withStatements(combined);
    }

    private static BytecodeExpression readCarrier(Variable carrier, ClassDesc type)
    {
        BytecodeExpression element = carrier.getElement(0);
        if (type.isPrimitive() || type.equals(ConstantDescs.CD_Object)) {
            return element;
        }
        return element.cast(type);
    }

    private static BytecodeExpression incrementCarrier(Variable carrier, ClassDesc type)
    {
        BytecodeExpression incremented = carrier.getElement(0).add(BytecodeExpressions.constantInt(1));
        if (!type.equals(ConstantDescs.CD_int)) {
            incremented = incremented.cast(type);
        }
        return carrier.setElement(0, incremented);
    }

    private static IfStatement rewriteOutCarriers(IfStatement ifStatement, Map<Variable, Variable> carriers)
    {
        return IfStatement.rewriteChain(
                ifStatement,
                condition -> rewriteOutCarriersExpression(condition, carriers),
                block -> rewriteOutCarriersBlock(block, carriers));
    }

    private static CodeBlock rewriteOutCarriersBlock(CodeBlock block, Map<Variable, Variable> carriers)
    {
        if (block.isEmpty()) {
            return block;
        }
        ArrayList<Statement> statements = new ArrayList<>(block.statements().size());
        boolean changed = false;
        for (Statement statement : block.statements()) {
            Statement rewritten = rewriteOutCarriersStatement(statement, carriers);
            statements.add(rewritten);
            changed |= different(rewritten, statement);
        }
        return changed ? block.withStatements(statements) : block;
    }

    private static Statement rewriteOutCarriersStatement(Statement statement, Map<Variable, Variable> carriers)
    {
        return switch (statement) {
            case BytecodeExpression expression -> rewriteOutCarriersExpression(expression, carriers);
            case Statements.Expression expression -> {
                BytecodeExpression rewritten = rewriteOutCarriersExpression(expression.expression(), carriers);
                yield same(rewritten, expression.expression()) ? expression : new Statements.Expression(rewritten);
            }
            case Statements.InitializedDeclaration declaration -> {
                BytecodeExpression initializer = rewriteOutCarriersExpression(declaration.initializer(), carriers);
                yield same(initializer, declaration.initializer()) ? declaration : new Statements.InitializedDeclaration(declaration.variable(), initializer);
            }
            case CodeBlock block -> rewriteOutCarriersBlock(block, carriers);
            case IfStatement value -> rewriteOutCarriers(value, carriers);
            case Statements.Declaration _,
                 Statements.Comment _,
                 DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> statement;
        };
    }

    private static BytecodeExpression rewriteOutCarriersExpression(BytecodeExpression expression, Map<Variable, Variable> carriers)
    {
        return switch (expression) {
            case LocalValue local -> {
                if (local instanceof Variable variable) {
                    Variable carrier = carriers.get(variable);
                    if (carrier != null) {
                        yield readCarrier(carrier, variable.type());
                    }
                }
                yield local;
            }
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                CodeBlock setup = rewriteOutCarriersBlock(plan.setup(), carriers);
                BytecodeExpression value = rewriteOutCarriersExpression(plan.value(), carriers);
                yield same(setup, plan.setup()) && same(value, plan.value())
                        ? synthetic
                        : new StatementPlanner.PlannedSyntheticExpression(synthetic.type(), setup, value, synthetic.toString());
            }
            case CoreExpression core -> {
                if (!core.mayReferenceLocals()) {
                    yield core;
                }
                yield switch (core.node()) {
                    case ExpressionNode.SetVariable set -> {
                        BytecodeExpression value = rewriteOutCarriersExpression(set.value(), carriers);
                        Variable carrier = carriers.get(set.variable());
                        if (carrier != null) {
                            yield carrier.setElement(0, value);
                        }
                        yield same(value, set.value()) ? core : new CoreExpression(new ExpressionNode.SetVariable(set.type(), set.variable(), value));
                    }
                    case ExpressionNode.Increment increment -> {
                        Variable carrier = carriers.get(increment.variable());
                        yield carrier != null ? incrementCarrier(carrier, increment.variable().type()) : core;
                    }
                    case ExpressionNode.Constant _,
                         ExpressionNode.Binary _,
                         ExpressionNode.Unary _,
                         ExpressionNode.Cast _,
                         ExpressionNode.InstanceOf _,
                         ExpressionNode.InlineIf _,
                         ExpressionNode.ArrayLength _,
                         ExpressionNode.ArrayGet _,
                         ExpressionNode.ArraySet _,
                         ExpressionNode.NewArray _,
                         ExpressionNode.FieldGet _,
                         ExpressionNode.FieldSet _,
                         ExpressionNode.Invoke _,
                         ExpressionNode.NewInstance _,
                         ExpressionNode.DynamicConstant _,
                         ExpressionNode.BoundConstant _,
                         ExpressionNode.PlaceholderConstant _,
                         ExpressionNode.BoundMethodHandleInvocation _,
                         ExpressionNode.PlaceholderHandleInvocation _,
                         ExpressionNode.LinkedMethodInvocation _,
                         ExpressionNode.InvokeDynamic _,
                         ExpressionNode.Adapter _ -> {
                        ExpressionNode rewritten = ExpressionPlanner.rewriteChildren(core.node(), child -> rewriteOutCarriersExpression(child, carriers));
                        yield rewritten.equals(core.node()) ? core : new CoreExpression(rewritten);
                    }
                };
            }
        };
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

    private record HoistSink(Object scope, List<Statement> declarations) {}

    private record BranchLocals(
            LinkedHashSet<LocalValue> locals,
            LinkedHashSet<Variable> redeclared,
            Optional<Variable> receiver) {}

    private record BranchContext(
            int triggerBudget,
            List<Statement> liveAfter,
            List<? extends LocalValue> liveAfterBody,
            Set<Variable> declaredOuter,
            Set<Variable> assignedBefore,
            boolean hasRawJumps,
            boolean tailEligible,
            Optional<HoistSink> hoistSink,
            int continuationDepth,
            int tailCallHeight,
            int softDepthBudget)
    {
        private static BranchContext topLevel(int triggerBudget, boolean hasRawJumps, int continuationDepth, int softDepthBudget)
        {
            return new BranchContext(
                    triggerBudget,
                    List.of(),
                    List.of(),
                    Set.of(),
                    Set.of(),
                    hasRawJumps,
                    !hasRawJumps,
                    Optional.empty(),
                    continuationDepth,
                    0,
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
                    liveAfterBody,
                    declaredOuter,
                    assignedBefore,
                    hasRawJumps,
                    tailEligible,
                    hoistSink,
                    continuationDepth,
                    tailCallHeight,
                    softDepthBudget);
        }

        private BranchContext forLoop(
                int loopBudget,
                List<LocalValue> loopLiveAfterBody,
                Set<Variable> loopDeclared,
                Set<Variable> loopAssigned,
                Optional<HoistSink> activeSink)
        {
            return new BranchContext(
                    loopBudget,
                    List.of(),
                    loopLiveAfterBody,
                    loopDeclared,
                    loopAssigned,
                    hasRawJumps,
                    false,
                    activeSink,
                    continuationDepth,
                    0,
                    softDepthBudget);
        }

        private BranchContext forTail(List<Statement> tailLiveAfter, int tailCallHeight, int softDepthBudget)
        {
            return new BranchContext(
                    triggerBudget,
                    tailLiveAfter,
                    List.of(),
                    declaredOuter,
                    assignedBefore,
                    hasRawJumps,
                    false,
                    hoistSink,
                    continuationDepth,
                    tailCallHeight,
                    softDepthBudget);
        }

        private BranchContext withoutTail()
        {
            return withoutTail(declaredOuter, assignedBefore);
        }

        private BranchContext withoutTail(Set<Variable> declaredOuter, Set<Variable> assignedBefore)
        {
            return new BranchContext(
                    triggerBudget,
                    liveAfter,
                    liveAfterBody,
                    declaredOuter,
                    assignedBefore,
                    hasRawJumps,
                    false,
                    hoistSink,
                    continuationDepth,
                    0,
                    softDepthBudget);
        }

        private int hardDepth()
        {
            return hardDepthWithTail(tailCallHeight);
        }

        private int hardDepthWithTail(int extraTailHeight)
        {
            return MAX_GENERATED_CALL_DEPTH - continuationDepth - extraTailHeight;
        }

        private int softDepth()
        {
            return Math.min(hardDepth(), softDepthBudget);
        }
    }

    private record BranchPlan(
            CodeBlock branch,
            boolean abrupt,
            Optional<Variable> output,
            LinkedHashSet<LocalValue> locals,
            LinkedHashSet<Variable> writes,
            LinkedHashSet<Variable> redeclared,
            Optional<Variable> receiver) {}
}
