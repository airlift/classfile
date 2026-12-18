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

import java.lang.classfile.ClassHierarchyResolver;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static io.airlift.classfile.Identity.same;
import static java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE;
import static java.util.Objects.requireNonNull;

/// Describes the runtime environment in which generated classes will be linked.
///
/// The target controls type visibility checks, stack-map hierarchy resolution, bound-handle
/// adaptation, and whether generated symbolic types may be referenced by name. A compiled artifact
/// must be defined in the environment represented by its target.
///
/// A target is thread-safe and caches positive type-accessibility and hierarchy lookups across
/// compilations, so reusing a definer, `CompilationTarget`, or [ClassCompiler] avoids repeated
/// class-loader lookups.
public final class CompilationTarget
{
    private final TypeResolver typeResolver;
    private final ClassHierarchyResolver hierarchyResolver;
    private final Object identity;
    private final String description;
    private final boolean hiddenClass;

    private CompilationTarget(TypeResolver typeResolver, ClassHierarchyResolver hierarchyResolver, Object identity, String description, boolean hiddenClass)
    {
        this.typeResolver = requireNonNull(typeResolver, "typeResolver is null");
        this.hierarchyResolver = requireNonNull(hierarchyResolver, "hierarchyResolver is null");
        this.identity = requireNonNull(identity, "identity is null");
        this.description = requireNonNull(description, "description is null");
        this.hiddenClass = hiddenClass;
    }

    /// Creates a target for nominal classes defined by the supplied loader.
    public static CompilationTarget forClassLoader(ClassLoader classLoader)
    {
        requireNonNull(classLoader, "classLoader is null");
        return new CompilationTarget(
                new ClassLoaderResolver(classLoader),
                cachingHierarchyResolver(ClassHierarchyResolver.ofClassLoading(classLoader)),
                classLoader,
                "class loader " + identity(classLoader),
                false);
    }

    /// Creates a target for hidden classes defined through the supplied host lookup.
    public static CompilationTarget forLookup(MethodHandles.Lookup lookup)
    {
        return forLookup(lookup, new MethodHandles.Lookup.ClassOption[0]);
    }

    /// Creates a target for hidden classes defined through the supplied host lookup and options.
    public static CompilationTarget forLookup(MethodHandles.Lookup lookup, MethodHandles.Lookup.ClassOption... options)
    {
        requireNonNull(lookup, "lookup is null");
        options = requireNonNull(options, "options is null").clone();
        Arrays.stream(options).forEach(option -> requireNonNull(option, "option is null"));
        if (!lookup.hasFullPrivilegeAccess()) {
            throw new IllegalArgumentException("Hidden class lookup must have full privilege access: " + lookup);
        }
        boolean nestmate = Arrays.asList(options).contains(NESTMATE);
        return new CompilationTarget(
                new LookupResolver(lookup, nestmate),
                cachingHierarchyResolver(ClassHierarchyResolver.ofClassLoading(lookup)),
                new LookupIdentity(lookup.lookupClass(), lookup.previousLookupClass(), lookup.lookupModes(), nestmate),
                "lookup " + lookup.lookupClass().getName() + (nestmate ? " with nestmate access" : ""),
                true);
    }

    // Cache only positive ClassHierarchyInfo entries (which hold only ClassDesc metadata, not
    // Class<?> instances). Unlike ClassHierarchyResolver.cached(), misses are never cached so
    // classes defined later in the same loader remain visible.
    private static ClassHierarchyResolver cachingHierarchyResolver(ClassHierarchyResolver delegate)
    {
        ConcurrentHashMap<ClassDesc, ClassHierarchyResolver.ClassHierarchyInfo> cache = new ConcurrentHashMap<>();
        return classDesc -> {
            ClassHierarchyResolver.ClassHierarchyInfo cached = cache.get(classDesc);
            if (cached != null) {
                return cached;
            }
            ClassHierarchyResolver.ClassHierarchyInfo resolved = delegate.getClassInfo(classDesc);
            if (resolved != null) {
                cache.putIfAbsent(classDesc, resolved);
            }
            return resolved;
        };
    }

