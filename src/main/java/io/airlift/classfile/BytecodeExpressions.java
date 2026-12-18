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

import java.io.Serializable;
import java.lang.constant.ClassDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static io.airlift.classfile.DescriptorUtils.boxedType;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.DescriptorUtils.isIntLike;
import static io.airlift.classfile.DescriptorUtils.isIntegral;
import static io.airlift.classfile.DescriptorUtils.isNarrowInteger;
import static io.airlift.classfile.DescriptorUtils.isNumeric;
import static io.airlift.classfile.DescriptorUtils.isReference;
import static io.airlift.classfile.DescriptorUtils.methodType;
import static io.airlift.classfile.DescriptorUtils.quote;
import static io.airlift.classfile.Identity.different;
import static java.lang.constant.ConstantDescs.CD_Class;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_byte;
import static java.lang.constant.ConstantDescs.CD_char;
import static java.lang.constant.ConstantDescs.CD_double;
import static java.lang.constant.ConstantDescs.CD_float;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_short;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.util.Objects.requireNonNull;

/// Static factories for expressions that do not naturally begin with an existing value.
///
/// This includes constants, static invocations, allocation, runtime bindings, and conditional
/// expressions. Operations on an existing value are normally written with the fluent methods on
/// [BytecodeExpression].
public final class BytecodeExpressions
{
    // These expressions are immutable and carry no local, loader or runtime binding.
    private static final BytecodeExpression TRUE = core(new ExpressionNode.Constant(CD_boolean, true, "true"));
    private static final BytecodeExpression FALSE = core(new ExpressionNode.Constant(CD_boolean, false, "false"));
    private static final BytecodeExpression INT_ZERO = core(new ExpressionNode.Constant(CD_int, 0, "0"));
    private static final BytecodeExpression INT_ONE = core(new ExpressionNode.Constant(CD_int, 1, "1"));
    private static final BytecodeExpression LONG_ZERO = core(new ExpressionNode.Constant(CD_long, 0L, "0L"));
    private static final BytecodeExpression LONG_ONE = core(new ExpressionNode.Constant(CD_long, 1L, "1L"));

    private BytecodeExpressions() {}

    public static BytecodeExpression constantTrue()
    {
        return TRUE;
    }

    public static BytecodeExpression constantFalse()
    {
        return FALSE;
    }

    public static BytecodeExpression constantBoolean(boolean value)
    {
        return value ? TRUE : FALSE;
    }

    public static BytecodeExpression constantInt(int value)
    {
        return switch (value) {
            case 0 -> INT_ZERO;
            case 1 -> INT_ONE;
            default -> core(new ExpressionNode.Constant(CD_int, value, Integer.toString(value)));
        };
    }

    public static BytecodeExpression constantLong(long value)
    {
        if (value == 0) {
            return LONG_ZERO;
        }
        if (value == 1) {
            return LONG_ONE;
        }
        return core(new ExpressionNode.Constant(CD_long, value, value + "L"));
    }

    public static BytecodeExpression constantFloat(float value)
    {
        return core(new ExpressionNode.Constant(CD_float, value, Float.isNaN(value) ? "NaNf" : value + "f"));
    }

    public static BytecodeExpression constantDouble(double value)
    {
        return core(new ExpressionNode.Constant(CD_double, value, Double.isNaN(value) ? "NaN" : Double.toString(value)));
    }

    public static BytecodeExpression constantNumber(Number value)
    {
        return switch (requireNonNull(value, "value is null")) {
            case Byte byteValue -> constantInt(byteValue.intValue());
            case Short shortValue -> constantInt(shortValue.intValue());
            case Integer integer -> constantInt(integer);
            case Long longValue -> constantLong(longValue);
            case Float floatValue -> constantFloat(floatValue);
            case Double doubleValue -> constantDouble(doubleValue);
            default -> throw new IllegalArgumentException("Unsupported numeric constant: " + value.getClass().getName());
        };
    }

    public static BytecodeExpression constantString(String value)
    {
        return core(new ExpressionNode.Constant(CD_String, requireNonNull(value, "value is null"), quote(value)));
    }

    public static BytecodeExpression constantClass(Class<?> value)
    {
        return constantClass(classDesc(value));
    }

    public static BytecodeExpression constantClass(ClassDesc value)
    {
        requireNonNull(value, "value is null");
        return core(new ExpressionNode.Constant(CD_Class, value, value.displayName() + ".class"));
    }

    public static BytecodeExpression constantNull(Class<?> type)
    {
        return constantNull(classDesc(type));
    }

    public static BytecodeExpression constantNull(ClassDesc type)
    {
        requireReference(type, "null type");
        return core(new ExpressionNode.Constant(type, null, "null"));
    }

    public static BytecodeExpression defaultValue(Class<?> type)
    {
        return defaultValue(classDesc(type));
    }

    public static BytecodeExpression defaultValue(ClassDesc type)
    {
        requireNonNull(type, "type is null");
        if (type.equals(CD_void)) {
            throw new IllegalArgumentException("void does not have a default value");
        }
        if (!type.isPrimitive()) {
            return constantNull(type);
        }
        if (type.equals(CD_long)) {
            return constantLong(0);
        }
        if (type.equals(CD_float)) {
            return constantFloat(0);
        }
        if (type.equals(CD_double)) {
            return constantDouble(0);
        }
        if (type.equals(CD_boolean)) {
            return constantFalse();
        }
        if (type.equals(CD_int)) {
            return constantInt(0);
        }
        return core(new ExpressionNode.Constant(type, 0, "0"));
    }

