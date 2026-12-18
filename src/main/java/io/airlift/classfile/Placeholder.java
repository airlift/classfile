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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/// A value that generated code reads but that is supplied after compilation.
///
/// Read a placeholder with [BytecodeExpressions#placeholder(Placeholder)] or invoke it with
/// [BytecodeExpressions#placeholderHandle(Placeholder)], compile the class with
/// [ClassCompiler#compileUnit(ClassModel)], and supply the values with
/// [CompiledUnit#bind(java.util.Map)]. The compiled unit can be bound any number of times, so
/// one compilation serves many definitions that differ only in these values.
///
/// A placeholder is identified by its instance: two placeholders of the same name and type are
/// distinct. The name only tells placeholders apart in messages.
public final class Placeholder<T>
{
    private final String name;
    private final Class<T> type;
    private final Optional<MethodType> methodType;

    private Placeholder(String name, Class<T> type, Optional<MethodType> methodType)
    {
        if (requireNonNull(name, "name is null").isBlank()) {
            throw new IllegalArgumentException("name is blank");
        }
        if (requireNonNull(type, "type is null") == void.class) {
            throw new IllegalArgumentException("type is void");
        }
        this.name = name;
        this.type = type;
        this.methodType = requireNonNull(methodType, "methodType is null");
    }

    /// Creates a placeholder for a value of the declared reference or primitive type (other than
    /// `void`). Reference types must be visible from the compilation target.
    public static <T> Placeholder<T> of(String name, Class<T> type)
    {
        return new Placeholder<>(name, type, Optional.empty());
    }

    /// Creates a placeholder for a method handle of exactly the declared type, which generated
    /// code can invoke through [BytecodeExpressions#placeholderHandle(Placeholder)].
    public static Placeholder<MethodHandle> ofMethodHandle(String name, MethodType methodType)
    {
        return new Placeholder<>(name, MethodHandle.class, Optional.of(requireNonNull(methodType, "methodType is null")));
    }

    public String name()
    {
        return name;
    }

    public Class<T> type()
    {
        return type;
    }

    Optional<MethodType> methodType()
    {
        return methodType;
    }

    @Override
    public String toString()
    {
        return methodType.map(handleType -> "placeholderHandle(%s: %s)".formatted(name, handleType))
                .orElseGet(() -> "placeholder(%s: %s)".formatted(name, type.getSimpleName()));
    }
}
