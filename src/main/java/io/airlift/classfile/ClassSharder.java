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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    private static final int MAX_CONSTANT_REFERENCES_PER_CLASS = 20_000;
    // Linked companion calls invoke a MethodHandle, which consumes one of the 255 JVM argument slots.
    private static final int MAX_LINKED_METHOD_PARAMETER_SLOTS = 254;

    private ClassSharder() {}

    static Result shard(ClassModel definition, Set<String> generatedMethods, LinkageContext linkage)
    {
        requireNonNull(generatedMethods, "generatedMethods is null");
        requireNonNull(linkage, "linkage is null");
        boolean hasAnyCandidate = false;
        for (MethodDefinition.Model method : definition.methods()) {
            if (method.hasBody() && (generatedMethods.contains(method.name()) || isAuthoredCandidate(method))) {
                hasAnyCandidate = true;
                break;
            }
        }
        if (!hasAnyCandidate) {
            return new Result(definition, List.of());
        }

        LinkedHashMap<MethodKey, Integer> constantCounts = new LinkedHashMap<>();
        int generatedCount = 0;
        int totalConstantReferences = 0;
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                continue;
            }
            int methodConstants = constantReferences(method);
            totalConstantReferences += methodConstants;
            if (generatedMethods.contains(method.name())) {
                generatedCount++;
                constantCounts.put(MethodKey.of(method), methodConstants);
            }
            else if (isAuthoredCandidate(method)) {
                constantCounts.put(MethodKey.of(method), methodConstants);
            }
        }
        boolean generatedCountExceeded = generatedCount > MAX_HELPERS_PER_CLASS;
        boolean constantPressureExceeded = totalConstantReferences > MAX_CONSTANT_REFERENCES_PER_CLASS;
        if (!generatedCountExceeded && !constantPressureExceeded) {
            return new Result(definition, List.of());
        }

        LinkedHashMap<MethodKey, MethodDefinition.Model> candidateByKey = new LinkedHashMap<>();
        boolean hasAuthoredCandidates = false;
        for (MethodDefinition.Model method : definition.methods()) {
            if (!method.hasBody()) {
                continue;
            }
            if (generatedMethods.contains(method.name())) {
                candidateByKey.put(MethodKey.of(method), method);
            }
            else if (constantPressureExceeded && isAuthoredCandidate(method)) {
                candidateByKey.put(MethodKey.of(method), method);
                hasAuthoredCandidates = true;
            }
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
            return new Result(definition, List.of());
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
        int movedConstants = orderedMovable.stream().mapToInt(constantCounts::get).sum();
        boolean relievesHelperCount = generatedCountExceeded &&
                orderedMovable.stream().anyMatch(key -> generatedMethods.contains(key.name()));
        boolean relievesConstantPressure = constantPressureExceeded && movedConstants > 0;
        if (!relievesHelperCount && !relievesConstantPressure) {
            return new Result(definition, List.of());
        }

        LinkedHashMap<MethodKey, ClassDesc> placements = new LinkedHashMap<>();
        ArrayList<List<MethodKey>> groups = new ArrayList<>();
        ArrayList<MethodKey> group = new ArrayList<>(MAX_HELPERS_PER_CLASS);
        int groupConstants = 0;
        for (MethodKey key : orderedMovable) {
            int methodConstants = constantCounts.get(key);
            if (!group.isEmpty() && (group.size() == MAX_HELPERS_PER_CLASS || groupConstants + methodConstants > MAX_CONSTANT_REFERENCES_PER_CLASS)) {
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

        for (int index = 0; index < groups.size(); index++) {
            ClassDesc owner = auxiliaryType(definition.type(), index + 1);
            groups.get(index).forEach(key -> placements.put(key, owner));
        }

        List<MethodDefinition.Model> primaryMethods = definition.methods().stream()
                .filter(method -> !placements.containsKey(MethodKey.of(method)))
                .map(method -> rewrite(method, definition.type(), definition.type(), placements, method.access()))
                .toList();
        ClassModel primary = copy(definition, definition.type(), definition.access(), primaryMethods);

        ArrayList<ClassModel> auxiliaries = new ArrayList<>(groups.size());
        for (int index = 0; index < groups.size(); index++) {
            ClassDesc owner = auxiliaryType(definition.type(), index + 1);
            List<MethodDefinition.Model> methods = groups.get(index).stream()
                    .map(candidateByKey::get)
                    .map(method -> rewrite(method, definition.type(), owner, placements, Set.of(PUBLIC, STATIC, SYNTHETIC)))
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
        return new Result(primary, auxiliaries);
    }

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
                    visit(value.condition());
                    visit(value.ifTrue());
                    visit(value.ifFalse());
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
                    for (BytecodeExpression child : node.children()) {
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
            case IfStatement value -> requiresPrimaryClass(value.condition(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.ifTrue(), logicalOwner, candidates, linkage) || requiresPrimaryClass(value.ifFalse(), logicalOwner, candidates, linkage);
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
                yield sensitive || core.node().children().stream().anyMatch(child -> requiresPrimaryClass(child, logicalOwner, candidates, linkage));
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
                    visit(value.condition());
                    visit(value.ifTrue());
                    visit(value.ifFalse());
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
                    node.children().forEach(this::visit);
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
        if (constant instanceof MethodHandleDesc handle) {
            return referencesLogicalType(handle.invocationType(), logicalOwner);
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

    private static int constantReferences(MethodDefinition.Model method)
    {
        return constantReferences(method.body());
    }

    private static int constantReferences(CodeBlock block)
    {
        return block.statements().stream().mapToInt(ClassSharder::constantReferences).sum();
    }

    private static int constantReferences(Statement statement)
    {
        return switch (statement) {
            case BytecodeExpression expression -> constantReferences(expression);
            case Statements.Expression value -> constantReferences(value.expression());
            case Statements.InitializedDeclaration value -> constantReferences(value.initializer());
            case Statements.ConstructorInvocation value -> value.arguments().stream().mapToInt(ClassSharder::constantReferences).sum();
            case CodeBlock value -> constantReferences(value);
            case IfStatement value -> constantReferences(value.condition()) + constantReferences(value.ifTrue()) + constantReferences(value.ifFalse());
            case ForLoop value -> constantReferences(value.initializer()) + constantReferences(value.condition()) + constantReferences(value.update()) + constantReferences(value.body());
            case WhileLoop value -> constantReferences(value.condition()) + constantReferences(value.body());
            case DoWhileLoop value -> constantReferences(value.body()) + constantReferences(value.condition());
            case SwitchStatement value -> constantReferences(value.expression()) + value.cases().stream().mapToInt(caseValue -> constantReferences(caseValue.body())).sum() + constantReferences(value.defaultCase());
            case TryCatch value -> constantReferences(value.tryBlock()) + value.catches().stream().mapToInt(catchClause -> constantReferences(catchClause.body())).sum() + value.finallyBlock().map(ClassSharder::constantReferences).orElse(0);
            case LoopJump _,
                 Statements.Comment _,
                 Statements.Declaration _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> 0;
        };
    }

    private static int constantReferences(BytecodeExpression expression)
    {
        return switch (expression) {
            case LocalValue _ -> 0;
            case SyntheticExpression synthetic -> {
                ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                yield constantReferences(expansion.setup()) + constantReferences(expansion.value());
            }
            case CoreExpression core -> (switch (core.node()) {
                case ExpressionNode.Constant _,
                     ExpressionNode.DynamicConstant _,
                     ExpressionNode.BoundConstant _,
                     ExpressionNode.PlaceholderConstant _,
                     ExpressionNode.BoundMethodHandleInvocation _,
                     ExpressionNode.PlaceholderHandleInvocation _ -> 1;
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
                     ExpressionNode.LinkedMethodInvocation _,
                     ExpressionNode.InvokeDynamic _,
                     ExpressionNode.SetVariable _,
                     ExpressionNode.Increment _,
                     ExpressionNode.Adapter _ -> 0;
            }) + core.node().children().stream().mapToInt(ClassSharder::constantReferences).sum();
        };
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