    public static BytecodeExpression constantDynamic(DynamicConstantDesc<?> constant)
    {
        requireNonNull(constant, "constant is null");
        return core(new ExpressionNode.DynamicConstant(constant.constantType(), constant));
    }

    /// Binds an object by identity through the runtime-data mechanism instead of encoding it in the
    /// constant pool. The declared type must be visible from the compilation target.
    public static BytecodeExpression boundConstant(Object value, Class<?> type)
    {
        requireNonNull(type, "type is null");
        ClassDesc descriptor = classDesc(type);
        requireReference(descriptor, "type");
        return boundConstant(type.cast(requireNonNull(value, "value is null")), descriptor);
    }

    /// Binds an object by identity using a symbolic declared type that need not yet be loaded.
    public static BytecodeExpression boundConstant(Object value, ClassDesc type)
    {
        requireReference(type, "type");
        return core(new ExpressionNode.BoundConstant(type, requireNonNull(value, "value is null")));
    }

    /// Binds a method handle and adapts inaccessible signature types for the eventual compilation
    /// target.
    public static BoundMethodHandle boundMethodHandle(MethodHandle handle)
    {
        return new BoundMethodHandle(handle);
    }

    /// Reads a value that is supplied after compilation with [CompiledUnit#bind(java.util.Map)].
    /// The placeholder's type must be visible from the compilation target. The class must be
    /// compiled with [ClassCompiler#compileUnit(ClassModel)]; the other compile methods reject a
    /// placeholder.
    public static BytecodeExpression placeholder(Placeholder<?> placeholder)
    {
        requireNonNull(placeholder, "placeholder is null");
        return core(new ExpressionNode.PlaceholderConstant(classDesc(placeholder.type()), placeholder));
    }

    /// Invokes a method handle that is supplied after compilation with
    /// [CompiledUnit#bind(java.util.Map)]. The placeholder must come from
    /// [Placeholder#ofMethodHandle(String,java.lang.invoke.MethodType)]. Inaccessible signature
    /// types are adapted the way [BytecodeExpressions#boundMethodHandle(MethodHandle)] adapts
    /// them. The class must be compiled with [ClassCompiler#compileUnit(ClassModel)]; the other
    /// compile methods reject a placeholder.
    public static BoundMethodHandle placeholderHandle(Placeholder<MethodHandle> placeholder)
    {
        return new BoundMethodHandle(placeholder);
    }

    static BytecodeExpression invokeLinked(MethodDefinition method, BytecodeExpression... arguments)
    {
        requireNonNull(method, "method is null");
        if (!method.isStatic()) {
            throw new IllegalArgumentException("Linked method must be static: " + method);
        }
        List<BytecodeExpression> argumentList = List.of(requireNonNull(arguments, "arguments is null"));
        List<ClassDesc> parameterTypes = method.methodType().parameterList();
        if (argumentList.size() != parameterTypes.size()) {
            throw new IllegalArgumentException("Expected %s arguments but got %s for %s".formatted(parameterTypes.size(), argumentList.size(), method));
        }
        for (int index = 0; index < argumentList.size(); index++) {
            if (!argumentList.get(index).type().equals(parameterTypes.get(index))) {
                throw new IllegalArgumentException("Argument %s has type %s but %s requires %s"
                        .formatted(index, argumentList.get(index).type().displayName(), method, parameterTypes.get(index).displayName()));
            }
        }
        CompiledUnit.LinkedMethod link = new CompiledUnit.LinkedMethod(method.declaringType(), method.name(), method.methodType());
        return core(new ExpressionNode.LinkedMethodInvocation(method.returnType(), link, argumentList));
    }

    /// Reads the caller-supplied class-data value associated with the generated class.
    public static BytecodeExpression classData(Class<?> type)
    {
        return classData(classDesc(type));
    }

    /// Reads class data with a symbolic declared type that need not yet be loaded.
    public static BytecodeExpression classData(ClassDesc type)
    {
        requireReference(type, "type");
        DynamicConstantDesc<?> constant = DynamicConstantDesc.ofNamed(
                BootstrapDescriptors.classDataConstant(),
                "classData",
                type);
        return constantDynamic(constant);
    }

    static BytecodeExpression add(BytecodeExpression left, BytecodeExpression right)
    {
        return arithmetic("+", left, right);
    }

    static BytecodeExpression subtract(BytecodeExpression left, BytecodeExpression right)
    {
        return arithmetic("-", left, right);
    }

    static BytecodeExpression multiply(BytecodeExpression left, BytecodeExpression right)
    {
        return arithmetic("*", left, right);
    }

    static BytecodeExpression divide(BytecodeExpression left, BytecodeExpression right)
    {
        return arithmetic("/", left, right);
    }

    static BytecodeExpression remainder(BytecodeExpression left, BytecodeExpression right)
    {
        return arithmetic("%", left, right);
    }

    static BytecodeExpression bitwiseAnd(BytecodeExpression left, BytecodeExpression right)
    {
        return integral("&", left, right);
    }

    static BytecodeExpression bitwiseOr(BytecodeExpression left, BytecodeExpression right)
    {
        return integral("|", left, right);
    }

    static BytecodeExpression bitwiseXor(BytecodeExpression left, BytecodeExpression right)
    {
        return integral("^", left, right);
    }

    static BytecodeExpression shiftLeft(BytecodeExpression left, BytecodeExpression right)
    {
        return shift("<<", left, right);
    }

    static BytecodeExpression shiftRight(BytecodeExpression left, BytecodeExpression right)
    {
        return shift(">>", left, right);
    }

