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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.airlift.classfile.CoreExpression.LOCAL_ESTIMATE;
import static io.airlift.classfile.CoreExpression.NODE_ESTIMATE;
import static io.airlift.classfile.HelperNames.sanitize;
import static io.airlift.classfile.Identity.different;
import static io.airlift.classfile.Identity.same;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.lang.reflect.AccessFlag.SYNTHETIC;
import static java.util.Objects.requireNonNull;

final class ExpressionPlanner
{
    static final int IF_CLAUSE_ESTIMATE = 12;

    private ExpressionPlanner() {}

    static Result plan(ClassModel definition, CompilationPolicy policy, boolean hiddenClass)
    {
        requireNonNull(definition, "definition is null");
        requireNonNull(policy, "policy is null");
        Planner planner = new Planner(definition, Math.max(32, policy.targetMethodCodeLimit() / 2), hiddenClass);
        ArrayList<MethodDefinition.Model> methods = new ArrayList<>(definition.methods().size());
        boolean changed = false;
        for (MethodDefinition.Model method : definition.methods()) {
            MethodDefinition.Model rewritten = planner.method(method);
            methods.add(rewritten);
            changed |= different(rewritten, method);
        }
        if (!changed && planner.helpers.isEmpty()) {
            return new Result(definition, List.of(), Set.copyOf(planner.lambdaImplementations));
        }
        ArrayList<MethodDefinition.Model> physicalMethods = new ArrayList<>(methods.size() + planner.helpers.size());
        physicalMethods.addAll(methods);
        physicalMethods.addAll(planner.helpers);
        ClassModel physical = new ClassModel(
                definition.access(),
                definition.type(),
                definition.superClass(),
                definition.interfaces(),
                definition.fields(),
                physicalMethods,
                definition.kind(),
                definition.recordComponents(),
                definition.signature(),
                definition.sourceFile(),
                definition.visibleAnnotations(),
                definition.invisibleAnnotations());
        return new Result(physical, List.copyOf(planner.names), Set.copyOf(planner.lambdaImplementations));
    }

    record Result(ClassModel model, List<String> generatedMethods, Set<HiddenClassLinkage.MethodReference> lambdaImplementations) {}

    private static final class Planner
    {
        private final ClassDesc owner;
        private final int expressionBudget;
        private final boolean hiddenClass;
        private final ArrayList<MethodDefinition.Model> helpers = new ArrayList<>();
        private final ArrayList<String> names = new ArrayList<>();
        private final Set<HiddenClassLinkage.MethodReference> lambdaImplementations = new LinkedHashSet<>();
        private final HelperNames helperNames;
        private String logicalMethod;
        private Optional<Variable> logicalReceiver = Optional.empty();
        private int remainingBudget;

        private Planner(ClassModel definition, int expressionBudget, boolean hiddenClass)
        {
            this.owner = definition.type();
            this.expressionBudget = expressionBudget;
            this.hiddenClass = hiddenClass;
            helperNames = new HelperNames(definition);
        }

