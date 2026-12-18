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

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;

@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 6, time = 1)
public class BenchmarkClassfileGeneration
{
    private static final MethodHandle LONG_IDENTITY = MethodHandles.identity(long.class);
    private static final MethodHandle LONGS_EQUAL = findStatic("longsEqual", MethodType.methodType(boolean.class, long.class, long.class));

    @Benchmark
    public ClassCompiler createCompiler(CompilerData data)
    {
        data.compilerSink = ClassCompiler.forTarget(data.target);
        return data.compilerSink;
    }

    @Benchmark
    public CompiledClass compileClass(BenchmarkData data)
    {
        return ClassCompiler.forTarget(data.target).compileClass(data.model);
    }

    @Benchmark
    public CompiledClass buildAndCompileClass(BenchmarkData data)
    {
        return ClassCompiler.forTarget(data.target).compileClass(data.shape.buildModel());
    }

    @Benchmark
    public CompiledClass compileClassReusingCompiler(BenchmarkData data)
    {
        return data.compiler.compileClass(data.model);
    }

    @Benchmark
    public CompiledUnit compileUnit(BenchmarkData data)
    {
        return ClassCompiler.forTarget(data.target).compileUnit(data.model);
    }

    @Benchmark
    public CompiledUnit compileUnitReusingCompiler(BenchmarkData data)
    {
        return data.compiler.compileUnit(data.model);
    }

    @Benchmark
    public void validateStructuredDepth(BenchmarkData data)
    {
        for (MethodDefinition.Model method : data.model.methods()) {
            StructuredDepth.validate(method.body());
        }
    }

    @Benchmark
    public void validateModel(BenchmarkData data)
    {
        ModelValidator.validate(data.model);
    }

    @Benchmark
    public StatementPlanner.Result planStatements(BenchmarkData data)
    {
        return StatementPlanner.plan(data.model, CompilationPolicy.defaults(), Set.of(), data.target.hiddenClass());
    }

    @Benchmark
    public MethodHandles.Lookup defineCompiledClass(BenchmarkData data)
    {
        return data.definer.defineCompiledClass(data.compiledClass);
    }

    @Benchmark
    public MethodHandles.Lookup defineRawClassfile(BenchmarkData data)
            throws IllegalAccessException
    {
        return data.lookup.defineHiddenClass(data.classfile, false);
    }

    @Benchmark
    public MethodHandles.Lookup compileAndDefineClass(BenchmarkData data)
    {
        CompiledClass compiledClass = ClassCompiler.forTarget(data.target).compileClass(data.model);
        return data.definer.defineCompiledClass(compiledClass);
    }

    @State(Scope.Thread)
    public static class CompilerData
    {
        private CompilationTarget target;
        @SuppressWarnings("FieldCanBeLocal") // Volatile publication prevents escape analysis from eliminating compiler creation.
        private volatile ClassCompiler compilerSink;

        @Setup(Level.Trial)
        public void setup()
        {
            target = HiddenClassDefiner.builder(MethodHandles.lookup()).build().compilationTarget();
        }
    }

    @State(Scope.Thread)
    public static class BenchmarkData
    {
        @Param({
                "STATE_1",
                "STATE_5",
                "STATE_64",
                "STATE_512",
                "WIDE_NESTED_50",
                "WIDE_SCOPE_512",
                "DEEP_EXPRESSION_512",
                "TAIL_SPLIT_250",
                "TAIL_SPLIT_500",
                "TAIL_SPLIT_1000",
        })
        private Shape shape;

        private MethodHandles.Lookup lookup;
        private CompilationTarget target;
        private HiddenClassDefiner definer;
        private ClassCompiler compiler;
        private ClassModel model;
        private CompiledClass compiledClass;
        private byte[] classfile;

        @Setup(Level.Trial)
        public void setup()
        {
            lookup = MethodHandles.lookup();
            definer = HiddenClassDefiner.builder(lookup).build();
            target = definer.compilationTarget();
            compiler = ClassCompiler.forTarget(target);
            model = shape.buildModel();
            compiledClass = compiler.compileClass(model);
            classfile = compiledClass.classfile();
        }
    }

    public enum Shape
    {
        STATE_1(1),
        STATE_5(5),
        STATE_64(64),
        STATE_512(512),
        WIDE_NESTED_50(50),
        WIDE_SCOPE_512(512),
        DEEP_EXPRESSION_512(512),
        TAIL_SPLIT_250(250),
        TAIL_SPLIT_500(500),
        TAIL_SPLIT_1000(1_000);

        private final int size;

        Shape(int size)
        {
            this.size = size;
        }

        private ClassModel buildModel()
        {
            return switch (this) {
                case STATE_1, STATE_5, STATE_64, STATE_512 -> stateModel(size);
                case WIDE_NESTED_50 -> wideNestedModel(size);
                case WIDE_SCOPE_512 -> wideScopeModel(size);
                case DEEP_EXPRESSION_512 -> deepExpressionModel(size);
                case TAIL_SPLIT_250, TAIL_SPLIT_500, TAIL_SPLIT_1000 -> tailSplitModel(size);
            };
        }
    }

    private static ClassModel stateModel(int fieldCount)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(BenchmarkClassfileGeneration.class.getPackageName() + ".GeneratedBenchmarkState"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);

