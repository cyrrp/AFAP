package io.github.cyrrp.afap;

import jdk.internal.misc.Unsafe;

import java.io.*;
import java.lang.classfile.*;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.*;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static java.lang.constant.ConstantDescs.*;
import static java.lang.invoke.MethodHandles.Lookup.ClassOption.*;

/** IDs are local to one snapshot. Register classes while walking the graph, then save the table. */
public final class LoaderRegistry {
    private static final String JANINO = "com.genir.renderer.overrides.loading.MultiThreadedJaninoClassLoader";
    private static final String AI_CORE = "com.genir.aitweaks.launcher.loading.CoreLoader";
    private static final int MAGIC = 0x41464c05;
    private static final int SYSTEM_PROXY = -2;
    private static final byte KIND_URL = 1, KIND_JANINO = 2, KIND_LOADER = 3;
    private static final Map<ClassLoader, Map<String, byte[]>> definitions = new WeakHashMap<>();
    private static volatile boolean recording;

    private final List<ClassLoader> loaders = new ArrayList<>();
    private final Set<ClassLoader> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<ClassLoader, List<Map<Object, Object>>> tempMaps = new IdentityHashMap<>();
    private final List<Map<Object, Object>> coreCaches = new ArrayList<>();
    private final List<Class<?>> types = new ArrayList<>();
    private final Map<Class<?>, Integer> ids = new IdentityHashMap<>();
    private final Map<URL, ProtectionDomain> domains = new HashMap<>();
    private final int base;

    public LoaderRegistry(ClassLoader gameLoader) {
        loaders.add(null);
        loaderId(ClassLoader.getPlatformClassLoader());
        loaderId(ClassLoader.getSystemClassLoader());
        loaderId(gameLoader);
        base = loaders.size();
    }

    static void enableAccess(Instrumentation instrumentation) {
        var mod = LoaderRegistry.class.getModule();
        instrumentation.redefineModule(Object.class.getModule(), Set.of(),
                Map.of("jdk.internal.misc", Set.of(mod)),
                Map.of("jdk.internal.reflect", Set.of(mod), "java.lang", Set.of(mod)), Set.of(), Map.of());
    }

    static void installLambdaCapture(Instrumentation instrumentation, boolean capture) throws Exception {
        try (var resource = LoaderRegistry.class.getResourceAsStream("/afap-libs/LambdaCollector.class")) {
            byte[] collector = Objects.requireNonNull(resource).readAllBytes();
            Unsafe.getUnsafe().defineClass(null, collector, 0, collector.length, null, null);
        }
        Class.forName("io.github.cyrrp.afap.LambdaCollector", true, null);
        recording = true;
        if (!capture) return;
        Class<?> factory = Class.forName("java.lang.invoke.InnerClassLambdaMetafactory");
        var hook = new LambdaHook();
        instrumentation.addTransformer(hook, true);
        try {
            instrumentation.retransformClasses(factory);
        } finally {
            instrumentation.removeTransformer(hook);
        }
        if (!hook.installed) throw new IllegalStateException("Unsupported lambda factory on " + Runtime.version());
    }

    static void remember(ClassLoader loader, String name, ProtectionDomain domain, byte[] bytes) {
        if (loader.getClass().getName().equals(JANINO)) return;
        if (loader == ClassLoader.getSystemClassLoader() && domain != null
                && domain.getCodeSource() != null && !name.contains("$Proxy")) return;
        synchronized (definitions) {
            if (!recording) return;
            definitions.computeIfAbsent(loader, _ -> new HashMap<>()).put(name.replace('/', '.'), bytes);
        }
    }

    static byte[] definition(Class<?> type) {
        synchronized (definitions) {
            var classes = definitions.get(type.getClassLoader());
            return classes == null ? null : classes.get(type.getName());
        }
    }

    static void stopRecording() {
        if (!recording) return;
        synchronized (definitions) {
            recording = false;
            definitions.clear();
        }
        LambdaCollector.stop();
    }