        private MethodDefinition.Model method(MethodDefinition.Model method)
        {
            if (!method.hasBody() || method.isClassInitializer() || fitsBudget(method.body())) {
                return method;
            }
            logicalMethod = sanitize(method.name());
            logicalReceiver = method.receiver();
            CodeBlock body = block(method.body());
            if (body == method.body()) {
                return method;
            }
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

        // Planning leaves a statement unchanged when it has no synthetic expression to snapshot
        // and its whole estimate is within the budget, because then no expression in it can be
        // extracted. Hidden invokedynamic sites still need a visit to record lambda implementations.
        private boolean fitsBudget(Statement statement)
        {
            remainingBudget = expressionBudget;
            return fits(statement);
        }

        // Keep statement costs in sync with estimate(Statement) and collectMetrics(Statement, MetricsCounter).
        private boolean fits(Statement statement)
        {
            return switch (statement) {
                case BytecodeExpression expression -> fits(expression);
                case Statements.Expression expression -> fits(expression.expression());
                case Statements.InitializedDeclaration declaration -> consume(4) && fits(declaration.initializer());
                case Statements.Declaration _,
                     Statements.Comment _,
                     Statements.LabelBinding _ -> true;
                case CodeBlock block -> fits(block.statements());
                case IfStatement value -> fits(value);
                case ForLoop value -> consume(16) && fits(value.initializer()) && fits(value.condition()) && fits(value.update()) && fits(value.body());
                case WhileLoop value -> consume(12) && fits(value.condition()) && fits(value.body());
                case DoWhileLoop value -> consume(12) && fits(value.condition()) && fits(value.body());
                case SwitchStatement value -> {
                    if (!consume(ClassCompiler.estimateSwitchOverhead(value)) || !fits(value.expression())) {
                        yield false;
                    }
                    for (SwitchStatement.Case caseValue : value.cases()) {
                        if (!fits(caseValue.body())) {
                            yield false;
                        }
                    }
                    yield fits(value.defaultCase());
                }
                case TryCatch value -> {
                    if (!consume(24) || !fits(value.tryBlock())) {
                        yield false;
                    }
                    for (TryCatch.CatchClause catchClause : value.catches()) {
                        if (!fits(catchClause.body())) {
                            yield false;
                        }
                    }
                    yield value.finallyBlock().isEmpty() || fits(value.finallyBlock().orElseThrow());
                }
                case LoopJump _,
                     Statements.Jump _ -> consume(8);
                case Statements.ConstructorInvocation invocation -> consume(8) && fits(invocation.arguments());
            };
        }

        private boolean fits(IfStatement value)
        {
            IfStatement current = value;
            while (true) {
                if (!consume(IF_CLAUSE_ESTIMATE) || !fits(current.condition()) || !fits(current.ifTrue())) {
                    return false;
                }
                if (!current.hasElseIf()) {
                    return fits(current.ifFalse());
                }
                current = current.elseIf();
            }
        }

        private boolean fits(List<? extends Statement> statements)
        {
            for (int index = 0; index < statements.size(); index++) {
                if (!fits(statements.get(index))) {
                    return false;
                }
            }
            return true;
        }

        private boolean fits(BytecodeExpression expression)
        {
            return switch (expression) {
                case LocalValue _ -> consume(LOCAL_ESTIMATE);
                case SyntheticExpression _ -> false;
                case CoreExpression core -> !requiresVisit(core) && consume(core.estimate());
            };
        }

        private boolean requiresVisit(CoreExpression expression)
        {
            return expression.hasSynthetic() || (hiddenClass && expression.hasInvokeDynamic());
        }

        private boolean consume(int estimate)
        {
            remainingBudget -= estimate;
            return remainingBudget >= 0;
        }

        private CodeBlock block(CodeBlock block)
        {
            List<Statement> statements = block.statements();
            ArrayList<Statement> rewrittenStatements = null;
            for (int index = 0; index < statements.size(); index++) {
                Statement statement = statements.get(index);
                Statement rewritten = statement(statement);
                if (rewrittenStatements == null && different(rewritten, statement)) {
                    rewrittenStatements = new ArrayList<>(statements.size());
                    rewrittenStatements.addAll(statements.subList(0, index));
                }
                if (rewrittenStatements != null) {
                    rewrittenStatements.add(rewritten);
                }
            }
            return rewrittenStatements == null ? block : block.withStatements(rewrittenStatements);
        }

        private Statement statement(Statement statement)
        {
            return switch (statement) {
                case BytecodeExpression expression -> expression(expression, false);
                case Statements.Expression expression -> {
                    BytecodeExpression rewritten = expression(expression.expression(), false);
                    yield same(rewritten, expression.expression()) ? expression : new Statements.Expression(rewritten);
                }
                case Statements.InitializedDeclaration declaration -> {
                    BytecodeExpression initializer = expression(declaration.initializer(), false);
                    yield same(initializer, declaration.initializer()) ? declaration : new Statements.InitializedDeclaration(declaration.variable(), initializer);
                }
                case CodeBlock nested -> block(nested);
                case DoWhileLoop loop -> loop.rewrite(expression(loop.condition(), false), block(loop.body()));
                case ForLoop loop -> loop.rewrite(block(loop.initializer()), expression(loop.condition(), false), block(loop.update()), block(loop.body()));
                case IfStatement ifStatement -> IfStatement.rewriteChain(
                        ifStatement,
                        condition -> expression(condition, false),
                        this::block);
                case LoopJump jump -> jump;
                case SwitchStatement switchStatement -> switchStatement.rewrite(
                        expression(switchStatement.expression(), false),
                        switchStatement.cases().stream()
                                .map(caseValue -> new SwitchStatement.Case(caseValue.key(), block(caseValue.body())))
                                .toList(),
                        block(switchStatement.defaultCase()));
                case TryCatch tryCatch -> tryCatch.rewrite(
                        block(tryCatch.tryBlock()),
                        tryCatch.catches().stream()
                                .map(catchClause -> new TryCatch.CatchClause(catchClause.exceptionType(), catchClause.variable(), block(catchClause.body())))
                                .toList(),
                        tryCatch.finallyBlock().map(this::block));
                case WhileLoop loop -> loop.rewrite(expression(loop.condition(), false), block(loop.body()));
                case Statements.Comment comment -> comment;
                case Statements.ConstructorInvocation invocation -> {
                    ArrayList<BytecodeExpression> arguments = new ArrayList<>(invocation.arguments().size());
                    boolean changed = false;
                    for (BytecodeExpression argument : invocation.arguments()) {
                        BytecodeExpression rewritten = expression(argument, false);
                        arguments.add(rewritten);
                        changed |= different(rewritten, argument);
                    }
                    yield changed ? new Statements.ConstructorInvocation(
                            invocation.target(),
                            invocation.declaredOwner(),
                            invocation.constructorType(),
                            arguments) : invocation;
                }
                case Statements.Declaration declaration -> declaration;
                case Statements.Jump jump -> jump;
                case Statements.LabelBinding binding -> binding;
            };
        }

        private BytecodeExpression expression(BytecodeExpression expression, boolean conditional)
        {
            if (fitsBudget(expression)) {
                return expression;
            }
            return planExpression(expression, conditional).expression();
        }

        private PlannedExpression planExpression(BytecodeExpression expression, boolean conditional)
        {
            ArrayDeque<ExpressionFrame> pending = new ArrayDeque<>();
            pending.push(new ExpressionFrame(expression, conditional));
            PlannedExpression completed = null;
            while (!pending.isEmpty()) {
                ExpressionFrame frame = pending.peek();
                if (completed != null) {
                    frame.acceptChild(completed);
                    completed = null;
                }

                if (frame.expression instanceof LocalValue) {
                    pending.pop();
                    completed = new PlannedExpression(frame.expression, LOCAL_ESTIMATE, false);
                    continue;
                }
                if (frame.expression instanceof SyntheticExpression synthetic) {
                    pending.pop();
                    ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                    if (!plan.value().type().equals(synthetic.type())) {
                        throw new CompilationException("Synthetic expression expansion has type %s but declared %s: %s"
                                .formatted(plan.value().type().displayName(), synthetic.type().displayName(), synthetic));
                    }
                    CodeBlock setup = block(plan.setup());
                    PlannedExpression value = planExpression(plan.value(), frame.conditional);
                    completed = new PlannedExpression(
                            new SnapshotExpression(synthetic.type(), setup, value.expression(), synthetic.toString()),
                            estimate(setup) + value.estimate(),
                            !setup.isEmpty() || value.setupConstrained());
                    continue;
                }

                CoreExpression core = (CoreExpression) frame.expression;
                ExpressionNode node = core.node();
                if (frame.nextChild == 0 && hiddenClass && node instanceof ExpressionNode.InvokeDynamic invokeDynamic) {
                    HiddenClassLinkage.implementationMethod(invokeDynamic.callSite(), owner).ifPresent(lambdaImplementations::add);
                }
                if (frame.nextChild < core.children().size()) {
                    BytecodeExpression child = core.children().get(frame.nextChild);
                    if (child instanceof LocalValue) {
                        frame.acceptUnchangedChild(LOCAL_ESTIMATE);
                    }
                    else if (child instanceof CoreExpression subtree && subtree.estimate() <= expressionBudget && !requiresVisit(subtree)) {
                        frame.acceptUnchangedChild(subtree.estimate());
                    }
                    else {
                        pending.push(new ExpressionFrame(child, conditionalChild(node, child)));
                    }
                    continue;
                }

                BytecodeExpression rewritten = core;
                if (frame.rewrittenChildren != null) {
                    Iterator<BytecodeExpression> children = frame.rewrittenChildren.iterator();
                    node = rewriteChildren(node, _ -> children.next());
                    rewritten = new CoreExpression(node);
                }
                int estimate = frame.estimate;
                if (estimate > expressionBudget && !frame.setupConstrained && isExtractionCandidate(node)) {
                    rewritten = extract(rewritten, frame.conditional);
                    estimate = estimate(rewritten);
                }
                pending.pop();
                completed = new PlannedExpression(rewritten, estimate, frame.setupConstrained);
            }
            return requireNonNull(completed, "expression plan is null");
        }

        private static final class ExpressionFrame
        {
            private final BytecodeExpression expression;
            private final boolean conditional;
            private int nextChild;
            private int estimate = NODE_ESTIMATE;
            private boolean setupConstrained;
            private List<BytecodeExpression> rewrittenChildren;

            private ExpressionFrame(BytecodeExpression expression, boolean conditional)
            {
                this.expression = expression;
                this.conditional = conditional;
            }

            private void acceptUnchangedChild(int childEstimate)
            {
                nextChild++;
                estimate += childEstimate;
            }

            private void acceptChild(PlannedExpression child)
            {
                // A large expression usually splits at only a few nodes. Keep the original
                // children until a rewrite actually changes one of them.
                List<BytecodeExpression> children = ((CoreExpression) expression).children();
                if (different(children.get(nextChild), child.expression())) {
                    if (rewrittenChildren == null) {
                        rewrittenChildren = new ArrayList<>(children);
                    }
                    rewrittenChildren.set(nextChild, child.expression());
                }
                nextChild++;
                estimate += child.estimate();
                setupConstrained |= child.setupConstrained();
            }
        }

        private record PlannedExpression(BytecodeExpression expression, int estimate, boolean setupConstrained) {}

        private BytecodeExpression extract(BytecodeExpression expression, boolean conditional)
        {
            LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
            collectLocals(expression, locals::add, Collections.newSetFromMap(new IdentityHashMap<>()));
            Optional<Variable> helperReceiver = hiddenClass
                    ? logicalReceiver.filter(receiver -> locals.stream().anyMatch(local -> same(local, receiver)))
                    : Optional.empty();
            if (hiddenClass && (referencesOwner(expression.type()) || locals.stream().anyMatch(local -> referencesOwner(local.type()) && !isReceiver(local, helperReceiver)))) {
                return expression;
            }
            int slots = locals.stream().mapToInt(local -> slotSize(local.type())).sum();
            if (slots > 255) {
                return expression;
            }

            String name = helperNames.next(logicalMethod, "expression");
            ArrayList<Parameter> parameters = new ArrayList<>(locals.size());
            IdentityHashMap<LocalValue, BytecodeExpression> replacements = new IdentityHashMap<>();
            HashSet<String> usedNames = new HashSet<>();
            for (LocalValue local : locals) {
                if (isReceiver(local, helperReceiver)) {
                    continue;
                }
                String baseName = local.name().equals("this") ? "receiver" : sanitize(local.name());
                String parameterName = baseName;
                if (!usedNames.add(parameterName)) {
                    int suffix = 2;
                    while (!usedNames.add(baseName + suffix)) {
                        suffix++;
                    }
                    parameterName = baseName + suffix;
                }
                Parameter parameter = Parameter.arg(parameterName, local.type());
                parameters.add(parameter);
                replacements.put(local, parameter);
            }

            MethodDefinition helper = new MethodDefinition(owner, name, expression.type(), parameters);
            if (helperReceiver.isPresent()) {
                helper.access(PRIVATE, SYNTHETIC);
                replacements.put(helperReceiver.orElseThrow(), helper.thisVariable());
            }
            else {
                helper.access(PRIVATE, STATIC, SYNTHETIC);
            }
            helper.comment((conditional ? "conditional " : "") + "expression extracted from " + logicalMethod);
            helper.body().ret(rewrite(expression, replacements::get));
            helpers.add(helper.build());
            this.names.add(name);
            BytecodeExpression[] arguments = locals.stream()
                    .filter(local -> !isReceiver(local, helperReceiver))
                    .toArray(BytecodeExpression[]::new);
            if (helperReceiver.isPresent()) {
                return helperReceiver.orElseThrow().invokeSpecial(owner, name, helper.methodType(), arguments);
            }
            return BytecodeExpressions.invokeStatic(owner, name, helper.methodType(), arguments);
        }

        private static boolean isReceiver(LocalValue local, Optional<Variable> receiver)
        {
            return receiver.filter(value -> same(local, value)).isPresent();
        }

        private boolean referencesOwner(ClassDesc type)
        {
            while (type.isArray()) {
                type = type.componentType();
            }
            return type.equals(owner);
        }
    }