        List<FieldDefinition> fields = new ArrayList<>(fieldCount);
        for (int fieldIndex = 0; fieldIndex < fieldCount; fieldIndex++) {
            FieldDefinition field = definition.field("field" + fieldIndex, long.class)
                    .access(PRIVATE)
                    .build();
            fields.add(field);

            MethodDefinition getter = definition.method("getField" + fieldIndex, long.class).access(PUBLIC);
            getter.body().append(getter.thisVariable().getField(field).ret());

            Parameter value = Parameter.arg("value", long.class);
            MethodDefinition setter = definition.method("setField" + fieldIndex, void.class, value).access(PUBLIC);
            setter.body()
                    .append(setter.thisVariable().setField(field, value))
                    .ret();
        }

        MethodDefinition clear = definition.method("clear", void.class).access(PUBLIC);
        for (FieldDefinition field : fields) {
            clear.body().append(clear.thisVariable().setField(field, constantLong(0)));
        }
        clear.body().ret();

        MethodDefinition estimatedSize = definition.method("estimatedSize", long.class).access(PUBLIC);
        Variable size = estimatedSize.body().declare("size", constantLong(0));
        for (FieldDefinition field : fields) {
            estimatedSize.body().append(size.set(size.add(estimatedSize.thisVariable().getField(field))));
        }
        estimatedSize.body().append(size.ret());

        return definition.build();
    }

    private static ClassModel wideNestedModel(int fieldCount)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(BenchmarkClassfileGeneration.class.getPackageName() + ".GeneratedBenchmarkWideNested"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);

        Parameter left = Parameter.arg("left", long[].class);
        Parameter right = Parameter.arg("right", long[].class);
        MethodDefinition method = definition.method("valueIdentical", boolean.class, left, right).access(PUBLIC, STATIC);
        for (int fieldIndex = 0; fieldIndex < fieldCount; fieldIndex++) {
            CodeBlock.Builder field = CodeBlock.blockBuilder();
            Variable leftValue = field.declare("left" + fieldIndex, boundMethodHandle(LONG_IDENTITY).invoke(left.getElement(constantInt(fieldIndex))));
            Variable rightValue = field.declare("right" + fieldIndex, boundMethodHandle(LONG_IDENTITY).invoke(right.getElement(constantInt(fieldIndex))));
            field.append(IfStatement.builder()
                    .condition(boundMethodHandle(LONGS_EQUAL).invoke(leftValue, rightValue).not())
                    .then(constantBoolean(false).ret())
                    .build());
            method.body().append(field.build());
        }
        method.body().ret(constantBoolean(true));
        return definition.build();
    }

    static ClassModel wideScopeModel(int localCount)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(BenchmarkClassfileGeneration.class.getPackageName() + ".GeneratedBenchmarkWideScope"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);

        Parameter values = Parameter.arg("values", long[].class);
        MethodDefinition method = definition.method("sumNonZero", long.class, values).access(PUBLIC, STATIC);
        Variable sum = method.body().declare("sum", constantLong(0));
        for (int index = 0; index < localCount; index++) {
            Variable value = method.body().declare("value" + index, values.getElement(index));
            method.body().append(IfStatement.builder()
                    .condition(value.notEqual(constantLong(0)))
                    .then(sum.set(sum.add(value)))
                    .build());
        }
        method.body().append(sum.ret());
        return definition.build();
    }

    private static ClassModel deepExpressionModel(int expressionDepth)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(BenchmarkClassfileGeneration.class.getPackageName() + ".GeneratedBenchmarkDeepExpression"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);

        BytecodeExpression expression = constantLong(0);
        for (int index = 0; index < expressionDepth; index++) {
            expression = expression.add(constantLong(1));
        }
        definition.method("value", long.class).access(PUBLIC, STATIC).body().ret(expression);
        return definition.build();
    }

    static ClassModel tailSplitModel(int statementCount)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(BenchmarkClassfileGeneration.class.getPackageName() + ".GeneratedBenchmarkTailSplit"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PUBLIC);

        Parameter values = Parameter.arg("values", long[].class);
        Parameter flags = Parameter.arg("flags", int[].class);
        Parameter threshold = Parameter.arg("threshold", long.class);
        MethodDefinition method = definition.method("evaluate", long.class, values, flags, threshold).access(PUBLIC, STATIC);
        Variable total = method.body().declare("total", constantLong(0));
        for (int index = 0; index < statementCount; index++) {
            int slot = index & 7;
            BytecodeExpression value = values.getElement(constantInt(slot));
            BytecodeExpression flag = flags.getElement(constantInt(slot));
            BytecodeExpression condition = flag.equal(constantInt(index & 3))
                    .and(value.greaterThan(threshold))
                    .and(total.lessThan(threshold.add(constantLong(index + 100L))));
            CodeBlock.Builder thenBlock = CodeBlock.blockBuilder();
            Variable delta = thenBlock.declare("delta", value.add(constantLong(index)).multiply(constantLong(3)));
            thenBlock.append(total.set(total.add(delta)));
            if ((index + 1) % 150 == 0) {
                thenBlock.append(IfStatement.builder()
                        .condition(total.greaterThan(threshold.multiply(constantLong(10))))
                        .then(CodeBlock.block(total.ret()))
                        .build());
            }
            method.body().append(IfStatement.builder()
                    .condition(condition)
                    .then(thenBlock.build())
                    .build());
        }
        method.body().ret(total);
        return definition.build();
    }

    @SuppressWarnings("UnusedMethod") // Resolved reflectively by LONGS_EQUAL.
    private static boolean longsEqual(long left, long right)
    {
        return left == right;
    }

    private static MethodHandle findStatic(String name, MethodType type)
    {
        try {
            return MethodHandles.lookup().findStatic(BenchmarkClassfileGeneration.class, name, type);
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static void main(String[] args)
            throws Exception
    {
        BenchmarkSupport.run(BenchmarkClassfileGeneration.class, args);
    }
}
