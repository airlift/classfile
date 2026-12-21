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
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.airlift.classfile.HelperNames.sanitize;
import static io.airlift.classfile.Identity.different;
import static io.airlift.classfile.Identity.same;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.lang.reflect.AccessFlag.SYNTHETIC;
import static java.util.Objects.requireNonNull;

final class StatementPlanner
{
    // Model estimates are deliberately architecture-independent and are normally larger than
    // emitted bytecode. Give the whole method more trigger headroom so an ordinary method is not
    // split prematurely, then use a tighter grouping budget so extracted helpers remain below the
    // JIT target selected by CompilationPolicy.
    private static final int METHOD_ESTIMATE_TO_CODE_BUDGET_RATIO = 3;
    static final int REGION_ESTIMATE_TO_CODE_BUDGET_RATIO = 2;
    private static final int JIT_COMPLEXITY_ESTIMATE_BUDGET = 7_200;
    private static final int MIN_COMPLEX_INVOCATIONS_PER_BLOCK = 2;
    private static final int MAX_CONTINUATION_DEPTH = 256;
    private static final int MIN_FINAL_CHUNK_BUDGET_DIVISOR = 8;
    private static final int SWITCH_DISPATCH_FANOUT = 16;
    private static final int[] EMPTY_INTS = {};
    private static final BitSet EMPTY_BITSET = new BitSet(0);

    private StatementPlanner() {}

    static Result plan(ClassModel definition, CompilationPolicy policy, Set<String> expressionHelpers, boolean hiddenClass)
    {
        requireNonNull(expressionHelpers, "expressionHelpers is null");
        Planner planner = new Planner(
                definition,
                Math.max(64, policy.targetMethodCodeLimit() * METHOD_ESTIMATE_TO_CODE_BUDGET_RATIO),
                Math.max(64, policy.targetMethodCodeLimit() * REGION_ESTIMATE_TO_CODE_BUDGET_RATIO),
                Math.max(1, policy.hardMethodCodeLimit() * 9 / 10),
                policy.targetMethodCodeLimit(),
                policy.frequentInlineSize(),
                hiddenClass,
                expressionHelpers);
        ArrayList<MethodDefinition.Model> methods = new ArrayList<>();
        boolean changed = false;
        for (MethodDefinition.Model method : definition.methods()) {
            MethodDefinition.Model planned = planner.method(method);
            methods.add(planned);
            changed |= different(planned, method);
        }
        if (!changed && planner.helpers.isEmpty()) {
            return new Result(definition, List.of());
        }
        methods.addAll(planner.helpers);
        return new Result(new ClassModel(
                definition.access(),
                definition.type(),
                definition.superClass(),
                definition.interfaces(),
                definition.fields(),
                methods,
                definition.kind(),
                definition.recordComponents(),
                definition.signature(),
                definition.sourceFile(),
                definition.visibleAnnotations(),
                definition.invisibleAnnotations()), List.copyOf(planner.names));
    }

    record Result(ClassModel model, List<String> generatedMethods) {}

    private static final class Planner
    {
        private final ClassDesc owner;
        private final int methodBudget;
        private final int regionBudget;
        private final int continuationHardEstimateBudget;
        private final int complexSequenceBudget;
        private final int complexRegionBudget;
        private final int complexBlockEstimate;
        private final boolean hiddenClass;
        private final Set<String> expressionHelpers;
        private final ArrayList<MethodDefinition.Model> helpers = new ArrayList<>();
        private final ArrayList<String> names = new ArrayList<>();
        private final HelperNames helperNames;
        private int nextSwitchKey;

        private Planner(
                ClassModel definition,
                int methodBudget,
                int regionBudget,
                int continuationHardEstimateBudget,
                int targetMethodCodeLimit,
                int frequentInlineSize,
                boolean hiddenClass,
                Set<String> expressionHelpers)
        {
            this.owner = definition.type();
            this.methodBudget = methodBudget;
            this.regionBudget = regionBudget;
            this.continuationHardEstimateBudget = continuationHardEstimateBudget;
            this.complexSequenceBudget = Math.min(targetMethodCodeLimit, JIT_COMPLEXITY_ESTIMATE_BUDGET);
            this.complexRegionBudget = Math.max(64, complexSequenceBudget * 2 / 3);
            // Repeated, invocation-dense scoped blocks can exhaust C2's graph and inlining budgets
            // before reaching the ordinary huge-method target. Disable this secondary trigger for
            // intentionally tiny policies where it would dominate the authored target.
            this.complexBlockEstimate = complexSequenceBudget > frequentInlineSize * 2 ? frequentInlineSize : Integer.MAX_VALUE;
            this.hiddenClass = hiddenClass;
            this.expressionHelpers = Set.copyOf(expressionHelpers);
            helperNames = new HelperNames(definition);
        }

        private MethodDefinition.Model method(MethodDefinition.Model method)
        {
            return method(method, methodBudget);
        }

        private MethodDefinition.Model method(MethodDefinition.Model method, int triggerBudget)
        {
            if (!method.hasBody() || method.isConstructor() || method.isClassInitializer() || expressionHelpers.contains(method.name())) {
                return method;
            }
            BodyAnalysis analysis = analyze(method.body());
            if (!analysis.needsPlanning(triggerBudget)) {
                return method;
            }
            if (analysis.hasSynthetic()) {
                CodeBlock planned = planSyntheticSetups(method, method.body());
                if (different(planned, method.body())) {
                    method = copy(method, planned);
                    analysis = analyze(planned);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            if (analysis.largestBranch() > triggerBudget) {
                CodeBlock branches = extractBranches(method, method.body(), triggerBudget);
                if (different(branches, method.body())) {
                    method = copy(method, branches);
                    analysis = analyze(branches);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            if (analysis.estimate() > triggerBudget) {
                CodeBlock switchBody = extractSwitchRanges(method, method.body());
                if (different(switchBody, method.body())) {
                    method = copy(method, switchBody);
                    analysis = analyze(switchBody);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            boolean ordinaryPlanning = analysis.estimate() > triggerBudget;
            if (ordinaryPlanning && analysis.initializers() >= 2 && method.body().labels().isEmpty()) {
                CodeBlock scoped = scopeTemporaries(method.body());
                if (different(scoped, method.body())) {
                    method = copy(method, scoped);
                }
            }
            CodeBlock body = extract(method, List.of(), !ordinaryPlanning);
            // An unchanged body is already known to exceed the trigger budget.
            if (ordinaryPlanning && (same(body, method.body()) || ExpressionPlanner.estimate(body) > triggerBudget)) {
                body = extractTailContinuations(method, body);
            }
            return same(body, method.body()) ? method : copy(method, body);
        }

        private BodyAnalysis analyze(CodeBlock body)
        {
            int bodyEstimate = 0;
            int initializers = 0;
            int largestBranch = 0;
            boolean hasSynthetic = false;
            int count = 0;
            int estimate = 0;
            int invocations = 0;
            boolean complexScopedBlocks = false;
            for (Statement statement : body.statements()) {
                ExpressionPlanner.Metrics metrics = ExpressionPlanner.metrics(statement);
                bodyEstimate += metrics.estimate();
                hasSynthetic |= metrics.hasSynthetic();
                if (statement instanceof Statements.InitializedDeclaration) {
                    initializers++;
                }
                if (statement instanceof CodeBlock || statement instanceof IfStatement) {
                    largestBranch = Math.max(largestBranch, metrics.estimate());
                }
                if (statement instanceof Statements.Comment) {
                    continue;
                }
                if (!(statement instanceof CodeBlock block) || !isExtractableBlock(block)) {
                    complexScopedBlocks |= isComplexScopedBlockSequence(count, estimate, invocations);
                    count = 0;
                    estimate = 0;
                    invocations = 0;
                    continue;
                }
                count++;
                estimate += metrics.estimate();
                invocations += metrics.invocations();
            }
            complexScopedBlocks |= isComplexScopedBlockSequence(count, estimate, invocations);
            return new BodyAnalysis(bodyEstimate, complexScopedBlocks, hasSynthetic, initializers, largestBranch);
        }

        // Some generators place a fresh temporary and its consumer side by side for each
        // field, all in the method scope. Recognize runs of these pairs as scoped blocks.
        // Without method labels there is no back edge that can extend a temporary's lifetime.
        private static CodeBlock scopeTemporaries(CodeBlock body)
        {
            List<Statement> statements = body.statements();
            Map<LocalValue, Integer> lastUses = ExpressionPlanner.lastUses(statements);
            ArrayList<Statement> result = new ArrayList<>();
            int start = 0;
            for (int index = 0; index + 1 < statements.size(); index++) {
                int end = index;
                while (end + 1 < statements.size() &&
                        statements.get(end) instanceof Statements.InitializedDeclaration declaration &&
                        lastUses.getOrDefault(declaration.variable(), -1) == end + 1 &&
                        (statements.get(end + 1) instanceof Statements.Expression || statements.get(end + 1) instanceof IfStatement) &&
                        isExtractableStatement(declaration) && isExtractableStatement(statements.get(end + 1)) &&
                        StructuredDepth.canWrap(declaration) && StructuredDepth.canWrap(statements.get(end + 1))) {
                    end += 2;
                }
                // At least two pairs are needed to reuse a slot. Keep the body's scope
                // token so the declarations retain their owner, while each nested block
                // releases its slots independently.
                if (end - index >= 4) {
                    result.addAll(statements.subList(start, index));
                    for (int pair = index; pair < end; pair += 2) {
                        result.add(body.withStatements(List.of(statements.get(pair), statements.get(pair + 1))));
                    }
                    start = end;
                    index = end - 1;
                }
            }
            if (start == 0) {
                return body;
            }
            result.addAll(statements.subList(start, statements.size()));
            return body.withStatements(result);
        }

        private boolean isComplexScopedBlockSequence(int count, int estimate, int invocations)
        {
            return count >= 2 &&
                    estimate > complexSequenceBudget &&
                    (long) estimate > (long) complexBlockEstimate * count &&
                    invocations >= count * MIN_COMPLEX_INVOCATIONS_PER_BLOCK;
        }

        private CodeBlock extractBranches(MethodDefinition.Model method, CodeBlock block, int triggerBudget)
        {
            if (ExpressionPlanner.estimate(block) <= triggerBudget) {
                return block;
            }

            boolean changed = false;
            ArrayList<Statement> statements = new ArrayList<>(block.statements().size());
            for (Statement statement : block.statements()) {
                Statement rewritten = extractBranches(method, statement, triggerBudget);
                statements.add(rewritten);
                changed |= different(rewritten, statement);
            }
            return changed ? block.withStatements(statements) : block;
        }

        private Statement extractBranches(MethodDefinition.Model method, Statement statement, int triggerBudget)
        {
            if (statement instanceof CodeBlock block) {
                return extractBranches(method, block, triggerBudget);
            }
            if (!(statement instanceof IfStatement ifStatement) || ExpressionPlanner.estimate(ifStatement) <= triggerBudget) {
                return statement;
            }

            return IfStatement.rewriteChain(
                    ifStatement,
                    condition -> condition,
                    branch -> extractBranch(method, branch).orElseGet(() -> extractBranches(method, branch, triggerBudget)));
        }

        private Optional<CodeBlock> extractBranch(MethodDefinition.Model method, CodeBlock branch)
        {
            if (branch.isEmpty() || !isExtractableBranchBlock(branch)) {
                return Optional.empty();
            }

            LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
            collectDeclarations(branch, declarations);
            LinkedHashSet<Variable> writes = new LinkedHashSet<>();
            collectWrittenVariables(branch, writes);
            writes.removeAll(declarations);
            if (!writes.isEmpty()) {
                return Optional.empty();
            }

            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>(ExpressionPlanner.locals(branch));
            locals.removeAll(declarations);
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver)) {
                return Optional.empty();
            }
            int parameterSlots = locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum();
            if (parameterSlots > 255) {
                return Optional.empty();
            }

            String sourceName = method.name();
            int generatedSuffix = sourceName.indexOf("$branches$");
            if (generatedSuffix >= 0) {
                sourceName = sourceName.substring(0, generatedSuffix);
            }
            String methodName = helperName(sourceName, "branches");
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(locals, receiver, parameters, replacements);

            MethodDefinition helper = new MethodDefinition(owner, methodName, CD_void, parameters);
            if (receiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(receiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment("structured branch extracted from " + method.name());
            helper.body()
                    .append(ExpressionPlanner.rewrite(branch, local -> replacements.getOrDefault(local, local)))
                    .ret();
            MethodDefinition.Model plannedHelper = method(helper.build(), regionBudget);
            helpers.add(plannedHelper);
            names.add(methodName);

            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            BytecodeExpression call = receiver
                    .map(value -> value.invokeSpecial(owner, methodName, helper.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, methodName, helper.methodType(), arguments));
            return Optional.of(CodeBlock.block(call));
        }

        private CodeBlock planSyntheticSetups(MethodDefinition.Model method, CodeBlock block)
        {
            boolean changed = false;
            ArrayList<Statement> statements = new ArrayList<>(block.statements().size());
            for (Statement statement : block.statements()) {
                Statement rewritten = planSyntheticSetups(method, statement);
                statements.add(rewritten);
                changed |= different(rewritten, statement);
            }
            return changed ? block.withStatements(statements) : block;
        }

        private Statement planSyntheticSetups(MethodDefinition.Model method, Statement statement)
        {
            return switch (statement) {
                case BytecodeExpression expression -> planSyntheticSetups(method, expression);
                case Statements.Expression expression -> {
                    BytecodeExpression rewritten = planSyntheticSetups(method, expression.expression());
                    yield same(rewritten, expression.expression()) ? expression : new Statements.Expression(rewritten);
                }
                case Statements.InitializedDeclaration declaration -> {
                    BytecodeExpression initializer = planSyntheticSetups(method, declaration.initializer());
                    yield same(initializer, declaration.initializer()) ? declaration : new Statements.InitializedDeclaration(declaration.variable(), initializer);
                }
                case CodeBlock nested -> planSyntheticSetups(method, nested);
                case DoWhileLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.condition()),
                        planSyntheticSetups(method, loop.body()));
                case ForLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.initializer()),
                        planSyntheticSetups(method, loop.condition()),
                        planSyntheticSetups(method, loop.update()),
                        planSyntheticSetups(method, loop.body()));
                case IfStatement ifStatement -> IfStatement.rewriteChain(
                        ifStatement,
                        condition -> planSyntheticSetups(method, condition),
                        nested -> planSyntheticSetups(method, nested));
                case SwitchStatement switchStatement -> switchStatement.rewrite(
                        planSyntheticSetups(method, switchStatement.expression()),
                        switchStatement.cases().stream()
                                .map(caseValue -> new SwitchStatement.Case(caseValue.key(), planSyntheticSetups(method, caseValue.body())))
                                .toList(),
                        planSyntheticSetups(method, switchStatement.defaultCase()));
                case TryCatch tryCatch -> tryCatch.rewrite(
                        planSyntheticSetups(method, tryCatch.tryBlock()),
                        tryCatch.catches().stream()
                                .map(catchClause -> new TryCatch.CatchClause(
                                        catchClause.exceptionType(),
                                        catchClause.variable(),
                                        planSyntheticSetups(method, catchClause.body())))
                                .toList(),
                        tryCatch.finallyBlock().map(finallyBlock -> planSyntheticSetups(method, finallyBlock)));
                case WhileLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.condition()),
                        planSyntheticSetups(method, loop.body()));
                case Statements.ConstructorInvocation invocation -> {
                    List<BytecodeExpression> arguments = invocation.arguments().stream()
                            .map(argument -> planSyntheticSetups(method, argument))
                            .toList();
                    yield arguments.equals(invocation.arguments()) ? invocation : new Statements.ConstructorInvocation(
                            invocation.target(),
                            invocation.declaredOwner(),
                            invocation.constructorType(),
                            arguments);
                }
                case LoopJump jump -> jump;
                case Statements.Comment comment -> comment;
                case Statements.Declaration declaration -> declaration;
                case Statements.Jump jump -> jump;
                case Statements.LabelBinding binding -> binding;
            };
        }