    private record SnapshotExpression(ClassDesc type, CodeBlock setup, BytecodeExpression value, String rendering)
            implements SyntheticExpression
    {
        private SnapshotExpression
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

    private static boolean conditionalChild(ExpressionNode parent, BytecodeExpression child)
    {
        return switch (parent) {
            case ExpressionNode.Binary binary -> (binary.operator().equals("&&") || binary.operator().equals("||")) && same(child, binary.right());
            case ExpressionNode.InlineIf inlineIf -> same(child, inlineIf.ifTrue()) || same(child, inlineIf.ifFalse());
            case ExpressionNode.Constant _,
                 ExpressionNode.Unary _,
                 ExpressionNode.Cast _,
                 ExpressionNode.InstanceOf _,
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
                 ExpressionNode.Increment _,
                 ExpressionNode.Adapter _ -> false;
        };
    }

    private static boolean isExtractionCandidate(ExpressionNode node)
    {
        return !node.type().equals(CD_void) && switch (node) {
            case ExpressionNode.Constant _,
                 ExpressionNode.DynamicConstant _,
                 ExpressionNode.BoundConstant _,
                 ExpressionNode.PlaceholderConstant _,
                 ExpressionNode.SetVariable _,
                 ExpressionNode.Increment _,
                 ExpressionNode.Adapter _ -> false;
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
                 ExpressionNode.InvokeDynamic _ -> true;
            case ExpressionNode.BoundMethodHandleInvocation _,
                 ExpressionNode.PlaceholderHandleInvocation _ -> false;
        };
    }

    static int estimate(BytecodeExpression expression)
    {
        if (expression instanceof LocalValue) {
            return LOCAL_ESTIMATE;
        }
        if (expression instanceof CoreExpression core && !core.hasSynthetic()) {
            return core.estimate();
        }
        int estimate = 0;
        ArrayDeque<BytecodeExpression> pending = new ArrayDeque<>();
        pending.push(expression);
        while (!pending.isEmpty()) {
            switch (pending.pop()) {
                case LocalValue _ -> estimate += LOCAL_ESTIMATE;
                case SyntheticExpression synthetic -> {
                    ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                    estimate += estimate(expansion.setup());
                    pending.push(expansion.value());
                }
                case CoreExpression core when !core.hasSynthetic() -> estimate += core.estimate();
                case CoreExpression core -> {
                    estimate += NODE_ESTIMATE;
                    for (BytecodeExpression child : core.children()) {
                        pending.push(child);
                    }
                }
            }
        }
        return estimate;
    }

    static int estimate(CodeBlock block)
    {
        int estimate = 0;
        for (Statement statement : block.statements()) {
            estimate += estimate(statement);
        }
        return estimate;
    }

    private static int estimate(IfStatement value)
    {
        int total = 0;
        IfStatement current = value;
        while (true) {
            total += IF_CLAUSE_ESTIMATE + estimate(current.condition()) + estimate(current.ifTrue());
            if (!current.hasElseIf()) {
                return total + estimate(current.ifFalse());
            }
            current = current.elseIf();
        }
    }

    static int estimate(Statement statement)
    {
        return switch (statement) {
            case BytecodeExpression expression -> estimate(expression);
            case Statements.Expression expression -> estimate(expression.expression());
            case Statements.InitializedDeclaration declaration -> 4 + estimate(declaration.initializer());
            case Statements.Declaration _,
                 Statements.Comment _,
                 Statements.LabelBinding _ -> 0;
            case CodeBlock block -> estimate(block);
            case IfStatement value -> estimate(value);
            case ForLoop value -> 16 + estimate(value.initializer()) + estimate(value.condition()) + estimate(value.update()) + estimate(value.body());
            case WhileLoop value -> 12 + estimate(value.condition()) + estimate(value.body());
            case DoWhileLoop value -> 12 + estimate(value.condition()) + estimate(value.body());
            case SwitchStatement value -> ClassCompiler.estimateSwitchOverhead(value) +
                    estimate(value.expression()) +
                    value.cases().stream().mapToInt(item -> estimate(item.body())).sum() +
                    estimate(value.defaultCase());
            case TryCatch value -> 24 + estimate(value.tryBlock()) + value.catches().stream().mapToInt(item -> estimate(item.body())).sum() + value.finallyBlock().map(ExpressionPlanner::estimate).orElse(0);
            case LoopJump _,
                 Statements.Jump _ -> 8;
            case Statements.ConstructorInvocation invocation -> 8 + invocation.arguments().stream().mapToInt(ExpressionPlanner::estimate).sum();
        };
    }

    static Metrics metrics(Statement statement)
    {
        MetricsCounter counter = new MetricsCounter();
        collectMetrics(statement, counter);
        return new Metrics(counter.estimate, counter.invocations, counter.hasSynthetic);
    }

    private static void collectMetrics(Statement statement, MetricsCounter counter)
    {
        switch (statement) {
            case BytecodeExpression expression -> collectMetrics(expression, counter);
            case Statements.Expression expression -> collectMetrics(expression.expression(), counter);
            case Statements.InitializedDeclaration declaration -> {
                counter.estimate += 4;
                collectMetrics(declaration.initializer(), counter);
            }
            case Statements.Declaration _,
                 Statements.Comment _,
                 Statements.LabelBinding _ -> {}
            case CodeBlock block -> block.statements().forEach(child -> collectMetrics(child, counter));
            case IfStatement value -> {
                IfStatement current = value;
                while (true) {
                    counter.estimate += IF_CLAUSE_ESTIMATE;
                    collectMetrics(current.condition(), counter);
                    collectMetrics(current.ifTrue(), counter);
                    if (!current.hasElseIf()) {
                        collectMetrics(current.ifFalse(), counter);
                        break;
                    }
                    current = current.elseIf();
                }
            }
            case ForLoop value -> {
                counter.estimate += 16;
                collectMetrics(value.initializer(), counter);
                collectMetrics(value.condition(), counter);
                collectMetrics(value.update(), counter);
                collectMetrics(value.body(), counter);
            }
            case WhileLoop value -> {
                counter.estimate += 12;
                collectMetrics(value.condition(), counter);
                collectMetrics(value.body(), counter);
            }
            case DoWhileLoop value -> {
                counter.estimate += 12;
                collectMetrics(value.condition(), counter);
                collectMetrics(value.body(), counter);
            }
            case SwitchStatement value -> {
                counter.estimate += ClassCompiler.estimateSwitchOverhead(value);
                collectMetrics(value.expression(), counter);
                value.cases().forEach(item -> collectMetrics(item.body(), counter));
                collectMetrics(value.defaultCase(), counter);
            }
            case TryCatch value -> {
                counter.estimate += 24;
                collectMetrics(value.tryBlock(), counter);
                value.catches().forEach(item -> collectMetrics(item.body(), counter));
                value.finallyBlock().ifPresent(block -> collectMetrics(block, counter));
            }
            case LoopJump _,
                 Statements.Jump _ -> counter.estimate += 8;
            case Statements.ConstructorInvocation invocation -> {
                counter.estimate += 8;
                counter.invocations++;
                invocation.arguments().forEach(argument -> collectMetrics(argument, counter));
            }
        }
    }

    private static void collectMetrics(BytecodeExpression expression, MetricsCounter counter)
    {
        switch (expression) {
            case LocalValue _ -> counter.estimate += LOCAL_ESTIMATE;
            case SyntheticExpression synthetic -> {
                ExpressionPlan expansion = synthetic.expansion(ExpansionContext.INSTANCE);
                counter.hasSynthetic = true;
                collectMetrics(expansion.setup(), counter);
                collectMetrics(expansion.value(), counter);
            }
            case CoreExpression core when !core.hasSynthetic() -> {
                counter.estimate += core.estimate();
                counter.invocations += core.invocations();
            }
            case CoreExpression core -> {
                counter.estimate += NODE_ESTIMATE;
                if (core.isInvocation()) {
                    counter.invocations++;
                }
                core.children().forEach(child -> collectMetrics(child, counter));
            }
        }
    }

    record Metrics(int estimate, int invocations, boolean hasSynthetic) {}

    private static final class MetricsCounter
    {
        private int estimate;
        private int invocations;
        private boolean hasSynthetic;
    }

    static List<LocalValue> locals(BytecodeExpression expression)
    {
        LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
        collectLocals(expression, locals::add, Collections.newSetFromMap(new IdentityHashMap<>()));
        return List.copyOf(locals);
    }

    static List<LocalValue> locals(Statement statement)
    {
        LinkedHashSet<LocalValue> locals = new LinkedHashSet<>();
        collectLocals(statement, locals::add, Collections.newSetFromMap(new IdentityHashMap<>()));
        return List.copyOf(locals);
    }

    static boolean canRewriteValue(BytecodeExpression expression)
    {
        if (expression instanceof LocalValue || (expression instanceof CoreExpression core && !core.hasSynthetic())) {
            return true;
        }
        ArrayDeque<BytecodeExpression> pending = new ArrayDeque<>();
        pending.push(requireNonNull(expression, "expression is null"));
        while (!pending.isEmpty()) {
            switch (pending.pop()) {
                case LocalValue _ -> {}
                case CoreExpression core -> {
                    if (core.hasSynthetic()) {
                        core.children().forEach(pending::push);
                    }
                }
                case SyntheticExpression synthetic -> {
                    ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                    if (!plan.setup().isEmpty()) {
                        return false;
                    }
                    pending.push(plan.value());
                }
            }
        }
        return true;
    }

    static Map<LocalValue, Integer> lastUses(List<Statement> statements)
    {
        Map<LocalValue, Integer> lastUses = new IdentityHashMap<>(statements.size() / 2);
        Set<SyntheticExpression> active = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int index = 0; index < statements.size(); index++) {
            int position = index;
            collectLocals(statements.get(index), local -> lastUses.put(local, position), active);
        }
        return lastUses;
    }