    static BytecodeExpression shiftRightUnsigned(BytecodeExpression left, BytecodeExpression right)
    {
        return shift(">>>", left, right);
    }

    static BytecodeExpression negate(BytecodeExpression value)
    {
        requireNumeric(value, "value");
        return core(new ExpressionNode.Unary(numericPromotion(value.type()), "-", value));
    }

    static BytecodeExpression lessThan(BytecodeExpression left, BytecodeExpression right)
    {
        return orderedCompare("<", left, right);
    }

    static BytecodeExpression lessThanOrEqual(BytecodeExpression left, BytecodeExpression right)
    {
        return orderedCompare("<=", left, right);
    }

    static BytecodeExpression greaterThan(BytecodeExpression left, BytecodeExpression right)
    {
        return orderedCompare(">", left, right);
    }

    static BytecodeExpression greaterThanOrEqual(BytecodeExpression left, BytecodeExpression right)
    {
        return orderedCompare(">=", left, right);
    }

    static BytecodeExpression equal(BytecodeExpression left, BytecodeExpression right)
    {
        return equality("==", left, right);
    }

    static BytecodeExpression notEqual(BytecodeExpression left, BytecodeExpression right)
    {
        return equality("!=", left, right);
    }

    static BytecodeExpression logicalAnd(BytecodeExpression left, BytecodeExpression right)
    {
        requireBoolean(left, "left");
        requireBoolean(right, "right");
        return core(new ExpressionNode.Binary(CD_boolean, "&&", left, right));
    }

    static BytecodeExpression logicalOr(BytecodeExpression left, BytecodeExpression right)
    {
        requireBoolean(left, "left");
        requireBoolean(right, "right");
        return core(new ExpressionNode.Binary(CD_boolean, "||", left, right));
    }

    static BytecodeExpression logicalNot(BytecodeExpression value)
    {
        requireBoolean(value, "value");
        return core(new ExpressionNode.Unary(CD_boolean, "!", value));
    }

    static BytecodeExpression isNull(BytecodeExpression value)
    {
        requireReference(value.type(), "value");
        return equal(value, constantNull(value.type()));
    }

    static BytecodeExpression isNotNull(BytecodeExpression value)
    {
        requireReference(value.type(), "value");
        return notEqual(value, constantNull(value.type()));
    }

    public static BytecodeExpression inlineIf(BytecodeExpression condition, BytecodeExpression ifTrue, BytecodeExpression ifFalse)
    {
        requireBoolean(condition, "condition");
        requireSameType(ifTrue, ifFalse, "conditional branches");
        return core(new ExpressionNode.InlineIf(ifTrue.type(), condition, ifTrue, ifFalse));
    }

    static BytecodeExpression cast(BytecodeExpression value, Class<?> type)
    {
        return cast(value, classDesc(type));
    }

    static BytecodeExpression cast(BytecodeExpression value, ClassDesc type)
    {
        requireNonNull(value, "value is null");
        requireNonNull(type, "type is null");
        if (type.equals(CD_void) || value.type().equals(CD_void)) {
            throw new IllegalArgumentException("void cannot be cast");
        }
        validateCast(value.type(), type);
        return core(new ExpressionNode.Cast(type, value));
    }

    static BytecodeExpression instanceOf(BytecodeExpression value, Class<?> testType)
    {
        return instanceOf(value, classDesc(testType));
    }

    static BytecodeExpression instanceOf(BytecodeExpression value, ClassDesc testType)
    {
        requireReference(requireNonNull(value, "value is null").type(), "value");
        requireReference(testType, "testType");
        return core(new ExpressionNode.InstanceOf(value, testType));
    }

