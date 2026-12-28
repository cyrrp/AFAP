package io.github.cyrrp.afap;

import jdk.internal.misc.Unsafe;
import org.objectweb.asm.ClassReader;

import java.io.*;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.ref.*;
import java.lang.reflect.*;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Snapshot of explicitly selected static fields at a quiescent startup boundary.
 * IDs start at one. Each chunk has an allocation stream followed by its field stream.
 * The footer indexes both, plus just the maps whose keys need hashing in the new VM.
 */
public final class HeapSnapshot {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final int MAGIC = 0x41464803;
    private static final int CHUNK = 4096;
    private static final int ARRAY = -1, HASH = -2, LINKED = -3, IDENTITY = -4, WEAK = -5, CONCURRENT = -6;

    private HeapSnapshot() {}

    /** The classes already running at init entry keep their process-local initializers. */
    static Set<Class<?>> initialized(Instrumentation instrumentation) {
        Set<Class<?>> result = new HashSet<>();
        for (Class<?> type : instrumentation.getAllLoadedClasses()) {
            if (!type.isArray() && !type.isHidden() && type.getClassLoader() != null
                    && gameClass(type) && !U.shouldBeInitialized(type)) result.add(type);
        }
        return result;
    }

    static boolean isLauncherPrefs(Class<?> type) {
        if (!type.getName().startsWith("com.fs.starfarer.launcher.")) return false;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() == java.util.prefs.Preferences.class) return true;
        }
        return false;
    }

    private static boolean gameClass(Class<?> type) {
        String name = type.getName();
        if (name.startsWith("patchlib.")) return false;
        if (name.startsWith("com.fs."))
            return !name.startsWith("com.fs.state.") && !isLauncherPrefs(type)
                    && !name.startsWith("com.fs.starfarer.StarfarerLauncher")
                    && !name.equals("com.fs.graphics.L") && !name.equals("com.fs.graphics.util.GLListManager");
        if (name.startsWith("com.genir.renderer.")) return name.endsWith(".loading.ScriptStore")
                || name.equals("com.genir.renderer.overrides.loading.textures.DDSIntegration")
                || name.equals("com.genir.renderer.overrides.GameState");
        if (name.startsWith("kotlin.") || name.startsWith("kotlinx.") || name.startsWith("io.github.cyrrp.afap.")
                || name.startsWith("com.starsector.maptelemetry.") || name.startsWith("com.starsector.prepatcher.")
                || name.startsWith("org.objectweb.asm.") || name.startsWith("com.github.luben.zstd.")) return false;
        String loader = type.getClassLoader().getClass().getName();
        return type.getClassLoader() instanceof java.net.URLClassLoader || loader.endsWith("JaninoClassLoader")
                || loader.endsWith("ScriptClassLoader") || loader.endsWith("CoreLoader");
    }

    private static boolean keep(Slot field) {
        if (field.type.isPrimitive()) return false;
        Object value = U.getReference(field.base, field.offset);
        return switch (value) {
            case null -> false;
            case Thread t -> t != Thread.currentThread();
            case ThreadLocal<?> _ -> true;
            default -> value.getClass().getName().startsWith("org.lwjgl.opengl.")
                    || value.getClass().isHidden() && LambdaCollector.lookup(value.getClass()) == null;
        };
    }

    static void capture(ProfileStore store, Instrumentation instrumentation, Set<Class<?>> before)
            throws IOException, ReflectiveOperationException {
        capture(store, initialized(instrumentation), before);
    }

    static void capture(ProfileStore store, Set<Class<?>> initialized, Set<Class<?>> before)
            throws IOException, ReflectiveOperationException {
        var roots = new ArrayList<Slot>();
        roots.add(Slot.of(GpuSnapshot.textureRoot(), true));
        var frozen = new HashSet<Class<?>>();
        var prepared = new HashMap<Class<?>, byte[]>();
        int kept = 0, reinit = 0;
        for (Class<?> type : initialized) {
            boolean live = before.contains(type) || type.getName().startsWith("com.genir.renderer.");
            if (live && Enum.class.isAssignableFrom(type)) continue;
            var statics = staticFields(type);
            var fields = statics.slots;
            if (fields.stream().anyMatch(f -> f.type.getName().startsWith("java.lang.invoke."))) {
                reinit++;
                continue;
            }
            if (fields.stream().anyMatch(HeapSnapshot::keep)) live = true;
            if (!live) {
                frozen.add(type);
                // Transforming at defineClass can trigger verification of unrelated method
                // bodies with missing dependencies. Store the frozen copy in this snapshot.
                if (statics.definition != null) {
                    byte[] code = BytecodeHooks.freezeOnly(new ClassReader(statics.definition));
                    if (code != null) prepared.put(type, code);
                }
            }
            for (Slot field : fields) {
                if (keep(field)) {
                    kept++;
                    continue;
                }
                if (live && Modifier.isFinal(field.modifiers)
                        && (field.type.isPrimitive() || field.type == String.class)) continue;
                roots.add(field);
            }
        }
        var registry = new LoaderRegistry(ClassLoader.getSystemClassLoader());
        PatchLibBridge.registerLoaders(registry);
        prepared.keySet().forEach(registry::classId);
        var writer = new Writer(registry, frozen);
        store.writeBlob("heap", out -> writer.encode(out, roots));
        PatchLibBridge.capture(store, registry, writer.ids);
        registry.capture(store, prepared);
        var names = frozen.stream().map(c -> c.getName().replace('.', '/')).sorted().toList();
        store.writeBlob("frozen", String.join("\n", names).getBytes(StandardCharsets.UTF_8));
        // There is no null/omit encoding. Any unsupported reachable object aborts publication.
        AfapAgent.log("heap objects=" + (writer.graph.size() - 1) + " roots=" + roots.size()
                + " frozen=" + frozen.size() + " reinit=" + reinit + " keep=" + kept + " omit=0"
                + " methodHandles=" + writer.methodHandles + " varHandles=" + writer.varHandles);
    }

    static Set<String> frozen(ProfileStore store) throws IOException {
        return Set.copyOf(new String(store.readBlob("frozen"), StandardCharsets.UTF_8).lines().toList());
    }

    static List<FutureTask<?>> restore(byte[] data, LoaderRegistry registry) throws IOException, ReflectiveOperationException {
        return new Reader(registry, data).restore(null);
    }

    static void startVersionChecks(List<FutureTask<?>> checks) {
        for (var check : checks) Thread.ofPlatform().daemon().name("Thread-VC-Main").start(check);
        if (!checks.isEmpty()) AfapAgent.log("Restarted background version checks=" + checks.size());
    }

    public static void capture(ProfileStore store, LoaderRegistry registry, Field... roots)
            throws IOException, ReflectiveOperationException {
        var writer = new Writer(registry, Set.of());
        var slots = new ArrayList<Slot>(roots.length);
        for (Field field : roots) slots.add(Slot.of(field, true));
        store.writeBlob("heap", out -> writer.encode(out, slots));
        registry.capture(store);
    }

    public static void restore(ProfileStore store, LoaderRegistry registry, Field... roots)
            throws IOException, ReflectiveOperationException {
        try {
            startVersionChecks(new Reader(registry, store.readBlob("heap")).restore(roots));
        } catch (IndexOutOfBoundsException | IllegalArgumentException | NegativeArraySizeException e) {
            throw new IOException("Invalid snapshot", e);
        }
    }

    private static DataInputStream input(byte[] data, int start, int end) throws IOException {
        if (start < 0 || start > end || end > data.length) throw new IOException("Invalid chunk bounds");
        return new DataInputStream(new ByteArrayInputStream(data, start, end - start));
    }

    private static void exhausted(DataInputStream in) throws IOException {
        if (in.available() != 0) throw new IOException("Unexpected trailing data");
    }

    private record StaticFields(List<Slot> slots, byte[] definition) {}

    // Never use a classpath resource here. It might belong to another copy of the mod.
    static ClassModel recordedModel(Class<?> owner, NoClassDefFoundError missing) {
        byte[] bytes = LoaderRegistry.definition(owner);
        if (bytes == null) throw missing;
        var model = ClassFile.of().parse(bytes);
        if (!model.thisClass().asInternalName().equals(owner.getName().replace('.', '/'))) throw missing;
        return model;
    }

    private static StaticFields staticFields(Class<?> owner) throws IOException, ReflectiveOperationException {
        var slots = new ArrayList<Slot>();
        Field[] fields;
        try {
            fields = owner.getDeclaredFields();
        } catch (NoClassDefFoundError missing) {
            var model = recordedModel(owner, missing);
            var lookup = LoaderRegistry.trustedLookup().in(owner);
            for (var field : model.fields()) {
                if (!Modifier.isStatic(field.flags().flagsMask())) continue;
                Class<?> type = field.fieldTypeSymbol().resolveConstantDesc(lookup);
                slots.add(Slot.link(owner, field.fieldName().stringValue(), type));
            }
            AfapAgent.log("Static field fallback " + owner.getName() + " statics=" + slots.size()
                    + " missing=" + missing.getMessage());
            return new StaticFields(slots, LoaderRegistry.definition(owner));
        }
        for (Field field : fields) {
            if (Modifier.isStatic(field.getModifiers())) slots.add(Slot.of(field, true));
        }
        return new StaticFields(slots, null);
    }

    // Offsets always come from the running VM, never the file. Compare the complete
    // declaration, including shadowed fields and defining loaders, before allocation.
    private record Slot(Class<?> owner, String name, Class<?> type, int modifiers, long offset, Object base, char kind) {
        private Slot(Class<?> owner, String name, Class<?> type, int modifiers, long offset, Object base) {
            this(owner, name, type, modifiers, offset, base, type.isPrimitive() ? type.descriptorString().charAt(0) : 'L');
        }

        @Override public String toString() { return owner.getName() + "." + name; }

        static Slot restored(Class<?> owner, String name, Class<?> type) throws IOException, ReflectiveOperationException {
            Field[] fields;
            try {
                fields = owner.getDeclaredFields();
            } catch (NoClassDefFoundError missing) {
                return link(owner, name, type);
            }
            for (Field field : fields) {
                if (field.getName().equals(name) && field.getType() == type) return of(field, true);
            }
            throw new NoSuchFieldException(owner.getName() + "." + name);
        }

        // Resolve just this static through the VM. Never derive an Unsafe offset from classfile order.
        static Slot link(Class<?> owner, String name, Class<?> type) throws IOException, ReflectiveOperationException {
            var lookup = LoaderRegistry.trustedLookup();
            var getter = lookup.findStaticGetter(owner, name, type);
            var info = lookup.revealDirect(getter);
            if (info.getDeclaringClass() != owner || getter.type().returnType() != type)
                throw new IOException("Changed static " + owner.getName() + "." + name);
            U.ensureClassInitialized(owner);
            Class<?> member = Class.forName("java.lang.invoke.MemberName");
            Class<?> natives = Class.forName("java.lang.invoke.MethodHandleNatives");
            var resolve = lookup.findVirtual(MethodHandle.class, "internalMemberName", MethodType.methodType(member));
            var base = lookup.findStatic(natives, "staticFieldBase", MethodType.methodType(Object.class, member));
            var offset = lookup.findStatic(natives, "staticFieldOffset", MethodType.methodType(long.class, member));
            try {
                Object field = resolve.invoke(getter);
                Object target = base.invoke(field);
                long address = (long) offset.invoke(field);
                if (target != owner || address < 0) throw new IOException("Invalid static " + owner.getName() + "." + name);
                return new Slot(owner, name, type, info.getModifiers(), address, target);
            } catch (Error error) {
                throw error;
            } catch (Throwable failure) {
                throw new IOException("Cannot link " + owner.getName() + "." + name, failure);
            }
        }

        static Slot of(Field field, boolean root) throws IOException {
            if (Modifier.isStatic(field.getModifiers()) != root) throw new IOException("Wrong scope " + field);
            if (root) U.ensureClassInitialized(field.getDeclaringClass());
            long offset = root ? U.staticFieldOffset(field) : U.objectFieldOffset(field);
            if (offset < 0) throw new IOException("Invalid offset " + field);
            return new Slot(field.getDeclaringClass(), field.getName(), field.getType(), field.getModifiers(),
                    offset, root ? U.staticFieldBase(field) : null);
        }

        void describe(DataOutputStream out, LoaderRegistry registry) throws IOException {
            out.writeInt(registry.classId(owner));
            out.writeUTF(name);
            out.writeInt(registry.classId(type));
            out.writeByte(kind);
        }

        void validate(DataInputStream in, LoaderRegistry registry) throws IOException {
            if (registry.resolveClass(in.readInt()) != owner
                    || !in.readUTF().equals(name) || registry.resolveClass(in.readInt()) != type
                    || in.readByte() != kind) throw new IOException("Schema mismatch at " + this);
        }

        void write(DataOutputStream out, Object target, Writer graph) throws IOException {
            switch (kind) {
                case 'N' -> {
                    if (U.getReference(target, offset) != null)
                        throw new IOException("Non-null field with missing type " + this);
                    out.writeInt(0);
                }
                case 'L' -> {
                    // FR creates its file loader on a temporary startup thread.
                    boolean main = name.equals("mainThread") && type == Thread.class
                            && owner.getName().equals("com.fs.util.C");
                    out.writeInt(graph.id(main ? Thread.currentThread() : U.getReference(target, offset)));
                }
                case 'Z', 'B' -> out.writeByte(U.getByte(target, offset));
                case 'S', 'C' -> out.writeShort(U.getShort(target, offset));
                case 'I', 'F' -> out.writeInt(U.getInt(target, offset));
                case 'J', 'D' -> out.writeLong(U.getLong(target, offset));
                default -> throw new IOException("Unknown field " + this);
            }
        }

        Object read(DataInputStream in, Reader graph) throws IOException {
            return switch (kind) {
                case 'N' -> {
                    if (in.readInt() != 0) throw new IOException("Expected null at " + this);
                    yield null;
                }
                case 'L' -> {
                    Object value = graph.object(in.readInt());
                    if (value != null && !type.isInstance(value))
                        throw new IOException("Incompatible reference at " + this);
                    yield value;
                }
                case 'Z', 'B' -> in.readByte();
                case 'S', 'C' -> in.readShort();
                case 'I', 'F' -> in.readInt();
                case 'J', 'D' -> in.readLong();
                default -> throw new IOException("Unknown field " + this);
            };
        }

        void set(Object target, Object value) {
            switch (kind) {
                case 'N' -> { /* Freshly allocated objects already have a null reference. */ }
                case 'L' -> U.putReference(target, offset, value);
                case 'Z', 'B' -> U.putByte(target, offset, (byte) value);
                case 'S', 'C' -> U.putShort(target, offset, (short) value);
                case 'I', 'F' -> U.putInt(target, offset, (int) value);
                case 'J', 'D' -> U.putLong(target, offset, (long) value);
                default -> throw new AssertionError(kind);
            }
        }
    }

    private static Slot[] layout(Class<?> type) throws IOException, ReflectiveOperationException {
        return layout(type, null);
    }

    private static Slot[] layout(Class<?> type, Class<?> stop) throws IOException, ReflectiveOperationException {
        List<Slot> fields = new ArrayList<>();
        for (Class<?> owner = type; owner != null && owner != stop; owner = owner.getSuperclass()) {
            Field[] declared;
            try {
                declared = owner.getDeclaredFields();
            } catch (NoClassDefFoundError missing) {
                if (stop != null) throw missing; // Custom loader objects are not freshly allocated here.
                instanceFields(owner, missing, fields);
                continue;
            }
            for (Field field : declared) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                // The VM-wide bundle cache belongs to the new process. keySet is a LazyConstant.
                if (owner == ResourceBundle.class && field.getName().equals("cacheKey")) continue;
                if (owner == Throwable.class && field.getName().equals("backtrace")) continue;
                fields.add(Slot.of(field, false));
            }
        }
        fields.sort(Comparator.comparing((Slot s) -> s.owner.getName())
                .thenComparing(s -> s.name));
        return fields.toArray(Slot[]::new);
    }

    private static void instanceFields(Class<?> owner, NoClassDefFoundError missing, List<Slot> slots)
            throws IOException, ReflectiveOperationException {
        var model = recordedModel(owner, missing);
        var names = new HashSet<String>();
        // The VM's offset lookup takes a name only, whereas JVM bytecode allows
        // several fields with the same name and different descriptors.
        for (var field : model.fields()) {
            if (!names.add(field.fieldName().stringValue())) throw missing;
        }
        var lookup = LoaderRegistry.trustedLookup().in(owner);
        for (var field : model.fields()) {
            int modifiers = field.flags().flagsMask();
            if (Modifier.isStatic(modifiers)) continue;
            String name = field.fieldName().stringValue();
            long offset = U.objectFieldOffset(owner, name);
            if (offset < 0) throw new IOException("Invalid offset " + owner.getName() + "." + name);
            Class<?> type;
            try {
                type = field.fieldTypeSymbol().resolveConstantDesc(lookup);
            } catch (ClassNotFoundException absent) {
                String descriptor = field.fieldType().stringValue();
                if (!descriptor.startsWith("L") && !descriptor.startsWith("[")) throw absent;
                // Include the unresolved descriptor in the schema. Every instance
                // must independently prove that this field contains no object.
                var slot = new Slot(owner, name + ":" + descriptor, Object.class, modifiers, offset, null, 'N');
                slots.add(slot);
                AfapAgent.log("Instance field fallback " + slot + " requires null");
                continue;
            }
            if (lookup.revealDirect(lookup.findGetter(owner, name, type)).getDeclaringClass() != owner)
                throw new IOException("Changed field " + owner.getName() + "." + name);
            slots.add(new Slot(owner, name, type, modifiers, offset, null));
        }
    }

    private static final class Writer {
        // Share one wait budget across all asynchronous work reachable from the snapshot.
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        final LoaderRegistry registry;
        final IdentityHashMap<Object, Integer> ids = new IdentityHashMap<>();
        final List<Object> graph = new ArrayList<>();
        final Map<Class<?>, Slot[]> layouts = new LinkedHashMap<>();
        final List<Integer> weak = new ArrayList<>();
        final Map<Class<?>, Slot[]> loaderLayouts = new LinkedHashMap<>();
        final List<Integer> customLoaders = new ArrayList<>();
        final ByteArrayOutputStream loaderBytes = new ByteArrayOutputStream();
        final DataOutputStream loaderValues = new DataOutputStream(loaderBytes);
        final ByteArrayOutputStream mapBytes = new Body();
        final DataOutputStream maps = new DataOutputStream(mapBytes);
        int scannedLoaders, methodHandles, varHandles;

        // Field and map streams belong only to this synchronous traversal.
        private static final class Body extends ByteArrayOutputStream {
            @Override public void write(byte[] data, int offset, int len) {
                if (len > buf.length - count) {
                    super.write(data, offset, len);
                    return;
                }
                System.arraycopy(data, offset, buf, count, len);
                count += len;
            }
        }

        final Set<Class<?>> frozen;
        final byte[] chars = new byte[8192];
        final java.util.function.ToIntFunction<Object> objectId = this::id;

        Writer(LoaderRegistry registry, Set<Class<?>> frozen) {
            this.frozen = frozen;
            this.registry = registry;
            this.scannedLoaders = registry.baseLoaderCount();
            graph.add(null);
            ids.put(null, 0);
        }

        private void drainLoaders() throws IOException, ReflectiveOperationException {
            while (scannedLoaders < registry.loaderCount()) {
                int id = scannedLoaders++;
                ClassLoader loader = registry.loader(id);
                Class<?> type = loader.getClass();
                Class<?> stop = LoaderRegistry.baseLoaderClass(type);
                if (type == stop || type.getName().endsWith("MultiThreadedJaninoClassLoader")) continue;
                Slot[] slots = loaderLayouts.get(type);
                if (slots == null) {
                    slots = layout(type, stop);
                    if (slots.length == 0) continue;
                    loaderLayouts.put(type, slots);
                    for (var slot : slots) {
                        registry.classId(slot.owner);
                        registry.classId(slot.type);
                    }
                }
                customLoaders.add(id);
                for (var slot : slots) slot.write(loaderValues, loader, this);
            }
        }

        int id(Object value) {
            Integer id = ids.get(value);
            if (id != null) return id;
            int next = graph.size();
            graph.add(value);
            ids.put(value, next);
            return next;
        }

        void encode(DataOutputStream bytes, List<Slot> roots) throws IOException, ReflectiveOperationException {
            var footer = new ByteArrayOutputStream();
            var meta = new DataOutputStream(footer);
            meta.writeInt(MAGIC);
            meta.writeInt(roots.size());
            for (Slot slot : roots) slot.describe(meta, registry);
            var values = new ByteArrayOutputStream();
            var rootValues = new DataOutputStream(values);
            for (Slot slot : roots) slot.write(rootValues, slot.base, this);

            // DataOutputStream counts uncompressed bytes, including each chunk's field stream.
            var body = new Body();
            var fields = new DataOutputStream(body);
            var offsets = new ArrayList<Integer>();
            drainLoaders();
            for (int first = 1; first < graph.size(); first += CHUNK) {
                offsets.add(bytes.size());
                body.reset();
                for (int i = first; i < first + CHUNK; i++) {
                    if (i == graph.size()) drainLoaders();
                    if (i == graph.size()) break;
                    writeObject(i, graph.get(i), bytes, fields);
                }
                drainLoaders();
                offsets.add(bytes.size());
                body.writeTo(bytes);
            }
            offsets.add(bytes.size());
            meta.writeInt(layouts.size());
            for (var entry : layouts.entrySet()) {
                meta.writeInt(registry.classId(entry.getKey()));
                meta.writeInt(entry.getValue().length);
                for (Slot slot : entry.getValue()) slot.describe(meta, registry);
            }
            meta.writeInt(loaderLayouts.size());
            for (var entry : loaderLayouts.entrySet()) {
                meta.writeInt(registry.classId(entry.getKey()));
                meta.writeInt(entry.getValue().length);
                for (Slot slot : entry.getValue()) slot.describe(meta, registry);
            }
            meta.writeInt(customLoaders.size());
            for (int id : customLoaders) meta.writeInt(id);
            meta.writeInt(graph.size() - 1);
            for (int offset : offsets) meta.writeInt(offset);
            for (int i : weak) writeEntries(i, (Map<?, ?>) graph.get(i), true);
            maps.writeInt(0);
            int start = bytes.size();
            footer.writeTo(bytes);
            mapBytes.writeTo(bytes);
            loaderBytes.writeTo(bytes);
            values.writeTo(bytes);
            bytes.writeInt(start);
        }

        private void writeObject(int index, Object value, DataOutputStream out, DataOutputStream fields)
                throws IOException, ReflectiveOperationException {
            Class<?> type = value.getClass();
            var handle = PatchLibBridge.checkObject(value);
            if (handle != null) {
                handle.write(out, registry);
                if (value instanceof java.lang.invoke.MethodHandle) methodHandles++;
                else varHandles++;
            } else if (type.isArray()) {
                out.writeInt(ARRAY);
                out.writeInt(registry.classId(type));
                out.writeInt(Array.getLength(value));
                if (value instanceof Object[] array) {
                    for (Object element : array) fields.writeInt(id(element));
                } else SemanticCodecs.writeArray(out, value);
            } else if (type == WeakHashMap.class) {
                out.writeInt(WEAK);
                weak.add(index);
            } else if (type == HashMap.class || type == IdentityHashMap.class || type == LinkedHashMap.class
                    || type == ConcurrentHashMap.class) {
                out.writeInt(type == HashMap.class ? HASH : type == LinkedHashMap.class ? LINKED
                        : type == ConcurrentHashMap.class ? CONCURRENT : IDENTITY);
                var map = (Map<?, ?>) value;
                out.writeInt(map.size());
                if (type == LinkedHashMap.class)
                    out.writeBoolean(U.getBoolean(value, U.objectFieldOffset(type, "accessOrder")));
                writeEntries(index, map, false);
            } else {
                // A frozen enum's constants are graph objects. Its values() table does not exist yet.
                Class<?> owner = value instanceof Enum<?> e ? e.getDeclaringClass() : type;
                boolean raw = frozen.contains(owner) && !(value instanceof ClassLoader)
                        && !(value instanceof Reference<?>) && !(value instanceof ReferenceQueue<?>);
                if (!raw && SemanticCodecs.write(out, value, registry, objectId, deadline, chars)) return;
                Slot[] slots = layouts.get(type);
                if (slots == null) {
                    slots = layout(type);
                    layouts.put(type, slots);
                    for (var slot : slots) {
                        registry.classId(slot.owner);
                        registry.classId(slot.type);
                    }
                }
                out.writeInt(registry.classId(type));
                for (var slot : slots) slot.write(fields, value, this);
            }
        }

        // A weak map must never promote an otherwise unreachable key or value.
        private void writeEntries(int index, Map<?, ?> map, boolean onlyLive) throws IOException {
            maps.writeInt(index);
            for (var entry : map.entrySet()) {
                Object key = entry.getKey(), value = entry.getValue();
                if (onlyLive && !ids.containsKey(key)) continue;
                if (onlyLive && !ids.containsKey(value)) {
                    if (value.getClass() != Object.class || key == null
                            || !key.getClass().getName().equals("com.fs.starfarer.campaign.CampaignEngine")) continue;
                    maps.writeInt(id(key));
                    maps.writeInt(-1); // Presence marker in CampaignEngine.allInstances.
                    continue;
                }
                maps.writeInt(id(key));
                maps.writeInt(id(value));
            }
            maps.writeInt(-1);
        }
    }

    private static final class Reader {
        final LoaderRegistry registry;
        final byte[] data;
        final Map<Class<?>, Slot[]> layouts = new IdentityHashMap<>();
        final List<Integer> references = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> checks = Collections.synchronizedList(new ArrayList<>());
        final List<Runnable> completions = Collections.synchronizedList(new ArrayList<>());
        final List<HashMap<?, ?>> inheritedMaps = Collections.synchronizedList(new ArrayList<>());
        final Thread main = Thread.currentThread();
        Object[] graph;
        int[] offsets;
        int[][] targets;

        Reader(LoaderRegistry registry, byte[] data) {
            this.registry = registry;
            this.data = data;
        }

        Object object(int id) throws IOException {
            if (id < 0 || id >= graph.length) throw new IOException("Invalid object ID " + id);
            return graph[id];
        }

        List<FutureTask<?>> restore(Field[] roots) throws IOException, ReflectiveOperationException {
            int end = data.length - 4;
            int footer = ByteBuffer.wrap(data).getInt(end);
            var in = input(data, footer, end);
            if (in.readInt() != MAGIC) throw new IOException("Invalid heap header");
            int rootCount = in.readInt();
            if (rootCount < 0 || rootCount > in.available() / 11 || roots != null && roots.length != rootCount)
                throw new IOException("Invalid root count");
            Slot[] statics = new Slot[rootCount];
            for (int i = 0; i < rootCount; i++) {
                if (roots != null) {
                    statics[i] = Slot.of(roots[i], true);
                    statics[i].validate(in, registry);
                    continue;
                }
                Class<?> owner = registry.resolveClass(in.readInt());
                String name = in.readUTF();
                Class<?> type = registry.resolveClass(in.readInt());
                statics[i] = Slot.restored(owner, name, type);
                if (in.readByte() != statics[i].kind) throw new IOException("Changed static " + statics[i]);
            }
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                Class<?> type = registry.resolveClass(in.readInt());
                Slot[] slots = layout(type);
                if (slots.length != in.readInt()) throw new IOException("Changed layout " + type);
                for (var slot : slots) slot.validate(in, registry);
                layouts.put(type, slots);
            }
            var loaderLayouts = new IdentityHashMap<Class<?>, Slot[]>();
            int loaderLayoutCount = in.readInt();
            for (int i = 0; i < loaderLayoutCount; i++) {
                Class<?> type = registry.resolveClass(in.readInt());
                Slot[] slots = layout(type, LoaderRegistry.baseLoaderClass(type));
                if (slots.length != in.readInt()) throw new IOException("Changed loader layout " + type);
                for (var slot : slots) slot.validate(in, registry);
                loaderLayouts.put(type, slots);
            }
            int customLoaderCount = in.readInt();
            if (customLoaderCount < 0 || customLoaderCount > registry.loaderCount())
                throw new IOException("Invalid custom loader count");
            int[] customLoaders = new int[customLoaderCount];
            for (int i = 0; i < customLoaderCount; i++) customLoaders[i] = in.readInt();
            int size = in.readInt();
            if (size < 0 || size > footer / 4) throw new IOException("Invalid graph size");
            graph = new Object[size + 1];
            var progress = AfapAgent.overlay;
            if (progress != null) progress.heapTotal = size;
            int chunks = Math.ceilDiv(size, CHUNK);
            targets = new int[chunks][];
            offsets = new int[chunks * 2 + 1];
            for (int i = 0; i < offsets.length; i++) {
                offsets[i] = in.readInt();
                if (i > 0 && offsets[i] < offsets[i - 1]) throw new IOException("Unordered chunk offsets");
            }
            if (offsets[0] != 0 || offsets[chunks * 2] != footer) throw new IOException("Bad heap bounds");
            parallel(chunks, true);
            // Install the future identity before resolving references. Don't run
            // mod code until its fields, static roots and startup hooks are ready.
            var pending = new ArrayList<FutureTask<?>>();
            for (int id : checks) {
                var check = ((SemanticCodecs.PendingCheck) graph[id]).resolve(graph);
                graph[id] = check;
                pending.add(check);
            }
            for (int id : references) SemanticCodecs.PendingReference.resolve(graph, id);
            parallel(chunks, false);
            completions.forEach(Runnable::run);
            readMaps(in);
            for (var map : inheritedMaps) rehash(map);

            // Commit only after every loader field and root value has passed validation.
            var loaderTargets = new ClassLoader[customLoaderCount];
            var loaderSlots = new Slot[customLoaderCount][];
            var loaderFieldValues = new Object[customLoaderCount][];
            for (int i = 0; i < customLoaderCount; i++) {
                ClassLoader loader = registry.loader(customLoaders[i]);
                Slot[] slots = loaderLayouts.get(loader.getClass());
                if (slots == null) throw new IOException("Missing loader layout " + loader.getClass());
                loaderTargets[i] = loader;
                loaderSlots[i] = slots;
                loaderFieldValues[i] = new Object[slots.length];
                for (int j = 0; j < slots.length; j++) loaderFieldValues[i][j] = slots[j].read(in, this);
            }
            Object[] values = new Object[rootCount];
            for (int i = 0; i < rootCount; i++) values[i] = statics[i].read(in, this);
            exhausted(in);
            for (int i = 0; i < customLoaderCount; i++) {
                for (int j = 0; j < loaderSlots[i].length; j++)
                    loaderSlots[i][j].set(loaderTargets[i], loaderFieldValues[i][j]);
            }
            for (int i = 0; i < rootCount; i++) statics[i].set(statics[i].base, values[i]);
            U.fullFence();
            return pending;
        }

        private void parallel(int chunks, boolean allocate) throws IOException {
            var progress = AfapAgent.overlay;
            try {
                IntStream.range(0, chunks).parallel().forEach(chunk -> {
                    int start = 2 * chunk + (allocate ? 0 : 1);
                    int first = 1 + chunk * CHUNK, limit = Math.min(first + CHUNK, graph.length);
                    try {
                        var in = input(data, offsets[start], offsets[start + 1]);
                        if (allocate) {
                            // Only newly allocated instances and arrays can be field targets.
                            // A profile cannot redirect a write to a canonical or live VM object.
                            int[] writable = new int[limit - first];
                            int count = 0;
                            for (int i = first; i < limit; i++) {
                                int tag = in.readInt();
                                graph[i] = allocate(tag, in);
                                if (graph[i] instanceof SemanticCodecs.PendingReference) references.add(i);
                                if (graph[i] instanceof SemanticCodecs.PendingCheck) checks.add(i);
                                if (tag >= 0 || graph[i] instanceof Object[]) writable[count++] = i;
                            }
                            targets[chunk] = Arrays.copyOf(writable, count);
                        } else {
                            for (int id : targets[chunk]) fill(in, graph[id]);
                        }
                        exhausted(in);
                        if (progress != null) progress.heapWork.addAndGet(limit - first);
                    } catch (IOException | ReflectiveOperationException e) {
                        throw new UncheckedIOException(new IOException("Heap chunk " + chunk, e));
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        }

        private Object allocate(int tag, DataInputStream in) throws IOException, ReflectiveOperationException {
            if (tag >= 0) {
                Class<?> type = registry.resolveClass(tag);
                if (!layouts.containsKey(type)) throw new IOException("Unknown layout " + type);
                Object value = U.allocateInstance(type);
                // Double-brace initializers in mod hull effects create subclasses
                // with captured fields. Their raw tables still hash enum keys by
                // identity in the old VM. Avoid invoking custom map overrides.
                if (value instanceof HashMap<?, ?> map && type.getSuperclass() == HashMap.class
                        && type.getDeclaredMethods().length == 0) inheritedMaps.add(map);
                return value;
            }
            return switch (tag) {
                case ARRAY -> {
                    Class<?> type = registry.resolveClass(in.readInt());
                    int length = in.readInt();
                    if (!type.isArray() || length < 0) throw new IOException("Bad array");
                    boolean primitive = type.componentType().isPrimitive();
                    int bound = primitive ? in.available() / U.arrayIndexScale(type) : data.length / 4;
                    if (length > bound) throw new IOException("Bad array size");
                    Object array = Array.newInstance(type.componentType(), length);
                    if (primitive) SemanticCodecs.readArray(in, array);
                    yield array;
                }
                case HASH -> HashMap.newHashMap(in.readInt());
                case LINKED -> new LinkedHashMap<>(in.readInt(), 0.75f, in.readBoolean());
                case IDENTITY -> new IdentityHashMap<>(in.readInt());
                case CONCURRENT -> new ConcurrentHashMap<>(in.readInt());
                case WEAK -> new WeakHashMap<>();
                default -> SemanticCodecs.read(tag, in, registry, graph, completions, main);
            };
        }

        private static <K, V> void rehash(HashMap<K, V> map) {
            if (map.isEmpty()) return;
            var entries = new LinkedHashMap<>(map);
            map.clear();
            map.putAll(entries);
        }

        private void fill(DataInputStream in, Object target) throws IOException {
            if (target instanceof Object[] array) {
                for (int i = 0; i < array.length; i++) {
                    Object value = object(in.readInt());
                    if (value != null && !target.getClass().componentType().isInstance(value))
                        throw new IOException("Incompatible array element " + i);
                    array[i] = value;
                }
            } else {
                Slot[] slots = layouts.get(target.getClass());
                if (slots == null) throw new IOException("Unexpected field target");
                for (Slot slot : slots) slot.set(target, slot.read(in, this));
            }
        }

        @SuppressWarnings("unchecked")
        private void readMaps(DataInputStream in) throws IOException {
            for (int id; (id = in.readInt()) != 0;) {
                Object target = object(id);
                if (!(target instanceof HashMap || target instanceof IdentityHashMap || target instanceof WeakHashMap
                        || target instanceof ConcurrentHashMap))
                    throw new IOException("Invalid map ID " + id);
                Map<Object, Object> map = (Map<Object, Object>) target;
                for (int key; (key = in.readInt()) != -1;) {
                    int value = in.readInt();
                    map.put(object(key), value == -1 && target instanceof WeakHashMap ? new Object() : object(value));
                }
            }
        }
    }
}
