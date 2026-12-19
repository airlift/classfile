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
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static java.lang.constant.ConstantDescs.CD_Object;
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
    void testConstantPoolOverflowDuringMethodEmission()
    {
        ClassDesc type = uniqueType("ConstantPoolMidMethod");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int methodIndex = 0; methodIndex < 37; methodIndex++) {
            MethodDefinition method = definition.method("touch" + methodIndex, void.class).access(PUBLIC, STATIC);
            for (int index = 0; index < 900; index++) {
                method.body().append(constantString("cp-mid-" + methodIndex + "-" + index).pop());
            }
            method.body().ret();
        }
        definition.method("invoke", int.class)
                .access(PUBLIC, STATIC)
                .body()
                .ret(invokeStatic(Math.class, "abs", int.class, constantInt(-7)));
        ClassModel model = definition.build();
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        // Prior methods push the pool count past 65,535 via ldc, so invokestatic fails in cpIndex.
        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageMatching("Generated class %s has constant-pool index \\d+, above the JVM limit of 65535".formatted(type.displayName()))
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessageContaining("is not a valid index.");
    }

    @Test
    void testConstantPoolOverflowCheckedAfterClassEmission()
    {
        ClassDesc type = uniqueType("ConstantPoolClassCheck");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int methodIndex = 0; methodIndex < 40; methodIndex++) {
            MethodDefinition method = definition.method("touch" + methodIndex, void.class).access(PUBLIC, STATIC);
            for (int index = 0; index < 900; index++) {
                method.body().append(constantString("cp-class-" + methodIndex + "-" + index).pop());
            }
            method.body().ret();
        }
        ClassModel model = definition.build();
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        // 1 (index 0) + 2 (thisClass) + 2 (Object) + 1 ("()V") + 40 (method names) + 72,000 (strings) = 72,046.
        String expectedMessage = "Generated class %s has constant-pool count 72046, above the JVM limit of 65535"
                .formatted(type.displayName());
        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage(expectedMessage)
                .hasNoCause();
        assertThatThrownBy(() -> compiler.compileUnit(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage(expectedMessage)
                .hasNoCause();
    }

    @Test
    void testConstantPoolOverflowWhileWritingClass()
    {
        ClassDesc type = uniqueType("ConstantPoolWrite");
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        // Reach constant-pool count 65,535 at the end of emitClass so ClassLimits.checkConstantPool
        // passes, then writing the "Code" attribute pushes the pool count to 65,536 when the class
        // is serialized:
        // 1 (index 0) + 2 (thisClass) + 2 (Object) + 1 ("()V") + 40 (method names) + 1 (int constant)
        // + 32,744 * 2 (Utf8 + String) = 65,535.
        int remainingStrings = 32_744;
        for (int methodIndex = 0; methodIndex < 40; methodIndex++) {
            MethodDefinition method = definition.method("touch" + methodIndex, void.class).access(PUBLIC, STATIC);
            if (methodIndex == 0) {
                method.body().append(constantInt(1_000_000).pop());
            }
            int count = Math.min(820, remainingStrings);
            for (int index = 0; index < count; index++) {
                method.body().append(constantString("cp-write-" + methodIndex + "-" + index).pop());
            }
            remainingStrings -= count;
            method.body().ret();
        }
        assertThat(remainingStrings).isZero();
        ClassModel model = definition.build();
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));

        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage("Generated class %s has constant-pool count 65536, above the JVM limit of 65535".formatted(type.displayName()))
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
        ClassDesc invalidType = uniqueType("OversizedUtf8String");
        ClassDefinition invalid = ClassDefinition.define(invalidType).access(PUBLIC, FINAL);
        invalid.method("value", String.class).access(PUBLIC, STATIC).body().ret(constantString(oversizedString));
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        assertThatThrownBy(() -> compiler.compileClass(invalid.build()))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("Generated class %s has a UTF-8 constant".formatted(invalidType.displayName()))
                .hasMessageContaining("above the JVM limit of 65535 bytes")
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
        // One additional int slot reaches the exact 65,535-slot JVM limit.
        validMethod.body().declare(int.class, "lastSlot");
        validMethod.body().ret(constantInt(42));
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        Class<?> generated = definer.defineClass(valid.build());
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);

        ClassDesc invalidType = uniqueType("TooManyLocals");
        ClassDefinition invalid = ClassDefinition.define(invalidType).access(PUBLIC, FINAL);
        MethodDefinition invalidMethod = invalid.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 32_768; index++) {
            invalidMethod.body().declare(long.class, "local" + index);
        }
        invalidMethod.body().ret(constantInt(42));
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        assertThatThrownBy(() -> compiler.compileClass(invalid.build()))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage("Generated method %s.evaluate()I uses 65536 local-variable slots, above the JVM limit of 65535".formatted(invalidType.displayName()));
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
                .hasMessage("Generated class %s declares 65536 fields, above the JVM limit of 65535".formatted(tooManyFieldsType.displayName()));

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
                .hasMessage("Generated class %s declares 65536 methods, above the JVM limit of 65535".formatted(tooManyMethodsType.displayName()));
    }

    @Test
    void testJdkLimitExceptionTranslationDistinguishesLimitsFromBugs()
    {
        record TranslationCase(RuntimeException exception, Optional<String> expectedMessage) {}

        ClassDesc type = ClassDesc.of("io.airlift.classfile.TranslationTarget");
        List<TranslationCase> cases = List.of(
                // ConstantPoolException is excluded even when its message matches a limit pattern.
                new TranslationCase(new ConstantPoolException("Constant pool is too large 65536"), Optional.empty()),
                new TranslationCase(new ConstantPoolException("65536 is not a valid index. Entry: foo"), Optional.empty()),
                new TranslationCase(new ConstantPoolException("constant pool count out of range of u2: 65536"), Optional.empty()),

                // Non-limit bugs and non-IAE exceptions are not translated.
                new TranslationCase(new IllegalArgumentException("Code length 0 is outside the allowed range in empty()void"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("0 is not a valid index. Entry: foo"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("-1 is not a valid index. Entry: foo"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("Operand stack underflow at bytecode offset 0 of method foo()V"), Optional.empty()),
                new TranslationCase(new IllegalStateException("Constant pool is too large 70000"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("access flags out of range of u2: 70000"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("major version out of range of u2: 70000"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("line number out of range of u2: 70000"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("utf8 length out of range of u2: -1"), Optional.empty()),
                new TranslationCase(new IllegalArgumentException("utf8 length out of range of u2: 65535"), Optional.empty()),

                // JDK 25 limit messages.
                new TranslationCase(
                        new IllegalArgumentException("Code length 65536 is outside the allowed range in huge()void"),
                        Optional.of("Generated method TranslationTarget.huge()void is 65536 bytes, above the JVM limit of 65535 bytes")),
                new TranslationCase(
                        new IllegalArgumentException("Constant pool is too large 65536"),
                        Optional.of("Generated class TranslationTarget has constant-pool count 65536, above the JVM limit of 65535")),
                new TranslationCase(
                        new IllegalArgumentException("65536 is not a valid index. Entry: foo"),
                        Optional.of("Generated class TranslationTarget has constant-pool index 65536, above the JVM limit of 65535")),
                new TranslationCase(
                        new IllegalArgumentException("string too long"),
                        Optional.of("Generated class TranslationTarget has a UTF-8 constant above the JVM limit of 65535 bytes")),
                new TranslationCase(
                        new IllegalArgumentException("String too long: 70000"),
                        Optional.of("Generated class TranslationTarget has a UTF-8 constant of 70000 bytes, above the JVM limit of 65535 bytes")),

                // JDK 26 u2 range-check limit messages.
                new TranslationCase(
                        new IllegalArgumentException("utf8 length out of range of u2: 65536"),
                        Optional.of("Generated class TranslationTarget has a UTF-8 constant of 65536 bytes, above the JVM limit of 65535 bytes")),
                new TranslationCase(
                        new IllegalArgumentException("constant pool count out of range of u2: 65536"),
                        Optional.of("Generated class TranslationTarget has constant-pool count 65536, above the JVM limit of 65535")),
                new TranslationCase(
                        new IllegalArgumentException("list size out of range of u2: 65536"),
                        Optional.of("Generated class TranslationTarget has list size 65536, above the JVM limit of 65535")),
                new TranslationCase(
                        new IllegalArgumentException("exception handlers out of range of u2: 65536"),
                        Optional.of("Generated class TranslationTarget has 65536 exception handlers, above the JVM limit of 65535")),
                new TranslationCase(
                        new IllegalArgumentException("num bootstrap methods out of range of u2: 65536"),
                        Optional.of("Generated class TranslationTarget has 65536 bootstrap methods, above the JVM limit of 65535")));

        for (TranslationCase translationCase : cases) {
            Optional<CompilationLimitException> translated = ClassLimits.translate(type, translationCase.exception());
            if (translationCase.expectedMessage().isEmpty()) {
                assertThat(translated).as(translationCase.exception().toString()).isEmpty();
            }
            else {
                assertThat(translated).as(translationCase.exception().toString())
                        .get()
                        .satisfies(limit -> {
                            assertThat(limit).hasMessage(translationCase.expectedMessage().orElseThrow());
                            assertThat(limit.getCause()).isSameAs(translationCase.exception());
                        });
            }
        }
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
