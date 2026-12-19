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

import java.lang.classfile.constantpool.ConstantPoolException;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static io.airlift.classfile.BytecodeExpressions.classData;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.lang.reflect.AccessFlag.SUPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestCompilationLimits
{
    private static final AtomicLong NEXT_ID = new AtomicLong();

    @Test
    void testReal64KiBMethodCodeLimitThrowsLimitException()
    {
        ClassDesc type = uniqueType("HugeMethod");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable sum = evaluate.body().declare("sum", constantInt(0));
        // An indivisible while loop prevents statement splitting so the method exceeds the real 64 KiB JVM code limit.
        CodeBlock.Builder loopBody = CodeBlock.blockBuilder();
        for (int index = 0; index < 20_000; index++) {
            loopBody.append(sum.set(sum.add(constantInt(1_000_000))));
        }
        evaluate.body()
                .append(WhileLoop.builder()
                        .condition(constantFalse())
                        .body(loopBody.build())
                        .build())
                .ret(sum);
        ClassModel model = definition.build();

        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("JVM method code limit of 65535 bytes")
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessageContaining("Code length ")
                .hasMessageContaining("is outside the allowed range");
        assertThatThrownBy(() -> compiler.compileClassBundle(List.of(model)))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("JVM method code limit of 65535 bytes");
        assertThatThrownBy(() -> compiler.compileUnit(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("JVM method code limit of 65535 bytes");
    }

    @Test
    void testConstantPoolOverflowAcrossMethodsThrowsLimitException()
    {
        ClassDesc type = uniqueType("ConstantPoolMethods");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int methodIndex = 0; methodIndex < 40; methodIndex++) {
            MethodDefinition method = definition.method("touch" + methodIndex, void.class).access(PUBLIC, STATIC);
            for (int index = 0; index < 900; index++) {
                method.body().append(constantString("cp-method-" + methodIndex + "-" + index).pop());
            }
            method.body().ret();
        }
        ClassModel model = definition.build();
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("constant-pool");
        assertThatThrownBy(() -> compiler.compileUnit(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("constant-pool");
    }

    @Test
    void testConstantPoolOverflowViaFieldsThrowsLimitException()
    {
        ClassDesc type = uniqueType("ConstantPoolFields");
        ArrayList<FieldDefinition> fields = new ArrayList<>(25_000);
        for (int index = 0; index < 25_000; index++) {
            new FieldDefinition.Builder(fields::add, type, "f" + index, CD_String)
                    .access(PUBLIC, STATIC, FINAL)
                    .constantValue("field-constant-" + index)
                    .build();
        }
        ClassModel model = classModel(type, fields, List.of());
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("constant-pool");
    }

    @Test
    void testConstantPoolOverflowMidMethodEmissionThrowsLimitException()
    {
        ClassDesc type = uniqueType("ConstantPoolMidMethod");
        ArrayList<FieldDefinition> fields = new ArrayList<>(22_000);
        for (int index = 0; index < 22_000; index++) {
            new FieldDefinition.Builder(fields::add, type, "f" + index, CD_String)
                    .access(PUBLIC, STATIC, FINAL)
                    .constantValue("mid-method-constant-" + index)
                    .build();
        }
        MethodDefinition.Model invokeMethod = new MethodDefinition.Model(
                type,
                Set.of(PUBLIC, STATIC),
                "invoke",
                MethodTypeDesc.of(CD_int),
                List.of(),
                List.of(),
                Optional.empty(),
                Optional.of(CodeBlock.block(invokeStatic(Math.class, "abs", int.class, constantInt(-7)).ret())),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                List.of());
        ClassModel model = classModel(type, fields, List.of(invokeMethod));
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("constant-pool")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testUtf8StringConstantLengthLimit()
            throws Exception
    {
        String maxString = "a".repeat(65_535);
        ClassDefinition valid = ClassDefinition.define(uniqueType("MaxUtf8String")).access(PUBLIC, FINAL);
        valid.method("value", String.class).access(PUBLIC, STATIC).body().ret(constantString(maxString));
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        Class<?> generated = definer.defineClass(valid.build());
        assertThat(generated.getMethod("value").invoke(null)).isEqualTo(maxString);

        String oversizedString = "a".repeat(65_536);
        ClassDefinition invalid = ClassDefinition.define(uniqueType("OversizedUtf8String")).access(PUBLIC, FINAL);
        invalid.method("value", String.class).access(PUBLIC, STATIC).body().ret(constantString(oversizedString));
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        assertThatThrownBy(() -> compiler.compileClass(invalid.build()))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("JVM UTF-8 constant length limit of 65535 bytes")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testLocalVariableSlotLimit()
            throws Exception
    {
        ClassDefinition valid = ClassDefinition.define(uniqueType("MaxLocals")).access(PUBLIC, FINAL);
        MethodDefinition validMethod = valid.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 32_767; index++) {
            validMethod.body().declare(long.class, "local" + index);
        }
        validMethod.body().ret(constantInt(42));
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        Class<?> generated = definer.defineClass(valid.build());
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);

        ClassDefinition invalid = ClassDefinition.define(uniqueType("TooManyLocals")).access(PUBLIC, FINAL);
        MethodDefinition invalidMethod = invalid.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 32_768; index++) {
            invalidMethod.body().declare(long.class, "local" + index);
        }
        invalidMethod.body().ret(constantInt(42));
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        assertThatThrownBy(() -> compiler.compileClass(invalid.build()))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("exceeds the JVM limit of 65535 local-variable slots");
    }

    @Test
    void testFieldAndMethodCountLimits()
    {
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        ClassDesc tooManyFieldsType = uniqueType("TooManyFields");
        ArrayList<FieldDefinition> fields = new ArrayList<>(65_536);
        for (int index = 0; index < 65_536; index++) {
            new FieldDefinition.Builder(fields::add, tooManyFieldsType, "f" + index, CD_int)
                    .access(PUBLIC, STATIC)
                    .build();
        }
        ClassModel tooManyFields = classModel(tooManyFieldsType, fields, List.of());
        assertThatThrownBy(() -> compiler.compileClass(tooManyFields))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("declares 65536 fields, above the JVM limit of 65535");

        ClassDesc tooManyMethodsType = uniqueType("TooManyMethods");
        ArrayList<MethodDefinition.Model> methods = new ArrayList<>(65_536);
        Set<AccessFlag> methodAccess = Set.of(PUBLIC, STATIC);
        MethodTypeDesc voidNoArgs = MethodTypeDesc.of(CD_void);
        Optional<CodeBlock> returnBody = Optional.of(CodeBlock.blockBuilder().ret().build());
        for (int index = 0; index < 65_536; index++) {
            methods.add(new MethodDefinition.Model(
                    tooManyMethodsType,
                    methodAccess,
                    "m" + index,
                    voidNoArgs,
                    List.of(),
                    List.of(),
                    Optional.empty(),
                    returnBody,
                    List.of(),
                    Optional.empty(),
                    Optional.empty(),
                    List.of(),
                    List.of()));
        }
        ClassModel tooManyMethods = classModel(tooManyMethodsType, List.of(), methods);
        assertThatThrownBy(() -> compiler.compileClass(tooManyMethods))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("declares 65536 methods, above the JVM limit of 65535");
    }

    @Test
    void testNonLimitCompilationFailuresAreNotLimitExceptions()
    {
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        ClassDefinition unresolved = ClassDefinition.define(uniqueType("UnresolvedType")).access(PUBLIC, FINAL);
        unresolved.field("missing", ClassDesc.of("io.airlift.classfile.NonExistentType")).access(PUBLIC).build();
        assertThatThrownBy(() -> compiler.compileClass(unresolved.build()))
                .isInstanceOf(CompilationException.class)
                .isNotInstanceOf(CompilationLimitException.class);

        ClassDefinition unassignable = ClassDefinition.define(uniqueType("UnassignableReturn")).access(PUBLIC, FINAL);
        unassignable.method("value", Integer.class).access(PUBLIC, STATIC).body().ret(constantString("wrong"));
        assertThatThrownBy(() -> compiler.compileClass(unassignable.build()))
                .isInstanceOf(CompilationException.class)
                .isNotInstanceOf(CompilationLimitException.class);

        ClassDefinition wrongPackage = ClassDefinition.define(ClassDesc.of("other.package.HiddenWrongPackage")).access(PUBLIC, FINAL);
        ClassCompiler hiddenCompiler = ClassCompiler.forTarget(CompilationTarget.forLookup(MethodHandles.lookup()));
        assertThatThrownBy(() -> hiddenCompiler.compileClass(wrongPackage.build()))
                .isInstanceOf(CompilationException.class)
                .isNotInstanceOf(CompilationLimitException.class);

        ClassDefinition wrongClassData = ClassDefinition.define(uniqueType("WrongClassData")).access(PUBLIC, FINAL);
        wrongClassData.method("value", String.class).access(PUBLIC, STATIC).body().ret(classData(String.class));
        assertThatThrownBy(() -> compiler.classData(123).compileClass(wrongClassData.build()))
                .isInstanceOf(CompilationException.class)
                .isNotInstanceOf(CompilationLimitException.class);
    }

    @Test
    void testJdkLimitExceptionTranslationDistinguishesLimitsFromBugs()
    {
        ClassDesc type = ClassDesc.of("io.airlift.classfile.TranslationTarget");

        // ConstantPoolException indicates bad pool indexes or malformed pool entries, not a size limit.
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new ConstantPoolException("Bad CP index: 0"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new ConstantPoolException("Bad CP index: 70000"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new ConstantPoolException("Unusable CP index: 5"))).isEmpty();

        // Zero-length code, non-positive indexes, negative slots, verifier/stack errors, and non-IAE are bugs.
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalArgumentException("Code length 0 is outside the allowed range in empty()V"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalArgumentException("0 is not a valid index. Entry: foo"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalArgumentException("-1 is not a valid index. Entry: foo"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalArgumentException("Invalid slot index :-1"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalArgumentException("Operand stack underflow at bytecode offset 0 of method foo()V"))).isEmpty();
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), new IllegalStateException("Constant pool is too large 70000"))).isEmpty();

        // Real JDK classfile limits translate to CompilationLimitException and preserve the cause.
        IllegalArgumentException codeTooLarge = new IllegalArgumentException("Code length 65536 is outside the allowed range in huge()V");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), codeTooLarge))
                .get()
                .satisfies(translated -> {
                    assertThat(translated).isInstanceOf(CompilationLimitException.class);
                    assertThat(translated.getCause()).isSameAs(codeTooLarge);
                });

        IllegalArgumentException poolTooLarge = new IllegalArgumentException("Constant pool is too large 65536");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), poolTooLarge))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(poolTooLarge));

        IllegalArgumentException poolIndexOverflow = new IllegalArgumentException("65536 is not a valid index. Entry: foo");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), poolIndexOverflow))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(poolIndexOverflow));

        IllegalArgumentException stringTooLong = new IllegalArgumentException("string too long");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), stringTooLong))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(stringTooLong));

        IllegalArgumentException descriptorTooLong = new IllegalArgumentException("String too long: 70000");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), descriptorTooLong))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(descriptorTooLong));

        IllegalArgumentException labelOverflow = new IllegalArgumentException("Label target offset overflow");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), labelOverflow))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(labelOverflow));

        IllegalArgumentException slotOverflow = new IllegalArgumentException("Invalid slot index :65536");
        assertThat(ClassCompiler.translateLimitException(type, Optional.empty(), slotOverflow))
                .get()
                .satisfies(translated -> assertThat(translated.getCause()).isSameAs(slotOverflow));
    }

    private static ClassModel classModel(ClassDesc type, List<FieldDefinition> fields, List<MethodDefinition.Model> methods)
    {
        return new ClassModel(
                Set.of(PUBLIC, FINAL, SUPER),
                type,
                CD_Object,
                List.of(),
                fields,
                methods,
                ClassKind.CLASS,
                List.of(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                List.of());
    }

    private static ClassDesc uniqueType(String prefix)
    {
        return ClassDesc.of(TestCompilationLimits.class.getPackageName() + ".Generated" + prefix + NEXT_ID.incrementAndGet());
    }
}
