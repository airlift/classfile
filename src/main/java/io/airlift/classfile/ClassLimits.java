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

import java.lang.classfile.constantpool.ConstantPoolBuilder;
import java.lang.classfile.constantpool.ConstantPoolException;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.Optional;
import java.util.OptionalInt;

/// Checks JVM classfile size limits during emission and translates JDK Class-File API limit
/// failures into [CompilationLimitException].
final class ClassLimits
{
    static final int JVM_U2_LIMIT = 65_535;

    private static final String CODE_LENGTH_PREFIX = "Code length ";
    private static final String CODE_LENGTH_SUFFIX = " is outside the allowed range";
    private static final String CODE_LENGTH_METHOD_MARKER = " is outside the allowed range in ";
    private static final String U2_OUT_OF_RANGE = " out of range of u2: ";

    private ClassLimits() {}

    static void checkClass(ClassModel definition)
    {
        checkClassCount(definition.type(), "interfaces", definition.interfaces().size());
        checkClassCount(definition.type(), "fields", definition.fields().size());
        checkClassCount(definition.type(), "methods", definition.methods().size());
    }

    static void checkMethodExceptions(ClassDesc type, MethodDefinition.Model method)
    {
        int count = method.exceptions().size();
        if (count > JVM_U2_LIMIT) {
            throw new CompilationLimitException("Generated method %s.%s%s declares %s exceptions, above the JVM limit of %s"
                    .formatted(type.displayName(), method.name(), method.methodType().descriptorString(), count, JVM_U2_LIMIT));
        }
    }

    static void checkConstantPool(ClassDesc type, ConstantPoolBuilder constantPool)
    {
        int count = constantPool.size();
        if (count > JVM_U2_LIMIT) {
            throw new CompilationLimitException("Generated class %s has constant-pool count %s, above the JVM limit of %s"
                    .formatted(type.displayName(), count, JVM_U2_LIMIT));
        }
    }

    static void checkLocalSlots(ClassDesc type, MethodDefinition.Model method, int slots)
    {
        if (slots > JVM_U2_LIMIT) {
            throw new CompilationLimitException("Generated method %s.%s%s uses %s local-variable slots, above the JVM limit of %s"
                    .formatted(type.displayName(), method.name(), method.methodType().descriptorString(), slots, JVM_U2_LIMIT));
        }
    }

    static void checkExceptionHandlers(ClassDesc type, MethodDefinition.Model method, int count)
    {
        if (count > JVM_U2_LIMIT) {
            throw new CompilationLimitException("Generated method %s.%s%s has %s exception handlers, above the JVM limit of %s"
                    .formatted(type.displayName(), method.name(), method.methodType().descriptorString(), count, JVM_U2_LIMIT));
        }
    }

    static Optional<CompilationLimitException> translate(ClassDesc type, RuntimeException exception)
    {
        if (!(exception instanceof IllegalArgumentException) || exception instanceof ConstantPoolException) {
            return Optional.empty();
        }
        String message = exception.getMessage();
        if (message == null) {
            return Optional.empty();
        }
        return limitMessage(type, message)
                .map(detail -> new CompilationLimitException(detail, exception));
    }

    static Optional<CompilationLimitException> translate(ClassModel definition, RuntimeException exception)
    {
        if (!(exception instanceof IllegalArgumentException) || exception instanceof ConstantPoolException) {
            return Optional.empty();
        }
        String message = exception.getMessage();
        if (message == null) {
            return Optional.empty();
        }
        OptionalInt codeLength = parseIntBetween(message, CODE_LENGTH_PREFIX, CODE_LENGTH_SUFFIX);
        if (codeLength.isPresent() && codeLength.orElseThrow() > CompilationPolicy.JVM_METHOD_CODE_LIMIT) {
            int methodIndex = message.indexOf(CODE_LENGTH_METHOD_MARKER);
            if (methodIndex >= 0) {
                String methodLabel = message.substring(methodIndex + CODE_LENGTH_METHOD_MARKER.length());
                String detail = "Generated method %s.%s is %s bytes, above the JVM limit of %s bytes"
                        .formatted(definition.type().displayName(), methodLabel, codeLength.orElseThrow(), CompilationPolicy.JVM_METHOD_CODE_LIMIT);
                return Optional.of(findMethod(definition, methodLabel)
                        .map(limit -> CompilationLimitException.forMethodCodeLimit(detail, exception, limit))
                        .orElseGet(() -> new CompilationLimitException(detail, exception)));
            }
        }
        return limitMessage(definition.type(), message)
                .map(detail -> new CompilationLimitException(detail, exception));
    }

    static Optional<CompilationLimitException> translateMethod(ClassDesc owner, MethodDefinition.Model method, RuntimeException exception)
    {
        if (!(exception instanceof IllegalArgumentException) || exception instanceof ConstantPoolException) {
            return Optional.empty();
        }
        String message = exception.getMessage();
        if (message == null) {
            return Optional.empty();
        }
        OptionalInt codeLength = parseIntBetween(message, CODE_LENGTH_PREFIX, CODE_LENGTH_SUFFIX);
        if (codeLength.isPresent() && codeLength.orElseThrow() > CompilationPolicy.JVM_METHOD_CODE_LIMIT) {
            String detail = limitMessage(owner, message)
                    .orElseGet(() -> "Generated method %s.%s%s is %s bytes, above the JVM limit of %s bytes"
                            .formatted(owner.displayName(), method.name(), method.methodType().displayDescriptor(), codeLength.orElseThrow(), CompilationPolicy.JVM_METHOD_CODE_LIMIT));
            return Optional.of(CompilationLimitException.forMethodCodeLimit(detail, exception, new MethodCodeLimit(owner, method.name(), method.methodType())));
        }
        return Optional.empty();
    }

