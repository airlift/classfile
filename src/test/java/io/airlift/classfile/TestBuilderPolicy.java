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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBuilderPolicy
{
    @Test
    void testMethodParameterSlotLimitCountsWideParametersAndReceiver()
    {
        Parameter[] maximumStaticParameters = Stream.concat(
                        IntStream.range(0, 127).mapToObj(index -> Parameter.arg("long" + index, long.class)),
                        Stream.of(Parameter.arg("last", int.class)))
                .toArray(Parameter[]::new);
        ClassDefinition validDefinition = ClassDefinition.define(ClassDesc.of("test.MaximumStaticParameters"));
        validDefinition.method("valid", void.class, maximumStaticParameters)
                .access(STATIC)
                .body()
                .ret();
        validDefinition.build();

        Parameter[] tooManyWideParameters = IntStream.range(0, 128)
                .mapToObj(index -> Parameter.arg("long" + index, long.class))
                .toArray(Parameter[]::new);
        ClassDefinition staticDefinition = ClassDefinition.define(ClassDesc.of("test.TooManyStaticParameters"));
        MethodDefinition staticMethod = staticDefinition.method("invalid", void.class, tooManyWideParameters);
        assertThatThrownBy(() -> staticMethod.access(STATIC))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage("Method parameters use 256 local-variable slots; the JVM limit is 255");

        Parameter[] maximumInstanceParameters = Stream.concat(
                        IntStream.range(0, 127).mapToObj(index -> Parameter.arg("long" + index, long.class)),
                        Stream.of(Parameter.arg("last", int.class)))
                .toArray(Parameter[]::new);
        ClassDefinition instanceDefinition = ClassDefinition.define(ClassDesc.of("test.TooManyInstanceParameters"));
        MethodDefinition instanceMethod = instanceDefinition.method("invalid", void.class, maximumInstanceParameters);
        assertThatThrownBy(() -> instanceMethod.access(PUBLIC))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage("Method parameters use 256 local-variable slots; the JVM limit is 255 including the receiver");
        instanceMethod.access(STATIC);
    }

    @Test
    void testImmutableMethodModelValidatesJvmConstraints()
    {
        assertThatThrownBy(() -> staticMethodModel("bad/name", MethodTypeDesc.of(CD_void), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid method name");
        assertThatThrownBy(() -> staticMethodModel("<clinit>", MethodTypeDesc.of(CD_int), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Class initializer must have descriptor ()V");
        assertThatThrownBy(() -> instanceMethodModel("<clinit>", MethodTypeDesc.of(CD_void), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Class initializer must be static with no parameters");
        assertThatThrownBy(() -> methodModel("<clinit>", MethodTypeDesc.of(CD_void), List.of(), Set.of(PUBLIC, STATIC)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Class initializer must be static with no parameters");
        Parameter unexpectedParameter = Parameter.arg("unexpected", int.class);
        assertThatThrownBy(() -> staticMethodModel("<clinit>", MethodTypeDesc.of(CD_void), List.of(unexpectedParameter)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Class initializer must be static with no parameters");
        assertThatThrownBy(() -> instanceMethodModel("<init>", MethodTypeDesc.of(CD_int), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Constructor must return void");

        List<Parameter> maximumParameters = Stream.concat(
                        IntStream.range(0, 127).mapToObj(index -> Parameter.arg("long" + index, long.class)),
                        Stream.of(Parameter.arg("last", int.class)))
                .toList();
        staticMethodModel("valid", MethodTypeDesc.of(CD_void, maximumParameters.stream().map(Parameter::type).toList()), maximumParameters);

        List<Parameter> tooManyParameters = IntStream.range(0, 128)
                .mapToObj(index -> Parameter.arg("long" + index, long.class))
                .toList();
        assertThatThrownBy(() -> staticMethodModel(
                "invalid",
                MethodTypeDesc.of(CD_void, tooManyParameters.stream().map(Parameter::type).toList()),
                tooManyParameters))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage("Method parameters use 256 local-variable slots; the JVM limit is 255");
    }

    @Test
    void testDeclarationNamesAndLocalTypesAreValidated()
    {
        for (String name : new String[] {"bad/name", "bad.name", "bad;name", "bad[name"}) {
            ClassDefinition fields = ClassDefinition.define(ClassDesc.of("test.InvalidField"));
            assertThatThrownBy(() -> fields.field(name, int.class).build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid field name");

            ClassDefinition methods = ClassDefinition.define(ClassDesc.of("test.InvalidMethod"));
            assertThatThrownBy(() -> methods.method(name, void.class))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid method name");
        }

        ClassDefinition methods = ClassDefinition.define(ClassDesc.of("test.InvalidSpecialMethod"));
        assertThatThrownBy(() -> methods.method("<bad>", void.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid method name");

        ClassDefinition fields = ClassDefinition.define(ClassDesc.of("test.LegalField"));
        assertThat(fields.field("<bad>", int.class).build().name()).isEqualTo("<bad>");

        assertThatThrownBy(() -> CodeBlock.blockBuilder().declare(void.class, "value"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("type is void");
        assertThatThrownBy(() -> CodeBlock.blockBuilder().declare(CD_void, "value"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("type is void");
    }

    @Test
    void testFailedMethodConstructionDoesNotBindFreshParameters()
    {
        Parameter alreadyBound = Parameter.arg("bound", int.class);
        ClassDefinition first = ClassDefinition.define(ClassDesc.of("test.ParameterOwner"));
        first.method("first", void.class, alreadyBound);

        Parameter fresh = Parameter.arg("fresh", int.class);
        ClassDefinition failed = ClassDefinition.define(ClassDesc.of("test.FailedParameterOwner"));
        assertThatThrownBy(() -> failed.method("failed", void.class, fresh, alreadyBound))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already attached");

        ClassDefinition retry = ClassDefinition.define(ClassDesc.of("test.RetryParameterOwner"));
        retry.method("retry", void.class, fresh).body().ret();
        assertThat(retry.build().methods().getFirst().parameters()).containsExactly(fresh);
    }

    @Test
    void testDefinitionPropertiesAreSetOnce()
    {
        ClassSignature classSignature = ClassSignature.parseFrom("Ljava/lang/Object;");
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of("test.BuilderPolicy"))
                .access(PUBLIC)
                .superClass(CD_Object)
                .signature(classSignature)
                .sourceFile("BuilderPolicy.java");

        assertAlreadySet(() -> classDefinition.access(FINAL), "access is already set");
        assertAlreadySet(() -> classDefinition.superClass(Object.class), "super class is already set");
        assertAlreadySet(() -> classDefinition.signature(classSignature), "signature is already set");
        assertAlreadySet(() -> classDefinition.sourceFile("Other.java"), "source file is already set");

        MethodSignature methodSignature = MethodSignature.of(MethodTypeDesc.of(CD_void));
        MethodDefinition method = classDefinition.method("run", CD_void)
                .access(PUBLIC)
                .signature(methodSignature)
                .comment("run");
        method.body().ret();

        assertAlreadySet(() -> method.access(FINAL), "access is already set");
        assertAlreadySet(() -> method.signature(methodSignature), "signature is already set");
        assertAlreadySet(() -> method.comment("other"), "comment is already set");

        CodeBlock.Builder block = CodeBlock.blockBuilder().description("first");
        assertAlreadySet(() -> block.description("second"), "description is already set");
        assertThat(block.build().description()).isEqualTo("first");

        MethodDefinition packagePrivateMethod = classDefinition.method("packagePrivate", CD_void);
        packagePrivateMethod.body().ret();
        assertThat(packagePrivateMethod.thisVariable().type()).isEqualTo(classDefinition.build().type());
    }

    @Test
    void testRuntimeDefinerPropertiesAreSetOnce()
    {
        ClassLoader loader = getClass().getClassLoader();
        RuntimeData runtimeData = RuntimeData.EMPTY;

        StandardClassDefiner.Builder standard = StandardClassDefiner.builder(loader)
                .overrideLoader(loader)
                .runtimeData(runtimeData)
                .initialize(false);
        assertAlreadySet(() -> standard.overrideLoader(loader), "override loader is already set");
        assertAlreadySet(() -> standard.runtimeData(runtimeData), "runtime data is already set");
        assertAlreadySet(() -> standard.initialize(true), "initialize is already set");

        HiddenClassDefiner.Builder hidden = HiddenClassDefiner.builder(MethodHandles.lookup())
                .runtimeData(runtimeData)
                .initialize(false)
                .options(NESTMATE);
        assertAlreadySet(() -> hidden.runtimeData(runtimeData), "runtime data is already set");
        assertAlreadySet(() -> hidden.initialize(true), "initialize is already set");
        assertAlreadySet(hidden::options, "options are already set");
    }

    @Test
    void testRuntimeDataPublicApiDoesNotExposeCompilerBindings()
    {
        assertThat(RuntimeData.class.getConstructors()).isEmpty();
        assertThat(RuntimeData.class.getMethods())
                .extracting(Method::getName)
                .doesNotContain("binding", "bindings");
        assertThat(CompiledClass.class.getMethods())
                .extracting(Method::getName)
                .doesNotContain("runtimeData");
        assertThat(CompiledClassBundle.class.getMethods())
                .extracting(Method::getName)
                .doesNotContain("runtimeData");

        Object classData = new Object();
        assertThat(RuntimeData.ofClassData(classData).classData()).containsSame(classData);
    }

    @Test
    void testFieldBuilderPropertiesAreSetOnceAndBuildRegistersField()
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of("test.FieldBuilderPolicy"));
        Signature signature = Signature.of(CD_String);
        Annotation visible = Annotation.of(ClassDesc.of("test.Visible"));
        Annotation invisible = Annotation.of(ClassDesc.of("test.Invisible"));
        FieldDefinition.Builder fieldBuilder = classDefinition.field("value", CD_String)
                .access(PUBLIC, FINAL)
                .signature(signature)
                .addAnnotation(visible)
                .addAnnotation(visible)
                .addInvisibleAnnotation(invisible);

        assertThat(classDefinition.build().fields()).isEmpty();
        assertAlreadySet(() -> fieldBuilder.access(PUBLIC), "access is already set");
        assertAlreadySet(() -> fieldBuilder.signature(signature), "signature is already set");

        FieldDefinition field = fieldBuilder.build();
        assertThat(classDefinition.build().fields()).containsExactly(field);
        assertThat(field.visibleAnnotations()).containsExactly(visible, visible);
        assertThat(field.invisibleAnnotations()).containsExactly(invisible);
        assertAlreadySet(fieldBuilder::build, "field is already built");
        assertAlreadySet(() -> fieldBuilder.addAnnotation(null), "field is already built");
    }

    @Test
    void testFieldConstantValueIsSetOnce()
    {
        FieldDefinition.Builder field = ClassDefinition.define(ClassDesc.of("test.ConstantFieldBuilderPolicy"))
                .field("value", CD_int)
                .access(PUBLIC, STATIC, FINAL)
                .constantValue(1);

        assertAlreadySet(() -> field.constantValue(2), "constant value is already set");
    }

    @Test
    void testClassBuildCreatesImmutableSnapshot()
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of("test.Snapshot"));
        MethodDefinition method = classDefinition.method("run", void.class).access(STATIC);
        method.body().ret();

        ClassModel first = classDefinition.build();
        method.body().append(constantInt(1).pop());
        classDefinition.method("other", void.class).access(STATIC).body().ret();
        ClassModel second = classDefinition.build();

        assertThat(first.methods()).hasSize(1);
        assertThat(first.methods().getFirst().body().statements()).hasSize(1);
        assertThat(second.methods()).hasSize(2);
        assertThat(second.methods().getFirst().body().toString()).contains("1;");
    }

    @Test
    void testDefaultConstructorFixesSuperclassLinkage()
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of("test.DefaultConstructorPolicy"));
        classDefinition.defaultConstructor();

        assertAlreadySet(
                () -> classDefinition.superClass(Object.class),
                "super class cannot be set after the default constructor is declared");
    }

    @Test
    void testCompilationPolicyBuilderPropertiesAreSetOnce()
    {
        CompilationPolicy.Builder builder = CompilationPolicy.builder()
                .hardMethodCodeLimit(10_000)
                .targetMethodCodeLimit(8_000)
                .maxInlineSize(40)
                .frequentInlineSize(400);

        CompilationPolicy policy = builder.build();
        assertThat(policy.hardMethodCodeLimit()).isEqualTo(10_000);
        assertThat(policy.targetMethodCodeLimit()).isEqualTo(8_000);
        assertThat(policy.maxInlineSize()).isEqualTo(40);
        assertThat(policy.frequentInlineSize()).isEqualTo(400);
        assertThat(policy.jitThresholdFallback()).isFalse();
        assertAlreadySet(() -> builder.maxInlineSize(41), "max inline size is already set");
        assertAlreadySet(() -> builder.frequentInlineSize(401), "frequent inline size is already set");
    }

    @Test
    void testDefaultCompilationPolicyIsReused()
    {
        assertThat(CompilationPolicy.defaults()).isSameAs(CompilationPolicy.defaults());
    }

    @Test
    void testDefaultCompilationPolicyClampsJvmOptions()
    {
        // MaxInlineSize above FreqInlineSize clamps down to FreqInlineSize, preserving HotSpot's hot-site limit.
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "8000",
                "MaxInlineSize", "400",
                "FreqInlineSize", "325")))
                .isEqualTo(new CompilationPolicy(65_535, 7_200, 325, 325, false));

        // Zero and negative thresholds clamp to the lower bound instead of failing defaults().
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "0",
                "MaxInlineSize", "0",
                "FreqInlineSize", "325")))
                .isEqualTo(new CompilationPolicy(65_535, 1, 1, 325, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "8000",
                "MaxInlineSize", "35",
                "FreqInlineSize", "0")))
                .isEqualTo(new CompilationPolicy(65_535, 7_200, 1, 1, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", String.valueOf(Long.MIN_VALUE),
                "MaxInlineSize", "-1",
                "FreqInlineSize", String.valueOf(Long.MIN_VALUE))))
                .isEqualTo(new CompilationPolicy(65_535, 1, 1, 1, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "8000",
                "MaxInlineSize", String.valueOf(Long.MIN_VALUE),
                "FreqInlineSize", "-50")))
                .isEqualTo(new CompilationPolicy(65_535, 7_200, 1, 1, false));

        // HugeMethodLimit scaling boundary around JVM_METHOD_CODE_LIMIT (72816 * 9 / 10 = 65534, 72817 * 9 / 10 = 65535).
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "72816",
                "MaxInlineSize", "35",
                "FreqInlineSize", "325")))
                .isEqualTo(new CompilationPolicy(65_535, 65_534, 35, 325, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "72817",
                "MaxInlineSize", "35",
                "FreqInlineSize", "325")))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 35, 325, false));

        // Huge values clamp to the JVM hard limit without 32-bit or 64-bit multiplication overflow.
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "300000000",
                "MaxInlineSize", "100000",
                "FreqInlineSize", "100000")))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 65_535, 65_535, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", String.valueOf(Long.MAX_VALUE),
                "MaxInlineSize", String.valueOf(Long.MAX_VALUE),
                "FreqInlineSize", String.valueOf(Long.MAX_VALUE))))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 65_535, 65_535, false));

        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", String.valueOf(Long.MAX_VALUE),
                "MaxInlineSize", String.valueOf(Long.MAX_VALUE),
                "FreqInlineSize", "325")))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 325, 325, false));

        // Disabling DontCompileHugeMethods ignores HugeMethodLimit and parses booleans case-insensitively.
        assertThat(loadPolicy(Map.of("DontCompileHugeMethods", "false")))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 35, 325, false));
        assertThat(loadPolicy(Map.of("DontCompileHugeMethods", "FALSE")))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 35, 325, false));
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "True",
                "HugeMethodLimit", "4000",
                "MaxInlineSize", "40",
                "FreqInlineSize", "300")))
                .isEqualTo(new CompilationPolicy(65_535, 3_600, 40, 300, false));

        // Missing or individually unparseable options fall back per option to conservative defaults.
        assertThat(loadPolicy(Map.of()))
                .isEqualTo(new CompilationPolicy(65_535, 7_200, 35, 325, true));
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "unexpected",
                "HugeMethodLimit", "4000",
                "MaxInlineSize", "40",
                "FreqInlineSize", "300")))
                .isEqualTo(new CompilationPolicy(65_535, 3_600, 40, 300, false));
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "not-a-number",
                "MaxInlineSize", "40",
                "FreqInlineSize", "300")))
                .isEqualTo(new CompilationPolicy(65_535, 7_200, 40, 300, true));
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "4000",
                "MaxInlineSize", "not-a-number",
                "FreqInlineSize", "300")))
                .isEqualTo(new CompilationPolicy(65_535, 3_600, 35, 300, false));
        assertThat(loadPolicy(Map.of(
                "DontCompileHugeMethods", "true",
                "HugeMethodLimit", "4000",
                "MaxInlineSize", "40",
                "FreqInlineSize", "not-a-number")))
                .isEqualTo(new CompilationPolicy(65_535, 3_600, 40, 325, false));

        // Explicit policies continue to validate strictly.
        assertThatThrownBy(() -> new CompilationPolicy(65_535, 7_200, 400, 325, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("frequentInlineSize must be between 400 and 65535: 325");
        assertThatThrownBy(() -> new CompilationPolicy(65_535, 7_200, 0, 325, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxInlineSize must be between 1 and 65535: 0");
        assertThatThrownBy(() -> CompilationPolicy.builder()
                .maxInlineSize(400)
                .frequentInlineSize(325)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("frequentInlineSize must be between 400 and 65535: 325");
    }

    @Test
    void testDefaultCompilationPolicyAcceptsValidJvmFlagsInSubprocess()
            throws ExecutionException, IOException, InterruptedException
    {
        assertThat(probeDefaultsInSubprocess("-XX:MaxInlineSize=400", "-XX:FreqInlineSize=325"))
                .startsWith("CompilationPolicy[hardMethodCodeLimit=65535, targetMethodCodeLimit=7200, maxInlineSize=325, frequentInlineSize=325, ");
        assertThat(probeDefaultsInSubprocess("-XX:MaxInlineSize=0", "-XX:FreqInlineSize=325"))
                .startsWith("CompilationPolicy[hardMethodCodeLimit=65535, targetMethodCodeLimit=7200, maxInlineSize=1, frequentInlineSize=325, ");
        assertThat(probeDefaultsInSubprocess("-XX:-DontCompileHugeMethods", "-XX:MaxInlineSize=35", "-XX:FreqInlineSize=325"))
                .isEqualTo(new CompilationPolicy(65_535, 65_535, 35, 325, false).toString());
    }

    private static CompilationPolicy loadPolicy(Map<String, String> options)
    {
        return CompilationPolicy.loadDefaults(name -> Optional.ofNullable(options.get(name)));
    }

    private static String probeDefaultsInSubprocess(String... jvmFlags)
            throws ExecutionException, IOException, InterruptedException
    {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(jvmFlags));
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(DefaultPolicyProbe.class.getName());

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        processBuilder.environment().remove("JDK_JAVA_OPTIONS");
        processBuilder.environment().remove("_JAVA_OPTIONS");

        Process process = processBuilder.start();
        CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(() -> readAll(process.getInputStream()));
        CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> readAll(process.getErrorStream()));
        boolean exited = process.waitFor(Duration.ofSeconds(30));
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(Duration.ofSeconds(5));
        }
        String stdout = stdoutFuture.get().strip();
        String stderr = stderrFuture.get().strip();
        assertThat(exited)
                .as("Subprocess timed out (stdout=%s, stderr=%s)", stdout, stderr)
                .isTrue();
        assertThat(process.exitValue())
                .as("Subprocess failed with flags %s (stdout=%s, stderr=%s)", List.of(jvmFlags), stdout, stderr)
                .isZero();
        return stdout;
    }

    private static String readAll(InputStream stream)
    {
        try (stream) {
            return new String(stream.readAllBytes(), UTF_8);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static final class DefaultPolicyProbe
    {
        private DefaultPolicyProbe() {}

        public static void main(String[] args)
        {
            System.out.println(CompilationPolicy.defaults());
        }
    }

    private static void assertAlreadySet(Runnable action, String message)
    {
        assertThatThrownBy(action::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(message);
    }

    private static MethodDefinition.Model staticMethodModel(String name, MethodTypeDesc methodType, List<Parameter> parameters)
    {
        return methodModel(name, methodType, parameters, Set.of(STATIC));
    }

    private static MethodDefinition.Model instanceMethodModel(String name, MethodTypeDesc methodType, List<Parameter> parameters)
    {
        return methodModel(name, methodType, parameters, Set.of());
    }

    private static MethodDefinition.Model methodModel(String name, MethodTypeDesc methodType, List<Parameter> parameters, Set<AccessFlag> access)
    {
        ClassDesc declaringType = ClassDesc.of("test.ImmutableMethodModel");
        return new MethodDefinition.Model(
                declaringType,
                access,
                name,
                methodType,
                parameters,
                parameters.stream().map(Parameter::metadata).toList(),
                access.contains(STATIC) ? Optional.empty() : Optional.of(new Variable("this", declaringType, new Object())),
                Optional.of(CodeBlock.block()),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                List.of());
    }
}
