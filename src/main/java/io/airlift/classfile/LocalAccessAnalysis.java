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

import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static io.airlift.classfile.Identity.same;
import static io.airlift.classfile.StatementPlanner.endsAbruptly;
import static io.airlift.classfile.StatementPlanner.jumpsOut;
import static java.util.Objects.requireNonNull;

// Unified abrupt-aware local-variable access analysis supporting liveness, definite-write, and
// incoming-value checks in single-variable or batched multi-variable passes over an AST.
final class LocalAccessAnalysis
{
    private static final int[] EMPTY_INTS = new int[0];

    // Abrupt-aware summary of how a statement or block accesses a variable's incoming value:
    // NONE   - completes normally on at least one path without reading or definitely writing it
    // READ   - may read the incoming value before writing it on some path
    // WRITE  - writes the variable before any read on every continuing path
    // ABRUPT - returns or throws on every path without reading the incoming value
    private static final byte NONE = 0;
    private static final byte READ = 1;
    private static final byte WRITE = 2;
    private static final byte ABRUPT = 3;
    private static final byte READ_ABRUPT = 4;

    private LocalAccessAnalysis() {}

    static Set<Variable> liveAtStart(
            List<Statement> statements,
            List<? extends LocalValue> liveAfter,
            Set<Variable> candidates,
            int maxLive)
    {
        if (candidates.isEmpty() || maxLive <= 0) {
            return Set.of();
        }
        int count = candidates.size();
        if (count == 1) {
            Variable target = candidates.iterator().next();
            byte state = NONE;
            for (Statement statement : statements) {
                byte next = analyzeSingleStatement(statement, target);
                state = accessOf(next);
                if (state != NONE || isAbrupt(next)) {
                    break;
                }
            }
            if (state == READ) {
                return Set.of(target);
            }
            if (state == NONE) {
                for (LocalValue local : liveAfter) {
                    if (same(local, target)) {
                        return Set.of(target);
                    }
                }
            }
            return Set.of();
        }
        Variable[] vars = new Variable[count];
        IdentityHashMap<Variable, Integer> varIds = new IdentityHashMap<>(count * 2);
        int nextId = 0;
        for (Variable variable : candidates) {
            vars[nextId] = variable;
            varIds.put(variable, nextId++);
        }
        byte[] state = new byte[count];
        int liveCount = 0;
        for (Statement statement : statements) {
            boolean abrupt = analyzeStatement(statement, varIds, state);
            liveCount = 0;
            int unresolved = 0;
            for (int index = 0; index < count; index++) {
                if (state[index] == READ) {
                    liveCount++;
                }
                else if (state[index] == NONE) {
                    unresolved++;
                }
            }
            if (liveCount >= maxLive || unresolved == 0 || abrupt) {
                break;
            }
        }
        if (liveCount < maxLive && !liveAfter.isEmpty()) {
            for (LocalValue local : liveAfter) {
                if (local instanceof Variable variable) {
                    Integer id = varIds.get(variable);
                    if (id != null && state[id] == NONE) {
                        state[id] = READ;
                        if (++liveCount >= maxLive) {
                            break;
                        }
                    }
                }
            }
        }
        LinkedHashSet<Variable> live = new LinkedHashSet<>();
        for (int index = 0; index < count; index++) {
            if (state[index] == READ) {
                live.add(vars[index]);
                if (live.size() >= maxLive) {
                    break;
                }
            }
        }
        return Collections.unmodifiableSet(live);
    }

    static boolean initializesOutput(Statement statement, Variable output)
    {
        return access(statement, output) == WRITE;
    }

    static boolean readsBeforeWrite(Statement statement, Variable variable)
    {
        return access(statement, variable) == READ;
    }

    // True when every path through statement either writes variable before reading it or exits
    // abruptly (returns or throws) without reading the incoming value.
    static boolean writesOrExitsBeforeRead(Statement statement, Variable variable)
    {
        byte result = access(statement, variable);
        return result == WRITE || result == ABRUPT;
    }

    // True when a branch helper whose variable is live at exit needs variable's incoming value
    // passed as a parameter: either a path may read the incoming value before writing it, or a
    // continuing path leaves it unchanged.
    static boolean readsIncomingValue(CodeBlock branch, Variable variable)
    {
        byte result = access(branch, variable);
        return result == READ || result == NONE;
    }

