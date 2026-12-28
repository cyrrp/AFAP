package io.github.cyrrp.afap;

import com.fs.starfarer.api.*;
import patchlib.agent.AgentMain;
import patchlib.agent.context.util.PatchTransientDataStore;
import patchlib.agent.log.LogBuffer;
import patchlib.agent.patch.*;
import patchlib.api.PatchLib;
import patchlib.api.query.ClassQuery;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.ClassFileTransformer;
import java.lang.invoke.*;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.Opcodes;
import java.lang.reflect.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/** Independent JVMs with the released mod, its bundled tests and real Instrumentation. No game entry point. */
public final class PatchLibTest {
    private static Path game;
    private static Path mod;
    private static final String KNOWN = "fixture.Fixture$Known", LATE = "fixture.Fixture$Late";
    private static final String HANDLER = "fixture.Fixture$Hooks";
    private static final ClassLoader SYSTEM = ClassLoader.getSystemClassLoader();
    private static Object root;

    public static final class SystemTarget {
        public static int value() { return 7; }
    }

    private static Object field(Class<?> owner, Object target, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Object agent(String name) throws Exception {
        return field(AfapAgent.class, null, name);
    }

    private static int count(String name) throws Exception {
        var bridge = field(PatchLibBridge.class, null, "active");
        return ((AtomicInteger) field(PatchLibBridge.class, bridge, name)).get();
    }

    private static final class Settings implements InvocationHandler {
        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "getName", "getId" -> "patchlib";
                case "getVersion" -> "1.1.2";
                case "getPath" -> mod.toString();
                case "getJars" -> List.of("jars/PatchLib.jar", "fixture.jar");
                case "getEnabledModsCopy" -> List.of(proxy);
                case "getModSpec", "getModManager" -> proxy;
                case "getScriptClassLoader" -> null;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "fixture";
                default -> throw new AssertionError(method);
            };
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if (mode.equals("run")) {
            run(Path.of(args[1]), Path.of(args[2]));
            return;
        }
        game = Path.of(System.getProperty("afap.gameDir"));
        mod = game.resolve("mods/PatchLib");
        if (mode.equals("disabled") || mode.equals("orphan")) {
            assert mode.equals("orphan") == (System.getProperty("PatchLib_AgentAttached") != null);
            assert agent("mode") == AfapAgent.Mode.CAPTURE;
            assert field(PatchLibBridge.class, null, "active") == null;
            return;
        }
        boolean broken = mode.equals("brokenHandler");
        boolean mandatory = mode.equals("mandatory");
        if (!broken && !mandatory && !mode.equals("capture") && !mode.equals("restore") && !mode.equals("badReplay") && !mode.equals("collision")) {
            assert !AfapAgent.isActive();
            var log = Files.readString(Path.of(args[1]));
            log = log.substring(log.lastIndexOf("[AFAP] === Startup "));
            assert log.contains("PASS_THROUGH") && log.contains("PatchLib") : log;
            if (mode.equals("corrupt")) assert log.contains("quarantined") : log;
            return;
        }

        boolean capture = mode.equals("capture") || broken;
        boolean partial = Boolean.getBoolean("afap.test.partial");
        assert agent("mode") == (capture ? AfapAgent.Mode.CAPTURE : AfapAgent.Mode.RESTORE);
        var inst = (Instrumentation) agent("instrumentation");
        var store = (ProfileStore) agent("store");
        var hooks = (BytecodeHooks) agent("hooks");
        assert SystemTarget.value() == 7;
        Global.setSettings((SettingsAPI) Proxy.newProxyInstance(SYSTEM,
                new Class<?>[]{SettingsAPI.class, ModManagerAPI.class, ModSpecAPI.class}, new Settings()));

        if (capture) {
            inst.appendToSystemClassLoaderSearch(new JarFile(mod.resolve("jars/PatchLibAgent.jar").toFile()));
            AgentMain.agentmain("", inst);
            try (store; var loader = new URLClassLoader(new URL[]{
                    mod.resolve("jars/PatchLib.jar").toUri().toURL(), mod.resolve("fixture.jar").toUri().toURL()}, SYSTEM)) {
                var before = HeapSnapshot.initialized(inst);
                var plugin = loader.loadClass("patchlib.PatchLibModPlugin");
                var faults = new Faults(broken);
                if (partial) {
                    checkOriginals(loader);
                }
                if (partial || broken) inst.addTransformer(faults, true);
                try {
                    plugin.getMethod("onApplicationLoad").invoke(plugin.getConstructor().newInstance());
                } finally {
                    if (partial || broken) inst.removeTransformer(faults);
                }
                if (broken) {
                    try {
                        PatchLibBridge.checkCapture();
                        throw new AssertionError("Unexpected binding failure ignored");
                    } catch (IOException expected) {
                        assert expected.getCause().getMessage().contains("handler binding") : expected;
                        assert !store.published();
                        return;
                    }
                }
                PatchLibBridge.checkCapture();
                if (partial) {
                    checkOriginals(loader);
                }
                checkLog(true);
                assert SystemTarget.value() == 8;
                assert !HeapSnapshot.initialized(inst).contains(plugin);
                var known = loader.loadClass(KNOWN);
                assert value(known) == 42;
                known.getField("proxy").set(null, Proxy.newProxyInstance(SYSTEM,
                        new Class<?>[]{Runnable.class}, (_, _, _) -> null).getClass());
                known.getField("logger").set(null, org.apache.log4j.Logger.getRootLogger());
                PatchLib.disablePatch(loader.loadClass(HANDLER));
                assert value(loader.loadClass(KNOWN)) == 40;
                reject(store, inst);
                reject(store, field(AgentMain.class, null, "classScanner"));
                rejectHandles(store);
                var lookup = LoaderRegistry.trustedLookup().in(known);
                known.getField("handles").set(null, List.of(lookup.findStaticGetter(known, "initial", int.class),
                        lookup.findStaticVarHandle(known, "initial", int.class)));
                WarmCapture.finish();
                hooks.removeTemporary(inst);
                Object owner = new Object();
                PatchTransientDataStore.getOrCreate(owner).put("key", "value");
                var state = known.getField("state");
                state.set(null, owner);
                try {
                    HeapSnapshot.capture(store, inst, before);
                    throw new AssertionError("Lost Context.getData state");
                } catch (IOException expected) {
                    assert expected.getMessage().contains("Context.getData") : expected;
                }
                state.set(null, PatchLib.scan(ClassQuery.create().typeName(KNOWN).build()).getFirst());
                HeapSnapshot.capture(store, inst, before);
                store.writeBlob("luna", LunaTracker.snapshot(game.resolve("saves"), Set.of()));
                store.writeBlob("audio", new byte[0]);
                store.writeBlob("gpu", new byte[0]);
                store.publish();
                if (partial) Files.write(game.resolve("sites"), sites());
                var frozen = HeapSnapshot.frozen(store);
                assert frozen.stream().noneMatch(n -> n.startsWith("patchlib/"));
                assert frozen.contains(KNOWN.replace('.', '/'));
                assert count("live") > 5;
            }
        } else {
            assert "true".equals(System.getProperty("PatchLib_AgentAttached"));
            var registry = LoaderRegistry.restore(store, SYSTEM);
            HeapSnapshot.restore(store.readBlob("heap"), registry);
            if (mandatory) {
                inst.addTransformer(new Faults(false), true);
                try {
                    restoreWithOptionalDependency(inst, registry);
                    throw new AssertionError("Lost a mandatory handler during replay");
                } catch (IOException expected) {
                    assert expected.getCause().getMessage().contains("handler binding") : expected;
                    return;
                }
            }
            boolean primed = Files.exists(store.patchLibReplay()) && !mode.equals("badReplay");
            restoreWithOptionalDependency(inst, registry);
            assert Files.isRegularFile(store.patchLibReplay());
            checkLog(false);
            if (partial) {
                assert sites().equals(Files.readAllLines(game.resolve("sites")));
                assert PatchSiteRegistry.getHandlers().stream().noneMatch(h -> h.handlerClassName().endsWith("$OptionalHooks"));
            }
            PatchLibBridge.verify();
            hooks.finishRestore();
            var known = registry.restoredClass(KNOWN);
            var loader = known.getClassLoader();
            assert loader != SYSTEM;
            Class<?> proxy = (Class<?>) known.getField("proxy").get(null);
            assert Proxy.isProxyClass(proxy) && Runnable.class.isAssignableFrom(proxy) && proxy.getClassLoader() == SYSTEM;
            assert known.getField("logger").get(null) == org.apache.log4j.Logger.getRootLogger();
            var handles = (List<?>) known.getField("handles").get(null);
            var getter = (MethodHandle) handles.getFirst();
            assert LoaderRegistry.trustedLookup().revealDirect(getter).getDeclaringClass() == known;
            var variable = (VarHandle) handles.getLast();
            assert (int) variable.get() == 40;
            variable.set(41);
            assert value(known) == 41;
            variable.set(40);
            assert SystemTarget.value() == 8;
            // The first restore records Known's frozen <clinit> variant for this snapshot.
            int expectedHits = primed ? 8 : 7;
            assert count("hits") == expectedHits : count("hits");
            assert count("live") == (primed ? 0 : 1) : count("live");
            assert count("retransformed") >= 2;
            inst.retransformClasses(SystemTarget.class);
            assert count("hits") == expectedHits + 1 && SystemTarget.value() == 8;
            var handler = loader.loadClass(HANDLER);
            assert !PatchLib.isPatchEnabled(handler) && value(known) == 40;
            PatchLib.enablePatch(handler);
            assert value(known) == 42;
            int before = count("live");
            inst.retransformClasses(known);
            assert count("live") == before + 1; // No secondary input outside the restore batch.
            assert value(known) == 42;
            assert Arrays.stream(inst.getAllLoadedClasses()).noneMatch(c -> c.getName().equals(LATE));
            var query = ClassQuery.create().typeName(KNOWN).build();
            var scanned = PatchLib.scan(query).getFirst();
            assert scanned.type() == known && scanned.equals(known.getField("state").get(null));
            AgentMain.releaseScanData();
            int live = count("live");
            assert value(loader.loadClass(LATE)) == 52;
            assert count("live") > live;
            var spec = PatchSiteRegistry.getHandlers().stream().filter(s -> s.handlerClassName().equals(HANDLER))
                    .findFirst().orElseThrow();
            if (partial) {
                checkOriginals(loader);
                inst.retransformClasses(loader.loadClass(REJECTED), loader.loadClass(BAD_CONSTANT),
                        loader.loadClass(FORMAT), loader.loadClass(SCHEMA), loader.loadClass(FUTURE), loader.loadClass(MISSING));
                checkOriginals(loader);
                PatchLibBridge.verify();
                assert store.published();
            }
            assert PatchSiteRegistry.getSites(spec).size() == (partial ? Files.readAllLines(game.resolve("sites")).size() + 1 : 2);
            assert PatchedClassRegistry.getPatches(KNOWN, "value").size() == 1;
            assert PatchedClassRegistry.getPatches(LATE, "value").size() == 1;
            PatchLib.togglePatch(handler);
            assert value(known) == 40 && value(loader.loadClass(LATE)) == 50;
            unrecordedFailure(store);
            if (mode.equals("collision")) {
                try (var other = new URLClassLoader(new URL[]{mod.resolve("fixture.jar").toUri().toURL()}, SYSTEM)) {
                    other.loadClass(partial ? REJECTED : KNOWN);
                    throw new AssertionError("Reused sites across class loaders");
                } catch (ClassFormatError expected) {
                    assert !store.published();
                }
            }
        }
        System.out.println("PASS PatchLib " + mode + " on " + Runtime.version());
    }