        private BytecodeExpression planSyntheticSetups(MethodDefinition.Model method, BytecodeExpression expression)
        {
            return switch (expression) {
                case LocalValue _ -> expression;
                case SyntheticExpression synthetic -> {
                    ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                    CodeBlock setup = planSyntheticSetups(method, plan.setup());
                    BytecodeExpression value = planSyntheticSetups(method, plan.value());
                    if (ExpressionPlanner.estimate(setup) > methodBudget) {
                        setup = extract(copy(method, setup), ExpressionPlanner.locals(value), false);
                    }
                    if (same(setup, plan.setup()) && same(value, plan.value())) {
                        yield synthetic;
                    }
                    yield new PlannedSyntheticExpression(synthetic.type(), setup, value, synthetic.toString());
                }
                case CoreExpression core -> {
                    ExpressionNode node = ExpressionPlanner.rewriteChildren(
                            core.node(),
                            child -> planSyntheticSetups(method, child));
                    yield node.equals(core.node()) ? core : new CoreExpression(node);
                }
            };
        }

        private CodeBlock extract(MethodDefinition.Model method, List<? extends LocalValue> liveAfterBody, boolean scopedBlocksOnly)
        {
            List<Statement> source = method.body().statements();
            Optional<ContinuationExtraction> trailingContinuation = scopedBlocksOnly ? Optional.empty() : extractTrailingContinuation(method, source);
            if (trailingContinuation.isPresent()) {
                ContinuationExtraction extraction = trailingContinuation.orElseThrow();
                ArrayList<Statement> rewritten = new ArrayList<>(source.subList(0, extraction.start()));
                rewritten.add(extraction.invocation());
                source = List.copyOf(rewritten);
            }
            ArrayList<Statement> result = new ArrayList<>();
            boolean changed = trailingContinuation.isPresent();
            for (int index = 0; index < source.size(); ) {
                Optional<Boolean> earlyReturnValue = scopedBlocksOnly ? Optional.empty() : orderedEarlyBooleanReturn(source.get(index));
                if (earlyReturnValue.isPresent()) {
                    boolean returnValue = earlyReturnValue.orElseThrow();
                    int end = index;
                    int estimated = 0;
                    while (end < source.size() && orderedEarlyBooleanReturn(source.get(end)).filter(value -> value == returnValue).isPresent()) {
                        int candidateEstimate = ExpressionPlanner.estimate(source.get(end));
                        if (end > index && estimated + candidateEstimate > regionBudget) {
                            break;
                        }
                        estimated += candidateEstimate;
                        end++;
                    }
                    if (end - index >= 2) {
                        Optional<Statement> continuation = extractConditions(method, source.subList(index, end), returnValue);
                        if (continuation.isPresent()) {
                            result.add(continuation.orElseThrow());
                            changed = true;
                            index = end;
                            continue;
                        }
                    }
                }
                Optional<ScopedBlockRun> scopedBlockRun = scopedBlockRun(source, index);
                if (scopedBlockRun.isPresent()) {
                    ScopedBlockRun run = scopedBlockRun.orElseThrow();
                    int totalEstimate = run.blocks().stream().mapToInt(block -> block.metrics().estimate()).sum();
                    int totalInvocations = run.blocks().stream().mapToInt(block -> block.metrics().invocations()).sum();
                    boolean complex = isComplexScopedBlockSequence(run.blocks().size(), totalEstimate, totalInvocations);
                    if (!scopedBlocksOnly || complex) {
                        int extractionBudget = complex ? complexRegionBudget : regionBudget;
                        int blockIndex = 0;
                        int sourceIndex = index;
                        while (blockIndex < run.blocks().size()) {
                            int blockEnd = blockIndex;
                            int estimated = 0;
                            while (blockEnd < run.blocks().size()) {
                                int candidateEstimate = run.blocks().get(blockEnd).metrics().estimate();
                                if (blockEnd > blockIndex && estimated + candidateEstimate > extractionBudget) {
                                    break;
                                }
                                estimated += candidateEstimate;
                                blockEnd++;
                            }
                            ScopedBlock last = run.blocks().get(blockEnd - 1);
                            List<CodeBlock> region = run.blocks().subList(blockIndex, blockEnd).stream()
                                    .map(ScopedBlock::block)
                                    .toList();
                            Optional<Statement> invocation = extractBlocks(method, region, source.subList(last.sourceEnd(), source.size()), liveAfterBody);
                            if (invocation.isPresent()) {
                                result.add(invocation.orElseThrow());
                                changed = true;
                            }
                            else {
                                result.addAll(source.subList(sourceIndex, last.sourceEnd()));
                            }
                            sourceIndex = last.sourceEnd();
                            blockIndex = blockEnd;
                        }
                        index = run.sourceEnd();
                        continue;
                    }
                }
                if (scopedBlocksOnly) {
                    result.add(source.get(index++));
                    continue;
                }
                if (!isSimpleExpression(source.get(index))) {
                    result.add(source.get(index++));
                    continue;
                }

                int end = index;
                int estimated = 0;
                LinkedHashSet<Variable> writes = new LinkedHashSet<>();
                while (end < source.size() && isSimpleExpression(source.get(end))) {
                    Statement candidate = source.get(end);
                    Set<Variable> candidateWrites = writtenVariables(candidate);
                    LinkedHashSet<Variable> combinedWrites = new LinkedHashSet<>(writes);
                    combinedWrites.addAll(candidateWrites);
                    int candidateEstimate = ExpressionPlanner.estimate(candidate);
                    if (end > index && (estimated + candidateEstimate > regionBudget || combinedWrites.size() > 1)) {
                        break;
                    }
                    writes = combinedWrites;
                    estimated += candidateEstimate;
                    end++;
                }

                if (end - index < 2) {
                    result.add(source.get(index++));
                    continue;
                }
                List<Statement> region = source.subList(index, end);
                Optional<Statement> invocation = extractRegion(method, source, index, region, writes.stream().findFirst());
                if (invocation.isEmpty()) {
                    result.add(source.get(index++));
                    continue;
                }
                result.add(invocation.orElseThrow());
                changed = true;
                index = end;
            }
            return changed ? method.body().withStatements(result) : method.body();
        }

        private static Optional<ScopedBlockRun> scopedBlockRun(List<Statement> source, int index)
        {
            if (!(source.get(index) instanceof CodeBlock first) || !isExtractableBlock(first)) {
                return Optional.empty();
            }

            ArrayList<ScopedBlock> blocks = new ArrayList<>();
            for (int end = index; end < source.size(); end++) {
                Statement statement = source.get(end);
                if (statement instanceof CodeBlock block && isExtractableBlock(block)) {
                    blocks.add(new ScopedBlock(block, ExpressionPlanner.metrics(block), end + 1));
                    continue;
                }
                if (statement instanceof Statements.Comment comment) {
                    ScopedBlock previous = blocks.removeLast();
                    ArrayList<Statement> statements = new ArrayList<>(previous.block().statements());
                    statements.add(comment);
                    blocks.add(new ScopedBlock(previous.block().withStatements(statements), previous.metrics(), end + 1));
                    continue;
                }
                break;
            }
            return Optional.of(new ScopedBlockRun(List.copyOf(blocks), blocks.getLast().sourceEnd()));
        }

        private Optional<ContinuationExtraction> extractTrailingContinuation(MethodDefinition.Model method, List<Statement> source)
        {
            if (source.size() < 3) {
                return Optional.empty();
            }
            Optional<BytecodeExpression> returnValue = returnValue(source.getLast());
            if (returnValue.isEmpty() || !ExpressionPlanner.canRewriteValue(returnValue.orElseThrow())) {
                return Optional.empty();
            }

            int start = source.size() - 1;
            while (start > 0 && source.get(start - 1) instanceof CodeBlock block && isExtractableBlock(block)) {
                start--;
            }
            if (source.size() - start < 3) {
                return Optional.empty();
            }
            List<CodeBlock> blocks = source.subList(start, source.size() - 1).stream()
                    .map(CodeBlock.class::cast)
                    .toList();

            LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
            blocks.forEach(block -> collectDeclarations(block, declarations));
            LinkedHashSet<Variable> writes = new LinkedHashSet<>();
            blocks.forEach(block -> collectWrittenVariables(block, writes));
            writes.removeAll(declarations);
            // An outer local declared here without an initializer is scratch when every block writes it
            // before reading it and the return value does not read it.
            LinkedHashSet<Variable> scratch = writes.stream()
                    .filter(variable -> hasUninitializedDeclaration(method.body(), variable))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (scratch.stream().anyMatch(variable -> ExpressionPlanner.locals(returnValue.orElseThrow()).stream().anyMatch(local -> same(local, variable)) ||
                    blocks.stream().anyMatch(block -> readsBeforeWrite(block, variable)))) {
                return Optional.empty();
            }
            writes.removeAll(scratch);
            // a write to any other local must be of one declared with an initializer in this body
            if (writes.stream().anyMatch(variable -> !hasInitializer(method.body(), variable))) {
                return Optional.empty();
            }
            if (writes.size() < 2) {
                return Optional.empty();
            }

            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            ExpressionPlanner.collectLocals(blocks, locals);
            locals.addAll(ExpressionPlanner.locals(returnValue.orElseThrow()));
            locals.removeAll(declarations);
            locals.removeAll(scratch);
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver)) {
                return Optional.empty();
            }
            int parameterSlots = locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum();
            if (parameterSlots > 255) {
                return Optional.empty();
            }

            List<List<CodeBlock>> regions = partitionContinuationBlocks(blocks, regionBudget);
            if (regions.size() > MAX_CONTINUATION_DEPTH) {
                List<List<CodeBlock>> coarsestRegions = partitionContinuationBlocks(blocks, continuationHardEstimateBudget);
                if (regionBudget >= continuationHardEstimateBudget ||
                        coarsestRegions.size() > MAX_CONTINUATION_DEPTH ||
                        coarsestRegions.stream().anyMatch(region -> estimate(region) > continuationHardEstimateBudget)) {
                    // Inferred blocks share the method scope. Let the tail planner
                    // handle them if grouping the pairs would make the chain too deep.
                    if (blocks.stream().anyMatch(block -> same(block.scope(), method.body().scope()))) {
                        return Optional.empty();
                    }
                    throw continuationDepthException(method, regions.size());
                }

                int low = regionBudget + 1;
                int high = continuationHardEstimateBudget;
                while (low < high) {
                    int budget = low + (high - low) / 2;
                    if (partitionContinuationBlocks(blocks, budget).size() <= MAX_CONTINUATION_DEPTH) {
                        high = budget;
                    }
                    else {
                        low = budget + 1;
                    }
                }
                regions = partitionContinuationBlocks(blocks, low);
            }
            if (regions.size() < 2) {
                return Optional.empty();
            }