    // Updates backward liveness for a top-level statement in one pass across all referenced tracked locals.
    static void updateLiveIn(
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
        if (opaque) {
            for (int id : referencedIds) {
                if (id < trackedVariableCount) {
                    live.set(id);
                }
            }
        }
        else {
            int trackedCount = 0;
            int singleId = -1;
            for (int id : referencedIds) {
                if (id < trackedVariableCount) {
                    trackedCount++;
                    singleId = id;
                }
            }
            if (trackedCount == 1) {
                byte access = access(statement, (Variable) outerLocals[singleId]);
                if (access == READ) {
                    live.set(singleId);
                }
                else if (access == WRITE || access == ABRUPT) {
                    live.clear(singleId);
                }
            }
            else if (trackedCount > 1) {
                int[] ids = new int[trackedCount];
                IdentityHashMap<Variable, Integer> varIds = new IdentityHashMap<>(trackedCount * 2);
                int slot = 0;
                for (int id : referencedIds) {
                    if (id < trackedVariableCount) {
                        ids[slot] = id;
                        varIds.put((Variable) outerLocals[id], slot++);
                    }
                }
                byte[] state = new byte[trackedCount];
                analyzeStatement(statement, varIds, state);
                for (int index = 0; index < trackedCount; index++) {
                    byte access = state[index];
                    if (access == READ) {
                        live.set(ids[index]);
                    }
                    else if (access == WRITE || access == ABRUPT) {
                        live.clear(ids[index]);
                    }
                }
            }
        }
        if (topLevelDeclarationId >= 0) {
            live.clear(topLevelDeclarationId);
        }
    }

    // Returns the subset of candidate local IDs written by statement on every continuing path.
    static int[] definitelyAssigned(
            Statement statement,
            int[] candidateIds,
            int candidateCount,
            LocalValue[] outerLocals)
    {
        if (candidateCount == 0) {
            return EMPTY_INTS;
        }
        if (candidateCount == 1) {
            byte access = access(statement, (Variable) outerLocals[candidateIds[0]]);
            return (access == WRITE || access == ABRUPT) ? new int[] {candidateIds[0]} : EMPTY_INTS;
        }
        IdentityHashMap<Variable, Integer> varIds = new IdentityHashMap<>(candidateCount * 2);
        for (int index = 0; index < candidateCount; index++) {
            varIds.put((Variable) outerLocals[candidateIds[index]], index);
        }
        byte[] state = new byte[candidateCount];
        analyzeStatement(statement, varIds, state);
        int assignedCount = 0;
        for (int index = 0; index < candidateCount; index++) {
            if (state[index] == WRITE || state[index] == ABRUPT) {
                assignedCount++;
            }
        }
        if (assignedCount == 0) {
            return EMPTY_INTS;
        }
        int[] result = new int[assignedCount];
        int out = 0;
        for (int index = 0; index < candidateCount; index++) {
            if (state[index] == WRITE || state[index] == ABRUPT) {
                result[out++] = candidateIds[index];
            }
        }
        return result;
    }

    private static byte access(Statement statement, Variable variable)
    {
        return accessOf(analyzeSingleStatement(statement, variable));
    }

    private static byte analyzeSingleStatement(Statement statement, Variable target)
    {
        return switch (statement) {
            case BytecodeExpression expression -> analyzeSingleExpression(expression, target);
            case Statements.Expression expression -> analyzeSingleExpression(expression.expression(), target);
            case Statements.InitializedDeclaration declaration -> analyzeSingleExpression(declaration.initializer(), target);
            case CodeBlock block -> analyzeSingleSequence(block.statements(), target);
            case IfStatement value -> analyzeSingleIf(value, target);
            case DoWhileLoop value -> {
                byte body = analyzeSingleStatement(value.body(), target);
                if (isAbrupt(body)) {
                    yield body;
                }
                byte cond = analyzeSingleExpression(value.condition(), target);
                yield combineSequential(body, cond);
            }
            case Statements.ConstructorInvocation value -> analyzeSingleSequence(value.arguments(), target);
            case ForLoop _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _ -> {
                if (jumpsOut(statement)) {
                    yield READ;
                }
                boolean reads = false;
                for (LocalValue local : ExpressionPlanner.locals(statement)) {
                    if (same(local, target)) {
                        reads = true;
                        break;
                    }
                }
                boolean abrupt = endsAbruptly(statement);
                if (abrupt) {
                    yield reads ? READ_ABRUPT : ABRUPT;
                }
                yield reads ? READ : NONE;
            }
            case LoopJump _,
                 Statements.Jump _ -> READ;
            case Statements.Comment _,
                 Statements.Declaration _,
                 Statements.LabelBinding _ -> NONE;
        };
    }

