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

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static io.airlift.classfile.DescriptorUtils.classDesc;
import static java.util.Objects.requireNonNull;

/// A complete compilation result, including any physical helper classes and their runtime linkage.
public final class CompiledUnit
{
    private final CompilationTarget target;
    private final ClassDesc primaryType;
    private final Map<ClassDesc, Artifact> artifacts;
    private final List<ClassDesc> definitionOrder;
    private final LazyReport report;

    CompiledUnit(CompilationTarget target, ClassDesc primaryType, List<Artifact> artifacts, CompilationPolicy policy)
    {
        this.target = requireNonNull(target, "target is null");
        this.primaryType = requireNonNull(primaryType, "primaryType is null");
        requireNonNull(artifacts, "artifacts is null");
        requireNonNull(policy, "policy is null");
        LinkedHashMap<ClassDesc, Artifact> artifactMap = LinkedHashMap.newLinkedHashMap(artifacts.size());
        for (Artifact artifact : artifacts) {
            requireNonNull(artifact, "artifact is null");
            if (artifactMap.putIfAbsent(artifact.type(), artifact) != null) {
                throw new IllegalArgumentException("Class is compiled more than once: " + artifact.type().displayName());
            }
        }
        if (!artifactMap.containsKey(primaryType)) {
            throw new IllegalArgumentException("Primary class was not compiled: " + primaryType.displayName());
        }
        this.artifacts = Collections.unmodifiableMap(artifactMap);
        this.definitionOrder = Collections.unmodifiableList(computeDefinitionOrder(artifactMap));
        this.report = new LazyReport(policy);
    }

    // Binding only fills placeholder values, so the bound unit keeps the definition order and shares the report.
    private CompiledUnit(CompiledUnit source, Map<ClassDesc, Artifact> artifacts)
    {
        this.target = source.target;
        this.primaryType = source.primaryType;
        this.artifacts = Collections.unmodifiableMap(artifacts);
        this.definitionOrder = source.definitionOrder;
        this.report = source.report;
    }

    public CompilationTarget target()
    {
        return target;
    }

    public ClassDesc primaryType()
    {
        return primaryType;
    }

    public Set<ClassDesc> types()
    {
        return artifacts.keySet();
    }

    /// Returns a defensive copy of the physical classfile for the symbolic type.
    public byte[] classfile(ClassDesc type)
    {
        return artifact(type).classfile();
    }

    /// Reports emitted physical classes, methods, sizes, and non-fatal optimization warnings.
    ///
    /// The report is computed lazily on first access and cached across bound units.
    public CompilationReport report()
    {
        return report.get(primaryType, artifacts.values());
    }

    /// Physical definition order. Dependencies always precede classes whose runtime data references them.
    public List<ClassDesc> definitionOrder()
    {
        return definitionOrder;
    }

    /// Returns a unit with the same classfiles, linkage, and report whose placeholders are filled
    /// with the given values.
    ///
    /// Every placeholder the compiled code reads must have a value of its declared type, and a
    /// method handle must have exactly its declared method type; anything else is rejected here
    /// rather than when the generated code first runs. A primitive placeholder takes its exact
    /// boxed wrapper (for example, `Integer` for `int.class` and `Long` for `long.class`; an
    /// `Integer` is rejected for a `long.class` placeholder without widening). A placeholder is
    /// filled from the same map entry in every physical class that reads it; a method handle is
    /// adapted to each call site's type. Entries for placeholders the compiled code does not read
    /// are ignored.
    ///
    /// This unit is unchanged and may be bound again, so one compilation serves many definitions
    /// that differ only in these values. Binding a unit that is already bound replaces every
    /// value, so the values must be complete each time. Compile for a [HiddenClassDefiner]'s
    /// `compilationTarget()` to define the results repeatedly; nominal classes cannot be defined
    /// twice in one class loader.
    public CompiledUnit bind(Map<? extends Placeholder<?>, ?> values)
    {
        requireNonNull(values, "values is null");
        LinkedHashMap<ClassDesc, Artifact> bound = LinkedHashMap.newLinkedHashMap(artifacts.size());
        for (Artifact artifact : artifacts.values()) {
            bound.put(artifact.type(), artifact.bind(binding -> boundValue(binding, values)));
        }
        return new CompiledUnit(this, bound);
    }