            Continuation next = null;
            for (int index = regions.size() - 1; index >= 0; index--) {
                List<CodeBlock> region = regions.get(index);
                String methodName = helperName(method, "continuation");
                ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
                IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
                bindHelperParameters(locals, receiver, parameters, replacements);

                MethodDefinition helper = new MethodDefinition(owner, methodName, method.returnType(), parameters);
                if (receiver.isPresent()) {
                    helper.access(PRIVATE, SYNTHETIC);
                    replacements.put(receiver.orElseThrow(), helper.thisVariable());
                }
                else {
                    helper.access(PRIVATE, STATIC, SYNTHETIC);
                }
                helper.comment("trailing continuation extracted from " + method.name());

                LinkedHashSet<Variable> regionWrites = new LinkedHashSet<>();
                region.forEach(block -> collectWrittenVariables(block, regionWrites));
                LinkedHashSet<Variable> regionScratch = new LinkedHashSet<>(regionWrites);
                regionScratch.retainAll(scratch);
                regionWrites.retainAll(writes);
                LinkedHashMap<String, Integer> localNames = new LinkedHashMap<>();
                for (Variable variable : regionScratch) {
                    replacements.put(variable, helper.body().declare(variable.type(), stateName(localNames, variable)));
                }
                for (Variable variable : regionWrites) {
                    Variable helperVariable = helper.body().declare(stateName(localNames, variable), replacements.get(variable));
                    replacements.put(variable, helperVariable);
                }
                for (CodeBlock block : region) {
                    helper.body().append(ExpressionPlanner.rewrite(block, local -> replacements.getOrDefault(local, local)));
                }

                if (next == null) {
                    helper.body().ret(ExpressionPlanner.rewrite(returnValue.orElseThrow(), replacements::get));
                }
                else {
                    Continuation target = next;
                    BytecodeExpression[] arguments = locals.stream()
                            .filter(local -> !isReceiver(local, receiver))
                            .map(local -> replacements.getOrDefault(local, local))
                            .toArray(BytecodeExpression[]::new);
                    BytecodeExpression call;
                    if (receiver.isPresent()) {
                        call = helper.thisVariable().invokeSpecial(owner, target.name(), target.methodType(), arguments);
                    }
                    else {
                        call = BytecodeExpressions.invokeStatic(owner, target.name(), target.methodType(), arguments);
                    }
                    helper.body().ret(call);
                }
                helpers.add(helper.build());
                names.add(methodName);
                next = new Continuation(methodName, helper.methodType());
            }

            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            Continuation first = requireNonNull(next, "next is null");
            BytecodeExpression call = receiver
                    .map(value -> value.invokeSpecial(owner, first.name(), first.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, first.name(), first.methodType(), arguments));
            return Optional.of(new ContinuationExtraction(start, new Statements.Expression(call.ret())));
        }

        private static List<List<CodeBlock>> partitionContinuationBlocks(List<CodeBlock> blocks, int budget)
        {
            ArrayList<List<CodeBlock>> regions = new ArrayList<>();
            for (int index = 0; index < blocks.size(); ) {
                int end = index;
                int estimated = 0;
                while (end < blocks.size()) {
                    int candidateEstimate = ExpressionPlanner.estimate(blocks.get(end));
                    if (end > index && (long) estimated + candidateEstimate > budget) {
                        break;
                    }
                    estimated += candidateEstimate;
                    end++;
                }
                regions.add(blocks.subList(index, end));
                index = end;
            }
            return regions;
        }

        private static int estimate(List<CodeBlock> blocks)
        {
            return blocks.stream().mapToInt(ExpressionPlanner::estimate).sum();
        }

        private static CompilationLimitException continuationDepthException(MethodDefinition.Model method, int desiredDepth)
        {
            return new CompilationLimitException("The requested target for method %s%s would create %s continuation helpers, but the compiler limits generated continuation depth to %s and cannot coarsen the helpers within the hard method limit"
                    .formatted(method.name(), method.methodType().descriptorString(), desiredDepth, MAX_CONTINUATION_DEPTH));
        }

        // Cuts the top-level body between statements, so no structured statement spans a cut. A chunk
        // that cannot return and leaves at most one value for later code becomes a plain call (a
        // segment). Any other chunk becomes a tail helper that also runs everything after it and
        // returns the method's result, so loops, switches, try/catch, early returns and any writes
        // can move. Nesting therefore grows only with the chunks that need the tail form.
        private CodeBlock extractTailContinuations(MethodDefinition.Model method, CodeBlock body)
        {
            List<Statement> statements = body.statements();
            if (statements.isEmpty() || (hiddenClass && referencesOwner(method.returnType()))) {
                return body;
            }
            Optional<TailBodyAnalysis> analyzed = TailBodyAnalysis.analyze(method, statements, hiddenClass, regionBudget);
            if (analyzed.isEmpty()) {
                return body;
            }
            TailBodyAnalysis analysis = analyzed.orElseThrow();
            List<Integer> cuts = analysis.cuts;
            // Only tail helpers nest, so only they count against the depth bound. Plan the frame
            // sequence once before emitting any helpers so deep chains abort without allocating them.
            // shortcut: gives up instead of coarsening deep chains; coarsen like extractTrailingContinuation if workloads hit it
            Optional<List<PlannedFrame>> planned = planTailFrames(method, analysis, cuts);
            if (planned.isEmpty() || !hasPlannedHelpers(planned.orElseThrow())) {
                return body;
            }
            return body.withStatements(emitTailFrames(method, body, analysis, cuts, planned.orElseThrow()));
        }

        private Optional<List<PlannedFrame>> planTailFrames(MethodDefinition.Model method, TailBodyAnalysis analysis, List<Integer> cuts)
        {
            int count = analysis.statementCount();
            BitSet seenLocals = new BitSet(analysis.outerLocals.length);
            BitSet entryLocals = new BitSet(analysis.trackedVariableCount);
            BitSet seenWrites = new BitSet(analysis.trackedVariableCount);

            ArrayList<PlannedFrame> frames = new ArrayList<>();
            int first = 0;
            boolean freshCaller = false;
            long emittedEstimate = analysis.rangeEstimate(0, cuts.getFirst());
            // Judged on the emitted code: a chunk moved into a helper assigns only its returned output in the caller.
            BitSet assignedNow = new BitSet(analysis.declaredVariableCount());
            analysis.addRangeAssigned(assignedNow, 0, cuts.getFirst());
            Optional<PlannedInline> pendingInline = Optional.empty();

            while (true) {
                ArrayList<FrameStep> steps = new ArrayList<>();
                pendingInline.ifPresent(steps::add);
                pendingInline = Optional.empty();
                int tailStart = -1;
                for (int index = first; index < cuts.size(); index++) {
                    int start = cuts.get(index);
                    int end = index + 1 < cuts.size() ? cuts.get(index + 1) : count;
                    Optional<SegmentPlan> foundSegment = planSegment(method, analysis, start, end, assignedNow, seenLocals, entryLocals, seenWrites);
                    // A fresh caller always takes its first call, so nesting always makes progress.
                    if (foundSegment.isPresent() && ((freshCaller && index == first) ||
                            foundSegment.orElseThrow().callEstimate() <= methodBudget - emittedEstimate)) {
                        SegmentPlan segment = foundSegment.orElseThrow();
                        steps.add(new PlannedSegment(start, end, segment));
                        emittedEstimate += segment.callEstimate();
                        if (segment.outputId() >= 0 && segment.outputId() < analysis.declaredVariableCount()) {
                            assignedNow.set(segment.outputId());
                        }
                        continue;
                    }
                    Optional<BitSet> carried = planTailCarried(analysis, start, assignedNow);
                    if (carried.isEmpty()) {
                        steps.add(new PlannedInline(start, end));
                        emittedEstimate += analysis.rangeEstimate(start, end);
                        analysis.addRangeAssigned(assignedNow, start, end);
                        continue;
                    }
                    // Stop as soon as the chain is too deep.
                    if (frames.size() >= MAX_CONTINUATION_DEPTH) {
                        return Optional.empty();
                    }
                    tailStart = start;
                    assignedNow = carried.orElseThrow();
                    if (foundSegment.isPresent()) {
                        // The caller is full: continue with only calls in a fresh caller.
                        first = index;
                        freshCaller = true;
                        emittedEstimate = 0;
                    }
                    else {
                        first = index + 1;
                        freshCaller = false;
                        emittedEstimate = analysis.rangeEstimate(start, end);
                        analysis.addRangeAssigned(assignedNow, start, end);
                        pendingInline = Optional.of(new PlannedInline(start, end));
                    }
                    break;
                }

                frames.add(new PlannedFrame(steps, tailStart));
                if (tailStart < 0) {
                    return Optional.of(frames);
                }
            }
        }

        private static boolean hasPlannedHelpers(List<PlannedFrame> frames)
        {
            return frames.size() > 1 || frames.getFirst().steps().stream().anyMatch(PlannedSegment.class::isInstance);
        }

        private List<Statement> emitTailFrames(
                MethodDefinition.Model method,
                CodeBlock body,
                TailBodyAnalysis analysis,
                List<Integer> cuts,
                List<PlannedFrame> frames)
        {
            List<Statement> statements = body.statements();
            int frameCount = frames.size();
            ChunkEntry[] tailEntries = frameCount == 1 ? new ChunkEntry[0] : buildTailEntries(analysis, frames);

            ArrayList<ArrayList<Statement>> frameStatements = new ArrayList<>(frameCount);
            frameStatements.add(new ArrayList<>(statements.subList(0, cuts.getFirst())));
            for (int frameIndex = 1; frameIndex < frameCount; frameIndex++) {
                ChunkEntry entry = tailEntries[frameIndex - 1];
                ArrayList<Statement> chunk = new ArrayList<>(entry.redeclared().size() + frames.get(frameIndex).steps().size() + 1);
                entry.redeclared().forEach(variable -> chunk.add(new Statements.Declaration(variable)));
                frameStatements.add(chunk);
            }

            // Forward pass defines segment helpers in original traversal order.
            for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
                ArrayList<Statement> emitted = frameStatements.get(frameIndex);
                for (FrameStep step : frames.get(frameIndex).steps()) {
                    switch (step) {
                        case PlannedSegment segment -> emitted.addAll(emitSegment(method, body, segment.start(), segment.end(), segment.plan()));
                        case PlannedInline inline -> emitted.addAll(statements.subList(inline.start(), inline.end()));
                    }
                }
            }

            // Backward pass defines inner tail helpers before outer ones, so every call targets an earlier helper.
            for (int frameIndex = frameCount - 1; frameIndex >= 1; frameIndex--) {
                ChunkEntry entry = tailEntries[frameIndex - 1];
                Continuation target = defineChunkHelper(method, "tail", method.returnType(), entry, body.withStatements(frameStatements.get(frameIndex)));
                BytecodeExpression call = invokeChunk(target, entry);
                frameStatements.get(frameIndex - 1).addAll(callThenReturn(call, method.returnType()).statements());
            }
            return frameStatements.getFirst();
        }

        // Single backward sweep over [earliestStart, N) using SequencedSet.addFirst to recover
        // exact first-encounter local and redeclaration order for every tail helper.
        private static ChunkEntry[] buildTailEntries(TailBodyAnalysis analysis, List<PlannedFrame> frames)
        {
            int tailCount = frames.size() - 1;
            ChunkEntry[] entries = new ChunkEntry[tailCount];
            LinkedHashSet<Integer> order = new LinkedHashSet<>();

            int tailIndex = tailCount - 1;
            int earliestStart = frames.getFirst().tailStart();
            for (int index = analysis.statementCount() - 1; index >= earliestStart; index--) {
                int[] referencedIds = analysis.referencedLocals[index];
                for (int refIndex = referencedIds.length - 1; refIndex >= 0; refIndex--) {
                    order.addFirst(referencedIds[refIndex]);
                }
                while (tailIndex >= 0 && frames.get(tailIndex).tailStart() == index) {
                    ArrayList<LocalValue> locals = new ArrayList<>();
                    ArrayList<Variable> redeclared = new ArrayList<>();
                    Optional<Variable> receiver = Optional.empty();
                    BitSet live = analysis.liveIn[index];
                    for (int id : order) {
                        LocalValue local = analysis.outerLocals[id];
                        if (id < analysis.declaredVariableCount()) {
                            if (analysis.declarationIndex[id] < index) {
                                if (live.get(id)) {
                                    locals.add(local);
                                }
                                else {
                                    redeclared.add((Variable) local);
                                }
                            }
                        }
                        else {
                            locals.add(local);
                            if (id == analysis.hiddenReceiverId) {
                                receiver = Optional.of((Variable) local);
                            }
                        }
                    }
                    entries[tailIndex--] = new ChunkEntry(List.copyOf(locals), receiver, List.copyOf(redeclared));
                }
            }
            return entries;
        }

        // Plans statements [start, end) as a plain call, possible when they cannot return and leave at
        // most one value that later statements read.
        private Optional<SegmentPlan> planSegment(
                MethodDefinition.Model method,
                TailBodyAnalysis analysis,
                int start,
                int end,
                BitSet assigned,
                BitSet seenLocals,
                BitSet entryLocals,
                BitSet seenWrites)
        {
            // The final chunk may end in a throw instead of a return, so a call there could fall off the end.
            if (end == analysis.statementCount() || analysis.rangeHasReturn(start, end)) {
                return Optional.empty();
            }
            seenLocals.clear();
            entryLocals.clear();
            seenWrites.clear();

            BitSet liveAtStart = analysis.liveIn[start];
            ArrayList<LocalValue> locals = new ArrayList<>();
            ArrayList<Variable> redeclared = new ArrayList<>();
            Optional<Variable> receiver = Optional.empty();
            int parameterSlots = 0;

            for (int index = start; index < end; index++) {
                for (int id : analysis.referencedLocals[index]) {
                    if (seenLocals.get(id)) {
                        continue;
                    }
                    seenLocals.set(id);
                    LocalValue local = analysis.outerLocals[id];
                    if (id < analysis.declaredVariableCount()) {
                        if (analysis.declarationIndex[id] >= start) {
                            continue;
                        }
                        if (!liveAtStart.get(id)) {
                            redeclared.add((Variable) local);
                            continue;
                        }
                        if (!assigned.get(id)) {
                            // the value may be unassigned at the cut, so it cannot be passed
                            return Optional.empty();
                        }
                    }
                    else if (id == analysis.hiddenReceiverId) {
                        receiver = Optional.of((Variable) local);
                    }
                    parameterSlots += ExpressionPlanner.slotSize(local.type());
                    if (!canPassParameter(analysis, id, local, parameterSlots)) {
                        return Optional.empty();
                    }
                    if (id < analysis.trackedVariableCount) {
                        entryLocals.set(id);
                    }
                    locals.add(local);
                }
            }

            // Top-level declarations used later must stay declared in the caller.
            BitSet liveAtEnd = analysis.liveIn[end];
            ArrayList<Variable> declaredLater = new ArrayList<>();
            int outputId = -1;
            for (int index = start; index < end; index++) {
                int declarationId = analysis.topLevelDeclarationId[index];
                if (declarationId >= 0 && analysis.lastReference[declarationId] >= end) {
                    declaredLater.add((Variable) analysis.outerLocals[declarationId]);
                    seenWrites.set(declarationId);
                    if (liveAtEnd.get(declarationId)) {
                        if (outputId >= 0) {
                            return Optional.empty();
                        }
                        outputId = declarationId;
                    }
                }
            }
            for (int index = start; index < end; index++) {
                for (int varId : analysis.writtenVariables[index]) {
                    if (seenWrites.get(varId)) {
                        continue;
                    }
                    seenWrites.set(varId);
                    if (analysis.lastReference[varId] >= end && liveAtEnd.get(varId)) {
                        if (outputId >= 0) {
                            return Optional.empty();
                        }
                        outputId = varId;
                    }
                }
            }

            Optional<Variable> output = Optional.empty();
            if (outputId >= 0) {
                Variable variable = (Variable) analysis.outerLocals[outputId];
                boolean assignedAtEnd = entryLocals.get(outputId) || analysis.isAssignedInRange(start, end, outputId);
                if (!assignedAtEnd || (hiddenClass && referencesOwner(variable.type()))) {
                    return Optional.empty();
                }
                output = Optional.of(variable);
            }

            ChunkEntry entry = new ChunkEntry(List.copyOf(locals), receiver, List.copyOf(redeclared));
            int callEstimate = estimateSegmentCall(method, entry, output);
            return Optional.of(new SegmentPlan(entry, output, outputId, List.copyOf(declaredLater), callEstimate));
        }

        // Checks whether statements from `start` to the end of the body can become a tail helper and
        // returns its carried top-level declared variables.
        private Optional<BitSet> planTailCarried(TailBodyAnalysis analysis, int start, BitSet assigned)
        {
            BitSet liveAtStart = analysis.liveIn[start];
            BitSet carried = new BitSet(analysis.declaredVariableCount());
            int parameterSlots = 0;
            for (int id = 0; id < analysis.outerLocals.length; id++) {
                if (analysis.lastReference[id] < start) {
                    continue;
                }
                if (id < analysis.declaredVariableCount()) {
                    if (analysis.declarationIndex[id] >= start || !liveAtStart.get(id)) {
                        continue;
                    }
                    if (!assigned.get(id)) {
                        return Optional.empty();
                    }
                    carried.set(id);
                }
                LocalValue local = analysis.outerLocals[id];
                parameterSlots += ExpressionPlanner.slotSize(local.type());
                if (!canPassParameter(analysis, id, local, parameterSlots)) {
                    return Optional.empty();
                }
            }
            return Optional.of(carried);
        }

        private boolean canPassParameter(TailBodyAnalysis analysis, int id, LocalValue local, int parameterSlots)
        {
            return !(hiddenClass && id != analysis.hiddenReceiverId && referencesOwner(local.type())) && parameterSlots <= 255;
        }

        // Splits an oversized top-level int `switch` into helpers that each hold a contiguous key range,
        // reached through a tree of key comparisons. Each range helper repeats the small default, so keys
        // between cases behave as before. Applies to a switch whose cases and default all return or throw,
        // or that completes normally without returning or writing a local declared before it.
        private CodeBlock extractSwitchRanges(MethodDefinition.Model method, CodeBlock body)
        {
            List<Statement> statements = body.statements();
            // A label or jump elsewhere in the body would be left behind in a helper, or would skip an
            // assignment that the planner counts.
            if (statements.stream().noneMatch(statement -> statement instanceof SwitchStatement value && ExpressionPlanner.estimate(value) > regionBudget) ||
                    statements.stream().anyMatch(StatementPlanner::containsRawJump)) {
                return body;
            }
            ArrayList<Statement> result = new ArrayList<>(statements.size());
            boolean changed = false;
            for (Statement statement : statements) {
                if (statement instanceof SwitchStatement value && ExpressionPlanner.estimate(value) > regionBudget) {
                    Optional<List<Statement>> replacement = splitSwitch(method, body, result, value);
                    if (replacement.isPresent()) {
                        result.addAll(replacement.orElseThrow());
                        changed = true;
                        continue;
                    }
                }
                result.add(statement);
            }
            return changed ? body.withStatements(result) : body;
        }

        // `prefix` holds the statements already emitted before the switch.
        private Optional<List<Statement>> splitSwitch(MethodDefinition.Model method, CodeBlock body, List<Statement> prefix, SwitchStatement value)
        {
            // shortcut: only int selectors, and defaults that are small and declare no locals; widen when workloads need it
            LinkedHashSet<Variable> defaultDeclarations = new LinkedHashSet<>();
            collectDeclarations(value.defaultCase(), defaultDeclarations);
            int defaultEstimate = ExpressionPlanner.estimate(value.defaultCase());
            if (!value.expression().type().equals(ConstantDescs.CD_int) ||
                    value.cases().size() < 2 ||
                    !defaultDeclarations.isEmpty() ||
                    defaultEstimate > regionBudget / 4 ||
                    containsRawJump(value)) {
                return Optional.empty();
            }
            boolean abrupt = value.cases().stream().allMatch(item -> endsAbruptly(item.body())) && endsAbruptly(value.defaultCase());
            if (abrupt && hiddenClass && referencesOwner(method.returnType())) {
                return Optional.empty();
            }
            if (!abrupt) {
                Set<Variable> declaredBefore = new LinkedHashSet<>();
                for (Statement statement : prefix) {
                    switch (statement) {
                        case Statements.Declaration declaration -> declaredBefore.add(declaration.variable());
                        case Statements.InitializedDeclaration declaration -> declaredBefore.add(declaration.variable());
                        default -> {}
                    }
                }
                if (containsReturn(value) || writtenVariables(value).stream().anyMatch(declaredBefore::contains)) {
                    return Optional.empty();
                }
            }
            int helperMark = helpers.size();
            ArrayList<Statement> staged = new ArrayList<>(prefix);
            ArrayList<Statement> dispatch = new ArrayList<>();
            LocalValue key;
            if (value.expression() instanceof Parameter parameter) {
                key = parameter;
            }
            else if (value.expression() instanceof Variable variable && isAssignedAtTopLevel(prefix, variable)) {
                key = variable;
            }
            else {
                Variable switchKey = new Variable("switchKey" + ++nextSwitchKey, ConstantDescs.CD_int, body.scope());
                key = switchKey;
                Statement keyDeclaration = new Statements.InitializedDeclaration(switchKey, value.expression());
                staged.add(keyDeclaration);
                dispatch.add(keyDeclaration);
            }

            // leaves: contiguous key ranges, each a switch over its own cases
            ArrayList<SwitchCallee> callees = new ArrayList<>();
            List<SwitchStatement.Case> cases = value.cases();
            int selectorEstimate = ExpressionPlanner.estimate(key);
            int from = 0;
            while (from < cases.size()) {
                int to = from;
                long bodiesEstimate = (long) defaultEstimate + selectorEstimate;
                while (to < cases.size()) {
                    long nextBodies = bodiesEstimate + ExpressionPlanner.estimate(cases.get(to).body());
                    long candidateEstimate = nextBodies + ClassCompiler.estimateSwitchOverhead(cases, from, to + 1);
                    if (to > from && candidateEstimate > regionBudget) {
                        break;
                    }
                    bodiesEstimate = nextBodies;
                    to++;
                }
                Optional<BytecodeExpression> call = defineSwitchHelper(method, body, staged, List.of(value.rewrite(key, cases.subList(from, to), value.defaultCase())), abrupt);
                if (call.isEmpty()) {
                    return rollBack(helperMark);
                }
                callees.add(new SwitchCallee(to == cases.size() ? Integer.MAX_VALUE : cases.get(to - 1).key(), call.orElseThrow()));
                from = to;
            }

            // dispatchers: group callees until one chain of comparisons and calls fits in a region
            int compareEstimate = ExpressionPlanner.estimate(key.lessThanOrEqual(BytecodeExpressions.constantInt(0)));
            int callEstimate = callees.stream().mapToInt(callee -> ExpressionPlanner.estimate(callee.call())).max().orElse(0) + compareEstimate;
            int groupSize = Math.max(2, Math.min(SWITCH_DISPATCH_FANOUT, regionBudget / Math.max(1, callEstimate)));
            while (callees.size() > groupSize) {
                ArrayList<SwitchCallee> grouped = new ArrayList<>();
                for (int start = 0; start < callees.size(); start += groupSize) {
                    List<SwitchCallee> group = callees.subList(start, Math.min(callees.size(), start + groupSize));
                    if (group.size() == 1) {
                        grouped.add(group.getFirst());
                        continue;
                    }
                    Optional<BytecodeExpression> call = defineSwitchHelper(method, body, staged, switchChain(key, group, abrupt, method.returnType()), abrupt);
                    if (call.isEmpty()) {
                        return rollBack(helperMark);
                    }
                    grouped.add(new SwitchCallee(group.getLast().upper(), call.orElseThrow()));
                }
                callees = grouped;
            }
            dispatch.addAll(switchChain(key, callees, abrupt, method.returnType()));
            return Optional.of(dispatch);
        }

        private Optional<List<Statement>> rollBack(int helperMark)
        {
            helpers.subList(helperMark, helpers.size()).clear();
            names.subList(helperMark, names.size()).clear();
            return Optional.empty();
        }

        // Defines a helper running `content`, which a switch that completes normally ends with a void return.
        private Optional<BytecodeExpression> defineSwitchHelper(MethodDefinition.Model method, CodeBlock body, List<Statement> staged, List<Statement> content, boolean abrupt)
        {
            ArrayList<Statement> synthetic = new ArrayList<>(staged);
            int start = synthetic.size();
            synthetic.addAll(content);
            Optional<ChunkEntry> found = chunkEntry(method, synthetic, start, synthetic.size(), variable -> isAssignedAtTopLevel(staged, variable));
            if (found.isEmpty()) {
                return Optional.empty();
            }
            ChunkEntry entry = found.orElseThrow();
            ArrayList<Statement> chunk = new ArrayList<>();
            entry.redeclared().forEach(variable -> chunk.add(new Statements.Declaration(variable)));
            chunk.addAll(content);
            if (!abrupt) {
                chunk.add(new Statements.Expression(BytecodeExpressions.ret()));
            }
            Continuation target = defineChunkHelper(method, "switch", abrupt ? method.returnType() : CD_void, entry, body.withStatements(chunk));
            return Optional.of(invokeChunk(target, entry));
        }

        // Dispatches on `key` to the callee whose range contains it. A switch whose cases all return or
        // throw returns each call; one that completes normally runs exactly one call and continues.
        private static List<Statement> switchChain(LocalValue key, List<SwitchCallee> callees, boolean abrupt, ClassDesc returnType)
        {
            if (abrupt) {
                ArrayList<Statement> statements = new ArrayList<>();
                for (SwitchCallee callee : callees.subList(0, callees.size() - 1)) {
                    statements.add(IfStatement.builder()
                            .condition(key.lessThanOrEqual(BytecodeExpressions.constantInt(callee.upper())))
                            .then(callThenReturn(callee.call(), returnType))
                            .build());
                }
                statements.addAll(callThenReturn(callees.getLast().call(), returnType).statements());
                return List.copyOf(statements);
            }
            Statement chain = new Statements.Expression(callees.getLast().call());
            for (int index = callees.size() - 2; index >= 0; index--) {
                chain = IfStatement.builder()
                        .condition(key.lessThanOrEqual(BytecodeExpressions.constantInt(callees.get(index).upper())))
                        .then(new Statements.Expression(callees.get(index).call()))
                        .otherwise(chain)
                        .build();
            }
            return List.of(chain);
        }

        // The call followed by the return of its value, or by a void return.
        private static CodeBlock callThenReturn(BytecodeExpression call, ClassDesc returnType)
        {
            return returnType.equals(CD_void) ? CodeBlock.block(call, BytecodeExpressions.ret()) : CodeBlock.block(call.ret());
        }

        private List<Statement> emitSegment(MethodDefinition.Model method, CodeBlock body, int start, int end, SegmentPlan plan)
        {
            ArrayList<Statement> chunk = new ArrayList<>(plan.entry().redeclared().size() + (end - start) + 1);
            plan.entry().redeclared().forEach(variable -> chunk.add(new Statements.Declaration(variable)));
            chunk.addAll(body.statements().subList(start, end));
            chunk.add(new Statements.Expression(plan.output().map(Variable::ret).orElseGet(BytecodeExpressions::ret)));
            Continuation target = defineChunkHelper(method, "segment", plan.output().map(Variable::type).orElse(CD_void), plan.entry(), body.withStatements(chunk));
            BytecodeExpression call = invokeChunk(target, plan.entry());

            ArrayList<Statement> caller = new ArrayList<>(plan.declaredLater().size() + 1);
            plan.declaredLater().forEach(variable -> caller.add(new Statements.Declaration(variable)));
            caller.add(new Statements.Expression(plan.output().map(variable -> variable.set(call)).orElse(call)));
            return caller;
        }

        private Continuation defineChunkHelper(
                MethodDefinition.Model method,
                String category,
                ClassDesc returnType,
                ChunkEntry entry,
                CodeBlock chunk)
        {
            String methodName = helperName(method, category);
            ArrayList<Parameter> parameters = new ArrayList<>(entry.locals().size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(entry.locals(), entry.receiver(), parameters, replacements);

            MethodDefinition helper = new MethodDefinition(owner, methodName, returnType, parameters);
            if (entry.receiver().isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(entry.receiver().orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment(category + " extracted from " + method.name());

            // Parameters are not assignable, so each carried variable the chunk writes gets a helper local.
            Set<Variable> chunkWrites = writtenVariables(chunk);
            LinkedHashMap<String, Integer> localNames = new LinkedHashMap<>();
            for (LocalValue local : entry.locals()) {
                if (local instanceof Variable variable && chunkWrites.contains(variable)) {
                    replacements.put(variable, helper.body().declare(stateName(localNames, variable), replacements.get(variable)));
                }
            }
            // The chunk keeps the original body's scope, so its declarations stay valid.
            helper.body().append(ExpressionPlanner.rewrite(chunk, local -> replacements.getOrDefault(local, local)));
            helpers.add(helper.build());
            names.add(methodName);
            return new Continuation(methodName, helper.methodType());
        }

        private BytecodeExpression invokeChunk(Continuation target, ChunkEntry entry)
        {
            BytecodeExpression[] arguments = helperArguments(entry.locals(), entry.receiver());
            return entry.receiver()
                    .map(receiver -> receiver.invokeSpecial(owner, target.name(), target.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, target.name(), target.methodType(), arguments));
        }

        private int estimateSegmentCall(MethodDefinition.Model method, ChunkEntry entry, Optional<Variable> output)
        {
            ClassDesc returnType = output.map(Variable::type).orElse(CD_void);
            Continuation placeholder = new Continuation(method.name(), MethodTypeDesc.of(returnType, entry.locals().stream()
                    .filter(local -> !isReceiver(local, entry.receiver()))
                    .map(LocalValue::type)
                    .toArray(ClassDesc[]::new)));
            BytecodeExpression estimatedCall = invokeChunk(placeholder, entry);
            return ExpressionPlanner.estimate(output.map(variable -> variable.set(estimatedCall)).orElse(estimatedCall));
        }

        // Describes the values statements [start, end) need from before `start`, or empty if they
        // cannot be passed safely.
        private Optional<ChunkEntry> chunkEntry(MethodDefinition.Model method, List<Statement> statements, int start, int end, Predicate<Variable> assigned)
        {
            List<Statement> range = statements.subList(start, end);
            Set<Variable> prefixDeclarations = new LinkedHashSet<>();
            for (Statement statement : statements.subList(0, start)) {
                switch (statement) {
                    case Statements.Declaration declaration -> prefixDeclarations.add(declaration.variable());
                    case Statements.InitializedDeclaration declaration -> prefixDeclarations.add(declaration.variable());
                    default -> {}
                }
            }

            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            LinkedHashSet<Variable> redeclared = new LinkedHashSet<>();
            LinkedHashSet<LocalValue> referenced = new LinkedHashSet<>();
            range.forEach(statement -> referenced.addAll(ExpressionPlanner.locals(statement)));
            for (LocalValue local : referenced) {
                if (local instanceof Variable variable && prefixDeclarations.contains(variable)) {
                    if (!isLiveAtStart(range, List.of(), variable)) {
                        redeclared.add(variable);
                    }
                    else if (assigned.test(variable)) {
                        locals.add(variable);
                    }
                    else {
                        // the value may be unassigned at the cut, so it cannot be passed
                        return Optional.empty();
                    }
                }
                else if (method.parameters().stream().anyMatch(parameter -> same(parameter, local)) ||
                        (!method.isStatic() && same(local, method.thisVariable()))) {
                    locals.add(local);
                }
            }
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver) ||
                    locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum() > 255) {
                return Optional.empty();
            }
            return Optional.of(new ChunkEntry(List.copyOf(locals), receiver, List.copyOf(redeclared)));
        }

        private Optional<Statement> extractConditions(MethodDefinition.Model method, List<Statement> region, boolean earlyReturnValue)
        {
            LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
            region.forEach(statement -> collectDeclarations(statement, declarations));

            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            region.forEach(statement -> {
                if (statement instanceof IfStatement ifStatement) {
                    locals.addAll(ExpressionPlanner.locals(ifStatement.condition()));
                }
                else {
                    locals.addAll(ExpressionPlanner.locals(statement));
                }
            });
            locals.removeAll(declarations);
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver)) {
                return Optional.empty();
            }

            LinkedHashSet<Variable> writes = new LinkedHashSet<>();
            region.forEach(statement -> collectWrittenVariables(statement, writes));
            writes.removeAll(declarations);
            if (!writes.isEmpty()) {
                return Optional.empty();
            }

            int parameterSlots = locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum();
            if (parameterSlots > 255) {
                return Optional.empty();
            }

            String methodName = helperName(method, "conditions");
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(locals, receiver, parameters, replacements);

            MethodDefinition helper = new MethodDefinition(owner, methodName, ConstantDescs.CD_boolean, parameters);
            if (receiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(receiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment("ordered early-return conditions extracted from " + method.name());
            for (Statement statement : region) {
                if (statement instanceof IfStatement ifStatement) {
                    helper.body().append(IfStatement.builder()
                            .condition(ExpressionPlanner.rewrite(ifStatement.condition(), replacements::get))
                            .then(BytecodeExpressions.constantBoolean(earlyReturnValue).ret())
                            .build());
                }
                else {
                    helper.body().append(ExpressionPlanner.rewrite((CodeBlock) statement, local -> replacements.getOrDefault(local, local)));
                }
            }
            helper.body().ret(BytecodeExpressions.constantBoolean(!earlyReturnValue));
            helpers.add(helper.build());
            names.add(methodName);

            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            BytecodeExpression call = receiver
                    .map(value -> value.invokeSpecial(owner, methodName, helper.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, methodName, helper.methodType(), arguments));
            BytecodeExpression condition = earlyReturnValue ? call : call.not();
            return Optional.of(IfStatement.builder()
                    .condition(condition)
                    .then(BytecodeExpressions.constantBoolean(earlyReturnValue).ret())
                    .build());
        }

        private Optional<Statement> extractRegion(
                MethodDefinition.Model method,
                List<Statement> source,
                int regionStart,
                List<Statement> region,
                Optional<Variable> output)
        {
            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            Statement firstOutputMention = null;
            for (Statement statement : region) {
                List<LocalValue> statementLocals = ExpressionPlanner.locals(statement);
                if (firstOutputMention == null && output.filter(statementLocals::contains).isPresent()) {
                    firstOutputMention = statement;
                }
                locals.addAll(statementLocals);
            }
            // The helper declares the output when the region assigns it before any other statement mentions it.
            boolean initializesOutput = firstOutputMention != null && initializesOutput(firstOutputMention, output.orElseThrow());
            if (initializesOutput) {
                locals.remove(output.orElseThrow());
            }
            else if (output.isPresent()) {
                Variable outputVariable = output.orElseThrow();
                // Passing an uninitialized local into the helper would read an unassigned slot when
                // the region only writes it conditionally (for example in one arm of an inline if).
                if (hasUninitializedDeclaration(method.body(), outputVariable) &&
                        !isDefinitelyAssignedBefore(method.body(), source, regionStart, outputVariable)) {
                    return Optional.empty();
                }
            }
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver) || output.map(Variable::type).filter(this::referencesOwner).isPresent()) {
                return Optional.empty();
            }
            int parameterSlots = locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum();
            if (parameterSlots > 255) {
                return Optional.empty();
            }

            String methodName = helperName(method, "statements");
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(locals, receiver, parameters, replacements);

            MethodDefinition helper = new MethodDefinition(owner, methodName, output.map(Variable::type).orElse(CD_void), parameters);
            if (receiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(receiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment("statements extracted from " + method.name());
            output.ifPresent(variable -> {
                Variable helperOutput = initializesOutput
                        ? helper.body().declare(variable.type(), "result")
                        : helper.body().declare("result", replacements.get(variable));
                replacements.put(variable, helperOutput);
            });
            for (Statement statement : region) {
                Statements.Expression expression = (Statements.Expression) statement;
                helper.body().append(ExpressionPlanner.rewrite(expression.expression(), replacements::get));
            }
            if (output.isEmpty()) {
                helper.body().ret();
            }
            else {
                helper.body().ret(replacements.get(output.orElseThrow()));
            }
            helpers.add(helper.build());
            names.add(methodName);

            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            BytecodeExpression call = receiver
                    .map(value -> value.invokeSpecial(owner, methodName, helper.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, methodName, helper.methodType(), arguments));
            return Optional.of(new Statements.Expression(output.map(variable -> variable.set(call)).orElse(call)));
        }

        private Optional<Statement> extractBlocks(
                MethodDefinition.Model method,
                List<CodeBlock> region,
                List<Statement> liveAfter,
                List<? extends LocalValue> liveAfterBody)
        {
            LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
            region.forEach(block -> collectDeclarations(block, declarations));

            LinkedHashSet<Variable> writes = new LinkedHashSet<>();
            region.forEach(block -> collectWrittenVariables(block, writes));
            writes.removeAll(declarations);
            // An outer local declared without an initializer is helper-local scratch when every block
            // writes it before reading it and later code does not observe its value.
            LinkedHashSet<Variable> scratch = writes.stream()
                    .filter(variable -> hasUninitializedDeclaration(method.body(), variable))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (scratch.stream().anyMatch(variable -> region.stream().anyMatch(block -> readsBeforeWrite(block, variable)) ||
                    isLiveAtStart(liveAfter, liveAfterBody, variable))) {
                return Optional.empty();
            }
            writes.removeAll(scratch);
            if (writes.stream().anyMatch(variable -> !hasInitializer(method.body(), variable))) {
                return Optional.empty();
            }

            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            ExpressionPlanner.collectLocals(region, locals);
            locals.removeAll(declarations);
            locals.removeAll(scratch);
            Optional<Variable> receiver = hiddenReceiver(method, locals);
            if (hasUnsupportedOwnerLocal(locals, receiver)) {
                return Optional.empty();
            }
            LinkedHashSet<Variable> liveWrites = writes.stream()
                    .filter(variable -> isLiveAtStart(liveAfter, liveAfterBody, variable))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (liveWrites.size() > 1) {
                return Optional.empty();
            }
            Optional<Variable> output = liveWrites.stream().findFirst();
            if (output.map(Variable::type).filter(this::referencesOwner).isPresent()) {
                return Optional.empty();
            }

            int parameterSlots = locals.stream().mapToInt(local -> ExpressionPlanner.slotSize(local.type())).sum();
            if (parameterSlots > 255) {
                return Optional.empty();
            }

            String methodName = helperName(method, "blocks");
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(locals, receiver, parameters, replacements);

            MethodDefinition helper = new MethodDefinition(owner, methodName, output.map(Variable::type).orElse(CD_void), parameters);
            if (receiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(receiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment("blocks extracted from " + method.name());
            output.ifPresent(variable -> {
                Variable helperOutput = helper.body().declare("result", replacements.get(variable));
                replacements.put(variable, helperOutput);
            });
            LinkedHashMap<String, Integer> localNames = new LinkedHashMap<>();
            for (Variable variable : scratch) {
                replacements.put(variable, helper.body().declare(variable.type(), stateName(localNames, variable)));
            }
            for (Variable variable : writes) {
                if (output.filter(value -> same(value, variable)).isPresent()) {
                    continue;
                }
                Variable helperLocal = helper.body().declare(stateName(localNames, variable), replacements.get(variable));
                replacements.put(variable, helperLocal);
            }
            for (CodeBlock block : region) {
                helper.body().append(ExpressionPlanner.rewrite(block, local -> replacements.getOrDefault(local, local)));
            }
            if (output.isEmpty()) {
                helper.body().ret();
            }
            else {
                helper.body().ret(replacements.get(output.orElseThrow()));
            }
            helpers.add(helper.build());
            names.add(methodName);

            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            BytecodeExpression call = receiver
                    .map(value -> value.invokeSpecial(owner, methodName, helper.methodType(), arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, methodName, helper.methodType(), arguments));
            return Optional.of(new Statements.Expression(output.map(variable -> variable.set(call)).orElse(call)));
        }

        private static boolean isDefinitelyAssignedBefore(CodeBlock body, List<Statement> source, int regionStart, Variable variable)
        {
            if (containsRawJump(body)) {
                return false;
            }
            for (int index = 0; index < regionStart; index++) {
                if (firstAccess(source.get(index), variable) == FirstAccess.WRITE) {
                    return true;
                }
            }
            return false;
        }

        private Optional<Variable> hiddenReceiver(MethodDefinition.Model method, Set<? extends LocalValue> locals)
        {
            if (!hiddenClass || method.isStatic()) {
                return Optional.empty();
            }
            Variable receiver = method.thisVariable();
            return locals.stream().anyMatch(local -> same(local, receiver)) ? Optional.of(receiver) : Optional.empty();
        }

        private boolean hasUnsupportedOwnerLocal(Set<? extends LocalValue> locals, Optional<Variable> receiver)
        {
            return hiddenClass && locals.stream().anyMatch(local -> referencesOwner(local.type()) && !isReceiver(local, receiver));
        }

        private boolean referencesOwner(ClassDesc type)
        {
            while (type.isArray()) {
                type = type.componentType();
            }
            return type.equals(owner);
        }

        private static boolean isReceiver(LocalValue local, Optional<Variable> receiver)
        {
            return receiver.filter(value -> same(local, value)).isPresent();
        }

        private static void bindHelperParameters(
                Collection<? extends LocalValue> locals,
                Optional<Variable> receiver,
                List<Parameter> parameters,
                Map<LocalValue, BytecodeExpression> replacements)
        {
            Set<String> usedNames = new HashSet<>();
            for (LocalValue local : locals) {
                if (isReceiver(local, receiver)) {
                    continue;
                }
                String base = sanitize(local.name().equals("this") ? "receiver" : local.name());
                Parameter parameter = Parameter.arg(uniqueName(usedNames, base), local.type());
                parameters.add(parameter);
                replacements.put(local, parameter);
            }
        }

        private static String uniqueName(Set<String> usedNames, String base)
        {
            if (usedNames.add(base)) {
                return base;
            }
            int suffix = 2;
            while (!usedNames.add(base + suffix)) {
                suffix++;
            }
            return base + suffix;
        }

        private static BytecodeExpression[] helperArguments(Collection<? extends LocalValue> locals, Optional<Variable> receiver)
        {
            return locals.stream()
                    .filter(local -> !isReceiver(local, receiver))
                    .toArray(BytecodeExpression[]::new);
        }

        private String helperName(MethodDefinition.Model method, String category)
        {
            return helperName(method.name(), category);
        }

        private String helperName(String sourceName, String category)
        {
            return helperNames.next(sanitize(sourceName), category);
        }

        private record Continuation(String name, MethodTypeDesc methodType) {}

        private record ContinuationExtraction(int start, Statement invocation) {}

        private record ChunkEntry(List<LocalValue> locals, Optional<Variable> receiver, List<Variable> redeclared) {}

        private record SwitchCallee(int upper, BytecodeExpression call) {}

        private record SegmentPlan(ChunkEntry entry, Optional<Variable> output, int outputId, List<Variable> declaredLater, int callEstimate) {}

        private sealed interface FrameStep
                permits PlannedSegment, PlannedInline {}

        private record PlannedSegment(int start, int end, SegmentPlan plan)
                implements FrameStep {}

        private record PlannedInline(int start, int end)
                implements FrameStep {}

        private record PlannedFrame(List<FrameStep> steps, int tailStart) {}

        private record BodyAnalysis(int estimate, boolean complexScopedBlocks, boolean hasSynthetic, int initializers, int largestBranch)
        {
            private boolean needsPlanning(int triggerBudget)
            {
                return estimate > triggerBudget || complexScopedBlocks;
            }
        }

        private record ScopedBlock(CodeBlock block, ExpressionPlanner.Metrics metrics, int sourceEnd) {}

        private record ScopedBlockRun(List<ScopedBlock> blocks, int sourceEnd) {}

        private record PlannedSyntheticExpression(ClassDesc type, CodeBlock setup, BytecodeExpression value, String rendering)
                implements SyntheticExpression
        {
            private PlannedSyntheticExpression
            {
                requireNonNull(type, "type is null");
                requireNonNull(setup, "setup is null");
                requireNonNull(value, "value is null");
                requireNonNull(rendering, "rendering is null");
            }

            @Override
            public ExpressionPlan expansion(ExpansionContext context)
            {
                requireNonNull(context, "context is null");
                return new ExpressionPlan(setup, value);
            }

            @Override
            public String toString()
            {
                return rendering;
            }
        }
    }

    private static MethodDefinition.Model copy(MethodDefinition.Model method, CodeBlock body)
    {
        return new MethodDefinition.Model(
                method.declaringType(),
                method.access(),
                method.name(),
                method.methodType(),
                method.parameters(),
                method.parameterMetadata(),
                method.receiver(),
                Optional.of(body),
                method.exceptions(),
                method.signature(),
                method.comment(),
                method.visibleAnnotations(),
                method.invisibleAnnotations());
    }

    private static boolean isSimpleExpression(Statement statement)
    {
        if (!(statement instanceof Statements.Expression(BytecodeExpression expression))) {
            return false;
        }
        if (!ExpressionPlanner.canRewriteValue(expression)) {
            return false;
        }
        if (!(expression instanceof CoreExpression core)) {
            return true;
        }
        return isSimpleCore(core);
    }

    private static boolean isSimpleCore(CoreExpression core)
    {
        return switch (core.node()) {
            case ExpressionNode.Adapter adapter -> !adapter.keyword().equals("return") && !adapter.keyword().equals("throw");
            case ExpressionNode.Constant constant -> !(constant.type().equals(CD_void) && constant.value() == null);
            case ExpressionNode.Binary _,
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
                 ExpressionNode.SetVariable _,
                 ExpressionNode.Increment _ -> true;
        };
    }

    private static boolean isExtractableBlock(CodeBlock block)
    {
        for (Statement statement : block.statements()) {
            if (!isExtractableStatement(statement)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExtractableBranchBlock(CodeBlock block)
    {
        return block.statements().stream().allMatch(StatementPlanner::isExtractableBranchStatement);
    }

    private static boolean isExtractableBranchStatement(Statement statement)
    {
        return switch (statement) {
            case BytecodeExpression expression -> isExtractableBranchExpression(expression);
            case Statements.Expression expression -> isExtractableBranchExpression(expression.expression());
            case Statements.InitializedDeclaration declaration -> isExtractableBranchExpression(declaration.initializer());
            case Statements.Declaration _,
                 Statements.Comment _ -> true;
            case CodeBlock block -> isExtractableBranchBlock(block);
            case IfStatement value -> isExtractableBranch(value);
            case DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> false;
        };
    }

    private static boolean isExtractableBranch(IfStatement value)
    {
        IfStatement current = value;
        while (true) {
            if (!isExtractableBranchExpression(current.condition()) || !isExtractableBranchBlock(current.ifTrue())) {
                return false;
            }
            if (!current.hasElseIf()) {
                return isExtractableBranchBlock(current.ifFalse());
            }
            current = current.elseIf();
        }
    }

    private static boolean isExtractableBranchExpression(BytecodeExpression expression)
    {
        if (expression instanceof CoreExpression core && core.node() instanceof ExpressionNode.Adapter adapter) {
            return adapter.keyword().equals("throw") && isExtractableExpression(adapter.value());
        }
        return isExtractableExpression(expression);
    }

    private static boolean isExtractableStatement(Statement statement)
    {
        return switch (statement) {
            case BytecodeExpression expression -> isExtractableExpression(expression);
            case Statements.Expression expression -> isExtractableExpression(expression.expression());
            case Statements.InitializedDeclaration declaration -> isExtractableExpression(declaration.initializer());
            case Statements.Declaration _,
                 Statements.Comment _ -> true;
            case CodeBlock block -> isExtractableBlock(block);
            case IfStatement value -> isExtractable(value);
            case DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> false;
        };
    }

    private static boolean isExtractable(IfStatement value)
    {
        IfStatement current = value;
        while (true) {
            if (!isExtractableExpression(current.condition()) || !isExtractableBlock(current.ifTrue())) {
                return false;
            }
            if (!current.hasElseIf()) {
                return isExtractableBlock(current.ifFalse());
            }
            current = current.elseIf();
        }
    }

    private static boolean isExtractableExpression(BytecodeExpression expression)
    {
        return switch (expression) {
            case LocalValue _ -> true;
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                yield isExtractableBlock(plan.setup()) && isExtractableExpression(plan.value());
            }
            case CoreExpression core -> {
                if (!isSimpleCore(core)) {
                    yield false;
                }
                List<BytecodeExpression> children = core.children();
                for (int index = 0; index < children.size(); index++) {
                    if (!isExtractableExpression(children.get(index))) {
                        yield false;
                    }
                }
                yield true;
            }
        };
    }

    private static void collectDeclarations(Statement statement, Set<Variable> declarations)
    {
        switch (statement) {
            case BytecodeExpression expression -> collectDeclarations(expression, declarations);
            case Statements.Expression expression -> collectDeclarations(expression.expression(), declarations);
            case Statements.Declaration declaration -> declarations.add(declaration.variable());
            case Statements.InitializedDeclaration declaration -> {
                declarations.add(declaration.variable());
                collectDeclarations(declaration.initializer(), declarations);
            }
            case CodeBlock block -> block.statements().forEach(item -> collectDeclarations(item, declarations));
            case IfStatement value -> {
                IfStatement current = value;
                while (true) {
                    collectDeclarations(current.condition(), declarations);
                    collectDeclarations(current.ifTrue(), declarations);
                    if (!current.hasElseIf()) {
                        collectDeclarations(current.ifFalse(), declarations);
                        break;
                    }
                    current = current.elseIf();
                }
            }
            case DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.Comment _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> {}
        }
    }

    private static void collectDeclarations(BytecodeExpression expression, Set<Variable> declarations)
    {
        switch (expression) {
            case LocalValue _ -> {}
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                collectDeclarations(plan.setup(), declarations);
                collectDeclarations(plan.value(), declarations);
            }
            case CoreExpression core -> core.children().forEach(child -> collectDeclarations(child, declarations));
        }
    }

    private static Optional<Boolean> orderedEarlyBooleanReturn(Statement statement)
    {
        Optional<Boolean> directReturn = earlyBooleanReturnValue(statement);
        if (directReturn.isPresent()) {
            return directReturn;
        }
        if (!(statement instanceof CodeBlock block) || !isExtractableConditionBlock(block)) {
            return Optional.empty();
        }
        LinkedHashSet<Boolean> returnValues = new LinkedHashSet<>();
        collectBooleanReturnValues(block, returnValues);
        if (returnValues.size() != 1) {
            return Optional.empty();
        }
        return Optional.of(returnValues.getFirst());
    }

    private static boolean isExtractableConditionBlock(CodeBlock block)
    {
        return block.statements().stream().allMatch(StatementPlanner::isExtractableConditionStatement);
    }

    private static boolean isExtractableConditionStatement(Statement statement)
    {
        return switch (statement) {
            case BytecodeExpression expression -> isExtractableConditionExpression(expression);
            case Statements.Expression expression -> isExtractableConditionExpression(expression.expression());
            case Statements.InitializedDeclaration declaration -> isExtractableExpression(declaration.initializer());
            case Statements.Declaration _,
                 Statements.Comment _ -> true;
            case CodeBlock block -> isExtractableConditionBlock(block);
            case IfStatement value -> isExtractableCondition(value);
            case DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> false;
        };
    }

    private static boolean isExtractableCondition(IfStatement value)
    {
        IfStatement current = value;
        while (true) {
            if (!isExtractableExpression(current.condition()) || !isExtractableConditionBlock(current.ifTrue())) {
                return false;
            }
            if (!current.hasElseIf()) {
                return isExtractableConditionBlock(current.ifFalse());
            }
            current = current.elseIf();
        }
    }

    private static boolean isExtractableConditionExpression(BytecodeExpression expression)
    {
        if (booleanReturnValue(expression).isPresent()) {
            return true;
        }
        if (expression instanceof CoreExpression core && core.node() instanceof ExpressionNode.Adapter adapter && adapter.keyword().equals("throw")) {
            return isExtractableExpression(adapter.value());
        }
        return isExtractableExpression(expression);
    }

    private static void collectBooleanReturnValues(Statement statement, Set<Boolean> returnValues)
    {
        switch (statement) {
            case BytecodeExpression expression -> booleanReturnValue(expression).ifPresent(returnValues::add);
            case Statements.Expression expression -> booleanReturnValue(expression.expression()).ifPresent(returnValues::add);
            case CodeBlock block -> block.statements().forEach(value -> collectBooleanReturnValues(value, returnValues));
            case IfStatement value -> {
                IfStatement current = value;
                while (true) {
                    collectBooleanReturnValues(current.ifTrue(), returnValues);
                    if (!current.hasElseIf()) {
                        collectBooleanReturnValues(current.ifFalse(), returnValues);
                        break;
                    }
                    current = current.elseIf();
                }
            }
            case Statements.InitializedDeclaration _,
                 Statements.Declaration _,
                 Statements.Comment _,
                 DoWhileLoop _,
                 ForLoop _,
                 LoopJump _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> {}
        }
    }

    private static Optional<Boolean> earlyBooleanReturnValue(Statement statement)
    {
        if (!(statement instanceof IfStatement ifStatement) || !ifStatement.ifFalse().isEmpty() || ifStatement.ifTrue().statements().size() != 1) {
            return Optional.empty();
        }
        if (!ExpressionPlanner.canRewriteValue(ifStatement.condition())) {
            return Optional.empty();
        }
        Statement body = ifStatement.ifTrue().statements().getFirst();
        if (!(body instanceof Statements.Expression expression)) {
            return Optional.empty();
        }
        return booleanReturnValue(expression.expression());
    }

    private static Optional<Boolean> booleanReturnValue(BytecodeExpression expression)
    {
        if (expression instanceof CoreExpression core &&
                core.node() instanceof ExpressionNode.Adapter adapter &&
                adapter.keyword().equals("return") &&
                adapter.value() instanceof CoreExpression value &&
                value.node() instanceof ExpressionNode.Constant constant &&
                constant.type().equals(ConstantDescs.CD_boolean) &&
                constant.value() instanceof Boolean booleanValue) {
            return Optional.of(booleanValue);
        }
        return Optional.empty();
    }

    private static Optional<BytecodeExpression> returnValue(Statement statement)
    {
        if (!(statement instanceof Statements.Expression(CoreExpression core)) ||
                !(core.node() instanceof ExpressionNode.Adapter adapter) ||
                !adapter.keyword().equals("return")) {
            return Optional.empty();
        }
        return Optional.of(adapter.value());
    }

    private static Set<Variable> writtenVariables(Statement statement)
    {
        LinkedHashSet<Variable> writes = new LinkedHashSet<>();
        collectWrittenVariables(statement, writes);
        return Set.copyOf(writes);
    }

    private static void writtenVariables(BytecodeExpression expression, Set<Variable> writes)
    {
        switch (expression) {
            case LocalValue _ -> {}
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                plan.setup().statements().forEach(statement -> writes.addAll(writtenVariables(statement)));
                writtenVariables(plan.value(), writes);
            }
            case CoreExpression core -> {
                switch (core.node()) {
                    case ExpressionNode.SetVariable set -> writes.add(set.variable());
                    case ExpressionNode.Increment increment -> writes.add(increment.variable());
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
                         ExpressionNode.Adapter _ -> {}
                }
                core.children().forEach(child -> writtenVariables(child, writes));
            }
        }
    }

    private static boolean initializesOutput(Statement statement, Variable output)
    {
        return firstAccess(statement, output) == FirstAccess.WRITE;
    }

    private static boolean hasInitializer(CodeBlock body, Variable variable)
    {
        return body.statements().stream()
                .filter(Statements.InitializedDeclaration.class::isInstance)
                .map(Statements.InitializedDeclaration.class::cast)
                .map(Statements.InitializedDeclaration::variable)
                .anyMatch(declaration -> same(declaration, variable));
    }

    private static boolean hasUninitializedDeclaration(CodeBlock body, Variable variable)
    {
        return body.statements().stream()
                .filter(Statements.Declaration.class::isInstance)
                .map(Statements.Declaration.class::cast)
                .map(Statements.Declaration::variable)
                .anyMatch(declaration -> same(declaration, variable));
    }

    private static void collectWrittenVariables(Statement statement, Set<Variable> writes)
    {
        switch (statement) {
            case BytecodeExpression expression -> writtenVariables(expression, writes);
            case Statements.Expression expression -> writtenVariables(expression.expression(), writes);
            case Statements.InitializedDeclaration declaration -> writtenVariables(declaration.initializer(), writes);
            case CodeBlock block -> block.statements().forEach(item -> collectWrittenVariables(item, writes));
            case IfStatement value -> {
                IfStatement current = value;
                while (true) {
                    writtenVariables(current.condition(), writes);
                    collectWrittenVariables(current.ifTrue(), writes);
                    if (!current.hasElseIf()) {
                        collectWrittenVariables(current.ifFalse(), writes);
                        break;
                    }
                    current = current.elseIf();
                }
            }
            case Statements.ConstructorInvocation invocation -> invocation.arguments().forEach(argument -> writtenVariables(argument, writes));
            case ForLoop value -> {
                collectWrittenVariables(value.initializer(), writes);
                writtenVariables(value.condition(), writes);
                collectWrittenVariables(value.update(), writes);
                collectWrittenVariables(value.body(), writes);
            }
            case WhileLoop value -> {
                writtenVariables(value.condition(), writes);
                collectWrittenVariables(value.body(), writes);
            }
            case DoWhileLoop value -> {
                collectWrittenVariables(value.body(), writes);
                writtenVariables(value.condition(), writes);
            }
            case SwitchStatement value -> {
                writtenVariables(value.expression(), writes);
                value.cases().forEach(item -> collectWrittenVariables(item.body(), writes));
                collectWrittenVariables(value.defaultCase(), writes);
            }
            case TryCatch value -> {
                collectWrittenVariables(value.tryBlock(), writes);
                value.catches().forEach(item -> collectWrittenVariables(item.body(), writes));
                value.finallyBlock().ifPresent(item -> collectWrittenVariables(item, writes));
            }
            case LoopJump _,
                 Statements.Comment _,
                 Statements.Declaration _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> {}
        }
    }

    private static boolean isAssignedAtTopLevel(List<Statement> statements, Variable variable)
    {
        for (Statement statement : statements) {
            if (statement instanceof Statements.InitializedDeclaration declaration && same(declaration.variable(), variable)) {
                return true;
            }
            BytecodeExpression expression = statement instanceof Statements.Expression value ? value.expression() : null;
            if (expression instanceof CoreExpression core && core.node() instanceof ExpressionNode.SetVariable set && same(set.variable(), variable)) {
                return true;
            }
        }
        return false;
    }

    // True when a goto, or a break or continue of a loop outside the statement, can leave it.
    private static boolean jumpsOut(Statement statement)
    {
        Set<Object> loops = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> targets = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean gotoFound = contains(statement, item -> {
            switch (item) {
                case WhileLoop loop -> loops.add(loop.target());
                case ForLoop loop -> loops.add(loop.target());
                case DoWhileLoop loop -> loops.add(loop.target());
                case LoopJump jump -> targets.add(jump.target());
                default -> {}
            }
            return item instanceof Statements.Jump;
        }, _ -> false);
        return gotoFound || !loops.containsAll(targets);
    }

    // True when the statement never completes normally: it returns or throws on every path, so code after it
    // cannot run.
    private static boolean endsAbruptly(Statement statement)
    {
        return switch (statement) {
            case CodeBlock block -> block.statements().stream().anyMatch(StatementPlanner::endsAbruptly);
            case IfStatement value -> endsAbruptly(value);
            case SwitchStatement value -> value.cases().stream().allMatch(item -> endsAbruptly(item.body())) && endsAbruptly(value.defaultCase());
            case TryCatch value -> value.finallyBlock().map(StatementPlanner::endsAbruptly).orElse(false) ||
                    (endsAbruptly(value.tryBlock()) && value.catches().stream().allMatch(item -> endsAbruptly(item.body())));
            case Statements.Expression value -> endsAbruptly(value.expression());
            case CoreExpression core -> ModelValidator.isReturn(core.node()) ||
                    (core.node() instanceof ExpressionNode.Adapter adapter && adapter.keyword().equals("throw"));
            default -> false;
        };
    }

    private static boolean endsAbruptly(IfStatement value)
    {
        IfStatement current = value;
        while (true) {
            if (!endsAbruptly(current.ifTrue())) {
                return false;
            }
            if (!current.hasElseIf()) {
                return endsAbruptly(current.ifFalse());
            }
            current = current.elseIf();
        }
    }

    private static boolean readsBeforeWrite(CodeBlock block, Variable variable)
    {
        return isLiveAtStart(List.of(block), List.of(), variable);
    }

    private static String stateName(Map<String, Integer> names, Variable variable)
    {
        String sanitized = sanitize(variable.name());
        String base = sanitized.endsWith("State") ? sanitized : sanitized + "State";
        int occurrence = names.merge(base, 1, Integer::sum);
        return occurrence == 1 ? base : base + occurrence;
    }

    // Single-pass per-statement scanner collecting return/raw-jump presence, outer-local encounter
    // order, and written tracked variables without allocating streams or temporary sets.
    private static final class StatementScan
    {
        private final IdentityHashMap<LocalValue, Integer> localIds;
        private final int trackedVariableCount;
        private final LinkedHashSet<Integer> referencedIds = new LinkedHashSet<>();
        private final BitSet writes;
        private final Set<SyntheticExpression> activeSynthetics = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean hasReturn;
        private boolean hasRawJump;

        private StatementScan(IdentityHashMap<LocalValue, Integer> localIds, int trackedVariableCount)
        {
            this.localIds = localIds;
            this.trackedVariableCount = trackedVariableCount;
            this.writes = new BitSet(trackedVariableCount);
        }

        private boolean scan(Statement statement)
        {
            referencedIds.clear();
            writes.clear();
            hasReturn = false;
            hasRawJump = false;
            visitStatement(statement);
            return !hasRawJump;
        }

        private int[] copyReferencedIds()
        {
            if (referencedIds.isEmpty()) {
                return EMPTY_INTS;
            }
            int[] result = new int[referencedIds.size()];
            int out = 0;
            for (int id : referencedIds) {
                result[out++] = id;
            }
            return result;
        }

        private int[] copyWrites()
        {
            int count = writes.cardinality();
            if (count == 0) {
                return EMPTY_INTS;
            }
            int[] result = new int[count];
            int out = 0;
            for (int id = writes.nextSetBit(0); id >= 0; id = writes.nextSetBit(id + 1)) {
                result[out++] = id;
            }
            return result;
        }

        private void visitStatement(Statement statement)
        {
            if (hasRawJump) {
                return;
            }
            switch (statement) {
                case BytecodeExpression expression -> visitExpression(expression);
                case Statements.Expression expression -> visitExpression(expression.expression());
                case Statements.InitializedDeclaration declaration -> visitExpression(declaration.initializer());
                case Statements.Declaration _,
                     Statements.Comment _,
                     LoopJump _ -> {}
                case Statements.Jump _,
                     Statements.LabelBinding _ -> hasRawJump = true;
                case CodeBlock block -> block.statements().forEach(this::visitStatement);
                case IfStatement value -> {
                    IfStatement current = value;
                    while (true) {
                        visitExpression(current.condition());
                        visitStatement(current.ifTrue());
                        if (hasRawJump) {
                            return;
                        }
                        if (!current.hasElseIf()) {
                            visitStatement(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visitStatement(value.initializer());
                    visitExpression(value.condition());
                    visitStatement(value.update());
                    visitStatement(value.body());
                }
                case WhileLoop value -> {
                    visitExpression(value.condition());
                    visitStatement(value.body());
                }
                case DoWhileLoop value -> {
                    visitStatement(value.body());
                    visitExpression(value.condition());
                }
                case SwitchStatement value -> {
                    visitExpression(value.expression());
                    for (SwitchStatement.Case item : value.cases()) {
                        visitStatement(item.body());
                    }
                    visitStatement(value.defaultCase());
                }
                case TryCatch value -> {
                    visitStatement(value.tryBlock());
                    for (TryCatch.CatchClause item : value.catches()) {
                        visitStatement(item.body());
                    }
                    value.finallyBlock().ifPresent(this::visitStatement);
                }
                case Statements.ConstructorInvocation invocation -> visitExpressions(invocation.arguments());
            }
        }

        private void visitExpression(BytecodeExpression expression)
        {
            if (hasRawJump) {
                return;
            }
            switch (expression) {
                case LocalValue local -> {
                    Integer id = localIds.get(local);
                    if (id != null) {
                        referencedIds.add(id);
                    }
                }
                case SyntheticExpression synthetic -> {
                    if (!activeSynthetics.add(synthetic)) {
                        throw new CompilationException("Recursive synthetic expression: " + synthetic);
                    }
                    try {
                        ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                        visitStatement(plan.setup());
                        visitExpression(plan.value());
                    }
                    finally {
                        activeSynthetics.remove(synthetic);
                    }
                }
                case CoreExpression core -> {
                    ExpressionNode node = core.node();
                    hasReturn |= ModelValidator.isReturn(node);
                    switch (node) {
                        case ExpressionNode.SetVariable set -> recordWrite(set.variable());
                        case ExpressionNode.Increment increment -> recordWrite(increment.variable());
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
                             ExpressionNode.Adapter _ -> {}
                    }
                    visitExpressions(core.children());
                }
            }
        }

        private void visitExpressions(List<BytecodeExpression> expressions)
        {
            for (int index = 0; index < expressions.size() && !hasRawJump; index++) {
                visitExpression(expressions.get(index));
            }
        }

        private void recordWrite(Variable variable)
        {
            Integer id = localIds.get(variable);
            if (id != null && id < trackedVariableCount) {
                writes.set(id);
            }
        }
    }

    // Precomputed per-statement summaries and cut-boundary live sets for extractTailContinuations.
    //
    // Outer local id layout in `outerLocals`:
    //   [0, declarationIndex.length)         top-level declared variables (indexed by `declarationIndex`)
    //   [declarationIndex.length, trackedVariableCount)  receiver `this` for instance methods (write/liveness-tracked)
    //   [trackedVariableCount, outerLocals.length)       method parameters
    //
    // Arrays indexed by local id: `outerLocals`, `lastReference`.
    // Arrays indexed by top-level declared variable id: `declarationIndex`.
    // Arrays indexed by statement index [0, count): `topLevelDeclarationId`, `topLevelAssignedId`,
    // `referencedLocals`, `writtenVariables`.
    // Arrays indexed by statement boundary [0, count]: `suffixEstimate`, `returnSuffix`, `liveIn`
    // (populated at cut boundaries only).
    private static final class TailBodyAnalysis
    {
        private final int trackedVariableCount;
        private final int hiddenReceiverId;
        private final LocalValue[] outerLocals;
        private final int[] declarationIndex;
        private final int[] topLevelDeclarationId;
        private final int[] topLevelAssignedId;
        private final long[] suffixEstimate;
        private final int[] returnSuffix;
        private final int[][] referencedLocals;
        private final int[][] writtenVariables;
        private final int[] lastReference;
        private final BitSet[] liveIn;
        private final List<Integer> cuts;

        private TailBodyAnalysis(
                int trackedVariableCount,
                int hiddenReceiverId,
                LocalValue[] outerLocals,
                int[] declarationIndex,
                int[] topLevelDeclarationId,
                int[] topLevelAssignedId,
                long[] suffixEstimate,
                int[] returnSuffix,
                int[][] referencedLocals,
                int[][] writtenVariables,
                int[] lastReference,
                BitSet[] liveIn,
                List<Integer> cuts)
        {
            this.trackedVariableCount = trackedVariableCount;
            this.hiddenReceiverId = hiddenReceiverId;
            this.outerLocals = outerLocals;
            this.declarationIndex = declarationIndex;
            this.topLevelDeclarationId = topLevelDeclarationId;
            this.topLevelAssignedId = topLevelAssignedId;
            this.suffixEstimate = suffixEstimate;
            this.returnSuffix = returnSuffix;
            this.referencedLocals = referencedLocals;
            this.writtenVariables = writtenVariables;
            this.lastReference = lastReference;
            this.liveIn = liveIn;
            this.cuts = cuts;
        }

        private static Optional<TailBodyAnalysis> analyze(MethodDefinition.Model method, List<Statement> statements, boolean hiddenClass, int regionBudget)
        {
            int count = statements.size();
            ArrayList<LocalValue> outerLocalList = new ArrayList<>();
            IdentityHashMap<LocalValue, Integer> localIds = new IdentityHashMap<>();
            int[] topLevelDeclarationId = new int[count];
            int[] topLevelAssignedId = new int[count];
            Arrays.fill(topLevelDeclarationId, -1);
            Arrays.fill(topLevelAssignedId, -1);
            ArrayList<Integer> declarationIndices = new ArrayList<>();
            BitSet uninitializedDeclarations = new BitSet();

            for (int index = 0; index < count; index++) {
                switch (statements.get(index)) {
                    case Statements.Declaration declaration -> {
                        int id = registerVariable(declaration.variable(), index, true, outerLocalList, localIds, declarationIndices, uninitializedDeclarations);
                        topLevelDeclarationId[index] = id;
                    }
                    case Statements.InitializedDeclaration declaration -> {
                        int id = registerVariable(declaration.variable(), index, false, outerLocalList, localIds, declarationIndices, uninitializedDeclarations);
                        topLevelDeclarationId[index] = id;
                        topLevelAssignedId[index] = id;
                    }
                    default -> {}
                }
            }
            int declaredVariableCount = outerLocalList.size();
            int hiddenReceiverId = -1;
            if (!method.isStatic()) {
                int thisId = localIds.computeIfAbsent(method.thisVariable(), key -> {
                    outerLocalList.add(key);
                    return outerLocalList.size() - 1;
                });
                if (hiddenClass) {
                    hiddenReceiverId = thisId;
                }
            }
            int trackedVariableCount = outerLocalList.size();
            for (Parameter parameter : method.parameters()) {
                localIds.computeIfAbsent(parameter, key -> {
                    outerLocalList.add(key);
                    return outerLocalList.size() - 1;
                });
            }

            int[] declarationIndex = declarationIndices.stream().mapToInt(Integer::intValue).toArray();
            int[] firstTopLevelAssign = new int[declaredVariableCount];
            Arrays.fill(firstTopLevelAssign, count);
            for (int index = 0; index < count; index++) {
                if (statements.get(index) instanceof Statements.Expression(CoreExpression core) &&
                        core.node() instanceof ExpressionNode.SetVariable set) {
                    Integer id = localIds.get(set.variable());
                    if (id != null && id < trackedVariableCount) {
                        topLevelAssignedId[index] = id;
                        if (id < declaredVariableCount && uninitializedDeclarations.get(id) &&
                                index > declarationIndex[id] && firstTopLevelAssign[id] == count) {
                            firstTopLevelAssign[id] = index;
                        }
                    }
                }
            }

            long[] suffixEstimate = new long[count + 1];
            for (int index = count - 1; index >= 0; index--) {
                suffixEstimate[index] = suffixEstimate[index + 1] + ExpressionPlanner.estimate(statements.get(index));
            }

            // When no local is declared without an initializer, cuts depend only on estimates and abrupt
            // ends, so we can select cuts up front and snapshot live sets only at cut boundaries.
            List<Integer> cuts = uninitializedDeclarations.isEmpty()
                    ? selectCuts(statements, suffixEstimate, new boolean[0], regionBudget)
                    : List.of();
            if (uninitializedDeclarations.isEmpty() && cuts.isEmpty()) {
                return Optional.empty();
            }

            LocalValue[] outerLocals = outerLocalList.toArray(LocalValue[]::new);
            int[] returnSuffix = new int[count + 1];
            int[][] referencedLocals = new int[count][];
            int[][] writtenVariables = new int[count][];
            int[] lastReference = new int[outerLocals.length];
            Arrays.fill(lastReference, -1);
            BitSet[] liveIn = new BitSet[count + 1];

            BitSet live = new BitSet(trackedVariableCount);
            BitSet lastSnapshot = EMPTY_BITSET;
            BitSet unassigned = new BitSet(declaredVariableCount);
            boolean[] blockedByUnassigned = uninitializedDeclarations.isEmpty() ? new boolean[0] : new boolean[count];
            if (!uninitializedDeclarations.isEmpty()) {
                for (int id = uninitializedDeclarations.nextSetBit(0); id >= 0; id = uninitializedDeclarations.nextSetBit(id + 1)) {
                    if (firstTopLevelAssign[id] == count) {
                        unassigned.set(id);
                    }
                }
            }

            int cutCursor = cuts.size() - 1;
            StatementScan scan = new StatementScan(localIds, trackedVariableCount);
            for (int index = count - 1; index >= 0; index--) {
                Statement statement = statements.get(index);
                if (!scan.scan(statement)) {
                    return Optional.empty();
                }
                returnSuffix[index] = returnSuffix[index + 1] + (scan.hasReturn ? 1 : 0);

                int[] referencedIds = scan.copyReferencedIds();
                referencedLocals[index] = referencedIds;
                for (int id : referencedIds) {
                    if (lastReference[id] < 0) {
                        lastReference[id] = index;
                    }
                }
                writtenVariables[index] = scan.copyWrites();

                updateLiveIn(statement, referencedIds, topLevelDeclarationId[index], outerLocals, trackedVariableCount, live);
                if (uninitializedDeclarations.isEmpty()) {
                    if (cutCursor >= 0 && cuts.get(cutCursor) == index) {
                        lastSnapshot = snapshotLive(live, lastSnapshot);
                        liveIn[index] = lastSnapshot;
                        cutCursor--;
                    }
                }
                else {
                    int assignedId = topLevelAssignedId[index];
                    if (assignedId >= 0 && assignedId < declaredVariableCount && firstTopLevelAssign[assignedId] == index) {
                        unassigned.set(assignedId);
                    }
                    int declarationId = topLevelDeclarationId[index];
                    if (declarationId >= 0 && uninitializedDeclarations.get(declarationId)) {
                        unassigned.clear(declarationId);
                    }
                    blockedByUnassigned[index] = live.intersects(unassigned);
                }
            }

            if (!uninitializedDeclarations.isEmpty()) {
                cuts = selectCuts(statements, suffixEstimate, blockedByUnassigned, regionBudget);
                if (cuts.isEmpty()) {
                    return Optional.empty();
                }
                live.clear();
                lastSnapshot = EMPTY_BITSET;
                cutCursor = cuts.size() - 1;
                for (int index = count - 1; index >= cuts.getFirst(); index--) {
                    updateLiveIn(statements.get(index), referencedLocals[index], topLevelDeclarationId[index], outerLocals, trackedVariableCount, live);
                    if (cutCursor >= 0 && cuts.get(cutCursor) == index) {
                        lastSnapshot = snapshotLive(live, lastSnapshot);
                        liveIn[index] = lastSnapshot;
                        cutCursor--;
                    }
                }
            }

            return Optional.of(new TailBodyAnalysis(
                    trackedVariableCount,
                    hiddenReceiverId,
                    outerLocals,
                    declarationIndex,
                    topLevelDeclarationId,
                    topLevelAssignedId,
                    suffixEstimate,
                    returnSuffix,
                    referencedLocals,
                    writtenVariables,
                    lastReference,
                    liveIn,
                    cuts));
        }

        private static void updateLiveIn(
                Statement statement,
                int[] referencedIds,
                int topLevelDeclarationId,
                LocalValue[] outerLocals,
                int trackedVariableCount,
                BitSet live)
        {
            // No top-level statement can jump out here: raw jumps abort analysis above, and the
            // validator rejects loop jumps outside their enclosing loop. The opaque constructs
            // therefore read every tracked local they reference without needing `jumpsOut`.
            boolean opaque = statement instanceof ForLoop || statement instanceof WhileLoop ||
                    statement instanceof SwitchStatement || statement instanceof TryCatch;
            for (int id : referencedIds) {
                if (id >= trackedVariableCount) {
                    continue;
                }
                if (opaque) {
                    live.set(id);
                }
                else {
                    switch (firstAccess(statement, (Variable) outerLocals[id])) {
                        case READ -> live.set(id);
                        case WRITE -> live.clear(id);
                        case NONE -> {}
                    }
                }
            }
            if (topLevelDeclarationId >= 0) {
                live.clear(topLevelDeclarationId);
            }
        }

        private static BitSet snapshotLive(BitSet live, BitSet previous)
        {
            if (live.isEmpty()) {
                return EMPTY_BITSET;
            }
            if (live.equals(previous)) {
                return previous;
            }
            return BitSet.valueOf(live.toLongArray());
        }

        private static List<Integer> selectCuts(List<Statement> statements, long[] suffixEstimate, boolean[] blockedByUnassigned, int regionBudget)
        {
            // A cut needs every prefix local that the rest reads to be assigned already, which only
            // a local declared without an initializer can fail.
            ArrayList<Integer> cuts = new ArrayList<>();
            long estimated = 0;
            for (int index = 0; index < statements.size(); index++) {
                // Nothing after a return or throw can run, and a chunk made only of such code cannot complete.
                if (index > 0 && endsAbruptly(statements.get(index - 1))) {
                    break;
                }
                long candidateEstimate = suffixEstimate[index] - suffixEstimate[index + 1];
                if (estimated > 0 && estimated + candidateEstimate > regionBudget &&
                        (blockedByUnassigned.length == 0 || !blockedByUnassigned[index])) {
                    cuts.add(index);
                    estimated = 0;
                }
                estimated += candidateEstimate;
            }
            // A last chunk too small to be worth a call stays with the previous one.
            int minFinalChunkBudget = regionBudget / MIN_FINAL_CHUNK_BUDGET_DIVISOR;
            while (!cuts.isEmpty() && suffixEstimate[cuts.getLast()] <= minFinalChunkBudget) {
                cuts.removeLast();
            }
            return cuts;
        }

        private static int registerVariable(
                Variable variable,
                int index,
                boolean uninitialized,
                List<LocalValue> outerLocalList,
                Map<LocalValue, Integer> localIds,
                List<Integer> declarationIndices,
                BitSet uninitializedDeclarations)
        {
            Integer existing = localIds.get(variable);
            if (existing != null) {
                return existing;
            }
            int id = outerLocalList.size();
            outerLocalList.add(variable);
            localIds.put(variable, id);
            declarationIndices.add(index);
            if (uninitialized) {
                uninitializedDeclarations.set(id);
            }
            return id;
        }

        private int statementCount()
        {
            return referencedLocals.length;
        }

        private int declaredVariableCount()
        {
            return declarationIndex.length;
        }

        private long rangeEstimate(int start, int end)
        {
            return suffixEstimate[start] - suffixEstimate[end];
        }

        private boolean rangeHasReturn(int start, int end)
        {
            return returnSuffix[start] > returnSuffix[end];
        }

        private boolean isAssignedInRange(int start, int end, int varId)
        {
            for (int index = start; index < end; index++) {
                if (topLevelAssignedId[index] == varId) {
                    return true;
                }
            }
            return false;
        }

        private void addRangeAssigned(BitSet target, int start, int end)
        {
            int declaredCount = declaredVariableCount();
            for (int index = start; index < end; index++) {
                int assignedId = topLevelAssignedId[index];
                if (assignedId >= 0 && assignedId < declaredCount) {
                    target.set(assignedId);
                }
            }
        }
    }

    private static boolean containsRawJump(Statement statement)
    {
        return contains(statement, item -> item instanceof Statements.Jump || item instanceof Statements.LabelBinding, _ -> false);
    }

    private static boolean containsReturn(Statement statement)
    {
        return contains(statement, _ -> false, ModelValidator::isReturn);
    }

    private static boolean contains(Statement root, Predicate<Statement> statementTest, Predicate<ExpressionNode> nodeTest)
    {
        ArrayDeque<Statement> statements = new ArrayDeque<>();
        ArrayDeque<BytecodeExpression> expressions = new ArrayDeque<>();
        statements.push(root);
        while (!statements.isEmpty() || !expressions.isEmpty()) {
            while (!expressions.isEmpty()) {
                switch (expressions.pop()) {
                    case LocalValue _ -> {}
                    case SyntheticExpression synthetic -> {
                        ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                        statements.push(plan.setup());
                        expressions.push(plan.value());
                    }
                    case CoreExpression core -> {
                        if (nodeTest.test(core.node())) {
                            return true;
                        }
                        List<BytecodeExpression> children = core.children();
                        for (int index = children.size() - 1; index >= 0; index--) {
                            expressions.push(children.get(index));
                        }
                    }
                }
            }
            if (statements.isEmpty()) {
                break;
            }
            Statement statement = statements.pop();
            if (statementTest.test(statement)) {
                return true;
            }
            switch (statement) {
                case BytecodeExpression value -> expressions.push(value);
                case Statements.Expression value -> expressions.push(value.expression());
                case Statements.InitializedDeclaration value -> expressions.push(value.initializer());
                case Statements.ConstructorInvocation value -> {
                    List<BytecodeExpression> arguments = value.arguments();
                    for (int index = arguments.size() - 1; index >= 0; index--) {
                        expressions.push(arguments.get(index));
                    }
                }
                case CodeBlock block -> {
                    List<Statement> items = block.statements();
                    for (int index = items.size() - 1; index >= 0; index--) {
                        statements.push(items.get(index));
                    }
                }
                case IfStatement value -> {
                    if (!value.hasElseIf()) {
                        statements.push(value.ifFalse());
                        statements.push(value.ifTrue());
                        expressions.push(value.condition());
                    }
                    else {
                        List<IfStatement> clauses = value.clauses();
                        statements.push(clauses.getLast().ifFalse());
                        for (int index = clauses.size() - 1; index >= 0; index--) {
                            IfStatement clause = clauses.get(index);
                            statements.push(clause.ifTrue());
                            expressions.push(clause.condition());
                        }
                    }
                }
                case ForLoop value -> {
                    statements.push(value.body());
                    statements.push(value.update());
                    expressions.push(value.condition());
                    statements.push(value.initializer());
                }
                case WhileLoop value -> {
                    statements.push(value.body());
                    expressions.push(value.condition());
                }
                case DoWhileLoop value -> {
                    expressions.push(value.condition());
                    statements.push(value.body());
                }
                case SwitchStatement value -> {
                    statements.push(value.defaultCase());
                    List<SwitchStatement.Case> cases = value.cases();
                    for (int index = cases.size() - 1; index >= 0; index--) {
                        statements.push(cases.get(index).body());
                    }
                    expressions.push(value.expression());
                }
                case TryCatch value -> {
                    value.finallyBlock().ifPresent(statements::push);
                    List<TryCatch.CatchClause> catches = value.catches();
                    for (int index = catches.size() - 1; index >= 0; index--) {
                        statements.push(catches.get(index).body());
                    }
                    statements.push(value.tryBlock());
                }
                case Statements.Declaration _,
                     Statements.Comment _,
                     Statements.Jump _,
                     Statements.LabelBinding _,
                     LoopJump _ -> {}
            }
        }
        return false;
    }

    private static boolean isLiveAtStart(
            List<Statement> statements,
            List<? extends LocalValue> liveAfterStatements,
            Variable variable)
    {
        for (Statement statement : statements) {
            switch (firstAccess(statement, variable)) {
                case READ -> {
                    return true;
                }
                case WRITE -> {
                    return false;
                }
                case NONE -> {}
            }
        }
        return liveAfterStatements.stream().anyMatch(local -> same(local, variable));
    }

    private static FirstAccess firstAccess(Statement statement, Variable variable)
    {
        return switch (statement) {
            case BytecodeExpression expression -> firstAccess(expression, variable);
            case Statements.Expression expression -> firstAccess(expression.expression(), variable);
            case Statements.InitializedDeclaration declaration -> firstAccess(declaration.initializer(), variable);
            case CodeBlock block -> firstAccessStatements(block.statements(), variable);
            case IfStatement value -> firstAccess(value, variable);
            case DoWhileLoop value -> {
                FirstAccess body = firstAccess(value.body(), variable);
                yield body != FirstAccess.NONE ? body : firstAccess(value.condition(), variable);
            }
            case Statements.ConstructorInvocation value -> firstAccessExpressions(value.arguments(), variable);
            // A jump out of the statement continues at code the walk cannot see, so it counts as a read.
            case ForLoop _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _ -> ExpressionPlanner.locals(statement).stream().anyMatch(local -> same(local, variable)) || jumpsOut(statement) ? FirstAccess.READ : FirstAccess.NONE;
            case LoopJump _,
                 Statements.Jump _ -> FirstAccess.READ;
            case Statements.Comment _,
                 Statements.Declaration _,
                 Statements.LabelBinding _ -> FirstAccess.NONE;
        };
    }

    private static FirstAccess firstAccess(IfStatement value, Variable variable)
    {
        FirstAccess merged = null;
        IfStatement current = value;
        while (true) {
            FirstAccess condition = firstAccess(current.condition(), variable);
            if (condition != FirstAccess.NONE) {
                return merged == null ? condition : merge(merged, condition);
            }
            FirstAccess ifTrue = firstAccess(current.ifTrue(), variable);
            merged = merged == null ? ifTrue : merge(merged, ifTrue);
            if (merged == FirstAccess.READ) {
                return FirstAccess.READ;
            }
            if (!current.hasElseIf()) {
                return merge(merged, firstAccess(current.ifFalse(), variable));
            }
            current = current.elseIf();
        }
    }

    private static FirstAccess firstAccess(BytecodeExpression expression, Variable variable)
    {
        return switch (expression) {
            case LocalValue local -> same(local, variable) ? FirstAccess.READ : FirstAccess.NONE;
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                FirstAccess setup = firstAccess(plan.setup(), variable);
                yield setup != FirstAccess.NONE ? setup : firstAccess(plan.value(), variable);
            }
            case CoreExpression core -> switch (core.node()) {
                case ExpressionNode.SetVariable value -> {
                    FirstAccess initializer = firstAccess(value.value(), variable);
                    yield initializer != FirstAccess.NONE ? initializer : same(value.variable(), variable) ? FirstAccess.WRITE : FirstAccess.NONE;
                }
                case ExpressionNode.Increment value -> same(value.variable(), variable) ? FirstAccess.READ : FirstAccess.NONE;
                case ExpressionNode.Binary value -> {
                    FirstAccess left = firstAccess(value.left(), variable);
                    if (left != FirstAccess.NONE) {
                        yield left;
                    }
                    FirstAccess right = firstAccess(value.right(), variable);
                    if ((value.operator().equals("&&") || value.operator().equals("||")) && right == FirstAccess.WRITE) {
                        yield FirstAccess.READ;
                    }
                    yield right;
                }
                case ExpressionNode.InlineIf value -> {
                    FirstAccess condition = firstAccess(value.condition(), variable);
                    yield condition != FirstAccess.NONE ? condition : merge(
                            firstAccess(value.ifTrue(), variable),
                            firstAccess(value.ifFalse(), variable));
                }
                default -> firstAccessExpressions(core.children(), variable);
            };
        };
    }

    private static FirstAccess firstAccessStatements(List<? extends Statement> statements, Variable variable)
    {
        for (Statement statement : statements) {
            FirstAccess access = firstAccess(statement, variable);
            if (access != FirstAccess.NONE) {
                return access;
            }
        }
        return FirstAccess.NONE;
    }

    private static FirstAccess firstAccessExpressions(List<? extends BytecodeExpression> expressions, Variable variable)
    {
        for (BytecodeExpression expression : expressions) {
            FirstAccess access = firstAccess(expression, variable);
            if (access != FirstAccess.NONE) {
                return access;
            }
        }
        return FirstAccess.NONE;
    }

    private static FirstAccess merge(FirstAccess left, FirstAccess right)
    {
        return left == right ? left : FirstAccess.READ;
    }

    private enum FirstAccess
    {
        NONE,
        READ,
        WRITE,
    }
}