    /// Verifies that this target and the supplied target describe the same definition environment.
    public void requireCompatibleWith(CompilationTarget target)
    {
        requireNonNull(target, "target is null");
        boolean sameIdentity = hiddenClass ? identity.equals(target.identity) : same(identity, target.identity);
        if (hiddenClass != target.hiddenClass || !sameIdentity) {
            throw new IllegalArgumentException("Artifact compiled for %s cannot be defined by %s".formatted(description, target.description));
        }
    }

    ClassHierarchyResolver hierarchyResolver()
    {
        return hierarchyResolver;
    }

    boolean hiddenClass()
    {
        return hiddenClass;
    }

    void requireGeneratedType(ClassDesc type)
    {
        requireNonNull(type, "type is null");
        if (!hiddenClass) {
            return;
        }
        MethodHandles.Lookup lookup = ((LookupResolver) typeResolver).lookup;
        String lookupPackage = lookup.lookupClass().getPackageName();
        if (!type.packageName().equals(lookupPackage)) {
            throw new CompilationException("Hidden class %s must be in lookup package %s"
                    .formatted(type.displayName(), lookupPackage));
        }
    }

    Optional<Class<?>> resolveClass(ClassDesc type)
    {
        return typeResolver.resolveClass(requireNonNull(type, "type is null"));
    }

    boolean isAccessibleMethodFromCompanion(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic, ClassDesc generatedType)
    {
        return typeResolver.isAccessibleMethodFromCompanion(
                requireNonNull(owner, "owner is null"),
                requireNonNull(name, "name is null"),
                requireNonNull(methodType, "methodType is null"),
                isStatic,
                requireNonNull(generatedType, "generatedType is null"));
    }

    boolean isAccessibleFieldFromCompanion(Class<?> owner, String name, ClassDesc fieldType, boolean isStatic, boolean write, ClassDesc generatedType)
    {
        return typeResolver.isAccessibleFieldFromCompanion(
                requireNonNull(owner, "owner is null"),
                requireNonNull(name, "name is null"),
                requireNonNull(fieldType, "fieldType is null"),
                isStatic,
                write,
                requireNonNull(generatedType, "generatedType is null"));
    }

    boolean isAccessibleConstructorFromCompanion(Class<?> owner, MethodTypeDesc constructorType, ClassDesc generatedType)
    {
        return typeResolver.isAccessibleConstructorFromCompanion(
                requireNonNull(owner, "owner is null"),
                requireNonNull(constructorType, "constructorType is null"),
                requireNonNull(generatedType, "generatedType is null"));
    }

    boolean isCallerSensitiveMethod(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic)
    {
        return typeResolver.isCallerSensitiveMethod(
                requireNonNull(owner, "owner is null"),
                requireNonNull(name, "name is null"),
                requireNonNull(methodType, "methodType is null"),
                isStatic);
    }

    /// Returns whether the value is an instance of the type; a non-null value of an unresolved type
    /// passes, deferring to the JVM.
    boolean isInstance(Object value, ClassDesc type)
    {
        Optional<Class<?>> resolved = resolveClass(type);
        return resolved.isEmpty() || resolved.orElseThrow().isInstance(value);
    }

    void requireInstance(Object value, ClassDesc type, ClassDesc generatedType, String location)
    {
        requireNonNull(value, "value is null");
        requireNonNull(type, "type is null");
        requireNonNull(generatedType, "generatedType is null");
        requireNonNull(location, "location is null");
        resolveClass(type).ifPresent(resolved -> {
            if (!resolved.isInstance(value)) {
                throw new CompilationException("Linkage validation failed for %s:%n  %s%n  value of type %s does not resolve to an instance of %s in %s"
                        .formatted(generatedType.displayName(), location, value.getClass().getName(), resolved.getName(), description));
            }
        });
    }

