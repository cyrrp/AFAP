package io.github.cyrrp.afap;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModSpecAPI;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import patchlib.agent.AgentMain;
import patchlib.agent.log.*;
import patchlib.agent.matchers.*;
import patchlib.agent.patch.*;
import patchlib.agent.patch.advice.*;
import patchlib.agent.patch.holder.*;
import patchlib.agent.patch.redirect.*;
import patchlib.agent.scan.*;
import patchlib.agent.spec.PatchHandlerSpec;
import patchlib.api.PatchLibImpl;
import patchlib.bytebuddy.agent.builder.AgentBuilder;
import patchlib.bytebuddy.agent.builder.ResettableClassFileTransformer;
import patchlib.bytebuddy.description.type.TypeDescription;
import patchlib.bytebuddy.dynamic.ClassFileLocator;
import patchlib.bytebuddy.pool.TypePool;
import patchlib.bytebuddy.utility.JavaModule;

import java.io.*;
import java.lang.instrument.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

import static io.github.cyrrp.afap.PatchLibPlan.*;
import static org.objectweb.asm.Opcodes.*;

/** Optional PatchLib 1.1.2 integration. Only link Adapter once the system loader can see the agent. */
public final class PatchLibBridge implements ClassFileTransformer {
    // Make HotSpot retain the initial definition for the future retransformation. Never
    // substitute bytes from a different agent or class loader. The callback sees the
    // exact current input after all retransformation-incapable agents.
    private volatile Map<String, String> initial;
    private byte[] planHash;
    private Supplement supplement;

    private void retainInputs() {
        var sources = new HashMap<String, String>();
        for (var c : plan.code()) if (!c.skipped()) sources.put(c.name(), c.source());
        initial = sources;
        inst.addTransformer(this, true);
    }

