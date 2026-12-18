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

import io.airlift.classfile.tool.ClassFileDiagnostics;
import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.Opcode;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static io.airlift.classfile.BytecodeExpressions.constantDouble;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.newArray;
import static io.airlift.classfile.ClassfileTestUtils.defineHidden;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestEmitterEdgeCases
{
    private static final AtomicLong NEXT_CLASS_ID = new AtomicLong();

    @Test
    void testRedundantIntegerGuards()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("IdentityUpdates");
        Parameter input = Parameter.arg("input", int.class);
        MethodDefinition method = definition.method("update", int.class, input).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantInt(37));
        method.body()
                .append(IfStatement.builder().condition(input.notEqual(constantInt(0))).then(result.set(result.add(input))).build())
                .append(IfStatement.builder().condition(constantInt(1).notEqual(input)).then(result.set(input.multiply(result))).build())
                .append(IfStatement.builder().condition(input.notEqual(constantInt(-1))).then(result.set(result.bitwiseAnd(input))).build())
                .append(IfStatement.builder().condition(input.notEqual(constantInt(0))).then(result.set(result.shiftLeft(input))).build())
                .ret(result);

        CompiledClass compiled = compile(definition);
        CodeAttribute code = code(compiled, "update");
        assertThat(opcodes(code)).noneMatch(opcode -> opcode.kind() == Opcode.Kind.BRANCH);
        Method update = define(compiled).getMethod("update", int.class);
        for (int value : new int[] {0, 1, -1, 3, 32, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThat(update.invoke(null, value)).isEqualTo((((37 + value) * value) & value) << value);
        }
    }

    @Test
    void testGuardedLongAddition()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("LongAddition");
        Parameter input = Parameter.arg("input", long.class);
        MethodDefinition method = definition.method("add", long.class, input).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantLong(1));
        method.body()
                .append(IfStatement.builder().condition(input.notEqual(constantLong(0))).then(result.set(result.add(input))).build())
                .ret(result);

        CompiledClass compiled = compile(definition);
        assertThat(opcodes(code(compiled, "add"))).noneMatch(opcode -> opcode.kind() == Opcode.Kind.BRANCH);
        Method add = define(compiled).getMethod("add", long.class);
        assertThat(add.invoke(null, 0L)).isEqualTo(1L);
        assertThat(add.invoke(null, Long.MAX_VALUE)).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void testGuardedCallPreservesEvaluationCount()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("GuardedCall");
        Parameter counter = Parameter.arg("counter", AtomicInteger.class);
        MethodDefinition method = definition.method("add", int.class, counter).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantInt(37));
        BytecodeExpression next = counter.invoke("getAndIncrement", int.class);
        method.body()
                .append(IfStatement.builder().condition(next.notEqual(constantInt(0))).then(result.set(result.add(next))).build())
                .ret(result);

        Method add = define(definition.build()).getMethod("add", AtomicInteger.class);
        AtomicInteger calls = new AtomicInteger();
        assertThat(add.invoke(null, calls)).isEqualTo(37);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(add.invoke(null, calls)).isEqualTo(39);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void testGuardsPreserveOperandOrderSideEffectsAndSignedZero()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("GuardedUpdates");
        Parameter input = Parameter.arg("input", int.class);
        Parameter other = Parameter.arg("other", int.class);
        MethodDefinition method = definition.method("update", int.class, input, other).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantInt(37));
        BytecodeExpression nonzero = input.notEqual(constantInt(0));
        method.body()
                .append(IfStatement.builder().condition(nonzero).then(result.set(input.subtract(result))).build())
                .append(IfStatement.builder().condition(nonzero).then(result.set(result.add(other))).build())
                .append(IfStatement.builder().condition(nonzero).then(CodeBlock.block(result.set(result.add(input)), result.increment())).build())
                .append(IfStatement.builder().condition(input.notEqual(constantInt(1))).then(result.set(result.add(input))).build())
                .append(IfStatement.builder().condition(nonzero).then(result.set(result.add(input))).otherwise(result.set(result.add(constantInt(1)))).build())
                .ret(result);

        Parameter delta = Parameter.arg("delta", double.class);
        MethodDefinition floating = definition.method("floating", double.class, delta).access(PUBLIC, STATIC);
        Variable sum = floating.body().declare("sum", constantDouble(-0.0));
        floating.body()
                .append(IfStatement.builder().condition(delta.notEqual(constantDouble(0))).then(sum.set(sum.add(delta))).build())
                .ret(sum);

        Class<?> generated = define(definition.build());
        Method update = generated.getMethod("update", int.class, int.class);
        assertThat(update.invoke(null, 0, 5)).isEqualTo(38);
        assertThat(update.invoke(null, 1, 5)).isEqualTo(-28);
        assertThat(update.invoke(null, 2, 5)).isEqualTo(-23);
        Method floatingPoint = generated.getMethod("floating", double.class);
        assertThat(floatingPoint.invoke(null, 0.0)).isEqualTo(-0.0);
        assertThat(floatingPoint.invoke(null, 2.0)).isEqualTo(2.0);
    }

    @Test
    void testIntegerUpdatesUseIncrementWithinSignedShortRange()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("IntegerUpdates");
        Parameter input = Parameter.arg("input", int.class);
        MethodDefinition method = definition.method("update", int.class, input).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", input);
        method.body()
                .append(result.set(result.add(constantInt(127))))
                .append(result.set(result.subtract(constantInt(32768))))
                .append(result.set(result.add(constantInt(32767))))
                .append(result.set(result.subtract(constantInt(32769))))
                .append(result.set(result.add(constantInt(32768))))
                .append(result.set(result.subtract(constantInt(Integer.MIN_VALUE))))
                .ret(result);

        CompiledClass compiled = compile(definition);
        CodeAttribute code = code(compiled, "update");
        assertThat(opcodes(code)).filteredOn(opcode -> opcode == Opcode.IINC || opcode == Opcode.IINC_W || opcode == Opcode.IADD || opcode == Opcode.ISUB)
                .containsExactly(Opcode.IINC, Opcode.IINC_W, Opcode.IINC_W, Opcode.ISUB, Opcode.IADD, Opcode.ISUB);
        Method update = define(compiled).getMethod("update", int.class);
        assertThat(update.invoke(null, Integer.MAX_VALUE)).isEqualTo(124);
    }

    @Test
    void testReturnOutsideFinallyNeedsNoTemporary()
    {
        ClassDefinition definition = generatedClass("DirectReturn");
        Parameter left = Parameter.arg("left", int.class);
        Parameter right = Parameter.arg("right", double.class);
        definition.method("sum", double.class, left, right).access(PUBLIC, STATIC).body()
                .ret(left.cast(double.class).add(right));

        assertThat(code(compile(definition), "sum").maxLocals()).isEqualTo(3);
    }

    @Test
    void testTerminalIfWithDeadStatementsAfterReturn()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("TerminalIf");
        Parameter flag = Parameter.arg("flag", boolean.class);
        MethodDefinition method = definition.method("choose", int.class, flag).access(PUBLIC, STATIC);
        Variable value = method.body().declare("value", constantInt(7));
        method.body().append(IfStatement.builder()
                .condition(flag)
                .then(CodeBlock.block(value.ret(), value.set(constantInt(8))))
                .otherwise(constantInt(9).ret())
                .build());

        Method choose = define(definition.build()).getMethod("choose", boolean.class);
        assertThat(choose.invoke(null, true)).isEqualTo(7);
        assertThat(choose.invoke(null, false)).isEqualTo(9);
    }

    @Test
    void testTerminalIfWithDeadLoopInElse()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("TerminalIfLoop");
        Parameter flag = Parameter.arg("flag", boolean.class);
        MethodDefinition method = definition.method("choose", int.class, flag).access(PUBLIC, STATIC);
        Variable value = method.body().declare("value", constantInt(7));
        method.body().append(IfStatement.builder()
                .condition(flag)
                .then(value.ret())
                .otherwise(CodeBlock.block(
                        constantInt(9).ret(),
                        WhileLoop.builder().condition(flag).body(value.set(constantInt(8))).build()))
                .build());

        Method choose = define(definition.build()).getMethod("choose", boolean.class);
        assertThat(choose.invoke(null, true)).isEqualTo(7);
        assertThat(choose.invoke(null, false)).isEqualTo(9);
    }

    @Test
    void testTerminalEmptySwitchWithDeadLoopInDefault()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("TerminalEmptySwitchLoop");
        Parameter flag = Parameter.arg("flag", boolean.class);
        MethodDefinition method = definition.method("choose", int.class, flag).access(PUBLIC, STATIC);
        Variable value = method.body().declare("value", constantInt(7));
        method.body().append(SwitchStatement.builder()
                .expression(constantInt(1))
                .defaultCase(CodeBlock.block(
                        constantInt(9).ret(),
                        WhileLoop.builder().condition(flag).body(value.set(constantInt(8))).build()))
                .build());

        CompiledClass compiled = compile(definition);
        assertThat(ClassFileDiagnostics.verify(compiled.classfile())).isEmpty();
        assertThat(define(compiled).getMethod("choose", boolean.class).invoke(null, false)).isEqualTo(9);
    }

    @Test
    void testTerminalIfWithEmptyNestedElse()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("TerminalIfEmpty");
        Parameter flag = Parameter.arg("flag", boolean.class);
        definition.method("choose", int.class, flag).access(PUBLIC, STATIC).body()
                .append(IfStatement.builder()
                        .condition(constantTrue().or(flag))
                        .then(constantInt(7).ret())
                        .otherwise(CodeBlock.block(CodeBlock.block()))
                        .build());

        Method choose = define(definition.build()).getMethod("choose", boolean.class);
        assertThat(choose.invoke(null, false)).isEqualTo(7);
    }

    @Test
    void testIntegerEqualityWithZeroUsesSingleOperandBranch()
    {
        ClassDefinition definition = generatedClass("CompareWithZero");
        Parameter input = Parameter.arg("input", int.class);
        definition.method("isZero", boolean.class, input).access(PUBLIC, STATIC).body()
                .ret(input.equal(constantInt(0)));

        assertThat(opcodes(code(compile(definition), "isZero")))
                .contains(Opcode.IFEQ)
                .doesNotContain(Opcode.IF_ICMPEQ);
    }

    @Test
    void testBooleanValueSharesShortCircuitBranches()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("ShortCircuit");
        Parameter divisor = Parameter.arg("divisor", int.class);
        Parameter threshold = Parameter.arg("threshold", double.class);
        definition.method("matches", boolean.class, divisor, threshold).access(PUBLIC, STATIC).body()
                .ret(divisor.equal(constantInt(2))
                        .or(constantInt(10).divide(divisor.subtract(constantInt(2))).greaterThan(constantInt(2))
                                .and(threshold.lessThan(constantDouble(1)).not())));

        CompiledClass compiled = compile(definition);
        assertThat(opcodes(code(compiled, "matches"))).containsOnlyOnce(Opcode.ICONST_0, Opcode.ICONST_1);
        Method matches = define(compiled).getMethod("matches", int.class, double.class);
        assertThat(matches.invoke(null, 2, 0.0)).isEqualTo(true);
        assertThat(matches.invoke(null, -1, 2.0)).isEqualTo(false);
        assertThat(matches.invoke(null, 4, 0.5)).isEqualTo(false);
        assertThat(matches.invoke(null, 4, Double.NaN)).isEqualTo(true);
    }

    @Test
    void testSwitchTerminalArmsAndDefaultTargets()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("SwitchTargets");
        Parameter contiguousKey = Parameter.arg("key", int.class);
        definition.method("contiguous", int.class, contiguousKey).access(PUBLIC, STATIC).body()
                .append(SwitchStatement.builder()
                        .expression(contiguousKey)
                        .caseValue(1, constantInt(11).ret())
                        .caseValue(-1, constantInt(9).ret())
                        .caseValue(0, constantInt(10).ret())
                        .defaultCase(constantInt(42).ret())
                        .build());
        Parameter denseKey = Parameter.arg("key", int.class);
        definition.method("dense", int.class, denseKey).access(PUBLIC, STATIC).body()
                .append(SwitchStatement.builder()
                        .expression(denseKey)
                        .caseValue(2, constantInt(12).ret())
                        .caseValue(-1, constantInt(9).ret())
                        .caseValue(0, constantInt(10).ret())
                        .defaultCase(constantInt(42).ret())
                        .build());
        Parameter sparseKey = Parameter.arg("key", int.class);
        MethodDefinition sparseMethod = definition.method("sparse", int.class, sparseKey).access(PUBLIC, STATIC);
        Variable result = sparseMethod.body().declare("result", constantInt(0));
        sparseMethod.body().append(SwitchStatement.builder()
                        .expression(sparseKey)
                        .caseValue(Integer.MIN_VALUE, result.set(constantInt(1)))
                        .caseValue(Integer.MAX_VALUE, result.set(constantInt(2)))
                        .defaultCase(result.set(constantInt(3)))
                        .build())
                .ret(result);

        CompiledClass compiled = compile(definition);
        assertThat(opcodes(code(compiled, "contiguous"))).contains(Opcode.TABLESWITCH).doesNotContain(Opcode.GOTO, Opcode.NOP).containsOnlyOnce(Opcode.ATHROW);
        assertThat(opcodes(code(compiled, "dense"))).contains(Opcode.LOOKUPSWITCH).doesNotContain(Opcode.GOTO, Opcode.NOP).containsOnlyOnce(Opcode.ATHROW);
        assertThat(opcodes(code(compiled, "sparse"))).contains(Opcode.LOOKUPSWITCH, Opcode.GOTO);
        Class<?> generated = define(compiled);
        Method contiguous = generated.getMethod("contiguous", int.class);
        assertThat(contiguous.invoke(null, -2)).isEqualTo(42);
        assertThat(contiguous.invoke(null, -1)).isEqualTo(9);
        assertThat(contiguous.invoke(null, 0)).isEqualTo(10);
        assertThat(contiguous.invoke(null, 1)).isEqualTo(11);
        assertThat(contiguous.invoke(null, 2)).isEqualTo(42);
        Method dense = generated.getMethod("dense", int.class);
        assertThat(dense.invoke(null, -2)).isEqualTo(42);
        assertThat(dense.invoke(null, -1)).isEqualTo(9);
        assertThat(dense.invoke(null, 0)).isEqualTo(10);
        assertThat(dense.invoke(null, 1)).isEqualTo(42);
        assertThat(dense.invoke(null, 2)).isEqualTo(12);
        assertThat(dense.invoke(null, 3)).isEqualTo(42);
        Method sparse = generated.getMethod("sparse", int.class);
        assertThat(sparse.invoke(null, Integer.MIN_VALUE)).isEqualTo(1);
        assertThat(sparse.invoke(null, Integer.MAX_VALUE)).isEqualTo(2);
        assertThat(sparse.invoke(null, 0)).isEqualTo(3);
    }

    @Test
    void testDuplicateSwitchKey()
    {
        SwitchStatement.Builder builder = SwitchStatement.builder().caseValue(7, constantInt(1).ret());
        assertThatThrownBy(() -> builder.caseValue(7, constantInt(2).ret()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("case already exists: 7");
    }

    @Test
    void testEmptySwitchEvaluatesSelectorBeforeDefault()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("EmptySwitch");

        Parameter withDefaultCounter = Parameter.arg("counter", AtomicInteger.class);
        MethodDefinition withDefault = definition.method("withDefault", int.class, withDefaultCounter).access(PUBLIC, STATIC);
        Variable result = withDefault.body().declare("result", constantInt(0));
        withDefault.body()
                .append(SwitchStatement.builder()
                        .expression(withDefaultCounter.invoke("incrementAndGet", int.class))
                        .defaultCase(result.set(withDefaultCounter.invoke("get", int.class).multiply(constantInt(10))))
                        .build())
                .ret(result);

        Parameter withoutDefaultCounter = Parameter.arg("counter", AtomicInteger.class);
        MethodDefinition withoutDefault = definition.method("withoutDefault", int.class, withoutDefaultCounter).access(PUBLIC, STATIC);
        withoutDefault.body()
                .append(SwitchStatement.builder()
                        .expression(withoutDefaultCounter.invoke("incrementAndGet", int.class))
                        .build())
                .ret(withoutDefaultCounter.invoke("get", int.class));

        CompiledClass compiled = compile(definition);
        assertThat(ClassFileDiagnostics.verify(compiled.classfile())).isEmpty();
        assertThat(opcodes(code(compiled, "withDefault")))
                .contains(Opcode.POP)
                .doesNotContain(Opcode.TABLESWITCH, Opcode.LOOKUPSWITCH);
        assertThat(opcodes(code(compiled, "withoutDefault")))
                .contains(Opcode.POP)
                .doesNotContain(Opcode.TABLESWITCH, Opcode.LOOKUPSWITCH);

        Class<?> generated = define(compiled);
        AtomicInteger counter = new AtomicInteger(5);
        assertThat(generated.getMethod("withDefault", AtomicInteger.class).invoke(null, counter)).isEqualTo(60);
        assertThat(counter).hasValue(6);
        assertThat(generated.getMethod("withoutDefault", AtomicInteger.class).invoke(null, counter)).isEqualTo(7);
        assertThat(counter).hasValue(7);
    }

    @Test
    void testSwitchTableAndLookupSelection()
            throws ReflectiveOperationException
    {
        // Single-case switches stay on lookupswitch (32-bit offsets, inline keys).
        assertSwitchSelection(new int[] {0}, false);
        assertSwitchSelection(new int[] {42}, false);

        // Contiguous (gap-free) ranges of 2+ cases use tableswitch; any gap uses lookupswitch.
        assertSwitchSelection(new int[] {0, 1}, true);
        assertSwitchSelection(new int[] {0, 2}, false);
        assertSwitchSelection(new int[] {0, 1, 2}, true);
        assertSwitchSelection(new int[] {0, 1, 3}, false);
        assertSwitchSelection(new int[] {0, 2, 4}, false);
        assertSwitchSelection(new int[] {10, 11, 12, 13}, true);
        assertSwitchSelection(new int[] {10, 12, 14, 16}, false);
        assertSwitchSelection(new int[] {-3, -2, -1, 0, 1, 2, 3}, true);

        // Extreme int bounds: MIN_VALUE and MAX_VALUE - 1 use tableswitch, while high == MAX_VALUE
        // stays on lookupswitch so JDK disassembly does not wrap in BoundTableSwitchInstruction.cases().
        assertSwitchSelection(new int[] {Integer.MIN_VALUE, Integer.MIN_VALUE + 1}, true);
        assertSwitchSelection(new int[] {Integer.MAX_VALUE - 2, Integer.MAX_VALUE - 1}, true);
        assertSwitchSelection(new int[] {Integer.MAX_VALUE - 1, Integer.MAX_VALUE}, false);
    }

    @Test
    void testSingleCaseSwitchWithLargeBodyCompilesWithinJvmLimit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("LargeSingleCaseSwitch");
        Parameter key = Parameter.arg("key", int.class);
        Parameter flag = Parameter.arg("flag", boolean.class);
        MethodDefinition method = definition.method("run", int.class, key, flag).access(PUBLIC, STATIC);
        Variable counter = method.body().declare("counter", constantInt(0));
        CodeBlock.Builder caseBody = CodeBlock.blockBuilder();
        for (int index = 0; index < 5_200; index++) {
            caseBody.append(IfStatement.builder()
                    .condition(flag)
                    .then(counter.increment())
                    .build());
        }
        method.body()
                .append(SwitchStatement.builder()
                        .expression(key)
                        .caseValue(1, caseBody.build())
                        .defaultCase(counter.set(constantInt(-1)))
                        .build())
                .ret(counter);

        CompiledClass compiled = compile(definition);
        List<Opcode> allOpcodes = ClassFile.of().parse(compiled.classfile()).methods().stream()
                .flatMap(entry -> entry.findAttribute(Attributes.code()).stream())
                .flatMap(entry -> opcodes(entry).stream())
                .toList();
        assertThat(allOpcodes).contains(Opcode.LOOKUPSWITCH).doesNotContain(Opcode.TABLESWITCH);
        Method run = define(compiled).getMethod("run", int.class, boolean.class);
        assertThat(run.invoke(null, 1, true)).isEqualTo(5_200);
        assertThat(run.invoke(null, 0, true)).isEqualTo(-1);
    }

    private void assertSwitchSelection(int[] keys, boolean expectTableSwitch)
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("SwitchSelection");
        Parameter input = Parameter.arg("input", int.class);
        MethodDefinition method = definition.method("select", CD_int, input).access(PUBLIC, STATIC);
        Variable result = method.body().declare("result", constantInt(0));
        SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(input);
        for (int index = 0; index < keys.length; index++) {
            switchBuilder.caseValue(keys[index], result.set(constantInt(100 + index)));
        }
        switchBuilder.defaultCase(result.set(constantInt(-1)));
        method.body()
                .append(switchBuilder.build())
                .ret(result);

        CompiledClass compiled = compile(definition);
        assertThat(ClassFileDiagnostics.verify(compiled.classfile())).isEmpty();
        assertThat(ClassFileDiagnostics.disassemble(compiled.classfile())).contains("verification: OK");

        CodeAttribute code = code(compiled, "select");
        if (expectTableSwitch) {
            List<TableSwitchInstruction> switches = code.elementStream()
                    .filter(TableSwitchInstruction.class::isInstance)
                    .map(TableSwitchInstruction.class::cast)
                    .toList();
            assertThat(switches).hasSize(1);
            assertThat(switches.getFirst().lowValue()).isEqualTo(keys[0]);
            assertThat(switches.getFirst().highValue()).isEqualTo(keys[keys.length - 1]);
        }
        else {
            List<LookupSwitchInstruction> switches = code.elementStream()
                    .filter(LookupSwitchInstruction.class::isInstance)
                    .map(LookupSwitchInstruction.class::cast)
                    .toList();
            assertThat(switches).hasSize(1);
            assertThat(switches.getFirst().cases()).hasSize(keys.length);
        }

        Method select = define(compiled).getMethod("select", int.class);
        int low = keys[0];
        int high = keys[keys.length - 1];
        if (low > Integer.MIN_VALUE) {
            assertThat(select.invoke(null, low - 1)).isEqualTo(-1);
        }
        if (high < Integer.MAX_VALUE) {
            assertThat(select.invoke(null, high + 1)).isEqualTo(-1);
        }
        for (int index = 0; index < keys.length; index++) {
            assertThat(select.invoke(null, keys[index])).isEqualTo(100 + index);
            if (index > 0 && (long) keys[index] - keys[index - 1] > 1L) {
                assertThat(select.invoke(null, keys[index - 1] + 1)).isEqualTo(-1);
            }
        }
    }

    @Test
    void testNarrowPrimitiveArrayStores()
            throws Exception
    {
        ClassDefinition classDefinition = generatedClass("PrimitiveArrays");
        Parameter booleans = Parameter.arg("booleans", boolean[].class);
        Parameter bytes = Parameter.arg("bytes", byte[].class);
        Parameter chars = Parameter.arg("chars", char[].class);
        Parameter shorts = Parameter.arg("shorts", short[].class);
        MethodDefinition method = classDefinition.method("update", CD_void, booleans, bytes, chars, shorts).access(PUBLIC, STATIC);
        method.body()
                .append(booleans.setElement(0, constantTrue()))
                .append(bytes.setElement(0, constantInt(11).cast(byte.class)))
                .append(chars.setElement(0, constantInt(12).cast(char.class)))
                .append(shorts.setElement(0, constantInt(13).cast(short.class)))
                .ret();

        Class<?> generated = define(classDefinition.build());
        boolean[] booleanValues = new boolean[1];
        byte[] byteValues = new byte[1];
        char[] charValues = new char[1];
        short[] shortValues = new short[1];
        generated.getMethod("update", boolean[].class, byte[].class, char[].class, short[].class)
                .invoke(null, booleanValues, byteValues, charValues, shortValues);

        assertThat(booleanValues).containsExactly(true);
        assertThat(byteValues).containsExactly((byte) 11);
        assertThat(charValues).containsExactly((char) 12);
        assertThat(shortValues).containsExactly((short) 13);
    }

    @Test
    void testReflectiveConstructorUsesDeclaredDescriptor()
            throws Exception
    {
        ClassDefinition classDefinition = generatedClass("ConstructorDescriptor");
        MethodDefinition method = classDefinition.method("length", CD_int).access(PUBLIC, STATIC);
        method.body().append(BytecodeExpressions.newInstance(WidenedConstructor.class, constantString("value"))
                .invoke("value", Object.class)
                .cast(String.class)
                .invoke("length", int.class)
                .ret());

        assertThat(define(classDefinition.build()).getMethod("length").invoke(null)).isEqualTo(5);
    }

    @Test
    void testReflectiveConstructorResolvesNonJdkAndGeneratedArguments()
            throws Exception
    {
        ClassDefinition classDefinition = generatedClass("NonJdkConstructorArgs");

        // Non-JDK reference array passed to Object parameter
        classDefinition.method("nonJdkArrayToObject", Object.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(WidenedConstructor.class, newArray(SubValue[].class, 2)).invoke("value", Object.class));

        // Generated (not yet defined) class passed to Object parameter
        classDefinition.defaultConstructor().access(PUBLIC);
        classDefinition.method("generatedToObject", Object.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(WidenedConstructor.class, BytecodeExpressions.newInstance(classDefinition.type(), MethodTypeDesc.of(CD_void)))
                        .invoke("value", Object.class));

        // Non-JDK subtype and subtype array passed to non-JDK base type parameter
        classDefinition.method("subtypeToBase", BaseValue.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(BaseValueHolder.class, BytecodeExpressions.newInstance(SubValue.class)).invoke("value", BaseValue.class));
        classDefinition.method("subtypeArrayToBaseArray", BaseValue[].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(BaseValueArrayHolder.class, newArray(SubValue[].class, 3)).invoke("values", BaseValue[].class));

        // Non-JDK subtype passed to boot (RuntimeException) and platform (SQLException) JDK constructors
        classDefinition.method("appExceptionToRuntimeException", RuntimeException.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(RuntimeException.class, BytecodeExpressions.newInstance(AppException.class)));
        classDefinition.method("appExceptionToSqlException", SQLException.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(SQLException.class, BytecodeExpressions.newInstance(AppException.class)));

        // Generated array passed to Object[], Cloneable, Serializable, and nested array parameters
        classDefinition.method("generatedArrayToObjectArray", Object[].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(ObjectArrayHolder.class, newArray(classDefinition.type().arrayType(), 2)).invoke("values", Object[].class));
        classDefinition.method("generatedArrayToCloneable", Cloneable.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(CloneableHolder.class, newArray(classDefinition.type().arrayType(), 1)).invoke("value", Cloneable.class));
        classDefinition.method("generatedArrayToSerializable", Serializable.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(SerializableHolder.class, newArray(classDefinition.type().arrayType(), 1)).invoke("value", Serializable.class));
        classDefinition.method("generatedMatrixOverload", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(NestedArrayHolder.class, constantNull(classDefinition.type().arrayType(2))).invoke("selected", String.class));
        classDefinition.method("stringCubeOverload", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(NestedArrayHolder.class, newArray(String[][][].class, 1)).invoke("selected", String.class));
        classDefinition.method("stringCubeToObjectMatrix", Object[][].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(ObjectMatrixHolder.class, newArray(String[][][].class, 1)).invoke("values", Object[][].class));
        classDefinition.method("stringMatrixToCloneableArray", Cloneable[].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(CloneableArrayHolder.class, newArray(String[][].class, 1)).invoke("values", Cloneable[].class));
        classDefinition.method("intMatrixToObjectArray", Object[].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(ObjectArrayHolder.class, newArray(int[][].class, 1)).invoke("values", Object[].class));
        classDefinition.method("intMatrixToCloneableArray", Cloneable[].class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(CloneableArrayHolder.class, newArray(int[][].class, 1)).invoke("values", Cloneable[].class));

        // Most-specific, exact, and strict vs narrowing primitive overload selection
        classDefinition.method("mostSpecificSubtype", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(OverloadedHolder.class, BytecodeExpressions.newInstance(SubValue.class)).invoke("selected", String.class));
        classDefinition.method("exactOverload", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(OverloadedHolder.class, BytecodeExpressions.newInstance(BaseValue.class)).invoke("selected", String.class));
        classDefinition.method("mostSpecificArray", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(OverloadedArrayHolder.class, newArray(SubValue[].class, 1)).invoke("selected", String.class));
        classDefinition.method("stringBuilderExact", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(StringBuilder.class, constantString("ok")).invoke("toString", String.class));
        classDefinition.method("narrowIntExact", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(NarrowIntHolder.class, constantInt(7)).invoke("selected", String.class));
        Parameter shortArg = Parameter.arg("value", short.class);
        classDefinition.method("shortPrefersIntOverByte", String.class, shortArg).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(NarrowIntHolder.class, shortArg).invoke("selected", String.class));
        Parameter mixedShortArg = Parameter.arg("value", short.class);
        classDefinition.method("mixedPrefersNonNarrowing", String.class, mixedShortArg).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(MixedNarrowHolder.class, BytecodeExpressions.newInstance(SubValue.class), mixedShortArg).invoke("selected", String.class));
        classDefinition.method("narrowingFallbackWhenOnlyMatch", byte.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(ByteHolder.class, constantInt(7)).invoke("value", byte.class));

        // Unloadable generated argument still rules out final classes and array parameters
        classDefinition.method("generatedVsFinalString", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(StringOrObjectHolder.class, BytecodeExpressions.newInstance(classDefinition.type(), MethodTypeDesc.of(CD_void)))
                        .invoke("selected", String.class));
        classDefinition.method("generatedVsArrayParam", String.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(ArrayOrObjectHolder.class, BytecodeExpressions.newInstance(classDefinition.type(), MethodTypeDesc.of(CD_void)))
                        .invoke("selected", String.class));

        Class<?> generated = define(classDefinition.build());
        assertThat(generated.getMethod("nonJdkArrayToObject").invoke(null)).isExactlyInstanceOf(SubValue[].class);
        assertThat(generated.getMethod("generatedToObject").invoke(null)).isInstanceOf(generated);
        assertThat(generated.getMethod("subtypeToBase").invoke(null)).isInstanceOf(SubValue.class);
        Object subtypeArray = generated.getMethod("subtypeArrayToBaseArray").invoke(null);
        assertThat(subtypeArray).isExactlyInstanceOf(SubValue[].class);
        assertThat((BaseValue[]) subtypeArray).hasSize(3);
        assertThat(((RuntimeException) generated.getMethod("appExceptionToRuntimeException").invoke(null)).getCause()).isInstanceOf(AppException.class);
        assertThat(((SQLException) generated.getMethod("appExceptionToSqlException").invoke(null)).getCause()).isInstanceOf(AppException.class);
        Object generatedObjectArray = generated.getMethod("generatedArrayToObjectArray").invoke(null);
        assertThat(generatedObjectArray).isExactlyInstanceOf(generated.arrayType());
        assertThat((Object[]) generatedObjectArray).hasSize(2);
        assertThat(generated.getMethod("generatedArrayToCloneable").invoke(null)).isExactlyInstanceOf(generated.arrayType());
        assertThat(generated.getMethod("generatedArrayToSerializable").invoke(null)).isExactlyInstanceOf(generated.arrayType());
        assertThat(generated.getMethod("generatedMatrixOverload").invoke(null)).isEqualTo("Object[][]");
        assertThat(generated.getMethod("stringCubeOverload").invoke(null)).isEqualTo("Object[][]");
        assertThat(generated.getMethod("stringCubeToObjectMatrix").invoke(null)).isExactlyInstanceOf(String[][][].class);
        assertThat(generated.getMethod("stringMatrixToCloneableArray").invoke(null)).isExactlyInstanceOf(String[][].class);
        assertThat(generated.getMethod("intMatrixToObjectArray").invoke(null)).isExactlyInstanceOf(int[][].class);
        assertThat(generated.getMethod("intMatrixToCloneableArray").invoke(null)).isExactlyInstanceOf(int[][].class);
        assertThat(generated.getMethod("mostSpecificSubtype").invoke(null)).isEqualTo("BaseValue");
        assertThat(generated.getMethod("exactOverload").invoke(null)).isEqualTo("BaseValue");
        assertThat(generated.getMethod("mostSpecificArray").invoke(null)).isEqualTo("BaseValue[]");
        assertThat(generated.getMethod("stringBuilderExact").invoke(null)).isEqualTo("ok");
        assertThat(generated.getMethod("narrowIntExact").invoke(null)).isEqualTo("int");
        assertThat(generated.getMethod("shortPrefersIntOverByte", short.class).invoke(null, (short) 1)).isEqualTo("int");
        assertThat(generated.getMethod("mixedPrefersNonNarrowing", short.class).invoke(null, (short) 1)).isEqualTo("BaseValue,int");
        assertThat(generated.getMethod("narrowingFallbackWhenOnlyMatch").invoke(null)).isEqualTo((byte) 7);
        assertThat(generated.getMethod("generatedVsFinalString").invoke(null)).isEqualTo("Object");
        assertThat(generated.getMethod("generatedVsArrayParam").invoke(null)).isEqualTo("Object");

        // Owner-loader-only resolution: generated subclass and generated owner share a dedicated definer loader
        StandardClassDefiner isolatedDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassDefinition generatedSub = generatedClass("IsolatedSubValue").superClass(BaseValue.class);
        generatedSub.defaultConstructor().access(PUBLIC);
        Class<?> generatedSubClass = isolatedDefiner.defineClass(generatedSub.build());

        ClassDefinition generatedOwner = generatedClass("IsolatedOwner");
        FieldDefinition valueField = generatedOwner.field("value", BaseValue.class).access(PUBLIC, FINAL).build();
        Parameter valueParam = Parameter.arg("value", BaseValue.class);
        MethodDefinition ownerCtor = generatedOwner.constructor(valueParam).access(PUBLIC);
        ownerCtor.body()
                .invokeSuperConstructor()
                .append(ownerCtor.thisVariable().setField(valueField, valueParam))
                .ret();
        Class<?> generatedOwnerClass = isolatedDefiner.defineClass(generatedOwner.build());

        ClassDefinition caller = generatedClass("IsolatedOwnerCaller");
        caller.method("create", BaseValue.class).access(PUBLIC, STATIC)
                .body().ret(BytecodeExpressions.newInstance(
                                generatedOwnerClass,
                                BytecodeExpressions.newInstance(generatedSub.type(), MethodTypeDesc.of(CD_void)))
                        .getField(valueField));
        Class<?> callerClass = isolatedDefiner.defineClass(caller.build());
        assertThat(callerClass.getMethod("create").invoke(null)).isExactlyInstanceOf(generatedSubClass);

        // Incompatible, truly ambiguous, narrow-int ambiguous, and unloadable-unknown cases are rejected
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(BaseValueHolder.class, constantString("wrong")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No compatible public constructor found");
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(ObjectArrayHolder.class, newArray(int[].class, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No compatible public constructor found");
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(ObjectMatrixHolder.class, newArray(int[][].class, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No compatible public constructor found");
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(AmbiguousHolder.class, constantNull(SubValue.class), constantNull(SubValue.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Constructor is ambiguous");
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(TwoNarrowHolder.class, constantInt(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Constructor is ambiguous");
        ClassDesc undefinedType = generatedClass("UndefinedArg").type();
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(MarkerOrObjectHolder.class, constantNull(undefinedType)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provide an exact MethodTypeDesc");
        assertThatThrownBy(() -> BytecodeExpressions.newInstance(OverloadedArrayHolder.class, constantNull(undefinedType.arrayType())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provide an exact MethodTypeDesc");
    }

    @Test
    void testForInitializerCopiesRemainIndependent()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = generatedClass("ForCopies");
        Parameter input = Parameter.arg("input", int.class);
        MethodDefinition updateCopy = definition.method("updateCopy", int.class, input).access(PUBLIC, STATIC);
        CodeBlock.Builder initializer = CodeBlock.blockBuilder();
        Variable counter = initializer.declare("counter", input);
        updateCopy.body()
                .append(ForLoop.builder()
                        .initialize(initializer.build())
                        .condition(counter.lessThan(constantInt(2)))
                        .update(counter.set(counter.add(constantInt(1))))
                        .body(CodeBlock.block())
                        .build())
                .ret(input);

        MethodDefinition updateSource = definition.method("updateSource", int.class).access(PUBLIC, STATIC);
        Variable source = updateSource.body().declare("source", constantInt(0));
        CodeBlock.Builder copyInitializer = CodeBlock.blockBuilder();
        Variable copy = copyInitializer.declare("copy", source);
        updateSource.body()
                .append(ForLoop.builder()
                        .initialize(copyInitializer.build())
                        .condition(source.lessThan(constantInt(2)))
                        .body(CodeBlock.block(source.increment(), copy.ret()))
                        .build())
                .ret(constantInt(-1));

        Class<?> generated = define(definition.build());
        assertThat(generated.getMethod("updateCopy", int.class).invoke(null, 0)).isEqualTo(0);
        assertThat(generated.getMethod("updateSource").invoke(null)).isEqualTo(0);
    }

    @Test
    void testLocalCopiesRemainIndependentWhenEitherVariableIsWrittenLater()
            throws Exception
    {
        ClassDefinition classDefinition = generatedClass("LocalCopies");

        Parameter copyInput = Parameter.arg("input", int.class);
        MethodDefinition copyBeforeSourceWrite = classDefinition.method("copyBeforeSourceWrite", CD_int, copyInput).access(PUBLIC, STATIC);
        Variable source = copyBeforeSourceWrite.body().declare("source", copyInput);
        Variable copy = copyBeforeSourceWrite.body().declare("copy", source);
        copyBeforeSourceWrite.body()
                .append(source.set(constantInt(99)))
                .ret(copy);

        Parameter sourceInput = Parameter.arg("input", int.class);
        MethodDefinition sourceBeforeCopyWrite = classDefinition.method("sourceBeforeCopyWrite", CD_int, sourceInput).access(PUBLIC, STATIC);
        source = sourceBeforeCopyWrite.body().declare("source", sourceInput);
        copy = sourceBeforeCopyWrite.body().declare("copy", source);
        sourceBeforeCopyWrite.body()
                .append(copy.set(constantInt(99)))
                .ret(source);

        Class<?> generated = define(classDefinition.build());
        assertThat(generated.getMethod("copyBeforeSourceWrite", int.class).invoke(null, 42)).isEqualTo(42);
        assertThat(generated.getMethod("sourceBeforeCopyWrite", int.class).invoke(null, 42)).isEqualTo(42);
    }

    @Test
    void testRedundantCheckcastsAreElidedAndRequiredCheckcastsStay()
            throws Exception
    {
        ClassDefinition classDefinition = generatedClass("ElideCheckcast");
        FieldDefinition label = classDefinition.field("label", String.class).access(PRIVATE, FINAL).build();
        Parameter labelParam = Parameter.arg("label", String.class);
        MethodDefinition initWithLabel = classDefinition.constructor(labelParam).access(PUBLIC);
        initWithLabel.body()
                .invokeSuperConstructor()
                .append(initWithLabel.thisVariable().setField(label, labelParam))
                .ret();

        Parameter stringParam = Parameter.arg("value", String.class);
        classDefinition.method("upcastToObject", CD_Object, stringParam)
                .access(PUBLIC, STATIC)
                .body()
                .ret(stringParam.cast(Object.class));

        Parameter sameParam = Parameter.arg("value", String.class);
        classDefinition.method("identityCast", CD_String, sameParam)
                .access(PUBLIC, STATIC)
                .body()
                .ret(sameParam.cast(String.class));

        Parameter boxedLong = Parameter.arg("value", Long.class);
        classDefinition.method("unboxExactWrapper", CD_long, boxedLong)
                .access(PUBLIC, STATIC)
                .body()
                .ret(boxedLong.cast(long.class));

        Parameter objectToLong = Parameter.arg("value", Object.class);
        classDefinition.method("unboxObject", CD_long, objectToLong)
                .access(PUBLIC, STATIC)
                .body()
                .ret(objectToLong.cast(long.class));

        Parameter objectParam = Parameter.arg("value", Object.class);
        classDefinition.method("downcastToString", CD_String, objectParam)
                .access(PUBLIC, STATIC)
                .body()
                .ret(objectParam.cast(String.class));

        Parameter objectForLocal = Parameter.arg("value", Object.class);
        MethodDefinition localCast = classDefinition.method("castMutableLocal", CD_String, objectForLocal)
                .access(PUBLIC, STATIC);
        Variable local = localCast.body().declare(String.class, "local");
        localCast.body()
                .append(local.set(objectForLocal))
                .ret(local.cast(String.class));

        // Reassigning `this` widens its verifier slot; casting back to the owner must keep checkcast.
        Parameter replacement = Parameter.arg("replacement", Object.class);
        MethodDefinition reassignedThis = classDefinition.method("reassignedThis", CD_String, replacement)
                .access(PUBLIC);
        reassignedThis.body()
                .append(reassignedThis.thisVariable().set(replacement))
                .ret(reassignedThis.thisVariable().cast(classDefinition.type()).getField(label));

        // Interface slots accept any object in the verifier, so cast(Runnable) must remain.
        Parameter runnableParam = Parameter.arg("runnable", Runnable.class);
        classDefinition.method("interfaceIdentityCast", classDesc(Runnable.class), runnableParam)
                .access(PUBLIC, STATIC)
                .body()
                .ret(runnableParam.cast(Runnable.class));

        // Verifier accepts Object in an interface slot but not an array; array-to-Object cast must remain.
        classDefinition.method("arrayAsObjectReturnedAsRunnable", classDesc(Runnable.class))
                .access(PUBLIC, STATIC)
                .body()
                .ret(newArray(String[].class, 0).cast(Object.class));

        // An Object variable holding an array has verifier type String[], so variable.cast(Object) must remain.
        MethodDefinition arrayInObjectLocal = classDefinition.method("arrayInObjectLocalReturnedAsRunnable", classDesc(Runnable.class))
                .access(PUBLIC, STATIC);
        Variable arrayLocal = arrayInObjectLocal.body().declare(Object.class, "arrayLocal");
        arrayInObjectLocal.body()
                .append(arrayLocal.set(newArray(String[].class, 0)))
                .ret(arrayLocal.cast(Object.class));

        CompiledClass compiledClass = compile(classDefinition);

        assertThat(opcodes(code(compiledClass, "upcastToObject"))).doesNotContain(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "identityCast"))).doesNotContain(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "unboxExactWrapper"))).doesNotContain(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "unboxObject"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "downcastToString"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "castMutableLocal"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "reassignedThis"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "interfaceIdentityCast"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "arrayAsObjectReturnedAsRunnable"))).contains(Opcode.CHECKCAST);
        assertThat(opcodes(code(compiledClass, "arrayInObjectLocalReturnedAsRunnable"))).contains(Opcode.CHECKCAST);

        Class<?> generated = define(compiledClass);
        assertThat(generated.getMethod("upcastToObject", String.class).invoke(null, "hi")).isEqualTo("hi");
        assertThat(generated.getMethod("identityCast", String.class).invoke(null, "hi")).isEqualTo("hi");
        assertThat(generated.getMethod("unboxExactWrapper", Long.class).invoke(null, 42L)).isEqualTo(42L);
        assertThat(generated.getMethod("unboxObject", Object.class).invoke(null, 42L)).isEqualTo(42L);
        assertThat(generated.getMethod("downcastToString", Object.class).invoke(null, "hi")).isEqualTo("hi");
        assertThat(generated.getMethod("castMutableLocal", Object.class).invoke(null, "hi")).isEqualTo("hi");
        Object first = generated.getConstructor(String.class).newInstance("first");
        Object second = generated.getConstructor(String.class).newInstance("second");
        assertThat(generated.getMethod("reassignedThis", Object.class).invoke(first, second)).isEqualTo("second");
        Runnable runnable = () -> {};
        assertThat(generated.getMethod("interfaceIdentityCast", Runnable.class).invoke(null, runnable)).isSameAs(runnable);
        assertThat(generated.getMethod("arrayAsObjectReturnedAsRunnable").invoke(null)).isInstanceOf(String[].class);
        assertThat(generated.getMethod("arrayInObjectLocalReturnedAsRunnable").invoke(null)).isInstanceOf(String[].class);
    }

    @Test
    void testHiddenClassOwnerNameCastIsNotElided()
            throws Exception
    {
        // Hidden class deliberately shares the binary name of a loaded class (WidenedConstructor).
        // The parameter descriptor resolves to the loaded class while `checkcast` to `this_class`
        // establishes the hidden class type so field access on the hidden class verifies.
        ClassDesc sharedName = classDesc(WidenedConstructor.class);
        ClassDefinition classDefinition = ClassDefinition.define(sharedName).access(PUBLIC, FINAL);
        FieldDefinition hiddenField = classDefinition.field("hiddenField", String.class).access(PRIVATE, FINAL).build();
        Parameter value = Parameter.arg("value", sharedName);
        classDefinition.method("readHiddenField", CD_String, value)
                .access(PUBLIC, STATIC)
                .body()
                .ret(value.cast(sharedName).getField(hiddenField));

        CompiledClass compiledClass = compile(classDefinition);

        assertThat(opcodes(code(compiledClass, "readHiddenField"))).contains(Opcode.CHECKCAST);
        Class<?> generated = define(compiledClass);
        assertThat(generated.getMethod("readHiddenField", WidenedConstructor.class)).isNotNull();
    }

    @Test
    void testGeneratedBundleClassCastElidedAndInterfaceCastKept()
    {
        // A generated class in the same bundle is known not to be an interface, so identity checkcast is elided.
        ClassDesc generatedClassType = ClassDesc.of(getClass().getPackageName() + ".GeneratedClassTarget" + NEXT_CLASS_ID.incrementAndGet());
        ClassDefinition holder = generatedClass("GeneratedClassCastHolder");
        Parameter value = Parameter.arg("value", generatedClassType);
        holder.method("identity", generatedClassType, value)
                .access(PUBLIC, STATIC)
                .body()
                .ret(value.cast(generatedClassType));

        ClassDefinition target = ClassDefinition.define(generatedClassType).access(PUBLIC, FINAL);
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledClassBundle bundle = ClassCompiler.forTarget(definer.compilationTarget())
                .compileClassBundle(List.of(target.build(), holder.build()));
        assertThat(opcodes(code(bundle.classfile(holder.type()), "identity"))).doesNotContain(Opcode.CHECKCAST);

        // When target is a generated interface in the bundle, checkcast must stay.
        ClassDesc ifaceType = ClassDesc.of(getClass().getPackageName() + ".GeneratedInterfaceTarget" + NEXT_CLASS_ID.incrementAndGet());
        ClassDefinition iface = ClassDefinition.defineInterface(ifaceType).access(PUBLIC);
        ClassDefinition ifaceHolder = generatedClass("GeneratedInterfaceCastHolder");
        Parameter ifaceValue = Parameter.arg("value", ifaceType);
        ifaceHolder.method("identity", ifaceType, ifaceValue)
                .access(PUBLIC, STATIC)
                .body()
                .ret(ifaceValue.cast(ifaceType));
        CompiledClassBundle ifaceBundle = ClassCompiler.forTarget(definer.compilationTarget())
                .compileClassBundle(List.of(iface.build(), ifaceHolder.build()));
        assertThat(opcodes(code(ifaceBundle.classfile(ifaceHolder.type()), "identity"))).contains(Opcode.CHECKCAST);
    }

    private ClassDefinition generatedClass(String suffix)
    {
        ClassDesc type = ClassDesc.of(getClass().getPackageName() + ".Generated" + suffix + NEXT_CLASS_ID.incrementAndGet());
        return ClassDefinition.define(type).access(PUBLIC, FINAL);
    }

    private static CompiledClass compile(ClassDefinition definition)
    {
        return ClassCompiler.forTarget(CompilationTarget.forLookup(MethodHandles.lookup())).compileClass(definition.build());
    }

    private static CodeAttribute code(CompiledClass compiled, String name)
    {
        return code(compiled.classfile(), name);
    }

    private static CodeAttribute code(byte[] classfile, String name)
    {
        return ClassFile.of().parse(classfile).methods().stream()
                .filter(method -> method.methodName().equalsString(name))
                .findFirst()
                .orElseThrow()
                .findAttribute(Attributes.code())
                .orElseThrow();
    }

    private static List<Opcode> opcodes(CodeAttribute code)
    {
        return code.elementStream()
                .filter(Instruction.class::isInstance)
                .map(Instruction.class::cast)
                .map(Instruction::opcode)
                .toList();
    }

    private static Class<?> define(ClassModel definition)
    {
        return define(ClassCompiler.forTarget(CompilationTarget.forLookup(MethodHandles.lookup())).compileClass(definition));
    }

    private static Class<?> define(CompiledClass compiled)
    {
        return defineHidden(MethodHandles.lookup(), compiled).lookupClass();
    }

    public static final class WidenedConstructor
    {
        private final Object value;

        public WidenedConstructor(Object value)
        {
            this.value = value;
        }

        public Object value()
        {
            return value;
        }
    }

    public static class BaseValue {}

    public static final class SubValue
            extends BaseValue {}

    public interface Marker {}

    public record BaseValueHolder(BaseValue value) {}

    public static final class BaseValueArrayHolder
    {
        private final BaseValue[] values;

        public BaseValueArrayHolder(BaseValue[] values)
        {
            this.values = values;
        }

        public BaseValue[] values()
        {
            return values;
        }
    }

    public static final class ObjectArrayHolder
    {
        private final Object[] values;

        public ObjectArrayHolder(Object[] values)
        {
            this.values = values;
        }

        public Object[] values()
        {
            return values;
        }
    }

    public record CloneableHolder(Cloneable value) {}

    public record SerializableHolder(Serializable value) {}

    public static final class OverloadedHolder
    {
        private final String selected;

        public OverloadedHolder(Object value)
        {
            this.selected = "Object";
        }

        public OverloadedHolder(BaseValue value)
        {
            this.selected = "BaseValue";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class OverloadedArrayHolder
    {
        private final String selected;

        public OverloadedArrayHolder(Object[] values)
        {
            this.selected = "Object[]";
        }

        public OverloadedArrayHolder(BaseValue[] values)
        {
            this.selected = "BaseValue[]";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class NarrowIntHolder
    {
        private final String selected;

        public NarrowIntHolder(byte value)
        {
            this.selected = "byte";
        }

        public NarrowIntHolder(int value)
        {
            this.selected = "int";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class StringOrObjectHolder
    {
        private final String selected;

        public StringOrObjectHolder(String value)
        {
            this.selected = "String";
        }

        public StringOrObjectHolder(Object value)
        {
            this.selected = "Object";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class ArrayOrObjectHolder
    {
        private final String selected;

        public ArrayOrObjectHolder(BaseValue[] values)
        {
            this.selected = "BaseValue[]";
        }

        public ArrayOrObjectHolder(Object value)
        {
            this.selected = "Object";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class MarkerOrObjectHolder
    {
        public MarkerOrObjectHolder(Marker value) {}

        public MarkerOrObjectHolder(Object value) {}
    }

    public static final class NestedArrayHolder
    {
        private final String selected;

        public NestedArrayHolder(Object[] values)
        {
            this.selected = "Object[]";
        }

        public NestedArrayHolder(Object[][] values)
        {
            this.selected = "Object[][]";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class ObjectMatrixHolder
    {
        private final Object[][] values;

        public ObjectMatrixHolder(Object[][] values)
        {
            this.values = values;
        }

        public Object[][] values()
        {
            return values;
        }
    }

    public static final class CloneableArrayHolder
    {
        private final Cloneable[] values;

        public CloneableArrayHolder(Cloneable[] values)
        {
            this.values = values;
        }

        public Cloneable[] values()
        {
            return values;
        }
    }

    public static final class MixedNarrowHolder
    {
        private final String selected;

        public MixedNarrowHolder(BaseValue first, int second)
        {
            this.selected = "BaseValue,int";
        }

        public MixedNarrowHolder(Object first, byte second)
        {
            this.selected = "Object,byte";
        }

        public String selected()
        {
            return selected;
        }
    }

    public static final class TwoNarrowHolder
    {
        public TwoNarrowHolder(byte value) {}

        public TwoNarrowHolder(short value) {}
    }

    public record ByteHolder(byte value) {}

    public static final class AmbiguousHolder
    {
        public AmbiguousHolder(Object first, BaseValue second) {}

        public AmbiguousHolder(BaseValue first, Object second) {}
    }

    public static final class AppException
            extends Exception {}
}