    /** Save the result of ClassFile.build in a fresh local, independent of the JDK's slot layout. */
    private static final class LambdaHook implements ClassFileTransformer, CodeTransform {
        private int slot = -1;
        private int hooks;
        private boolean installed;

        @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                          ProtectionDomain domain, byte[] bytes) {
            if (!"java/lang/invoke/InnerClassLambdaMetafactory".equals(name)) return null;
            var cf = ClassFile.of();
            var model = cf.parse(bytes);
            byte[] result = cf.transformClass(model, ClassTransform.transformingMethodBodies(
                    method -> method.methodName().equalsString("generateInnerClass"), this));
            installed = hooks == 1;
            return installed ? result : null;
        }

        @Override public void accept(CodeBuilder code, CodeElement element) {
            if (element instanceof InvokeInstruction call && call.name().equalsString("build")
                    && call.typeSymbol().returnType().equals(CD_byte.arrayType())) {
                slot = code.allocateLocal(TypeKind.REFERENCE);
                code.with(element).dup().astore(slot);
                return;
            }
            if (element instanceof Instruction i && i.opcode() == Opcode.ARETURN && slot >= 0) {
                var factory = ClassDesc.of("java.lang.invoke.InnerClassLambdaMetafactory");
                code.dup().aload(0).getfield(factory, "targetClass", CD_Class).aload(slot)
                        .aload(0).getfield(factory, "useImplMethodHandle", CD_boolean)
                        .invokestatic(ClassDesc.of("io.github.cyrrp.afap.LambdaCollector"), "remember",
                                MethodTypeDesc.of(CD_void, CD_Class, CD_Class, CD_byte.arrayType(), CD_boolean));
                hooks++;
            }
            code.with(element);
        }
    }

    int loaderId(ClassLoader loader) {
        for (int i = 0; i < loaders.size(); i++) if (loaders.get(i) == loader) return i;
        if (!visiting.add(loader)) return -1;
        try {
            loaderId(loader.getParent());
            loaderId(loader.getClass().getClassLoader());
            if (loader.getClass() != URLClassLoader.class && !loader.getClass().getName().equals(JANINO)) {
                Unsafe u = Unsafe.getUnsafe();
                for (Field field : loaderFields(loader.getClass())) {
                    var child = (ClassLoader) u.getReference(loader, u.objectFieldOffset(field));
                    if (child != null) loaderId(child);
                }
            }
            loaders.add(loader);
            return loaders.size() - 1;
        } finally {
            visiting.remove(loader);
        }
    }

    static Class<?> baseLoaderClass(Class<?> type) {
        if (URLClassLoader.class.isAssignableFrom(type)) return URLClassLoader.class;
        if (SecureClassLoader.class.isAssignableFrom(type)) return SecureClassLoader.class;
        return ClassLoader.class;
    }

    private static List<Field> loaderFields(Class<?> type) {
        Class<?> stop = baseLoaderClass(type);
        var result = new ArrayList<Field>();
        for (Class<?> owner = type; owner != null && owner != stop; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && ClassLoader.class.isAssignableFrom(field.getType()))
                    result.add(field);
            }
        }
        return result;
    }

    ClassLoader loader(int id) { return loaders.get(id); }
    int baseLoaderCount() { return base; }
    int loaderCount() { return loaders.size(); }

    public int classId(Class<?> type) {
        Integer old = ids.get(type);
        if (old != null) return old;
        if (type.isHidden()) {
            Object[] proxy = LambdaCollector.lookup(type);
            if (proxy == null) throw new IllegalArgumentException("Uncaptured hidden class " + type);
            classId((Class<?>) proxy[0]);
        }
        if (!type.isPrimitive()) {
            if (type.isArray()) classId(type.getComponentType());
            else {
                Class<?> sup = type.getSuperclass();
                if (sup != null) classId(sup);
                for (Class<?> iface : type.getInterfaces()) classId(iface);
            }
        }
        loaderId(type.getClassLoader());
        int id = types.size();
        ids.put(type, id);
        types.add(type);
        return id;
    }

    Class<?> restoredClass(String name) throws ClassNotFoundException {
        for (Class<?> type : types) if (name.equals(type.getName())) return type;
        throw new ClassNotFoundException(name);
    }

    public Class<?> resolveClass(int id) { return types.get(id); }

    private static final class Bytecode {
        private final Map<ByteBuffer, Integer> ids = new LinkedHashMap<>();

        int intern(byte[] code) {
            return code == null ? -1 : ids.computeIfAbsent(ByteBuffer.wrap(code), _ -> ids.size());
        }

        void write(DataOutputStream out) throws IOException {
            out.writeInt(ids.size());
            for (var code : ids.keySet()) {
                out.writeInt(code.remaining());
                out.write(code.array());
            }
        }
    }

    static Map<String, byte[]> scriptBytes(ClassLoader loader) throws ReflectiveOperationException {
        return loader != null && loader.getClass().getName().equals(JANINO) ? scripts(loader) : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, byte[]> scripts(ClassLoader loader) throws ReflectiveOperationException {
        Field field = loader.getClass().getDeclaredField("bytecodeCache");
        field.setAccessible(true);
        return (Map<String, byte[]>) field.get(loader);
    }

    public void capture(ProfileStore store) throws IOException, ReflectiveOperationException {
        capture(store, Map.of());
    }

    void capture(ProfileStore store, Map<Class<?>, byte[]> prepared) throws IOException, ReflectiveOperationException {
        var pool = new Bytecode();
        var body = new ByteArrayOutputStream();
        var out = new DataOutputStream(body);
        out.writeInt(base);
        out.writeInt(loaders.size());
        for (int i = 1; i < loaders.size(); i++) {
            var loader = loaders.get(i);
            String name = loader.getClass().getName();
            out.writeUTF(name);
            if (i < base) continue;
            out.writeInt(loaderId(loader.getParent()));
            out.writeInt(loaderId(loader.getClass().getClassLoader()));
            if (loader instanceof URLClassLoader urls) {
                out.writeByte(KIND_URL);
                out.writeInt(urls.getURLs().length);
                for (URL url : urls.getURLs()) out.writeUTF(url.toExternalForm());
                writeLoaderRefs(out, loader, i);
            } else if (name.equals(JANINO)) {
                out.writeByte(KIND_JANINO);
                var cache = scripts(loader);
                out.writeInt(cache.size());
                for (var script : cache.entrySet()) {
                    out.writeUTF(script.getKey());
                    out.writeInt(pool.intern(script.getValue()));
                }
            } else {
                out.writeByte(KIND_LOADER);
                writeLoaderRefs(out, loader, i);
            }
        }
        out.writeInt(types.size());
        for (Class<?> type : types) {
            // Proxy numbers and dynamic modules are JVM-local. Rebuild through the JDK cache
            // even if a different proxy already occupies the captured name.
            if (type.getClassLoader() == ClassLoader.getSystemClassLoader() && Proxy.isProxyClass(type)) {
                out.writeInt(SYSTEM_PROXY);
                Class<?>[] interfaces = type.getInterfaces();
                out.writeInt(interfaces.length);
                for (Class<?> iface : interfaces) out.writeInt(classId(iface));
                continue;
            }
            Object[] proxy = type.isHidden() ? LambdaCollector.lookup(type) : null;
            out.writeInt(proxy == null ? -1 : classId((Class<?>) proxy[0]));
            if (proxy != null) {
                out.writeInt(pool.intern((byte[]) proxy[1]));
                continue;
            }
            out.writeUTF(type.getName());
            out.writeInt(loaderId(type.getClassLoader()));
            byte[] code = prepared.get(type);
            out.writeInt(pool.intern(code == null ? definition(type) : code));
            CodeSource source = type.getProtectionDomain().getCodeSource();
            out.writeUTF(source == null || source.getLocation() == null ? "" : source.getLocation().toExternalForm());
        }
        var image = new ByteArrayOutputStream();
        var header = new DataOutputStream(image);
        header.writeInt(MAGIC);
        pool.write(header);
        body.writeTo(image);
        store.writeBlob("classes", image.toByteArray());
    }

    public static LoaderRegistry restore(ProfileStore store, ClassLoader gameLoader)
            throws IOException, ReflectiveOperationException {
        return restore(store.readBlob("classes"), gameLoader);
    }

    static LoaderRegistry restore(byte[] data, ClassLoader gameLoader) throws IOException, ReflectiveOperationException {
        var registry = new LoaderRegistry(gameLoader);
        var in = new DataInputStream(new ByteArrayInputStream(data));
        if (in.readInt() != MAGIC) throw new IOException("Invalid class table");
        byte[][] pool = new byte[in.readInt()][];
        for (int i = 0; i < pool.length; i++) {
            int length = in.readInt();
            if (length < 0 || length > in.available()) throw new EOFException();
            pool[i] = in.readNBytes(length);
        }
        registry.readLoaders(in, pool);
        ClassLoader scriptLoader = null;
        if (!registry.coreCaches.isEmpty()) {
            for (ClassLoader loader : registry.loaders) {
                if (loader != null && loader.getClass().getName().equals(JANINO)) {
                    if (scriptLoader != null) throw new IOException("Ambiguous AI Tweaks script loader");
                    scriptLoader = loader;
                }
            }
        }
        int count = in.readInt();
        var progress = AfapAgent.overlay;
        if (progress != null) progress.classTotal = count;
        for (int i = 0; i < count; i++) {
            int host = in.readInt();
            Class<?> type;
            if (host == SYSTEM_PROXY) {
                Class<?>[] interfaces = new Class<?>[in.readInt()];
                for (int j = 0; j < interfaces.length; j++) interfaces[j] = registry.resolveClass(in.readInt());
                type = Proxy.newProxyInstance(ClassLoader.getSystemClassLoader(), interfaces,
                        (_, _, _) -> { throw new UnsupportedOperationException(); }).getClass();
            } else if (host >= 0) {
                Class<?> owner = registry.resolveClass(host);
                byte[] bytes = pool[in.readInt()];
                type = trustedLookup().in(owner).defineHiddenClass(bytes, true, NESTMATE, STRONG).lookupClass();
                LambdaCollector.remember(type, owner, bytes, false);
            } else {
                String name = in.readUTF();
                ClassLoader loader = registry.loader(in.readInt());
                int code = in.readInt();
                String location = in.readUTF();
                type = registry.defineOrLoad(loader, name, code < 0 ? null : pool[code],
                        location.isEmpty() ? null : url(location));
                if (type.getClassLoader() != loader) throw new IOException("Changed defining loader for " + name);
            }
            // classId records supertypes before their subclasses. Reuse those exact
            // classes for CoreLoader's script delegation until the heap is committed.
            if (scriptLoader != null
                    && (type.getClassLoader() == scriptLoader || type.getClassLoader() == scriptLoader.getParent())
                    && !type.getName().startsWith("com.genir.aitweaks.core.") && !type.isHidden()) {
                for (var cache : registry.coreCaches) cache.putIfAbsent(type.getName(), type);
            }
            if (registry.classId(type) != i) throw new IOException("Duplicate class " + type);
            if (progress != null && ((i & 31) == 31 || i + 1 == count)) progress.classes = i + 1;
        }
        if (in.available() != 0) throw new IOException("Trailing class data");
        return registry;
    }

    @SuppressWarnings("deprecation") // FR may supply file URLs containing literal spaces.
    private static URL url(String value) throws MalformedURLException { return new URL(value); }

    private void readLoaders(DataInputStream in, byte[][] pool) throws IOException, ReflectiveOperationException {
        if (base != in.readInt()) throw new IOException("Changed game loader chain");
        int count = in.readInt();
        for (int i = 1; i < count; i++) {
            String name = in.readUTF();
            if (i < base) {
                if (!loader(i).getClass().getName().equals(name)) throw new IOException("Changed loader " + name);
                continue;
            }
            ClassLoader parent = loader(in.readInt());
            Class<?> type = Class.forName(name, false, loader(in.readInt()));
            byte kind = in.readByte();
            ClassLoader result;
            if (kind == KIND_URL) {
                var urls = new URL[in.readInt()];
                for (int j = 0; j < urls.length; j++) urls[j] = url(in.readUTF());
                result = newUrlLoader(type.asSubclass(URLClassLoader.class), urls, parent);
                readLoaderRefs(in, type, result);
                seedTempMaps(type, result);
            } else if (kind == KIND_JANINO) {
                result = type.asSubclass(ClassLoader.class).getConstructor(ClassLoader.class).newInstance(parent);
                var cache = scripts(result);
                for (int j = in.readInt(); j > 0; j--) cache.put(in.readUTF(), pool[in.readInt()]);
            } else if (kind == KIND_LOADER) {
                result = newGenericLoader(type.asSubclass(ClassLoader.class), parent);
                readLoaderRefs(in, type, result);
                seedTempMaps(type, result);
            } else throw new IOException("Unknown loader kind " + kind + " for " + name);
            loaders.add(result);
        }
    }

    private void writeLoaderRefs(DataOutputStream out, ClassLoader loader, int selfId) throws IOException {
        var refs = new ArrayList<Map.Entry<Field, Integer>>();
        if (loader.getClass() != baseLoaderClass(loader.getClass())) {
            Unsafe u = Unsafe.getUnsafe();
            for (Field field : loaderFields(loader.getClass())) {
                var child = (ClassLoader) u.getReference(loader, u.objectFieldOffset(field));
                if (child != null) {
                    int childId = loaderId(child);
                    if (childId >= 0 && childId < selfId) refs.add(Map.entry(field, childId));
                }
            }
        }
        out.writeInt(refs.size());
        for (var ref : refs) {
            out.writeUTF(ref.getKey().getDeclaringClass().getName());
            out.writeUTF(ref.getKey().getName());
            out.writeUTF(ref.getKey().getType().descriptorString());
            out.writeInt(ref.getValue());
        }
    }

    private void readLoaderRefs(DataInputStream in, Class<?> type, ClassLoader result) throws IOException {
        Unsafe u = Unsafe.getUnsafe();
        for (int j = in.readInt(); j > 0; j--) {
            String owner = in.readUTF();
            String fieldName = in.readUTF();
            String fieldDesc = in.readUTF();
            ClassLoader child = loader(in.readInt());
            Field target = null;
            for (Field field : loaderFields(type)) {
                if (field.getDeclaringClass().getName().equals(owner)
                        && field.getName().equals(fieldName)
                        && field.getType().descriptorString().equals(fieldDesc)) {
                    if (target != null) throw new IOException("Ambiguous loader field " + owner + "." + fieldName);
                    target = field;
                }
            }
            if (target == null || !target.getType().isInstance(child))
                throw new IOException("Incompatible loader field " + owner + "." + fieldName);
            u.putReference(result, u.objectFieldOffset(target), child);
        }
    }

    // Pre-seed null Map fields on custom ClassLoader subclasses (e.g. AI Tweaks CoreLoader.cache)
    // so Unsafe.defineClass -> loadClass() does not NPE before HeapSnapshot restores real fields.
    private void seedTempMaps(Class<?> type, ClassLoader result) {
        Class<?> stop = baseLoaderClass(type);
        if (type == stop) return;
        Unsafe u = Unsafe.getUnsafe();
        for (Class<?> owner = type; owner != null && owner != stop; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                Class<?> ft = field.getType();
                if (ft != Map.class && ft != ConcurrentMap.class && ft != ConcurrentHashMap.class
                        && ft != HashMap.class && ft != LinkedHashMap.class) continue;
                long offset = u.objectFieldOffset(field);
                if (u.getReference(result, offset) != null) continue;
                Map<Object, Object> map = ft == LinkedHashMap.class ? new LinkedHashMap<>()
                        : ft == HashMap.class ? new HashMap<>() : new ConcurrentHashMap<>();
                u.putReference(result, offset, map);
                if (owner.getName().equals(AI_CORE) && field.getName().equals("cache")) coreCaches.add(map);
                tempMaps.computeIfAbsent(result, _ -> new ArrayList<>()).add(map);
            }
        }
    }

    private static ClassLoader newGenericLoader(Class<? extends ClassLoader> type, ClassLoader parent)
            throws ReflectiveOperationException {
        Class<?> baseType = baseLoaderClass(type);
        var baseCtor = baseType.getDeclaredConstructor(ClassLoader.class);
        return instantiate(type, baseCtor, parent);
    }

    // Subclasses such as AI Tweaks' BootstrapLoader/CoreLoader may lack a (URL[], ClassLoader) constructor.
    // Initialize URLClassLoader directly; HeapSnapshot restores any subclass-declared fields afterward.
    private static ClassLoader newUrlLoader(Class<? extends URLClassLoader> type, URL[] urls, ClassLoader parent)
            throws ReflectiveOperationException {
        if (type == URLClassLoader.class) return new URLClassLoader(urls, parent);
        var baseCtor = URLClassLoader.class.getDeclaredConstructor(URL[].class, ClassLoader.class);
        return instantiate(type, baseCtor, urls, parent);
    }

    private static ClassLoader instantiate(Class<?> type, Constructor<?> baseCtor, Object... args)
            throws ReflectiveOperationException {
        var factoryClass = Class.forName("jdk.internal.reflect.ReflectionFactory");
        var getFactory = factoryClass.getDeclaredMethod("getReflectionFactory");
        getFactory.setAccessible(true);
        var gen = factoryClass.getDeclaredMethod("generateConstructor", Class.class, Constructor.class);
        gen.setAccessible(true);
        var ctor = (Constructor<?>) gen.invoke(getFactory.invoke(null), type, baseCtor);
        return (ClassLoader) ctor.newInstance(args);
    }

    // privateLookupIn loses MODULE across mod loaders. Hidden nestmates require full privilege.
    static Lookup trustedLookup() throws ReflectiveOperationException {
        Field field = Lookup.class.getDeclaredField("IMPL_LOOKUP");
        Unsafe u = Unsafe.getUnsafe();
        return (Lookup) u.getReference(u.staticFieldBase(field), u.staticFieldOffset(field));
    }

    private static volatile Method findLoaded;

    private static Class<?> findLoaded(ClassLoader loader, String name) throws ReflectiveOperationException {
        Method m = findLoaded;
        if (m == null) {
            m = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            m.setAccessible(true);
            findLoaded = m;
        }
        return (Class<?>) m.invoke(loader, name);
    }

    public synchronized Class<?> defineOrLoad(ClassLoader loader, String name, byte[] code, URL source)
            throws ClassNotFoundException {
        Class<?> primitive = Class.forPrimitiveName(name);
        if (primitive != null) return primitive;
        if (code != null) {
            try {
                Class<?> existing = findLoaded(loader, name);
                if (existing != null) return existing;
            } catch (ReflectiveOperationException e) {
                throw new ClassNotFoundException(name, e);
            }
            var domain = domains.computeIfAbsent(source,
                    url -> new ProtectionDomain(new CodeSource(url, (Certificate[]) null), null));
            remember(loader, name, domain, code);
            Class<?> defined = Unsafe.getUnsafe().defineClass(name, code, 0, code.length, loader, domain);
            var maps = tempMaps.get(loader);
            if (maps != null) for (var map : maps) map.put(name, defined);
            return defined;
        }
        return Class.forName(name, false, loader);
    }
}