    private Object boundValue(PlaceholderBinding binding, Map<? extends Placeholder<?>, ?> values)
    {
        Placeholder<?> placeholder = binding.placeholder();
        Object value = values.get(placeholder);
        if (value == null) {
            throw new IllegalArgumentException("No value for " + placeholder);
        }
        Class<?> declaredType = placeholder.type();
        boolean primitive = declaredType.isPrimitive();
        Class<?> valueType = primitive ? DescriptorUtils.boxedClass(declaredType) : declaredType;
        // The compiler rejects a reference type the target resolves differently, so the target check is a backstop.
        if (!valueType.isInstance(value) || (!primitive && !target.isInstance(value, classDesc(declaredType)))) {
            String detail = primitive ? "; expected " + valueType.getName() : "";
            throw new IllegalArgumentException("Value of type %s cannot fill %s%s".formatted(value.getClass().getName(), placeholder, detail));
        }
        Optional<MethodType> methodType = placeholder.methodType();
        if (methodType.isEmpty()) {
            return value;
        }
        MethodHandle handle = (MethodHandle) value;
        if (!handle.type().equals(methodType.orElseThrow())) {
            throw new IllegalArgumentException("Method handle of type %s cannot fill %s".formatted(handle.type(), placeholder));
        }
        // A varargs collector would collect a trailing array argument instead of passing it through.
        return binding.adaptedType().map(type -> handle.asFixedArity().asType(type)).orElse(handle);
    }

    /// Returns generated methods owned by a physical type that must be linked before callers of
    /// that type are defined.
    Set<LinkedMethod> linkedMethodsOwnedBy(ClassDesc type)
    {
        requireNonNull(type, "type is null");
        LinkedHashSet<LinkedMethod> methods = new LinkedHashSet<>();
        artifacts.values().stream()
                .flatMap(artifact -> artifact.bindings().stream())
                .filter(MethodBinding.class::isInstance)
                .map(MethodBinding.class::cast)
                .map(MethodBinding::method)
                .filter(method -> method.owner().equals(type))
                .forEach(methods::add);
        return Set.copyOf(methods);
    }

    /// Returns whether hidden definition of the physical class must install the loader-owned
    /// lambda factory.
    boolean lambdaFactoryRequired(ClassDesc type)
    {
        return artifact(type).lambdaFactoryRequired();
    }

    /// Resolves the runtime data for one physical class after linked helper methods have been
    /// defined. Definers call this in [CompiledUnit#definitionOrder()].
    RuntimeData runtimeData(ClassDesc type, Function<LinkedMethod, MethodHandle> methodResolver)
    {
        requireNonNull(methodResolver, "methodResolver is null");
        Artifact artifact = artifact(type);
        List<Object> values = artifact.bindings().stream()
                .map(binding -> switch (binding) {
                    case ValueBinding value -> value.value();
                    case MethodBinding method -> requireNonNull(
                            methodResolver.apply(method.method()),
                            "Method resolver returned null for " + method.method());
                    case PlaceholderBinding placeholder -> placeholder.value().orElseThrow(() -> unbound(placeholder));
                })
                .toList();
        return new RuntimeData(artifact.classData(), values);
    }