    static void collectLocals(List<CodeBlock> blocks, Set<LocalValue> locals)
    {
        Set<SyntheticExpression> active = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CodeBlock block : blocks) {
            collectLocals(block, locals::add, active);
        }
    }

    private static void collectLocals(BytecodeExpression expression, Consumer<LocalValue> locals, Set<SyntheticExpression> active)
    {
        switch (expression) {
            case LocalValue local -> locals.accept(local);
            case CoreExpression core -> {
                if (core.mayReferenceLocals()) {
                    core.children().forEach(child -> collectLocals(child, locals, active));
                }
            }
            case SyntheticExpression synthetic -> {
                if (!active.add(synthetic)) {
                    throw new CompilationException("Recursive synthetic expression: " + synthetic);
                }
                try {
                    ExpressionPlan plan = synthetic.expansion(ExpansionContext.INSTANCE);
                    plan.setup().statements().forEach(statement -> collectLocals(statement, locals, active));
                    collectLocals(plan.value(), locals, active);
                }
                finally {
                    active.remove(synthetic);
                }
            }
        }
    }

    private static void collectLocals(Statement statement, Consumer<LocalValue> locals, Set<SyntheticExpression> active)
    {
        switch (statement) {
            case BytecodeExpression expression -> collectLocals(expression, locals, active);
            case Statements.Expression expression -> collectLocals(expression.expression(), locals, active);
            case Statements.InitializedDeclaration declaration -> collectLocals(declaration.initializer(), locals, active);
            case Statements.Declaration _,
                 Statements.Comment _,
                 LoopJump _,
                 Statements.Jump _,
                 Statements.LabelBinding _ -> {}
            case CodeBlock block -> block.statements().forEach(item -> collectLocals(item, locals, active));
            case IfStatement value -> {
                IfStatement current = value;
                while (true) {
                    collectLocals(current.condition(), locals, active);
                    collectLocals(current.ifTrue(), locals, active);
                    if (!current.hasElseIf()) {
                        collectLocals(current.ifFalse(), locals, active);
                        break;
                    }
                    current = current.elseIf();
                }
            }
            case ForLoop value -> {
                collectLocals(value.initializer(), locals, active);
                collectLocals(value.condition(), locals, active);
                collectLocals(value.update(), locals, active);
                collectLocals(value.body(), locals, active);
            }
            case WhileLoop value -> {
                collectLocals(value.condition(), locals, active);
                collectLocals(value.body(), locals, active);
            }
            case DoWhileLoop value -> {
                collectLocals(value.body(), locals, active);
                collectLocals(value.condition(), locals, active);
            }
            case SwitchStatement value -> {
                collectLocals(value.expression(), locals, active);
                value.cases().forEach(item -> collectLocals(item.body(), locals, active));
                collectLocals(value.defaultCase(), locals, active);
            }
            case TryCatch value -> {
                collectLocals(value.tryBlock(), locals, active);
                value.catches().forEach(item -> collectLocals(item.body(), locals, active));
                value.finallyBlock().ifPresent(item -> collectLocals(item, locals, active));
            }
            case Statements.ConstructorInvocation invocation -> invocation.arguments().forEach(item -> collectLocals(item, locals, active));
        }
    }