    @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                     ProtectionDomain domain, byte[] input) {
        var sources = initial;
        if (type != null || sources == null || name == null) return null;
        String source = sources.get(name);
        return source != null && source.equals(Entry.location(domain)) ? input.clone() : null;
    }

    private void closeInput() {
        if (initial == null) return;
        initial = null;
        inst.removeTransformer(this);
    }

    // One alternative per already recorded host, scoped to the installer's own restore batch.
    // The full plan digest binds indices to their original names, sources, loaders and site IDs.
    private static final class Supplement {
        private static final int MAGIC = 0x504c5201;
        private final Path file;
        private final Map<String, Entry> data = new HashMap<>();
        private Thread owner = Thread.currentThread();
        private boolean changed;

        private Supplement(Path file) { this.file = file; }

        private static Supplement open(PatchLibBridge b) {
            try {
                if (!Adapter.sameSites(b.plan)) {
                    AfapAgent.log("PatchLib supplement disabled, changed sites");
                    return null;
                }
                var result = new Supplement(b.store.patchLibReplay());
                try {
                    result.read(b);
                } catch (NoSuchFileException absent) {
                    // The first restore primes the supplement.
                } catch (IOException | RuntimeException bad) {
                    result.data.clear();
                    AfapAgent.log("PatchLib supplement ignored " + bad);
                }
                return result;
            } catch (ReflectiveOperationException | RuntimeException error) {
                AfapAgent.log("PatchLib supplement disabled " + error);
                return null;
            }
        }

        private void read(PatchLibBridge b) throws IOException {
            var sha = ProfileStore.sha256();
            try (var source = new DigestInputStream(new BufferedInputStream(Files.newInputStream(file)), sha);
                 var in = new DataInputStream(source)) {
                if (in.readInt() != MAGIC || !in.readUTF().equals(b.fingerprint)
                        || !Arrays.equals(in.readNBytes(32), b.planHash)) throw new IOException("Wrong plan");
                var code = b.plan.code();
                int count = in.readInt(), last = -1;
                if (count < 1 || count > code.size()) throw new IOException("Invalid entry count");
                long left = Files.size(file);
                for (int i = 0; i < count; i++) {
                    int id = in.readInt();
                    if (id <= last || id >= code.size() || code.get(id).skipped()) throw new IOException("Invalid host");
                    last = id;
                    String name = code.get(id).name();
                    var known = b.entries.get(name);
                    byte[] hash = in.readNBytes(32);
                    int length = in.readInt();
                    if (length <= 0 || (left -= length) < 0 || Arrays.equals(hash, known.hash))
                        throw new IOException("Invalid variant");
                    byte[] bytes = new byte[length];
                    in.readFully(bytes);
                    if (!name.equals(new ClassReader(bytes).getClassName())) throw new IOException("Wrong class name");
                    data.put(name, new Entry(known.loader, known.source, hash, bytes));
                }
                source.on(false);
                if (!MessageDigest.isEqual(sha.digest(), in.readNBytes(32)) || in.read() != -1)
                    throw new IOException("Bad supplement checksum");
            }
        }

        private void finish(PatchLibBridge b) {
            try {
                if (changed) {
                    if (!Adapter.sameSites(b.plan)) {
                        AfapAgent.log("PatchLib supplement write skipped, changed sites");
                        return;
                    }
                    var temp = Files.createTempFile(file.getParent(), ".replay-", ".tmp");
                    try {
                        write(b, temp);
                        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                }
            } catch (IOException | ReflectiveOperationException | RuntimeException error) {
                AfapAgent.log("PatchLib supplement write skipped " + error);
            }
        }

        private void write(PatchLibBridge b, Path temp) throws IOException {
            var sha = ProfileStore.sha256();
            try (var sink = new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)), sha);
                 var out = new DataOutputStream(sink)) {
                out.writeInt(MAGIC);
                out.writeUTF(b.fingerprint);
                out.write(b.planHash);
                out.writeInt(data.size());
                int id = 0;
                for (var c : b.plan.code()) {
                    var item = data.get(c.name());
                    if (item != null) {
                        out.writeInt(id);
                        out.write(item.hash);
                        out.writeInt(item.bytes.length);
                        out.write(item.bytes);
                    }
                    id++;
                }
                sink.on(false);
                out.write(sha.digest());
            }
        }
    }

    private static final String AGENT = "patchlib.agent.AgentMain";
    private static final String INSTALLER = "patchlib/agent/patch/PatchInstaller";
    private static final String INDEX = "patchlib/agent/matchers/SubtypeIndex";
    private static final String REDEFINITION = "patchlib/agent/patch/RedefinitionListener";
    private static final String ADAPTER = "io/github/cyrrp/afap/PatchLibBridge$Adapter";
    private static final String BUILDER = "patchlib/bytebuddy/agent/builder/AgentBuilder";
    private static final ClassLoader SYSTEM = ClassLoader.getSystemClassLoader();
    private static volatile PatchLibBridge active;
    private final Path agent;
    private final String fingerprint;
    private final Instrumentation inst;
    private final ProfileStore store;
    private final boolean replay;
    private final Set<Object> unresolved = Collections.newSetFromMap(new IdentityHashMap<>());
    private int skippedHandlers;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<String> failedClasses = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Attempt> attempt = new ThreadLocal<>();
    private final AtomicInteger recordingCalls = new AtomicInteger();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicInteger hits = new AtomicInteger(), live = new AtomicInteger(), retransformed = new AtomicInteger();
    private volatile boolean recording, installed, ready;
    private PatchLibPlan plan;
    private ClassLoader modLoader;

    private PatchLibBridge(ProfileStore.Profile profile, Instrumentation inst, ProfileStore store, boolean replay) {
        this.agent = profile.patchLib().resolve("jars/PatchLibAgent.jar");
        this.fingerprint = profile.fingerprint();
        this.inst = inst;
        this.store = store;
        this.replay = replay;
        recording = !replay;
    }

    static void fingerprint(Path dir, MessageDigest digest) throws IOException {
        var version = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(ProfileStore.readJson(dir.resolve("mod_info.json")));
        if (!version.find() || !version.group(1).equals("1.1.2"))
            throw new IOException("Unsupported PatchLib version in " + dir + " (expected 1.1.2)");
        verifyJar(dir.resolve("jars/PatchLibAgent.jar"), digest,
                "ffc57f63f3fdac5c5c2fd96155b67eda11e74c9f6f40701bf679d4176b9cbbc2");
        verifyJar(dir.resolve("jars/PatchLib.jar"), digest,
                "48206ac2a42a357fd4393ee38e4be7f622ab22b0eed15cd837446872d16af23d");
    }

    private static void verifyJar(Path file, MessageDigest digest, String expected) throws IOException {
        byte[] hash = ProfileStore.sha256().digest(Files.readAllBytes(file));
        if (!HexFormat.of().formatHex(hash).equals(expected))
            throw new IOException("Unsupported PatchLib 1.1.2 binary " + file);
        digest.update(hash);
    }

    static void prepare(ProfileStore.Profile profile, Instrumentation inst, ProfileStore store, AfapAgent.Mode mode)
            throws Exception {
        boolean attached = System.getProperty("PatchLib_AgentAttached") != null;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            String name = c.getName();
            if (!name.startsWith("patchlib.")) continue;
            if (name.equals("patchlib.agent.patch.PatchInstaller") || name.equals("patchlib.agent.matchers.SubtypeIndex"))
                throw new IOException("PatchLib installer loaded before AFAP");
            if (name.equals(AGENT) || name.equals("patchlib.PatchLibModPlugin")) {
                if (c.getClassLoader() != SYSTEM || !name.equals(AGENT))
                    throw new IOException("Unexpected PatchLib runtime " + c);
                attached = true;
            }
        }
        if (profile.patchLib() == null) {
            if (attached) AfapAgent.log("PatchLib agent attached, mod disabled");
            return;
        }
        if (!inst.isRetransformClassesSupported()) throw new IOException("PatchLib requires retransformation");
        var bridge = new PatchLibBridge(profile, inst, store, mode == AfapAgent.Mode.RESTORE);
        AfapAgent.log("PatchLib version=1.1.2 mode=" + (bridge.replay ? "FAST_REPLAY" : "CAPTURE"));
        try {
            if (bridge.replay) {
                byte[] bytes = store.readBlob("patchlib");
                bridge.planHash = ProfileStore.sha256().digest(bytes);
                if (!MessageDigest.isEqual(bridge.planHash, store.readBlob("patchlib-sha256")))
                    throw new IOException("Plan checksum mismatch");
                if (!attached) {
                    try (var jar = new JarFile(bridge.agent.toFile())) {
                        inst.appendToSystemClassLoaderSearch(jar);
                    }
                }
                bridge.checkAgent();
                bridge.plan = PatchLibPlan.decode(bytes, profile.fingerprint());
                Adapter.attach(inst);
                bridge.retainInputs();
            } else if (attached) {
                bridge.checkAgent();
            }
        } catch (Exception | LinkageError e) {
            throw new IOException("PatchLib preflight failed", e);
        }
        active = bridge;
    }

    private void checkAgent() throws Exception {
        for (String name : List.of(AGENT, "patchlib.api.PatchLib")) {
            Class<?> type = Class.forName(name, false, SYSTEM);
            if (type.getClassLoader() != SYSTEM || !Files.isSameFile(agent,
                    Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())))
                throw new IOException("Wrong PatchLib class origin " + name);
        }
    }

    private static boolean internal(String name) {
        return name.startsWith("patchlib.") && (name.startsWith("patchlib.agent.")
                || name.startsWith("patchlib.bytebuddy.") || name.equals("patchlib.api.PatchLibImpl")
                || name.startsWith("patchlib.api.PatchLibImpl$") || name.startsWith("patchlib.api.store."));
    }

    static void checkHandleOwner(Class<?> owner) throws IOException {
        while (owner.isArray()) owner = owner.componentType();
        if (internal(owner.getName()))
            throw new IOException("Handle targets PatchLib runtime " + owner.getName());
    }

    // Return the checked symbolic description so the writer never cracks a handle twice.
    static SemanticCodecs.Handle checkObject(Object value) throws IOException {
        String name = value.getClass().getName();
        if (value instanceof Instrumentation || value instanceof ClassFileTransformer
                || value instanceof MethodHandles.Lookup || internal(name))
            throw new IOException("Process-local object reached from heap " + name);
        try {
            if (value instanceof MethodHandle mh) return SemanticCodecs.direct(mh);
            if (value instanceof VarHandle vh) return SemanticCodecs.variable(vh);
        } catch (IOException | ReflectiveOperationException | RuntimeException e) {
            throw new IOException("Unsupported heap handle " + name + ": " + e.getMessage(), e);
        }
        return null;
    }

    // PatchInstaller still builds its real matchers and transformer. Intercept exactly the point
    // where it has bound all handlers, and the final registration, before any retransformation.
    static byte[] hook(ClassLoader loader, String name, byte[] bytes) throws IOException {
        var bridge = active;
        if (name.equals("patchlib/agent/AgentMain") || name.equals("patchlib/PatchLibModPlugin")) {
            if (name.equals("patchlib/agent/AgentMain") ? loader != SYSTEM : bridge == null)
                throw new IOException("Unexpected PatchLib class " + name);
        }
        if (bridge == null || !name.equals(INSTALLER)
                && !name.equals(bridge.replay ? INDEX : REDEFINITION)) return null;
        if (loader != SYSTEM) throw new IOException("Unexpected PatchLib loader " + loader);
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int changes = 0;
        for (var m : node.methods) {
            if (name.equals(REDEFINITION) && m.name.equals("onComplete")) {
                var check = new InsnList();
                check.add(new VarInsnNode(ALOAD, 3));
                check.add(new MethodInsnNode(INVOKESTATIC, ADAPTER, "redefined", "(Ljava/util/Map;)V", false));
                m.instructions.insert(check);
                changes++;
            }
            // In the pinned 1.1.2 installer only non-static handlers and the three handled
            // lookup failures return null. An exception caught by createInstallationData's
            // outer catch(Throwable) must NOT be treated as an ordinary missing handler.
            if (name.equals(INSTALLER) && m.name.equals("createMethodHandle") && !bridge.replay) {
                int returns = 0;
                for (var insn : m.instructions.toArray()) {
                    if (insn.getOpcode() != ACONST_NULL) continue;
                    var skip = new InsnList();
                    skip.add(new VarInsnNode(ALOAD, 1));
                    skip.add(new MethodInsnNode(INVOKESTATIC, ADAPTER, "unresolved", "(Ljava/lang/Object;)V", false));
                    m.instructions.insertBefore(insn, skip);
                    returns++;
                }
                if (returns != 4) throw new IOException("Unexpected PatchLib handler lookup");
                changes++;
            }
            if (!m.name.equals("install") && !(name.equals(INDEX) && m.name.equals("<init>"))) continue;
            for (var insn : m.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call)) continue;
                if (call.owner.equals(INDEX) && call.name.equals("build")) {
                    m.instructions.set(call, new MethodInsnNode(INVOKESTATIC, ADAPTER, "fillIndex",
                            "(L" + INDEX + ";" + call.desc.substring(1), false));
                    changes++;
                }
                if (call.owner.equals("patchlib/agent/matchers/GateMatcher") && call.name.equals("create")) {
                    var bind = new InsnList();
                    bind.add(new InsnNode(DUP2));
                    bind.add(new VarInsnNode(ALOAD, 2)); // actual mod loader
                    bind.add(new VarInsnNode(ALOAD, 3)); // unsorted specs
                    bind.add(new VarInsnNode(ALOAD, 4)); // discovery
                    bind.add(new MethodInsnNode(INVOKESTATIC, ADAPTER, "bound", "(Ljava/util/List;L" + INDEX
                            + ";Ljava/lang/ClassLoader;Ljava/util/List;Lpatchlib/agent/scan/DiscoveryData;)V", false));
                    m.instructions.insertBefore(call, bind);
                    changes++;
                }
                if (call.owner.equals(BUILDER) && call.name.equals("installOn")) {
                    m.instructions.set(call, new MethodInsnNode(INVOKESTATIC, ADAPTER, "install",
                            "(L" + BUILDER + ";" + call.desc.substring(1), false));
                    changes++;
                }
            }
        }
        int expected = name.equals(INSTALLER) ? (bridge.replay ? 2 : 3) : 1;
        if (changes != expected) throw new IOException("Incompatible PatchLib ABI " + name);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    static void registerLoaders(LoaderRegistry registry) throws IOException {
        var b = active;
        if (b == null) return;
        b.check();
        registry.loaderId(b.modLoader);
        for (var e : b.entries.values()) registry.loaderId(e.loader);
    }

    static void capture(ProfileStore store, LoaderRegistry registry, IdentityHashMap<Object, Integer> ids)
            throws IOException, ReflectiveOperationException {
        var b = active;
        if (b == null) return;
        b.check();
        try { b.checkAgent(); }
        catch (Exception e) { throw new IOException("PatchLib agent identity", e); }
        int loaders = registry.loaderCount();
        int generation = b.live.get();
        var plan = Adapter.snapshot(b, registry, ids);
        byte[] data = plan.encode(b.fingerprint);
        b.recording = false;
        b.check();
        if (b.recordingCalls.get() != 0 || generation != b.live.get() || loaders != registry.loaderCount())
            throw new IOException("PatchLib changed during snapshot");
        store.writeBlob("patchlib", data);
        store.writeBlob("patchlib-sha256", ProfileStore.sha256().digest(data));
        b.report(plan);
    }

    static void restore(LoaderRegistry registry) throws Exception {
        var b = active;
        if (b == null) return;
        long start = System.nanoTime();
        var plan = b.plan;
        b.modLoader = registry.loader(plan.modLoader());
        for (var c : plan.code())
            b.entries.put(c.name(), new Entry(registry.loader(c.loader()), c.source(), c.inputHash(), c.output()));
        try {
            Adapter.restore(b);
            b.check();
            b.report(plan);
            if (b.supplement != null) b.supplement.finish(b);
        } finally {
            b.supplement = null;
            b.planHash = null;
            b.plan = null;
        }
        AfapAgent.log("PatchLib discoveryCache=HIT tests=passed restoreMs=" + (System.nanoTime() - start) / 1e6);
    }

    private void report(PatchLibPlan p) {
        AfapAgent.log("PatchLib handlers=" + p.handlers().size() + " advice=" + p.advice().size()
                + " redirects=" + p.redirects().size() + " classes=" + p.code().size() + " replayHits=" + hits
                + " liveTransforms=" + live + " retransformed=" + retransformed + " failedTransforms=" + failedClasses.size()
                + (replay ? "" : " skippedHandlers=" + skippedHandlers)
                + " skippedClasses=" + p.code().stream().filter(Code::skipped).count());
    }

    private void check() throws IOException {
        if (failure.get() != null) throw new IOException("PatchLib transformation failed", failure.get());
        if (!installed || modLoader == null) throw new IOException("PatchLib installer was not observed");
    }

    static void checkCapture() throws IOException {
        var b = active;
        if (b != null) b.check();
    }

    static void verify() throws IOException {
        var b = active;
        if (b != null) {
            b.ready = true;
            b.check();
        }
    }

    static void stop() {
        var b = active;
        active = null;
        if (b != null) {
            b.closeInput();
            b.supplement = null;
            b.recording = false;
            b.entries.clear();
            if (b.installed) Adapter.clear();
        }
    }

    private void transformFailed(String name, ClassLoader loader, Throwable cause) {
        String internal = name.replace('.', '/');
        if (!replay) {
            var call = attempt.get();
            if (call != null && call.loader == loader && call.name.equals(internal)
                    && (cause instanceof RuntimeException || cause instanceof LinkageError)) {
                call.error = cause;
                return;
            }
        } else if (!entries.containsKey(internal)) {
            if (failedClasses.add(internal))
                AfapAgent.log("PatchLib skipped unrecorded class " + name + " loader=" + loader + " " + cause);
            return;
        }
        fail(name, loader, cause);
    }

    private void fail(String name, ClassLoader loader, Throwable cause) {
        var error = new IllegalStateException("PatchLib failed " + name + " loader=" + loader, cause);
        if (failedClasses.add(name.replace('.', '/')))
            AfapAgent.log(error + " " + cause + " failedTransforms=" + failedClasses.size());
        if (!failure.compareAndSet(null, error)) return;
        if (ready) {
            try { store.quarantine(fingerprint, error.toString()); }
            catch (IOException e) { AfapAgent.log("PatchLib quarantine failed " + e); }
        }
    }

    // Byte Buddy reports the cause to its listener and then throws a wrapper.
    // Only tolerate a reported failure from the very same transformer invocation.
    private static final class Attempt {
        final String name;
        final ClassLoader loader;
        Throwable error;

        Attempt(String name, ClassLoader loader) {
            this.name = name;
            this.loader = loader;
        }
    }

    private static final class Entry {
        final ClassLoader loader;
        final String source;
        final byte[] hash, bytes;
        volatile boolean applied;
        Class<?> proposal; // Only the initial installation can reject this exact loaded class.

        boolean skipped() { return hash.length == 0 && bytes.length == 0; }

        static Entry skipped(ClassLoader loader, String source) {
            return new Entry(loader, source, new byte[0], new byte[0]);
        }

        Entry(ClassLoader loader, String source, byte[] hash, byte[] bytes) {
            this.loader = loader;
            this.source = source;
            this.hash = hash;
            this.bytes = bytes;
        }

        static String location(ProtectionDomain domain) {
            var source = domain == null ? null : domain.getCodeSource();
            return source == null || source.getLocation() == null ? "" : source.getLocation().toExternalForm();
        }
    }

    private byte[] transform(ClassFileTransformer original, Module module, ClassLoader loader, String name,
                             Class<?> type, ProtectionDomain domain, byte[] input) throws IllegalClassFormatException {
        if (name == null || !replay && !recording)
            return original.transform(module, loader, name, type, domain, input);
        if (!replay) {
            recordingCalls.incrementAndGet();
            var previous = attempt.get();
            var call = new Attempt(name, loader);
            attempt.set(call);
            try {
                byte[] output;
                try {
                    output = original.transform(module, loader, name, type, domain, input);
                } catch (IllegalStateException e) {
                    if (call.error == null || e.getCause() != call.error) throw e;
                    output = null; // Same no-op as the JVM's handling of a throwing transformer.
                }
                if (call.error != null) {
                    if (output != null) throw new IllegalStateException("Output despite PatchLib error", call.error);
                    var item = Entry.skipped(loader, Entry.location(domain));
                    if (!installed) item.proposal = type;
                    var old = entries.putIfAbsent(name, item);
                    if (old == null) {
                        live.incrementAndGet();
                        AfapAgent.log("PatchLib skipped " + name.replace('/', '.') + " loader=" + loader + " " + call.error);
                    } else if (!old.skipped() || old.loader != loader || !old.source.equals(item.source)) {
                        fail(name, loader, call.error);
                    } else if (old.proposal != item.proposal) {
                        old.proposal = null;
                    }
                    return null;
                }
                if (output != null && recording) {
                    if (output.length == 0) throw new IllegalStateException("Empty PatchLib transformation");
                    var item = new Entry(loader, Entry.location(domain), ProfileStore.sha256().digest(input), output.clone());
                    if (!installed) item.proposal = type;
                    var old = entries.put(name, item);
                    if (old != null) {
                        if (old.loader != loader || old.skipped()) fail(name, loader, new IOException("Ambiguous PatchLib class"));
                        if (old.proposal != item.proposal) item.proposal = null;
                    }
                    live.incrementAndGet();
                } else if (output == null && entries.containsKey(name)) {
                    fail(name, loader, new IOException("PatchLib transformation lost on retransformation"));
                }
                return output;
            } catch (Throwable failure) {
                fail(name, loader, failure);
                throw failure;
            } finally {
                if (previous == null) attempt.remove();
                else attempt.set(previous);
                recordingCalls.decrementAndGet();
            }
        }
        var known = entries.get(name);
        try {
            if (known != null && known.skipped()) {
                if (known.loader != loader || !known.source.equals(Entry.location(domain)))
                    throw new IOException("PatchLib skipped host mismatch");
                return null;
            }
            var extra = supplement;
            byte[] hash = null;
            if (known != null && known.loader == loader && known.source.equals(Entry.location(domain))) {
                hash = ProfileStore.sha256().digest(input);
                Entry chosen = known;
                if (!Arrays.equals(known.hash, hash)) {
                    chosen = type != null && extra != null && extra.owner == Thread.currentThread()
                            ? extra.data.get(name) : null;
                    if (chosen != null && !Arrays.equals(chosen.hash, hash)) chosen = null;
                }
                if (chosen != null) {
                    hits.incrementAndGet();
                    known.applied = true;
                    return chosen.bytes.clone();
                }
            }
            byte[] output = original.transform(module, loader, name, type, domain, input);
            if (failedClasses.contains(name)) return known == null ? null : new byte[]{0};
            if (output != null) {
                live.incrementAndGet();
                if (known != null && known.loader != loader)
                    throw new IOException("PatchLib site collision between loaders");
                if (known != null) known.applied = true;
                if (type != null && hash != null && extra != null && extra.owner == Thread.currentThread()) {
                    extra.data.put(name, new Entry(loader, known.source, hash, output.clone()));
                    extra.changed = true;
                }
            } else if (known != null && known.loader == loader) {
                throw new IOException("Missing mandatory PatchLib transformation");
            }
            return output;
        } catch (Throwable e) {
            transformFailed(name, loader, e);
            // The JVM treats a transformer exception as a no-op. Reject the definition instead
            // of allowing a known target to execute unpatched, even after the menu has opened.
            return known == null ? null : new byte[]{0};
        }
    }

    /** All references to the optional API live behind this linkage boundary. */
    public static final class Adapter {
        private static List<InstallationData> bound;
        private static AgentBuilder.RawMatcher replayGate;
        private static Set<String> subtypes;
        private static DiscoveryData discovery;
        private static final String SCANNER = "classScanner";

        private Adapter() {}

        private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }

        static void attach(Instrumentation inst) throws ReflectiveOperationException {
            if (field(AgentMain.class, SCANNER).get(null) != null)
                throw new IllegalStateException("PatchLib already initialized");
            AgentMain.agentmain("", inst);
        }

        public static void redefined(Map<List<Class<?>>, Throwable> failures) {
            var b = active;
            if (b == null) return;
            failures.forEach((batch, error) -> {
                // Failed batches are retried in halves. Only a singleton is a final rejection.
                if (batch.size() != 1) return;
                Class<?> type = batch.getFirst();
                String name = type.getName().replace('.', '/');
                Entry entry = b.entries.get(name);
                // Byte Buddy and the JVM can both report the same rejection. A missing
                // class alone is ambiguous (it can also mean the class name changed).
                boolean rejected = error instanceof VerifyError || error instanceof ClassFormatError
                        || (error instanceof NoClassDefFoundError && entry != null && entry.skipped())
                        || (error instanceof UnsupportedOperationException && b.inst.isRetransformClassesSupported());
                if (rejected && !b.replay && b.recording && !b.installed
                        && entry != null && entry.proposal == type && entry.loader == type.getClassLoader()
                        && entry.source.equals(Entry.location(type.getProtectionDomain()))
                        && b.entries.replace(name, entry, Entry.skipped(entry.loader, entry.source))) {
                    AfapAgent.log("PatchLib skipped " + type.getName() + " loader=" + entry.loader + " " + error);
                    return;
                }
                b.fail(name, type.getClassLoader(), error);
            });
        }

        @SuppressWarnings("unchecked")
        private static Set<String> matches(SubtypeIndex index) throws ReflectiveOperationException {
            return (Set<String>) field(SubtypeIndex.class, "matches").get(index);
        }

        public static void fillIndex(SubtypeIndex index, DiscoveryData source, List<InstallationData> data)
                throws ReflectiveOperationException {
            var b = active;
            if (b == null || b.plan == null) index.build(source, data);
            else matches(index).addAll(b.plan.subtypes());
        }

        public static void unresolved(Object spec) {
            var b = active;
            if (b != null && !b.unresolved.add(spec))
                b.fail("duplicate unresolved handler", SYSTEM, new IOException("Duplicate PatchLib spec"));
        }

        public static void bound(List<InstallationData> data, SubtypeIndex index, ClassLoader loader,
                                 List<PatchHandlerSpec> specs, DiscoveryData source) throws ReflectiveOperationException {
            var b = active;
            if (b == null) return;
            var retained = data.stream().map(InstallationData::spec).toList();
            var absent = Collections.newSetFromMap(new IdentityHashMap<PatchHandlerSpec, Boolean>());
            absent.addAll(specs);
            boolean unique = absent.size() == specs.size();
            for (var spec : retained) if (!absent.remove(spec)) unique = false;
            if (bound != null || !unique || !retained.equals(PatchSiteRegistry.getHandlers())
                    || !absent.equals(b.unresolved) || (b.replay && !absent.isEmpty())) {
                b.fail("handler binding", loader, new IOException("Expected " + specs.size() + " handlers, got " + data.size()));
                return;
            }
            b.skippedHandlers = absent.size();
            for (var omit : absent)
                AfapAgent.log("PatchLib skipped unresolved handler " + omit.handlerClassName() + "."
                        + omit.handlerMethodName() + " mod=" + omit.sourceMod().getId());
            b.unresolved.clear();
            b.modLoader = loader;
            bound = data;
            discovery = source;
            subtypes = matches(index);
            if (b.replay) {
                if (!specs.equals(PatchSiteRegistry.getHandlers()) || !subtypes.equals(Set.copyOf(b.plan.subtypes())))
                    throw new IllegalStateException("PatchLib handler order or index changed");
                replayGate = GateMatcher.create(data, index);
                restoreSites(b);
            }
        }

        private static void clear() {
            bound = null;
            replayGate = null;
            discovery = null;
            subtypes = null;
        }

        public static ResettableClassFileTransformer install(AgentBuilder builder, Instrumentation inst) throws Exception {
            var b = active;
            if (b == null) return builder.installOn(inst);
            builder = builder.with(new AgentBuilder.Listener.Adapter() {
                @Override public void onError(String name, ClassLoader loader, JavaModule module, boolean loaded, Throwable t) {
                    var current = active;
                    if (current != null) current.transformFailed(name, loader, t);
                }
            });
            if (!b.replay) {
                var transformer = builder.with((AgentBuilder.TransformerDecorator) Recorder::new).installOn(inst);
                b.installed = true;
                return transformer;
            }
            if (bound == null) {
                if (b.failure.get() != null) throw new IOException("PatchLib handler binding failed", b.failure.get());
                throw new IOException("Missing PatchLib handler hook");
            }
            var original = (ResettableClassFileTransformer) builder.makeRaw();
            inst.addTransformer(new Recorder(original), true);
            b.closeInput();
            b.installed = true;
            b.supplement = Supplement.open(b);
            try {
                retransform(b);
            } finally {
                if (b.supplement != null) b.supplement.owner = null;
            }
            return original;
        }

        private static final class Recorder extends ResettableClassFileTransformer.WithDelegation {
            Recorder(ResettableClassFileTransformer original) { super(original); }

            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) throws IllegalClassFormatException {
                var b = active;
                return b == null ? classFileTransformer.transform(module, loader, name, type, domain, bytes)
                        : b.transform(classFileTransformer, module, loader, name, type, domain, bytes);
            }
        }

        private static TypePool gatePool(ClassLoader loader) throws ReflectiveOperationException {
            ClassFileLocator locator = ClassFileLocator.ForClassLoader.of(loader);
            var scripts = LoaderRegistry.scriptBytes(loader);
            if (!scripts.isEmpty())
                locator = new ClassFileLocator.Compound(new ClassFileLocator.Simple(scripts), locator);
            return TypePool.Default.WithLazyResolution.of(locator);
        }

        // Mirror the cheap part of GateMatcher. Leave structural and Janino matching to Byte Buddy.
        private static void retransform(PatchLibBridge b) throws Exception {
            var candidates = new HashSet<>(subtypes);
            boolean structural = false, subtype = false;
            for (var item : bound) {
                var query = item.spec().targetClass();
                if (!query.typeName().isEmpty()) candidates.add(query.typeName());
                else if (!query.subtypeName().isEmpty()) subtype = true;
                else structural = true;
            }
            ClassLoader script = subtype ? Global.getSettings().getScriptClassLoader() : null;
            var pools = new IdentityHashMap<ClassLoader, TypePool>();
            var seen = new HashSet<Class<?>>();
            while (true) {
                var batch = new ArrayList<Class<?>>();
                for (Class<?> type : b.inst.getAllLoadedClasses()) {
                    if (type.isArray() || type.isPrimitive() || type.isHidden() || !seen.add(type)) continue;
                    String name = type.getName();
                    var entry = b.entries.get(name.replace('.', '/'));
                    if (entry != null && entry.loader == type.getClassLoader()) {
                        if (entry.skipped()) {
                            if (!entry.source.equals(Entry.location(type.getProtectionDomain())))
                                throw new IOException("PatchLib skipped host mismatch " + name);
                            continue;
                        }
                        if (entry.applied) continue;
                        if (!b.inst.isModifiableClass(type)) throw new UnmodifiableClassException(name);
                    } else {
                        boolean scriptClass = script != null && script == type.getClassLoader();
                        if (!structural && !scriptClass && !candidates.contains(name)) continue;
                        if (IgnoreMatcher.isIgnored(name) || !b.inst.isModifiableClass(type)) continue;
                        // Even a no-op retransformation can force verification of unrelated mod classes.
                        // Recorded targets above remain mandatory. Check other candidates before JVMTI.
                        ClassLoader loader = type.getClassLoader();
                        var pool = pools.get(loader);
                        if (pool == null) {
                            pool = gatePool(loader);
                            pools.put(loader, pool);
                        }
                        var resolution = pool.describe(name);
                        var description = resolution.isResolved() ? resolution.resolve() : TypeDescription.ForLoadedType.of(type);
                        if (!replayGate.matches(description, loader,
                                JavaModule.ofType(type), type, type.getProtectionDomain())) continue;
                    }
                    batch.add(type);
                }
                if (batch.isEmpty()) break;
                apply(b, batch);
                b.check();
                for (var type : batch) {
                    var entry = b.entries.get(type.getName().replace('.', '/'));
                    if (entry != null && entry.loader == type.getClassLoader() && !entry.applied)
                        throw new IOException("PatchLib missed " + type.getName());
                }
            }
        }

        private static void apply(PatchLibBridge b, List<Class<?>> batch) throws Exception {
            try {
                b.inst.retransformClasses(batch.toArray(Class<?>[]::new));
                b.retransformed.addAndGet(batch.size());
            } catch (LinkageError | RuntimeException | UnmodifiableClassException e) {
                if (batch.size() == 1) {
                    Class<?> type = batch.getFirst();
                    b.fail(type.getName(), type.getClassLoader(), e);
                    throw e;
                }
                int mid = batch.size() / 2;
                apply(b, batch.subList(0, mid));
                apply(b, batch.subList(mid, batch.size()));
            }
        }

        private static List<Integer> ids(List<InstallationData> items, Map<InstallationData, Integer> index) {
            return items.stream().map(item -> Objects.requireNonNull(index.get(item))).toList();
        }

        private static String[] keys(Class<?> registry, String name) throws ReflectiveOperationException {
            synchronized (registry) {
                var map = (Map<?, ?>) field(registry, name).get(null);
                String[] keys = new String[map.size()];
                map.forEach((key, id) -> keys[(Integer) id] = (String) key);
                return keys;
            }
        }

        static PatchLibPlan snapshot(PatchLibBridge b, LoaderRegistry registry, IdentityHashMap<Object, Integer> heap)
                throws ReflectiveOperationException, IOException {
            Class<?> dataStore = patchlib.agent.context.util.PatchTransientDataStore.class;
            var data = (Map<?, ?>) field(dataStore, "DATA").get(null);
            for (var key : data.keySet()) {
                Object owner = ((Reference<?>) key).get();
                if (owner != null && heap.containsKey(owner)) throw new IOException("PatchLib Context.getData owner in heap");
            }

            var handlers = new ArrayList<Handler>();
            var index = new IdentityHashMap<InstallationData, Integer>();
            for (var item : bound) {
                var spec = item.spec();
                index.put(item, handlers.size());
                handlers.add(new Handler(spec.handlerClassName(), spec.handlerMethodName(), spec.sourceMod().getId(),
                        spec.order(), spec.targetClass(), spec.targetMethod(), spec.patchSpec()));
            }
            var states = PatchStateRegistry.getPatchClassNames().stream()
                    .map(name -> new State(name, PatchStateRegistry.isEnabled(name))).toList();
            var classes = new ArrayList<Discovered>();
            for (var c : discovery.classes())
                classes.add(new Discovered(c.type().getName(), c.sourceMod() == null ? "" : c.sourceMod().getId(),
                        c.isFromStarsector()));

            var advice = new ArrayList<Advice>();
            Field virtual = field(AdvicePatchSite.class, "isVirtualMethod");
            for (String key : keys(AdvicePatchRegistry.class, "ADVICE_PATCH_SITE_IDS")) {
                var site = AdvicePatchRegistry.getSite(advice.size());
                advice.add(new Advice(key, virtual.getBoolean(site), ids(site.before, index),
                        ids(site.after, index), ids(site.except, index)));
            }
            var redirects = new ArrayList<Redirect>();
            for (String key : keys(RedirectPatchRegistry.class, "REDIRECT_PATCH_SITE_IDS")) {
                var site = RedirectPatchRegistry.getSite(redirects.size());
                var entry = b.entries.get(site.hostClassName().replace('.', '/'));
                if (entry == null || entry.loader != site.hostLoader()) throw new IOException("PatchLib host mismatch " + key);
                var original = site.original();
                redirects.add(new Redirect(key, ids(site.installationDataList(), index), site.redirectType(),
                        site.hasReceiver(), original.kind(), original.owner().descriptorString(), original.methodName(),
                        original.lookupDescriptor()));
            }
            var code = new ArrayList<Code>();
            b.entries.forEach((name, e) -> code.add(new Code(name, registry.loaderId(e.loader), e.source, e.hash, e.bytes)));
            return new PatchLibPlan(registry.loaderId(b.modLoader), handlers, states, List.copyOf(subtypes),
                    classes, advice, redirects, code);
        }

        private static List<InstallationData> handlers(List<Integer> indices) {
            return indices.stream().map(bound::get).toList();
        }

        private static void register(String[] member, List<InstallationData> items) {
            PatchedClassRegistry.register(member[0], member[1], items);
            PatchSiteRegistry.addSite(items, member[0], member[1], member[2]);
        }

        private static boolean sameSites(PatchLibPlan plan) throws ReflectiveOperationException {
            return Arrays.equals(keys(AdvicePatchRegistry.class, "ADVICE_PATCH_SITE_IDS"),
                    plan.advice().stream().map(Advice::key).toArray(String[]::new))
                    && Arrays.equals(keys(RedirectPatchRegistry.class, "REDIRECT_PATCH_SITE_IDS"),
                    plan.redirects().stream().map(Redirect::key).toArray(String[]::new));
        }

        private static void restoreSites(PatchLibBridge b) throws ReflectiveOperationException {
            int id = 0;
            for (var site : b.plan.advice()) {
                var before = handlers(site.before());
                var after = handlers(site.after());
                var except = handlers(site.except());
                String[] m = member(site.key());
                var fresh = new AdvicePatchSite(AdviceHandleChain.createHandleChain(before),
                        AdviceHandleChain.createHandleChain(after), AdviceHandleChain.createHandleChain(except),
                        before, after, except, m[0], m[1], m[2], site.virtual());
                if (AdvicePatchRegistry.register(site.key(), fresh) != id || AdvicePatchRegistry.getSite(id) != fresh
                        || AdviceHolders.getBeforeField(id).get(null) != fresh.beforeChain
                        || AdviceHolders.getAfterField(id).get(null) != fresh.afterChain)
                    throw new IllegalStateException("PatchLib advice holder mismatch " + site.key());
                var indices = new ArrayList<>(site.before());
                indices.addAll(site.after());
                indices.addAll(site.except());
                indices.sort(null);
                register(m, handlers(indices));
                id++;
            }
            id = 0;
            for (var site : b.plan.redirects()) {
                String[] m = member(site.key());
                var loader = b.entries.get(m[0].replace('.', '/')).loader;
                var items = handlers(site.handlers());
                var fresh = new RedirectPatchSite(items, site.type(), loader, m[0], site.original(), site.receiver());
                if (RedirectPatchRegistry.register(site.key(), fresh) != id || RedirectPatchRegistry.getSite(id) != fresh)
                    throw new IllegalStateException("PatchLib redirect mismatch " + site.key());
                // Its initializer resolves the original member with a private host lookup on first use.
                RedirectHolders.getRedirectField(id++);
                register(m, items);
            }
        }

        // Reopen locators in mod order. The lazy pool reads a class only if a later API query needs it.
        @SuppressWarnings("unchecked")
        private static DiscoveryData discovery(PatchLibPlan plan) throws ReflectiveOperationException {
            var discoverer = new ClassDiscoverer();
            var jars = ClassDiscoverer.class.getDeclaredMethod("getAllJars");
            var locators = ClassDiscoverer.class.getDeclaredMethod("getLocators", List.class);
            jars.setAccessible(true);
            locators.setAccessible(true);
            var files = (List<ClassFileLocator>) locators.invoke(discoverer, jars.invoke(discoverer));
            var pool = TypePool.Default.WithLazyResolution.of(new ClassFileLocator.Compound(files));
            var manager = Global.getSettings().getModManager();
            var mods = new HashMap<String, ModSpecAPI>();
            java.util.function.Function<String, ModSpecAPI> lookup = manager::getModSpec;
            var classes = new ArrayList<DiscoveredClass>();
            for (var c : plan.classes()) {
                var mod = c.mod().isEmpty() ? null : Objects.requireNonNull(
                        mods.computeIfAbsent(c.mod(), lookup), c.mod());
                classes.add(new DiscoveredClass(pool.describe(c.name()).resolve(), mod, c.game()));
            }
            return new DiscoveryData(pool, files, classes);
        }

        static void restore(PatchLibBridge b) throws Exception {
            if (Class.forName("patchlib.api.PatchLib", false, b.modLoader) != patchlib.api.PatchLib.class)
                throw new IOException("PatchLib API loader split");
            LogBuffer.install();
            var source = discovery(b.plan);
            var scanner = new ClassScanner(source, b.modLoader);
            field(AgentMain.class, SCANNER).set(null, scanner);
            PatchLibImpl.init(scanner);
            var manager = Global.getSettings().getModManager();
            var specs = new ArrayList<PatchHandlerSpec>();
            for (var h : b.plan.handlers())
                specs.add(new PatchHandlerSpec(h.owner(), h.method(), Objects.requireNonNull(manager.getModSpec(h.mod())),
                        h.order(), h.target(), h.query(), h.patch()));
            for (var state : b.plan.states()) PatchStateRegistry.setEnabled(state.handler(), state.enabled());
            new PatchInstaller().install(b.inst, b.modLoader, specs, source);
            b.check();
            clear();
            PatchTraceAppender.install();
            var tests = Class.forName("patchlib.test.PatchLibTests", true, b.modLoader);
            tests.getMethod("runTests").invoke(tests.getConstructor().newInstance());
            for (var state : b.plan.states()) {
                if (PatchStateRegistry.isEnabled(state.handler()) != state.enabled())
                    throw new IOException("PatchLib state changed " + state.handler());
            }
        }
    }
}