    private static Optional<MethodCodeLimit> findMethod(ClassModel definition, String methodLabel)
    {
        for (MethodDefinition.Model method : definition.methods()) {
            if (methodLabel.equals(method.name() + method.methodType().displayDescriptor()) ||
                    methodLabel.equals(method.name() + method.methodType().descriptorString())) {
                return Optional.of(new MethodCodeLimit(definition.type(), method.name(), method.methodType()));
            }
        }
        return Optional.empty();
    }

    record MethodCodeLimit(ClassDesc owner, String name, MethodTypeDesc type) {}

    private static Optional<String> limitMessage(ClassDesc type, String message)
    {
        OptionalInt codeLength = parseIntBetween(message, CODE_LENGTH_PREFIX, CODE_LENGTH_SUFFIX);
        if (codeLength.isPresent() && codeLength.orElseThrow() > CompilationPolicy.JVM_METHOD_CODE_LIMIT) {
            int methodIndex = message.indexOf(CODE_LENGTH_METHOD_MARKER);
            if (methodIndex >= 0) {
                String method = message.substring(methodIndex + CODE_LENGTH_METHOD_MARKER.length());
                return Optional.of("Generated method %s.%s is %s bytes, above the JVM limit of %s bytes"
                        .formatted(type.displayName(), method, codeLength.orElseThrow(), CompilationPolicy.JVM_METHOD_CODE_LIMIT));
            }
            return Optional.of("Generated class %s has a method of %s bytes, above the JVM limit of %s bytes"
                    .formatted(type.displayName(), codeLength.orElseThrow(), CompilationPolicy.JVM_METHOD_CODE_LIMIT));
        }

        OptionalInt constantPoolCount = parseU2Overflow(message, "Constant pool is too large ", "");
        if (constantPoolCount.isEmpty()) {
            constantPoolCount = parseU2RangeOverflow(message, "constant pool count");
        }
        if (constantPoolCount.isPresent()) {
            return Optional.of("Generated class %s has constant-pool count %s, above the JVM limit of %s"
                    .formatted(type.displayName(), constantPoolCount.orElseThrow(), JVM_U2_LIMIT));
        }

        OptionalInt constantPoolIndex = parseU2Overflow(message, "", " is not a valid index.");
        if (constantPoolIndex.isPresent()) {
            return Optional.of("Generated class %s has constant-pool index %s, above the JVM limit of %s"
                    .formatted(type.displayName(), constantPoolIndex.orElseThrow(), JVM_U2_LIMIT));
        }

        if (message.equals("string too long")) {
            return Optional.of("Generated class %s has a UTF-8 constant above the JVM limit of %s bytes"
                    .formatted(type.displayName(), JVM_U2_LIMIT));
        }
        OptionalInt utf8Length = parseU2Overflow(message, "String too long: ", "");
        if (utf8Length.isEmpty()) {
            utf8Length = parseU2RangeOverflow(message, "utf8 length");
        }
        if (utf8Length.isPresent()) {
            return Optional.of("Generated class %s has a UTF-8 constant of %s bytes, above the JVM limit of %s bytes"
                    .formatted(type.displayName(), utf8Length.orElseThrow(), JVM_U2_LIMIT));
        }

        OptionalInt listSize = parseU2RangeOverflow(message, "list size");
        if (listSize.isPresent()) {
            return Optional.of("Generated class %s has list size %s, above the JVM limit of %s"
                    .formatted(type.displayName(), listSize.orElseThrow(), JVM_U2_LIMIT));
        }
        OptionalInt exceptionHandlers = parseU2RangeOverflow(message, "exception handlers");
        if (exceptionHandlers.isPresent()) {
            return Optional.of("Generated class %s has %s exception handlers, above the JVM limit of %s"
                    .formatted(type.displayName(), exceptionHandlers.orElseThrow(), JVM_U2_LIMIT));
        }
        OptionalInt bootstrapMethods = parseU2RangeOverflow(message, "num bootstrap methods");
        if (bootstrapMethods.isPresent()) {
            return Optional.of("Generated class %s has %s bootstrap methods, above the JVM limit of %s"
                    .formatted(type.displayName(), bootstrapMethods.orElseThrow(), JVM_U2_LIMIT));
        }
        return Optional.empty();
    }

    private static void checkClassCount(ClassDesc type, String element, int count)
    {
        if (count > JVM_U2_LIMIT) {
            throw new CompilationLimitException("Generated class %s declares %s %s, above the JVM limit of %s"
                    .formatted(type.displayName(), count, element, JVM_U2_LIMIT));
        }
    }

    private static OptionalInt parseU2RangeOverflow(String message, String label)
    {
        return parseU2Overflow(message, label + U2_OUT_OF_RANGE, "");
    }

    private static OptionalInt parseU2Overflow(String message, String prefix, String suffix)
    {
        OptionalInt value = parseIntBetween(message, prefix, suffix);
        if (value.isPresent() && value.orElseThrow() > JVM_U2_LIMIT) {
            return value;
        }
        return OptionalInt.empty();
    }

    private static OptionalInt parseIntBetween(String message, String prefix, String suffix)
    {
        if (!message.startsWith(prefix)) {
            return OptionalInt.empty();
        }
        int start = prefix.length();
        int end = suffix.isEmpty() ? message.length() : message.indexOf(suffix, start);
        if (end <= start) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(message, start, end, 10));
        }
        catch (NumberFormatException _) {
            return OptionalInt.empty();
        }
    }
}