    /// Returns why no value could fill a placeholder of the type, or empty when one can: the
    /// target must resolve the type's name to the same class, or values of the declared class
    /// are not instances of the type the generated code reads.
    Optional<String> placeholderProblem(Class<?> type)
    {
        requireNonNull(type, "type is null");
        if (type.isArray()) {
            return placeholderProblem(type.componentType());
        }
        if (type.isPrimitive()) {
            return Optional.empty();
        }
        return resolveClass(DescriptorUtils.classDesc(type))
                .filter(resolved -> resolved != type)
                .map(resolved -> "placeholder type %s loaded by %s resolves to a different class, loaded by %s, in %s"
                        .formatted(type.getName(), identity(type.getClassLoader()), identity(resolved.getClassLoader()), description));
    }

    /// Returns why the generated type cannot access the type, or empty when it can.
    Optional<String> accessProblem(ClassDesc type, ClassDesc generatedType)
    {
        requireNonNull(type, "type is null");
        if (type.isPrimitive()) {
            return Optional.empty();
        }
        if (type.isArray()) {
            return accessProblem(type.componentType(), generatedType);
        }

        Resolution resolution = typeResolver.resolve(type, generatedType);
        if (resolution.accessible()) {
            return Optional.empty();
        }
        return Optional.of("type %s is not accessible from %s: %s".formatted(type.displayName(), description, resolution.problem()));
    }

    boolean isAccessible(Class<?> type, ClassDesc generatedType)
    {
        return type.isPrimitive() || type == Object.class || typeResolver.isAccessible(type, generatedType);
    }

