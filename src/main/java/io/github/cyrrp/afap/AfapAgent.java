package io.github.cyrrp.afap;

import java.io.IOException;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.FutureTask;

/** Lifecycle of one startup. Class initializers and native ID reservations are irreversible. */
public final class AfapAgent {
    enum Mode { PASS_THROUGH, CAPTURE, RESTORE }

    private static volatile Mode mode = Mode.PASS_THROUGH;
    private static volatile boolean mutated;
    private static volatile boolean started;
    private static Instrumentation instrumentation;
    private static BytecodeHooks hooks;
    private static ProfileStore store;
    private static String fingerprint;
    private static Set<Class<?>> before;
    private static Image image;
    private static FutureTask<LoaderRegistry> classes;
    private static PrintStream logFile;

    private AfapAgent() {}

    // Decode and verify the checksummed blobs before installing any destructive hooks.
    private record Image(byte[] classes, byte[] heap, byte[] gpu, byte[] audio) {
        Image(ProfileStore source) throws IOException {
            this(source.readBlob("classes"), source.readBlob("heap"), source.readBlob("gpu"), source.readBlob("audio"));
        }
    }

    private static synchronized void openLog(Path modDir) {
        try {
            logFile = new PrintStream(Files.newOutputStream(modDir.resolve("afap.log")), true, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            logFile = null;
        }
    }

    static synchronized void log(String message) {
        String line = "[AFAP] " + message;
        System.err.println(line);
        if (logFile != null) logFile.println(line);
    }

    private static synchronized void trace(Throwable failure) {
        failure.printStackTrace(System.err);
        if (logFile != null) failure.printStackTrace(logFile);
    }

    static Mode select(AfapConfig config, boolean published) {
        if (!config.enabled()) return Mode.PASS_THROUGH;
        return published && !config.forceRebuild() ? Mode.RESTORE : Mode.CAPTURE;
    }

    public static void premain(String args, Instrumentation inst) {
        long start = System.nanoTime();
        try {
            var location = AfapAgent.class.getProtectionDomain().getCodeSource().getLocation();
            Path modDir = Path.of(location.toURI()).getParent().getParent();
            openLog(modDir);
            var config = AfapConfig.load(modDir);
            if (!config.enabled()) {
                log("PASS_THROUGH disabled");
                return;
            }
            instrumentation = inst;
            LoaderRegistry.enableAccess(inst);
            fingerprint = ProfileStore.fingerprint(config);
            store = new ProfileStore(config, fingerprint);
            mode = select(config, store.published());
            long elapsed = System.nanoTime() - start;
            log(mode + " preflightMs=" + elapsed / 1e6 + " profile=" + fingerprint);
            boolean capture = mode == Mode.CAPTURE;
            store.openMedia(capture);
            LoaderRegistry.installLambdaCapture(inst, capture);
            if (capture) {
                GpuSnapshot.start(store);
                AudioSnapshot.start(store);
            } else image = new Image(store);
            hooks = new BytecodeHooks(mode, capture ? Set.of() : HeapSnapshot.frozen(store));
            inst.addTransformer(hooks);
            if (config.verboseLog()) log("readyMs=" + (System.nanoTime() - start) / 1e6);
        } catch (Throwable failure) {
            failed(failure);
        }
    }

    public static void begin() {
        if (mode != Mode.CAPTURE) return;
        try {
            before = HeapSnapshot.initialized(instrumentation);
        } catch (Throwable failure) {
            failed(failure);
        }
    }

    public static void capture() {
        if (mode != Mode.CAPTURE || before == null) return;
        long start = System.nanoTime();
        try {
            GpuSnapshot.capture();
            AudioSnapshot.capture();
            HeapSnapshot.capture(store, instrumentation, before);
            store.publish();
            log("published captureMs=" + (System.nanoTime() - start) / 1e6);
        } catch (Throwable failure) {
            failed(failure);
            return;
        }
        disable();
    }

    // FR has read game settings by Display.create. Resolve mods while it builds the GL context.
    public static synchronized void prepare() {
        if (mode != Mode.RESTORE || classes != null || image == null) return;
        classes = new FutureTask<>(() -> LoaderRegistry.restore(image.classes, ClassLoader.getSystemClassLoader()));
        Thread.ofPlatform().daemon().name("AFAP classes").start(classes);
    }

    public static void restore() {
        mutating();
        long start = System.nanoTime();
        try {
            prepare();
            AudioSnapshot.restore(store, image.audio);
            GpuSnapshot.restore(store, image.gpu);
            HeapSnapshot.restore(image.heap, classes.get());
            classes = null;
            image = null;
            applyPreferences();
            javax.imageio.ImageIO.setUseCache(false);
            hooks.finishRestore();
            LoaderRegistry.stopRecording();
            started = true;
            log("restored restoreMs=" + (System.nanoTime() - start) / 1e6);
        } catch (Throwable failure) {
            failed(failure);
        }
    }

    private static void applyPreferences() throws ReflectiveOperationException {
        Class<?> prefs = Class.forName("com.fs.starfarer.launcher.C");
        var getter = Arrays.stream(prefs.getMethods()).filter(m -> m.getReturnType() == prefs
                && m.getParameterCount() == 0 && Modifier.isStatic(m.getModifiers())).findFirst().orElseThrow();
        prefs.getMethod("class_super").invoke(getter.invoke(null));
    }

    static void mutating() { mutated = true; }

    static boolean isActive() { return mode != Mode.PASS_THROUGH; }

    private static synchronized void disable() {
        boolean capture = mode == Mode.CAPTURE;
        mode = Mode.PASS_THROUGH;
        if (hooks != null) {
            instrumentation.removeTransformer(hooks);
            hooks = null;
        }
        LoaderRegistry.stopRecording();
        if (capture) {
            GpuSnapshot.stopCapture();
            AudioSnapshot.stopCapture();
            try { store.close(); }
            catch (IOException e) { log("cache close failed " + e); }
        }
        before = null;
        image = null;
        classes = null;
        store = null;
    }

    static synchronized void failed(Throwable failure) {
        if (started) {
            log("runtime error, continuing gameplay: " + failure);
            trace(failure);
            return;
        }
        boolean restore = mode == Mode.RESTORE;
        var target = store;
        disable();
        trace(failure);
        if (restore) {
            try {
                target.quarantine(fingerprint, failure.toString());
                log("quarantined " + fingerprint);
            } catch (IOException e) {
                failure.addSuppressed(e);
                log("quarantine failed " + e);
            }
        }
        if (mutated) {
            log("irreversible restore failure, exiting 79");
            Runtime.getRuntime().halt(79);
        }
        log("PASS_THROUGH continuing normal boot");
    }
}
