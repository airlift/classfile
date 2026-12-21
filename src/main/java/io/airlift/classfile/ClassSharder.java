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

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessFlag;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static java.lang.constant.ConstantDescs.CD_MethodHandle;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.lang.reflect.AccessFlag.SUPER;
import static java.lang.reflect.AccessFlag.SYNCHRONIZED;
import static java.lang.reflect.AccessFlag.SYNTHETIC;
import static java.util.Objects.requireNonNull;

final class ClassSharder
{
    private static final int MAX_HELPERS_PER_CLASS = 96;
    private static final int MAX_CONSTANT_POOL_SLOTS_PER_CLASS = 32_000;
    // Linked companion calls invoke a MethodHandle, which consumes one of the 255 JVM argument slots.
    private static final int MAX_LINKED_METHOD_PARAMETER_SLOTS = 254;

    private ClassSharder() {}

    static Result shard(ClassModel definition, Set<String> generatedMethods, LinkageContext linkage, Set<ClassDesc> reservedTypes)
    {
        requireNonNull(reservedTypes, "reservedTypes is null");
        return shard(definition, generatedMethods, linkage, () -> reservedTypes);
    }

    static Result shard(ClassModel definition, Set<String> generatedMethods, LinkageContext linkage, Supplier<Set<ClassDesc>> reservedTypes)
    {
        requireNonNull(generatedMethods, "generatedMethods is null");
        requireNonNull(linkage, "linkage is null");
        requireNonNull(reservedTypes, "reservedTypes is null");
        boolean hasAnyCandidate = false;
        boolean hasAuthoredCandidate = false;
        int generatedCount = 0;
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                continue;
            }
            if (generatedMethods.contains(method.name())) {
                hasAnyCandidate = true;
                generatedCount++;
            }
            else if (isAuthoredCandidate(method)) {
                hasAnyCandidate = true;
                hasAuthoredCandidate = true;
            }
        }
        if (!hasAnyCandidate) {
            return new Result(definition, List.of());
        }

        boolean generatedCountExceeded = generatedCount > MAX_HELPERS_PER_CLASS;
        if (!generatedCountExceeded && !exceedsConstantPoolSlotUpperBound(definition, MAX_CONSTANT_POOL_SLOTS_PER_CLASS)) {
            return new Result(definition, List.of());
        }

        Map<MethodKey, Integer> constantSlots = perMethodConstantPoolSlots(definition);
        int totalConstantSlots = classConstantPoolSlots(definition);
        for (int slots : constantSlots.values()) {
            totalConstantSlots += slots;
        }
        boolean constantPressureExceeded = totalConstantSlots > MAX_CONSTANT_POOL_SLOTS_PER_CLASS;
        if (!generatedCountExceeded && !constantPressureExceeded) {
            return new Result(definition, List.of());
        }

        if (!constantPressureExceeded || !hasAuthoredCandidate) {
            Optional<ShardPlan> generatedOnly = planCandidates(
                    definition,
                    generatedMethods,
                    linkage,
                    reservedTypes,
                    constantSlots,
                    generatedCountExceeded,
                    constantPressureExceeded,
                    false);
            if (generatedOnly.isEmpty()) {
                return new Result(definition, List.of());
            }
            ShardPlan plan = generatedOnly.orElseThrow();
            if (!plan.relievesHelperCount() &&
                    classWideConstantPoolSlots(plan.primary()) >= classWideConstantPoolSlots(definition)) {
                return new Result(definition, List.of());
            }
            return buildResult(definition, plan);
        }

        Optional<ShardPlan> withAuthored = planCandidates(
                definition,
                generatedMethods,
                linkage,
                reservedTypes,
                constantSlots,
                generatedCountExceeded,
                true,
                true);
        if (withAuthored.isEmpty()) {
            return new Result(definition, List.of());
        }
        ShardPlan authoredPlan = withAuthored.orElseThrow();
        if (!authoredPlan.movedAuthored()) {
            if (!authoredPlan.relievesHelperCount() &&
                    classWideConstantPoolSlots(authoredPlan.primary()) >= classWideConstantPoolSlots(definition)) {
                return new Result(definition, List.of());
            }
            return buildResult(definition, authoredPlan);
        }

        // Relocating authored methods is justified only when it strictly reduces primary
        // class-wide constant-pool slots compared to keeping authored methods on primary.
        Optional<ShardPlan> generatedOnly = authoredPlan.movedGenerated()
                ? planCandidates(
                definition,
                generatedMethods,
                linkage,
                reservedTypes,
                constantSlots,
                generatedCountExceeded,
                true,
                false)
                : Optional.empty();
        int originalSlots = classWideConstantPoolSlots(definition);
        boolean generatedOnlyAccepted = generatedOnly.isPresent() &&
                (generatedOnly.orElseThrow().relievesHelperCount() ||
                        classWideConstantPoolSlots(generatedOnly.orElseThrow().primary()) < originalSlots);
        int baselineSlots = generatedOnlyAccepted
                ? classWideConstantPoolSlots(generatedOnly.orElseThrow().primary())
                : originalSlots;
        if (classWideConstantPoolSlots(authoredPlan.primary()) < baselineSlots) {
            return buildResult(definition, authoredPlan);
        }
        return generatedOnlyAccepted
                ? buildResult(definition, generatedOnly.orElseThrow())
                : new Result(definition, List.of());
    }

    private static Optional<ShardPlan> planCandidates(
            ClassModel definition,
            Set<String> generatedMethods,
            LinkageContext linkage,
            Supplier<Set<ClassDesc>> reservedTypes,
            Map<MethodKey, Integer> constantSlots,
            boolean generatedCountExceeded,
            boolean constantPressureExceeded,
            boolean includeAuthored)
    {
        LinkedHashMap<MethodKey, MethodDefinition.Model> candidateByKey = new LinkedHashMap<>();
        boolean hasAuthoredCandidates = false;
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                continue;
            }
            if (generatedMethods.contains(method.name())) {
                candidateByKey.put(MethodKey.of(method), method);
            }
            else if (includeAuthored && isAuthoredCandidate(method)) {
                candidateByKey.put(MethodKey.of(method), method);
                hasAuthoredCandidates = true;
            }
        }
        if (candidateByKey.isEmpty()) {
            return Optional.empty();
        }
        if (hasAuthoredCandidates) {
            PinnedAuthoredScanner scanner = scanPinnedAuthoredMethods(definition, linkage);
            if (scanner.pinAll) {
                candidateByKey.keySet().removeIf(key -> !generatedMethods.contains(key.name()));
            }
            else {
                for (MethodKey pinned : scanner.pinnedMethods) {
                    if (!generatedMethods.contains(pinned.name())) {
                        candidateByKey.remove(pinned);
                    }
                }
            }
        }
        if (candidateByKey.isEmpty()) {
            return Optional.empty();
        }

        Set<MethodKey> candidateKeys = candidateByKey.keySet();
        LinkedHashMap<MethodKey, CandidateReferences> references = new LinkedHashMap<>();
        Set<MethodKey> movable = new LinkedHashSet<>();
        for (Map.Entry<MethodKey, MethodDefinition.Model> entry : candidateByKey.entrySet()) {
            MethodKey key = entry.getKey();
            MethodDefinition.Model method = entry.getValue();
            CandidateReferences methodReferences = candidateReferences(method, definition.type(), candidateKeys);
            references.put(key, methodReferences);
            if (isMovable(method, definition.type(), candidateKeys, linkage, methodReferences)) {
                movable.add(key);
            }
        }

        // Order callees before callers so cross-class companion links are strictly acyclic;
        // pinned callees, mutual-recursion cycles, and their callers stay on the primary class.
        List<MethodKey> orderedMovable = topologicalOrder(movable, references);
        int movedConstants = orderedMovable.stream().mapToInt(constantSlots::get).sum();
        boolean movedAuthored = orderedMovable.stream().anyMatch(key -> !generatedMethods.contains(key.name()));
        boolean movedGenerated = orderedMovable.stream().anyMatch(key -> generatedMethods.contains(key.name()));
        boolean relievesHelperCount = generatedCountExceeded && movedGenerated;
        boolean relievesConstantPressure = constantPressureExceeded && movedConstants > 0;
        if (!relievesHelperCount && !relievesConstantPressure) {
            return Optional.empty();
        }

        LinkedHashMap<MethodKey, ClassDesc> placements = new LinkedHashMap<>();
        ArrayList<List<MethodKey>> groups = new ArrayList<>();
        ArrayList<MethodKey> group = new ArrayList<>(MAX_HELPERS_PER_CLASS);
        int groupConstants = 0;
        for (MethodKey key : orderedMovable) {
            int methodConstants = constantSlots.get(key);
            if (!group.isEmpty() && (group.size() == MAX_HELPERS_PER_CLASS || groupConstants + methodConstants > MAX_CONSTANT_POOL_SLOTS_PER_CLASS)) {
                groups.add(List.copyOf(group));
                group.clear();
                groupConstants = 0;
            }
            group.add(key);
            groupConstants += methodConstants;
        }
        if (!group.isEmpty()) {
            groups.add(List.copyOf(group));
        }

        // reservedTypes already includes referenced $Generated types from every model in the unit.
        Set<ClassDesc> reserved = requireNonNull(reservedTypes.get(), "reservedTypes is null");
        ArrayList<ClassDesc> groupOwners = new ArrayList<>(groups.size());
        int nextAuxiliaryIndex = 1;
        for (int index = 0; index < groups.size(); index++) {
            ClassDesc owner;
            do {
                owner = auxiliaryType(definition.type(), nextAuxiliaryIndex++);
            }
            while (reserved.contains(owner));
            groupOwners.add(owner);
            ClassDesc assignedOwner = owner;
            groups.get(index).forEach(key -> placements.put(key, assignedOwner));
        }

        List<MethodDefinition.Model> primaryMethods = definition.methods().stream()
                .filter(method -> !placements.containsKey(MethodKey.of(method)))
                .map(method -> rewrite(method, definition.type(), definition.type(), placements, method.access()))
                .toList();
        ClassModel primary = copy(definition, definition.type(), definition.access(), primaryMethods);
        return Optional.of(new ShardPlan(
                primary,
                groups,
                groupOwners,
                candidateByKey,
                placements,
                relievesHelperCount,
                movedAuthored,
                movedGenerated));
    }

    private static Result buildResult(ClassModel definition, ShardPlan plan)
    {
        ArrayList<ClassModel> auxiliaries = new ArrayList<>(plan.groups().size());
        for (int index = 0; index < plan.groups().size(); index++) {
            ClassDesc owner = plan.groupOwners().get(index);
            List<MethodDefinition.Model> methods = plan.groups().get(index).stream()
                    .map(plan.candidateByKey()::get)
                    .map(method -> rewrite(method, definition.type(), owner, plan.placements(), Set.of(PUBLIC, STATIC, SYNTHETIC)))
                    .toList();
            auxiliaries.add(new ClassModel(
                    Set.of(PUBLIC, FINAL, SUPER, SYNTHETIC),
                    owner,
                    CD_Object,
                    List.of(),
                    List.of(),
                    methods,
                    ClassKind.CLASS,
                    List.of(),
                    Optional.empty(),
                    definition.sourceFile(),
                    List.of(),
                    List.of()));
        }
        return new Result(plan.primary(), auxiliaries);
    }

    private record ShardPlan(
            ClassModel primary,
            List<List<MethodKey>> groups,
            List<ClassDesc> groupOwners,
            Map<MethodKey, MethodDefinition.Model> candidateByKey,
            Map<MethodKey, ClassDesc> placements,
            boolean relievesHelperCount,
            boolean movedAuthored,
            boolean movedGenerated) {}

    record Result(ClassModel primary, List<ClassModel> auxiliaries) {}

    private static MethodDefinition.Model rewrite(
            MethodDefinition.Model method,
            ClassDesc logicalOwner,
            ClassDesc owner,
            Map<MethodKey, ClassDesc> placements,
            Set<AccessFlag> access)
    {
        return PhysicalRewriter.method(method, owner, access, (invoke, currentOwner) -> {
            MethodKey key = new MethodKey(invoke.name(), invoke.methodType());
            ClassDesc targetOwner = placements.get(key);
            if (invoke.kind() != ExpressionNode.InvocationKind.STATIC || !invoke.owner().equals(logicalOwner) || targetOwner == null) {
                return invoke;
            }
            if (targetOwner.equals(currentOwner)) {
                return new ExpressionNode.Invoke(
                        invoke.type(),
                        invoke.kind(),
                        null,
                        targetOwner,
                        invoke.name(),
                        invoke.methodType(),
                        invoke.arguments());
            }
            return new ExpressionNode.LinkedMethodInvocation(
                    invoke.type(),
                    new CompiledUnit.LinkedMethod(targetOwner, invoke.name(), invoke.methodType()),
                    invoke.arguments());
        });
    }

    private static List<MethodKey> topologicalOrder(
            Set<MethodKey> movable,
            Map<MethodKey, CandidateReferences> references)
    {
        LinkedHashMap<MethodKey, Integer> inDegree = new LinkedHashMap<>();
        LinkedHashMap<MethodKey, List<MethodKey>> callers = new LinkedHashMap<>();
        for (MethodKey key : movable) {
            callers.put(key, new ArrayList<>());
        }
        ArrayDeque<MethodKey> ready = new ArrayDeque<>();
        for (MethodKey caller : movable) {
            int dependencies = 0;
            for (MethodKey callee : references.get(caller).dependencies()) {
                if (callee.equals(caller)) {
                    continue;
                }
                // Intentionally count dependencies on pinned callees without recording a reverse edge,
                // so their callers never reach in-degree zero and stay on the primary class.
                dependencies++;
                if (movable.contains(callee)) {
                    callers.get(callee).add(caller);
                }
            }
            inDegree.put(caller, dependencies);
            if (dependencies == 0) {
                ready.addLast(caller);
            }
        }
        ArrayList<MethodKey> ordered = new ArrayList<>(movable.size());
        while (!ready.isEmpty()) {
            MethodKey current = ready.removeFirst();
            ordered.add(current);
            for (MethodKey caller : callers.get(current)) {
                if (inDegree.merge(caller, -1, Integer::sum) == 0) {
                    ready.addLast(caller);
                }
            }
        }
        return ordered;
    }

    private static boolean isAuthoredCandidate(MethodDefinition.Model method)
    {
        // Exclude synchronized methods because moving them would change the monitor from the primary class to the companion.
        return method.isStatic() &&
                method.access().contains(PRIVATE) &&
                !method.access().contains(SYNCHRONIZED);
    }

    private static boolean isMovable(
            MethodDefinition.Model method,
            ClassDesc logicalOwner,
            Set<MethodKey> candidates,
            LinkageContext linkage,
            CandidateReferences references)
    {
        return parameterSlots(method.methodType()) <= MAX_LINKED_METHOD_PARAMETER_SLOTS &&
                !requiresPrimaryClass(method.body(), logicalOwner, candidates, linkage) &&
                (!linkage.hiddenClass() || !references.logicalTypeOutsideCandidateCalls());
    }

    private static int parameterSlots(MethodTypeDesc methodType)
    {
        return methodType.parameterList().stream()
                .mapToInt(ExpressionPlanner::slotSize)
                .sum();
    }

    // Authored private static methods stay on the primary class when the class can reach them by name
    // (a caller-sensitive call) or through a direct method handle; generated helpers do not need this
    // check because nothing outside the compiler names them.
    private static PinnedAuthoredScanner scanPinnedAuthoredMethods(ClassModel definition, LinkageContext linkage)
    {
        PinnedAuthoredScanner scanner = new PinnedAuthoredScanner(definition.type(), linkage);
        for (MethodDefinition.Model method : definition.methods()) {
            if (scanner.pinAll) {
                break;
            }
            if (method.hasBody()) {
                scanner.visit(method.body());
            }
        }
        return scanner;
    }

    private static final class PinnedAuthoredScanner
    {
        private final ClassDesc logicalOwner;
        private final LinkageContext linkage;
        private final Set<MethodKey> pinnedMethods = new LinkedHashSet<>();
        private boolean pinAll;

        private PinnedAuthoredScanner(ClassDesc logicalOwner, LinkageContext linkage)
        {
            this.logicalOwner = requireNonNull(logicalOwner, "logicalOwner is null");
            this.linkage = requireNonNull(linkage, "linkage is null");
        }

        private void visit(CodeBlock block)
        {
            for (Statement statement : block.statements()) {
                if (pinAll) {
                    return;
                }
                visit(statement);
            }
        }

        private void visit(Statement statement)
        {
            if (pinAll) {
                return;
            }
            switch (statement) {
                case BytecodeExpression expression -> visit(expression);
                case Statements.Expression value -> visit(value.expression());
                case Statements.InitializedDeclaration value -> visit(value.initializer());
                case Statements.ConstructorInvocation value -> value.arguments().forEach(this::visit);
                case CodeBlock value -> visit(value);
                case IfStatement value -> {
                    IfStatement current = value;
                    while (true) {
                        visit(current.condition());
                        visit(current.ifTrue());
                        if (!current.hasElseIf()) {
                            visit(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visit(value.initializer());
                    visit(value.condition());
                    visit(value.update());
                    visit(value.body());
                }
                case WhileLoop value -> {
                    visit(value.condition());
                    visit(value.body());
                }
                case DoWhileLoop value -> {
                    visit(value.body());
                    visit(value.condition());
                }
                case SwitchStatement value -> {
                    visit(value.expression());
                    value.cases().forEach(caseValue -> visit(caseValue.body()));
                    visit(value.defaultCase());
                }
                case TryCatch value -> {
                    visit(value.tryBlock());
                    value.catches().forEach(catchClause -> visit(catchClause.body()));
                    value.finallyBlock().ifPresent(this::visit);
                }
                case LoopJump _,
                     Statements.Comment _,
                     Statements.Declaration _,
                     Statements.Jump _,
                     Statements.LabelBinding _ -> {}
            }
        }

        private void visit(BytecodeExpression expression)
        {
            if (pinAll) {
                return;
            }
            switch (expression) {
                case LocalValue _ -> {}
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    visit(expansion.setup());
                    visit(expansion.value());
                }
                case CoreExpression core -> {
                    ExpressionNode node = core.node();
                    switch (node) {
                        case ExpressionNode.DynamicConstant value -> checkConstant(value.constant());
                        case ExpressionNode.InvokeDynamic value -> {
                            checkConstant(value.callSite().bootstrapMethod());
                            for (ConstantDesc argument : value.callSite().bootstrapArgs()) {
                                checkConstant(argument);
                            }
                        }
                        case ExpressionNode.Invoke invoke -> {
                            if (isCallerSensitive(invoke, linkage)) {
                                pinAll = true;
                                return;
                            }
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
                             ExpressionNode.NewInstance _,
                             ExpressionNode.BoundConstant _,
                             ExpressionNode.PlaceholderConstant _,
                             ExpressionNode.BoundMethodHandleInvocation _,
                             ExpressionNode.PlaceholderHandleInvocation _,
                             ExpressionNode.LinkedMethodInvocation _,
                             ExpressionNode.SetVariable _,
                             ExpressionNode.Increment _,
                             ExpressionNode.Adapter _ -> {}
                    }
                    for (BytecodeExpression child : core.children()) {
                        if (pinAll) {
                            return;
                        }
                        visit(child);
                    }
                }
            }
        }

        private void checkConstant(ConstantDesc constant)
        {
            if (constant instanceof DirectMethodHandleDesc handle) {
                if (handle.owner().equals(logicalOwner)) {
                    pinnedMethods.add(new MethodKey(handle.methodName(), handle.invocationType()));
                }
            }
            else if (constant instanceof DynamicConstantDesc<?> dynamic) {
                checkConstant(dynamic.bootstrapMethod());
                for (ConstantDesc argument : dynamic.bootstrapArgsList()) {
                    checkConstant(argument);
                }
            }
        }
    }

    private static CandidateReferences candidateReferences(MethodDefinition.Model method, ClassDesc logicalOwner, Set<MethodKey> candidates)
    {
        CandidateReferenceScanner scanner = new CandidateReferenceScanner(logicalOwner, candidates);
        scanner.visit(method);
        return scanner.result();
    }

    private record CandidateReferences(Set<MethodKey> dependencies, boolean logicalTypeOutsideCandidateCalls)
    {
        private CandidateReferences
        {
            dependencies = Set.copyOf(requireNonNull(dependencies, "dependencies is null"));
        }
    }

    private static boolean requiresPrimaryClass(CodeBlock block, ClassDesc logicalOwner, Set<MethodKey> candidates, LinkageContext linkage)
    {
        return block.statements().stream().anyMatch(statement -> requiresPrimaryClass(statement, logicalOwner, candidates, linkage));
    }

    private static boolean requiresPrimaryClass(IfStatement value, ClassDesc logicalOwner, Set<MethodKey> candidates, LinkageContext linkage)
    {
        IfStatement current = value;
        while (true) {
            if (requiresPrimaryClass(current.condition(), logicalOwner, candidates, linkage) ||
                    requiresPrimaryClass(current.ifTrue(), logicalOwner, candidates, linkage)) {
                return true;
            }
            if (!current.hasElseIf()) {
                return requiresPrimaryClass(current.ifFalse(), logicalOwner, candidates, linkage);
            }
            current = current.elseIf();
        }
    }

    private static boolean requiresPrimaryClass(Statement statement, ClassDesc logicalOwner, Set<MethodKey> candidates, LinkageContext linkage)
    {
        return switch (statement) {
            case BytecodeExpression expression -> requiresPrimaryClass(expression, logicalOwner, candidates, linkage);
            case Statements.Expression value -> requiresPrimaryClass(value.expression(), logicalOwner, candidates, linkage);
            case Statements.InitializedDeclaration value -> requiresPrimaryClass(value.initializer(), logicalOwner, candidates, linkage);
            case Statements.ConstructorInvocation _ -> true;
            case TryCatch value -> requiresPrimaryClass(value.tryBlock(), logicalOwner, candidates, linkage) ||
                    value.catches().stream().anyMatch(catchClause -> requiresPrimaryClass(catchClause.body(), logicalOwner, candidates, linkage)) ||
                    value.finallyBlock().map(finallyBlock -> requiresPrimaryClass(finallyBlock, logicalOwner, candidates, linkage)).orElse(false);
            case CodeBlock value -> requiresPrimaryClass(value, logicalOwner, candidates, linkage);
            case IfStatement value -> requiresPrimaryClass(value, logicalOwner, candidates, linkage);
            case ForLoop value -> requiresPrimaryClass(value.initializer(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.condition(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.update(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.body(), logicalOwner, candidates, linkage);
            case WhileLoop value -> requiresPrimaryClass(value.condition(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.body(), logicalOwner, candidates, linkage);
            case DoWhileLoop value -> requiresPrimaryClass(value.body(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.condition(), logicalOwner, candidates, linkage);
            case SwitchStatement value -> requiresPrimaryClass(value.expression(), logicalOwner, candidates, linkage) || value.cases().stream().anyMatch(caseValue -> requiresPrimaryClass(caseValue.body(), logicalOwner, candidates, linkage)) || requiresPrimaryClass(value.defaultCase(), logicalOwner, candidates, linkage);
            case LoopJump _,
                 Statements.Comment _,
                 Statements.Declaration _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> false;
        };
    }

    private static boolean requiresPrimaryClass(BytecodeExpression expression, ClassDesc logicalOwner, Set<MethodKey> candidates, LinkageContext linkage)
    {
        return switch (expression) {
            case LocalValue _ -> false;
            case SyntheticExpression synthetic -> {
                ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                yield requiresPrimaryClass(expansion.setup(), logicalOwner, candidates, linkage) || requiresPrimaryClass(expansion.value(), logicalOwner, candidates, linkage);
            }
            case CoreExpression core -> {
                boolean sensitive = switch (core.node()) {
                    case ExpressionNode.FieldGet field -> field.owner().equals(logicalOwner) ||
                            !linkage.isAccessibleFieldFromCompanion(field.owner(), field.name(), field.type(), field.isStatic(), false, logicalOwner);
                    case ExpressionNode.FieldSet field -> field.owner().equals(logicalOwner) ||
                            !linkage.isAccessibleFieldFromCompanion(field.owner(), field.name(), field.fieldType(), field.isStatic(), true, logicalOwner);
                    case ExpressionNode.NewInstance instance -> instance.type().equals(logicalOwner) ||
                            !linkage.isAccessibleConstructorFromCompanion(instance.type(), instance.constructorType(), logicalOwner);
                    case ExpressionNode.DynamicConstant _,
                         ExpressionNode.InvokeDynamic _ -> true;
                    case ExpressionNode.Invoke invoke -> !isCandidateInvocation(invoke, logicalOwner, candidates) &&
                            (invoke.owner().equals(logicalOwner) ||
                                    invoke.kind() == ExpressionNode.InvocationKind.SPECIAL ||
                                    isCallerSensitive(invoke, linkage) ||
                                    !linkage.isAccessibleMethodFromCompanion(
                                            invoke.owner(),
                                            invoke.name(),
                                            invoke.methodType(),
                                            invoke.kind() == ExpressionNode.InvocationKind.STATIC,
                                            logicalOwner));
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
                         ExpressionNode.BoundConstant _,
                         ExpressionNode.PlaceholderConstant _,
                         ExpressionNode.BoundMethodHandleInvocation _,
                         ExpressionNode.PlaceholderHandleInvocation _,
                         ExpressionNode.LinkedMethodInvocation _,
                         ExpressionNode.SetVariable _,
                         ExpressionNode.Increment _,
                         ExpressionNode.Adapter _ -> false;
                };
                yield sensitive || core.children().stream().anyMatch(child -> requiresPrimaryClass(child, logicalOwner, candidates, linkage));
            }
        };
    }

    private static boolean isCandidateInvocation(ExpressionNode.Invoke invoke, ClassDesc logicalOwner, Set<MethodKey> candidates)
    {
        return invoke.kind() == ExpressionNode.InvocationKind.STATIC &&
                invoke.owner().equals(logicalOwner) &&
                candidates.contains(new MethodKey(invoke.name(), invoke.methodType()));
    }

    private static boolean isCallerSensitive(ExpressionNode.Invoke invoke, LinkageContext linkage)
    {
        return invoke.owner().equals(DescriptorUtils.classDesc(StackWalker.class)) ||
                (invoke.owner().equals(DescriptorUtils.classDesc(MethodHandles.class)) && invoke.name().equals("lookup")) ||
                linkage.isCallerSensitiveMethod(
                        invoke.owner(),
                        invoke.name(),
                        invoke.methodType(),
                        invoke.kind() == ExpressionNode.InvocationKind.STATIC);
    }

    private static final class CandidateReferenceScanner
    {
        private final ClassDesc logicalOwner;
        private final Set<MethodKey> candidates;
        private final Set<MethodKey> dependencies = new LinkedHashSet<>();
        private boolean logicalTypeOutsideCandidateCalls;

        private CandidateReferenceScanner(ClassDesc logicalOwner, Set<MethodKey> candidates)
        {
            this.logicalOwner = requireNonNull(logicalOwner, "logicalOwner is null");
            this.candidates = requireNonNull(candidates, "candidates is null");
        }

        private CandidateReferences result()
        {
            return new CandidateReferences(dependencies, logicalTypeOutsideCandidateCalls);
        }

        private void visit(MethodDefinition.Model method)
        {
            reference(method.methodType());
            method.exceptions().forEach(this::reference);
            if (method.signature().isPresent() ||
                    !method.visibleAnnotations().isEmpty() ||
                    !method.invisibleAnnotations().isEmpty() ||
                    method.parameterMetadata().stream().anyMatch(parameter -> !parameter.visibleAnnotations().isEmpty() || !parameter.invisibleAnnotations().isEmpty())) {
                logicalTypeOutsideCandidateCalls = true;
            }
            visit(method.body());
        }

        private void visit(CodeBlock block)
        {
            block.statements().forEach(this::visit);
        }

        private void visit(Statement statement)
        {
            switch (statement) {
                case BytecodeExpression expression -> visit(expression);
                case Statements.Expression value -> visit(value.expression());
                case Statements.Declaration value -> reference(value.variable().type());
                case Statements.InitializedDeclaration value -> {
                    reference(value.variable().type());
                    visit(value.initializer());
                }
                case Statements.ConstructorInvocation value -> {
                    reference(value.declaredOwner());
                    reference(value.constructorType());
                    value.arguments().forEach(this::visit);
                }
                case CodeBlock value -> visit(value);
                case IfStatement value -> {
                    IfStatement current = value;
                    while (true) {
                        visit(current.condition());
                        visit(current.ifTrue());
                        if (!current.hasElseIf()) {
                            visit(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visit(value.initializer());
                    visit(value.condition());
                    visit(value.update());
                    visit(value.body());
                }
                case WhileLoop value -> {
                    visit(value.condition());
                    visit(value.body());
                }
                case DoWhileLoop value -> {
                    visit(value.body());
                    visit(value.condition());
                }
                case SwitchStatement value -> {
                    visit(value.expression());
                    value.cases().forEach(caseValue -> visit(caseValue.body()));
                    visit(value.defaultCase());
                }
                case TryCatch value -> {
                    visit(value.tryBlock());
                    value.catches().forEach(catchClause -> {
                        reference(catchClause.exceptionType());
                        visit(catchClause.body());
                    });
                    value.finallyBlock().ifPresent(this::visit);
                }
                case LoopJump _,
                     Statements.Comment _,
                     Statements.Jump _,
                     Statements.LabelBinding _ -> {}
            }
        }

        private void visit(BytecodeExpression expression)
        {
            switch (expression) {
                case LocalValue local -> reference(local.type());
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    visit(expansion.setup());
                    visit(expansion.value());
                }
                case CoreExpression core -> {
                    ExpressionNode node = core.node();
                    reference(node.type());
                    switch (node) {
                        case ExpressionNode.Constant value -> {
                            if (value.value() instanceof ConstantDesc constant) {
                                reference(constant);
                            }
                        }
                        case ExpressionNode.InstanceOf value -> reference(value.testType());
                        case ExpressionNode.FieldGet value -> reference(value.owner());
                        case ExpressionNode.FieldSet value -> {
                            reference(value.owner());
                            reference(value.fieldType());
                        }
                        case ExpressionNode.Invoke value -> {
                            if (isCandidateInvocation(value, logicalOwner, candidates)) {
                                dependencies.add(new MethodKey(value.name(), value.methodType()));
                            }
                            else {
                                reference(value.owner());
                            }
                            reference(value.methodType());
                        }
                        case ExpressionNode.NewInstance value -> reference(value.constructorType());
                        case ExpressionNode.DynamicConstant value -> reference(value.constant());
                        case ExpressionNode.BoundMethodHandleInvocation value -> reference(value.methodType());
                        case ExpressionNode.PlaceholderHandleInvocation value -> reference(value.methodType());
                        case ExpressionNode.LinkedMethodInvocation value -> {
                            reference(value.method().owner());
                            reference(value.method().type());
                        }
                        case ExpressionNode.InvokeDynamic value -> {
                            reference(value.callSite().invocationType());
                            reference(value.callSite().bootstrapMethod());
                            Arrays.stream(value.callSite().bootstrapArgs()).forEach(this::reference);
                        }
                        case ExpressionNode.Binary _,
                             ExpressionNode.Unary _,
                             ExpressionNode.Cast _,
                             ExpressionNode.InlineIf _,
                             ExpressionNode.ArrayLength _,
                             ExpressionNode.ArrayGet _,
                             ExpressionNode.ArraySet _,
                             ExpressionNode.NewArray _,
                             ExpressionNode.BoundConstant _,
                             ExpressionNode.PlaceholderConstant _,
                             ExpressionNode.SetVariable _,
                             ExpressionNode.Increment _,
                             ExpressionNode.Adapter _ -> {}
                    }
                    core.children().forEach(this::visit);
                }
            }
        }

        private void reference(ConstantDesc constant)
        {
            logicalTypeOutsideCandidateCalls |= referencesLogicalType(constant, logicalOwner);
        }

        private void reference(MethodTypeDesc type)
        {
            logicalTypeOutsideCandidateCalls |= referencesLogicalType(type, logicalOwner);
        }

        private void reference(ClassDesc type)
        {
            logicalTypeOutsideCandidateCalls |= referencesLogicalType(type, logicalOwner);
        }
    }

    private static boolean referencesLogicalType(ConstantDesc constant, ClassDesc logicalOwner)
    {
        if (constant instanceof ClassDesc type) {
            return referencesLogicalType(type, logicalOwner);
        }
        if (constant instanceof MethodTypeDesc type) {
            return referencesLogicalType(type, logicalOwner);
        }
        if (constant instanceof DirectMethodHandleDesc handle) {
            return referencesLogicalType(handle.owner(), logicalOwner) || referencesLogicalType(handle.invocationType(), logicalOwner);
        }
        if (constant instanceof MethodHandleDesc handle && referencesLogicalType(handle.invocationType(), logicalOwner)) {
            return true;
        }
        if (constant instanceof DynamicConstantDesc<?> dynamic) {
            return referencesLogicalType(dynamic.constantType(), logicalOwner) ||
                    referencesLogicalType(dynamic.bootstrapMethod(), logicalOwner) ||
                    dynamic.bootstrapArgsList().stream().anyMatch(argument -> referencesLogicalType(argument, logicalOwner));
        }
        return false;
    }

    private static boolean referencesLogicalType(MethodTypeDesc type, ClassDesc logicalOwner)
    {
        return referencesLogicalType(type.returnType(), logicalOwner) || type.parameterList().stream().anyMatch(parameter -> referencesLogicalType(parameter, logicalOwner));
    }

    private static boolean referencesLogicalType(ClassDesc type, ClassDesc logicalOwner)
    {
        while (type.isArray()) {
            type = type.componentType();
        }
        return type.equals(logicalOwner);
    }

    private static ClassModel copy(ClassModel source, ClassDesc type, Set<AccessFlag> access, List<MethodDefinition.Model> methods)
    {
        return new ClassModel(
                access,
                type,
                source.superClass(),
                source.interfaces(),
                source.fields(),
                methods,
                source.kind(),
                source.recordComponents(),
                source.signature(),
                source.sourceFile(),
                source.visibleAnnotations(),
                source.invisibleAnnotations());
    }

    private static int classConstantPoolSlots(ClassModel definition)
    {
        int slots = 0;
        for (FieldDefinition field : definition.fields()) {
            slots += 1;
            if (field.constantValue().isPresent()) {
                slots += constantValueSlots(field.constantValue().orElseThrow());
            }
            if (field.signature().isPresent()) {
                slots += 1;
            }
        }
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                slots += methodDeclarationSlots(method);
            }
        }
        return slots;
    }

    private static int methodDeclarationSlots(MethodDefinition.Model method)
    {
        return 1 + (method.signature().isPresent() ? 1 : 0);
    }

    private static int constantValueSlots(Object value)
    {
        return switch (value) {
            case Long _,
                 Double _,
                 String _ -> 2;
            default -> 1;
        };
    }

    private static boolean exceedsConstantPoolSlotUpperBound(ClassModel definition, int limit)
    {
        SlotUpperBoundCounter counter = new SlotUpperBoundCounter(limit, classConstantPoolSlots(definition));
        if (counter.exceeded()) {
            return true;
        }
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                continue;
            }
            counter.add(methodDeclarationSlots(method));
            if (counter.exceeded()) {
                return true;
            }
            counter.visit(method.body());
            if (counter.exceeded()) {
                return true;
            }
        }
        return false;
    }

    private static Map<MethodKey, Integer> perMethodConstantPoolSlots(ClassModel definition)
    {
        LinkedHashMap<MethodKey, Integer> perMethodSlots = new LinkedHashMap<>();
        ConstantPoolSlotCounter counter = new ConstantPoolSlotCounter(definition);
        for (MethodDefinition.Model method : definition.methods()) {
            if (method.hasBody()) {
                counter.reset();
                counter.visit(method.body());
                int methodSlots = methodDeclarationSlots(method) + counter.slots;
                perMethodSlots.put(MethodKey.of(method), methodSlots);
            }
        }
        return perMethodSlots;
    }

    private static int classWideConstantPoolSlots(ClassModel definition)
    {
        int slots = classConstantPoolSlots(definition);
        ConstantPoolSlotCounter counter = new ConstantPoolSlotCounter(definition);
        for (MethodDefinition.Model method : definition.methods()) {
            if (method.hasBody()) {
                slots += methodDeclarationSlots(method);
                counter.visit(method.body());
            }
        }
        return slots + counter.slots;
    }

    private static final class SlotUpperBoundCounter
    {
        private final long limit;
        private long slots;

        private SlotUpperBoundCounter(int limit, int initialSlots)
        {
            this.limit = limit;
            this.slots = initialSlots;
        }

        private boolean exceeded()
        {
            return slots > limit;
        }

        private void add(int weight)
        {
            slots += weight;
        }

        private void visit(List<? extends Statement> statements)
        {
            for (int index = 0; index < statements.size() && slots <= limit; index++) {
                visit(statements.get(index));
            }
        }

        private void visit(Statement statement)
        {
            if (slots > limit) {
                return;
            }
            switch (statement) {
                case BytecodeExpression expression -> visit(expression);
                case Statements.Expression value -> visit(value.expression());
                case Statements.InitializedDeclaration value -> visit(value.initializer());
                case Statements.ConstructorInvocation value -> {
                    slots += 3;
                    visit(value.arguments());
                }
                case CodeBlock value -> visit(value.statements());
                case IfStatement value -> {
                    IfStatement current = value;
                    while (slots <= limit) {
                        visit(current.condition());
                        visit(current.ifTrue());
                        if (!current.hasElseIf()) {
                            visit(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visit(value.initializer());
                    visit(value.condition());
                    visit(value.update());
                    visit(value.body());
                }
                case WhileLoop value -> {
                    visit(value.condition());
                    visit(value.body());
                }
                case DoWhileLoop value -> {
                    visit(value.body());
                    visit(value.condition());
                }
                case SwitchStatement value -> {
                    visit(value.expression());
                    for (SwitchStatement.Case caseValue : value.cases()) {
                        if (slots > limit) {
                            return;
                        }
                        visit(caseValue.body());
                    }
                    visit(value.defaultCase());
                }
                case TryCatch value -> {
                    visit(value.tryBlock());
                    for (TryCatch.CatchClause catchClause : value.catches()) {
                        if (slots > limit) {
                            return;
                        }
                        slots += 2;
                        visit(catchClause.body());
                    }
                    if (slots <= limit && value.finallyBlock().isPresent()) {
                        visit(value.finallyBlock().orElseThrow());
                    }
                }
                case LoopJump _,
                     Statements.Comment _,
                     Statements.Declaration _,
                     Statements.Jump _,
                     Statements.LabelBinding _ -> {}
            }
        }

        private void visit(BytecodeExpression expression)
        {
            if (slots > limit) {
                return;
            }
            switch (expression) {
                case LocalValue _ -> {}
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    visit(expansion.setup());
                    visit(expansion.value());
                }
                case CoreExpression core -> {
                    switch (core.node()) {
                        case ExpressionNode.Constant constant -> slots += ConstantPoolSlotCounter.loadableConstantSlots(constant.value());
                        case ExpressionNode.DynamicConstant _,
                             ExpressionNode.BoundConstant _,
                             ExpressionNode.PlaceholderConstant _,
                             ExpressionNode.BoundMethodHandleInvocation _,
                             ExpressionNode.PlaceholderHandleInvocation _,
                             ExpressionNode.InvokeDynamic _ -> slots += 2;
                        case ExpressionNode.LinkedMethodInvocation _ -> slots += 5;
                        case ExpressionNode.FieldGet _,
                             ExpressionNode.FieldSet _,
                             ExpressionNode.Invoke _,
                             ExpressionNode.NewInstance _ -> slots += 3;
                        case ExpressionNode.Cast cast -> {
                            if (!cast.type().isPrimitive()) {
                                slots += 2;
                            }
                        }
                        case ExpressionNode.InstanceOf _ -> slots += 2;
                        case ExpressionNode.NewArray newArray -> {
                            if (!newArray.type().componentType().isPrimitive()) {
                                slots += 2;
                            }
                        }
                        case ExpressionNode.Binary _,
                             ExpressionNode.Unary _,
                             ExpressionNode.InlineIf _,
                             ExpressionNode.ArrayLength _,
                             ExpressionNode.ArrayGet _,
                             ExpressionNode.ArraySet _,
                             ExpressionNode.SetVariable _,
                             ExpressionNode.Increment _,
                             ExpressionNode.Adapter _ -> {}
                    }
                    visit(core.children());
                }
            }
        }
    }

    private static final class ConstantPoolSlotCounter
    {
        private final ClassModel definition;
        private final Set<Object> distinctConstants = new HashSet<>();
        private final Set<MemberKey> distinctMembers = new HashSet<>();
        private final Set<CompiledUnit.LinkedMethod> distinctLinkedMethods = new HashSet<>();
        private int slots;

        private ConstantPoolSlotCounter(ClassModel definition)
        {
            this.definition = definition;
        }

        private void reset()
        {
            distinctConstants.clear();
            distinctMembers.clear();
            distinctLinkedMethods.clear();
            slots = 0;
        }

        private void visit(List<? extends Statement> statements)
        {
            for (int index = 0; index < statements.size(); index++) {
                visit(statements.get(index));
            }
        }

        private void visit(Statement statement)
        {
            switch (statement) {
                case BytecodeExpression expression -> visit(expression);
                case Statements.Expression value -> visit(value.expression());
                case Statements.InitializedDeclaration value -> visit(value.initializer());
                case Statements.ConstructorInvocation value -> {
                    ClassDesc owner = value.declaredOwner() != null
                            ? value.declaredOwner()
                            : (value.target() == Statements.ConstructorTarget.THIS ? definition.type() : definition.superClass());
                    recordMember(owner, "<init>", value.constructorType());
                    visit(value.arguments());
                }
                case CodeBlock value -> visit(value.statements());
                case IfStatement value -> {
                    IfStatement current = value;
                    while (true) {
                        visit(current.condition());
                        visit(current.ifTrue());
                        if (!current.hasElseIf()) {
                            visit(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visit(value.initializer());
                    visit(value.condition());
                    visit(value.update());
                    visit(value.body());
                }
                case WhileLoop value -> {
                    visit(value.condition());
                    visit(value.body());
                }
                case DoWhileLoop value -> {
                    visit(value.body());
                    visit(value.condition());
                }
                case SwitchStatement value -> {
                    visit(value.expression());
                    value.cases().forEach(caseValue -> visit(caseValue.body()));
                    visit(value.defaultCase());
                }
                case TryCatch value -> {
                    visit(value.tryBlock());
                    value.catches().forEach(catchClause -> {
                        recordConstant(catchClause.exceptionType());
                        visit(catchClause.body());
                    });
                    value.finallyBlock().ifPresent(this::visit);
                }
                case LoopJump _,
                     Statements.Comment _,
                     Statements.Declaration _,
                     Statements.Jump _,
                     Statements.LabelBinding _ -> {}
            }
        }

        private void visit(BytecodeExpression expression)
        {
            switch (expression) {
                case LocalValue _ -> {}
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    visit(expansion.setup());
                    visit(expansion.value());
                }
                case CoreExpression core -> {
                    switch (core.node()) {
                        case ExpressionNode.Constant constant -> recordConstant(constant.value());
                        case ExpressionNode.DynamicConstant _,
                             ExpressionNode.BoundConstant _,
                             ExpressionNode.PlaceholderConstant _,
                             ExpressionNode.BoundMethodHandleInvocation _,
                             ExpressionNode.PlaceholderHandleInvocation _,
                             ExpressionNode.InvokeDynamic _ -> slots += 2;
                        case ExpressionNode.LinkedMethodInvocation linked -> {
                            if (distinctLinkedMethods.add(linked.method())) {
                                slots += 2;
                            }
                            recordMember(CD_MethodHandle, "invokeExact", linked.method().type());
                        }
                        case ExpressionNode.FieldGet field -> recordMember(field.owner(), field.name(), field.type());
                        case ExpressionNode.FieldSet field -> recordMember(field.owner(), field.name(), field.fieldType());
                        case ExpressionNode.Invoke invoke -> recordMember(invoke.owner(), invoke.name(), invoke.methodType());
                        case ExpressionNode.NewInstance instance -> recordMember(instance.type(), "<init>", instance.constructorType());
                        case ExpressionNode.Cast cast -> {
                            if (!cast.type().isPrimitive()) {
                                recordConstant(cast.type());
                            }
                        }
                        case ExpressionNode.InstanceOf instanceOf -> recordConstant(instanceOf.testType());
                        case ExpressionNode.NewArray newArray -> {
                            ClassDesc componentType = newArray.type().componentType();
                            if (!componentType.isPrimitive()) {
                                recordConstant(componentType);
                            }
                        }
                        case ExpressionNode.Binary _,
                             ExpressionNode.Unary _,
                             ExpressionNode.InlineIf _,
                             ExpressionNode.ArrayLength _,
                             ExpressionNode.ArrayGet _,
                             ExpressionNode.ArraySet _,
                             ExpressionNode.SetVariable _,
                             ExpressionNode.Increment _,
                             ExpressionNode.Adapter _ -> {}
                    }
                    visit(core.children());
                }
            }
        }

        private void recordConstant(Object value)
        {
            int weight = loadableConstantSlots(value);
            if (weight <= 0) {
                return;
            }
            // The JDK constant pool does not deduplicate Float/Double NaN entries.
            if ((value instanceof Float floatValue && Float.isNaN(floatValue)) ||
                    (value instanceof Double doubleValue && Double.isNaN(doubleValue)) ||
                    distinctConstants.add(value)) {
                slots += weight;
            }
        }

        private void recordMember(ClassDesc owner, String name, Object descriptor)
        {
            if (distinctMembers.add(new MemberKey(owner, name, descriptor))) {
                slots += 3;
            }
        }

        private static int loadableConstantSlots(Object value)
        {
            return switch (value) {
                case null -> 0;
                case Boolean _ -> 0;
                case Integer intValue -> (intValue >= Short.MIN_VALUE && intValue <= Short.MAX_VALUE) ? 0 : 1;
                case Float floatValue -> (Float.floatToRawIntBits(floatValue) == 0 || floatValue == 1.0f || floatValue == 2.0f) ? 0 : 1;
                case Long longValue -> (longValue == 0L || longValue == 1L) ? 0 : 2;
                case Double doubleValue -> (Double.doubleToRawLongBits(doubleValue) == 0L || doubleValue == 1.0d) ? 0 : 2;
                // Strings, ClassDescs, and other loadable constants occupy two entries (e.g. String + Utf8).
                default -> 2;
            };
        }
    }

    private record MemberKey(ClassDesc owner, String name, Object descriptor) {}

    static void collectReferencedGeneratedTypes(ClassModel definition, Set<ClassDesc> target)
    {
        ReservedTypeScanner scanner = new ReservedTypeScanner(target);
        scanner.visit(definition);
    }

    private static final class ReservedTypeScanner
    {
        private final Set<ClassDesc> reserved;

        private ReservedTypeScanner(Set<ClassDesc> reserved)
        {
            this.reserved = reserved;
        }

        private void visit(ClassModel definition)
        {
            recordType(definition.superClass());
            definition.interfaces().forEach(this::recordType);
            definition.signature().ifPresent(this::visitClassSignature);
            definition.visibleAnnotations().forEach(this::visitAnnotation);
            definition.invisibleAnnotations().forEach(this::visitAnnotation);
            for (FieldDefinition field : definition.fields()) {
                recordType(field.type());
                field.signature().ifPresent(this::visitSignature);
                field.visibleAnnotations().forEach(this::visitAnnotation);
                field.invisibleAnnotations().forEach(this::visitAnnotation);
            }
            for (RecordComponentDefinition component : definition.recordComponents()) {
                recordType(component.type());
                component.signature().ifPresent(this::visitSignature);
                component.visibleAnnotations().forEach(this::visitAnnotation);
                component.invisibleAnnotations().forEach(this::visitAnnotation);
            }
            for (MethodDefinition.Model method : definition.methods()) {
                recordMethodType(method.methodType());
                method.exceptions().forEach(this::recordType);
                method.signature().ifPresent(this::visitMethodSignature);
                method.visibleAnnotations().forEach(this::visitAnnotation);
                method.invisibleAnnotations().forEach(this::visitAnnotation);
                method.parameterMetadata().forEach(parameter -> {
                    parameter.visibleAnnotations().forEach(this::visitAnnotation);
                    parameter.invisibleAnnotations().forEach(this::visitAnnotation);
                });
                if (method.hasBody()) {
                    visit(method.body());
                }
            }
        }

        private void visit(CodeBlock block)
        {
            block.statements().forEach(this::visit);
        }

        private void visit(Statement statement)
        {
            switch (statement) {
                case BytecodeExpression expression -> visit(expression);
                case Statements.Expression value -> visit(value.expression());
                case Statements.Declaration value -> recordType(value.variable().type());
                case Statements.InitializedDeclaration value -> {
                    recordType(value.variable().type());
                    visit(value.initializer());
                }
                case Statements.ConstructorInvocation value -> {
                    if (value.declaredOwner() != null) {
                        recordType(value.declaredOwner());
                    }
                    recordMethodType(value.constructorType());
                    value.arguments().forEach(this::visit);
                }
                case CodeBlock value -> visit(value);
                case IfStatement value -> {
                    IfStatement current = value;
                    while (true) {
                        visit(current.condition());
                        visit(current.ifTrue());
                        if (!current.hasElseIf()) {
                            visit(current.ifFalse());
                            break;
                        }
                        current = current.elseIf();
                    }
                }
                case ForLoop value -> {
                    visit(value.initializer());
                    visit(value.condition());
                    visit(value.update());
                    visit(value.body());
                }
                case WhileLoop value -> {
                    visit(value.condition());
                    visit(value.body());
                }
                case DoWhileLoop value -> {
                    visit(value.body());
                    visit(value.condition());
                }
                case SwitchStatement value -> {
                    visit(value.expression());
                    value.cases().forEach(caseValue -> visit(caseValue.body()));
                    visit(value.defaultCase());
                }
                case TryCatch value -> {
                    visit(value.tryBlock());
                    value.catches().forEach(catchClause -> {
                        recordType(catchClause.exceptionType());
                        visit(catchClause.body());
                    });
                    value.finallyBlock().ifPresent(this::visit);
                }
                case LoopJump _,
                     Statements.Comment _,
                     Statements.Jump _,
                     Statements.LabelBinding _ -> {}
            }
        }

        private void visit(BytecodeExpression expression)
        {
            switch (expression) {
                case LocalValue local -> recordType(local.type());
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    visit(expansion.setup());
                    visit(expansion.value());
                }
                case CoreExpression core -> {
                    ExpressionNode node = core.node();
                    recordType(node.type());
                    switch (node) {
                        case ExpressionNode.Constant value -> {
                            if (value.value() instanceof ConstantDesc constant) {
                                recordConstant(constant);
                            }
                        }
                        case ExpressionNode.InstanceOf value -> recordType(value.testType());
                        case ExpressionNode.FieldGet value -> recordType(value.owner());
                        case ExpressionNode.FieldSet value -> {
                            recordType(value.owner());
                            recordType(value.fieldType());
                        }
                        case ExpressionNode.Invoke value -> {
                            recordType(value.owner());
                            recordMethodType(value.methodType());
                        }
                        case ExpressionNode.NewInstance value -> recordMethodType(value.constructorType());
                        case ExpressionNode.DynamicConstant value -> recordConstant(value.constant());
                        case ExpressionNode.BoundMethodHandleInvocation value -> recordMethodType(value.methodType());
                        case ExpressionNode.PlaceholderHandleInvocation value -> recordMethodType(value.methodType());
                        case ExpressionNode.LinkedMethodInvocation value -> {
                            recordType(value.method().owner());
                            recordMethodType(value.method().type());
                        }
                        case ExpressionNode.InvokeDynamic value -> {
                            recordMethodType(value.callSite().invocationType());
                            recordConstant(value.callSite().bootstrapMethod());
                            Arrays.stream(value.callSite().bootstrapArgs()).forEach(this::recordConstant);
                        }
                        case ExpressionNode.Binary _,
                             ExpressionNode.Unary _,
                             ExpressionNode.Cast _,
                             ExpressionNode.InlineIf _,
                             ExpressionNode.ArrayLength _,
                             ExpressionNode.ArrayGet _,
                             ExpressionNode.ArraySet _,
                             ExpressionNode.NewArray _,
                             ExpressionNode.BoundConstant _,
                             ExpressionNode.PlaceholderConstant _,
                             ExpressionNode.SetVariable _,
                             ExpressionNode.Increment _,
                             ExpressionNode.Adapter _ -> {}
                    }
                    core.children().forEach(this::visit);
                }
            }
        }

        private void visitClassSignature(ClassSignature signature)
        {
            signature.typeParameters().forEach(this::visitTypeParam);
            visitSignature(signature.superclassSignature());
            signature.superinterfaceSignatures().forEach(this::visitSignature);
        }

        private void visitMethodSignature(MethodSignature signature)
        {
            signature.typeParameters().forEach(this::visitTypeParam);
            signature.arguments().forEach(this::visitSignature);
            visitSignature(signature.result());
            signature.throwableSignatures().forEach(this::visitSignature);
        }

        private void visitTypeParam(Signature.TypeParam param)
        {
            param.classBound().ifPresent(this::visitSignature);
            param.interfaceBounds().forEach(this::visitSignature);
        }

        private void visitSignature(Signature signature)
        {
            switch (signature) {
                case Signature.ClassTypeSig classType -> {
                    recordType(classType.classDesc());
                    classType.outerType().ifPresent(this::visitSignature);
                    for (Signature.TypeArg typeArg : classType.typeArgs()) {
                        switch (typeArg) {
                            case Signature.TypeArg.Bounded bounded -> visitSignature(bounded.boundType());
                            case Signature.TypeArg.Unbounded _ -> {}
                        }
                    }
                }
                case Signature.ArrayTypeSig arrayType -> visitSignature(arrayType.componentSignature());
                case Signature.BaseTypeSig _,
                     Signature.TypeVarSig _ -> {}
            }
        }

        private void visitAnnotation(Annotation annotation)
        {
            recordType(annotation.classSymbol());
            for (AnnotationElement element : annotation.elements()) {
                visitAnnotationValue(element.value());
            }
        }

        private void visitAnnotationValue(AnnotationValue value)
        {
            switch (value) {
                case AnnotationValue.OfClass ofClass -> recordType(ofClass.classSymbol());
                case AnnotationValue.OfEnum ofEnum -> recordType(ofEnum.classSymbol());
                case AnnotationValue.OfAnnotation ofAnnotation -> visitAnnotation(ofAnnotation.annotation());
                case AnnotationValue.OfArray ofArray -> ofArray.values().forEach(this::visitAnnotationValue);
                case AnnotationValue.OfConstant _ -> {}
            }
        }

        private void recordConstant(ConstantDesc constant)
        {
            if (constant instanceof ClassDesc type) {
                recordType(type);
            }
            else if (constant instanceof MethodTypeDesc type) {
                recordMethodType(type);
            }
            else if (constant instanceof DirectMethodHandleDesc handle) {
                recordType(handle.owner());
                recordMethodType(handle.invocationType());
            }
            else if (constant instanceof MethodHandleDesc handle) {
                recordMethodType(handle.invocationType());
            }
            // AsTypeMethodHandleDesc implements both MethodHandleDesc and DynamicConstantDesc,
            // so inspect DynamicConstantDesc independently to reach the adapted target handle.
            if (constant instanceof DynamicConstantDesc<?> dynamic) {
                recordType(dynamic.constantType());
                recordConstant(dynamic.bootstrapMethod());
                dynamic.bootstrapArgsList().forEach(this::recordConstant);
            }
        }

        private void recordMethodType(MethodTypeDesc type)
        {
            recordType(type.returnType());
            type.parameterList().forEach(this::recordType);
        }

        private void recordType(ClassDesc type)
        {
            while (type.isArray()) {
                type = type.componentType();
            }
            if (!type.isPrimitive() && type.displayName().contains("$Generated")) {
                reserved.add(type);
            }
        }
    }

    private static ClassDesc auxiliaryType(ClassDesc primary, int index)
    {
        String packageName = primary.packageName();
        String simpleName = primary.displayName() + "$Generated" + index;
        return ClassDesc.of(packageName.isEmpty() ? simpleName : packageName + "." + simpleName);
    }

    private record MethodKey(String name, MethodTypeDesc type)
    {
        private static MethodKey of(MethodDefinition.Model method)
        {
            return new MethodKey(method.name(), method.methodType());
        }
    }
}
