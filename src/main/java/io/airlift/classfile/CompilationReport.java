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

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/// Measurements and optimization warnings for the physical classes produced by a compilation.
///
/// The report describes emitted artifacts, including compiler-generated helper classes and
/// methods, rather than only the authored logical model.
///
/// @param policy policy used for physical planning
/// @param classes measurements for every emitted physical class
/// @param warnings non-fatal conditions encountered during planning or after emission
public record CompilationReport(CompilationPolicy policy, List<ClassInfo> classes, List<CompilationWarning> warnings)
{
    public CompilationReport
    {
        requireNonNull(policy, "policy is null");
        classes = List.copyOf(requireNonNull(classes, "classes is null"));
        warnings = List.copyOf(new LinkedHashSet<>(requireNonNull(warnings, "warnings is null")));
    }

    static CompilationReport build(CompilationPolicy policy, ClassDesc primaryType, List<ClassInfo> classes)
    {
        requireNonNull(policy, "policy is null");
        requireNonNull(primaryType, "primaryType is null");
        classes = List.copyOf(requireNonNull(classes, "classes is null"));
        ArrayList<CompilationWarning> warnings = new ArrayList<>();
        if (policy.jitThresholdFallback()) {
            warnings.add(new CompilationWarning(
                    CompilationWarning.Category.JIT_THRESHOLD_FALLBACK,
                    primaryType.displayName(),
                    "HugeMethodLimit is not observable or could not be parsed on this JVM; using the 8,000-byte HotSpot fallback with a 10% safety margin"));
        }
        for (ClassInfo classInfo : classes) {
            for (MethodInfo method : classInfo.methods()) {
                if (method.codeBytes() > policy.targetMethodCodeLimit()) {
                    warnings.add(new CompilationWarning(
                            CompilationWarning.Category.HUGE_METHOD,
                            classInfo.type().displayName() + "." + method.name() + method.type().descriptorString(),
                            "Emitted method is %s bytes, above the %s-byte optimizing-compilation target"
                                    .formatted(method.codeBytes(), policy.targetMethodCodeLimit())));
                }
            }
        }
        return new CompilationReport(policy, classes, warnings);
    }

    static ClassInfo measure(ClassFile classFile, ClassDesc type, byte[] bytes)
    {
        return measure(classFile, type, bytes, Optional.empty());
    }

    static ClassInfo measure(ClassFile classFile, ClassModel definition, byte[] bytes)
    {
        return measure(classFile, definition.type(), bytes, Optional.of(definition));
    }

    private static ClassInfo measure(ClassFile classFile, ClassDesc type, byte[] bytes, Optional<ClassModel> definition)
    {
        requireNonNull(classFile, "classFile is null");
        requireNonNull(type, "type is null");
        java.lang.classfile.ClassModel model = classFile.parse(requireNonNull(bytes, "bytes is null"));
        // The emitter writes methods in physical definition order. During emission we can
        // reuse their names and descriptors. A lazy report has only the classfile bytes.
        if (definition.isPresent() && definition.orElseThrow().methods().size() != model.methods().size()) {
            throw new IllegalStateException("Emitted method count differs from the physical definition for " + type.displayName());
        }
        List<MethodInfo> methods = new ArrayList<>(model.methods().size());
        for (int index = 0; index < model.methods().size(); index++) {
            MethodModel method = model.methods().get(index);
            String name;
            MethodTypeDesc descriptor;
            if (definition.isPresent()) {
                MethodDefinition.Model physical = definition.orElseThrow().methods().get(index);
                name = physical.name();
                descriptor = physical.methodType();
            }
            else {
                name = method.methodName().stringValue();
                descriptor = method.methodTypeSymbol();
            }
            CodeAttribute code = method.findAttribute(Attributes.code()).orElse(null);
            methods.add(new MethodInfo(
                    name,
                    descriptor,
                    code == null ? 0 : code.codeLength(),
                    code == null ? 0 : code.maxStack(),
                    code == null ? 0 : code.maxLocals()));
        }
        return new ClassInfo(
                type,
                bytes.length,
                model.constantPool().size(),
                model.constantPool().bootstrapMethodCount(),
                model.fields().size(),
                methods);
    }

    /// Measurements for one emitted physical class.
    public record ClassInfo(
            ClassDesc type,
            int classfileBytes,
            int constantPoolCount,
            int bootstrapMethodCount,
            int fieldCount,
            List<MethodInfo> methods)
    {
        public ClassInfo
        {
            requireNonNull(type, "type is null");
            methods = List.copyOf(requireNonNull(methods, "methods is null"));
        }
    }

    /// Measurements for one emitted method body. Methods without code report zero code, stack, and
    /// local sizes.
    public record MethodInfo(String name, MethodTypeDesc type, int codeBytes, int maxStack, int maxLocals)
    {
        public MethodInfo
        {
            requireNonNull(name, "name is null");
            requireNonNull(type, "type is null");
        }
    }
}
