package io.github.cyrrp.afap;

import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntUnaryOperator;
import java.util.jar.*;

import static io.github.cyrrp.afap.ProfileStore.Kind.*;

public final class AfapCoreTest {
    private static final ClassLoader GAME = AfapCoreTest.class.getClassLoader();
    private static final List<String> FLAGS = List.of("-javaagent:fr.jar", "-javaagent:prepatcher.jar");
    private static State state;
    private static int version;
    private static String label;

    public static void main(String[] args) throws Exception {
        if (!AfapCoreTest.class.desiredAssertionStatus()) throw new AssertionError("Tests require -ea");
        System.clearProperty("afap.gameDir");
        System.clearProperty("afap.cacheDir");
        System.out.println("AFAP on " + Runtime.version());
        Path dir = Files.createTempDirectory("afap-test-");
        try {
            var config = fixture(dir);
            profiles(config);
            loaders(config);
            futures();
            heap(config);
            System.out.println("PASS all AFAP core tests");
        } finally {
            try (var files = Files.walk(dir)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static AfapConfig fixture(Path game) throws Exception {
        Path afap = Files.createDirectories(game.resolve("mods/AFAP"));
        Path mod = Files.createDirectories(game.resolve("mods/Demo Mod"));
        Files.writeString(mod.resolve("mod_info.json"), "{\"id\":\"demo\"}");
        Path duplicate = Files.createDirectories(game.resolve("mods/Duplicate"));
        Files.copy(mod.resolve("mod_info.json"), duplicate.resolve("mod_info.json"));
        Files.writeString(mod.resolve("asset.txt"), "A");
        Files.writeString(game.resolve("mods/enabled_mods.json"), "{\"enabledMods\":[\"demo\"]}");
        Path core = Files.createDirectories(game.resolve("starsector-core"));
        Files.writeString(core.resolve("fr.vmparams"), "-javaagent:fr.jar");
        Files.writeString(core.resolve("vmparams"), "-Xmx4g");
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (var jar = new JarOutputStream(Files.newOutputStream(core.resolve("fr.jar")), manifest)) {
            jar.putNextEntry(new JarEntry("sample"));
            jar.write(7);
        }
        AfapConfig defaults = AfapConfig.load(afap);
        assert defaults.gameDir().equals(game) && defaults.enabled() && defaults.compressionLevel() == 1;
        assert defaults.cacheDir().equals(afap.resolve("cache"));
        Files.writeString(afap.resolve("afap.properties"), "cacheDir=../../cache\nverboseLog=true\n");
        System.setProperty("afap.forceRebuild", "true");
        try {
            var config = AfapConfig.load(afap);
            assert config.cacheDir().equals(game.resolve("cache")) && config.verboseLog() && config.forceRebuild();
        } finally {
            System.clearProperty("afap.forceRebuild");
        }
        System.out.println("PASS configuration and overrides");
        return AfapConfig.load(afap);
    }

    private static void profiles(AfapConfig config) throws Exception {
        Files.createDirectories(config.gameDir().resolve("mikohime/windows"));
        String fingerprint = ProfileStore.fingerprint(config, FLAGS);
        assert !fingerprint.equals(ProfileStore.fingerprint(config, FLAGS.reversed()));
        assert fingerprint.equals(ProfileStore.fingerprint(config, FLAGS));
        for (String file : List.of("mods/Demo Mod/asset.txt", "mods/Duplicate/mod_info.json", "mods/AFAP/afap.properties",
                "starsector-core/vmparams", "starsector-core/fr.vmparams", "mods/enabled_mods.json",
                "Miko_Simple.txt", "mikohime/windows/OpenAL64.dll", "mikohime/miko_jxp.properties")) {
            Files.writeString(config.gameDir().resolve(file), " ", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            String next = ProfileStore.fingerprint(config, FLAGS);
            assert !next.equals(fingerprint) : file;
            fingerprint = next;
        }
        Path common = Files.createDirectories(config.gameDir().resolve("saves/common"));
        Path luna = Files.createDirectories(common.resolve("LunaSettings"));
        Files.writeString(common.resolve("magic_achievements.json.data"), "{\"count\":1}");
        assert fingerprint.equals(ProfileStore.fingerprint(config, FLAGS));
        Files.writeString(luna.resolve("demo.json.data"), "{\"enabled\":true}");
        String withLuna = ProfileStore.fingerprint(config, FLAGS);
        assert !withLuna.equals(fingerprint);
        Files.writeString(luna.resolve("demo.json.data"), "{\"enabled\":false}");
        String editedLuna = ProfileStore.fingerprint(config, FLAGS);
        assert !editedLuna.equals(withLuna);
        fingerprint = editedLuna;
        Files.writeString(config.gameDir().resolve("mods/enabled_mods.json"), "{\"enabledMods\":[]}");
        String disabled = ProfileStore.fingerprint(config);
        Files.writeString(config.gameDir().resolve("mods/Demo Mod/asset.txt"), "ignored");
        long start = System.nanoTime();
        assert disabled.equals(ProfileStore.fingerprint(config));
        System.out.printf(Locale.ROOT, "PASS fingerprint and agent order (fixture %.2f ms)%n",
                (System.nanoTime() - start) / 1e6);

        byte[] data = new byte[128 * 1024];
        Arrays.fill(data, (byte) 42);
        ProfileStore.MediaRef texture, sound;
        Path pack = config.cacheDir().resolve("media/textures.pack");
        try (var store = new ProfileStore(config, fingerprint)) {
            texture = store.putMedia(TEXTURE, data);
            try (var rival = new ProfileStore(config, "rival")) {
                rival.putMedia(TEXTURE, data);
                throw new AssertionError("Concurrent writer accepted");
            } catch (IOException expected) { assert expected.getMessage().contains("lock"); }
            sound = store.putMedia(AUDIO, data);
            assert !sound.equals(texture);
            assert Files.size(pack) < 128;
            store.writeBlob("test", data);
            store.writeBlob("empty", new byte[0]);
            assert !store.published();
            try {
                store.readBlob("test");
                throw new AssertionError("Read an unpublished profile");
            } catch (FileNotFoundException expected) { /* staging is private */ }
            store.publish();
            assert store.published() && Arrays.equals(store.readBlob("test"), data);
            assert store.readBlob("empty").length == 0;
            Path file = config.cacheDir().resolve("profiles").resolve(fingerprint).resolve("empty.zst");
            byte[] frame = Files.readAllBytes(file);
            assert ByteBuffer.wrap(frame).getInt() == 0x28b52ffd;
            frame[frame.length - 1] ^= 1;
            Files.write(file, frame);
            try {
                store.readBlob("empty");
                throw new AssertionError("Corrupt Zstd checksum accepted");
            } catch (IOException expected) { /* quarantine is a caller decision */ }
            store.writeBlob("test", new byte[0]);
            assert Arrays.equals(store.readBlob("test"), data);
        }
        try (var other = new ProfileStore(config, "other")) {
            long length = Files.size(pack);
            assert texture.equals(other.putMedia(TEXTURE, data));
            assert length == Files.size(pack);
            assert Arrays.equals(data, other.readMedia(texture)) && Arrays.equals(data, other.readMedia(sound));
            other.quarantine(fingerprint, "test failure");
            try (var dirs = Files.list(config.cacheDir().resolve("quarantine"))) {
                Path bad = dirs.findFirst().orElseThrow();
                assert Files.readString(bad.resolve("reason.txt")).equals("test failure");
            }
        }
        Files.writeString(pack.resolveSibling("index.zst"), "corrupt");
        try (var store = new ProfileStore(config, fingerprint)) {
            assert !store.published();
            assert texture.equals(store.putMedia(TEXTURE, data));
            assert !Files.exists(pack.resolveSibling("audio.pack"));
        }
        try (var reader = new ProfileStore(config, fingerprint)) {
            assert Arrays.equals(data, reader.readMedia(texture));
        }
        System.out.println("PASS Zstd, shared packs, writer lock, atomic publish and quarantine");
    }

    private static IntUnaryOperator plus(int n) { return value -> value + n; }

    public static final class Script {
        public static int number() { return 73; }
    }

    private static void loaders(AfapConfig config) throws Exception {
        assert Class.forName("io.github.cyrrp.afap.LambdaCollector", false, null).getClassLoader() == null;
        IntUnaryOperator simple = x -> x * 2, capturing = plus(9);
        try (var store = new ProfileStore(config, "lambda");
             var mod = new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            var registry = new LoaderRegistry(GAME);
            int a = registry.classId(simple.getClass()), b = registry.classId(capturing.getClass());
            String name = Script.class.getName();
            byte[] code;
            try (var in = GAME.getResourceAsStream(name.replace('.', '/') + ".class")) {
                code = Objects.requireNonNull(in).readAllBytes();
            }
            Class<?> script = registry.defineOrLoad(mod, name, code, config.gameDir().toUri().toURL());
            assert script != Script.class && script.getClassLoader() == mod;
            int c = registry.classId(script);
            registry.capture(store);
            store.publish();
            var restored = LoaderRegistry.restore(store, GAME);
            Class<?> first = restored.resolveClass(a), second = restored.resolveClass(b);
            assert first != simple.getClass() && second != capturing.getClass();
            assert first.isHidden() && second.isHidden() && first.isNestmateOf(AfapCoreTest.class);
            var zero = first.getDeclaredConstructor();
            var one = second.getDeclaredConstructor(int.class);
            zero.setAccessible(true);
            one.setAccessible(true);
            assert ((IntUnaryOperator) zero.newInstance()).applyAsInt(12) == 24;
            assert ((IntUnaryOperator) one.newInstance(9)).applyAsInt(12) == 21;
            Class<?> copy = restored.resolveClass(c);
            assert copy != script && copy.getMethod("number").invoke(null).equals(73);
            assert copy.getClassLoader().getParent() == mod.getParent();
            ((URLClassLoader) copy.getClassLoader()).close();
        }
        System.out.println("PASS real agent, bootstrap collector, both hidden lambdas and mod bytecode");
    }

    private static final class Sentinel {
        static final Sentinel INSTANCE = new Sentinel();
    }

    private static final class AggregateResourceBundle extends ResourceBundle {
        private final ResourceBundle delegate;
        AggregateResourceBundle(ResourceBundle delegate) { this.delegate = delegate; }
        @Override public Enumeration<String> getKeys() { return delegate.getKeys(); }
        @Override protected Object handleGetObject(String key) { return delegate.getObject(key); }
    }

    private static final class Node {
        Node next;
        int n;
        long wide = 0x123456789abcdef0L;
        float rate = 0.125f;
        double ratio = -3.25;
        char letter = '\ufffe';
        boolean active = true;
        byte small = -4;
        short offset = -1024;
    }

    private static final class State {
        transient GregorianCalendar cal = new GregorianCalendar(TimeZone.getTimeZone("Europe/Moscow"));
        Path path = Path.of("data", "config", "some file");
        Locale locale = Locale.CANADA_FRENCH;
        PropertyResourceBundle bundle;
        ResourceBundle aggregate;
        ResourceBundle cached;
        Node[] nodes = new Node[10000];
        Object key = new Object();
        Object marker = Sentinel.INSTANCE;
        HashMap<Object, Object> hash = new HashMap<>();
        IdentityHashMap<Object, Object> identities = new IdentityHashMap<>();
        ConcurrentHashMap<Object, Object> concurrent = new ConcurrentHashMap<>();
        WeakHashMap<Object, Object> weak = new WeakHashMap<>();
        FutureTask<Object> task = new FutureTask<>(() -> key);
        FutureTask<Object> failure = new FutureTask<>(() -> { throw new IOException("expected"); });
        ComponentColorModel color = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_sRGB),
                true, false, Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
        Thread mainThread = Thread.currentThread();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 3, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<>(8));
        ByteBuffer bytes = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer ints = ByteBuffer.allocateDirect(32).asIntBuffer();
        FloatBuffer floats = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        ClassLoader loader = new URLClassLoader(new URL[0], GAME);
        WeakReference<ClassLoader> weakLoader = new WeakReference<>(loader);
        IntUnaryOperator op = plus(41);
        Method method;
        Field field;
        Class<?> type = int[][].class;
        ProfileStore.Kind kind = AUDIO;

        State() throws Exception {
            cal.setFirstDayOfWeek(Calendar.WEDNESDAY);
            cal.setMinimalDaysInFirstWeek(3);
            cal.setLenient(false);
            cal.setTimeInMillis(1_730_000_000_000L);
            bundle = new PropertyResourceBundle(new StringReader("key=value\n"));
            aggregate = new AggregateResourceBundle(bundle);
            for (int i = 0; i < nodes.length; i++) {
                nodes[i] = new Node();
                nodes[i].n = i;
                if (i > 0) nodes[i - 1].next = nodes[i];
            }
            nodes[nodes.length - 1].next = nodes[0];
            hash.put(key, nodes);
            identities.put(key, hash);
            identities.put(null, key);
            concurrent.put(key, nodes);
            concurrent.put(State.class, key);
            weak.put(key, nodes);
            weak.put(new Object(), key);
            weak.put(nodes, new Object());
            task.run();
            failure.run();
            pool.allowCoreThreadTimeOut(true);
            bytes.putLong(0, 0x0102030405060708L).position(2).limit(6);
            ints.put(7, 42).position(3).limit(4);
            floats.put(2, 1.25f).put(7, -99.5f).position(2).limit(5);
            method = String.class.getDeclaredMethod("substring", int.class);
            field = State.class.getDeclaredField("op");
        }
    }

    private static void futures() throws Exception {
        var task = new FutureTask<>(() -> 42);
        try {
            SemanticCodecs.awaitCompletion(task, System.nanoTime());
            throw new AssertionError("Captured a pending task");
        } catch (IOException expected) {
            assert expected.getCause() instanceof TimeoutException && !task.isDone();
        }
        Thread.startVirtualThread(task);
        assert SemanticCodecs.awaitCompletion(task, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) == Future.State.SUCCESS;
        assert task.resultNow() == 42;
        System.out.println("PASS asynchronous task completion and timeout");
    }

    private static void heap(AfapConfig config) throws Exception {
        Field[] roots = {root("version"), root("state"), root("label")};
        State original = state = new State();
        Path resources = Files.createDirectories(config.gameDir().resolve("resources"));
        Files.writeString(resources.resolve("Messages.properties"), "key=value\n");
        try (var loader = new URLClassLoader(new URL[]{resources.toUri().toURL()}, GAME)) {
            original.cached = ResourceBundle.getBundle("Messages", Locale.ROOT, loader);
            ResourceBundle.clearCache(loader);
        }
        version = 73;
        label = "ready";
        try (var store = new ProfileStore(config, "heap")) {
            HeapSnapshot.capture(store, new LoaderRegistry(GAME), roots);
            store.publish();
            state = null;
            version = 0;
            label = null;
            var registry = LoaderRegistry.restore(store, GAME);
            HeapSnapshot.restore(store, registry, roots);
            assert version == 73 && label.equals("ready") && state != original;
            assert state.cal.equals(original.cal) && state.cal.get(Calendar.HOUR_OF_DAY) == original.cal.get(Calendar.HOUR_OF_DAY);
            assert state.path.equals(original.path) && state.locale.equals(original.locale);
            for (ResourceBundle bundle : List.of(state.bundle, state.aggregate, state.cached)) {
                assert bundle.getString("key").equals("value");
                assert bundle.keySet().equals(Set.of("key"));
            }
            for (int i = 0; i < state.nodes.length; i++) {
                Node node = state.nodes[i];
                assert node.n == i && node.next == state.nodes[(i + 1) % state.nodes.length];
                assert node.wide == 0x123456789abcdef0L && node.active && node.rate == 0.125f && node.ratio == -3.25;
                assert node.letter == '\ufffe' && node.small == -4 && node.offset == -1024;
            }
            assert state.hash.get(state.key) == state.nodes && state.identities.get(state.key) == state.hash;
            assert state.identities.get(null) == state.key && state.hash.get(original.key) == null;
            assert state.concurrent.get(state.key) == state.nodes && state.concurrent.get(original.key) == null;
            assert state.concurrent.get(State.class) == state.key;
            assert state.weak.size() == 1 && state.weak.get(state.key) == state.nodes;
            assert state.task.isDone() && state.task.get() == state.key;
            assert state.failure.exceptionNow() instanceof IOException && state.failure.exceptionNow().getMessage().equals("expected");
            assert state.color.equals(original.color);
            assert state.mainThread == Thread.currentThread();
            assert state.pool != original.pool && state.pool.getCorePoolSize() == 1 && state.pool.getMaximumPoolSize() == 3;
            assert state.pool.allowsCoreThreadTimeOut() && state.pool.getQueue().remainingCapacity() == 8;
            assert state.bytes.position() == 2 && state.bytes.limit() == 6 && state.bytes.isDirect();
            assert state.bytes.clear().getLong() == 0x0102030405060708L;
            assert state.ints.isDirect() && state.ints.position() == 3 && state.ints.limit() == 4 && state.ints.clear().get(7) == 42;
            assert state.floats.isDirect() && state.floats.position() == 2 && state.floats.limit() == 5;
            assert state.floats.get(2) == 1.25f && state.floats.clear().get(7) == -99.5f;
            assert state.loader != original.loader && state.weakLoader.get() == state.loader;
            assert state.marker == Sentinel.INSTANCE && state.method.equals(original.method) && state.field.equals(original.field);
            assert state.kind == AUDIO && state.type == original.type;
            assert state.op.getClass() != original.op.getClass() && state.op.applyAsInt(1) == 42;
            System.out.println("PASS parallel heap, semantic codecs, indexed rehash and captured lambda");

            version = -1;
            label = "untouched";
            State before = state;
            byte[] valid = store.readBlob("heap");
            int footer = ByteBuffer.wrap(valid).getInt(valid.length - 4);
            byte[] corrupt = valid.clone();
            corrupt[footer + 8 + 4 + 2 + "version".length() + 4] = 'J';
            reject(store, registry, roots, corrupt);
            assert state == before && version == -1 && label.equals("untouched");
            corrupt = valid.clone();
            corrupt[footer + 8 + 4 + 2] = 'X';
            reject(store, registry, roots, corrupt);
            assert state == before && version == -1 && label.equals("untouched");
            // Redirect the final String root to State. Earlier roots must still be untouched.
            ByteBuffer.wrap(valid).putInt(valid.length - 8, 1);
            reject(store, registry, roots, valid);
            assert state == before && version == -1 && label.equals("untouched");
            System.out.println("PASS schema and reference mismatch before any static write");
        } finally {
            original.pool.shutdown();
            ((URLClassLoader) original.loader).close();
            if (state != null) {
                state.pool.shutdown();
                ((URLClassLoader) state.loader).close();
            }
        }
    }

    private static Field root(String name) throws NoSuchFieldException {
        return AfapCoreTest.class.getDeclaredField(name);
    }

    private static void reject(ProfileStore store, LoaderRegistry registry, Field[] roots, byte[] corrupt)
            throws Exception {
        store.writeBlob("heap", corrupt);
        store.publish();
        try {
            HeapSnapshot.restore(store, registry, roots);
            throw new AssertionError("Invalid snapshot accepted");
        } catch (IOException expected) {
            assert expected.getMessage().contains("mismatch") || expected.getMessage().contains("Incompatible") : expected;
        }
    }
}