    static BytecodeExpression rewrite(BytecodeExpression expression, Function<LocalValue, BytecodeExpression> replacements)
    {
        return switch (expression) {
            case LocalValue local -> requireNonNull(replacements.apply(local), () -> "No helper parameter for " + local.name());
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = synthetic.expansion(ExpansionContext.INSTANCE);
                if (!plan.setup().isEmpty()) {
                    throw new IllegalArgumentException("Synthetic setup cannot be moved into a value helper: " + synthetic);
                }
                yield rewrite(plan.value(), replacements);
            }
            case CoreExpression core -> !core.mayReferenceLocals() ? core : new CoreExpression(rewriteChildren(core.node(), child -> rewrite(child, replacements)));
        };
    }

    static CodeBlock rewrite(CodeBlock block, Function<LocalValue, BytecodeExpression> replacements)
    {
        if (block.isEmpty()) {
            return block;
        }
        ArrayList<Statement> statements = new ArrayList<>(block.statements().size());
        for (Statement statement : block.statements()) {
            statements.add(rewrite(statement, replacements));
        }
        return block.withStatements(statements);
    }

    private static Statement rewrite(Statement statement, Function<LocalValue, BytecodeExpression> replacements)
    {
        return switch (statement) {
            case BytecodeExpression expression -> rewriteBlockExpression(expression, replacements);
            case Statements.Expression expression -> new Statements.Expression(rewriteBlockExpression(expression.expression(), replacements));
            case Statements.InitializedDeclaration declaration -> new Statements.InitializedDeclaration(declaration.variable(), rewriteBlockExpression(declaration.initializer(), replacements));
            case CodeBlock block -> rewrite(block, replacements);
            case IfStatement value -> IfStatement.rewriteChain(
                    value,
                    condition -> rewriteBlockExpression(condition, replacements),
                    block -> rewrite(block, replacements));
            case ForLoop value -> value.rewrite(
                    rewrite(value.initializer(), replacements),
                    rewriteBlockExpression(value.condition(), replacements),
                    rewrite(value.update(), replacements),
                    rewrite(value.body(), replacements));
            case WhileLoop value -> value.rewrite(
                    rewriteBlockExpression(value.condition(), replacements),
                    rewrite(value.body(), replacements));
            case DoWhileLoop value -> value.rewrite(
                    rewriteBlockExpression(value.condition(), replacements),
                    rewrite(value.body(), replacements));
            case SwitchStatement value -> value.rewrite(
                    rewriteBlockExpression(value.expression(), replacements),
                    value.cases().stream()
                            .map(caseValue -> new SwitchStatement.Case(caseValue.key(), rewrite(caseValue.body(), replacements)))
                            .toList(),
                    rewrite(value.defaultCase(), replacements));
            case TryCatch value -> value.rewrite(
                    rewrite(value.tryBlock(), replacements),
                    value.catches().stream()
                            .map(catchClause -> new TryCatch.CatchClause(
                                    catchClause.exceptionType(),
                                    catchClause.variable(),
                                    rewrite(catchClause.body(), replacements)))
                            .toList(),
                    value.finallyBlock().map(finallyBlock -> rewrite(finallyBlock, replacements)));
            case Statements.ConstructorInvocation value -> new Statements.ConstructorInvocation(
                    value.target(),
                    value.declaredOwner(),
                    value.constructorType(),
                    value.arguments().stream().map(argument -> rewriteBlockExpression(argument, replacements)).toList());
            case Statements.Comment value -> value;
            case Statements.Declaration value -> value;
            case LoopJump value -> value;
            case Statements.Jump value -> value;
            case Statements.LabelBinding value -> value;
        };
    }

    private static BytecodeExpression rewriteBlockExpression(BytecodeExpression expression, Function<LocalValue, BytecodeExpression> replacements)
    {
        return switch (expression) {
            case LocalValue local -> requireNonNull(replacements.apply(local), () -> "No helper parameter for " + local.name());
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                yield new SnapshotExpression(
                        synthetic.type(),
                        rewrite(plan.setup(), replacements),
                        rewriteBlockExpression(plan.value(), replacements),
                        synthetic.toString());
            }
            case CoreExpression core -> !core.mayReferenceLocals() ? core : new CoreExpression(rewriteChildren(core.node(), child -> rewriteBlockExpression(child, replacements)));
        };
    }

    static ExpressionNode rewriteChildren(ExpressionNode node, Function<BytecodeExpression, BytecodeExpression> rewrite)
    {
        return switch (node) {
            case ExpressionNode.Constant value -> value;
            case ExpressionNode.Binary value -> new ExpressionNode.Binary(value.type(), value.operator(), rewrite.apply(value.left()), rewrite.apply(value.right()));
            case ExpressionNode.Unary value -> new ExpressionNode.Unary(value.type(), value.prefix(), rewrite.apply(value.value()));
            case ExpressionNode.Cast value -> new ExpressionNode.Cast(value.type(), rewrite.apply(value.value()));
            case ExpressionNode.InstanceOf value -> new ExpressionNode.InstanceOf(rewrite.apply(value.value()), value.testType());
            case ExpressionNode.InlineIf value -> new ExpressionNode.InlineIf(value.type(), rewrite.apply(value.condition()), rewrite.apply(value.ifTrue()), rewrite.apply(value.ifFalse()));
            case ExpressionNode.ArrayLength value -> new ExpressionNode.ArrayLength(rewrite.apply(value.array()));
            case ExpressionNode.ArrayGet value -> new ExpressionNode.ArrayGet(value.type(), rewrite.apply(value.array()), rewrite.apply(value.index()));
            case ExpressionNode.ArraySet value -> new ExpressionNode.ArraySet(value.type(), rewrite.apply(value.array()), rewrite.apply(value.index()), rewrite.apply(value.value()));
            case ExpressionNode.NewArray value -> new ExpressionNode.NewArray(value.type(), value.length() == null ? null : rewrite.apply(value.length()), value.elements().stream().map(rewrite).toList());
            case ExpressionNode.FieldGet value -> new ExpressionNode.FieldGet(value.type(), value.isStatic() ? null : rewrite.apply(value.target()), value.owner(), value.name(), value.isStatic());
            case ExpressionNode.FieldSet value -> new ExpressionNode.FieldSet(value.type(), value.isStatic() ? null : rewrite.apply(value.target()), value.owner(), value.name(), value.fieldType(), rewrite.apply(value.value()), value.isStatic());
            case ExpressionNode.Invoke value -> new ExpressionNode.Invoke(value.type(), value.kind(), value.kind() == ExpressionNode.InvocationKind.STATIC ? null : rewrite.apply(value.target()), value.owner(), value.name(), value.methodType(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.NewInstance value -> new ExpressionNode.NewInstance(value.type(), value.constructorType(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.DynamicConstant value -> value;
            case ExpressionNode.BoundConstant value -> value;
            case ExpressionNode.BoundMethodHandleInvocation value -> new ExpressionNode.BoundMethodHandleInvocation(value.type(), value.handle(), value.methodType(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.PlaceholderConstant value -> value;
            case ExpressionNode.PlaceholderHandleInvocation value -> new ExpressionNode.PlaceholderHandleInvocation(value.type(), value.placeholder(), value.methodType(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.LinkedMethodInvocation value -> new ExpressionNode.LinkedMethodInvocation(value.type(), value.method(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.InvokeDynamic value -> new ExpressionNode.InvokeDynamic(value.type(), value.callSite(), value.arguments().stream().map(rewrite).toList());
            case ExpressionNode.SetVariable value -> {
                BytecodeExpression target = requireNonNull(rewrite.apply(value.variable()), () -> "No helper local for " + value.variable().name());
                if (!(target instanceof Variable variable)) {
                    throw new IllegalArgumentException("Assignment target was not mapped to a helper variable: " + value.variable().name());
                }
                yield new ExpressionNode.SetVariable(value.type(), variable, rewrite.apply(value.value()));
            }
            case ExpressionNode.Increment value -> {
                BytecodeExpression target = requireNonNull(rewrite.apply(value.variable()), () -> "No helper local for " + value.variable().name());
                if (!(target instanceof Variable variable)) {
                    throw new IllegalArgumentException("Increment target was not mapped to a helper variable: " + value.variable().name());
                }
                yield new ExpressionNode.Increment(value.type(), variable);
            }
            case ExpressionNode.Adapter value -> new ExpressionNode.Adapter(value.type(), value.keyword(), rewrite.apply(value.value()));
        };
    }

    static int slotSize(ClassDesc type)
    {
        return type.descriptorString().equals("J") || type.descriptorString().equals("D") ? 2 : 1;
    }
}
