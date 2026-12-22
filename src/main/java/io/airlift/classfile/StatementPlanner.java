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
import java.util.HashMap;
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
import static io.airlift.classfile.LocalAccessAnalysis.initializesOutput;
import static io.airlift.classfile.LocalAccessAnalysis.liveAtStart;
import static io.airlift.classfile.LocalAccessAnalysis.readsBeforeWrite;
import static io.airlift.classfile.LocalAccessAnalysis.writesOrExitsBeforeRead;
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
    static final int MAX_GENERATED_CALL_DEPTH = 256;
    private static final int UNCOMPUTED_HEIGHT = -1;
    private static final int UNREACHABLE_DEPTH = -2;
    private static final int MIN_FINAL_CHUNK_BUDGET_DIVISOR = 8;
    private static final int SWITCH_DISPATCH_FANOUT = 16;
    static final int TINY_BRANCH_ESTIMATE = 64;
    private static final int[] EMPTY_INTS = {};
    private static final int[] UNCOMPUTED_CALLEES = {};
    private static final BitSet EMPTY_BITSET = new BitSet(0);

    private StatementPlanner() {}

    static Result plan(ClassModel definition, CompilationPolicy policy, Set<String> expressionHelpers, boolean hiddenClass)
    {
        return plan(definition, policy, expressionHelpers, hiddenClass, Map.of());
    }

    static Result plan(
            ClassModel definition,
            CompilationPolicy policy,
            Set<String> expressionHelpers,
            boolean hiddenClass,
            Map<MethodKey, MethodPlanningOptions> methodOptions)
    {
        requireNonNull(expressionHelpers, "expressionHelpers is null");
        requireNonNull(methodOptions, "methodOptions is null");
        Planner planner = new Planner(
                definition,
                Math.max(64, policy.targetMethodCodeLimit() * METHOD_ESTIMATE_TO_CODE_BUDGET_RATIO),
                Math.max(64, policy.targetMethodCodeLimit() * REGION_ESTIMATE_TO_CODE_BUDGET_RATIO),
                Math.max(1, policy.hardMethodCodeLimit() * 9 / 10),
                policy.targetMethodCodeLimit(),
                policy.frequentInlineSize(),
                hiddenClass,
                expressionHelpers,
                methodOptions);
        List<MethodDefinition.Model> originalMethods = definition.methods();
        ArrayList<MethodDefinition.Model> methods = null;
        for (int index = 0; index < originalMethods.size(); index++) {
            MethodDefinition.Model method = originalMethods.get(index);
            MethodDefinition.Model planned = planner.method(method);
            if (different(planned, method)) {
                if (methods == null) {
                    methods = new ArrayList<>(originalMethods.size());
                    methods.addAll(originalMethods.subList(0, index));
                }
                methods.add(planned);
            }
            else if (methods != null) {
                methods.add(method);
            }
        }
        if (methods == null && planner.helpers.isEmpty()) {
            return new Result(
                    definition,
                    List.of(),
                    planner.loopCarrierMethods.isEmpty() ? Set.of() : Set.copyOf(planner.loopCarrierMethods),
                    planner.leadingOversizedMethods.isEmpty() ? Set.of() : Set.copyOf(planner.leadingOversizedMethods),
                    planner.helperOwners.isEmpty() ? Map.of() : Map.copyOf(planner.helperOwners));
        }
        if (methods == null) {
            methods = new ArrayList<>(originalMethods.size() + planner.helpers.size());
            methods.addAll(originalMethods);
        }
        methods.addAll(planner.helpers);
        return new Result(
                new ClassModel(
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
                        definition.invisibleAnnotations()),
                planner.names.isEmpty() ? List.of() : List.copyOf(planner.names),
                planner.loopCarrierMethods.isEmpty() ? Set.of() : Set.copyOf(planner.loopCarrierMethods),
                planner.leadingOversizedMethods.isEmpty() ? Set.of() : Set.copyOf(planner.leadingOversizedMethods),
                planner.helperOwners.isEmpty() ? Map.of() : Map.copyOf(planner.helperOwners));
    }

    record MethodKey(String name, MethodTypeDesc type)
    {
        static MethodKey of(MethodDefinition.Model method)
        {
            return new MethodKey(method.name(), method.methodType());
        }
    }

    record MethodPlanningOptions(boolean allowLoopCarriers, boolean inlineLeadingOversized)
    {
        static final MethodPlanningOptions DEFAULT = new MethodPlanningOptions(true, true);
    }

    record Result(
            ClassModel model,
            List<String> generatedMethods,
            Set<MethodKey> loopCarrierMethods,
            Set<MethodKey> leadingOversizedMethods,
            Map<MethodKey, MethodKey> helperOwners)
    {
        boolean usedLoopCarriers()
        {
            return !loopCarrierMethods.isEmpty();
        }

        boolean inlinedLeadingOversized()
        {
            return !leadingOversizedMethods.isEmpty();
        }
    }

    record PreparedHelper(MethodDefinition definition, IdentityHashMap<LocalValue, BytecodeExpression> replacements) {}

    record PartitionResult(List<Integer> starts, boolean exceededLimit, int desiredPartitions) {}

    record PlannedSyntheticExpression(ClassDesc type, CodeBlock setup, BytecodeExpression value, String rendering)
            implements SyntheticExpression
    {
        PlannedSyntheticExpression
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

    static final class Planner
    {
        private final ClassModel definition;
        private final ClassDesc owner;
        private final int methodBudget;
        private final int regionBudget;
        private final int continuationHardEstimateBudget;
        private final int complexSequenceBudget;
        private final int complexRegionBudget;
        private final int complexBlockEstimate;
        private final boolean hiddenClass;
        private final Set<String> expressionHelpers;
        private final Map<MethodKey, MethodPlanningOptions> methodOptions;
        private List<MethodDefinition.Model> helpers = List.of();
        private List<String> names = List.of();
        private Map<String, Integer> helperIndexByName = Map.of();
        private List<int[]> helperDirectCallees = List.of();
        // Cached longest helper call path from each helper (UNCOMPUTED_HEIGHT means stale/not yet computed).
        private List<Integer> helperHeights = List.of();
        private List<PendingHelper> pendingHelpers = List.of();
        private Set<MethodKey> loopCarrierMethods = Set.of();
        private Set<MethodKey> leadingOversizedMethods = Set.of();
        private Map<MethodKey, MethodKey> helperOwners = Map.of();
        private Optional<HelperNames> helperNames = Optional.empty();
        private Optional<BranchPlanner> branchPlanner = Optional.empty();
        private MethodKey currentMethod;
        private MethodPlanningOptions currentOptions = MethodPlanningOptions.DEFAULT;
        private int nextSwitchKey;

        private Planner(
                ClassModel definition,
                int methodBudget,
                int regionBudget,
                int continuationHardEstimateBudget,
                int targetMethodCodeLimit,
                int frequentInlineSize,
                boolean hiddenClass,
                Set<String> expressionHelpers,
                Map<MethodKey, MethodPlanningOptions> methodOptions)
        {
            this.definition = definition;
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
            this.expressionHelpers = expressionHelpers.isEmpty() ? Set.of() : Set.copyOf(expressionHelpers);
            this.methodOptions = methodOptions.isEmpty() ? Map.of() : Map.copyOf(methodOptions);
        }

        private MethodDefinition.Model method(MethodDefinition.Model method)
        {
            if (!method.hasBody() || method.isConstructor() || method.isClassInitializer() || expressionHelpers.contains(method.name())) {
                return method;
            }
            BodyAnalysis analysis = analyze(method.body());
            if (!analysis.needsPlanning(methodBudget)) {
                return method;
            }
            currentMethod = MethodKey.of(method);
            currentOptions = methodOptions.isEmpty()
                    ? MethodPlanningOptions.DEFAULT
                    : methodOptions.getOrDefault(currentMethod, MethodPlanningOptions.DEFAULT);
            MethodDefinition.Model planned = planMethod(method, analysis, methodBudget, 0, MAX_GENERATED_CALL_DEPTH);
            if (planned.hasBody() && !pendingHelpers.isEmpty()) {
                drainPendingHelpers(planned.body());
            }
            return planned;
        }

        // Plans queued helpers in topological order (callers before callees) using exact call-graph depth from root.
        private void drainPendingHelpers(Statement root)
        {
            if (pendingHelpers.isEmpty()) {
                return;
            }
            int[] rootCallees = directHelperCallees(root);
            while (!pendingHelpers.isEmpty()) {
                int pickIndex = selectTopmostPendingHelper();
                PendingHelper pending = pendingHelpers.remove(pickIndex);
                int helperIndex = pending.helperIndex();
                int depthFromRoot = maxDepthFromRoot(rootCallees, helperIndex);
                if (depthFromRoot == UNREACHABLE_DEPTH) {
                    continue;
                }
                MethodDefinition.Model plannedHelper = planMethod(
                        helpers.get(helperIndex),
                        regionBudget,
                        depthFromRoot,
                        pending.softDepthBudget());
                helpers.set(helperIndex, plannedHelper);
                helperDirectCallees.set(helperIndex, UNCOMPUTED_CALLEES);
                Collections.fill(helperHeights, UNCOMPUTED_HEIGHT);
            }
        }

        // Selects the first pending helper not reachable from any other pending helper.
        private int selectTopmostPendingHelper()
        {
            if (pendingHelpers.size() <= 1) {
                return 0;
            }
            HashSet<Integer> reachableFromPending = new HashSet<>();
            ArrayDeque<Integer> stack = new ArrayDeque<>();
            for (PendingHelper pending : pendingHelpers) {
                for (int callee : helperCallees(pending.helperIndex())) {
                    if (reachableFromPending.add(callee)) {
                        stack.push(callee);
                    }
                }
            }
            while (!stack.isEmpty()) {
                int current = stack.pop();
                for (int callee : helperCallees(current)) {
                    if (reachableFromPending.add(callee)) {
                        stack.push(callee);
                    }
                }
            }
            for (int index = 0; index < pendingHelpers.size(); index++) {
                if (!reachableFromPending.contains(pendingHelpers.get(index).helperIndex())) {
                    return index;
                }
            }
            return 0;
        }

        int regionBudget()
        {
            return regionBudget;
        }

        int continuationHardEstimateBudget()
        {
            return continuationHardEstimateBudget;
        }

        boolean hiddenClass()
        {
            return hiddenClass;
        }

        boolean allowLoopCarriers()
        {
            return currentOptions.allowLoopCarriers();
        }

        void markUsedLoopCarriers()
        {
            if (loopCarrierMethods.isEmpty()) {
                loopCarrierMethods = new HashSet<>();
            }
            loopCarrierMethods.add(currentMethod);
        }

        private void markUsedLeadingOversized()
        {
            if (leadingOversizedMethods.isEmpty()) {
                leadingOversizedMethods = new HashSet<>();
            }
            leadingOversizedMethods.add(currentMethod);
        }

        private BranchPlanner branchPlanner()
        {
            if (branchPlanner.isEmpty()) {
                branchPlanner = Optional.of(new BranchPlanner(this));
            }
            return branchPlanner.orElseThrow();
        }

        int helperCount()
        {
            return helpers.size();
        }

        CodeBlock helperBody(int helperIndex)
        {
            return helpers.get(helperIndex).body();
        }

        void queuePendingHelper(int helperIndex, int softDepthBudget)
        {
            if (pendingHelpers.isEmpty()) {
                pendingHelpers = new ArrayList<>();
            }
            pendingHelpers.add(new PendingHelper(helperIndex, softDepthBudget));
        }

        // Counts pending helpers reachable from root through the generated helper call graph.
        int downstreamPendingCount(Statement root)
        {
            if (pendingHelpers.isEmpty()) {
                return 0;
            }
            HashSet<Integer> pendingIds = new HashSet<>(pendingHelpers.size() * 2);
            for (PendingHelper pending : pendingHelpers) {
                pendingIds.add(pending.helperIndex());
            }
            HashSet<Integer> visited = new HashSet<>();
            ArrayDeque<Integer> stack = new ArrayDeque<>();
            for (int callee : directHelperCallees(root)) {
                if (visited.add(callee)) {
                    stack.push(callee);
                }
            }
            int count = 0;
            while (!stack.isEmpty()) {
                int current = stack.pop();
                if (pendingIds.contains(current)) {
                    count++;
                }
                for (int callee : helperCallees(current)) {
                    if (visited.add(callee)) {
                        stack.push(callee);
                    }
                }
            }
            return count;
        }

        // Registers a newly generated helper; direct helper callees are resolved lazily on demand.
        int registerHelper(String name, MethodDefinition.Model helper)
        {
            if (helpers.isEmpty()) {
                helpers = new ArrayList<>();
                names = new ArrayList<>();
                helperIndexByName = new HashMap<>();
                helperDirectCallees = new ArrayList<>();
                helperHeights = new ArrayList<>();
                helperOwners = new HashMap<>();
            }
            int index = helpers.size();
            helpers.add(helper);
            names.add(name);
            helperIndexByName.put(name, index);
            helperOwners.put(MethodKey.of(helper), currentMethod);
            helperDirectCallees.add(UNCOMPUTED_CALLEES);
            helperHeights.add(UNCOMPUTED_HEIGHT);
            return index;
        }

        private int[] helperCallees(int helperIndex)
        {
            int[] callees = helperDirectCallees.get(helperIndex);
            if (same(callees, UNCOMPUTED_CALLEES)) {
                callees = directHelperCallees(helpers.get(helperIndex).body());
                helperDirectCallees.set(helperIndex, callees);
            }
            return callees;
        }

        // Returns the longest statement-helper call chain reachable from root (0 if root invokes no helpers).
        int maxGeneratedCallDepth(Statement root)
        {
            if (helperIndexByName.isEmpty()) {
                return 0;
            }
            int maxDepth = 0;
            for (int calleeIndex : directHelperCallees(root)) {
                maxDepth = Math.max(maxDepth, 1 + helperHeight(calleeIndex));
            }
            return maxDepth;
        }

        // Returns the longest statement-helper call chain reachable from any statement in statements.
        private int maxGeneratedCallDepth(List<? extends Statement> statements)
        {
            if (helperIndexByName.isEmpty()) {
                return 0;
            }
            int maxDepth = 0;
            for (Statement statement : statements) {
                maxDepth = Math.max(maxDepth, maxGeneratedCallDepth(statement));
            }
            return maxDepth;
        }

        // Returns the longest path length from rootCallees to targetIndex, or UNREACHABLE_DEPTH if unreachable.
        private int maxDepthFromRoot(int[] rootCallees, int targetIndex)
        {
            // Entries hold UNCOMPUTED_HEIGHT before traversal, UNREACHABLE_DEPTH when no path reaches targetIndex, or >= 0.
            int[] distance = new int[helpers.size()];
            Arrays.fill(distance, UNCOMPUTED_HEIGHT);
            distance[targetIndex] = 0;
            int maxDepth = UNREACHABLE_DEPTH;
            for (int calleeIndex : rootCallees) {
                int dist = distanceToTarget(calleeIndex, distance);
                if (dist >= 0) {
                    maxDepth = Math.max(maxDepth, 1 + dist);
                }
            }
            return maxDepth;
        }

        // Computes the longest path from rootIndex to the target pre-seeded at 0 in distance.
        private int distanceToTarget(int rootIndex, int[] distance)
        {
            if (distance[rootIndex] != UNCOMPUTED_HEIGHT) {
                return distance[rootIndex];
            }
            ArrayDeque<Integer> stack = new ArrayDeque<>();
            ArrayDeque<Boolean> expanded = new ArrayDeque<>();
            stack.push(rootIndex);
            expanded.push(false);
            while (!stack.isEmpty()) {
                int index = stack.pop();
                boolean ready = expanded.pop();
                if (distance[index] != UNCOMPUTED_HEIGHT) {
                    continue;
                }
                int[] callees = helperCallees(index);
                if (!ready) {
                    stack.push(index);
                    expanded.push(true);
                    for (int callee : callees) {
                        if (distance[callee] == UNCOMPUTED_HEIGHT) {
                            stack.push(callee);
                            expanded.push(false);
                        }
                    }
                }
                else {
                    int best = UNREACHABLE_DEPTH;
                    for (int callee : callees) {
                        int child = distance[callee];
                        if (child >= 0) {
                            best = Math.max(best, 1 + child);
                        }
                    }
                    distance[index] = best;
                }
            }
            return distance[rootIndex];
        }

        // Computes and caches the longest call chain beneath helper rootIndex (0 for a leaf helper).
        private int helperHeight(int rootIndex)
        {
            int cached = helperHeights.get(rootIndex);
            if (cached != UNCOMPUTED_HEIGHT) {
                return cached;
            }
            ArrayDeque<Integer> stack = new ArrayDeque<>();
            ArrayDeque<Boolean> expanded = new ArrayDeque<>();
            stack.push(rootIndex);
            expanded.push(false);
            while (!stack.isEmpty()) {
                int index = stack.pop();
                boolean ready = expanded.pop();
                if (helperHeights.get(index) != UNCOMPUTED_HEIGHT) {
                    continue;
                }
                int[] callees = helperCallees(index);
                if (!ready) {
                    stack.push(index);
                    expanded.push(true);
                    for (int callee : callees) {
                        if (helperHeights.get(callee) == UNCOMPUTED_HEIGHT) {
                            stack.push(callee);
                            expanded.push(false);
                        }
                    }
                }
                else {
                    int height = 0;
                    for (int callee : callees) {
                        height = Math.max(height, 1 + helperHeights.get(callee));
                    }
                    helperHeights.set(index, height);
                }
            }
            return helperHeights.get(rootIndex);
        }

        // Collects distinct indices of generated statement helpers directly invoked by root.
        private int[] directHelperCallees(Statement root)
        {
            if (helperIndexByName.isEmpty()) {
                return EMPTY_INTS;
            }
            LinkedHashSet<Integer> callees = new LinkedHashSet<>();
            contains(root, _ -> false, node -> {
                if (node instanceof ExpressionNode.Invoke invoke && invoke.owner().equals(owner)) {
                    Integer calleeIndex = helperIndexByName.get(invoke.name());
                    if (calleeIndex != null) {
                        callees.add(calleeIndex);
                    }
                }
                return false;
            });
            return callees.isEmpty() ? EMPTY_INTS : callees.stream().mapToInt(Integer::intValue).toArray();
        }

        private MethodDefinition.Model planMethod(MethodDefinition.Model method, int triggerBudget, int continuationDepth, int softDepthBudget)
        {
            if (!method.hasBody() || method.isConstructor() || method.isClassInitializer() || expressionHelpers.contains(method.name())) {
                return method;
            }
            if (continuationDepth >= MAX_GENERATED_CALL_DEPTH) {
                return method;
            }
            BodyAnalysis analysis = analyze(method.body());
            if (!analysis.needsPlanning(triggerBudget)) {
                return method;
            }
            return planMethod(method, analysis, triggerBudget, continuationDepth, softDepthBudget);
        }

        private MethodDefinition.Model planMethod(
                MethodDefinition.Model method,
                BodyAnalysis analysis,
                int triggerBudget,
                int continuationDepth,
                int softDepthBudget)
        {
            if (softDepthBudget <= 0 && analysis.estimate() <= continuationHardEstimateBudget) {
                return method;
            }
            if (analysis.hasSynthetic()) {
                CodeBlock planned = planSyntheticSetups(method, method.body(), continuationDepth);
                if (different(planned, method.body())) {
                    method = copy(method, planned);
                    analysis = analyze(planned);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            if (analysis.estimate() > triggerBudget) {
                CodeBlock switchBody = extractSwitchRanges(method, method.body(), continuationDepth);
                if (different(switchBody, method.body())) {
                    method = copy(method, switchBody);
                    analysis = analyze(switchBody);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            boolean allowBranchSplitting = !writesReceiver(method);
            if (allowBranchSplitting && analysis.largestBranch() > regionBudget) {
                CodeBlock flattened = flattenOversizedBranchBlocks(method.body(), regionBudget);
                if (different(flattened, method.body())) {
                    method = copy(method, flattened);
                    analysis = analyze(flattened);
                }
            }
            boolean ordinaryPlanning = analysis.estimate() > triggerBudget;
            if (ordinaryPlanning && analysis.initializers() >= 2 && method.body().labels().isEmpty()) {
                CodeBlock scoped = scopeTemporaries(method.body(), regionBudget);
                if (different(scoped, method.body())) {
                    method = copy(method, scoped);
                }
            }
            CodeBlock body = extract(method, List.of(), !ordinaryPlanning, continuationDepth);
            if (different(body, method.body())) {
                method = copy(method, body);
                analysis = analyze(body);
                if (!analysis.needsPlanning(triggerBudget)) {
                    return method;
                }
                ordinaryPlanning = analysis.estimate() > triggerBudget;
            }
            if (ordinaryPlanning && analysis.estimate() > triggerBudget) {
                CodeBlock tailed = extractTailContinuations(method, method.body(), continuationDepth);
                if (different(tailed, method.body())) {
                    method = copy(method, tailed);
                    analysis = analyze(tailed);
                    if (!analysis.needsPlanning(triggerBudget)) {
                        return method;
                    }
                }
            }
            if (allowBranchSplitting && analysis.largestBranch() > regionBudget) {
                CodeBlock branches = branchPlanner().extractBranches(method, method.body(), Math.min(triggerBudget, regionBudget), continuationDepth, softDepthBudget);
                if (different(branches, method.body())) {
                    return copy(method, branches);
                }
            }
            return method;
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
                if (statement instanceof CodeBlock || statement instanceof IfStatement ||
                        statement instanceof ForLoop || statement instanceof WhileLoop || statement instanceof DoWhileLoop) {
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
        private static CodeBlock scopeTemporaries(CodeBlock body, int regionBudget)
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
                        (statements.get(end + 1) instanceof Statements.Expression ||
                                (statements.get(end + 1) instanceof IfStatement && ExpressionPlanner.estimate(statements.get(end + 1)) <= regionBudget)) &&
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

        // Flattens top-level nested CodeBlocks (without labels or raw jumps) that wrap an oversized
        // branch statement (IfStatement or loop containing one) into the enclosing body scope so
        // extractTailContinuations and BranchPlanner can split them directly.
        private static CodeBlock flattenOversizedBranchBlocks(CodeBlock body, int branchBudget)
        {
            if (containsRawJump(body)) {
                return body;
            }
            List<Statement> flattened = flattenBlockStatements(body.statements(), body.scope(), branchBudget);
            return flattened == null ? body : body.withStatements(flattened);
        }

        private static List<Statement> flattenBlockStatements(List<Statement> statements, Object targetScope, int branchBudget)
        {
            ArrayList<Statement> result = null;
            for (int index = 0; index < statements.size(); index++) {
                Statement statement = statements.get(index);
                if (statement instanceof CodeBlock nested &&
                        nested.labels().isEmpty() &&
                        ExpressionPlanner.estimate(nested) > branchBudget &&
                        hasOversizedBranchStatement(nested, branchBudget)) {
                    if (result == null) {
                        result = new ArrayList<>(statements.size() + nested.statements().size());
                        result.addAll(statements.subList(0, index));
                    }
                    List<Statement> innerFlattened = flattenBlockStatements(nested.statements(), targetScope, branchBudget);
                    CodeBlock toRebind = innerFlattened == null ? nested : nested.withStatements(innerFlattened);
                    result.addAll(rebindBlockDeclarations(toRebind, targetScope));
                    continue;
                }
                if (result != null) {
                    result.add(statement);
                }
            }
            return result;
        }

        private static List<Statement> rebindBlockDeclarations(CodeBlock block, Object targetScope)
        {
            IdentityHashMap<LocalValue, BytecodeExpression> rebindings = new IdentityHashMap<>();
            for (Statement statement : block.statements()) {
                Variable declared = switch (statement) {
                    case Statements.Declaration declaration -> declaration.variable();
                    case Statements.InitializedDeclaration declaration -> declaration.variable();
                    case BytecodeExpression _,
                         Statements.Expression _,
                         Statements.ConstructorInvocation _,
                         Statements.Comment _,
                         Statements.Jump _,
                         Statements.LabelBinding _,
                         CodeBlock _,
                         IfStatement _,
                         ForLoop _,
                         WhileLoop _,
                         DoWhileLoop _,
                         LoopJump _,
                         SwitchStatement _,
                         TryCatch _ -> null;
                };
                if (declared != null && different(declared.owner(), targetScope)) {
                    rebindings.put(declared, new Variable(declared.name(), declared.type(), targetScope));
                }
            }
            if (rebindings.isEmpty()) {
                return block.statements();
            }
            CodeBlock rewritten = ExpressionPlanner.rewrite(block, local -> rebindings.getOrDefault(local, local));
            ArrayList<Statement> rebound = new ArrayList<>(rewritten.statements().size());
            for (Statement statement : rewritten.statements()) {
                switch (statement) {
                    case Statements.Declaration declaration -> {
                        Variable replacement = (Variable) rebindings.get(declaration.variable());
                        rebound.add(replacement == null ? declaration : new Statements.Declaration(replacement));
                    }
                    case Statements.InitializedDeclaration declaration -> {
                        Variable replacement = (Variable) rebindings.get(declaration.variable());
                        rebound.add(replacement == null ? declaration : new Statements.InitializedDeclaration(replacement, declaration.initializer()));
                    }
                    case BytecodeExpression _,
                         Statements.Expression _,
                         Statements.ConstructorInvocation _,
                         Statements.Comment _,
                         Statements.Jump _,
                         Statements.LabelBinding _,
                         CodeBlock _,
                         IfStatement _,
                         ForLoop _,
                         WhileLoop _,
                         DoWhileLoop _,
                         LoopJump _,
                         SwitchStatement _,
                         TryCatch _ -> rebound.add(statement);
                }
            }
            return rebound;
        }

        private boolean isComplexScopedBlockSequence(int count, int estimate, int invocations)
        {
            return count >= 2 &&
                    estimate > complexSequenceBudget &&
                    (long) estimate > (long) complexBlockEstimate * count &&
                    invocations >= count * MIN_COMPLEX_INVOCATIONS_PER_BLOCK;
        }

        private CodeBlock planSyntheticSetups(MethodDefinition.Model method, CodeBlock block, int continuationDepth)
        {
            boolean changed = false;
            ArrayList<Statement> statements = new ArrayList<>(block.statements().size());
            for (Statement statement : block.statements()) {
                Statement rewritten = planSyntheticSetups(method, statement, continuationDepth);
                statements.add(rewritten);
                changed |= different(rewritten, statement);
            }
            return changed ? block.withStatements(statements) : block;
        }

        private Statement planSyntheticSetups(MethodDefinition.Model method, Statement statement, int continuationDepth)
        {
            return switch (statement) {
                case BytecodeExpression expression -> planSyntheticSetups(method, expression, continuationDepth);
                case Statements.Expression expression -> {
                    BytecodeExpression rewritten = planSyntheticSetups(method, expression.expression(), continuationDepth);
                    yield same(rewritten, expression.expression()) ? expression : new Statements.Expression(rewritten);
                }
                case Statements.InitializedDeclaration declaration -> {
                    BytecodeExpression initializer = planSyntheticSetups(method, declaration.initializer(), continuationDepth);
                    yield same(initializer, declaration.initializer()) ? declaration : new Statements.InitializedDeclaration(declaration.variable(), initializer);
                }
                case CodeBlock nested -> planSyntheticSetups(method, nested, continuationDepth);
                case DoWhileLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.condition(), continuationDepth),
                        planSyntheticSetups(method, loop.body(), continuationDepth));
                case ForLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.initializer(), continuationDepth),
                        planSyntheticSetups(method, loop.condition(), continuationDepth),
                        planSyntheticSetups(method, loop.update(), continuationDepth),
                        planSyntheticSetups(method, loop.body(), continuationDepth));
                case IfStatement ifStatement -> IfStatement.rewriteChain(
                        ifStatement,
                        condition -> planSyntheticSetups(method, condition, continuationDepth),
                        nested -> planSyntheticSetups(method, nested, continuationDepth));
                case SwitchStatement switchStatement -> switchStatement.rewrite(
                        planSyntheticSetups(method, switchStatement.expression(), continuationDepth),
                        switchStatement.cases().stream()
                                .map(caseValue -> new SwitchStatement.Case(caseValue.key(), planSyntheticSetups(method, caseValue.body(), continuationDepth)))
                                .toList(),
                        planSyntheticSetups(method, switchStatement.defaultCase(), continuationDepth));
                case TryCatch tryCatch -> tryCatch.rewrite(
                        planSyntheticSetups(method, tryCatch.tryBlock(), continuationDepth),
                        tryCatch.catches().stream()
                                .map(catchClause -> new TryCatch.CatchClause(
                                        catchClause.exceptionType(),
                                        catchClause.variable(),
                                        planSyntheticSetups(method, catchClause.body(), continuationDepth)))
                                .toList(),
                        tryCatch.finallyBlock().map(finallyBlock -> planSyntheticSetups(method, finallyBlock, continuationDepth)));
                case WhileLoop loop -> loop.rewrite(
                        planSyntheticSetups(method, loop.condition(), continuationDepth),
                        planSyntheticSetups(method, loop.body(), continuationDepth));
                case Statements.ConstructorInvocation invocation -> {
                    List<BytecodeExpression> arguments = invocation.arguments().stream()
                            .map(argument -> planSyntheticSetups(method, argument, continuationDepth))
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

        private BytecodeExpression planSyntheticSetups(MethodDefinition.Model method, BytecodeExpression expression, int continuationDepth)
        {
            return switch (expression) {
                case LocalValue _ -> expression;
                case SyntheticExpression synthetic -> {
                    ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                    CodeBlock setup = planSyntheticSetups(method, plan.setup(), continuationDepth);
                    BytecodeExpression value = planSyntheticSetups(method, plan.value(), continuationDepth);
                    if (ExpressionPlanner.estimate(setup) > methodBudget) {
                        setup = extract(copy(method, setup), ExpressionPlanner.locals(value), false, continuationDepth);
                    }
                    if (same(setup, plan.setup()) && same(value, plan.value())) {
                        yield synthetic;
                    }
                    yield new PlannedSyntheticExpression(synthetic.type(), setup, value, synthetic.toString());
                }
                case CoreExpression core -> {
                    ExpressionNode node = ExpressionPlanner.rewriteChildren(
                            core.node(),
                            child -> planSyntheticSetups(method, child, continuationDepth));
                    yield node.equals(core.node()) ? core : new CoreExpression(node);
                }
            };
        }

        private CodeBlock extract(MethodDefinition.Model method, List<? extends LocalValue> liveAfterBody, boolean scopedBlocksOnly, int continuationDepth)
        {
            if (continuationDepth >= MAX_GENERATED_CALL_DEPTH) {
                return method.body();
            }
            List<Statement> source = method.body().statements();
            Optional<ContinuationExtraction> trailingContinuation = scopedBlocksOnly ? Optional.empty() : extractTrailingContinuation(method, source, continuationDepth);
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
                        Optional<Statement> continuation = extractConditions(method, source.subList(index, end), returnValue, continuationDepth);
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
                            Optional<Statement> invocation = extractBlocks(method, region, source.subList(last.sourceEnd(), source.size()), liveAfterBody, continuationDepth);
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
                Optional<Statement> invocation = extractRegion(method, source, index, region, writes.stream().findFirst(), continuationDepth);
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

        private Optional<ContinuationExtraction> extractTrailingContinuation(MethodDefinition.Model method, List<Statement> source, int continuationDepth)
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

            int remainingContinuationDepth = MAX_GENERATED_CALL_DEPTH - continuationDepth - maxGeneratedCallDepth(blocks);
            if (remainingContinuationDepth <= 0) {
                return Optional.empty();
            }
            int[] blockEstimates = blocks.stream().mapToInt(ExpressionPlanner::estimate).toArray();
            PartitionResult partition = partitionWithCoarsening(blockEstimates, remainingContinuationDepth);
            if (partition.exceededLimit()) {
                // Inferred blocks share the method scope. Let the tail planner
                // handle them if grouping the pairs would make the chain too deep.
                if (continuationDepth > 0 || remainingContinuationDepth < MAX_GENERATED_CALL_DEPTH ||
                        blocks.stream().anyMatch(block -> same(block.scope(), method.body().scope()))) {
                    return Optional.empty();
                }
                throw continuationDepthException(method, partition.desiredPartitions());
            }
            List<Integer> regionStarts = partition.starts();
            if (regionStarts.size() < 2) {
                return Optional.empty();
            }

            Continuation next = null;
            for (int index = regionStarts.size() - 1; index >= 0; index--) {
                int regionStart = regionStarts.get(index);
                int regionEnd = index + 1 < regionStarts.size() ? regionStarts.get(index + 1) : blocks.size();
                List<CodeBlock> region = blocks.subList(regionStart, regionEnd);
                String methodName = helperName(method, "continuation");
                PreparedHelper prepared = prepareHelper(
                        methodName,
                        method.returnType(),
                        locals,
                        receiver,
                        "trailing continuation extracted from " + method.name());
                MethodDefinition helper = prepared.definition();
                IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();

                LinkedHashSet<Variable> regionWrites = new LinkedHashSet<>();
                region.forEach(block -> collectWrittenVariables(block, regionWrites));
                LinkedHashSet<Variable> regionScratch = new LinkedHashSet<>(regionWrites);
                regionScratch.retainAll(scratch);
                regionWrites.retainAll(writes);
                declareHelperLocals(helper, replacements, regionScratch, regionWrites);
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
                registerHelper(methodName, helper.build());
                next = new Continuation(methodName, helper.methodType());
            }

            Continuation first = requireNonNull(next, "next is null");
            BytecodeExpression call = invokeHelper(first.name(), first.methodType(), locals, receiver);
            return Optional.of(new ContinuationExtraction(start, new Statements.Expression(call.ret())));
        }

        // Greedily groups consecutive items into budget-sized partitions, coarsening up to
        // continuationHardEstimateBudget when the initial count exceeds maxPartitions.
        PartitionResult partitionWithCoarsening(int[] itemEstimates, int maxPartitions)
        {
            List<Integer> starts = partitionItemEstimates(itemEstimates, regionBudget);
            if (starts.size() <= maxPartitions) {
                return new PartitionResult(starts, false, starts.size());
            }
            List<Integer> coarsest = partitionItemEstimates(itemEstimates, continuationHardEstimateBudget);
            if (regionBudget >= continuationHardEstimateBudget ||
                    coarsest.size() > maxPartitions ||
                    hasOversizedPartition(itemEstimates, coarsest, continuationHardEstimateBudget)) {
                return new PartitionResult(starts, true, starts.size());
            }

            int low = regionBudget + 1;
            int high = continuationHardEstimateBudget;
            while (low < high) {
                int budget = low + (high - low) / 2;
                if (partitionItemEstimates(itemEstimates, budget).size() <= maxPartitions) {
                    high = budget;
                }
                else {
                    low = budget + 1;
                }
            }
            return new PartitionResult(partitionItemEstimates(itemEstimates, low), false, starts.size());
        }

        private static List<Integer> partitionItemEstimates(int[] itemEstimates, int budget)
        {
            ArrayList<Integer> starts = new ArrayList<>();
            int itemCount = itemEstimates.length;
            int index = 0;
            while (index < itemCount) {
                starts.add(index);
                long estimated = 0;
                int end = index;
                while (end < itemCount) {
                    int candidate = itemEstimates[end];
                    if (end > index && estimated + candidate > budget) {
                        break;
                    }
                    estimated += candidate;
                    end++;
                }
                index = end;
            }
            return starts;
        }

        private static boolean hasOversizedPartition(int[] itemEstimates, List<Integer> starts, int maxBudget)
        {
            for (int index = 0; index < starts.size(); index++) {
                int start = starts.get(index);
                int end = index + 1 < starts.size() ? starts.get(index + 1) : itemEstimates.length;
                long total = 0;
                for (int item = start; item < end; item++) {
                    total += itemEstimates[item];
                }
                if (total > maxBudget) {
                    return true;
                }
            }
            return false;
        }

        // Cuts the top-level body between statements, so no structured statement spans a cut. A chunk
        // that cannot return and leaves at most one value for later code becomes a plain call (a
        // segment). Any other chunk becomes a tail helper that also runs everything after it and
        // returns the method's result, so loops, switches, try/catch, early returns and any writes
        // can move. Nesting therefore grows only with the chunks that need the tail form.
        private CodeBlock extractTailContinuations(MethodDefinition.Model method, CodeBlock body, int continuationDepth)
        {
            int remainingContinuationDepth = MAX_GENERATED_CALL_DEPTH - continuationDepth - maxGeneratedCallDepth(body);
            List<Statement> statements = body.statements();
            if (remainingContinuationDepth <= 0 || statements.isEmpty() || (hiddenClass && referencesOwner(method.returnType()))) {
                return body;
            }
            Predicate<List<Statement>> keepTrailingTail = tailSlice -> !isInlineableTail(tailSlice) ||
                    (!isCallThenReturn(tailSlice) && maxGeneratedCallDepth(tailSlice) > 0);
            Optional<TailBodyAnalysis> analyzed = TailBodyAnalysis.analyze(method, statements, hiddenClass, regionBudget, keepTrailingTail);
            if (analyzed.isEmpty()) {
                return body;
            }
            TailBodyAnalysis analysis = analyzed.orElseThrow();
            List<Integer> cuts = analysis.cuts;
            // Only tail helpers nest, so only they count against the depth bound. Plan the frame
            // sequence once before emitting any helpers so deep chains abort without allocating them.
            // shortcut: gives up instead of coarsening deep chains; coarsen like extractTrailingContinuation if workloads hit it
            Optional<List<PlannedFrame>> planned = planTailFrames(method, statements, analysis, cuts, remainingContinuationDepth, continuationDepth > 0);
            if (planned.isEmpty() || !hasPlannedHelpers(planned.orElseThrow())) {
                return body;
            }
            return body.withStatements(emitTailFrames(method, body, analysis, cuts, planned.orElseThrow()));
        }

        private Optional<List<PlannedFrame>> planTailFrames(
                MethodDefinition.Model method,
                List<Statement> statements,
                TailBodyAnalysis analysis,
                List<Integer> cuts,
                int remainingContinuationDepth,
                boolean generatedHelper)
        {
            int count = analysis.statementCount();
            int minFinalChunkBudget = regionBudget / MIN_FINAL_CHUNK_BUDGET_DIVISOR;
            int preambleEnd = generatedHelper ? localCopyPreambleEnd(statements) : 0;
            BitSet seenLocals = new BitSet(analysis.outerLocals.length);
            BitSet entryLocals = new BitSet(analysis.trackedVariableCount);
            BitSet seenWrites = new BitSet(analysis.trackedVariableCount);

            ArrayList<PlannedFrame> frames = new ArrayList<>();
            int first = 0;
            boolean freshCaller = false;
            boolean usedLeadingInline = false;
            long emittedEstimate = analysis.rangeEstimate(0, cuts.getFirst());
            boolean inlinedOversizedIf = isTrailingOversizedIf(statements, analysis, 0, cuts.getFirst());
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
                    Optional<SegmentPlan> foundSegment = !inlinedOversizedIf && frames.size() < remainingContinuationDepth
                            ? planSegment(method, analysis, start, end, assignedNow, seenLocals, entryLocals, seenWrites)
                            : Optional.empty();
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
                    // Keep a generated helper's own state-copy preamble and first body chunk inline
                    // in Frame 0 so re-planned helpers never cut their preamble into an identical
                    // tail helper. In authored methods, keep a leading oversized branch host inline
                    // behind a short prefix when inlineLeadingOversized is enabled, and keep a tiny
                    // final suffix inline when no oversized if precedes it.
                    if (generatedHelper && frames.isEmpty() && start <= preambleEnd) {
                        steps.add(new PlannedInline(start, end));
                        emittedEstimate += analysis.rangeEstimate(start, end);
                        analysis.addRangeAssigned(assignedNow, start, end);
                        inlinedOversizedIf |= isTrailingOversizedIf(statements, analysis, start, end);
                        continue;
                    }
                    if (foundSegment.isEmpty()) {
                        boolean inlineLeading = !generatedHelper &&
                                currentOptions.inlineLeadingOversized() &&
                                frames.isEmpty() &&
                                emittedEstimate <= regionBudget &&
                                isOversizedBranchHost(statements.get(start), analysis.rangeEstimate(start, start + 1));
                        boolean inlineSmallFinal = index == cuts.size() - 1 &&
                                !inlinedOversizedIf &&
                                analysis.rangeEstimate(start, end) <= minFinalChunkBudget;
                        if (inlineLeading || inlineSmallFinal) {
                            if (inlineLeading) {
                                usedLeadingInline = true;
                            }
                            steps.add(new PlannedInline(start, end));
                            emittedEstimate += analysis.rangeEstimate(start, end);
                            analysis.addRangeAssigned(assignedNow, start, end);
                            inlinedOversizedIf |= isTrailingOversizedIf(statements, analysis, start, end);
                            continue;
                        }
                    }
                    Optional<BitSet> carried = planTailCarried(analysis, start, assignedNow);
                    if (carried.isEmpty()) {
                        steps.add(new PlannedInline(start, end));
                        emittedEstimate += analysis.rangeEstimate(start, end);
                        analysis.addRangeAssigned(assignedNow, start, end);
                        inlinedOversizedIf |= isTrailingOversizedIf(statements, analysis, start, end);
                        continue;
                    }
                    // Stop as soon as the chain is too deep.
                    if (frames.size() >= remainingContinuationDepth) {
                        return Optional.empty();
                    }
                    tailStart = start;
                    assignedNow = carried.orElseThrow();
                    if (foundSegment.isPresent()) {
                        // The caller is full: continue with only calls in a fresh caller.
                        first = index;
                        freshCaller = true;
                        emittedEstimate = 0;
                        inlinedOversizedIf = false;
                    }
                    else {
                        first = index + 1;
                        freshCaller = false;
                        emittedEstimate = analysis.rangeEstimate(start, end);
                        analysis.addRangeAssigned(assignedNow, start, end);
                        pendingInline = Optional.of(new PlannedInline(start, end));
                        inlinedOversizedIf = isTrailingOversizedIf(statements, analysis, start, end);
                    }
                    break;
                }

                frames.add(new PlannedFrame(steps, tailStart));
                if (tailStart < 0) {
                    if (usedLeadingInline) {
                        markUsedLeadingOversized();
                    }
                    return Optional.of(frames);
                }
            }
        }

        private static int localCopyPreambleEnd(List<Statement> statements)
        {
            int index = 0;
            while (index < statements.size()) {
                Statement statement = statements.get(index);
                if (statement instanceof Statements.Comment ||
                        statement instanceof Statements.Declaration ||
                        (statement instanceof Statements.InitializedDeclaration declaration &&
                                declaration.initializer() instanceof LocalValue)) {
                    index++;
                    continue;
                }
                break;
            }
            return index;
        }

        private boolean isOversizedBranchHost(Statement statement, long estimate)
        {
            if (estimate <= regionBudget) {
                return false;
            }
            return switch (statement) {
                case IfStatement _ -> true;
                case ForLoop loop -> hasOversizedBranchStatement(loop.body(), regionBudget);
                case WhileLoop loop -> hasOversizedBranchStatement(loop.body(), regionBudget);
                case DoWhileLoop loop -> hasOversizedBranchStatement(loop.body(), regionBudget);
                case CodeBlock _,
                     BytecodeExpression _,
                     Statements.Expression _,
                     Statements.Declaration _,
                     Statements.InitializedDeclaration _,
                     Statements.ConstructorInvocation _,
                     Statements.Comment _,
                     Statements.Jump _,
                     Statements.LabelBinding _,
                     LoopJump _,
                     SwitchStatement _,
                     TryCatch _ -> false;
            };
        }

        private boolean isTrailingOversizedIf(List<Statement> statements, TailBodyAnalysis analysis, int start, int end)
        {
            return end > start &&
                    statements.get(end - 1) instanceof IfStatement &&
                    analysis.rangeEstimate(end - 1, end) > regionBudget;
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
                        case PlannedSegment segment -> emitted.addAll(emitSegment(method, body, segment.start(), segment.end(), segment.plan(), analysis.mayContainOversizedBranch));
                        case PlannedInline inline -> emitted.addAll(statements.subList(inline.start(), inline.end()));
                    }
                }
            }

            // Backward pass defines inner tail helpers before outer ones, so every call targets an earlier helper.
            for (int frameIndex = frameCount - 1; frameIndex >= 1; frameIndex--) {
                ChunkEntry entry = tailEntries[frameIndex - 1];
                Continuation target = defineChunkHelper(method, "tail", method.returnType(), entry, body.withStatements(frameStatements.get(frameIndex)), analysis.mayContainOversizedBranch);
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
        private CodeBlock extractSwitchRanges(MethodDefinition.Model method, CodeBlock body, int continuationDepth)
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
                    int maxDepth = MAX_GENERATED_CALL_DEPTH - continuationDepth - maxGeneratedCallDepth(value);
                    Optional<List<Statement>> replacement = splitSwitch(method, body, result, value, maxDepth);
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
        private Optional<List<Statement>> splitSwitch(MethodDefinition.Model method, CodeBlock body, List<Statement> prefix, SwitchStatement value, int maxDepth)
        {
            if (maxDepth < 1) {
                return Optional.empty();
            }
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
            int switchDepth = 1;
            while (callees.size() > groupSize) {
                if (switchDepth + 1 > maxDepth) {
                    return rollBack(helperMark);
                }
                switchDepth++;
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

        Optional<List<Statement>> rollBack(int helperMark)
        {
            if (helperMark >= helpers.size()) {
                return Optional.empty();
            }
            for (int index = helpers.size() - 1; index >= helperMark; index--) {
                helperIndexByName.remove(names.get(index));
                helperOwners.remove(MethodKey.of(helpers.get(index)));
            }
            helpers.subList(helperMark, helpers.size()).clear();
            names.subList(helperMark, names.size()).clear();
            helperDirectCallees.subList(helperMark, helperDirectCallees.size()).clear();
            helperHeights.subList(helperMark, helperHeights.size()).clear();
            if (!pendingHelpers.isEmpty()) {
                pendingHelpers.removeIf(pending -> pending.helperIndex() >= helperMark);
            }
            Collections.fill(helperHeights, UNCOMPUTED_HEIGHT);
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
            Continuation target = defineChunkHelper(method, "switch", abrupt ? method.returnType() : CD_void, entry, body.withStatements(chunk), false);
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

        private List<Statement> emitSegment(MethodDefinition.Model method, CodeBlock body, int start, int end, SegmentPlan plan, boolean mayContainOversizedBranch)
        {
            ArrayList<Statement> chunk = new ArrayList<>(plan.entry().redeclared().size() + (end - start) + 1);
            plan.entry().redeclared().forEach(variable -> chunk.add(new Statements.Declaration(variable)));
            chunk.addAll(body.statements().subList(start, end));
            chunk.add(new Statements.Expression(plan.output().map(Variable::ret).orElseGet(BytecodeExpressions::ret)));
            Continuation target = defineChunkHelper(method, "segment", plan.output().map(Variable::type).orElse(CD_void), plan.entry(), body.withStatements(chunk), mayContainOversizedBranch);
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
                CodeBlock chunk,
                boolean mayContainOversizedBranch)
        {
            String methodName = helperName(method, category);
            PreparedHelper prepared = prepareHelper(
                    methodName,
                    returnType,
                    entry.locals(),
                    entry.receiver(),
                    category + " extracted from " + method.name());
            MethodDefinition helper = prepared.definition();
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();

            // Parameters are not assignable, so each carried variable the chunk writes gets a helper local.
            Set<Variable> chunkWrites = writtenVariables(chunk);
            ArrayList<Variable> writableCarried = new ArrayList<>();
            for (LocalValue local : entry.locals()) {
                if (local instanceof Variable variable && chunkWrites.contains(variable)) {
                    writableCarried.add(variable);
                }
            }
            declareHelperLocals(helper, replacements, List.of(), writableCarried);
            // The chunk keeps the original body's scope, so its declarations stay valid.
            helper.body().append(ExpressionPlanner.rewrite(chunk, local -> replacements.getOrDefault(local, local)));
            int helperIndex = registerHelper(methodName, helper.build());
            if (mayContainOversizedBranch && hasOversizedBranchStatement(chunk, regionBudget)) {
                queuePendingHelper(helperIndex, MAX_GENERATED_CALL_DEPTH);
            }
            return new Continuation(methodName, helper.methodType());
        }

        private BytecodeExpression invokeChunk(Continuation target, ChunkEntry entry)
        {
            return invokeHelper(target.name(), target.methodType(), entry.locals(), entry.receiver());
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
            LinkedHashSet<Variable> referencedPrefix = new LinkedHashSet<>();
            for (LocalValue local : referenced) {
                if (local instanceof Variable variable && prefixDeclarations.contains(variable)) {
                    referencedPrefix.add(variable);
                }
            }
            Set<Variable> livePrefix = liveAtStart(range, List.of(), referencedPrefix, Integer.MAX_VALUE);
            for (LocalValue local : referenced) {
                if (local instanceof Variable variable && prefixDeclarations.contains(variable)) {
                    if (!livePrefix.contains(variable)) {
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

        private Optional<Statement> extractConditions(MethodDefinition.Model method, List<Statement> region, boolean earlyReturnValue, int continuationDepth)
        {
            if (continuationDepth + 1 + helpers.size() > MAX_GENERATED_CALL_DEPTH &&
                    continuationDepth + 1 + maxGeneratedCallDepth(region) > MAX_GENERATED_CALL_DEPTH) {
                return Optional.empty();
            }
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
            PreparedHelper prepared = prepareHelper(
                    methodName,
                    ConstantDescs.CD_boolean,
                    locals,
                    receiver,
                    "ordered early-return conditions extracted from " + method.name());
            MethodDefinition helper = prepared.definition();
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();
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
            registerHelper(methodName, helper.build());

            BytecodeExpression call = invokeHelper(methodName, helper.methodType(), locals, receiver);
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
                Optional<Variable> output,
                int continuationDepth)
        {
            if (continuationDepth + 1 + helpers.size() > MAX_GENERATED_CALL_DEPTH &&
                    continuationDepth + 1 + maxGeneratedCallDepth(region) > MAX_GENERATED_CALL_DEPTH) {
                return Optional.empty();
            }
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
            PreparedHelper prepared = prepareHelper(
                    methodName,
                    output.map(Variable::type).orElse(CD_void),
                    locals,
                    receiver,
                    "statements extracted from " + method.name());
            MethodDefinition helper = prepared.definition();
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();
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
            registerHelper(methodName, helper.build());

            BytecodeExpression call = invokeHelper(methodName, helper.methodType(), locals, receiver);
            return Optional.of(new Statements.Expression(output.map(variable -> variable.set(call)).orElse(call)));
        }

        private Optional<Statement> extractBlocks(
                MethodDefinition.Model method,
                List<CodeBlock> region,
                List<Statement> liveAfter,
                List<? extends LocalValue> liveAfterBody,
                int continuationDepth)
        {
            if (continuationDepth + 1 + helpers.size() > MAX_GENERATED_CALL_DEPTH &&
                    continuationDepth + 1 + maxGeneratedCallDepth(region) > MAX_GENERATED_CALL_DEPTH) {
                return Optional.empty();
            }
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
            if (!scratch.isEmpty() && (!liveAtStart(liveAfter, liveAfterBody, scratch, 1).isEmpty() ||
                    scratch.stream().anyMatch(variable -> region.stream().anyMatch(block -> readsBeforeWrite(block, variable))))) {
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
            Set<Variable> liveWrites = liveAtStart(liveAfter, liveAfterBody, writes, 2);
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
            PreparedHelper prepared = prepareHelper(
                    methodName,
                    output.map(Variable::type).orElse(CD_void),
                    locals,
                    receiver,
                    "blocks extracted from " + method.name());
            MethodDefinition helper = prepared.definition();
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = prepared.replacements();
            output.ifPresent(variable -> {
                Variable helperOutput = helper.body().declare("result", replacements.get(variable));
                replacements.put(variable, helperOutput);
            });
            ArrayList<Variable> otherWrites = new ArrayList<>(writes.size());
            for (Variable variable : writes) {
                if (output.filter(value -> same(value, variable)).isEmpty()) {
                    otherWrites.add(variable);
                }
            }
            declareHelperLocals(helper, replacements, scratch, otherWrites);
            for (CodeBlock block : region) {
                helper.body().append(ExpressionPlanner.rewrite(block, local -> replacements.getOrDefault(local, local)));
            }
            if (output.isEmpty()) {
                helper.body().ret();
            }
            else {
                helper.body().ret(replacements.get(output.orElseThrow()));
            }
            registerHelper(methodName, helper.build());

            BytecodeExpression call = invokeHelper(methodName, helper.methodType(), locals, receiver);
            return Optional.of(new Statements.Expression(output.map(variable -> variable.set(call)).orElse(call)));
        }

        private static boolean isDefinitelyAssignedBefore(CodeBlock body, List<Statement> source, int regionStart, Variable variable)
        {
            if (containsRawJump(body)) {
                return false;
            }
            for (int index = 0; index < regionStart; index++) {
                if (writesOrExitsBeforeRead(source.get(index), variable)) {
                    return true;
                }
            }
            return false;
        }

        Optional<Variable> hiddenReceiver(MethodDefinition.Model method, Set<? extends LocalValue> locals)
        {
            if (!hiddenClass || method.isStatic()) {
                return Optional.empty();
            }
            Variable receiver = method.thisVariable();
            return locals.stream().anyMatch(local -> same(local, receiver)) ? Optional.of(receiver) : Optional.empty();
        }

        boolean hasUnsupportedOwnerLocal(Set<? extends LocalValue> locals, Optional<Variable> receiver)
        {
            return hiddenClass && locals.stream().anyMatch(local -> referencesOwner(local.type()) && !isReceiver(local, receiver));
        }

        boolean referencesOwner(ClassDesc type)
        {
            while (type.isArray()) {
                type = type.componentType();
            }
            return type.equals(owner);
        }

        PreparedHelper prepareHelper(
                String methodName,
                ClassDesc returnType,
                Collection<? extends LocalValue> locals,
                Optional<Variable> receiver,
                String comment)
        {
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            bindHelperParameters(locals, receiver, parameters, replacements);
            MethodDefinition helper = new MethodDefinition(owner, methodName, returnType, parameters);
            if (receiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(receiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment(comment);
            return new PreparedHelper(helper, replacements);
        }

        void declareHelperLocals(
                MethodDefinition helper,
                Map<LocalValue, BytecodeExpression> replacements,
                Collection<Variable> redeclared,
                Collection<Variable> writes)
        {
            LinkedHashMap<String, Integer> localNames = new LinkedHashMap<>();
            for (Variable variable : redeclared) {
                replacements.put(variable, helper.body().declare(variable.type(), stateName(localNames, variable)));
            }
            for (Variable variable : writes) {
                if (redeclared.contains(variable)) {
                    continue;
                }
                replacements.put(variable, helper.body().declare(stateName(localNames, variable), replacements.get(variable)));
            }
        }

        BytecodeExpression invokeHelper(
                String methodName,
                MethodTypeDesc methodType,
                Collection<? extends LocalValue> locals,
                Optional<Variable> receiver)
        {
            BytecodeExpression[] arguments = helperArguments(locals, receiver);
            return receiver
                    .map(value -> value.invokeSpecial(owner, methodName, methodType, arguments))
                    .orElseGet(() -> BytecodeExpressions.invokeStatic(owner, methodName, methodType, arguments));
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

        String helperName(String sourceName, String category)
        {
            if (helperNames.isEmpty()) {
                helperNames = Optional.of(new HelperNames(definition));
            }
            return helperNames.orElseThrow().next(sanitize(sourceName), category);
        }

        private record PendingHelper(int helperIndex, int softDepthBudget) {}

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
    }

    static CompilationLimitException continuationDepthException(MethodDefinition.Model method, int desiredDepth)
    {
        return new CompilationLimitException("The requested target for method %s%s would create %s continuation helpers, but the compiler limits generated continuation depth to %s and cannot coarsen the helpers within the hard method limit"
                .formatted(method.name(), method.methodType().descriptorString(), desiredDepth, MAX_GENERATED_CALL_DEPTH));
    }

    // The call followed by the return of its value, or by a void return.
    static CodeBlock callThenReturn(BytecodeExpression call, ClassDesc returnType)
    {
        return returnType.equals(CD_void) ? CodeBlock.block(call, BytecodeExpressions.ret()) : CodeBlock.block(call.ret());
    }

    // Returns true when an abrupt tail suffix is tiny enough (or already a direct tail call) to
    // duplicate inline at branch call sites instead of introducing an extra $tail$ helper.
    static boolean isInlineableTail(List<Statement> statements)
    {
        if (isCallThenReturn(statements)) {
            return true;
        }
        int estimate = 0;
        boolean abrupt = false;
        for (Statement statement : statements) {
            if (!isExtractableBranchStatement(statement, true)) {
                return false;
            }
            estimate += ExpressionPlanner.estimate(statement);
            if (estimate > TINY_BRANCH_ESTIMATE) {
                return false;
            }
            abrupt |= endsAbruptly(statement);
        }
        if (!abrupt) {
            return false;
        }
        LinkedHashSet<Variable> declarations = new LinkedHashSet<>();
        statements.forEach(statement -> collectDeclarations(statement, declarations));
        return declarations.isEmpty();
    }

    static boolean isCallThenReturn(List<Statement> statements)
    {
        if (statements.size() == 1 && statements.getFirst() instanceof Statements.Expression(CoreExpression core) &&
                core.node() instanceof ExpressionNode.Adapter adapter &&
                adapter.keyword().equals("return") &&
                isDirectLocalCall(adapter.value())) {
            return true;
        }
        return statements.size() == 2 &&
                statements.get(0) instanceof Statements.Expression(BytecodeExpression call) &&
                isDirectLocalCall(call) &&
                statements.get(1) instanceof Statements.Expression(CoreExpression ret) &&
                ret.node() instanceof ExpressionNode.Constant constant &&
                constant.type().equals(CD_void) &&
                constant.value() == null;
    }

    private static boolean isDirectLocalCall(BytecodeExpression expression)
    {
        return expression instanceof CoreExpression core &&
                core.node() instanceof ExpressionNode.Invoke invoke &&
                (invoke.target() == null || invoke.target() instanceof LocalValue) &&
                invoke.arguments().stream().allMatch(LocalValue.class::isInstance);
    }

    static boolean hasOversizedBranchStatement(CodeBlock block, int budget)
    {
        for (Statement statement : block.statements()) {
            if (ExpressionPlanner.estimate(statement) <= budget) {
                continue;
            }
            switch (statement) {
                case IfStatement _ -> {
                    return true;
                }
                case CodeBlock nested -> {
                    if (hasOversizedBranchStatement(nested, budget)) {
                        return true;
                    }
                }
                case ForLoop loop -> {
                    if (hasOversizedBranchStatement(loop.body(), budget)) {
                        return true;
                    }
                }
                case WhileLoop loop -> {
                    if (hasOversizedBranchStatement(loop.body(), budget)) {
                        return true;
                    }
                }
                case DoWhileLoop loop -> {
                    if (hasOversizedBranchStatement(loop.body(), budget)) {
                        return true;
                    }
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
                     TryCatch _ -> {}
            }
        }
        return false;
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

    static boolean isExtractableBranchBlock(CodeBlock block, boolean allowReturn)
    {
        for (Statement statement : block.statements()) {
            if (!isExtractableBranchStatement(statement, allowReturn)) {
                return false;
            }
        }
        return true;
    }

    static boolean isExtractableBranchStatement(Statement statement, boolean allowReturn)
    {
        return switch (statement) {
            case BytecodeExpression expression -> isExtractableBranchExpression(expression, allowReturn);
            case Statements.Expression expression -> isExtractableBranchExpression(expression.expression(), allowReturn);
            case Statements.InitializedDeclaration declaration -> isExtractableBranchExpression(declaration.initializer(), allowReturn);
            case Statements.Declaration _,
                 Statements.Comment _ -> true;
            case CodeBlock block -> isExtractableBranchBlock(block, allowReturn);
            case IfStatement value -> isExtractableBranch(value, allowReturn);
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

    static boolean isExtractableBranch(IfStatement value, boolean allowReturn)
    {
        IfStatement current = value;
        while (true) {
            if (!isExtractableBranchExpression(current.condition(), allowReturn) || !isExtractableBranchBlock(current.ifTrue(), allowReturn)) {
                return false;
            }
            if (!current.hasElseIf()) {
                return isExtractableBranchBlock(current.ifFalse(), allowReturn);
            }
            current = current.elseIf();
        }
    }

    private static boolean isExtractableBranchExpression(BytecodeExpression expression, boolean allowReturn)
    {
        if (expression instanceof CoreExpression core) {
            if (core.node() instanceof ExpressionNode.Adapter adapter) {
                if (adapter.keyword().equals("throw")) {
                    return isExtractableExpression(adapter.value());
                }
                if (allowReturn && adapter.keyword().equals("return")) {
                    return isExtractableExpression(adapter.value());
                }
            }
            if (allowReturn && core.node() instanceof ExpressionNode.Constant constant &&
                    constant.type().equals(CD_void) && constant.value() == null) {
                return true;
            }
        }
        return isExtractableExpression(expression);
    }

    private static boolean writesReceiver(MethodDefinition.Model method)
    {
        if (method.isStatic()) {
            return false;
        }
        Variable receiver = method.thisVariable();
        return contains(method.body(), _ -> false, node -> node instanceof ExpressionNode.SetVariable set && same(set.variable(), receiver));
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

    static void collectDeclarations(Statement statement, Set<Variable> declarations)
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

    static void collectWrittenVariables(Statement statement, Set<Variable> writes)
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
    static boolean jumpsOut(Statement statement)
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
    // cannot run. Evaluated iteratively so deeply nested trees cannot overflow small JVM stacks.
    static boolean endsAbruptly(Statement root)
    {
        int leaf = endsAbruptlyLeaf(root);
        if (leaf >= 0) {
            return leaf != 0;
        }
        ArrayDeque<AbruptFrame> frames = new ArrayDeque<>();
        ArrayDeque<Object> rootChildren = new ArrayDeque<>(1);
        rootChildren.add(root);
        frames.push(new AbruptFrame(true, rootChildren));
        while (true) {
            AbruptFrame frame = frames.peek();
            if (frame.children().isEmpty()) {
                frames.pop();
                boolean result = frame.requireAll();
                if (frames.isEmpty()) {
                    return result;
                }
                if (propagateAbruptResult(frames, result)) {
                    return result;
                }
                continue;
            }
            Object next = frame.children().pollFirst();
            if (next instanceof AbruptFrame subFrame) {
                frames.push(subFrame);
                continue;
            }
            Statement statement = (Statement) next;
            int simple = endsAbruptlyLeaf(statement);
            if (simple >= 0) {
                boolean result = simple != 0;
                if (propagateAbruptResult(frames, result)) {
                    return result;
                }
                continue;
            }
            switch (statement) {
                case CodeBlock block -> frames.push(new AbruptFrame(false, new ArrayDeque<>(block.statements())));
                case IfStatement value -> {
                    ArrayDeque<Object> children = new ArrayDeque<>(2);
                    IfStatement current = value;
                    while (true) {
                        children.addLast(current.ifTrue());
                        if (!current.hasElseIf()) {
                            children.addLast(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                    frames.push(new AbruptFrame(true, children));
                }
                case SwitchStatement value -> {
                    ArrayDeque<Object> children = new ArrayDeque<>(value.cases().size() + 1);
                    for (SwitchStatement.Case item : value.cases()) {
                        children.addLast(item.body());
                    }
                    children.addLast(value.defaultCase());
                    frames.push(new AbruptFrame(true, children));
                }
                case TryCatch value -> {
                    ArrayDeque<Object> tryAndCatches = new ArrayDeque<>(1 + value.catches().size());
                    tryAndCatches.addLast(value.tryBlock());
                    for (TryCatch.CatchClause clause : value.catches()) {
                        tryAndCatches.addLast(clause.body());
                    }
                    AbruptFrame tryFrame = new AbruptFrame(true, tryAndCatches);
                    if (value.finallyBlock().isPresent()) {
                        ArrayDeque<Object> orChildren = new ArrayDeque<>(2);
                        orChildren.addLast(value.finallyBlock().orElseThrow());
                        orChildren.addLast(tryFrame);
                        frames.push(new AbruptFrame(false, orChildren));
                    }
                    else {
                        frames.push(tryFrame);
                    }
                }
                case BytecodeExpression _,
                     Statements.Expression _,
                     Statements.Declaration _,
                     Statements.InitializedDeclaration _,
                     Statements.Comment _,
                     Statements.ConstructorInvocation _,
                     Statements.Jump _,
                     Statements.LabelBinding _,
                     ForLoop _,
                     WhileLoop _,
                     DoWhileLoop _,
                     LoopJump _ -> throw new AssertionError("Handled by endsAbruptlyLeaf: " + statement);
            }
        }
    }

    private record AbruptFrame(boolean requireAll, ArrayDeque<Object> children) {}

    private static boolean propagateAbruptResult(ArrayDeque<AbruptFrame> frames, boolean result)
    {
        while (!frames.isEmpty()) {
            AbruptFrame parent = frames.peek();
            if (result != parent.requireAll()) {
                frames.pop();
                continue;
            }
            if (!parent.children().isEmpty()) {
                return false;
            }
            frames.pop();
        }
        return true;
    }

    // Returns 1 if definitely abrupt, 0 if definitely normal, or -1 if compound.
    private static int endsAbruptlyLeaf(Statement statement)
    {
        if (statement instanceof CodeBlock block) {
            boolean hasCompound = false;
            for (Statement child : block.statements()) {
                int childResult = endsAbruptlySimpleLeaf(child);
                if (childResult == 1) {
                    return 1;
                }
                if (childResult < 0) {
                    hasCompound = true;
                }
            }
            return hasCompound ? -1 : 0;
        }
        return endsAbruptlySimpleLeaf(statement);
    }

    // Non-recursive leaf check (O(1) stack) returning 1 if abrupt, 0 if normal, or -1 if compound.
    private static int endsAbruptlySimpleLeaf(Statement statement)
    {
        return switch (statement) {
            case CoreExpression core -> ModelValidator.isReturnOrThrow(core.node()) ? 1 : 0;
            case Statements.Expression value -> (value.expression() instanceof CoreExpression core &&
                    ModelValidator.isReturnOrThrow(core.node())) ? 1 : 0;
            case CodeBlock block -> block.isEmpty() ? 0 : -1;
            case IfStatement value -> (!value.hasElseIf() && value.ifFalse().isEmpty()) ? 0 : -1;
            case SwitchStatement _,
                 TryCatch _ -> -1;
            case BytecodeExpression _,
                 Statements.Declaration _,
                 Statements.InitializedDeclaration _,
                 Statements.Comment _,
                 Statements.ConstructorInvocation _,
                 Statements.Jump _,
                 Statements.LabelBinding _,
                 ForLoop _,
                 WhileLoop _,
                 DoWhileLoop _,
                 LoopJump _ -> 0;
        };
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
    // Arrays indexed by statement index [0, count): `topLevelDeclarationId`, `topLevelAssignedIds`,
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
        private final int[][] topLevelAssignedIds;
        private final long[] suffixEstimate;
        private final int[] returnSuffix;
        private final int[][] referencedLocals;
        private final int[][] writtenVariables;
        private final int[] lastReference;
        private final BitSet[] liveIn;
        private final List<Integer> cuts;
        private final boolean mayContainOversizedBranch;

        private TailBodyAnalysis(
                int trackedVariableCount,
                int hiddenReceiverId,
                LocalValue[] outerLocals,
                int[] declarationIndex,
                int[] topLevelDeclarationId,
                int[][] topLevelAssignedIds,
                long[] suffixEstimate,
                int[] returnSuffix,
                int[][] referencedLocals,
                int[][] writtenVariables,
                int[] lastReference,
                BitSet[] liveIn,
                List<Integer> cuts,
                boolean mayContainOversizedBranch)
        {
            this.trackedVariableCount = trackedVariableCount;
            this.hiddenReceiverId = hiddenReceiverId;
            this.outerLocals = outerLocals;
            this.declarationIndex = declarationIndex;
            this.topLevelDeclarationId = topLevelDeclarationId;
            this.topLevelAssignedIds = topLevelAssignedIds;
            this.suffixEstimate = suffixEstimate;
            this.returnSuffix = returnSuffix;
            this.referencedLocals = referencedLocals;
            this.writtenVariables = writtenVariables;
            this.lastReference = lastReference;
            this.liveIn = liveIn;
            this.cuts = cuts;
            this.mayContainOversizedBranch = mayContainOversizedBranch;
        }

        private static Optional<TailBodyAnalysis> analyze(
                MethodDefinition.Model method,
                List<Statement> statements,
                boolean hiddenClass,
                int regionBudget,
                Predicate<List<Statement>> keepTrailingTail)
        {
            int count = statements.size();
            ArrayList<LocalValue> outerLocalList = new ArrayList<>();
            IdentityHashMap<LocalValue, Integer> localIds = new IdentityHashMap<>();
            int[] topLevelDeclarationId = new int[count];
            int[][] topLevelAssignedIds = new int[count][];
            Arrays.fill(topLevelDeclarationId, -1);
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
                        topLevelAssignedIds[index] = new int[] {id};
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

            long[] suffixEstimate = new long[count + 1];
            boolean mayContainOversizedBranch = false;
            for (int index = count - 1; index >= 0; index--) {
                Statement statement = statements.get(index);
                int statementEstimate = ExpressionPlanner.estimate(statement);
                suffixEstimate[index] = suffixEstimate[index + 1] + statementEstimate;
                if (statementEstimate > regionBudget && (statement instanceof IfStatement || statement instanceof CodeBlock ||
                        statement instanceof ForLoop || statement instanceof WhileLoop || statement instanceof DoWhileLoop)) {
                    mayContainOversizedBranch = true;
                }
            }

            LocalValue[] outerLocals = outerLocalList.toArray(LocalValue[]::new);
            int[] declarationIndex = declarationIndices.stream().mapToInt(Integer::intValue).toArray();
            int[] firstTopLevelAssign = new int[declaredVariableCount];
            Arrays.fill(firstTopLevelAssign, count);
            BitSet declaredUninit = new BitSet(declaredVariableCount);
            for (int index = 0; index < count; index++) {
                Statement statement = statements.get(index);
                if (statement instanceof Statements.Declaration) {
                    declaredUninit.set(topLevelDeclarationId[index]);
                    continue;
                }
                if (statement instanceof Statements.InitializedDeclaration) {
                    continue;
                }
                if (statement instanceof Statements.Expression(CoreExpression core) &&
                        core.node() instanceof ExpressionNode.SetVariable set) {
                    Integer id = localIds.get(set.variable());
                    if (id != null && id < trackedVariableCount) {
                        topLevelAssignedIds[index] = new int[] {id};
                        if (id < declaredVariableCount && declaredUninit.get(id)) {
                            firstTopLevelAssign[id] = index;
                            declaredUninit.clear(id);
                        }
                        continue;
                    }
                }
                // Only inspect oversized compound statements (> regionBudget) for definite assignment
                // so small declare/if-assign/use triples stay uncut and become flat $segment$ helpers.
                // Filter candidates to variables written by this statement to avoid rescanning all
                // uninitialized locals on wide methods.
                if (!declaredUninit.isEmpty() &&
                        suffixEstimate[index] - suffixEstimate[index + 1] > regionBudget &&
                        isCompoundDefiniteAssignCandidate(statement) &&
                        !endsAbruptly(statement)) {
                    LinkedHashSet<Variable> writes = new LinkedHashSet<>();
                    collectWrittenVariables(statement, writes);
                    int[] candidates = new int[writes.size()];
                    int candidateCount = 0;
                    for (Variable variable : writes) {
                        Integer id = localIds.get(variable);
                        if (id != null && id < declaredVariableCount && declaredUninit.get(id)) {
                            candidates[candidateCount++] = id;
                        }
                    }
                    if (candidateCount > 0) {
                        int[] assigned = LocalAccessAnalysis.definitelyAssigned(statement, candidates, candidateCount, outerLocals);
                        if (assigned.length > 0) {
                            topLevelAssignedIds[index] = assigned;
                            for (int id : assigned) {
                                firstTopLevelAssign[id] = index;
                                declaredUninit.clear(id);
                            }
                        }
                    }
                }
            }

            // When no local is declared without an initializer, cuts depend only on estimates and abrupt
            // ends, so we can select cuts up front and snapshot live sets only at cut boundaries.
            List<Integer> cuts = uninitializedDeclarations.isEmpty()
                    ? selectCuts(statements, suffixEstimate, new boolean[0], regionBudget, keepTrailingTail)
                    : List.of();
            if (uninitializedDeclarations.isEmpty() && cuts.isEmpty()) {
                return Optional.empty();
            }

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

                LocalAccessAnalysis.updateLiveIn(statement, referencedIds, topLevelDeclarationId[index], outerLocals, trackedVariableCount, live);
                if (uninitializedDeclarations.isEmpty()) {
                    if (cutCursor >= 0 && cuts.get(cutCursor) == index) {
                        lastSnapshot = snapshotLive(live, lastSnapshot);
                        liveIn[index] = lastSnapshot;
                        cutCursor--;
                    }
                }
                else {
                    int[] assignedIds = topLevelAssignedIds[index];
                    if (assignedIds != null) {
                        for (int assignedId : assignedIds) {
                            if (assignedId < declaredVariableCount && firstTopLevelAssign[assignedId] == index) {
                                unassigned.set(assignedId);
                            }
                        }
                    }
                    int declarationId = topLevelDeclarationId[index];
                    if (declarationId >= 0 && uninitializedDeclarations.get(declarationId)) {
                        unassigned.clear(declarationId);
                    }
                    blockedByUnassigned[index] = live.intersects(unassigned);
                }
            }

            if (!uninitializedDeclarations.isEmpty()) {
                cuts = selectCuts(statements, suffixEstimate, blockedByUnassigned, regionBudget, keepTrailingTail);
                if (cuts.isEmpty()) {
                    return Optional.empty();
                }
                live.clear();
                lastSnapshot = EMPTY_BITSET;
                cutCursor = cuts.size() - 1;
                for (int index = count - 1; index >= cuts.getFirst(); index--) {
                    LocalAccessAnalysis.updateLiveIn(statements.get(index), referencedLocals[index], topLevelDeclarationId[index], outerLocals, trackedVariableCount, live);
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
                    topLevelAssignedIds,
                    suffixEstimate,
                    returnSuffix,
                    referencedLocals,
                    writtenVariables,
                    lastReference,
                    liveIn,
                    cuts,
                    mayContainOversizedBranch));
        }

        private static boolean isCompoundDefiniteAssignCandidate(Statement statement)
        {
            return statement instanceof IfStatement ||
                    statement instanceof CodeBlock ||
                    statement instanceof DoWhileLoop ||
                    statement instanceof Statements.Expression ||
                    statement instanceof BytecodeExpression;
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

        private static List<Integer> selectCuts(
                List<Statement> statements,
                long[] suffixEstimate,
                boolean[] blockedByUnassigned,
                int regionBudget,
                Predicate<List<Statement>> keepTrailingTail)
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
            // A last chunk too small to be worth a call stays with the previous one, except after an
            // oversized if statement whose suffix cannot be inlined at branch sites or contains
            // generated helper calls that are not already a direct tail call. Conversely, a call-free
            // inlineable abrupt suffix or direct tail call right after an oversized if stays attached
            // so BranchPlanner can inline it directly without an extra $tail$ wrapper.
            int minFinalChunkBudget = regionBudget / MIN_FINAL_CHUNK_BUDGET_DIVISOR;
            while (!cuts.isEmpty()) {
                int lastCut = cuts.getLast();
                boolean afterOversizedIf = lastCut > 0 &&
                        statements.get(lastCut - 1) instanceof IfStatement &&
                        suffixEstimate[lastCut - 1] - suffixEstimate[lastCut] > regionBudget;
                if (afterOversizedIf) {
                    if (keepTrailingTail.test(statements.subList(lastCut, statements.size()))) {
                        break;
                    }
                    cuts.removeLast();
                    continue;
                }
                if (suffixEstimate[lastCut] <= minFinalChunkBudget) {
                    cuts.removeLast();
                    continue;
                }
                break;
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
                int[] assignedIds = topLevelAssignedIds[index];
                if (assignedIds != null) {
                    for (int assignedId : assignedIds) {
                        if (assignedId == varId) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private void addRangeAssigned(BitSet target, int start, int end)
        {
            int declaredCount = declaredVariableCount();
            for (int index = start; index < end; index++) {
                int[] assignedIds = topLevelAssignedIds[index];
                if (assignedIds != null) {
                    for (int assignedId : assignedIds) {
                        if (assignedId < declaredCount) {
                            target.set(assignedId);
                        }
                    }
                }
            }
        }
    }

    static boolean containsRawJump(Statement statement)
    {
        return contains(statement, item -> item instanceof Statements.Jump || item instanceof Statements.LabelBinding, _ -> false);
    }

    static boolean containsReturn(Statement statement)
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
}