    private static byte analyzeSingleSequence(List<? extends Statement> items, Variable target)
    {
        byte state = NONE;
        for (int index = 0; index < items.size(); index++) {
            if (state != NONE) {
                for (int remaining = index; remaining < items.size(); remaining++) {
                    if (endsAbruptly(items.get(remaining))) {
                        return promoteSingleToAbrupt(state);
                    }
                }
                return state;
            }
            byte next = analyzeSingleStatement(items.get(index), target);
            if (isAbrupt(next)) {
                return next;
            }
            state = next;
        }
        return state;
    }

    private static byte analyzeSingleIf(IfStatement value, Variable target)
    {
        byte merged = ABRUPT;
        IfStatement current = value;
        while (true) {
            byte cond = analyzeSingleExpression(current.condition(), target);
            if (isAbrupt(cond)) {
                return mergeSingle(merged, cond);
            }
            if (cond == READ) {
                return (isAbrupt(merged) && isTailAbrupt(current)) ? READ_ABRUPT : READ;
            }
            if (cond == WRITE) {
                byte branchResult = isTailAbrupt(current) ? ABRUPT : WRITE;
                return mergeSingle(merged, branchResult);
            }
            byte trueResult = analyzeSingleStatement(current.ifTrue(), target);
            merged = mergeSingle(merged, trueResult);
            if (accessOf(merged) == READ) {
                if (!isAbrupt(merged)) {
                    return READ;
                }
                boolean elseAbrupt = current.hasElseIf()
                        ? isTailAbrupt(current.elseIf())
                        : endsAbruptly(current.ifFalse());
                return elseAbrupt ? READ_ABRUPT : READ;
            }
            if (!current.hasElseIf()) {
                byte elseResult = analyzeSingleStatement(current.ifFalse(), target);
                return mergeSingle(merged, elseResult);
            }
            current = current.elseIf();
        }
    }