    private static String identity(Object value)
    {
        if (value == null) {
            return "bootstrap class loader";
        }
        return value.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(value));
    }

    @Override
    public String toString()
    {
        return description;
    }

    private record LookupIdentity(Class<?> lookupClass, Class<?> previousLookupClass, int lookupModes, boolean nestmate) {}

    private interface TypeResolver
    {
        Resolution resolve(ClassDesc type, ClassDesc generatedType);

        Optional<Class<?>> resolveClass(ClassDesc type);

        boolean isAccessible(Class<?> type, ClassDesc generatedType);

        boolean isAccessibleMethodFromCompanion(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic, ClassDesc generatedType);

        boolean isAccessibleFieldFromCompanion(Class<?> owner, String name, ClassDesc fieldType, boolean isStatic, boolean write, ClassDesc generatedType);

        boolean isAccessibleConstructorFromCompanion(Class<?> owner, MethodTypeDesc constructorType, ClassDesc generatedType);

        boolean isCallerSensitiveMethod(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic);
    }

    private record Resolution(boolean accessible, String problem)
    {
        private static final Resolution ACCESSIBLE = new Resolution(true, "");

        private static Resolution inaccessible(String problem)
        {
            return new Resolution(false, requireNonNull(problem, "problem is null"));
        }
    }

    private static final class ClassLoaderResolver
            implements TypeResolver
    {
        private final ClassLoader classLoader;
        // Caches only public, exported types because package-private accessibility depends on the
        // generated type's package; holds ClassDesc only so no Class<?> instances are retained.
        private final Set<ClassDesc> publicAndExportedTypes = ConcurrentHashMap.newKeySet();

        private ClassLoaderResolver(ClassLoader classLoader)
        {
            this.classLoader = classLoader;
        }

        @Override
        public Resolution resolve(ClassDesc type, ClassDesc generatedType)
        {
            if (publicAndExportedTypes.contains(type)) {
                return Resolution.ACCESSIBLE;
            }
            Class<?> resolved;
            try {
                resolved = Class.forName(binaryName(type), false, classLoader);
            }
            catch (ClassNotFoundException | LinkageError e) {
                return Resolution.inaccessible("the target cannot resolve the class (" + e + ")");
            }
            if (!isAccessible(resolved, generatedType)) {
                return Resolution.inaccessible("resolved to " + identity(resolved.getClassLoader()) + " but the class is not accessible from the generated runtime package");
            }
            if (isPublicAndExported(resolved)) {
                publicAndExportedTypes.add(type);
            }
            return Resolution.ACCESSIBLE;
        }

        @Override
        public Optional<Class<?>> resolveClass(ClassDesc type)
        {
            try {
                return Optional.of(Class.forName(binaryName(type), false, classLoader));
            }
            catch (ClassNotFoundException | LinkageError e) {
                return Optional.empty();
            }
        }

        @Override
        public boolean isAccessible(Class<?> type, ClassDesc generatedType)
        {
            if (type.isArray()) {
                return isAccessible(type.componentType(), generatedType);
            }
            Class<?> resolved;
            try {
                resolved = Class.forName(type.getName(), false, classLoader);
            }
            catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
            if (resolved != type) {
                return false;
            }
            return sameRuntimePackage(type, generatedType, classLoader) || isPublicAndExported(type);
        }

        private boolean isPublicAndExported(Class<?> type)
        {
            if (!Modifier.isPublic(type.getModifiers())) {
                return false;
            }
            Module targetModule = classLoader.getUnnamedModule();
            Module sourceModule = type.getModule();
            return !sourceModule.isNamed() || sourceModule.isExported(type.getPackageName(), targetModule);
        }

        @Override
        public boolean isAccessibleMethodFromCompanion(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic, ClassDesc generatedType)
        {
            // JLS 10.7: array clone() is public, even though Object.clone() is protected.
            if (owner.isArray() && !isStatic && name.equals("clone") && methodType.parameterCount() == 0) {
                return true;
            }
            try {
                MethodType resolvedType = MethodType.fromMethodDescriptorString(methodType.descriptorString(), classLoader);
                findMethodHandle(MethodHandles.publicLookup(), owner, name, resolvedType, isStatic);
                return true;
            }
            catch (ReflectiveOperationException | IllegalArgumentException | TypeNotPresentException | LinkageError _) {
                // Fall through to check qualified exports, interface defaults, and same-runtime-package access.
            }
            if (!isAccessible(owner, generatedType)) {
                return false;
            }
            for (Class<?> current : methodHierarchy(owner, isStatic)) {
                Optional<List<DeclaredMethod>> methods = DECLARED_METHODS.get(current);
                if (methods.isEmpty()) {
                    return false;
                }
                for (DeclaredMethod method : methods.orElseThrow()) {
                    if (method.isStatic() == isStatic && method.name().equals(name) && method.type().equals(methodType)) {
                        return Modifier.isPublic(method.modifiers()) || sameRuntimePackage(current, generatedType, classLoader);
                    }
                }
            }
            return false;
        }

        @Override
        public boolean isAccessibleFieldFromCompanion(Class<?> owner, String name, ClassDesc fieldType, boolean isStatic, boolean write, ClassDesc generatedType)
        {
            try {
                // Prepend "()" so MethodType.fromMethodDescriptorString can resolve a single field descriptor.
                Class<?> resolvedFieldType = MethodType.fromMethodDescriptorString("()" + fieldType.descriptorString(), classLoader).returnType();
                findFieldHandle(MethodHandles.publicLookup(), owner, name, resolvedFieldType, isStatic, write);
                return true;
            }
            catch (ReflectiveOperationException | IllegalArgumentException | TypeNotPresentException | LinkageError _) {
                // Fall through to check qualified exports and same-runtime-package access.
            }
            if (!isAccessible(owner, generatedType)) {
                return false;
            }
            for (Class<?> current : typeHierarchy(owner)) {
                Optional<List<DeclaredField>> fields = DECLARED_FIELDS.get(current);
                if (fields.isEmpty()) {
                    return false;
                }
                for (DeclaredField field : fields.orElseThrow()) {
                    if (field.isStatic() == isStatic &&
                            (!write || !Modifier.isFinal(field.modifiers())) &&
                            field.name().equals(name) &&
                            field.type().equals(fieldType)) {
                        return Modifier.isPublic(field.modifiers()) || sameRuntimePackage(current, generatedType, classLoader);
                    }
                }
            }
            return false;
        }

        @Override
        public boolean isAccessibleConstructorFromCompanion(Class<?> owner, MethodTypeDesc constructorType, ClassDesc generatedType)
        {
            try {
                MethodType resolvedType = MethodType.fromMethodDescriptorString(constructorType.descriptorString(), classLoader);
                MethodHandles.publicLookup().findConstructor(owner, resolvedType);
                return true;
            }
            catch (ReflectiveOperationException | IllegalArgumentException | TypeNotPresentException | LinkageError _) {
                // Fall through to check qualified exports and same-runtime-package access.
            }
            if (!isAccessible(owner, generatedType)) {
                return false;
            }
            Optional<List<DeclaredConstructor>> constructors = DECLARED_CONSTRUCTORS.get(owner);
            if (constructors.isEmpty()) {
                return false;
            }
            for (DeclaredConstructor constructor : constructors.orElseThrow()) {
                if (constructor.type().equals(constructorType)) {
                    return Modifier.isPublic(constructor.modifiers()) || sameRuntimePackage(owner, generatedType, classLoader);
                }
            }
            return false;
        }

        @Override
        public boolean isCallerSensitiveMethod(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic)
        {
            return isBootOrPlatformCallerSensitive(owner, name, methodType, isStatic, classLoader);
        }
    }

    private static final class LookupResolver
            implements TypeResolver
    {
        private final MethodHandles.Lookup lookup;
        private final boolean nestmate;
        // Hidden classes are always defined in the host lookup's package, so accessibility depends
        // only on the type; misses are never cached and only ClassDesc keys are retained.
        private final Set<ClassDesc> accessibleTypes = ConcurrentHashMap.newKeySet();

        private LookupResolver(MethodHandles.Lookup lookup, boolean nestmate)
        {
            this.lookup = lookup;
            this.nestmate = nestmate;
        }

        @Override
        public Resolution resolve(ClassDesc type, ClassDesc generatedType)
        {
            if (accessibleTypes.contains(type)) {
                return Resolution.ACCESSIBLE;
            }
            try {
                Class<?> resolved = type.resolveConstantDesc(lookup);
                lookup.accessClass(resolved);
                accessibleTypes.add(type);
                return Resolution.ACCESSIBLE;
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError e) {
                return Resolution.inaccessible("the target lookup cannot access the class (" + e + ")");
            }
        }

        @Override
        public Optional<Class<?>> resolveClass(ClassDesc type)
        {
            try {
                return Optional.of(type.resolveConstantDesc(lookup));
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError e) {
                return Optional.empty();
            }
        }

        @Override
        public boolean isAccessible(Class<?> type, ClassDesc generatedType)
        {
            if (type.isArray()) {
                return isAccessible(type.componentType(), generatedType);
            }
            try {
                Class<?> resolved = DescriptorUtils.classDesc(type).resolveConstantDesc(lookup);
                if (resolved != type) {
                    return false;
                }
                lookup.accessClass(type);
                return true;
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isAccessibleMethodFromCompanion(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic, ClassDesc generatedType)
        {
            // JLS 10.7: array clone() is public, even though Object.clone() is protected.
            if (owner.isArray() && !isStatic && name.equals("clone") && methodType.parameterCount() == 0) {
                return true;
            }
            try {
                MethodType resolvedType = methodType.resolveConstantDesc(lookup);
                MethodHandle handle = findMethodHandle(lookup, owner, name, resolvedType, isStatic);
                MethodHandleInfo info = lookup.revealDirect(handle);
                return isMemberAccessibleFromCompanion(info.getDeclaringClass(), info.getModifiers(), generatedType);
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError _) {
                return false;
            }
        }

        @Override
        public boolean isAccessibleFieldFromCompanion(Class<?> owner, String name, ClassDesc fieldType, boolean isStatic, boolean write, ClassDesc generatedType)
        {
            try {
                Class<?> resolvedFieldType = fieldType.resolveConstantDesc(lookup);
                MethodHandle handle = findFieldHandle(lookup, owner, name, resolvedFieldType, isStatic, write);
                MethodHandleInfo info = lookup.revealDirect(handle);
                return isMemberAccessibleFromCompanion(info.getDeclaringClass(), info.getModifiers(), generatedType);
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError _) {
                return false;
            }
        }

        @Override
        public boolean isAccessibleConstructorFromCompanion(Class<?> owner, MethodTypeDesc constructorType, ClassDesc generatedType)
        {
            try {
                MethodType resolvedType = constructorType.resolveConstantDesc(lookup);
                MethodHandle handle = lookup.findConstructor(owner, resolvedType);
                MethodHandleInfo info = lookup.revealDirect(handle);
                return isMemberAccessibleFromCompanion(info.getDeclaringClass(), info.getModifiers(), generatedType);
            }
            catch (ReflectiveOperationException | IllegalArgumentException | LinkageError _) {
                return false;
            }
        }

        @Override
        public boolean isCallerSensitiveMethod(Class<?> owner, String name, MethodTypeDesc methodType, boolean isStatic)
        {
            return isBootOrPlatformCallerSensitive(owner, name, methodType, isStatic, lookup.lookupClass().getClassLoader());
        }

        private boolean isMemberAccessibleFromCompanion(Class<?> declaringClass, int modifiers, ClassDesc generatedType)
        {
            // Re-check modifiers because the lookup's private and protected access belongs to the lookup class, which a companion does not inherit.
            if (Modifier.isPublic(modifiers)) {
                return true;
            }
            if (Modifier.isPrivate(modifiers)) {
                return nestmate && same(declaringClass.getNestHost(), lookup.lookupClass().getNestHost());
            }
            return sameRuntimePackage(declaringClass, generatedType, lookup.lookupClass().getClassLoader());
        }
    }

    private record DeclaredMethod(String name, MethodTypeDesc type, boolean isStatic, int modifiers) {}

    private record DeclaredField(String name, ClassDesc type, boolean isStatic, int modifiers) {}

    private record DeclaredConstructor(MethodTypeDesc type, int modifiers) {}

    private static final ClassValue<Optional<List<DeclaredMethod>>> DECLARED_METHODS = new ClassValue<>()
    {
        @Override
        protected Optional<List<DeclaredMethod>> computeValue(Class<?> type)
        {
            try {
                ArrayList<DeclaredMethod> result = new ArrayList<>();
                for (Method method : type.getDeclaredMethods()) {
                    int modifiers = method.getModifiers();
                    if (!Modifier.isPrivate(modifiers)) {
                        result.add(new DeclaredMethod(method.getName(), DescriptorUtils.methodType(method), Modifier.isStatic(modifiers), modifiers));
                    }
                }
                return Optional.of(List.copyOf(result));
            }
            catch (LinkageError _) {
                return Optional.empty();
            }
        }
    };

    private static final ClassValue<Optional<List<DeclaredField>>> DECLARED_FIELDS = new ClassValue<>()
    {
        @Override
        protected Optional<List<DeclaredField>> computeValue(Class<?> type)
        {
            try {
                ArrayList<DeclaredField> result = new ArrayList<>();
                for (Field field : type.getDeclaredFields()) {
                    int modifiers = field.getModifiers();
                    if (!Modifier.isPrivate(modifiers)) {
                        result.add(new DeclaredField(field.getName(), DescriptorUtils.classDesc(field.getType()), Modifier.isStatic(modifiers), modifiers));
                    }
                }
                return Optional.of(List.copyOf(result));
            }
            catch (LinkageError _) {
                return Optional.empty();
            }
        }
    };

    private static final ClassValue<Optional<List<DeclaredConstructor>>> DECLARED_CONSTRUCTORS = new ClassValue<>()
    {
        @Override
        protected Optional<List<DeclaredConstructor>> computeValue(Class<?> type)
        {
            try {
                ArrayList<DeclaredConstructor> result = new ArrayList<>();
                for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                    int modifiers = constructor.getModifiers();
                    if (!Modifier.isPrivate(modifiers)) {
                        result.add(new DeclaredConstructor(DescriptorUtils.methodType(constructor), modifiers));
                    }
                }
                return Optional.of(List.copyOf(result));
            }
            catch (LinkageError _) {
                return Optional.empty();
            }
        }
    };

    private static List<Class<?>> methodHierarchy(Class<?> owner, boolean isStatic)
    {
        if (isStatic) {
            ArrayList<Class<?>> classes = new ArrayList<>();
            for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
                classes.add(current);
            }
            return classes;
        }
        return typeHierarchy(owner);
    }

    private static List<Class<?>> typeHierarchy(Class<?> owner)
    {
        ArrayList<Class<?>> ordered = new ArrayList<>();
        Set<Class<?>> visited = new LinkedHashSet<>();
        ArrayDeque<Class<?>> interfaces = new ArrayDeque<>();
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            if (visited.add(current)) {
                ordered.add(current);
            }
            for (Class<?> iface : current.getInterfaces()) {
                interfaces.addLast(iface);
            }
        }
        while (!interfaces.isEmpty()) {
            Class<?> iface = interfaces.removeFirst();
            if (visited.add(iface)) {
                ordered.add(iface);
                for (Class<?> superInterface : iface.getInterfaces()) {
                    interfaces.addLast(superInterface);
                }
            }
        }
        return ordered;
    }

    private static MethodHandle findMethodHandle(
            MethodHandles.Lookup lookup,
            Class<?> owner,
            String name,
            MethodType methodType,
            boolean isStatic)
            throws NoSuchMethodException, IllegalAccessException
    {
        return isStatic
                ? lookup.findStatic(owner, name, methodType)
                : lookup.findVirtual(owner, name, methodType);
    }

    private static MethodHandle findFieldHandle(
            MethodHandles.Lookup lookup,
            Class<?> owner,
            String name,
            Class<?> fieldType,
            boolean isStatic,
            boolean write)
            throws NoSuchFieldException, IllegalAccessException
    {
        if (isStatic) {
            return write
                    ? lookup.findStaticSetter(owner, name, fieldType)
                    : lookup.findStaticGetter(owner, name, fieldType);
        }
        return write
                ? lookup.findSetter(owner, name, fieldType)
                : lookup.findGetter(owner, name, fieldType);
    }

    private static boolean isBootOrPlatformClass(Class<?> type)
    {
        ClassLoader loader = type.getClassLoader();
        return loader == null || same(loader, ClassLoader.getPlatformClassLoader());
    }

    private static boolean isBootOrPlatformCallerSensitive(
            Class<?> owner,
            String name,
            MethodTypeDesc methodType,
            boolean isStatic,
            ClassLoader classLoader)
    {
        if (owner.isArray() || owner.isPrimitive() || owner == Object.class) {
            return false;
        }
        MethodType resolvedType = null;
        for (Class<?> current : methodHierarchy(owner, isStatic)) {
            if (current == Object.class || !isBootOrPlatformClass(current)) {
                continue;
            }
            if (resolvedType == null) {
                try {
                    resolvedType = MethodType.fromMethodDescriptorString(methodType.descriptorString(), classLoader);
                }
                catch (IllegalArgumentException | TypeNotPresentException | LinkageError _) {
                    return false;
                }
            }
            try {
                Method method = current.getDeclaredMethod(name, resolvedType.parameterArray());
                if (Modifier.isStatic(method.getModifiers()) == isStatic && method.getReturnType() == resolvedType.returnType()) {
                    return Arrays.stream(method.getDeclaredAnnotations())
                            .anyMatch(annotation -> annotation.annotationType().getName().equals("jdk.internal.reflect.CallerSensitive"));
                }
            }
            catch (NoSuchMethodException _) {
                // Keep walking boot/platform ancestors.
            }
            catch (LinkageError _) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameRuntimePackage(Class<?> type, ClassDesc generatedType, ClassLoader targetLoader)
    {
        return same(type.getClassLoader(), targetLoader) && type.getPackageName().equals(generatedType.packageName());
    }

    private static String binaryName(ClassDesc type)
    {
        if (type.isArray()) {
            return type.descriptorString().replace('/', '.');
        }
        return type.packageName().isEmpty() ? type.displayName() : type.packageName() + "." + type.displayName();
    }
}