    public static BytecodeExpression invokeStatic(Method method, BytecodeExpression... arguments)
    {
        requireNonNull(method, "method is null");
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new IllegalArgumentException("method is not static: " + method);
        }
        return invokeStatic(classDesc(method.getDeclaringClass()), method.getName(), methodType(method), arguments);
    }

    public static BytecodeExpression invokeStatic(MethodDefinition method, BytecodeExpression... arguments)
    {
        requireNonNull(method, "method is null");
        if (!method.isStatic()) {
            throw new IllegalArgumentException("method is not static: " + method);
        }
        return invokeStatic(method.declaringType(), method.name(), method.methodType(), arguments);
    }

    public static BytecodeExpression invokeStatic(Class<?> owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invokeStatic(classDesc(owner), name, methodType, arguments);
    }

    public static BytecodeExpression invokeStatic(Class<?> owner, String name, Class<?> returnType, BytecodeExpression... arguments)
    {
        return invokeStatic(
                classDesc(owner),
                name,
                MethodTypeDesc.of(classDesc(returnType), Arrays.stream(arguments).map(BytecodeExpression::type).toList()),
                arguments);
    }

    public static BytecodeExpression invokeStatic(ClassDesc owner, String name, ClassDesc returnType, BytecodeExpression... arguments)
    {
        return invokeStatic(owner, name, MethodTypeDesc.of(returnType, Arrays.stream(arguments).map(BytecodeExpression::type).toList()), arguments);
    }

    public static BytecodeExpression invokeStatic(ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invoke(ExpressionNode.InvocationKind.STATIC, null, owner, name, methodType, arguments);
    }

    static BytecodeExpression invokeVirtual(BytecodeExpression target, ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invoke(ExpressionNode.InvocationKind.VIRTUAL, target, owner, name, methodType, arguments);
    }

    static BytecodeExpression invokeVirtualOrInterface(BytecodeExpression target, ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invoke(ExpressionNode.InvocationKind.VIRTUAL_OR_INTERFACE, target, owner, name, methodType, arguments);
    }

    static BytecodeExpression invokeInterface(BytecodeExpression target, ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invoke(ExpressionNode.InvocationKind.INTERFACE, target, owner, name, methodType, arguments);
    }

    static BytecodeExpression invokeSpecial(BytecodeExpression target, ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        return invoke(ExpressionNode.InvocationKind.SPECIAL, target, owner, name, methodType, arguments);
    }

    public static BytecodeExpression invokeDynamic(DynamicCallSiteDesc callSite, BytecodeExpression... arguments)
    {
        requireNonNull(callSite, "callSite is null");
        List<BytecodeExpression> argumentList = copy(arguments);
        validateArguments(callSite.invocationType(), argumentList);
        return core(new ExpressionNode.InvokeDynamic(callSite.invocationType().returnType(), callSite, argumentList));
    }

    public static BytecodeExpression newInstance(Constructor<?> constructor, BytecodeExpression... arguments)
    {
        requireNonNull(constructor, "constructor is null");
        return newInstance(classDesc(constructor.getDeclaringClass()), methodType(constructor), arguments);
    }

    /// Invokes a public constructor of `type` selected from the argument expression types.
    ///
    /// An exact descriptor match wins. Otherwise, candidate constructors are checked against the
    /// argument types (resolving reference arguments through `type`'s class loader, then the
    /// parameter type's class loader if different, and finally this library's loader for boot and
    /// platform JDK owners). Constructors that apply without primitive narrowing are considered
    /// before those that require narrowing; within each phase, if any candidate's compatibility
    /// cannot be determined because an argument type cannot be loaded, or if no single compatible
    /// constructor is more specific than all others (by parameter assignability, without boxing or
    /// varargs), this method throws [IllegalArgumentException]. Use
    /// [#newInstance(Constructor,BytecodeExpression...)] or
    /// [#newInstance(ClassDesc,MethodTypeDesc,BytecodeExpression...)] to select a constructor
    /// explicitly.
    public static BytecodeExpression newInstance(Class<?> type, BytecodeExpression... arguments)
    {
        requireNonNull(type, "type is null");
        List<Constructor<?>> exactMatches = new ArrayList<>();
        List<Constructor<?>> compatibleMatches = new ArrayList<>();
        List<Constructor<?>> narrowingMatches = new ArrayList<>();
        boolean hasUnknown = false;
        boolean hasNarrowingUnknown = false;
        for (Constructor<?> constructor : type.getConstructors()) {
            if (constructor.getParameterCount() != arguments.length) {
                continue;
            }
            switch (matchParameters(type, constructor.getParameterTypes(), arguments)) {
                case EXACT -> exactMatches.add(constructor);
                case COMPATIBLE -> compatibleMatches.add(constructor);
                case NARROWING -> narrowingMatches.add(constructor);
                case UNKNOWN -> hasUnknown = true;
                case UNKNOWN_NARROWING -> hasNarrowingUnknown = true;
                case INCOMPATIBLE -> {}
            }
        }
        if (exactMatches.size() == 1) {
            return newInstance(exactMatches.getFirst(), arguments);
        }
        if (exactMatches.size() > 1) {
            throw new IllegalArgumentException("Constructor is ambiguous for " + type.getName() + "; provide an exact MethodTypeDesc");
        }
        if (hasUnknown) {
            throw new IllegalArgumentException("Cannot determine compatible public constructor for " + type.getName() + "; provide an exact MethodTypeDesc");
        }
        if (!compatibleMatches.isEmpty()) {
            Constructor<?> selected = selectMostSpecific(compatibleMatches)
                    .orElseThrow(() -> new IllegalArgumentException("Constructor is ambiguous for " + type.getName() + "; provide an exact MethodTypeDesc"));
            return newInstance(selected, arguments);
        }
        if (hasNarrowingUnknown) {
            throw new IllegalArgumentException("Cannot determine compatible public constructor for " + type.getName() + "; provide an exact MethodTypeDesc");
        }
        if (narrowingMatches.isEmpty()) {
            throw new IllegalArgumentException("No compatible public constructor found for " + type.getName() + "; provide an exact MethodTypeDesc");
        }
        Constructor<?> selected = selectMostSpecific(narrowingMatches)
                .orElseThrow(() -> new IllegalArgumentException("Constructor is ambiguous for " + type.getName() + "; provide an exact MethodTypeDesc"));
        return newInstance(selected, arguments);
    }

    public static BytecodeExpression newInstance(ClassDesc type, MethodTypeDesc constructorType, BytecodeExpression... arguments)
    {
        requireReference(type, "type");
        requireNonNull(constructorType, "constructorType is null");
        if (!constructorType.returnType().equals(CD_void)) {
            throw new IllegalArgumentException("constructor descriptor must return void: " + constructorType);
        }
        List<BytecodeExpression> argumentList = copy(arguments);
        validateArguments(constructorType, argumentList);
        return core(new ExpressionNode.NewInstance(type, constructorType, argumentList));
    }

    public static BytecodeExpression newArray(Class<?> arrayType, BytecodeExpression length)
    {
        return newArray(classDesc(arrayType), length);
    }

    public static BytecodeExpression newArray(Class<?> arrayType, int length)
    {
        return newArray(classDesc(arrayType), length);
    }

    public static BytecodeExpression newArray(ClassDesc arrayType, int length)
    {
        if (length < 0) {
            throw new IllegalArgumentException("length is negative: " + length);
        }
        return newArray(arrayType, constantInt(length));
    }

    public static BytecodeExpression newArray(ClassDesc arrayType, BytecodeExpression length)
    {
        requireArray(arrayType);
        requireIntLike(requireNonNull(length, "length is null"), "length");
        return core(new ExpressionNode.NewArray(arrayType, length, List.of()));
    }

    public static BytecodeExpression newArray(Class<?> arrayType, List<? extends BytecodeExpression> elements)
    {
        return newArray(classDesc(arrayType), elements);
    }

    public static BytecodeExpression newArray(ClassDesc arrayType, List<? extends BytecodeExpression> elements)
    {
        requireArray(arrayType);
        List<BytecodeExpression> copied = List.copyOf(requireNonNull(elements, "elements is null"));
        copied.forEach(element -> requireAssignable(arrayType.componentType(), element.type(), "array element"));
        return core(new ExpressionNode.NewArray(arrayType, null, copied));
    }

    static BytecodeExpression length(BytecodeExpression array)
    {
        requireArray(requireNonNull(array, "array is null").type());
        return core(new ExpressionNode.ArrayLength(array));
    }

    static BytecodeExpression getElement(BytecodeExpression array, BytecodeExpression index)
    {
        requireArray(requireNonNull(array, "array is null").type());
        requireIntLike(requireNonNull(index, "index is null"), "index");
        return core(new ExpressionNode.ArrayGet(array.type().componentType(), array, index));
    }

    static BytecodeExpression setElement(BytecodeExpression array, BytecodeExpression index, BytecodeExpression value)
    {
        requireArray(requireNonNull(array, "array is null").type());
        requireIntLike(requireNonNull(index, "index is null"), "index");
        requireAssignable(array.type().componentType(), requireNonNull(value, "value is null").type(), "array element");
        return core(new ExpressionNode.ArraySet(CD_void, array, index, value));
    }

    public static BytecodeExpression getStatic(Field field)
    {
        requireNonNull(field, "field is null");
        if (!Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("field is not static: " + field);
        }
        return getStatic(classDesc(field.getDeclaringClass()), field.getName(), classDesc(field.getType()));
    }

    public static BytecodeExpression getStatic(Class<?> owner, String name)
    {
        return getStatic(publicField(owner, name));
    }

    public static BytecodeExpression getStatic(FieldDefinition field)
    {
        requireNonNull(field, "field is null");
        if (!field.isStatic()) {
            throw new IllegalArgumentException("field is not static: " + field);
        }
        return getStatic(field.declaringType(), field.name(), field.type());
    }

    public static BytecodeExpression getStatic(ClassDesc owner, String name, ClassDesc type)
    {
        DescriptorUtils.requireFieldType(type, "type");
        return core(new ExpressionNode.FieldGet(type, null, requireNonNull(owner, "owner is null"), requireName(name), true));
    }

    static BytecodeExpression getField(BytecodeExpression target, Field field)
    {
        requireNonNull(field, "field is null");
        if (Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("field is static: " + field);
        }
        return getField(target, classDesc(field.getDeclaringClass()), field.getName(), classDesc(field.getType()));
    }

    static BytecodeExpression getField(BytecodeExpression target, FieldDefinition field)
    {
        requireNonNull(field, "field is null");
        if (field.isStatic()) {
            throw new IllegalArgumentException("field is static: " + field);
        }
        return getField(target, field.declaringType(), field.name(), field.type());
    }

    static BytecodeExpression getField(BytecodeExpression target, ClassDesc owner, String name, ClassDesc type)
    {
        requireReference(requireNonNull(target, "target is null").type(), "target");
        DescriptorUtils.requireFieldType(type, "type");
        return core(new ExpressionNode.FieldGet(type, target, requireNonNull(owner, "owner is null"), requireName(name), false));
    }

    public static BytecodeExpression setStatic(FieldDefinition field, BytecodeExpression value)
    {
        requireNonNull(field, "field is null");
        if (!field.isStatic()) {
            throw new IllegalArgumentException("field is not static: " + field);
        }
        return setStatic(field.declaringType(), field.name(), field.type(), value);
    }

    public static BytecodeExpression setStatic(Field field, BytecodeExpression value)
    {
        requireNonNull(field, "field is null");
        if (!Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("field is not static: " + field);
        }
        return setStatic(classDesc(field.getDeclaringClass()), field.getName(), classDesc(field.getType()), value);
    }

    public static BytecodeExpression setStatic(Class<?> owner, String name, BytecodeExpression value)
    {
        return setStatic(publicField(owner, name), value);
    }

    public static BytecodeExpression setStatic(ClassDesc owner, String name, ClassDesc type, BytecodeExpression value)
    {
        requireAssignable(type, requireNonNull(value, "value is null").type(), "field value");
        return core(new ExpressionNode.FieldSet(CD_void, null, owner, requireName(name), type, value, true));
    }

    static BytecodeExpression setField(BytecodeExpression target, Field field, BytecodeExpression value)
    {
        requireNonNull(field, "field is null");
        if (Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("field is static: " + field);
        }
        return setField(target, classDesc(field.getDeclaringClass()), field.getName(), classDesc(field.getType()), value);
    }

    static BytecodeExpression setField(BytecodeExpression target, FieldDefinition field, BytecodeExpression value)
    {
        requireNonNull(field, "field is null");
        if (field.isStatic()) {
            throw new IllegalArgumentException("field is static: " + field);
        }
        return setField(target, field.declaringType(), field.name(), field.type(), value);
    }

    static BytecodeExpression setField(BytecodeExpression target, ClassDesc owner, String name, ClassDesc type, BytecodeExpression value)
    {
        requireReference(requireNonNull(target, "target is null").type(), "target");
        requireAssignable(type, requireNonNull(value, "value is null").type(), "field value");
        return core(new ExpressionNode.FieldSet(CD_void, target, owner, requireName(name), type, value, false));
    }

    static BytecodeExpression setVariable(Variable variable, BytecodeExpression value)
    {
        requireNonNull(variable, "variable is null");
        requireAssignable(variable.type(), requireNonNull(value, "value is null").type(), "variable value");
        return core(new ExpressionNode.SetVariable(CD_void, variable, value));
    }

    static BytecodeExpression increment(Variable variable)
    {
        requireNonNull(variable, "variable is null");
        if (isIntLike(variable.type()) && !variable.type().equals(CD_boolean)) {
            return core(new ExpressionNode.Increment(CD_void, variable));
        }
        if (variable.type().equals(CD_long)) {
            return variable.set(variable.add(constantLong(1)));
        }
        throw new UnsupportedOperationException("Variable %s of type %s does not support incrementing"
                .formatted(variable.name(), variable.type().displayName()));
    }

    static BytecodeExpression pop(BytecodeExpression value)
    {
        requireNonNull(value, "value is null");
        if (value.type().equals(CD_void)) {
            return value;
        }
        return core(new ExpressionNode.Adapter(CD_void, "", value));
    }

    static BytecodeExpression ret(BytecodeExpression value)
    {
        requireNonNull(value, "value is null");
        if (value.type().equals(CD_void)) {
            throw new IllegalArgumentException("void expression cannot be returned as a value");
        }
        return core(new ExpressionNode.Adapter(CD_void, "return", value));
    }

    static BytecodeExpression ret()
    {
        return core(new ExpressionNode.Constant(CD_void, null, "return"));
    }

    static BytecodeExpression throwObject(BytecodeExpression value)
    {
        requireReference(requireNonNull(value, "value is null").type(), "value");
        return core(new ExpressionNode.Adapter(CD_void, "throw", value));
    }

    private static BytecodeExpression invoke(ExpressionNode.InvocationKind kind, BytecodeExpression target, ClassDesc owner, String name, MethodTypeDesc methodType, BytecodeExpression... arguments)
    {
        requireNonNull(kind, "kind is null");
        requireReference(owner, "owner");
        requireName(name);
        if (name.equals("<clinit>")) {
            throw new IllegalArgumentException("class initializer cannot be invoked");
        }
        if (name.equals("<init>")) {
            throw new IllegalArgumentException("constructor invocation is only valid as a CodeBlock operation");
        }
        requireNonNull(methodType, "methodType is null");
        if (kind != ExpressionNode.InvocationKind.STATIC) {
            requireReference(requireNonNull(target, "target is null").type(), "target");
        }
        List<BytecodeExpression> argumentList = copy(arguments);
        validateArguments(methodType, argumentList);
        return core(new ExpressionNode.Invoke(methodType.returnType(), kind, target, owner, name, methodType, argumentList));
    }

    private static BytecodeExpression arithmetic(String operator, BytecodeExpression left, BytecodeExpression right)
    {
        requireNumeric(left, "left");
        requireNumeric(right, "right");
        requireSamePromotedType(left, right, "operands");
        return core(new ExpressionNode.Binary(numericPromotion(left.type()), operator, left, right));
    }

    private static BytecodeExpression integral(String operator, BytecodeExpression left, BytecodeExpression right)
    {
        requireIntegral(left, "left");
        requireIntegral(right, "right");
        requireSamePromotedType(left, right, "operands");
        return core(new ExpressionNode.Binary(numericPromotion(left.type()), operator, left, right));
    }

    private static BytecodeExpression shift(String operator, BytecodeExpression left, BytecodeExpression right)
    {
        requireIntegral(left, "left");
        requireIntLike(right, "right");
        return core(new ExpressionNode.Binary(numericPromotion(left.type()), operator, left, right));
    }

    private static ClassDesc numericPromotion(ClassDesc type)
    {
        return type.equals(CD_byte) || type.equals(CD_char) || type.equals(CD_short) ? CD_int : type;
    }

    private static void requireSamePromotedType(BytecodeExpression left, BytecodeExpression right, String name)
    {
        requireNonNull(left, "left is null");
        requireNonNull(right, "right is null");
        if (!numericPromotion(left.type()).equals(numericPromotion(right.type()))) {
            throw new IllegalArgumentException(name + " have different promoted types: " + left.type().displayName() + " and " + right.type().displayName());
        }
    }

    private static BytecodeExpression orderedCompare(String operator, BytecodeExpression left, BytecodeExpression right)
    {
        requireNumeric(left, "left");
        requireNumeric(right, "right");
        requireSameType(left, right, "operands");
        return core(new ExpressionNode.Binary(CD_boolean, operator, left, right));
    }

    private static BytecodeExpression equality(String operator, BytecodeExpression left, BytecodeExpression right)
    {
        requireNonNull(left, "left is null");
        requireNonNull(right, "right is null");
        if (left.type().isPrimitive() || right.type().isPrimitive()) {
            requireSameType(left, right, "operands");
        }
        return core(new ExpressionNode.Binary(CD_boolean, operator, left, right));
    }

    static void validateArguments(MethodTypeDesc methodType, List<BytecodeExpression> arguments)
    {
        if (methodType.parameterCount() != arguments.size()) {
            throw new IllegalArgumentException("Expected %s arguments but found %s".formatted(methodType.parameterCount(), arguments.size()));
        }
        for (int index = 0; index < arguments.size(); index++) {
            requireAssignable(methodType.parameterType(index), arguments.get(index).type(), "argument " + index);
        }
    }

    private enum ParameterMatch
    {
        EXACT,
        COMPATIBLE,
        NARROWING,
        UNKNOWN,
        INCOMPATIBLE,
    }

    private enum ConstructorMatch
    {
        EXACT,
        COMPATIBLE,
        NARROWING,
        UNKNOWN,
        UNKNOWN_NARROWING,
        INCOMPATIBLE,
    }

    private static ConstructorMatch matchParameters(Class<?> owner, Class<?>[] parameterTypes, BytecodeExpression[] arguments)
    {
        boolean exact = true;
        boolean narrowing = false;
        boolean unknown = false;
        for (int index = 0; index < parameterTypes.length; index++) {
            switch (matchParameter(owner, parameterTypes[index], arguments[index].type())) {
                case EXACT -> {}
                case COMPATIBLE -> exact = false;
                case NARROWING -> {
                    exact = false;
                    narrowing = true;
                }
                case UNKNOWN -> {
                    exact = false;
                    unknown = true;
                }
                case INCOMPATIBLE -> {
                    return ConstructorMatch.INCOMPATIBLE;
                }
            }
        }
        if (unknown) {
            return narrowing ? ConstructorMatch.UNKNOWN_NARROWING : ConstructorMatch.UNKNOWN;
        }
        if (narrowing) {
            return ConstructorMatch.NARROWING;
        }
        return exact ? ConstructorMatch.EXACT : ConstructorMatch.COMPATIBLE;
    }

    private static ParameterMatch matchParameter(Class<?> owner, Class<?> parameterType, ClassDesc argumentType)
    {
        if (classDesc(parameterType).equals(argumentType)) {
            return ParameterMatch.EXACT;
        }
        if (parameterType.isPrimitive()) {
            if (!isNarrowInteger(classDesc(parameterType)) || !isNarrowInteger(argumentType)) {
                return ParameterMatch.INCOMPATIBLE;
            }
            return isWideningNarrowInteger(parameterType, argumentType)
                    ? ParameterMatch.COMPATIBLE
                    : ParameterMatch.NARROWING;
        }
        if (argumentType.isPrimitive()) {
            return ParameterMatch.INCOMPATIBLE;
        }
        // Strip matching array dimensions so array supertype rules and finality checks apply
        // uniformly at every rank.
        Class<?> param = parameterType;
        ClassDesc arg = argumentType;
        while (param.isArray() && arg.isArray()) {
            param = param.componentType();
            arg = arg.componentType();
        }
        if (param.isPrimitive() || arg.isPrimitive() || param.isArray()) {
            return ParameterMatch.INCOMPATIBLE;
        }
        if (param == Object.class) {
            return ParameterMatch.COMPATIBLE;
        }
        if (arg.isArray()) {
            return isArraySupertype(param)
                    ? ParameterMatch.COMPATIBLE
                    : ParameterMatch.INCOMPATIBLE;
        }
        if (Modifier.isFinal(param.getModifiers())) {
            return ParameterMatch.INCOMPATIBLE;
        }
        Optional<Class<?>> resolvedArgument = resolveArgumentType(owner, param, arg);
        if (resolvedArgument.isEmpty()) {
            return ParameterMatch.UNKNOWN;
        }
        return param.isAssignableFrom(resolvedArgument.orElseThrow())
                ? ParameterMatch.COMPATIBLE
                : ParameterMatch.INCOMPATIBLE;
    }

    private static boolean isWideningNarrowInteger(Class<?> parameterType, ClassDesc argumentType)
    {
        if (parameterType == int.class) {
            return argumentType.equals(CD_byte) || argumentType.equals(CD_short) || argumentType.equals(CD_char);
        }
        if (parameterType == short.class) {
            return argumentType.equals(CD_byte);
        }
        return false;
    }

    private static boolean isArraySupertype(Class<?> parameterType)
    {
        return parameterType == Cloneable.class || parameterType == Serializable.class;
    }

    private static Optional<Constructor<?>> selectMostSpecific(List<Constructor<?>> candidates)
    {
        if (candidates.size() == 1) {
            return Optional.of(candidates.getFirst());
        }
        Constructor<?> best = null;
        for (Constructor<?> candidate : candidates) {
            if (isMoreSpecificThanAll(candidate, candidates)) {
                if (best != null) {
                    return Optional.empty();
                }
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean isMoreSpecificThanAll(Constructor<?> candidate, List<Constructor<?>> candidates)
    {
        Class<?>[] candidateTypes = candidate.getParameterTypes();
        for (Constructor<?> other : candidates) {
            if (other.equals(candidate)) {
                continue;
            }
            if (!isAtLeastAsSpecific(candidateTypes, other.getParameterTypes())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAtLeastAsSpecific(Class<?>[] candidateTypes, Class<?>[] otherTypes)
    {
        // Use Class.isAssignableFrom directly (without JLS primitive widening) so narrow integer
        // overloads like (byte) and (int) remain ambiguous for a short argument.
        for (int index = 0; index < candidateTypes.length; index++) {
            if (!otherTypes[index].isAssignableFrom(candidateTypes[index])) {
                return false;
            }
        }
        return true;
    }

    private static Optional<Class<?>> resolveArgumentType(Class<?> owner, Class<?> parameterType, ClassDesc argumentType)
    {
        // Try the constructor owner's loader first, which sees the owner's own types and its
        // parent-visible dependencies.
        ClassLoader ownerLoader = owner.getClassLoader();
        Optional<Class<?>> resolved = DescriptorUtils.resolveClass(argumentType, ownerLoader);
        if (resolved.isPresent()) {
            return resolved;
        }
        // Fall back to the parameter type's loader for filtering/plugin loaders that hide a
        // subtype from the owner; skip the bootstrap loader when a non-null owner loader missed.
        ClassLoader parameterLoader = parameterType.getClassLoader();
        if (parameterLoader != null && different(parameterLoader, ownerLoader)) {
            resolved = DescriptorUtils.resolveClass(argumentType, parameterLoader);
            if (resolved.isPresent()) {
                return resolved;
            }
        }
        // Boot and platform JDK owners (e.g. RuntimeException, SQLException) cannot see
        // application subclasses through their own loaders, so fall back to this library's loader.
        ClassLoader libraryLoader = BytecodeExpressions.class.getClassLoader();
        if (CompilationTarget.isBootOrPlatformClass(owner) && different(libraryLoader, ownerLoader) && different(libraryLoader, parameterLoader)) {
            return DescriptorUtils.resolveClass(argumentType, libraryLoader);
        }
        return Optional.empty();
    }

    static Field publicField(Class<?> owner, String name)
    {
        requireNonNull(owner, "owner is null");
        requireName(name);
        try {
            return owner.getField(name);
        }
        catch (NoSuchFieldException e) {
            throw new IllegalArgumentException("No public field %s.%s".formatted(owner.getName(), name), e);
        }
    }

    static void requireAssignable(ClassDesc target, ClassDesc source, String name)
    {
        requireNonNull(target, "target is null");
        requireNonNull(source, "source is null");
        if (target.isPrimitive() || source.isPrimitive()) {
            if (!target.equals(source) && !(isNarrowInteger(target) && isNarrowInteger(source))) {
                throw new IllegalArgumentException(name + " type " + source.displayName() + " is not assignable to " + target.displayName());
            }
        }
        // Symbolic descriptors do not provide hierarchy resolution. Linkage validation
        // checks reference assignability against the compilation target's classes,
        // except for array element stores, which are left to the JVM.
    }

    private static void validateCast(ClassDesc source, ClassDesc target)
    {
        if (source.isPrimitive() && target.isPrimitive()) {
            if (source.equals(CD_boolean) || target.equals(CD_boolean)) {
                if (!source.equals(target)) {
                    throw invalidCast(source, target);
                }
            }
            return;
        }
        if (source.isPrimitive()) {
            if (!target.equals(boxedType(source)) && !target.equals(CD_Object)) {
                throw invalidCast(source, target);
            }
            return;
        }
        if (target.isPrimitive()) {
            if (!source.equals(boxedType(target)) && !source.equals(CD_Object)) {
                throw invalidCast(source, target);
            }
            return;
        }
        if (DescriptorUtils.isBoxedPrimitive(source) && DescriptorUtils.isBoxedPrimitive(target) && !source.equals(target)) {
            throw invalidCast(source, target);
        }
    }

    private static IllegalArgumentException invalidCast(ClassDesc source, ClassDesc target)
    {
        return new IllegalArgumentException("Type %s cannot be cast to %s".formatted(source.displayName(), target.displayName()));
    }

    private static void requireSameType(BytecodeExpression left, BytecodeExpression right, String name)
    {
        requireNonNull(left, "left is null");
        requireNonNull(right, "right is null");
        if (!left.type().equals(right.type())) {
            throw new IllegalArgumentException(name + " have different types: " + left.type().displayName() + " and " + right.type().displayName());
        }
    }

    private static void requireBoolean(BytecodeExpression expression, String name)
    {
        if (!requireNonNull(expression, name + " is null").type().equals(CD_boolean)) {
            throw new IllegalArgumentException(name + " is not boolean: " + expression.type().displayName());
        }
    }

    private static void requireNumeric(BytecodeExpression expression, String name)
    {
        if (!isNumeric(requireNonNull(expression, name + " is null").type()) || expression.type().equals(CD_boolean)) {
            throw new IllegalArgumentException(name + " is not numeric: " + expression.type().displayName());
        }
    }

    private static void requireIntegral(BytecodeExpression expression, String name)
    {
        if (!isIntegral(requireNonNull(expression, name + " is null").type()) || expression.type().equals(CD_boolean)) {
            throw new IllegalArgumentException(name + " is not integral: " + expression.type().displayName());
        }
    }

    private static void requireIntLike(BytecodeExpression expression, String name)
    {
        if (!isIntLike(requireNonNull(expression, name + " is null").type()) || expression.type().equals(CD_boolean)) {
            throw new IllegalArgumentException(name + " is not int-like: " + expression.type().displayName());
        }
    }

    private static void requireReference(ClassDesc type, String name)
    {
        requireNonNull(type, name + " is null");
        if (!isReference(type)) {
            throw new IllegalArgumentException(name + " is not a reference type: " + type.displayName());
        }
    }

    private static void requireArray(ClassDesc type)
    {
        requireNonNull(type, "type is null");
        if (!type.isArray()) {
            throw new IllegalArgumentException("type is not an array: " + type.displayName());
        }
    }

    private static String requireName(String name)
    {
        if (requireNonNull(name, "name is null").isBlank()) {
            throw new IllegalArgumentException("name is blank");
        }
        return name;
    }

    private static List<BytecodeExpression> copy(BytecodeExpression[] arguments)
    {
        return List.copyOf(Arrays.asList(requireNonNull(arguments, "arguments is null")));
    }

    private static BytecodeExpression core(ExpressionNode node)
    {
        return new CoreExpression(node);
    }
}