    private static byte analyzeSingleExpression(BytecodeExpression expression, Variable target)
    {
        return switch (expression) {
            case LocalValue local -> same(local, target) ? READ : NONE;
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                byte setup = analyzeSingleStatement(plan.setup(), target);
                if (isAbrupt(setup)) {
                    yield setup;
                }
                byte value = analyzeSingleExpression(plan.value(), target);
                yield combineSequential(setup, value);
            }
            case CoreExpression core -> {
                if (!core.mayReferenceLocals()) {
                    yield ModelValidator.isReturnOrThrow(core.node()) ? ABRUPT : NONE;
                }
                yield switch (core.node()) {
                    case ExpressionNode.SetVariable value -> {
                        byte rhs = analyzeSingleExpression(value.value(), target);
                        if (isAbrupt(rhs)) {
                            yield rhs;
                        }
                        if (rhs == NONE && same(value.variable(), target)) {
                            yield WRITE;
                        }
                        yield rhs;
                    }
                    case ExpressionNode.Increment value -> same(value.variable(), target) ? READ : NONE;
                    case ExpressionNode.Adapter adapter -> {
                        byte child = analyzeSingleExpression(adapter.value(), target);
                        if (isAbrupt(child) || adapter.keyword().equals("return") || adapter.keyword().equals("throw")) {
                            yield promoteSingleToAbrupt(child);
                        }
                        yield child;
                    }
                    case ExpressionNode.Constant _ -> NONE;
                    case ExpressionNode.Binary value -> {
                        byte left = analyzeSingleExpression(value.left(), target);
                        if (isAbrupt(left)) {
                            yield left;
                        }
                        if (value.operator().equals("&&") || value.operator().equals("||")) {
                            if (left == NONE) {
                                byte right = analyzeSingleExpression(value.right(), target);
                                yield accessOf(right) == READ ? READ : NONE;
                            }
                            yield left;
                        }
                        byte right = analyzeSingleExpression(value.right(), target);
                        yield combineSequential(left, right);
                    }
                    case ExpressionNode.InlineIf value -> {
                        byte cond = analyzeSingleExpression(value.condition(), target);
                        if (isAbrupt(cond)) {
                            yield cond;
                        }
                        byte trueResult = analyzeSingleExpression(value.ifTrue(), target);
                        byte falseResult = analyzeSingleExpression(value.ifFalse(), target);
                        byte branches = mergeSingle(trueResult, falseResult);
                        yield combineSequential(cond, branches);
                    }
                    case ExpressionNode.Unary _,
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
                         ExpressionNode.InvokeDynamic _ -> analyzeSingleSequence(core.children(), target);
                };
            }
        };
    }

    private static boolean isAbrupt(byte result)
    {
        return result == ABRUPT || result == READ_ABRUPT;
    }

    private static byte accessOf(byte result)
    {
        return result == READ_ABRUPT ? READ : result;
    }

    private static byte promoteSingleToAbrupt(byte state)
    {
        return (state == READ || state == READ_ABRUPT) ? READ_ABRUPT : ABRUPT;
    }

    private static byte combineSequential(byte first, byte second)
    {
        if (first == NONE) {
            return second;
        }
        return isAbrupt(second) ? promoteSingleToAbrupt(first) : first;
    }

    private static byte mergeSingle(byte left, byte right)
    {
        byte access = merge(accessOf(left), accessOf(right));
        boolean abrupt = isAbrupt(left) && isAbrupt(right);
        return abrupt ? promoteSingleToAbrupt(access) : access;
    }

    // Updates `state` for `statement` and returns true iff `statement` exits abruptly on every path.
    private static boolean analyzeStatement(Statement statement, IdentityHashMap<Variable, Integer> varIds, byte[] state)
    {
        return switch (statement) {
            case BytecodeExpression expression -> analyzeExpression(expression, varIds, state);
            case Statements.Expression expression -> analyzeExpression(expression.expression(), varIds, state);
            case Statements.InitializedDeclaration declaration -> analyzeExpression(declaration.initializer(), varIds, state);
            case CodeBlock block -> analyzeSequence(block.statements(), varIds, state);
            case IfStatement value -> analyzeIf(value, varIds, state);
            case DoWhileLoop value -> {
                if (analyzeStatement(value.body(), varIds, state)) {
                    yield true;
                }
                yield analyzeExpression(value.condition(), varIds, state);
            }
            case Statements.ConstructorInvocation value -> analyzeSequence(value.arguments(), varIds, state);
            case ForLoop _,
                 SwitchStatement _,
                 TryCatch _,
                 WhileLoop _ -> {
                if (jumpsOut(statement)) {
                    markAllUnresolved(state, READ);
                    yield false;
                }
                for (LocalValue local : ExpressionPlanner.locals(statement)) {
                    if (local instanceof Variable variable) {
                        Integer id = varIds.get(variable);
                        if (id != null && state[id] == NONE) {
                            state[id] = READ;
                        }
                    }
                }
                boolean abrupt = endsAbruptly(statement);
                if (abrupt) {
                    promoteToAbrupt(state);
                }
                yield abrupt;
            }
            case LoopJump _,
                 Statements.Jump _ -> {
                markAllUnresolved(state, READ);
                yield false;
            }
            case Statements.Comment _,
                 Statements.Declaration _,
                 Statements.LabelBinding _ -> false;
        };
    }

    private static boolean analyzeSequence(List<? extends Statement> items, IdentityHashMap<Variable, Integer> varIds, byte[] state)
    {
        for (int index = 0; index < items.size(); index++) {
            boolean anyUnresolved = false;
            boolean anyWritten = false;
            for (byte value : state) {
                if (value == NONE) {
                    anyUnresolved = true;
                }
                else if (value == WRITE) {
                    anyWritten = true;
                }
            }
            if (!anyUnresolved) {
                for (int remaining = index; remaining < items.size(); remaining++) {
                    if (endsAbruptly(items.get(remaining))) {
                        if (anyWritten) {
                            promoteToAbrupt(state);
                        }
                        return true;
                    }
                }
                return false;
            }
            if (analyzeStatement(items.get(index), varIds, state)) {
                return true;
            }
        }
        return false;
    }

    private static boolean analyzeIf(IfStatement value, IdentityHashMap<Variable, Integer> varIds, byte[] state)
    {
        int count = state.length;
        byte[] merged = new byte[count];
        Arrays.fill(merged, ABRUPT);
        boolean allAbrupt = true;
        IfStatement current = value;
        while (true) {
            if (!hasByte(state, NONE)) {
                if (allAbrupt && isTailAbrupt(current)) {
                    promoteToAbrupt(state);
                    return true;
                }
                return false;
            }
            byte[] condState = maskResolved(state);
            boolean condAbrupt = analyzeExpression(current.condition(), varIds, condState);
            if (condAbrupt) {
                for (int index = 0; index < count; index++) {
                    if (state[index] == NONE) {
                        state[index] = merge(merged[index], condState[index]);
                    }
                }
                if (allAbrupt) {
                    promoteToAbrupt(state);
                    return true;
                }
                return false;
            }
            int condWriteCount = 0;
            for (int index = 0; index < count; index++) {
                if (state[index] == NONE && condState[index] != NONE) {
                    if (condState[index] == READ) {
                        state[index] = READ;
                    }
                    else if (condState[index] == ABRUPT) {
                        state[index] = merge(merged[index], ABRUPT);
                    }
                    else {
                        condWriteCount++;
                    }
                }
            }
            byte[] trueState = maskResolved(state);
            if (condWriteCount > 0) {
                for (int index = 0; index < count; index++) {
                    if (state[index] == NONE && condState[index] == WRITE) {
                        trueState[index] = READ;
                    }
                }
            }
            boolean trueAbrupt = analyzeStatement(current.ifTrue(), varIds, trueState);
            allAbrupt &= trueAbrupt;
            boolean hasElseIf = current.hasElseIf();
            if (condWriteCount > 0) {
                boolean elseTailAbrupt = hasElseIf
                        ? isTailAbrupt(current.elseIf())
                        : endsAbruptly(current.ifFalse());
                boolean branchAndTailAbrupt = trueAbrupt && elseTailAbrupt;
                byte condWriteResult = branchAndTailAbrupt ? ABRUPT : WRITE;
                for (int index = 0; index < count; index++) {
                    if (state[index] == NONE && condState[index] == WRITE) {
                        state[index] = merge(merged[index], condWriteResult);
                    }
                }
            }
            for (int index = 0; index < count; index++) {
                if (state[index] == NONE) {
                    merged[index] = merge(merged[index], trueState[index]);
                    if (merged[index] == READ) {
                        state[index] = READ;
                    }
                }
            }
            if (!hasElseIf) {
                break;
            }
            current = current.elseIf();
        }
        CodeBlock finalElse = current.ifFalse();
        boolean elseAbrupt;
        if (hasByte(state, NONE)) {
            byte[] elseState = maskResolved(state);
            elseAbrupt = analyzeStatement(finalElse, varIds, elseState);
            for (int index = 0; index < count; index++) {
                if (state[index] == NONE) {
                    state[index] = merge(merged[index], elseState[index]);
                }
            }
        }
        else {
            elseAbrupt = allAbrupt && endsAbruptly(finalElse);
        }
        allAbrupt &= elseAbrupt;
        if (allAbrupt) {
            promoteToAbrupt(state);
            return true;
        }
        return false;
    }

    private static boolean isTailAbrupt(IfStatement from)
    {
        IfStatement current = from;
        while (true) {
            if (!current.hasElseIf()) {
                return endsAbruptly(current.ifFalse()) && endsAbruptly(current.ifTrue());
            }
            if (!endsAbruptly(current.ifTrue())) {
                return false;
            }
            current = current.elseIf();
        }
    }

    private static boolean analyzeExpression(BytecodeExpression expression, IdentityHashMap<Variable, Integer> varIds, byte[] state)
    {
        return switch (expression) {
            case LocalValue local -> {
                if (local instanceof Variable variable) {
                    Integer id = varIds.get(variable);
                    if (id != null && state[id] == NONE) {
                        state[id] = READ;
                    }
                }
                yield false;
            }
            case SyntheticExpression synthetic -> {
                ExpressionPlan plan = requireNonNull(synthetic.expansion(ExpansionContext.INSTANCE), "synthetic expansion is null");
                if (analyzeStatement(plan.setup(), varIds, state)) {
                    yield true;
                }
                yield analyzeExpression(plan.value(), varIds, state);
            }
            case CoreExpression core -> {
                if (!core.mayReferenceLocals()) {
                    if (ModelValidator.isReturnOrThrow(core.node())) {
                        promoteToAbrupt(state);
                        yield true;
                    }
                    yield false;
                }
                yield switch (core.node()) {
                    case ExpressionNode.SetVariable value -> {
                        if (analyzeExpression(value.value(), varIds, state)) {
                            yield true;
                        }
                        Integer id = varIds.get(value.variable());
                        if (id != null && state[id] == NONE) {
                            state[id] = WRITE;
                        }
                        yield false;
                    }
                    case ExpressionNode.Increment value -> {
                        Integer id = varIds.get(value.variable());
                        if (id != null && state[id] == NONE) {
                            state[id] = READ;
                        }
                        yield false;
                    }
                    case ExpressionNode.Adapter adapter -> {
                        boolean childAbrupt = analyzeExpression(adapter.value(), varIds, state);
                        if (childAbrupt || adapter.keyword().equals("return") || adapter.keyword().equals("throw")) {
                            promoteToAbrupt(state);
                            yield true;
                        }
                        yield false;
                    }
                    case ExpressionNode.Constant _ -> false;
                    case ExpressionNode.Binary value -> {
                        if (analyzeExpression(value.left(), varIds, state)) {
                            yield true;
                        }
                        if (value.operator().equals("&&") || value.operator().equals("||")) {
                            byte[] rightState = maskResolved(state);
                            analyzeExpression(value.right(), varIds, rightState);
                            for (int index = 0; index < state.length; index++) {
                                if (state[index] == NONE && rightState[index] == READ) {
                                    state[index] = READ;
                                }
                            }
                            yield false;
                        }
                        yield analyzeExpression(value.right(), varIds, state);
                    }
                    case ExpressionNode.InlineIf value -> {
                        if (analyzeExpression(value.condition(), varIds, state)) {
                            yield true;
                        }
                        byte[] trueState = maskResolved(state);
                        byte[] falseState = maskResolved(state);
                        boolean trueAbrupt = analyzeExpression(value.ifTrue(), varIds, trueState);
                        boolean falseAbrupt = analyzeExpression(value.ifFalse(), varIds, falseState);
                        boolean bothAbrupt = trueAbrupt && falseAbrupt;
                        for (int index = 0; index < state.length; index++) {
                            if (state[index] == NONE) {
                                state[index] = merge(trueState[index], falseState[index]);
                            }
                            else if (state[index] == WRITE && bothAbrupt) {
                                state[index] = ABRUPT;
                            }
                        }
                        yield bothAbrupt;
                    }
                    case ExpressionNode.Unary _,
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
                         ExpressionNode.InvokeDynamic _ -> analyzeSequence(core.children(), varIds, state);
                };
            }
        };
    }

    private static byte[] maskResolved(byte[] state)
    {
        byte[] masked = new byte[state.length];
        for (int index = 0; index < state.length; index++) {
            masked[index] = state[index] == NONE ? NONE : READ;
        }
        return masked;
    }

    private static byte merge(byte left, byte right)
    {
        if (left == READ || right == READ) {
            return READ;
        }
        if (left == ABRUPT) {
            return right;
        }
        if (right == ABRUPT) {
            return left;
        }
        return left == right ? left : NONE;
    }

    private static boolean hasByte(byte[] state, byte target)
    {
        for (byte value : state) {
            if (value == target) {
                return true;
            }
        }
        return false;
    }

    private static void markAllUnresolved(byte[] state, byte targetValue)
    {
        for (int index = 0; index < state.length; index++) {
            if (state[index] == NONE) {
                state[index] = targetValue;
            }
        }
    }

    private static void promoteToAbrupt(byte[] state)
    {
        for (int index = 0; index < state.length; index++) {
            if (state[index] == NONE || state[index] == WRITE) {
                state[index] = ABRUPT;
            }
        }
    }
}
