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

import java.lang.classfile.ClassFile;
import java.lang.classfile.Signature;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantClass;
import static io.airlift.classfile.BytecodeExpressions.constantDynamic;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.getStatic;
import static io.airlift.classfile.BytecodeExpressions.invokeDynamic;
import static io.airlift.classfile.BytecodeExpressions.invokeLinked;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newArray;
import static io.airlift.classfile.BytecodeExpressions.placeholder;
import static io.airlift.classfile.BytecodeExpressions.placeholderHandle;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_Class;
import static java.lang.constant.ConstantDescs.CD_MethodHandles_Lookup;
import static java.lang.constant.ConstantDescs.CD_MethodType;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.lang.reflect.AccessFlag.SYNCHRONIZED;
import static java.lang.reflect.AccessFlag.SYNTHETIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestCompiledUnit
{
    private static final AtomicLong NEXT_ID = new AtomicLong();

    @Test
    void testNameFreeGeneratedLinkageForNominalClasses()
            throws Exception
    {
        Models models = models();
        ClassLoader parent = getClass().getClassLoader();
        StandardClassDefiner definer = StandardClassDefiner.builder(parent).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(testPolicy())
                .compileUnit(models.primary(), List.of(models.helper()));

        assertNameFreeUnit(models, unit);
        DefinedUnit defined = definer.defineUnit(unit);

        assertThat(defined.primaryClass().getMethod("evaluate", int.class).invoke(null, 20)).isEqualTo(42);
        assertThat(defined.primaryClass(Object.class)).isSameAs(defined.primaryClass());
        assertThat(defined.primaryClass().isHidden()).isFalse();
        assertThat(defined.definedClass(models.helper().type()).isHidden()).isFalse();
        assertThat(defined.definedClass(models.helper().type(), Object.class)).isSameAs(defined.definedClass(models.helper().type()));
        assertThat(defined.lookup(models.primary().type())).isEmpty();
        assertThat(defined.primaryClass().getClassLoader()).isSameAs(defined.definedClass(models.helper().type()).getClassLoader());
    }

    @Test
    void testNameFreeGeneratedLinkageForHiddenClasses()
            throws Throwable
    {
        Models models = models();
        MethodHandles.Lookup hostLookup = MethodHandles.lookup();
        HiddenClassDefiner definer = HiddenClassDefiner.builder(hostLookup).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(testPolicy())
                .compileUnit(models.primary(), List.of(models.helper()));

        assertNameFreeUnit(models, unit);
        DefinedUnit defined = definer.defineUnit(unit);

        assertThat(defined.primaryClass().isHidden()).isTrue();
        assertThat(defined.primaryClass(Object.class)).isSameAs(defined.primaryClass());
        assertThat(defined.definedClass(models.helper().type()).isHidden()).isTrue();
        assertThat(defined.definedClass(models.helper().type(), Object.class)).isSameAs(defined.definedClass(models.helper().type()));
        assertThat(defined.primaryLookup()).isPresent();
        assertThat(defined.lookup(models.primary().type())).isEqualTo(defined.primaryLookup());
        assertThat(defined.lookup(models.helper().type())).isPresent();
        int result = (int) defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "evaluate", MethodType.methodType(int.class, int.class))
                .invokeExact(20);
        assertThat(result).isEqualTo(42);
    }

    @Test
    void testLargeExpressionIsDecomposedWithoutChangingTheLogicalModel()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedExpression" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        MethodDefinition evaluate = definition.method("evaluate", CD_int, input).access(PUBLIC, STATIC);
        BytecodeExpression expression = input;
        for (int index = 0; index < 400; index++) {
            expression = expression.add(constantInt(1));
        }
        evaluate.body().ret(expression);
        ClassModel logicalModel = definition.build();
        String logicalRendering = logicalModel.toString();

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(logicalModel);

        assertThat(logicalModel.toString()).isEqualTo(logicalRendering);
        CompilationReport.ClassInfo classInfo = unit.report().classes().getFirst();
        assertThat(classInfo.methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("evaluate$expression$"));
        assertThat(classInfo.methods())
                .allSatisfy(method -> assertThat(method.codeBytes()).isLessThanOrEqualTo(policy.hardMethodCodeLimit()));

        DefinedUnit defined = definer.defineUnit(unit);
        assertThat(defined.primaryClass().getMethod("evaluate", int.class).invoke(null, 42)).isEqualTo(442);
    }

    @Test
    void testVeryDeepExpressionIsValidatedAndSplitWithoutOverflow()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedDeepExpression" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, input).access(PUBLIC, STATIC);
        BytecodeExpression expression = input;
        for (int index = 0; index < 10_000; index++) {
            expression = expression.add(constantInt(1));
        }
        evaluate.body().ret(expression);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget()).compileUnit(definition.build());
        Class<?> generated = definer.defineUnit(unit).primaryClass();

        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .anyMatch(name -> name.startsWith("evaluate$expression$"));
        assertThat(generated.getMethod("evaluate", int.class).invoke(null, 42)).isEqualTo(10_042);
    }

    @Test
    void testDeepUnsplitExpressionIsValidatedWithoutOverflow()
            throws IllegalAccessException, InterruptedException, InvocationTargetException, NoSuchMethodException
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedDeepUnsplitExpression" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        BytecodeExpression expression = constantInt(0);
        for (int index = 0; index < 1_900; index++) {
            expression = expression.add(constantInt(1));
        }
        evaluate.body().ret(expression);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompilationPolicy policy = new CompilationPolicy(65_535, 65_535, 35, 325, false);
        // Emission of an unsplit expression recurses once per nesting level, so the depth it survives depends on
        // the JVM's JIT state and default stack size. Compile on a thread with a known stack to keep the test stable.
        AtomicReference<CompiledUnit> compiled = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                compiled.set(ClassCompiler.forTarget(definer.compilationTarget())
                        .policy(policy)
                        .compileUnit(definition.build()));
            }
            catch (Throwable t) {
                failure.set(t);
            }
        }, "deep-expression-compile", 64L * 1024 * 1024);
        thread.start();
        thread.join();
        assertThat(failure.get()).isNull();
        CompiledUnit unit = compiled.get();
        Class<?> generated = definer.defineUnit(unit).primaryClass();

        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name))
                .noneMatch(name -> name.startsWith("evaluate$expression$"));
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(1_900);
    }

    @Test
    void testAuthoredSyntheticMethodsAreNotShardedByName()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedSyntheticApi" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int index = 0; index < 97; index++) {
            definition.method("api$expression$" + index, int.class)
                    .access(PUBLIC, STATIC, SYNTHETIC)
                    .body()
                    .ret(constantInt(index));
        }
        MethodDefinition large = definition.method("api$expression$large", int.class).access(PUBLIC, STATIC, SYNTHETIC);
        appendLargeStatementRegion(large, constantInt(0));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget()).compileUnit(definition.build());
        Class<?> generated = definer.defineUnit(unit).primaryClass();

        assertThat(unit.types()).containsExactly(type);
        assertThat(generated.getMethod("api$expression$0").invoke(null)).isEqualTo(0);
        assertThat(generated.getMethod("api$expression$96").invoke(null)).isEqualTo(96);
        assertThat(generated.getMethod("api$expression$large").invoke(null)).isEqualTo(400);
    }

    @Test
    void testExpressionHelperNamesAreUniqueAcrossOverloadsAndAuthoredMethods()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedOverloadedExpressions" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("evaluate$expression$1", int.class).access(PRIVATE, STATIC).body().ret(constantInt(-1));

        Parameter intInput = arg("input", int.class);
        MethodDefinition intEvaluate = definition.method("evaluate", int.class, intInput).access(PUBLIC, STATIC);
        intEvaluate.body().ret(largeConstantExpression(1));

        Parameter longInput = arg("input", long.class);
        MethodDefinition longEvaluate = definition.method("evaluate", int.class, longInput).access(PUBLIC, STATIC);
        longEvaluate.body().ret(largeConstantExpression(2));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name)
                .toList())
                .filteredOn(name -> name.startsWith("evaluate$expression$"))
                .doesNotHaveDuplicates()
                .contains("evaluate$expression$1", "evaluate$expression$2", "evaluate$expression$3");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate", int.class).invoke(null, 0)).isEqualTo(401);
        assertThat(generated.getMethod("evaluate", long.class).invoke(null, 0L)).isEqualTo(402);
    }

    @Test
    void testStatementHelperNamesAreUniqueAcrossOverloadsAndAuthoredMethods()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedOverloadedStatements" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter authoredValue = arg("value", int.class);
        definition.method("evaluate$statements$1", int.class, authoredValue).access(PRIVATE, STATIC).body().ret(authoredValue);

        Parameter intInput = arg("input", int.class);
        MethodDefinition intEvaluate = definition.method("evaluate", int.class, intInput).access(PUBLIC, STATIC);
        appendLargeStatementRegion(intEvaluate, intInput);

        Parameter longInput = arg("input", long.class);
        MethodDefinition longEvaluate = definition.method("evaluate", int.class, longInput).access(PUBLIC, STATIC);
        appendLargeStatementRegion(longEvaluate, constantInt(2));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(CompilationReport.MethodInfo::name)
                .toList())
                .filteredOn(name -> name.startsWith("evaluate$statements$"))
                .doesNotHaveDuplicates()
                .contains("evaluate$statements$1", "evaluate$statements$2", "evaluate$statements$3");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate", int.class).invoke(null, 1)).isEqualTo(401);
        assertThat(generated.getMethod("evaluate", long.class).invoke(null, 1L)).isEqualTo(402);
    }

    @Test
    void testSequentialStatementsCarryOneLiveOutput()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedStatements" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter input = arg("input", int.class);
        MethodDefinition evaluate = definition.method("evaluate", CD_int, input).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", input);
        for (int index = 0; index < 400; index++) {
            evaluate.body().append(result.set(result.add(constantInt(1))));
        }
        evaluate.body().ret(result);
        ClassModel logicalModel = definition.build();

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(logicalModel);

        assertThat(unit.report().classes().getFirst().methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("evaluate$statements$"));
        assertThat(unit.report().classes().getFirst().methods())
                .allSatisfy(method -> assertThat(method.codeBytes()).isLessThanOrEqualTo(policy.hardMethodCodeLimit()));

        DefinedUnit defined = definer.defineUnit(unit);
        assertThat(defined.primaryClass().getMethod("evaluate", int.class).invoke(null, 42)).isEqualTo(442);
    }

    @Test
    void testSequentialStatementsInitializeOutputInsideHelper()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedInitializedStatements" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare(int.class, "result");
        for (int index = 1; index <= 100; index++) {
            evaluate.body().append(result.set(constantInt(index)));
        }
        evaluate.body().ret(result);

        // The output is still initialized inside the helper when an earlier statement does not touch it.
        Parameter input = arg("input", int.class);
        MethodDefinition evaluateAfterCall = definition.method("evaluateAfterCall", int.class, input).access(PUBLIC, STATIC);
        Variable laterResult = evaluateAfterCall.body().declare(int.class, "result");
        evaluateAfterCall.body().append(invokeStatic(Integer.class, "bitCount", int.class, input).pop());
        for (int index = 1; index <= 100; index++) {
            evaluateAfterCall.body().append(laterResult.set(constantInt(index)));
        }
        evaluateAfterCall.body().ret(laterResult);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.report().classes().getFirst().methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("evaluate$statements$"))
                .anyMatch(name -> name.startsWith("evaluateAfterCall$statements$"));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(100);
        assertThat(generated.getMethod("evaluateAfterCall", int.class).invoke(null, 7)).isEqualTo(100);
    }

    @Test
    @SuppressWarnings({"ExplicitArrayForVarargs", "PrimitiveArrayPassedToVarargsMethod"}) // MethodHandle.invokeExact is signature-polymorphic.
    void testLargeBooleanExpressionPreservesShortCircuiting()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedShortCircuit" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Parameter values = arg("values", int[].class);
        MethodDefinition evaluate = definition.method("evaluate", CD_boolean, values).access(PUBLIC, STATIC);
        BytecodeExpression expression = values.getElement(0).equal(constantInt(1));
        for (int index = 1; index <= 1_000; index++) {
            expression = expression.or(values.getElement(index).equal(constantInt(1)));
        }
        evaluate.body().ret(expression);
        ClassModel logicalModel = definition.build();

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(logicalModel);
        assertThat(unit.types()).hasSizeGreaterThan(1);
        String primaryClassfile = new String(unit.classfile(unit.primaryType()), StandardCharsets.ISO_8859_1);
        unit.types().stream()
                .filter(typeValue -> !typeValue.equals(unit.primaryType()))
                .forEach(typeValue -> assertThat(primaryClassfile).doesNotContain(typeValue.descriptorString()));
        DefinedUnit defined = definer.defineUnit(unit);

        assertThat(defined.primaryClass().getMethod("evaluate", int[].class).invoke(null, (Object) new int[] {1})).isEqualTo(true);
        assertThat(defined.primaryClass().getMethod("evaluate", int[].class).invoke(null, (Object) new int[1_001])).isEqualTo(false);

        MethodHandles.Lookup hostLookup = MethodHandles.lookup();
        CompiledUnit hiddenUnit = ClassCompiler.forTarget(CompilationTarget.forLookup(hostLookup))
                .policy(policy)
                .compileUnit(logicalModel);
        DefinedUnit hidden = HiddenClassDefiner.builder(hostLookup).build().defineUnit(hiddenUnit);
        assertThat(hidden.types()).allSatisfy(typeValue -> assertThat(hidden.definedClass(typeValue).isHidden()).isTrue());
        MethodHandle hiddenEvaluate = hidden.primaryLookup().orElseThrow()
                .findStatic(hidden.primaryClass(), "evaluate", MethodType.methodType(boolean.class, int[].class));
        assertThat((boolean) hiddenEvaluate.invokeExact(new int[] {1})).isTrue();
        assertThat((boolean) hiddenEvaluate.invokeExact(new int[1_001])).isFalse();
    }

    @Test
    void testConstructorPreSuperCalculationUsesStaticExpressionHelpers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedConstructor" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition stored = definition.field("stored", int.class).access(PRIVATE, FINAL).build();
        Parameter input = arg("input", int.class);
        MethodDefinition constructor = definition.constructor(input).access(PUBLIC);
        BytecodeExpression expression = input;
        for (int index = 0; index < 400; index++) {
            expression = expression.add(constantInt(1));
        }
        Variable computed = constructor.body().declare("computed", expression);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(stored, computed))
                .ret();
        MethodDefinition value = definition.method("value", int.class).access(PUBLIC);
        value.body().ret(value.thisVariable().getField(stored));

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());
        CompilationReport.ClassInfo measured = unit.report().classes().getFirst();
        // The 500-byte hard limit forces measurement during emission. Check that
        // reusing the physical method metadata agrees with parsing the bytes alone.
        assertThat(measured).isEqualTo(CompilationReport.measure(ClassFile.of(), measured.type(), unit.classfile(measured.type())));
        assertThat(measured.methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("_init_$expression$"));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        Object instance = generated.getConstructor(int.class).newInstance(42);
        assertThat(generated.getMethod("value").invoke(instance)).isEqualTo(442);
    }

    @Test
    void testConstructorPostSuperReceiverUsesStaticExpressionHelpers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPostSuperConstructor" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition valueField = definition.field("value", int.class).access(PRIVATE).build();
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body().invokeSuperConstructor();
        BytecodeExpression value = constructor.thisVariable().getField(valueField);
        for (int index = 0; index < 400; index++) {
            value = value.add(constantInt(1));
        }
        constructor.body().append(constructor.thisVariable().setField(valueField, value)).ret();
        MethodDefinition valueMethod = definition.method("value", int.class).access(PUBLIC);
        valueMethod.body().ret(valueMethod.thisVariable().getField(valueField));

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());
        assertThat(unit.report().classes().getFirst().methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("_init_$expression$"));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        Object instance = generated.getConstructor().newInstance();
        assertThat(generated.getMethod("value").invoke(instance)).isEqualTo(400);
    }

    @Test
    void testShardingPreservesExternalStaticInvocationOwner()
            throws Exception
    {
        ClassDesc externalType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCollisionTarget" + NEXT_ID.incrementAndGet());
        ClassDefinition external = ClassDefinition.define(externalType).access(PUBLIC, FINAL);
        external.method("evaluate$expression$1", int.class).access(PUBLIC, STATIC).body().ret(constantInt(42));

        ClassDesc primaryType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCollisionCaller" + NEXT_ID.incrementAndGet());
        ClassDefinition primary = ClassDefinition.define(primaryType).access(PUBLIC, FINAL);
        MethodDefinition evaluate = primary.method("evaluate", int.class).access(PUBLIC, STATIC);
        BytecodeExpression value = invokeStatic(externalType, "evaluate$expression$1", CD_int);
        for (int index = 0; index < 400; index++) {
            value = value.add(constantInt(1));
        }
        evaluate.body().ret(value);
        for (int method = 0; method < 96; method++) {
            primary.method("large" + method, int.class).access(PUBLIC, STATIC).body().ret(largeConstantExpression(method));
        }

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compilerWithSmallMethodLimit(definer.compilationTarget())
                .compileUnit(primary.build(), List.of(external.build()));
        assertThat(unit.types()).hasSizeGreaterThan(2);

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(442);
    }

    @Test
    void testConstructorInvocationArgumentsUseStaticExpressionHelpers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedConstructorArgument" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type)
                .access(PUBLIC, FINAL)
                .superClass(ArrayList.class);
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        BytecodeExpression capacity = constantInt(1);
        for (int index = 0; index < 10_000; index++) {
            capacity = capacity.add(constantInt(1));
        }
        constructor.body()
                .invokeSuperConstructor(ArrayList.class.getConstructor(int.class), capacity)
                .ret();

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());

        assertThat(unit.report().classes().getFirst().methods())
                .extracting(CompilationReport.MethodInfo::name)
                .anyMatch(name -> name.startsWith("_init_$expression$"));
        assertThat(definer.defineUnit(unit).primaryClass().getConstructor().newInstance())
                .isInstanceOf(ArrayList.class);
    }

    @Test
    void testJitThresholdFallbackWarningIsReported()
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedFallbackWarning" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(constantInt(7));

        CompilationPolicy policy = new CompilationPolicy(65_535, 7_200, 35, 325, true);
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());

        CompilationReport report = unit.report();
        assertThat(unit.report()).isSameAs(report);
        assertThat(report.policy()).isEqualTo(policy);
        assertThat(report.classes()).containsExactly(CompilationReport.measure(ClassFile.of(), type, unit.classfile(type)));
        assertThat(report.warnings()).containsExactly(new CompilationWarning(
                CompilationWarning.Category.JIT_THRESHOLD_FALLBACK,
                type.displayName(),
                "HugeMethodLimit is not observable or could not be parsed on this JVM; using the 8,000-byte HotSpot fallback with a 10% safety margin"));
    }

    @Test
    void testOptimizationWarningDoesNotPreventDefinition()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedWarning" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        CodeBlock.Builder loopBody = CodeBlock.blockBuilder();
        Variable value = loopBody.declare("value", constantInt(0));
        for (int index = 0; index < 100; index++) {
            loopBody.append(value.set(value.add(constantInt(1))));
        }
        evaluate.body()
                .append(WhileLoop.builder()
                        .condition(BytecodeExpressions.constantFalse())
                        .body(loopBody.build())
                        .build())
                .ret(constantInt(7));

        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(2_000)
                .targetMethodCodeLimit(100)
                .build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(policy)
                .compileUnit(definition.build());

        assertThat(unit.report().warnings())
                .extracting(CompilationWarning::category)
                .contains(CompilationWarning.Category.HUGE_METHOD);
        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(7);
    }

    @Test
    void testHardMethodLimitAppliesToEveryCompilationForm()
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedHardLimit" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(constantInt(7));
        ClassModel model = definition.build();
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()))
                .policy(new CompilationPolicy(1, 1, 1, 1, false));

        assertThatThrownBy(() -> compiler.compileClass(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("above the configured 1-byte hard limit");
        assertThatThrownBy(() -> compiler.compileClassBundle(List.of(model)))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("above the configured 1-byte hard limit");
        assertThatThrownBy(() -> compiler.compileUnit(model))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessageContaining("above the configured 1-byte hard limit");
    }

    @Test
    void testJvmMethodLimitAppliesToEveryCompilationForm()
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedJvmLimit" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        CodeBlock.Builder body = definition.classInitializer().body();
        // Class initializers stay in one method. Each iconst_0/pop pair takes two bytes,
        // and the compiler appends a one-byte return.
        BytecodeExpression zero = constantInt(0);
        for (int index = 0; index < 32_767; index++) {
            body.append(zero);
        }
        ClassCompiler compiler = ClassCompiler.forTarget(CompilationTarget.forClassLoader(getClass().getClassLoader()));
        ClassModel atLimit = definition.build();
        CompiledUnit unit = compiler.compileUnit(atLimit);
        assertThat(unit.report().classes().getFirst().methods())
                .filteredOn(method -> method.name().equals("<clinit>"))
                .extracting(CompilationReport.MethodInfo::codeBytes)
                .containsExactly(65_535);
        assertThat(compiler.compileClass(atLimit).classfile()).isEqualTo(unit.classfile(type));
        assertThat(compiler.compileClassBundle(List.of(atLimit)).classfile(type)).isEqualTo(unit.classfile(type));

        body.append(zero);
        ClassModel oversized = definition.build();
        String expectedMessage = "Generated method %s.<clinit>()void is 65537 bytes, above the JVM limit of 65535 bytes"
                .formatted(type.displayName());
        assertThatThrownBy(() -> compiler.compileClass(oversized))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage(expectedMessage)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessageContaining("Code length 65537 is outside the allowed range");
        assertThatThrownBy(() -> compiler.compileClassBundle(List.of(oversized)))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage(expectedMessage)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> compiler.compileUnit(oversized))
                .isInstanceOf(CompilationLimitException.class)
                .hasMessage(expectedMessage)
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testWideConstantPoolPressureCreatesCompanionClasses()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedWideConstants" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition touch = definition.method("touch", void.class).access(PUBLIC, STATIC);
        // 18,000 distinct longs take 36,000 constant-pool slots, above the 32,000-slot threshold.
        for (int index = 0; index < 18_000; index++) {
            touch.body().append(constantLong(100_000L + index).pop());
        }
        touch.body().ret();

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        generated.getMethod("touch").invoke(null);
    }

    @Test
    void testFieldAndIntConstantPressureCreatesCompanionClasses()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedFieldsAndInts" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition[] fields = new FieldDefinition[15_000];
        for (int index = 0; index < fields.length; index++) {
            fields[index] = definition.field("f" + index, int.class)
                    .access(PRIVATE, STATIC, FINAL)
                    .constantValue(100_000 + index)
                    .build();
        }
        MethodDefinition touch = definition.method("touch", int.class).access(PUBLIC, STATIC);
        Variable sum = touch.body().declare("sum", constantInt(0));
        for (FieldDefinition field : fields) {
            touch.body().append(sum.set(sum.add(getStatic(field))));
        }
        for (int index = 0; index < 21_000; index++) {
            touch.body().append(sum.set(sum.add(constantInt(200_000 + index))));
        }
        touch.body().ret(sum);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        int expected = 0;
        for (int index = 0; index < fields.length; index++) {
            expected += 100_000 + index;
        }
        for (int index = 0; index < 21_000; index++) {
            expected += 200_000 + index;
        }
        assertThat(generated.getMethod("touch").invoke(null)).isEqualTo(expected);
    }

    @Test
    void testFieldDominatedClassShardsZeroConstantMovableMethods()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedFieldDominated" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int index = 0; index < 16_500; index++) {
            definition.field("f" + index, int.class)
                    .access(PRIVATE, STATIC, FINAL)
                    .constantValue(100_000 + index)
                    .build();
        }
        MethodDefinition[] helpers = new MethodDefinition[10];
        for (int index = 0; index < helpers.length; index++) {
            Parameter value = arg("value", int.class);
            MethodDefinition helper = definition.method("step_" + index, int.class, value)
                    .access(PRIVATE, STATIC);
            helper.body().ret(value.add(constantInt(1)));
            helpers[index] = helper;
        }
        Parameter input = arg("input", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, input).access(PUBLIC, STATIC);
        Variable current = evaluate.body().declare("current", input);
        for (MethodDefinition helper : helpers) {
            evaluate.body().append(current.set(invokeStatic(helper, current)));
        }
        evaluate.body().ret(current);

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate", int.class).invoke(null, 5)).isEqualTo(15);
    }

    @Test
    void testFieldDominatedClassDoesNotWorsenPrimaryPoolForDistinctDescriptorHelpers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedDistinctDescriptorHelpers" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        for (int index = 0; index < 18_800; index++) {
            definition.field("f" + index, String.class)
                    .access(PRIVATE, STATIC, FINAL)
                    .constantValue("value_" + index)
                    .build();
        }
        Class<?>[] primitiveTypes = {boolean.class, int.class, long.class, float.class, double.class};
        BytecodeExpression[] defaultValues = {
                BytecodeExpressions.constantFalse(),
                constantInt(0),
                BytecodeExpressions.constantLong(0L),
                BytecodeExpressions.constantFloat(0.0f),
                BytecodeExpressions.constantDouble(0.0d),
        };
        int helperCount = 2_000;
        MethodDefinition[] helpers = new MethodDefinition[helperCount];
        BytecodeExpression[][] helperArgs = new BytecodeExpression[helperCount][];
        for (int index = 0; index < helperCount; index++) {
            int value = index;
            int p0 = value % 5;
            value /= 5;
            int p1 = value % 5;
            value /= 5;
            int p2 = value % 5;
            value /= 5;
            int p3 = value % 5;
            value /= 5;
            int p4 = value % 5;
            MethodDefinition helper = definition.method(
                            "step_" + index,
                            int.class,
                            arg("a", primitiveTypes[p0]),
                            arg("b", primitiveTypes[p1]),
                            arg("c", primitiveTypes[p2]),
                            arg("d", primitiveTypes[p3]),
                            arg("e", primitiveTypes[p4]))
                    .access(PRIVATE, STATIC);
            helper.body().ret(constantInt(1));
            helpers[index] = helper;
            helperArgs[index] = new BytecodeExpression[] {defaultValues[p0], defaultValues[p1], defaultValues[p2], defaultValues[p3], defaultValues[p4]};
        }
        for (int group = 0; group < 20; group++) {
            MethodDefinition caller = definition.method("callGroup_" + group, int.class).access(PUBLIC, STATIC);
            Variable sum = caller.body().declare("sum", constantInt(0));
            for (int offset = 0; offset < 100; offset++) {
                int index = group * 100 + offset;
                caller.body().append(sum.set(sum.add(invokeStatic(helpers[index], helperArgs[index]))));
            }
            caller.body().ret(sum);
        }

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        // Moving 2,000 zero-constant helpers with distinct descriptors would add more linked-call
        // constant-pool entries to the primary than it removes, overflowing 65,535 entries.
        assertThat(unit.types()).hasSize(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("callGroup_0").invoke(null)).isEqualTo(100);
        assertThat(generated.getMethod("callGroup_19").invoke(null)).isEqualTo(100);
    }

    @Test
    void testRepeatedNanConstantsShardCompanionClasses()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedNanConstants" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        int helperCount = 96;
        MethodDefinition[] helpers = new MethodDefinition[helperCount];
        for (int helperIndex = 0; helperIndex < helperCount; helperIndex++) {
            MethodDefinition helper = definition.method("nan_" + helperIndex, double.class).access(PRIVATE, STATIC);
            Variable sum = helper.body().declare("sum", BytecodeExpressions.constantDouble(0.0d));
            for (int step = 0; step < 200; step++) {
                helper.body().append(sum.set(sum.add(BytecodeExpressions.constantDouble(Double.NaN))));
            }
            helper.body().ret(sum);
            helpers[helperIndex] = helper;
        }
        MethodDefinition evaluate = definition.method("evaluate", boolean.class).access(PUBLIC, STATIC);
        Variable total = evaluate.body().declare("total", BytecodeExpressions.constantDouble(0.0d));
        for (MethodDefinition helper : helpers) {
            evaluate.body().append(total.set(total.add(invokeStatic(helper))));
        }
        evaluate.body().ret(total.notEqual(total));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(2);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(true);
    }

    @Test
    @SuppressWarnings("BanClassLoader") // Lazily defines synthetic RuntimeException subclasses for distinct constant-pool types.
    void testTypeOperandPressureShardsCompanionClassesPerKind()
            throws Exception
    {
        long id = NEXT_ID.incrementAndGet();
        String packageName = TestCompiledUnit.class.getPackageName();
        String typePrefix = packageName + ".SyntheticTypeOperand" + id + "_";
        int helperCount = 96;
        int typesPerHelper = 180;
        ClassDesc runtimeExceptionType = ClassDesc.of("java.lang.RuntimeException");
        ClassLoader syntheticTypeLoader = new ClassLoader(getClass().getClassLoader())
        {
            @Override
            protected Class<?> findClass(String name)
                    throws ClassNotFoundException
            {
                if (!name.startsWith(typePrefix)) {
                    throw new ClassNotFoundException(name);
                }
                ClassDesc classDesc = ClassDesc.of(name);
                byte[] bytes = ClassFile.of().build(classDesc, classBuilder -> classBuilder
                        .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                        .withSuperclass(runtimeExceptionType));
                return defineClass(name, bytes, 0, bytes.length);
            }
        };

        // 96 helpers * 180 distinct types each = 17,280 distinct classes (~34,560 real pool entries > 32,000),
        // exercising actual class-wide constant-pool pressure for every type-operand kind.
        ClassDesc[][] helperTypes = new ClassDesc[helperCount][typesPerHelper];
        int nextType = 0;
        for (int helperIndex = 0; helperIndex < helperCount; helperIndex++) {
            for (int typeIndex = 0; typeIndex < typesPerHelper; typeIndex++) {
                helperTypes[helperIndex][typeIndex] = ClassDesc.of(typePrefix + nextType++);
            }
        }

        for (String kind : new String[] {"InstanceOf", "Cast", "NewArray", "TryCatch"}) {
            ClassDesc type = ClassDesc.of(packageName + ".GeneratedTypeOperands" + kind + id);
            ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
            MethodDefinition[] helpers = new MethodDefinition[helperCount];
            for (int helperIndex = 0; helperIndex < helperCount; helperIndex++) {
                Parameter value = arg("value", Object.class);
                MethodDefinition helper = definition.method("check_" + helperIndex, boolean.class, value)
                        .access(PRIVATE, STATIC);
                Variable matched = helper.body().declare("matched", BytecodeExpressions.constantFalse());
                ClassDesc[] types = helperTypes[helperIndex];
                switch (kind) {
                    case "InstanceOf" -> {
                        for (int typeIndex = 0; typeIndex < typesPerHelper; typeIndex++) {
                            helper.body().append(matched.set(matched.or(value.instanceOf(types[typeIndex]))));
                        }
                    }
                    case "Cast" -> {
                        for (int typeIndex = 0; typeIndex < typesPerHelper; typeIndex++) {
                            helper.body().append(constantNull(Object.class).cast(types[typeIndex]).pop());
                        }
                    }
                    case "NewArray" -> {
                        for (int typeIndex = 0; typeIndex < typesPerHelper; typeIndex++) {
                            helper.body().append(newArray(types[typeIndex].arrayType(), 0).pop());
                        }
                    }
                    case "TryCatch" -> {
                        TryCatch.Builder tryCatch = TryCatch.builder().tryBlock(matched.set(matched));
                        for (int typeIndex = 0; typeIndex < typesPerHelper; typeIndex++) {
                            tryCatch.catching(types[typeIndex], "ignored", (catchBody, _) -> catchBody.append(matched.set(BytecodeExpressions.constantTrue())));
                        }
                        helper.body().append(tryCatch.build());
                    }
                    default -> throw new AssertionError(kind);
                }
                helper.body().ret(matched);
                helpers[helperIndex] = helper;
            }
            Parameter input = arg("input", Object.class);
            MethodDefinition evaluate = definition.method("evaluate", boolean.class, input).access(PUBLIC, STATIC);
            Variable result = evaluate.body().declare("result", BytecodeExpressions.constantFalse());
            for (MethodDefinition helper : helpers) {
                evaluate.body().append(result.set(result.or(invokeStatic(helper, input))));
            }
            evaluate.body().ret(result);

            StandardClassDefiner definer = StandardClassDefiner.builder(syntheticTypeLoader).build();
            CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
            assertThat(unit.types()).as("sharded unit types for %s", kind).hasSizeGreaterThan(2);
            assertThat(unit.report().classes())
                    .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

            Class<?> generated = definer.defineUnit(unit).primaryClass();
            assertThat(generated.getMethod("evaluate", Object.class).invoke(null, new Object[] {null})).isEqualTo(false);
        }
    }

    @Test
    void testHelperCountShardingDoesNotMoveAuthoredMethodWhenPrimaryPoolGrows()
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredPoolGuard" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);

        // One tiny authored private static method with its own descriptor called from many pinned
        // entry points: moving it out of primary adds a new MethodHandle.invokeExact descriptor
        // and linked-method entry, growing primary's class-wide constant pool compared to moving
        // only the generated helpers.
        Parameter stepInput = arg("x", long.class);
        MethodDefinition step = definition.method("step", long.class, stepInput).access(PRIVATE, STATIC);
        step.body().ret(stepInput.add(constantLong(1)));

        // > 96 generated helpers with (I)I and few constants, while public callers hold > 32,000
        // slots and each calls step(long).
        Set<String> generatedNames = new LinkedHashSet<>();
        MethodDefinition[] generatedHelpers = new MethodDefinition[100];
        for (int index = 0; index < generatedHelpers.length; index++) {
            String name = "helper$statements$" + index;
            generatedNames.add(name);
            Parameter helperInput = arg("x", int.class);
            MethodDefinition helper = definition.method(name, int.class, helperInput).access(PRIVATE, STATIC);
            helper.body().ret(helperInput.add(constantInt(index)));
            generatedHelpers[index] = helper;
        }
        // Keep primary over 32,000 slots via public methods that call step() and use distinct longs.
        int nextConstant = 0;
        for (int callerIndex = 0; callerIndex < 200; callerIndex++) {
            Parameter callerInput = arg("x", int.class);
            MethodDefinition caller = definition.method("caller" + callerIndex, long.class, callerInput).access(PUBLIC, STATIC);
            Variable acc = caller.body().declare("acc", invokeStatic(step, callerInput.cast(long.class)));
            for (int c = 0; c < 90; c++) {
                caller.body().append(acc.set(acc.add(constantLong(100_000L + nextConstant++))));
            }
            if (callerIndex < generatedHelpers.length) {
                caller.body().append(acc.set(acc.add(invokeStatic(generatedHelpers[callerIndex], callerInput).cast(long.class))));
            }
            caller.body().ret(acc);
        }

        ClassModel model = definition.build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassSharder.Result sharded = ClassSharder.shard(
                model,
                generatedNames,
                new LinkageContext(definer.compilationTarget(), List.of(model)),
                Set.of());
        assertThat(sharded.auxiliaries()).isNotEmpty();
        // Generated helpers sharded to relieve helper count, while authored `step` stayed on primary.
        assertThat(sharded.primary().methods().stream().map(MethodDefinition.Model::name))
                .contains("step")
                .doesNotContain("helper$statements$0");
    }

    @Test
    void testAuthoredMethodWithManyCallersMovesWhenRelievingPoolPressure()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredManyCallers" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);

        // One authored private static method with its own descriptor and 700 distinct longs, called
        // from 800 entry points. Emission binds the linked method once per class, so moving `step`
        // shrinks the primary constant pool below 65,535 even though per-method counting would
        // overcharge invokeExact across all 800 callers.
        Parameter stepInput = arg("x", long.class);
        MethodDefinition step = definition.method("step", long.class, stepInput).access(PRIVATE, STATIC);
        Variable stepAcc = step.body().declare("acc", stepInput);
        long expectedStepDelta = 0;
        for (int index = 0; index < 700; index++) {
            long value = 1_000_000L + index;
            expectedStepDelta += value;
            step.body().append(stepAcc.set(stepAcc.add(constantLong(value))));
        }
        step.body().ret(stepAcc);

        // Also include > 96 generated helpers so moving `step` relieves both helper count and pool pressure.
        Set<String> generatedNames = new LinkedHashSet<>();
        MethodDefinition[] generatedHelpers = new MethodDefinition[100];
        for (int index = 0; index < generatedHelpers.length; index++) {
            String name = "helper$statements$" + index;
            generatedNames.add(name);
            Parameter helperInput = arg("x", int.class);
            MethodDefinition helper = definition.method(name, int.class, helperInput).access(PRIVATE, STATIC);
            helper.body().ret(helperInput.add(constantInt(index)));
            generatedHelpers[index] = helper;
        }

        // 800 callers with 40 distinct longs each (~64,000 long slots + ~800 method names): keeping
        // `step`'s 1,400 slots overflows primary's 65,535 constant-pool limit, while moving `step` fits.
        int nextConstant = 0;
        long expectedCaller0Delta = 0;
        for (int callerIndex = 0; callerIndex < 800; callerIndex++) {
            Parameter callerInput = arg("x", int.class);
            MethodDefinition caller = definition.method("caller" + callerIndex, long.class, callerInput).access(PUBLIC, STATIC);
            Variable acc = caller.body().declare("acc", invokeStatic(step, callerInput.cast(long.class)));
            for (int c = 0; c < 40; c++) {
                long value = 10_000_000L + nextConstant++;
                if (callerIndex == 0) {
                    expectedCaller0Delta += value;
                }
                caller.body().append(acc.set(acc.add(constantLong(value))));
            }
            if (callerIndex < generatedHelpers.length) {
                caller.body().append(acc.set(acc.add(invokeStatic(generatedHelpers[callerIndex], callerInput).cast(long.class))));
            }
            caller.body().ret(acc);
        }

        ClassModel model = definition.build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassSharder.Result sharded = ClassSharder.shard(
                model,
                generatedNames,
                new LinkageContext(definer.compilationTarget(), List.of(model)),
                Set.of());
        assertThat(sharded.auxiliaries()).isNotEmpty();
        assertThat(sharded.primary().methods().stream().map(MethodDefinition.Model::name))
                .doesNotContain("step")
                .doesNotContain("helper$statements$0");

        // Full unit compilation also moves `step` and keeps every class within the JVM constant-pool limit.
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(model);
        assertThat(unit.report().classes())
                .hasSizeGreaterThan(1)
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));
        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("caller0", int.class).invoke(null, 5))
                .isEqualTo(5L + expectedStepDelta + expectedCaller0Delta + 5L);
    }

    @Test
    void testCompanionNamingSkipsSignatureAsTypeAndPeerReferences()
            throws Exception
    {
        long id = NEXT_ID.incrementAndGet();
        String packageName = TestCompiledUnit.class.getPackageName();
        ClassDesc primaryType = ClassDesc.of(packageName + ".GeneratedSigCollision" + id);
        ClassDesc peerType = ClassDesc.of(packageName + ".GeneratedSigPeer" + id);
        ClassDesc sigCollision = ClassDesc.of(packageName + ".GeneratedSigCollision" + id + "$Generated1");
        ClassDesc asTypeCollision = ClassDesc.of(packageName + ".GeneratedSigCollision" + id + "$Generated2");
        ClassDesc peerCollision = ClassDesc.of(packageName + ".GeneratedSigCollision" + id + "$Generated3");
        ClassDesc expectedCompanion = ClassDesc.of(packageName + ".GeneratedSigCollision" + id + "$Generated4");

        ClassDefinition sigDefinition = ClassDefinition.define(sigCollision).access(PUBLIC, FINAL);
        ClassDefinition asTypeDefinition = ClassDefinition.define(asTypeCollision).access(PUBLIC, FINAL);
        asTypeDefinition.method("target", String.class).access(PUBLIC, STATIC).body().ret(constantString("ok"));
        ClassDefinition peerCollisionDefinition = ClassDefinition.define(peerCollision).access(PUBLIC, FINAL);
        StandardClassDefiner existingDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        Class<?> existingAnchor = existingDefiner.defineUnit(
                        ClassCompiler.forTarget(existingDefiner.compilationTarget())
                                .compileUnit(sigDefinition.build(), List.of(asTypeDefinition.build(), peerCollisionDefinition.build())))
                .primaryClass();

        ClassDefinition primaryDefinition = ClassDefinition.define(primaryType).access(PUBLIC, FINAL);
        primaryDefinition.field("sigField", Object.class)
                .access(PRIVATE, STATIC)
                .signature(Signature.ClassTypeSig.of(
                        classDesc(List.class),
                        Signature.TypeArg.of(Signature.ClassTypeSig.of(sigCollision))))
                .build();
        MethodHandleDesc adaptedHandle = MethodHandleDesc.ofMethod(
                        DirectMethodHandleDesc.Kind.STATIC,
                        asTypeCollision,
                        "target",
                        MethodTypeDesc.of(CD_String))
                .asType(MethodTypeDesc.of(CD_Object));
        assertThat(adaptedHandle).isNotInstanceOf(DirectMethodHandleDesc.class);
        MethodDefinition evaluate = primaryDefinition.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 18_000; index++) {
            evaluate.body().append(constantLong(100_000L + index).pop());
        }
        evaluate.body()
                .append(constantDynamic((DynamicConstantDesc<?>) adaptedHandle).pop())
                .ret(constantInt(7));

        ClassDefinition peerDefinition = ClassDefinition.define(peerType).access(PUBLIC, FINAL);
        peerDefinition.field("peerRef", peerCollision).access(PRIVATE, STATIC).build();

        StandardClassDefiner definer = StandardClassDefiner.builder(existingAnchor.getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(primaryDefinition.build(), List.of(peerDefinition.build()));
        assertThat(unit.types())
                .contains(primaryType, peerType, expectedCompanion)
                .doesNotContain(sigCollision, asTypeCollision, peerCollision);

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(7);
    }

    @Test
    void testCompanionNamingSkipsReferencedGeneratedType()
            throws Exception
    {
        long id = NEXT_ID.incrementAndGet();
        ClassDesc primaryType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCompanionCollision" + id);
        ClassDesc existingCompanion = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCompanionCollision" + id + "$Generated1");
        ClassDesc expectedCompanion = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCompanionCollision" + id + "$Generated2");

        ClassDefinition existingDefinition = ClassDefinition.define(existingCompanion).access(PUBLIC, FINAL);
        existingDefinition.method("value", int.class).access(PUBLIC, STATIC).body().ret(constantInt(42));
        StandardClassDefiner existingDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        Class<?> existingClass = existingDefiner.defineUnit(
                        ClassCompiler.forTarget(existingDefiner.compilationTarget()).compileUnit(existingDefinition.build()))
                .primaryClass();

        ClassDefinition primaryDefinition = ClassDefinition.define(primaryType).access(PUBLIC, FINAL);
        MethodDefinition evaluate = primaryDefinition.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 18_000; index++) {
            evaluate.body().append(constantLong(100_000L + index).pop());
        }
        evaluate.body().ret(invokeStatic(existingCompanion, "value", CD_int));

        StandardClassDefiner definer = StandardClassDefiner.builder(existingClass.getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(primaryDefinition.build());
        assertThat(unit.types())
                .contains(primaryType, expectedCompanion)
                .doesNotContain(existingCompanion);

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);
    }

    @Test
    void testConstantPoolPressureCreatesCompanionClasses()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedConstants" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition touch = definition.method("touch", void.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 25_000; index++) {
            touch.body().append(constantString("generated-constant-" + index).pop());
        }
        touch.body().ret();

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        generated.getMethod("touch").invoke(null);
    }

    @Test
    void testBoundMethodHandlePressureCreatesCompanionClasses()
            throws Throwable
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedBoundHandles" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int helperIndex = 0; helperIndex < helpers.length; helperIndex++) {
            helpers[helperIndex] = definition.method("helper$expression$" + helperIndex, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            for (int bindingIndex = 0; bindingIndex < 500; bindingIndex++) {
                MethodHandle handle = MethodHandles.constant(int.class, helperIndex * 500 + bindingIndex);
                helpers[helperIndex].body().append(boundMethodHandle(handle).invoke().pop());
            }
            helpers[helperIndex].body().ret(constantInt(helperIndex));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0]));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);

        assertThat(unit.report().classes())
                .hasSizeGreaterThan(2)
                .allSatisfy(classInfo -> assertThat(classInfo.constantPoolCount()).isLessThan(65_535));
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(0);
    }

    @Test
    void testPlaceholdersAreBoundAfterCompilation()
            throws Throwable
    {
        Placeholder<Pattern> pattern = Placeholder.of("pattern", Pattern.class);
        Placeholder<MethodHandle> normalize = Placeholder.ofMethodHandle("normalize", MethodType.methodType(CharSequence.class, CharSequence.class));
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPlaceholders" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        // The argument is a String and the handle takes a CharSequence, so the call site is compiled with an adapted type.
        Parameter value = arg("value", String.class);
        definition.method("matches", boolean.class, value).access(PUBLIC, STATIC)
                .body()
                .ret(placeholder(pattern)
                        .invoke("matcher", Matcher.class, placeholderHandle(normalize).invoke(value))
                        .invoke("matches", boolean.class));
        assertThat(placeholder(pattern)).hasToString("placeholder(pattern)");
        assertThat(placeholderHandle(normalize)).hasToString("placeholderHandle(normalize: (CharSequence)CharSequence)");
        assertThat(placeholderHandle(normalize).invoke(value)).hasToString("placeholderHandle(normalize)(value)");

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit template = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        MethodHandle strip = MethodHandles.lookup().findVirtual(String.class, "strip", MethodType.methodType(String.class))
                .asType(MethodType.methodType(CharSequence.class, CharSequence.class));
        MethodHandle identity = MethodHandles.identity(CharSequence.class);

        assertThatThrownBy(() -> definer.defineUnit(template))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Compiled unit has no value for placeholder(pattern: Pattern); bind it before defining the unit");

        CompiledUnit stripped = template.bind(Map.of(pattern, Pattern.compile("abc.*"), normalize, strip));
        assertThat(matches(definer.defineUnit(stripped), " abcdef")).isTrue();
        assertThat(stripped.classfile(type)).isEqualTo(template.classfile(type));
        assertThat(stripped.report()).isSameAs(template.report());

        // The template stays unbound, so it serves other values. An entry for a placeholder it does not read is not checked.
        Placeholder<Pattern> unread = Placeholder.of("unread", Pattern.class);
        DefinedUnit exact = definer.defineUnit(template.bind(Map.of(pattern, Pattern.compile("abc.*"), normalize, identity, unread, "not a pattern")));
        assertThat(matches(exact, " abcdef")).isFalse();
        assertThat(matches(exact, "abcdef")).isTrue();

        // Binding a bound unit replaces its values and leaves that unit as it was.
        CompiledUnit rebound = stripped.bind(Map.of(pattern, Pattern.compile("xyz.*"), normalize, identity));
        assertThat(matches(definer.defineUnit(rebound), "xyz")).isTrue();
        assertThat(matches(definer.defineUnit(rebound), " abcdef")).isFalse();
        assertThat(matches(definer.defineUnit(stripped), " abcdef")).isTrue();
        assertThatThrownBy(() -> stripped.bind(Map.of(pattern, Pattern.compile("xyz.*"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No value for placeholderHandle(normalize: (CharSequence)CharSequence)");

        assertThatThrownBy(() -> template.bind(Map.of(pattern, Pattern.compile("abc.*"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No value for placeholderHandle(normalize: (CharSequence)CharSequence)");
        assertThatThrownBy(() -> template.bind(Map.of(pattern, "abc.*", normalize, identity)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Value of type java.lang.String cannot fill placeholder(pattern: Pattern)");
        assertThatThrownBy(() -> template.bind(Map.of(pattern, Pattern.compile("abc.*"), normalize, MethodHandles.identity(String.class))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Method handle of type (String)String cannot fill placeholderHandle(normalize: (CharSequence)CharSequence)");
    }

    @Test
    void testVarargsHandlesReceiveArrayArguments()
            throws Throwable
    {
        MethodHandle asList = MethodHandles.lookup().findStatic(Arrays.class, "asList", MethodType.methodType(List.class, Object[].class));
        assertThat(asList.isVarargsCollector()).isTrue();
        Placeholder<MethodHandle> placeholder = Placeholder.ofMethodHandle("asList", asList.type());
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedVarargsHandles" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        // The arguments are String[] and the handle takes an Object[], so both call sites are compiled with an adapted type.
        Parameter placeholderValues = arg("values", String[].class);
        definition.method("placeholder", List.class, placeholderValues).access(PUBLIC, STATIC).body()
                .ret(placeholderHandle(placeholder).invoke(placeholderValues));
        Parameter boundValues = arg("values", String[].class);
        definition.method("bound", List.class, boundValues).access(PUBLIC, STATIC).body()
                .ret(boundMethodHandle(asList).invoke(boundValues));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit template = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        DefinedUnit defined = definer.defineUnit(template.bind(Map.of(placeholder, asList)));
        String[] argument = {"a", "b"};
        for (String method : List.of("placeholder", "bound")) {
            MethodHandle handle = defined.primaryLookup().orElseThrow()
                    .findStatic(defined.primaryClass(), method, MethodType.methodType(List.class, String[].class));
            assertThat((List<?>) handle.invoke(argument)).isEqualTo(List.of("a", "b"));
        }
    }

    @Test
    void testPlaceholderHasOneValueAcrossCompanionClasses()
            throws Throwable
    {
        Placeholder<Object> placeholder = Placeholder.of("value", Object.class);
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedSharedPlaceholder" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        List<BytecodeExpression> values = new ArrayList<>();
        values.add(placeholder(placeholder));
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, Object.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(placeholder(placeholder));
            values.add(invokeStatic(helpers[index]));
        }
        definition.method("values", Object[].class).access(PUBLIC, STATIC).body().ret(newArray(Object[].class, values));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit template = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()).policy(testPolicy()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(template.types()).hasSizeGreaterThan(1);

        for (Object value : List.of(new Object(), new Object())) {
            DefinedUnit defined = definer.defineUnit(template.bind(Map.of(placeholder, value)));
            Object[] read = (Object[]) defined.primaryLookup().orElseThrow()
                    .findStatic(defined.primaryClass(), "values", MethodType.methodType(Object[].class))
                    .invoke();
            assertThat(read).hasSize(helpers.length + 1).allSatisfy(element -> assertThat(element).isSameAs(value));
        }
    }

    @Test
    void testPlaceholderRequiresCompiledUnit()
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedUnboundPlaceholder" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("value", Object.class).access(PUBLIC, STATIC).body().ret(placeholder(Placeholder.of("value", Object.class)));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        assertThatThrownBy(() -> ClassCompiler.forTarget(definer.compilationTarget()).compileClass(definition.build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Placeholder requires a compiled unit: placeholder(value: Object)");
        assertThatThrownBy(() -> placeholderHandle(Placeholder.of("handle", MethodHandle.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("placeholder does not declare a method type: placeholder(handle: MethodHandle)");
        assertThatThrownBy(() -> Placeholder.of(" ", Object.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("name is blank");
        assertThatThrownBy(() -> Placeholder.of("voidValue", void.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("type is void");
    }

    @Test
    void testPrimitivePlaceholdersBindWithoutUnboxing()
            throws Exception
    {
        Placeholder<Boolean> booleanValue = Placeholder.of("booleanValue", boolean.class);
        Placeholder<Byte> byteValue = Placeholder.of("byteValue", byte.class);
        Placeholder<Character> charValue = Placeholder.of("charValue", char.class);
        Placeholder<Short> shortValue = Placeholder.of("shortValue", short.class);
        Placeholder<Integer> intValue = Placeholder.of("intValue", int.class);
        Placeholder<Long> longValue = Placeholder.of("longValue", long.class);
        Placeholder<Float> floatValue = Placeholder.of("floatValue", float.class);
        Placeholder<Double> doubleValue = Placeholder.of("doubleValue", double.class);

        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPrimitivePlaceholders" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("booleanValue", boolean.class).access(PUBLIC, STATIC).body().ret(placeholder(booleanValue));
        definition.method("byteValue", byte.class).access(PUBLIC, STATIC).body().ret(placeholder(byteValue));
        definition.method("charValue", char.class).access(PUBLIC, STATIC).body().ret(placeholder(charValue));
        definition.method("shortValue", short.class).access(PUBLIC, STATIC).body().ret(placeholder(shortValue));
        definition.method("intValue", int.class).access(PUBLIC, STATIC).body().ret(placeholder(intValue));
        definition.method("longValue", long.class).access(PUBLIC, STATIC).body().ret(placeholder(longValue));
        definition.method("floatValue", float.class).access(PUBLIC, STATIC).body().ret(placeholder(floatValue));
        definition.method("doubleValue", double.class).access(PUBLIC, STATIC).body().ret(placeholder(doubleValue));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());

        java.lang.classfile.ClassModel parsed = ClassFile.of().parse(unit.classfile(type));
        assertThat(parsed.methods().stream()
                .flatMap(method -> method.code().stream())
                .flatMap(code -> code.elementList().stream())
                .toList())
                .noneMatch(InvokeInstruction.class::isInstance);

        Map<Placeholder<?>, Object> firstValues = Map.of(
                booleanValue, true,
                byteValue, (byte) 7,
                charValue, 'A',
                shortValue, (short) 300,
                intValue, 42,
                longValue, 123_456_789_012L,
                floatValue, 1.5f,
                doubleValue, 2.25d);
        assertPrimitivePlaceholderValues(definer.defineUnit(unit.bind(firstValues)).primaryClass(), firstValues);

        Map<Placeholder<?>, Object> secondValues = Map.of(
                booleanValue, false,
                byteValue, (byte) -5,
                charValue, 'Z',
                shortValue, (short) -12,
                intValue, -99,
                longValue, -987_654_321_098L,
                floatValue, -3.25f,
                doubleValue, -4.5d);
        assertPrimitivePlaceholderValues(definer.defineUnit(unit.bind(secondValues)).primaryClass(), secondValues);

        Map<Placeholder<?>, Object> wrongWrapper = new HashMap<>(firstValues);
        wrongWrapper.put(longValue, 42);
        assertThatThrownBy(() -> unit.bind(wrongWrapper))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Value of type java.lang.Integer cannot fill placeholder(longValue: long); expected java.lang.Long");

        StandardClassDefiner standardDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit nominalUnit = ClassCompiler.forTarget(standardDefiner.compilationTarget()).compileUnit(definition.build());
        assertPrimitivePlaceholderValues(standardDefiner.defineUnit(nominalUnit.bind(firstValues)).primaryClass(), firstValues);
    }

    private static void assertPrimitivePlaceholderValues(Class<?> generated, Map<Placeholder<?>, Object> expectedValues)
            throws ReflectiveOperationException
    {
        for (Map.Entry<Placeholder<?>, Object> entry : expectedValues.entrySet()) {
            assertThat(generated.getMethod(entry.getKey().name()).invoke(null)).isEqualTo(entry.getValue());
        }
    }

    @Test
    void testGeneratedLinksAreRewrittenThroughoutStructuredCode()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedStructuredLinks" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }

        Parameter input = arg("input", int.class);
        MethodDefinition evaluate = definition.method("evaluate", int.class, input).access(PUBLIC, STATIC);
        Variable result = evaluate.body().declare("result", constantInt(0));
        evaluate.body()
                .append(SwitchStatement.builder()
                        .expression(input)
                        .caseValue(0, result.set(invokeStatic(helpers[0])))
                        .defaultCase(result.set(invokeStatic(helpers[1])))
                        .build())
                .append(TryCatch.builder()
                        .tryBlock(result.set(result.add(invokeStatic(helpers[2]))))
                        .catching(RuntimeException.class, "failure", (body, _) -> body.append(result.set(invokeStatic(helpers[3]))))
                        .finallyBlock(result.set(result.add(invokeStatic(helpers[4]))))
                        .build())
                .ret(new LinkedSynthetic(result, helpers[5], helpers[6]));

        ClassModel logicalModel = definition.build();
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()).policy(testPolicy()),
                definer.compilationTarget(),
                logicalModel,
                helpers);
        assertThat(unit.types()).hasSize(3);

        DefinedUnit defined = definer.defineUnit(unit);
        assertThat(defined.primaryClass().getMethod("evaluate", int.class).invoke(null, 0)).isEqualTo(17);
        assertThat(defined.primaryClass().getMethod("evaluate", int.class).invoke(null, 1)).isEqualTo(18);
    }

    @Test
    void testProtectedMembersPreventHelperSharding()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedProtectedAccess" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type)
                .access(PUBLIC, FINAL)
                .superClass(ProtectedBase.class);
        Method protectedMethod = ProtectedBase.class.getDeclaredMethod("protectedValue");
        Field protectedField = ProtectedBase.class.getDeclaredField("PROTECTED_FIELD");

        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(index % 2 == 0 ? invokeStatic(protectedMethod) : getStatic(protectedField));
        }
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        evaluate.body().ret(invokeStatic(helpers[0]).add(invokeStatic(helpers[1])));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).containsExactly(type);

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);
    }

    @Test
    void testInvokeDynamicPinsHelperOnPrimary()
            throws Exception
    {
        DirectMethodHandleDesc bootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(TestCompiledUnit.class),
                "lookupClassCallSite",
                MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(bootstrap, "lookupClass", MethodTypeDesc.of(CD_Class));

        assertLookupSensitiveExpression("InvokeDynamic", invokeDynamic(callSite));
    }

    @Test
    void testDynamicConstantPinsHelperOnPrimary()
            throws Exception
    {
        DirectMethodHandleDesc bootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(TestCompiledUnit.class),
                "lookupClassConstant",
                MethodTypeDesc.of(CD_Object, CD_MethodHandles_Lookup, CD_String, CD_Class));
        DynamicConstantDesc<?> constant = DynamicConstantDesc.ofNamed(bootstrap, "lookupClass", CD_Class);

        assertLookupSensitiveExpression("DynamicConstant", constantDynamic(constant));
    }

    @Test
    void testHiddenLogicalClassLiteralPinsHelperOnPrimary()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedHiddenClassLiteral" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, Class.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(index == 0 ? constantClass(type) : constantClass(Object.class));
        }
        definition.method("evaluate", Class.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isSameAs(generated);
    }

    @Test
    void testHiddenLogicalMethodDescriptorPinsHelperOnPrimary()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedHiddenDescriptor" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        Parameter value = arg("value", type);
        helpers[0] = definition.method("helper$expression$0", int.class, value).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[0].body().ret(constantInt(42));
        for (int index = 1; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0], constantNull(type)));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);
    }

    @Test
    void testCallerSensitiveMethodPinsHelperOnPrimary()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCallerSensitive" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.method("secret", int.class).access(PRIVATE, STATIC).body().ret(constantInt(42));

        BytecodeExpression reflectedMethod = constantClass(type).invoke(
                "getDeclaredMethod",
                Method.class,
                constantString("secret"),
                newArray(Class[].class, 0));
        BytecodeExpression reflectedValue = reflectedMethod.invoke(
                        "invoke",
                        Object.class,
                        constantNull(Object.class),
                        newArray(Object[].class, 0))
                .cast(Integer.class)
                .invoke("intValue", int.class);

        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(index == 0 ? reflectedValue : constantInt(index));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0]));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(42);
    }

    @Test
    void testPublicMembersAllowHelperSharding()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPublicAccess" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        Method absoluteValue = Math.class.getMethod("abs", int.class);

        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(invokeStatic(absoluteValue, constantInt(-index)));
        }
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        evaluate.body().ret(invokeStatic(helpers[41]));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSizeGreaterThan(1);

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(41);
    }

    @Test
    void testOrderedGeneratedDependenciesAllowHelperSharding()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedOrderedDependencies" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(index == 0 ? constantInt(0) : invokeStatic(helpers[index - 1]).add(constantInt(1)));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[96]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSizeGreaterThan(1);

        DefinedUnit definedUnit = definer.defineUnit(unit);
        assertThat(definedUnit.types())
                .allSatisfy(generatedType -> assertThat(definedUnit.definedClass(generatedType).isHidden()).isTrue());
        assertThat(definedUnit.primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(96);
    }

    @Test
    void testForwardGeneratedDependencyAllowsHelperSharding()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedForwardDependency" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
        }
        // helper0 -> helper96 -> helper1 would form a companion cycle in declaration order ([0..95] vs [96]).
        helpers[0].body().ret(invokeStatic(helpers[96]));
        for (int index = 1; index < helpers.length - 1; index++) {
            helpers[index].body().ret(constantInt(index));
        }
        helpers[helpers.length - 1].body().ret(invokeStatic(helpers[1]).add(constantInt(95)));
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(3);
        assertThat(primaryMethodNames(unit)).doesNotContain("helper$expression$0", "helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isEqualTo(96);
    }

    @Test
    void testCyclicDependencyStaysOnPrimary()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCyclicDependency" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[100];
        int lastIndex = helpers.length - 1;
        Parameter depth = arg("depth", int.class);
        helpers[0] = definition.method("helper$expression$0", int.class, depth).access(PRIVATE, STATIC, SYNTHETIC);
        for (int index = 1; index < lastIndex; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }
        Parameter otherDepth = arg("depth", int.class);
        helpers[lastIndex] = definition.method("helper$expression$" + lastIndex, int.class, otherDepth).access(PRIVATE, STATIC, SYNTHETIC);

        helpers[0].body()
                .append(IfStatement.builder()
                        .condition(depth.lessThanOrEqual(constantInt(0)))
                        .then(constantInt(0).ret())
                        .build())
                .ret(invokeStatic(helpers[lastIndex], depth.subtract(constantInt(1))).add(constantInt(1)));
        helpers[lastIndex].body()
                .append(IfStatement.builder()
                        .condition(otherDepth.lessThanOrEqual(constantInt(0)))
                        .then(constantInt(0).ret())
                        .build())
                .ret(invokeStatic(helpers[0], otherDepth.subtract(constantInt(1))).add(constantInt(1)));
        Parameter input = arg("input", int.class);
        definition.method("evaluate", int.class, input).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0], input));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(3);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0", "helper$expression$" + lastIndex)
                .doesNotContain("helper$expression$1", "helper$expression$" + (lastIndex - 1));

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate", int.class).invoke(null, 5)).isEqualTo(5);
    }

    @Test
    void testGeneratedHelperWithLabelsLoopsAndTryCatchShards()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedControlFlowShards" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            Parameter value = arg("value", int.class);
            helpers[index] = definition.method("helper$expression$" + index, int.class, value).access(PRIVATE, STATIC, SYNTHETIC);
            CodeBlock.Builder body = helpers[index].body();
            CodeLabel done = body.label("done");
            Variable total = body.declare("total", constantInt(0));
            body.append(IfStatement.builder()
                    .condition(value.lessThan(constantInt(0)))
                    .then(CodeBlock.blockBuilder()
                            .append(total.set(constantInt(-1)))
                            .jump(done)
                            .build())
                    .build());

            Variable i = body.declare(int.class, "i");
            ForLoop.Builder loop = ForLoop.builder();
            int constant = index;
            loop.initialize(i.set(constantInt(0)))
                    .condition(i.lessThan(value))
                    .update(i.increment())
                    .body(CodeBlock.blockBuilder()
                            .append(IfStatement.builder()
                                    .condition(i.equal(constantInt(3)))
                                    .then(loop.breakLoop())
                                    .build())
                            .append(TryCatch.builder()
                                    .tryBlock(CodeBlock.blockBuilder()
                                            .append(IfStatement.builder()
                                                    .condition(i.equal(constantInt(2)))
                                                    .then(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject())
                                                    .build())
                                            .append(total.set(total.add(i.add(constantInt(constant)))))
                                            .build())
                                    .catching(IllegalStateException.class, "ignored", (catchBody, _) -> catchBody.append(total.set(total.add(constantInt(constant + 100)))))
                                    .build())
                            .build());
            body.append(loop.build())
                    .mark(done)
                    .ret(total);
        }
        Parameter input = arg("input", int.class);
        definition.method("evaluate", int.class, input).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[5], input));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                definition.build(),
                helpers);
        assertThat(unit.types()).hasSize(3);
        assertThat(primaryMethodNames(unit)).doesNotContain("helper$expression$0", "helper$expression$5", "helper$expression$96");

        Method evaluate = definer.defineUnit(unit).primaryClass().getMethod("evaluate", int.class);
        assertThat(evaluate.invoke(null, -1)).isEqualTo(-1);
        assertThat(evaluate.invoke(null, 2)).isEqualTo(11);
        assertThat(evaluate.invoke(null, 5)).isEqualTo(116);
    }

    @Test
    void testGeneratedHelperWithPackagePrivatePrivateNestedArrayCloneAndNestmateAccess()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCompanionAccess" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            Parameter nested = arg("nested", NestmateData.class);
            Parameter values = arg("values", int[].class);
            helpers[index] = definition.method("helper$expression$" + index, int.class, nested, values).access(PRIVATE, STATIC, SYNTHETIC);
            Variable sub = helpers[index].body().declare(
                    "sub",
                    BytecodeExpressions.newInstance(classDesc(PackageShardingFixtures.Subclass.class), MethodTypeDesc.of(CD_void, CD_int), constantInt(index)));
            BytecodeExpression cloned = values.invoke("clone", Object.class).cast(int[].class).getElement(0);
            helpers[index].body().ret(sub.invoke("value", int.class)
                    .add(sub.invoke("defaultBonus", int.class))
                    .add(sub.getField("fieldValue", int.class))
                    .add(cloned));
        }
        Parameter nested = arg("nested", NestmateData.class);
        Parameter values = arg("values", int[].class);
        definition.method("evaluate", int.class, nested, values).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[41], nested, values));

        // Without NESTMATE, private nested types in descriptors and cross-nest package-private classes still shard.
        HiddenClassDefiner packageDefiner = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit packageUnit = compileSharded(
                ClassCompiler.forTarget(packageDefiner.compilationTarget()),
                packageDefiner.compilationTarget(),
                definition.build(),
                helpers);
        assertThat(packageUnit.types()).hasSize(3);
        assertThat(primaryMethodNames(packageUnit)).doesNotContain("helper$expression$0", "helper$expression$41");
        Class<?> packageClass = packageDefiner.defineUnit(packageUnit).primaryClass();
        assertThat(packageClass.getMethod("evaluate", NestmateData.class, int[].class).invoke(null, new NestmateData(10), new int[] {1})).isEqualTo(86);

        // With NESTMATE, private member access on a nestmate shards; without NESTMATE it stays on the primary.
        ClassDesc nestType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedNestmateHelper" + NEXT_ID.incrementAndGet());
        ClassDefinition nestDefinition = ClassDefinition.define(nestType).access(PUBLIC, FINAL);
        MethodDefinition[] nestHelpers = new MethodDefinition[97];
        for (int index = 0; index < nestHelpers.length; index++) {
            Parameter data = arg("data", NestmateData.class);
            nestHelpers[index] = nestDefinition.method("helper$expression$" + index, int.class, data).access(PRIVATE, STATIC, SYNTHETIC);
            nestHelpers[index].body().ret(data.getField("secret", int.class).add(constantInt(index)));
        }
        Parameter data = arg("data", NestmateData.class);
        nestDefinition.method("evaluate", int.class, data).access(PUBLIC, STATIC).body().ret(invokeStatic(nestHelpers[42], data));
        ClassModel nestModel = nestDefinition.build();

        CompiledUnit nonNestUnit = compileSharded(
                ClassCompiler.forTarget(packageDefiner.compilationTarget()),
                packageDefiner.compilationTarget(),
                nestModel,
                nestHelpers);
        assertThat(nonNestUnit.types()).containsExactly(nestType);

        HiddenClassDefiner nestDefiner = HiddenClassDefiner.builder(MethodHandles.lookup()).options(NESTMATE).build();
        CompiledUnit nestUnit = compileSharded(
                ClassCompiler.forTarget(nestDefiner.compilationTarget()),
                nestDefiner.compilationTarget(),
                nestModel,
                nestHelpers);
        assertThat(nestUnit.types()).hasSize(3);
        assertThat(nestDefiner.defineUnit(nestUnit).primaryClass().getMethod("evaluate", NestmateData.class).invoke(null, new NestmateData(10))).isEqualTo(52);
    }

    @Test
    void testGeneratedHelperWithUnloadableOptionalMemberShards()
            throws Exception
    {
        ClassDesc missingType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".MissingOptionalType" + NEXT_ID.incrementAndGet());
        ClassDesc libType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".OptionalMemberLib" + NEXT_ID.incrementAndGet());
        byte[] libClassfile = ClassFile.of().build(libType, classBuilder -> classBuilder
                .withFlags(PUBLIC, FINAL)
                .withMethodBody("value", MethodTypeDesc.of(CD_int), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code
                        .bipush(42)
                        .ireturn())
                .withMethodBody("packageValue", MethodTypeDesc.of(CD_int), ClassFile.ACC_STATIC, code -> code
                        .bipush(7)
                        .ireturn())
                .withMethodBody("optional", MethodTypeDesc.of(CD_void, missingType), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> code
                        .return_()));

        StandardClassDefiner libDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        libDefiner.defineCompiledClass(new CompiledClass(
                libDefiner.compilationTarget(),
                libType,
                libClassfile,
                RuntimeData.EMPTY,
                Set.of(),
                false));

        ClassDesc hostType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".OptionalMemberHost" + NEXT_ID.incrementAndGet());
        ClassDefinition hostDefinition = ClassDefinition.define(hostType).access(PUBLIC, FINAL);
        hostDefinition.method("lookup", MethodHandles.Lookup.class).access(PUBLIC, STATIC)
                .body().ret(invokeStatic(MethodHandles.class, "lookup", MethodHandles.Lookup.class));
        Class<?> hostClass = libDefiner.defineClass(hostDefinition.build());
        MethodHandles.Lookup childLookup = (MethodHandles.Lookup) hostClass.getMethod("lookup").invoke(null);

        ClassDesc publicCallerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedOptionalLibPublicCaller" + NEXT_ID.incrementAndGet());
        ClassDefinition publicDefinition = ClassDefinition.define(publicCallerType).access(PUBLIC, FINAL);
        MethodDefinition[] publicHelpers = new MethodDefinition[97];
        for (int index = 0; index < publicHelpers.length; index++) {
            publicHelpers[index] = publicDefinition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            publicHelpers[index].body().ret(invokeStatic(libType, "value", CD_int));
        }
        publicDefinition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(publicHelpers[0]));
        ClassModel publicModel = publicDefinition.build();

        CompiledUnit nominalPublicUnit = compileSharded(
                ClassCompiler.forTarget(libDefiner.compilationTarget()),
                libDefiner.compilationTarget(),
                publicModel,
                publicHelpers);
        assertThat(nominalPublicUnit.types()).hasSize(3);
        assertThat(libDefiner.defineUnit(nominalPublicUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(42);

        HiddenClassDefiner hiddenDefiner = HiddenClassDefiner.builder(childLookup).build();
        CompiledUnit hiddenPublicUnit = compileSharded(
                ClassCompiler.forTarget(hiddenDefiner.compilationTarget()),
                hiddenDefiner.compilationTarget(),
                publicModel,
                publicHelpers);
        assertThat(hiddenPublicUnit.types()).hasSize(3);
        assertThat(hiddenDefiner.defineUnit(hiddenPublicUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(42);

        ClassDesc packageCallerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedOptionalLibPackageCaller" + NEXT_ID.incrementAndGet());
        ClassDefinition packageDefinition = ClassDefinition.define(packageCallerType).access(PUBLIC, FINAL);
        MethodDefinition[] packageHelpers = new MethodDefinition[97];
        for (int index = 0; index < packageHelpers.length; index++) {
            packageHelpers[index] = packageDefinition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            packageHelpers[index].body().ret(invokeStatic(libType, "packageValue", CD_int));
        }
        packageDefinition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(packageHelpers[0]));
        ClassModel packageModel = packageDefinition.build();

        CompiledUnit hiddenPackageUnit = compileSharded(
                ClassCompiler.forTarget(hiddenDefiner.compilationTarget()),
                hiddenDefiner.compilationTarget(),
                packageModel,
                packageHelpers);
        assertThat(hiddenPackageUnit.types()).hasSize(3);
        assertThat(hiddenDefiner.defineUnit(hiddenPackageUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(7);

        // Class-loader fallback reflects on declared methods and treats LinkageError from the missing optional type as inaccessible.
        CompiledUnit nominalPackageUnit = compileSharded(
                ClassCompiler.forTarget(libDefiner.compilationTarget()),
                libDefiner.compilationTarget(),
                packageModel,
                packageHelpers);
        assertThat(nominalPackageUnit.types()).containsExactly(packageCallerType);
        assertThat(libDefiner.defineUnit(nominalPackageUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(7);
    }

    @Test
    void testNominalClassLoaderShardsPackagePrivateInterfaceDefaultAndGeneratedOwner()
            throws Exception
    {
        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();

        ClassDesc defaultIfaceType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".NominalDefaultIface" + NEXT_ID.incrementAndGet());
        ClassDefinition defaultIface = ClassDefinition.defineInterface(defaultIfaceType);
        defaultIface.method("bonus", int.class).access(PUBLIC).body().ret(constantInt(3));

        ClassDesc pkgPeerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".NominalPackagePeer" + NEXT_ID.incrementAndGet());
        ClassDefinition pkgPeer = ClassDefinition.define(pkgPeerType).addInterface(defaultIfaceType);
        FieldDefinition peerField = pkgPeer.field("stored", int.class).access(FINAL).build();
        Parameter initValue = arg("stored", int.class);
        MethodDefinition peerCtor = pkgPeer.constructor(initValue);
        peerCtor.body()
                .invokeSuperConstructor()
                .append(peerCtor.thisVariable().setField(peerField, initValue))
                .ret();
        MethodDefinition peerRead = pkgPeer.method("read", int.class);
        peerRead.body().ret(peerRead.thisVariable().getField(peerField));
        definer.defineClasses(List.of(defaultIface.build(), pkgPeer.build()));

        ClassDesc callerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".NominalPackageCaller" + NEXT_ID.incrementAndGet());
        ClassDefinition caller = ClassDefinition.define(callerType).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = caller.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            Variable peer = helpers[index].body().declare(
                    "peer",
                    BytecodeExpressions.newInstance(pkgPeerType, MethodTypeDesc.of(CD_void, CD_int), constantInt(index)));
            helpers[index].body().ret(peer.invoke("read", MethodTypeDesc.of(CD_int))
                    .add(peer.invoke("bonus", MethodTypeDesc.of(CD_int)))
                    .add(peer.getField(pkgPeerType, "stored", CD_int)));
        }
        caller.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[10]));

        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                caller.build(),
                helpers);
        assertThat(unit.types()).hasSize(3);
        assertThat(primaryMethodNames(unit)).doesNotContain("helper$expression$0", "helper$expression$10");
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(23);

        // Generated peer owner in the same LinkageContext also passes companion accessibility checks.
        ClassDesc generatedPeerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedUnitPeer" + NEXT_ID.incrementAndGet());
        ClassDefinition generatedPeer = ClassDefinition.define(generatedPeerType);
        FieldDefinition generatedField = generatedPeer.field("value", int.class).access(FINAL).build();
        Parameter peerArg = arg("value", int.class);
        MethodDefinition generatedCtor = generatedPeer.constructor(peerArg);
        generatedCtor.body()
                .invokeSuperConstructor()
                .append(generatedCtor.thisVariable().setField(generatedField, peerArg))
                .ret();
        MethodDefinition generatedGetValue = generatedPeer.method("getValue", int.class);
        generatedGetValue.body().ret(generatedGetValue.thisVariable().getField(generatedField));
        ClassModel generatedPeerModel = generatedPeer.build();

        ClassDesc generatedCallerType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPeerCaller" + NEXT_ID.incrementAndGet());
        ClassDefinition generatedCaller = ClassDefinition.define(generatedCallerType).access(PUBLIC, FINAL);
        MethodDefinition[] generatedHelpers = new MethodDefinition[97];
        for (int index = 0; index < generatedHelpers.length; index++) {
            generatedHelpers[index] = generatedCaller.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            Variable peer = generatedHelpers[index].body().declare(
                    "peer",
                    BytecodeExpressions.newInstance(generatedPeerType, MethodTypeDesc.of(CD_void, CD_int), constantInt(index)));
            generatedHelpers[index].body().ret(peer.invoke("getValue", MethodTypeDesc.of(CD_int)).add(peer.getField(generatedPeerType, "value", CD_int)));
        }
        generatedCaller.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(generatedHelpers[5]));
        ClassModel generatedCallerModel = generatedCaller.build();

        Set<String> generatedMethodNames = Set.copyOf(Arrays.stream(generatedHelpers).map(MethodDefinition::name).toList());
        ClassSharder.Result sharded = ClassSharder.shard(
                generatedCallerModel,
                generatedMethodNames,
                new LinkageContext(definer.compilationTarget(), List.of(generatedCallerModel, generatedPeerModel)),
                Set.of());
        assertThat(sharded.auxiliaries()).hasSize(2);
        assertThat(sharded.primary().methods().stream().map(MethodDefinition.Model::name)).doesNotContain("helper$expression$0", "helper$expression$5");
    }

    @Test
    void testCallerSensitiveSubclassAndRestrictedLookupPinHelpers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedCallerSensitiveSubclass" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        helpers[0] = definition.method("helper$expression$0", AtomicIntegerFieldUpdater.class).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[0].body().ret(invokeStatic(
                UpdaterAlias.class,
                "newUpdater",
                AtomicIntegerFieldUpdater.class,
                constantClass(CountHolder.class),
                constantString("count")));
        helpers[1] = definition.method("helper$expression$1", MethodHandle.class).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[1].body().ret(invokeStatic(
                MethodHandles.class,
                "constant",
                MethodHandle.class,
                constantClass(String.class),
                constantString("ok").cast(Object.class)));
        for (int index = 2; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body()
                .ret(invokeStatic(helpers[0]).invoke("incrementAndGet", int.class, BytecodeExpressions.newInstance(CountHolder.class).cast(Object.class)));
        ClassModel model = definition.build();

        StandardClassDefiner nominalDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit nominalUnit = compileSharded(
                ClassCompiler.forTarget(nominalDefiner.compilationTarget()),
                nominalDefiner.compilationTarget(),
                model,
                helpers);
        assertThat(nominalUnit.types()).hasSize(2);
        assertThat(primaryMethodNames(nominalUnit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        // A privateLookupIn lookup lacks ORIGINAL; caller-sensitive detection must still pin helper$expression$0.
        MethodHandles.Lookup restrictedLookup = MethodHandles.privateLookupIn(CountHolder.class, MethodHandles.lookup());
        HiddenClassDefiner restrictedDefiner = HiddenClassDefiner.builder(restrictedLookup).build();
        CompiledUnit restrictedUnit = compileSharded(
                ClassCompiler.forTarget(restrictedDefiner.compilationTarget()),
                restrictedDefiner.compilationTarget(),
                model,
                helpers);
        assertThat(restrictedUnit.types()).hasSize(2);
        assertThat(primaryMethodNames(restrictedUnit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");
        assertThat(restrictedDefiner.defineUnit(restrictedUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(1);
    }

    @Test
    void testNominalMethodHandleInvokeWithUnresolvedSelfTypeCompiles()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedSelfPolymorphic" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        definition.constructor().access(PUBLIC).body().invokeSuperConstructor().ret();
        MethodDefinition[] helpers = new MethodDefinition[97];
        Parameter handle = arg("handle", MethodHandle.class);
        Parameter self = arg("self", type);
        helpers[0] = definition.method("helper$expression$0", Object.class, handle, self).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[0].body().ret(handle.invoke("invoke", MethodTypeDesc.of(CD_Object, type), self));
        for (int index = 1; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }
        Parameter evalHandle = arg("handle", MethodHandle.class);
        definition.method("evaluate", Object.class, evalHandle).access(PUBLIC, STATIC).body()
                .ret(invokeStatic(helpers[0], evalHandle, BytecodeExpressions.newInstance(type, MethodTypeDesc.of(CD_void))));

        StandardClassDefiner definer = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                definition.build(),
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        MethodHandle identity = MethodHandles.identity(Object.class);
        assertThat(generated.getMethod("evaluate", MethodHandle.class).invoke(null, identity)).isInstanceOf(generated);
    }

    @Test
    void testGeneratedHelperExceedingMethodHandleArityStaysOnPrimary()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedHighArity" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        // 127 long parameters (254 slots) + 1 int parameter (1 slot) = 128 parameters, 255 slots.
        Parameter[] wideParams = new Parameter[128];
        BytecodeExpression[] wideArgs = new BytecodeExpression[128];
        for (int index = 0; index < 127; index++) {
            wideParams[index] = arg("p" + index, long.class);
            wideArgs[index] = constantLong(index);
        }
        wideParams[127] = arg("tail", int.class);
        wideArgs[127] = constantInt(254);
        helpers[0] = definition.method("helper$expression$0", int.class, wideParams).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[0].body().ret(wideParams[127]);
        for (int index = 1; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(constantInt(index));
        }
        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(helpers[0], wideArgs));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                definition.build(),
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(254);
    }

    @Test
    void testPartialShardingRelievesPrimaryConstantPressure()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedPartialConstantPressure" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition evaluate = definition.method("evaluate", int.class).access(PUBLIC, STATIC);
        for (int index = 0; index < 15_000; index++) {
            evaluate.body().append(constantString("primary-" + index).pop());
        }
        MethodDefinition[] helpers = new MethodDefinition[20];
        DirectMethodHandleDesc bootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(TestCompiledUnit.class),
                "lookupClassCallSite",
                MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));
        helpers[0] = definition.method("helper$expression$0", Class.class).access(PRIVATE, STATIC, SYNTHETIC);
        helpers[0].body().ret(invokeDynamic(DynamicCallSiteDesc.of(bootstrap, "owner", MethodTypeDesc.of(CD_Class))));
        for (int helperIndex = 1; helperIndex < helpers.length; helperIndex++) {
            helpers[helperIndex] = definition.method("helper$expression$" + helperIndex, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            for (int constantIndex = 0; constantIndex < 500; constantIndex++) {
                helpers[helperIndex].body().append(constantString("helper-" + helperIndex + "-" + constantIndex).pop());
            }
            helpers[helperIndex].body().ret(constantInt(helperIndex));
        }
        evaluate.body().append(invokeStatic(helpers[0]).pop()).ret(invokeStatic(helpers[19]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                definition.build(),
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$19");
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(19);
    }

    @Test
    void testSmallAuthoredPrivateStaticMethodsAreNotSharded()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedSmallAuthoredMethods" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] authored = new MethodDefinition[97];
        for (int index = 0; index < authored.length; index++) {
            authored[index] = definition.method("helper_" + index, int.class).access(PRIVATE, STATIC);
            authored[index].body().ret(constantInt(index));
        }
        Parameter selector = arg("selector", int.class);
        SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(selector);
        for (int index = 0; index < authored.length; index++) {
            switchBuilder.caseValue(index, invokeStatic(authored[index]).ret());
        }
        switchBuilder.defaultCase(constantInt(-1).ret());
        definition.method("evaluate", int.class, selector).access(PUBLIC, STATIC).body().append(switchBuilder.build());

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).containsExactly(type);
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate", int.class).invoke(null, 42)).isEqualTo(42);

        // Even when >96 generated helpers trigger sharding, authored private static methods stay on the primary without constant pressure.
        ClassDesc mixedType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedHelpersWithAuthoredMethods" + NEXT_ID.incrementAndGet());
        ClassDefinition mixedDefinition = ClassDefinition.define(mixedType).access(PUBLIC, FINAL);
        MethodDefinition[] generatedHelpers = new MethodDefinition[97];
        for (int index = 0; index < generatedHelpers.length; index++) {
            generatedHelpers[index] = mixedDefinition.method("helper$expression$" + index, int.class).access(PRIVATE, STATIC, SYNTHETIC);
            generatedHelpers[index].body().ret(constantInt(index));
        }
        MethodDefinition authoredOne = mixedDefinition.method("authoredOne", int.class).access(PRIVATE, STATIC);
        authoredOne.body().ret(constantInt(100));
        MethodDefinition authoredTwo = mixedDefinition.method("authoredTwo", int.class).access(PRIVATE, STATIC);
        authoredTwo.body().ret(constantInt(200));
        mixedDefinition.method("evaluate", int.class).access(PUBLIC, STATIC).body()
                .ret(invokeStatic(generatedHelpers[96]).add(invokeStatic(authoredOne)).add(invokeStatic(authoredTwo)));

        CompiledUnit mixedUnit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                mixedDefinition.build(),
                generatedHelpers);
        assertThat(mixedUnit.types()).hasSize(3);
        assertThat(primaryMethodNames(mixedUnit))
                .contains("authoredOne", "authoredTwo")
                .doesNotContain("helper$expression$0", "helper$expression$96");
        assertThat(definer.defineUnit(mixedUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(396);
    }

    @Test
    void testAuthoredPrivateStaticMethodsShardUnderConstantPressureWithLabelsLoopsAndTryCatch()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredSharding" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);

        int methodCount = 120;
        Parameter dispatchSelector = arg("selector", int.class);
        Parameter dispatchValue = arg("value", int.class);
        MethodDefinition dispatch = definition.method("dispatch", int.class, dispatchSelector, dispatchValue).access(PRIVATE, STATIC);

        MethodDefinition[] shapes = new MethodDefinition[methodCount];
        MethodDefinition[] leaves = new MethodDefinition[methodCount];
        for (int index = 0; index < methodCount; index++) {
            int constant = index;
            Parameter leafInput = arg("x", int.class);
            leaves[index] = definition.method("leaf_" + index, int.class, leafInput).access(PRIVATE, STATIC);
            for (int constantIndex = 0; constantIndex < 200; constantIndex++) {
                leaves[index].body().append(constantString("leaf-" + index + "-" + constantIndex).pop());
            }
            leaves[index].body().ret(leafInput.add(constantInt(index)));

            Parameter input = arg("x", int.class);
            shapes[index] = definition.method("shape_" + index, int.class, input).access(PRIVATE, STATIC);
            CodeBlock.Builder body = shapes[index].body();
            CodeLabel done = body.label("done");
            Variable accumulator = body.declare("acc", constantInt(0));
            Variable i = body.declare(int.class, "i");
            ForLoop.Builder loop = ForLoop.builder();
            loop.initialize(i.set(constantInt(0)))
                    .condition(i.lessThan(input))
                    .update(i.increment())
                    .body(CodeBlock.blockBuilder()
                            .append(IfStatement.builder()
                                    .condition(i.equal(constantInt(3)))
                                    .then(loop.breakLoop())
                                    .build())
                            .append(accumulator.set(accumulator.add(invokeStatic(leaves[index], i))))
                            .build());
            body.append(loop.build());
            body.append(IfStatement.builder()
                    .condition(input.greaterThanOrEqual(constantInt(0)))
                    .then(CodeBlock.blockBuilder().jump(done).build())
                    .build());
            body.append(TryCatch.builder()
                    .tryBlock(BytecodeExpressions.newInstance(IllegalStateException.class).throwObject())
                    .catching(IllegalStateException.class, "ignored", (catchBody, _) -> catchBody.append(accumulator.set(constantInt(-constant - 1))))
                    .build());
            body.mark(done);
            body.ret(accumulator);
        }

        SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(dispatchSelector);
        for (int index = 0; index < methodCount; index++) {
            switchBuilder.caseValue(index, invokeStatic(shapes[index], dispatchValue).ret());
        }
        switchBuilder.defaultCase(constantInt(-999).ret());
        dispatch.body().append(switchBuilder.build());

        Parameter selector = arg("selector", int.class);
        Parameter value = arg("value", int.class);
        definition.method("evaluate", int.class, selector, value).access(PUBLIC, STATIC).body().ret(invokeStatic(dispatch, selector, value));
        ClassModel model = definition.build();

        StandardClassDefiner standardDefiner = StandardClassDefiner.builder(getClass().getClassLoader()).build();
        CompiledUnit standardUnit = ClassCompiler.forTarget(standardDefiner.compilationTarget()).compileUnit(model);
        assertThat(standardUnit.types()).hasSizeGreaterThan(2);
        assertThat(primaryMethodNames(standardUnit)).doesNotContain("dispatch", "shape_0", "shape_119", "leaf_0", "leaf_119");
        Method standardEvaluate = standardDefiner.defineUnit(standardUnit).primaryClass().getMethod("evaluate", int.class, int.class);
        assertThat(standardEvaluate.invoke(null, 0, 5)).isEqualTo(3);
        assertThat(standardEvaluate.invoke(null, 10, 5)).isEqualTo(33);
        assertThat(standardEvaluate.invoke(null, 119, -1)).isEqualTo(-120);
        assertThat(standardEvaluate.invoke(null, 500, 1)).isEqualTo(-999);

        HiddenClassDefiner hiddenDefiner = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit hiddenUnit = ClassCompiler.forTarget(hiddenDefiner.compilationTarget()).compileUnit(model);
        assertThat(hiddenUnit.types()).hasSizeGreaterThan(2);
        assertThat(primaryMethodNames(hiddenUnit)).doesNotContain("dispatch", "shape_0", "shape_119", "leaf_0", "leaf_119");
        Method hiddenEvaluate = hiddenDefiner.defineUnit(hiddenUnit).primaryClass().getMethod("evaluate", int.class, int.class);
        assertThat(hiddenEvaluate.invoke(null, 0, 5)).isEqualTo(3);
        assertThat(hiddenEvaluate.invoke(null, 10, 5)).isEqualTo(33);
        assertThat(hiddenEvaluate.invoke(null, 119, -1)).isEqualTo(-120);
    }

    @Test
    void testAuthoredPrivateStaticMethodsShardWithNestmateAndPackagePrivateAccess()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredAccessSharding" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);

        MethodDefinition[] helpers = new MethodDefinition[100];
        for (int index = 0; index < helpers.length; index++) {
            Parameter data = arg("data", NestmateData.class);
            helpers[index] = definition.method("read_" + index, int.class, data).access(PRIVATE, STATIC);
            for (int constantIndex = 0; constantIndex < 250; constantIndex++) {
                helpers[index].body().append(constantString("access-" + index + "-" + constantIndex).pop());
            }
            helpers[index].body().ret(data.getField("secret", int.class)
                    .add(BytecodeExpressions.newInstance(classDesc(PackageShardingFixtures.Subclass.class), MethodTypeDesc.of(CD_void, CD_int), constantInt(index))
                            .invoke("value", int.class)));
        }
        Parameter selector = arg("selector", int.class);
        Parameter data = arg("data", NestmateData.class);
        SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(selector);
        for (int index = 0; index < helpers.length; index++) {
            switchBuilder.caseValue(index, invokeStatic(helpers[index], data).ret());
        }
        switchBuilder.defaultCase(constantInt(-1).ret());
        definition.method("evaluate", int.class, selector, data).access(PUBLIC, STATIC).body().append(switchBuilder.build());

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).options(NESTMATE).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(primaryMethodNames(unit)).doesNotContain("read_0", "read_99");
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate", int.class, NestmateData.class).invoke(null, 42, new NestmateData(10))).isEqualTo(52);
    }

    @Test
    void testAuthoredPrivateStaticPartialShardingPinsUnmovableMethodsAndCallers()
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredPartialSharding" + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        FieldDefinition counter = definition.field("counter", int.class).access(PRIVATE, STATIC).build();

        MethodDefinition readCounter = definition.method("readCounter", int.class).access(PRIVATE, STATIC);
        readCounter.body().ret(getStatic(counter));

        MethodDefinition readCounterCaller = definition.method("readCounterCaller", int.class).access(PRIVATE, STATIC);
        readCounterCaller.body().ret(invokeStatic(readCounter).add(constantInt(1)));

        MethodDefinition synced = definition.method("synced", int.class).access(PRIVATE, STATIC, SYNCHRONIZED);
        synced.body().ret(constantInt(7));

        MethodDefinition referenced = definition.method("referenced", int.class).access(PRIVATE, STATIC);
        referenced.body().ret(constantInt(13));

        MethodDefinition referencedByCondy = definition.method("referencedByCondy", int.class).access(PRIVATE, STATIC);
        referencedByCondy.body().ret(constantInt(17));

        Parameter n = arg("n", int.class);
        MethodDefinition factorial = definition.method("factorial", int.class, n).access(PRIVATE, STATIC);
        factorial.body()
                .append(IfStatement.builder().condition(n.lessThanOrEqual(constantInt(1))).then(constantInt(1).ret()).build())
                .ret(n.multiply(invokeStatic(factorial, n.subtract(constantInt(1)))));

        MethodDefinition[] buckets = new MethodDefinition[100];
        for (int index = 0; index < buckets.length; index++) {
            buckets[index] = definition.method("bucket_" + index, int.class).access(PRIVATE, STATIC);
            for (int constantIndex = 0; constantIndex < 250; constantIndex++) {
                buckets[index].body().append(constantString("bucket-" + index + "-" + constantIndex).pop());
            }
            buckets[index].body().ret(constantInt(index));
        }

        DirectMethodHandleDesc metafactory = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(LambdaMetafactory.class),
                "metafactory",
                MethodTypeDesc.of(
                        CD_CallSite,
                        CD_MethodHandles_Lookup,
                        CD_String,
                        CD_MethodType,
                        CD_MethodType,
                        classDesc(MethodHandle.class),
                        CD_MethodType));
        DirectMethodHandleDesc referencedHandle = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                type,
                "referenced",
                MethodTypeDesc.of(CD_int));
        BytecodeExpression supplier = invokeDynamic(DynamicCallSiteDesc.of(
                metafactory,
                "getAsInt",
                MethodTypeDesc.of(classDesc(IntSupplier.class)),
                MethodTypeDesc.of(CD_int),
                referencedHandle,
                MethodTypeDesc.of(CD_int)));

        DirectMethodHandleDesc handleBootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(TestCompiledUnit.class),
                "handleConstant",
                MethodTypeDesc.of(classDesc(MethodHandle.class), CD_MethodHandles_Lookup, CD_String, CD_Class, classDesc(MethodHandle.class)));
        DirectMethodHandleDesc referencedByCondyHandle = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                type,
                "referencedByCondy",
                MethodTypeDesc.of(CD_int));
        BytecodeExpression condyHandle = constantDynamic(DynamicConstantDesc.ofNamed(
                handleBootstrap,
                "target",
                classDesc(MethodHandle.class),
                referencedByCondyHandle));

        definition.method("evaluate", int.class).access(PUBLIC, STATIC).body()
                .ret(invokeStatic(readCounterCaller)
                        .add(invokeStatic(synced))
                        .add(supplier.invoke("getAsInt", int.class))
                        .add(condyHandle.invoke("invokeExact", MethodTypeDesc.of(CD_int)))
                        .add(invokeStatic(factorial, constantInt(5)))
                        .add(invokeStatic(buckets[99])));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(definition.build());
        assertThat(unit.types()).hasSizeGreaterThan(1);
        assertThat(primaryMethodNames(unit))
                .contains("readCounter", "readCounterCaller", "synced", "referenced", "referencedByCondy")
                .doesNotContain("factorial", "bucket_0", "bucket_99");
        assertThat(definer.defineUnit(unit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(1 + 7 + 13 + 17 + 120 + 99);
    }

    @Test
    void testCallerSensitiveCallPinsAuthoredPrivateStaticMethods()
            throws Exception
    {
        ClassDesc pinnedType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredCallerSensitive" + NEXT_ID.incrementAndGet());
        ClassDefinition pinnedDefinition = ClassDefinition.define(pinnedType).access(PUBLIC, FINAL);
        MethodDefinition[] pinnedHelpers = new MethodDefinition[100];
        for (int index = 0; index < pinnedHelpers.length; index++) {
            pinnedHelpers[index] = pinnedDefinition.method("helper_" + index, int.class).access(PRIVATE, STATIC);
            for (int constantIndex = 0; constantIndex < 250; constantIndex++) {
                pinnedHelpers[index].body().append(constantString("pinned-" + index + "-" + constantIndex).pop());
            }
            pinnedHelpers[index].body().ret(constantInt(index));
        }
        pinnedDefinition.method("lookup", MethodHandles.Lookup.class).access(PUBLIC, STATIC)
                .body().ret(invokeStatic(MethodHandles.class, "lookup", MethodHandles.Lookup.class));
        pinnedDefinition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(pinnedHelpers[99]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit pinnedUnit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(pinnedDefinition.build());
        assertThat(pinnedUnit.types()).containsExactly(pinnedType);
        assertThat(definer.defineUnit(pinnedUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(99);

        // Non-caller-sensitive MethodHandles methods like constant() do not pin authored methods.
        ClassDesc unpinnedType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedAuthoredMethodHandlesConstant" + NEXT_ID.incrementAndGet());
        ClassDefinition unpinnedDefinition = ClassDefinition.define(unpinnedType).access(PUBLIC, FINAL);
        MethodDefinition[] unpinnedHelpers = new MethodDefinition[100];
        for (int index = 0; index < unpinnedHelpers.length; index++) {
            unpinnedHelpers[index] = unpinnedDefinition.method("helper_" + index, int.class).access(PRIVATE, STATIC);
            for (int constantIndex = 0; constantIndex < 250; constantIndex++) {
                unpinnedHelpers[index].body().append(constantString("unpinned-" + index + "-" + constantIndex).pop());
            }
            unpinnedHelpers[index].body().ret(constantInt(index));
        }
        unpinnedDefinition.method("constantHandle", MethodHandle.class).access(PUBLIC, STATIC)
                .body().ret(invokeStatic(MethodHandles.class, "constant", MethodHandle.class, constantClass(String.class), constantString("ok").cast(Object.class)));
        unpinnedDefinition.method("evaluate", int.class).access(PUBLIC, STATIC).body().ret(invokeStatic(unpinnedHelpers[99]));

        CompiledUnit unpinnedUnit = ClassCompiler.forTarget(definer.compilationTarget()).compileUnit(unpinnedDefinition.build());
        assertThat(unpinnedUnit.types()).hasSizeGreaterThan(1);
        assertThat(primaryMethodNames(unpinnedUnit)).doesNotContain("helper_0", "helper_99");
        assertThat(definer.defineUnit(unpinnedUnit).primaryClass().getMethod("evaluate").invoke(null)).isEqualTo(99);
    }

    private static BytecodeExpression largeConstantExpression(int initialValue)
    {
        BytecodeExpression expression = constantInt(initialValue);
        for (int index = 0; index < 400; index++) {
            expression = expression.add(constantInt(1));
        }
        return expression;
    }

    private static void assertLookupSensitiveExpression(String name, BytecodeExpression expression)
            throws Exception
    {
        ClassDesc type = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".Generated" + name + NEXT_ID.incrementAndGet());
        ClassDefinition definition = ClassDefinition.define(type).access(PUBLIC, FINAL);
        MethodDefinition[] helpers = new MethodDefinition[97];
        for (int index = 0; index < helpers.length; index++) {
            helpers[index] = definition.method("helper$expression$" + index, Class.class).access(PRIVATE, STATIC, SYNTHETIC);
            helpers[index].body().ret(index == 0 ? expression : constantClass(Object.class));
        }
        MethodDefinition evaluate = definition.method("evaluate", Class.class).access(PUBLIC, STATIC);
        evaluate.body().ret(invokeStatic(helpers[0]));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        ClassModel model = definition.build();
        CompiledUnit unit = compileSharded(
                ClassCompiler.forTarget(definer.compilationTarget()),
                definer.compilationTarget(),
                model,
                helpers);
        assertThat(unit.types()).hasSize(2);
        assertThat(primaryMethodNames(unit))
                .contains("helper$expression$0")
                .doesNotContain("helper$expression$1", "helper$expression$96");

        Class<?> generated = definer.defineUnit(unit).primaryClass();
        assertThat(generated.getMethod("evaluate").invoke(null)).isSameAs(generated);
    }

    private static List<String> primaryMethodNames(CompiledUnit unit)
    {
        return unit.report().classes().stream()
                .filter(info -> info.type().equals(unit.primaryType()))
                .findFirst()
                .orElseThrow()
                .methods().stream()
                .map(CompilationReport.MethodInfo::name)
                .toList();
    }

    private static CompiledUnit compileSharded(
            ClassCompiler compiler,
            CompilationTarget target,
            ClassModel model,
            MethodDefinition[] helpers)
    {
        Set<String> generatedMethods = Set.copyOf(Arrays.stream(helpers)
                .map(MethodDefinition::name)
                .toList());
        ClassSharder.Result sharded = ClassSharder.shard(
                model,
                generatedMethods,
                new LinkageContext(target, List.of(model)),
                Set.of());
        return compiler.compileUnit(sharded.primary(), sharded.auxiliaries());
    }

    private static void appendLargeStatementRegion(MethodDefinition method, BytecodeExpression initialValue)
    {
        Variable result = method.body().declare("result", initialValue);
        for (int index = 0; index < 400; index++) {
            method.body().append(result.set(result.add(constantInt(1))));
        }
        method.body().ret(result);
    }

    private static ClassCompiler compilerWithSmallMethodLimit(CompilationTarget target)
    {
        CompilationPolicy policy = CompilationPolicy.builder()
                .hardMethodCodeLimit(500)
                .targetMethodCodeLimit(200)
                .build();
        return ClassCompiler.forTarget(target)
                .policy(policy);
    }

    private static void assertNameFreeUnit(Models models, CompiledUnit unit)
    {
        assertThat(unit.primaryType()).isEqualTo(models.primary().type());
        assertThat(unit.definitionOrder()).containsExactly(models.helper().type(), models.primary().type());
        assertThat(unit.report().warnings()).isEmpty();
        assertThat(unit.report().classes()).hasSize(2);
        assertThat(unit.report().classes())
                .allSatisfy(classInfo -> {
                    assertThat(classInfo.classfileBytes()).isPositive();
                    assertThat(classInfo.constantPoolCount()).isPositive();
                    assertThat(classInfo.methods()).isNotEmpty();
                    assertThat(classInfo.methods()).allSatisfy(method -> {
                        assertThat(method.codeBytes()).isPositive();
                        assertThat(method.maxStack()).isPositive();
                        assertThat(method.maxLocals()).isPositive();
                    });
                });

        // A generated link is a runtime-data MethodHandle, never a symbolic classfile reference.
        String primaryClassfile = new String(unit.classfile(models.primary().type()), StandardCharsets.ISO_8859_1);
        assertThat(primaryClassfile)
                .doesNotContain(models.helper().type().descriptorString())
                .doesNotContain(models.helper().type().displayName().replace('.', '/'));
    }

    private static Models models()
    {
        long id = NEXT_ID.incrementAndGet();
        ClassDesc helperType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedUnitHelper" + id);
        ClassDefinition helperDefinition = ClassDefinition.define(helperType).access(PUBLIC, FINAL);
        Parameter helperValue = arg("value", int.class);
        MethodDefinition increment = helperDefinition.method("increment", CD_int, helperValue).access(PUBLIC, STATIC);
        increment.body().ret(helperValue.add(constantInt(1)));

        ClassDesc primaryType = ClassDesc.of(TestCompiledUnit.class.getPackageName() + ".GeneratedUnitPrimary" + id);
        ClassDefinition primaryDefinition = ClassDefinition.define(primaryType).access(PUBLIC, FINAL);
        Parameter primaryValue = arg("value", int.class);
        MethodDefinition evaluate = primaryDefinition.method("evaluate", CD_int, primaryValue).access(PUBLIC, STATIC);
        evaluate.body().ret(invokeLinked(increment, primaryValue).multiply(constantInt(2)));

        return new Models(primaryDefinition.build(), helperDefinition.build());
    }

    private static boolean matches(DefinedUnit defined, String value)
            throws Throwable
    {
        return (boolean) defined.primaryLookup().orElseThrow()
                .findStatic(defined.primaryClass(), "matches", MethodType.methodType(boolean.class, String.class))
                .invoke(value);
    }

    private static CompilationPolicy testPolicy()
    {
        return CompilationPolicy.builder()
                .targetMethodCodeLimit(8_000)
                .build();
    }

    private record Models(ClassModel primary, ClassModel helper) {}

    private record LinkedSynthetic(Variable result, MethodDefinition valueHelper, MethodDefinition setupHelper)
            implements SyntheticExpression
    {
        @Override
        public ClassDesc type()
        {
            return CD_int;
        }

        @Override
        public ExpressionPlan expansion(ExpansionContext context)
        {
            return new ExpressionPlan(
                    CodeBlock.block(result.set(result.add(invokeStatic(setupHelper)))),
                    result.add(invokeStatic(valueHelper)));
        }

        @Override
        public String toString()
        {
            return "linkedSynthetic(" + result + ")";
        }
    }

    public static CallSite lookupClassCallSite(MethodHandles.Lookup lookup, String name, MethodType type)
    {
        return new ConstantCallSite(MethodHandles.constant(Class.class, lookup.lookupClass()).asType(type));
    }

    public static Object lookupClassConstant(MethodHandles.Lookup lookup, String name, Class<?> type)
    {
        return lookup.lookupClass();
    }

    public static MethodHandle handleConstant(MethodHandles.Lookup lookup, String name, Class<?> type, MethodHandle target)
    {
        return target;
    }

    public static class ProtectedBase
    {
        protected static final int PROTECTED_FIELD = 1;

        protected ProtectedBase() {}

        protected static int protectedValue()
        {
            return 41;
        }
    }

    public abstract static class UpdaterAlias<T>
            extends AtomicIntegerFieldUpdater<T> {}

    public static final class CountHolder
    {
        volatile int count;
    }

    private static final class NestmateData
    {
        @SuppressWarnings("unused") // Read by generated companion bytecode
        private final int secret;

        private NestmateData(int secret)
        {
            this.secret = secret;
        }
    }
}
