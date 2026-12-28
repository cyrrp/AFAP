package io.github.cyrrp.afap;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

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
    private static Path saves;
    private static Set<String> reload = Set.of();
    private static Set<Class<?>> before;
    private static Image image;
    private static FutureTask<LoaderRegistry> classes;
    private static RollingLog logFile;
    private static volatile boolean showOverlay;
    static volatile RestoreOverlay overlay;

    private AfapAgent() {}

    // Decode and verify the checksummed blobs before installing any destructive hooks.
    private record Image(byte[] classes, byte[] heap, byte[] gpu, byte[] audio) {
        Image(ProfileStore source) throws IOException {
            this(source.readBlob("classes"), source.readBlob("heap"), source.readBlob("gpu"), source.readBlob("audio"));
        }
    }

    private static synchronized void openLog(Path modDir) {
        logFile = new RollingLog(modDir, 2L << 20);
    }

    static synchronized void log(String message) {
        String line = "[AFAP] " + message;
        System.err.println(line);
        if (logFile != null) logFile.println(line);
    }

    private static synchronized void trace(Throwable failure) {
        failure.printStackTrace(System.err);
        if (logFile != null) logFile.trace(failure);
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
            var inputs = new ProfileDiagnostics(config);
            var profile = ProfileStore.profile(config, null, inputs);
            fingerprint = profile.fingerprint();
            store = new ProfileStore(config, fingerprint);
            boolean published = store.published();
            mode = select(config, published);
            saves = ProfileStore.savesDir(config);
            if (mode == Mode.RESTORE && !store.matchesNormals(profile.normals())) {
                inputs.normalsChanged = true;
                mode = Mode.CAPTURE;
            }
            if (mode == Mode.RESTORE) {
                var changes = LunaTracker.changes(saves, store.readBlob("luna"));
                if (changes.isEmpty()) mode = Mode.CAPTURE;
                else reload = changes.get();
            }
            store.trackInputs(inputs, mode == Mode.CAPTURE, published);
            // Luna may still turn a published profile into a capture. Only hook the factory after that decision.
            LoaderRegistry.installLambdaCapture(inst, mode == Mode.CAPTURE);
            PatchLibBridge.prepare(profile, inst, store, mode);
            long elapsed = System.nanoTime() - start;
            log(mode + " preflightMs=" + elapsed / 1e6 + " profile=" + fingerprint);
            boolean capture = mode == Mode.CAPTURE;
            store.openMedia(capture);
            if (capture) {
                WarmCapture.start(store, config, profile.normals());
                GpuSnapshot.start(store);
                AudioSnapshot.start(store);
            } else image = new Image(store);
            showOverlay = !capture && config.overlay() && System.getProperty("os.name", "").startsWith("Windows");
            hooks = new BytecodeHooks(mode, capture ? Set.of() : HeapSnapshot.frozen(store), showOverlay);
            inst.addTransformer(hooks);
            if (capture) hooks.installTemporary(inst);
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
            PatchLibBridge.checkCapture();
            verifyCodex();
            var reads = LunaTracker.stop();
            WarmCapture.finish();
            hooks.removeTemporary(instrumentation);
            store.flushMedia();
            GpuSnapshot.capture();
            AudioSnapshot.capture();
            store.flushMedia();
            HeapSnapshot.capture(store, instrumentation, before);
            store.writeBlob("luna", LunaTracker.snapshot(saves, reads));
            log("captured captureMs=" + (System.nanoTime() - start) / 1e6);
            publish(store);
            store = null; // Only the publisher owns the writer lock now.
        } catch (Throwable failure) {
            failed(failure);
            return;
        }
        disable();
    }

    static Thread publish(ProfileStore target) {
        var done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                if (!done.await(20, TimeUnit.SECONDS)) log("publish timeout during shutdown");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "AFAP shutdown"));
        return Thread.ofPlatform().daemon(false).name("AFAP publish").start(() -> {
            long start = System.nanoTime();
            try {
                try (target) { target.publish(); }
                log("published publishMs=" + (System.nanoTime() - start) / 1e6);
            } catch (Throwable failure) {
                log("background publish failed " + failure);
                trace(failure);
            } finally {
                done.countDown();
            }
        });
    }

    // FR has read game settings by Display.create. Resolve mods while it builds the GL context.
    public static synchronized void prepare() {
        if (mode != Mode.RESTORE || classes != null || image == null) return;
        // Link Win32 concurrently with context creation. The window waits for restore().
        if (showOverlay) {
            try {
                var current = new RestoreOverlay();
                overlay = current;
                current.start();
            } catch (Throwable failure) {
                overlay = null;
                overlayError(failure);
            }
        }
        classes = new FutureTask<>(() -> LoaderRegistry.restore(image.classes, ClassLoader.getSystemClassLoader()));
        Thread.ofPlatform().daemon().name("AFAP classes").start(classes);
    }

    static void overlayError(Throwable failure) {
        showOverlay = false;
        try { log("overlay disabled: " + failure); }
        catch (Throwable ignored) { /* Optional UI must never enter failed(). */ }
    }

    public static void menuRendered() {
        var current = overlay;
        if (current == null) return;
        overlay = null;
        try { current.stop(); }
        catch (Throwable failure) { overlayError(failure); }
    }

    public static void restore() {
        mutating();
        long start = System.nanoTime();
        try {
            prepare();
            var progress = overlay;
            if (progress != null) {
                try {
                    progress.windowThread = GpuSnapshot.windowThread();
                    progress.started = start;
                } catch (Throwable failure) {
                    overlayError(failure);
                    menuRendered();
                }
            }
            AudioSnapshot.restore(store, image.audio);
            if (progress != null) progress.phase = RestoreOverlay.GPU;
            GpuSnapshot.restore(store, image.gpu);
            if (progress != null) progress.phase = RestoreOverlay.CLASSES;
            var registry = classes.get();
            if (progress != null) progress.phase = RestoreOverlay.HEAP;
            var checks = HeapSnapshot.restore(image.heap, registry);
            GpuSnapshot.restoreFrTextures();
            verifyCodex();
            PatchLibBridge.restore(registry);
            try { LunaTracker.reload(registry, reload); }
            catch (Throwable failure) { log("LunaSettings hot-reload warning " + failure); }
            reload = Set.of();
            classes = null;
            image = null;
            try { applyPreferences(); }
            catch (Throwable failure) { log("applyPreferences warning " + failure); }
            javax.imageio.ImageIO.setUseCache(false);
            hooks.finishRestore();
            LoaderRegistry.stopRecording();
            PatchLibBridge.verify();
            HeapSnapshot.startVersionChecks(checks);
            started = true;
            store.commitInputs();
            if (progress != null) {
                progress.restored = System.nanoTime();
                progress.phase = RestoreOverlay.MENU;
            }
            log("restored restoreMs=" + (System.nanoTime() - start) / 1e6);
        } catch (Throwable failure) {
            failed(failure);
        }
    }

    private static void verifyCodex() throws ReflectiveOperationException {
        Class<?> title = Class.forName("com.fs.starfarer.title.TitleScreenState");
        Class<?> codex = Class.forName("com.fs.starfarer.api.impl.codex.CodexDataV2");
        if (!title.getField("initedCodex").getBoolean(null) || codex.getField("ROOT").get(null) == null
                || !(codex.getField("ENTRIES").get(null) instanceof Map<?, ?> entries)
                || entries.isEmpty() || entries.get(codex.getField("CAT_SHIPS").get(null)) == null
                || entries.get(codex.getField("CAT_WEAPONS").get(null)) == null)
            throw new IllegalStateException("Incomplete Codex checkpoint");
        // resetInstance clears the singleton. Global still holds the temporary
        // sector and factory until the game replaces both in setInstance.
        Class<?> campaign = Class.forName("com.fs.starfarer.campaign.CampaignEngine");
        if ((boolean) campaign.getMethod("hasInstance").invoke(null))
            throw new IllegalStateException("Active campaign at Codex checkpoint");
        log("initedCodex=true CodexDataV2.ENTRIES=" + entries.size() + " CampaignEngine.hasInstance=false");
    }

    private static void applyPreferences() throws ReflectiveOperationException {
        Class<?> prefs = Arrays.stream(instrumentation.getAllLoadedClasses())
                .filter(HeapSnapshot::isLauncherPrefs)
                .findFirst().orElseThrow(() -> new ClassNotFoundException("Launcher preferences"));
        var getter = Arrays.stream(prefs.getMethods()).filter(m -> m.getReturnType() == prefs
                && m.getParameterCount() == 0 && Modifier.isStatic(m.getModifiers())).findFirst().orElseThrow();
        prefs.getMethod("class_super").invoke(getter.invoke(null));
    }

    static void mutating() { mutated = true; }

    static boolean isActive() { return mode != Mode.PASS_THROUGH; }

    private static synchronized void disable() {
        boolean capture = mode == Mode.CAPTURE;
        mode = Mode.PASS_THROUGH;
        PatchLibBridge.stop();
        if (hooks != null) {
            if (capture) hooks.removeTemporary(instrumentation);
            instrumentation.removeTransformer(hooks);
            hooks = null;
        }
        LoaderRegistry.stopRecording();
        if (capture) {
            GpuSnapshot.stopCapture();
            AudioSnapshot.stopCapture();
            if (store != null) {
                WarmCapture.discard();
                try { LunaTracker.stop(); }
                catch (ReflectiveOperationException e) { log("LunaSettings cleanup failed " + e); }
                try { store.close(); }
                catch (IOException e) { log("cache close failed " + e); }
            }
        }
        before = null;
        image = null;
        classes = null;
        store = null;
    }

    static synchronized void failed(Throwable failure) {
        menuRendered();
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
            target.discardInputs();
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