    private static final String BAD_CONSTANT = "fixture.Fixture$BadConstant", REJECTED = "fixture.Fixture$Rejected";

    private static final String FORMAT = "fixture.Fixture$InvalidFormat", SCHEMA = "fixture.Fixture$ChangedSchema";
    private static final String FUTURE = "fixture.Fixture$FutureVersion", MISSING = "fixture.Fixture$MissingParent";

    private static List<String> sites() {
        var spec = PatchSiteRegistry.getHandlers().stream().filter(h -> h.handlerClassName().equals(HANDLER))
                .findFirst().orElseThrow();
        return PatchSiteRegistry.getSites(spec).stream().map(Object::toString).sorted().toList();
    }

    private static void checkOriginals(ClassLoader loader) throws Exception {
        assert value(loader.loadClass(BAD_CONSTANT)) == 11;
        assert value(loader.loadClass(REJECTED)) == 12;
        assert value(loader.loadClass(FORMAT)) == 13;
        assert value(loader.loadClass(SCHEMA)) == 14;
        assert value(loader.loadClass(FUTURE)) == 15;
        assert value(loader.loadClass(MISSING)) == 16;
    }

    // Change the optional handler after discovery. A missing method is a local skip.
    // An unresolvable parameter triggers the installer's outer catch(Throwable).
    private record Faults(boolean broken) implements ClassFileTransformer {
        @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                          ProtectionDomain domain, byte[] input) {
            boolean handler = type == null && "fixture/Fixture$OptionalHooks".equals(name);
            if (!handler && (type == null || !type.getName().startsWith("fixture.Fixture$"))) return null;
            var node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            if (handler) {
                var method = node.methods.stream().filter(m -> m.name.equals("add")).findFirst().orElseThrow();
                if (broken) method.desc = "(Lmissing/Dependency;)V";
                else method.name = "renamed";
            } else switch (type.getName()) {
                case BAD_CONSTANT -> node.fields.getFirst().value = 50;
                case FORMAT -> node.methods.add(node.methods.getFirst());
                case SCHEMA -> node.visitField(Opcodes.ACC_PUBLIC, "extra", "I", null, null);
                case FUTURE -> node.version = Opcodes.V27 + 2;
                case MISSING -> node.superName = "missing/Parent";
                case REJECTED -> {
                    var body = node.methods.stream().filter(m -> m.name.equals("value")).findFirst().orElseThrow().instructions;
                    body.clear();
                    body.add(new InsnNode(Opcodes.ACONST_NULL));
                    body.add(new InsnNode(Opcodes.IRETURN));
                }
                default -> { return null; }
            }
            var writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        }
    }

    private static void unrecordedFailure(ProfileStore store) throws Exception {
        var bridge = field(PatchLibBridge.class, null, "active");
        var transform = PatchLibBridge.class.getDeclaredMethod("transform", ClassFileTransformer.class,
                Module.class, ClassLoader.class, String.class, Class.class, ProtectionDomain.class, byte[].class);
        transform.setAccessible(true);
        var broken = new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] input) {
                throw new NoClassDefFoundError("missing/Dependency");
            }
        };
        assert transform.invoke(bridge, broken, null, SYSTEM, "fixture/Unknown", null, null, new byte[0]) == null;
        PatchLibBridge.verify();
        assert store.published();
    }

    private static void restoreWithOptionalDependency(Instrumentation inst, LoaderRegistry registry) throws Exception {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V27, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "fixture/Optional", null,
                "java/lang/Object", null);
        writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "unused", "(Lmissing/Dependency;)V",
                null, null).visitEnd();
        Path dir = Files.createTempDirectory(game, "optional");
        Files.write(Files.createDirectory(dir.resolve("fixture")).resolve("Optional.class"), writer.toByteArray());
        try (var loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, SYSTEM)) {
            Class<?> optional = loader.loadClass("fixture.Optional");
            try {
                optional.getDeclaredMethods();
                throw new AssertionError("Expected missing optional dependency");
            } catch (NoClassDefFoundError expected) {
                assert expected.getMessage().contains("missing/Dependency");
            }
            var calls = new AtomicInteger();
            var observer = new ClassFileTransformer() {
                @Override public byte[] transform(ClassLoader source, String name, Class<?> type,
                                                  ProtectionDomain domain, byte[] input) {
                    if (type == optional) calls.incrementAndGet();
                    return null;
                }
            };
            inst.addTransformer(observer, true);
            try {
                PatchLibBridge.restore(registry);
                assert calls.get() == 0 : "Unrelated candidate sent to JVMTI";
            } finally {
                inst.removeTransformer(observer);
            }
        }
    }

    private static void checkLog(boolean capture) {
        var messages = LogBuffer.PATCHLIB.getEntriesAfter(-1).stream().map(LogBuffer.Entry::text).toList();
        assert messages.stream().anyMatch(s -> s.contains("20/20 tests")) : messages;
        assert messages.stream().anyMatch(s -> s.contains("Starting class discovery")) == capture;
        assert messages.stream().anyMatch(s -> s.contains("Starting patch discovery")) == capture;
        assert messages.stream().anyMatch(s -> s.contains("Build subtype index")) == capture;
    }

    private static void run(Path release, Path agent) throws Exception {
        game = Files.createTempDirectory("afap-patchlib-");
        try {
            Files.createDirectory(game.resolve("starsector-core"));
            mod = game.resolve("mods/PatchLib");
            Files.createDirectories(mod.resolve("jars"));
            for (String file : List.of("mod_info.json", "jars/PatchLibAgent.jar", "jars/PatchLib.jar"))
                Files.copy(release.resolve(file), mod.resolve(file));
            Files.copy(Path.of("fixture.jar"), mod.resolve("fixture.jar"));
            Path enabled = game.resolve("mods/enabled_mods.json");
            Files.writeString(enabled, "{\"enabledMods\":[]}");
            child(agent, "disabled", "CAPTURE preflightMs");
            child(agent, "orphan", "CAPTURE preflightMs");
            Files.writeString(enabled, "{\"enabledMods\":[\"patchlib\"]}");
            child(agent, "brokenHandler", "PatchLib failed handler binding");
            child(agent, "capture", "PASS PatchLib capture");
            child(agent, "mandatory", "PatchLib failed handler binding");
            for (int i = 0; i < Integer.getInteger("afap.test.restores", 2); i++)
                child(agent, "restore", "PASS PatchLib restore");
            Path blob;
            try (var profiles = Files.list(game.resolve("cache/profiles"))) {
                blob = profiles.findFirst().orElseThrow().resolve("patchlib.zst");
            }
            Path replay = blob.resolveSibling("patchlib-replay.bin");
            byte[] variant = Files.readAllBytes(replay);
            variant[variant.length - 1] ^= 1;
            Files.write(replay, variant);
            child(agent, "badReplay", "PatchLib supplement ignored");
            child(agent, "restore", "PASS PatchLib restore");
            byte[] bytes = Files.readAllBytes(blob);
            bytes[bytes.length - 1] ^= 1;
            Files.write(blob, bytes);
            child(agent, "corrupt", "PatchLib preflight failed");
            child(agent, "capture", "PASS PatchLib capture");
            child(agent, "collision", "PatchLib site collision between loaders");
            child(agent, "capture", "PASS PatchLib capture", true);
            child(agent, "restore", "PASS PatchLib restore", true);
            child(agent, "collision", "PatchLib skipped host mismatch", true);
            previewRoundTrip(agent);
            Path info = mod.resolve("mod_info.json");
            String original = Files.readString(info);
            Files.writeString(info, original.replace("1.1.2", "1.1.3"));
            child(agent, "unsupported", "Unsupported PatchLib version");
            Files.writeString(info, original);
            Path jar = mod.resolve("jars/PatchLibAgent.jar");
            var time = Files.getLastModifiedTime(jar);
            bytes = Files.readAllBytes(jar);
            bytes[bytes.length / 2] ^= 1;
            Files.write(jar, bytes);
            Files.setLastModifiedTime(jar, time);
            child(agent, "binary", "Unsupported PatchLib 1.1.2 binary");
        } finally {
            try (var files = Files.walk(game)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static void previewRoundTrip(Path agent) throws Exception {
        // Copy the fixture with just one patched host marked as preview.
        String host = KNOWN.replace('.', '/') + ".class";
        try (var source = new JarFile("fixture.jar");
             var out = new JarOutputStream(Files.newOutputStream(mod.resolve("fixture.jar")))) {
            assert source.getEntry(host) != null;
            for (var entry : Collections.list(source.entries())) {
                out.putNextEntry(new JarEntry(entry.getName()));
                try (var in = source.getInputStream(entry)) {
                    if (entry.getName().equals(host)) out.write(previewHost(in.readAllBytes()));
                    else in.transferTo(out);
                }
                out.closeEntry();
            }
        }
        child(agent, "capture", "PASS PatchLib capture", false, "--enable-preview");
        child(agent, "restore", "PASS PatchLib restore", false, "--enable-preview");
    }

    private static byte[] previewHost(byte[] original) {
        var node = new ClassNode();
        new ClassReader(original).accept(node, 0);
        node.version = ClassFile.latestMajorVersion() | Opcodes.V_PREVIEW;
        // JDK 28 preview changes the access flags in this optional metadata.
        node.innerClasses.clear();
        var writer = new ClassWriter(0);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        var copy = new ClassWriter(0);
        new ClassReader(bytes).accept(copy, 0);
        assert new ClassReader(copy.toByteArray()).readInt(4) == node.version;
        for (int invalid : new int[]{Opcodes.V28 | (1 << 16), Opcodes.V28 + 1, (Opcodes.V28 + 1) | Opcodes.V_PREVIEW}) {
            try {
                new ClassReader(ByteBuffer.wrap(bytes.clone()).putInt(4, invalid).array());
                throw new AssertionError("Unexpected class version accepted " + invalid);
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("Unsupported class file version") : expected;
            }
        }
        return bytes;
    }

    private static void child(Path agent, String mode, String expected) throws Exception {
        child(agent, mode, expected, false);
    }

    private static void child(Path agent, String mode, String expected, boolean partial, String... options) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-XX:-UsePerfData", "--enable-native-access=ALL-UNNAMED", "-ea",
                "-Djava.io.tmpdir=" + game, "-Dafap.gameDir=" + game, "-Dafap.cacheDir=" + game.resolve("cache")));
        command.addAll(List.of(options));
        if (partial) command.add("-Dafap.test.partial=true");
        if (mode.equals("orphan")) command.add("-javaagent:" + mod.resolve("jars/PatchLibAgent.jar"));
        command.addAll(List.of("-javaagent:" + agent, "-cp", System.getProperty("java.class.path"),
                PatchLibTest.class.getName(), mode, agent.getParent().getParent().resolve("afap.log").toString()));
        var child = new ProcessBuilder(command).directory(game.resolve("starsector-core").toFile())
                .redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes());
        if (child.waitFor() != 0 || !output.contains(expected) || output.contains("WARNING:"))
            throw new AssertionError(mode + "\n" + output);
        if (partial) {
            assert output.contains("skippedClasses=6") : output;
            if (mode.equals("capture")) {
                assert output.contains("skippedHandlers=1") && output.contains("OptionalHooks.add") : output;
                assert output.contains("PatchLib skipped " + FORMAT) && output.contains("ClassFormatError") : output;
                assert output.contains("PatchLib skipped " + SCHEMA) && output.contains("UnsupportedOperationException") : output;
                assert output.contains("UnsupportedClassVersionError") && output.contains("NoClassDefFoundError") : output;
                assert output.contains("PatchLib skipped " + BAD_CONSTANT) && output.contains("incompatible default value") : output;
                assert output.contains("PatchLib skipped " + REJECTED) && output.contains("VerifyError") : output;
            }
        }
        output.lines().filter(line -> line.startsWith("[AFAP] PatchLib handlers=")).forEach(System.out::println);
        System.out.println("PASS PatchLib " + mode + (partial ? " with skipped patches" : "")
                + (options.length == 0 ? "" : " " + String.join(" ", options)));
    }

    private static int value(Class<?> type) throws Exception {
        return (int) type.getMethod("value").invoke(type.getConstructor().newInstance());
    }

    private static void rejectHandles(ProfileStore store) throws Exception {
        var lookup = LoaderRegistry.trustedLookup();
        var length = lookup.findVirtual(String.class, "length", MethodType.methodType(int.class));
        reject(store, length.bindTo("bound"));
        reject(store, length.asType(MethodType.methodType(int.class, Object.class)));
        reject(store, MethodHandles.filterArguments(length, 0, MethodHandles.identity(String.class)));
        reject(store, MethodHandles.lookup());
        reject(store, MethodHandles.byteArrayViewVarHandle(int[].class, java.nio.ByteOrder.nativeOrder()));
        reject(store, lookup.findStatic(AgentMain.class, "releaseScanData", MethodType.methodType(void.class)));
        reject(store, lookup.findStaticVarHandle(AgentMain.class, "instrumentation", Instrumentation.class));
        reject(store, lookup.findVarHandle(patchlib.api.PatchLibImpl.class, "scanner", patchlib.agent.scan.ClassScanner.class));
        reject(store, MethodHandles.arrayElementVarHandle(AgentMain[].class));
        System.out.println("PASS rejected bound/adapted handles, Lookup, byte view and PatchLib runtime handles");
    }

    private static void reject(ProfileStore store, Object object) throws Exception {
        root = List.of(object);
        try {
            HeapSnapshot.capture(store, new LoaderRegistry(SYSTEM), PatchLibTest.class.getDeclaredField("root"));
            throw new AssertionError("Heap accepted " + object.getClass());
        } catch (IOException expected) {
            assert expected.getMessage().contains(object.getClass().getName()) : expected;
        } finally {
            root = null;
        }
    }
}