    /// Validates that every placeholder is bound and that definer-configured runtime data is
    /// compatible, before any physical class is defined.
    void validateDefinable(RuntimeData configuredRuntimeData)
    {
        requireNonNull(configuredRuntimeData, "configuredRuntimeData is null");
        for (Artifact artifact : artifacts.values()) {
            for (Binding binding : artifact.bindings()) {
                if (binding instanceof PlaceholderBinding placeholder && placeholder.value().isEmpty()) {
                    throw unbound(placeholder);
                }
            }
        }
        if (!configuredRuntimeData.bindings().isEmpty() && artifacts.values().stream().anyMatch(artifact -> !artifact.bindings().isEmpty())) {
            throw new IllegalArgumentException("Runtime data is incompatible");
        }
        for (Artifact artifact : artifacts.values()) {
            Optional<Object> effectiveClassData = RuntimeDataRequirements.mergeClassData(configuredRuntimeData.classData(), artifact.classData());
            RuntimeDataRequirements.validate(
                    target,
                    artifact.type(),
                    artifacts.keySet(),
                    artifact.classDataTypes(),
                    new RuntimeData(effectiveClassData, List.of()));
        }
    }

    /// Validates the effective runtime data for one physical class.
    void validateRuntimeData(ClassDesc type, RuntimeData runtimeData)
    {
        Artifact artifact = artifact(type);
        RuntimeDataRequirements.validate(target, artifact.type(), artifacts.keySet(), artifact.classDataTypes(), runtimeData);
    }

    private static IllegalStateException unbound(PlaceholderBinding binding)
    {
        return new IllegalStateException("Compiled unit has no value for %s; bind it before defining the unit".formatted(binding.placeholder()));
    }

    private Artifact artifact(ClassDesc type)
    {
        Artifact artifact = artifacts.get(requireNonNull(type, "type is null"));
        if (artifact == null) {
            throw new IllegalArgumentException("Class was not compiled: " + type.displayName());
        }
        return artifact;
    }

    private static List<ClassDesc> computeDefinitionOrder(Map<ClassDesc, Artifact> artifacts)
    {
        ArrayList<ClassDesc> order = new ArrayList<>();
        LinkedHashSet<ClassDesc> visiting = new LinkedHashSet<>();
        LinkedHashSet<ClassDesc> visited = new LinkedHashSet<>();
        artifacts.keySet().forEach(type -> visit(type, artifacts, visiting, visited, order));
        return order;
    }

    private static void visit(
            ClassDesc type,
            Map<ClassDesc, Artifact> artifacts,
            Set<ClassDesc> visiting,
            Set<ClassDesc> visited,
            List<ClassDesc> order)
    {
        if (visited.contains(type)) {
            return;
        }
        if (!visiting.add(type)) {
            throw new IllegalArgumentException("Generated linkage contains a cycle: " + visiting + " -> " + type.displayName());
        }
        Artifact artifact = artifacts.get(type);
        for (Binding binding : artifact.bindings()) {
            if (binding instanceof MethodBinding(LinkedMethod method)) {
                ClassDesc dependency = method.owner();
                if (!artifacts.containsKey(dependency)) {
                    throw new IllegalArgumentException("Generated method link targets a class outside the compilation unit: " + method);
                }
                visit(dependency, artifacts, visiting, visited, order);
            }
        }
        visiting.remove(type);
        visited.add(type);
        order.add(type);
    }

    record LinkedMethod(ClassDesc owner, String name, MethodTypeDesc type)
    {
        LinkedMethod
        {
            requireNonNull(owner, "owner is null");
            if (requireNonNull(name, "name is null").isBlank()) {
                throw new IllegalArgumentException("name is blank");
            }
            requireNonNull(type, "type is null");
        }

        @Override
        public String toString()
        {
            return owner.displayName() + "." + name + type.descriptorString();
        }
    }

    private static final class LazyReport
    {
        private final CompilationPolicy policy;
        private volatile CompilationReport value;

        private LazyReport(CompilationPolicy policy)
        {
            this.policy = requireNonNull(policy, "policy is null");
        }

        private CompilationReport get(ClassDesc primaryType, Collection<Artifact> artifacts)
        {
            CompilationReport result = value;
            if (result != null) {
                return result;
            }
            synchronized (this) {
                result = value;
                if (result == null) {
                    List<CompilationReport.ClassInfo> classes = artifacts.stream()
                            .map(Artifact::measureClassInfo)
                            .toList();
                    result = CompilationReport.build(policy, primaryType, classes);
                    value = result;
                }
                return result;
            }
        }
    }

