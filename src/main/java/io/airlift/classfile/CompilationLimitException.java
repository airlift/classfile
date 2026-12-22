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

import java.util.Optional;

import static java.util.Objects.requireNonNull;

/// Indicates that a class model exceeds a JVM classfile, compiler, or configured size or
/// complexity limit.
public class CompilationLimitException
        extends CompilationException
{
    private final transient Optional<ClassLimits.MethodCodeLimit> exceededMethod;

    public CompilationLimitException(String message)
    {
        super(message);
        this.exceededMethod = Optional.empty();
    }

    public CompilationLimitException(String message, Throwable cause)
    {
        super(message, cause);
        this.exceededMethod = Optional.empty();
    }

    private CompilationLimitException(String message, Optional<ClassLimits.MethodCodeLimit> exceededMethod)
    {
        super(message);
        this.exceededMethod = exceededMethod;
    }

    private CompilationLimitException(String message, Throwable cause, Optional<ClassLimits.MethodCodeLimit> exceededMethod)
    {
        super(message, cause);
        this.exceededMethod = exceededMethod;
    }

    static CompilationLimitException forMethodCodeLimit(String message, ClassLimits.MethodCodeLimit exceededMethod)
    {
        return new CompilationLimitException(message, Optional.of(requireNonNull(exceededMethod, "exceededMethod is null")));
    }

    static CompilationLimitException forMethodCodeLimit(String message, Throwable cause, ClassLimits.MethodCodeLimit exceededMethod)
    {
        return new CompilationLimitException(message, cause, Optional.of(requireNonNull(exceededMethod, "exceededMethod is null")));
    }

    Optional<ClassLimits.MethodCodeLimit> exceededMethod()
    {
        return exceededMethod;
    }
}