    static final class Artifact
    {
        private final ClassDesc type;
        private final byte[] classfile;
        private final Optional<Object> classData;
        private final List<Binding> bindings;
        private final Set<ClassDesc> classDataTypes;
        private final boolean lambdaFactoryRequired;
        private final Optional<CompilationReport.ClassInfo> classInfo;

        Artifact(
                ClassDesc type,
                byte[] classfile,
                Optional<Object> classData,
                List<Binding> bindings,
                Set<ClassDesc> classDataTypes,
                boolean lambdaFactoryRequired,
                Optional<CompilationReport.ClassInfo> classInfo)
        {
            this.type = requireNonNull(type, "type is null");
            this.classfile = requireNonNull(classfile, "classfile is null").clone();
            this.classData = requireNonNull(classData, "classData is null");
            this.bindings = List.copyOf(requireNonNull(bindings, "bindings is null"));
            this.classDataTypes = Set.copyOf(requireNonNull(classDataTypes, "classDataTypes is null"));
            this.lambdaFactoryRequired = lambdaFactoryRequired;
            this.classInfo = requireNonNull(classInfo, "classInfo is null");
            if (classInfo.isPresent() && !type.equals(classInfo.orElseThrow().type())) {
                throw new IllegalArgumentException("Class info type does not match artifact type");
            }
        }

        // Both artifacts are immutable, so the bound one shares the classfile instead of copying it.
        private Artifact(Artifact source, List<Binding> bindings)
        {
            this.type = source.type;
            this.classfile = source.classfile;
            this.classData = source.classData;
            this.bindings = List.copyOf(bindings);
            this.classDataTypes = source.classDataTypes;
            this.lambdaFactoryRequired = source.lambdaFactoryRequired;
            this.classInfo = source.classInfo;
        }

        Artifact bind(Function<PlaceholderBinding, Object> values)
        {
            List<Binding> bound = bindings.stream()
                    .<Binding>map(binding -> binding instanceof PlaceholderBinding placeholder ? placeholder.withValue(values.apply(placeholder)) : binding)
                    .toList();
            return new Artifact(this, bound);
        }

        ClassDesc type()
        {
            return type;
        }

        public byte[] classfile()
        {
            return classfile.clone();
        }

        Optional<Object> classData()
        {
            return classData;
        }

        List<Binding> bindings()
        {
            return bindings;
        }

        Set<ClassDesc> classDataTypes()
        {
            return classDataTypes;
        }

        boolean lambdaFactoryRequired()
        {
            return lambdaFactoryRequired;
        }

        Optional<CompilationReport.ClassInfo> classInfo()
        {
            return classInfo;
        }

        CompilationReport.ClassInfo measureClassInfo()
        {
            return classInfo.orElseGet(() -> CompilationReport.measure(ClassFile.of(), type, classfile));
        }
    }

    sealed interface Binding
            permits MethodBinding,
                    PlaceholderBinding,
                    ValueBinding {}

    record ValueBinding(Object value)
            implements Binding
    {
        ValueBinding
        {
            requireNonNull(value, "value is null");
        }
    }

    record MethodBinding(LinkedMethod method)
            implements Binding
    {
        MethodBinding
        {
            requireNonNull(method, "method is null");
        }
    }

    /// A slot filled by [CompiledUnit#bind(Map)]. A method handle that generated code invokes
    /// is adapted to the type its call site was compiled with. A filled slot keeps its
    /// placeholder, so binding again replaces the value.
    record PlaceholderBinding(Placeholder<?> placeholder, Optional<MethodType> adaptedType, Optional<Object> value)
            implements Binding
    {
        PlaceholderBinding
        {
            requireNonNull(placeholder, "placeholder is null");
            requireNonNull(adaptedType, "adaptedType is null");
            requireNonNull(value, "value is null");
        }

        PlaceholderBinding withValue(Object value)
        {
            return new PlaceholderBinding(placeholder, adaptedType, Optional.of(value));
        }
    }
}
