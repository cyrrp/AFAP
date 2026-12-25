package io.github.cyrrp.afap;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import static io.github.cyrrp.afap.AfapAgent.Mode.*;
import static org.objectweb.asm.Opcodes.*;

public final class AgentTest {
    private static final String LOADER = "com/fs/starfarer/loading/ResourceLoaderState";
    private static final String TITLE = "com/fs/starfarer/title/TitleScreenState";

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("publish")) {
            Path root = Path.of(args[1]);
            var config = new AfapConfig(root, root, root, 1, true, false, false);
            var store = new ProfileStore(config, "shutdown");
            store.openMedia(true);
            store.writeBlob("test", new byte[8 * 1024 * 1024]);
            Thread worker = AfapAgent.publish(store);
            if (worker == Thread.currentThread()) throw new AssertionError();
            System.exit(0);
        }
        if (args.length > 0) {
            AfapAgent.mutating();
            AfapAgent.failed(new IOException("after commit"));
            throw new AssertionError("Expected exit 79");
        }
        var dir = Path.of(System.getProperty("java.io.tmpdir"));
        var config = new AfapConfig(dir, dir, dir, 1, true, false, false);
        assert AfapAgent.select(config, true) == RESTORE;
        assert AfapAgent.select(config, false) == CAPTURE;
        assert AfapAgent.select(new AfapConfig(dir, dir, dir, 1, false, false, false), true) == PASS_THROUGH;
        assert AfapAgent.select(new AfapConfig(dir, dir, dir, 1, true, true, false), true) == CAPTURE;

        rollingLog(Files.createTempDirectory(dir, "afap-log-"));
        shutdown(config);
        overlay();
        var errors = new java.io.ByteArrayOutputStream();
        var original = System.err;
        try (var stream = new java.io.PrintStream(errors)) {
            System.setErr(stream);
            AfapAgent.failed(new IOException("before commit"));
            hooks();
            var started = AfapAgent.class.getDeclaredField("started");
            started.setAccessible(true);
            started.setBoolean(null, true);
            AfapAgent.failed(new IOException("lazy upload"));
            assert AfapAgent.isActive();
        } finally {
            System.setErr(original);
        }
        assert errors.toString().contains("PASS_THROUGH") && errors.toString().contains("continuing gameplay");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-XX:-UsePerfData", "-Djava.io.tmpdir=" + dir, "-cp", System.getProperty("java.class.path"),
                AgentTest.class.getName(), "mutated").redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes());
        assert child.waitFor() == 79 && output.contains("exiting 79") : output;
        System.out.println("PASS mode selection, hooks, fallback, gameplay errors and startup exit 79");
    }

    private static void rollingLog(Path dir) throws IOException {
        Path file = dir.resolve("afap.log");
        try (var first = new RollingLog(dir, 1024)) {
            first.println("first startup");
        }
        try (var second = new RollingLog(dir, 1024)) {
            second.println("second startup");
            String text = Files.readString(file);
            assert text.lines().filter(line -> line.contains("=== Startup ")).count() == 2;
            assert text.contains("first startup") && text.contains("second startup");
            for (int i = 0; i < 5; i++) second.println("batch" + i + "X".repeat(1024));
            second.trace(new IOException("trace preserved"));
        }
        assert Files.readString(file).contains("IOException: trace preserved");
        for (int i = 1; i <= 3; i++) {
            Path archive = dir.resolve("afap.log." + i);
            assert Files.readString(archive).contains("batch" + (5 - i));
            Files.delete(archive);
        }
        assert !Files.exists(dir.resolve("afap.log.4"));
        Files.delete(file);
        Files.delete(dir);
        System.out.println("PASS log append across starts and three rolling backups");
    }

    private static void overlay() {
        var progress = new RestoreOverlay();
        progress.audio = 123;
        progress.audioTotal = 246;
        progress.classes = 1500;
        progress.classTotal = 3000;
        progress.heapTotal = 10_000_000;
        progress.heapWork.set(5_000_000);
        progress.restored = 4_300_000_000L;
        assert progress.panel(RestoreOverlay.AUDIO, .1, 0).detail().equals("123 BUF");
        assert progress.panel(RestoreOverlay.GPU, .3, 0).name().equals("GPU");
        var classes = progress.panel(RestoreOverlay.CLASSES, 1, 0);
        assert classes.detail().equals("1500 CLS") && classes.percent().equals("30%");
        var heap = progress.panel(RestoreOverlay.HEAP, 3.7, 0);
        assert heap.elapsed().equals("03.7s") && heap.detail().equals("5.0M OBJ");
        var menu = progress.panel(RestoreOverlay.MENU, 4.9, .6);
        assert menu.detail().equals("RESTORE 4.3s") && menu.percent().equals("WAIT");
        assert menu.offset() > 0 && menu.offset() + menu.fill() <= 1;
        var field = new RestoreOverlay.StarField();
        int[] pixels = new int[1280 * 768];
        var frame = java.lang.foreign.MemorySegment.ofArray(pixels);
        field.draw(frame, 1280, 768, 0);
        int[] first = pixels.clone();
        long lit = Arrays.stream(first).filter(rgb -> rgb != 0).count();
        assert lit > 400 && lit < 10_000;
        field.draw(frame, 1280, 768, 1.0 / 60);
        assert !Arrays.equals(first, pixels);
        field.draw(frame, 1280, 768, 0);
        assert Arrays.equals(first, pixels);
        field.follow(640, 384, 1280, 768, .1);
        field.draw(frame, 1280, 768, 0);
        assert Arrays.equals(first, pixels);
        field.follow(1100, 120, 1280, 768, .2);
        field.draw(frame, 1280, 768, 0);
        assert !Arrays.equals(first, pixels);
        for (int i = 3; i <= 50; i++) field.follow(-1, 120, 1280, 768, i * .1);
        field.draw(frame, 1280, 768, 0);
        assert Arrays.equals(first, pixels);
        System.out.println("PASS overlay counters, timer, star motion, cursor parallax and recentering");
    }

    private static void shutdown(AfapConfig config) throws Exception {
        Path dir = Files.createTempDirectory(config.cacheDir(), "exit-");
        try {
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                    "-XX:-UsePerfData", "--enable-native-access=ALL-UNNAMED", "-Djava.io.tmpdir=" + config.cacheDir(),
                    "-cp", System.getProperty("java.class.path"), AgentTest.class.getName(), "publish", dir.toString())
                    .redirectErrorStream(true).start();
            String output = new String(child.getInputStream().readAllBytes());
            assert child.waitFor() == 0 && output.contains("published publishMs=") : output;
            var fixture = new AfapConfig(dir, dir, dir, 1, true, false, false);
            try (var store = new ProfileStore(fixture, "shutdown")) {
                store.openMedia(true);
                assert store.published() && store.readBlob("test").length == 8 * 1024 * 1024;
            }
        } finally {
            try (var files = Files.walk(dir)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("PASS asynchronous publish, immediate System.exit, shutdown wait and writer release");
    }

    private static void hooks() throws ReflectiveOperationException {
        var loader = AgentTest.class.getClassLoader();
        var capture = new BytecodeHooks(CAPTURE, Set.of());
        var restore = new BytecodeHooks(RESTORE, Set.of(LOADER));
        var writer = new ClassWriter(0);
        writer.visit(V27, ACC_PUBLIC, LOADER, null, "java/lang/Object", null);
        writer.visitField(ACC_STATIC, "bad", "F", null, 2).visitEnd();
        for (String name : List.of("init", "<clinit>")) {
            boolean init = name.equals("init");
            var method = writer.visitMethod(init ? ACC_PUBLIC : ACC_STATIC, name, init ? "(Ljava/util/Map;)V" : "()V", null, null);
            method.visitCode();
            method.visitInsn(NOP);
            method.visitInsn(RETURN);
            method.visitMaxs(0, init ? 2 : 0);
            method.visitEnd();
        }
        byte[] source = writer.toByteArray();
        assert capture.transform(loader, LOADER, null, null, source) == null;
        var mode = AfapAgent.class.getDeclaredField("mode");
        mode.setAccessible(true);
        mode.set(null, CAPTURE);
        assert capture.transform(null, LOADER, null, null, null) == null;
        assert restore.transform(ClassLoader.getPlatformClassLoader(), LOADER, null, null, null) == null;
        for (String name : List.of("io/github/cyrrp/afap/X", "org/objectweb/asm/X", "com/github/luben/zstd/X",
                "org/lwjgl/opengl/GL20", "org/lwjgl/opengl/GL43"))
            assert restore.transform(loader, name, null, null, null) == null;
        ClassNode a = parse(capture.transform(loader, LOADER, null, null, source));
        var body = a.methods.getFirst().instructions;
        assert a.methods.size() == 2 && ((MethodInsnNode) body.getFirst()).name.equals("begin");
        assert body.size() == 3 && body.get(1).getOpcode() == NOP && body.getLast().getOpcode() == RETURN;

        byte[] title = titleScreen();
        body = parse(capture.transform(loader, TITLE, null, null, title)).methods.getFirst().instructions;
        var skip = (JumpInsnNode) body.get(4);
        assert skip.getOpcode() == IFNE && skip.label.getPrevious() instanceof MethodInsnNode hook
                && hook.name.equals("capture") && hook.getPrevious() instanceof FieldInsnNode flag
                && flag.getOpcode() == PUTSTATIC && flag.name.equals("initedCodex");
        assert body.getLast().getOpcode() == RETURN;
        mode.set(null, RESTORE);
        // The game's session assignment and initedCodex guard must both run.
        assert restore.transform(loader, TITLE, null, null, title) == null;
        assert new BytecodeHooks(RESTORE, Set.of(TITLE)).transform(loader, TITLE, null, null, title) == null;
        var freeze = new BytecodeHooks(RESTORE, Set.of("fixture/Freeze"));
        var frozen = parse(freeze.transform(loader, "fixture/Freeze", null, null, source));
        assert frozen.fields.getFirst().value.equals(2f) && frozen.methods.size() == 1;
        assert frozen.methods.getFirst().instructions.getFirst().getOpcode() == NOP;
        var ui = new BytecodeHooks(RESTORE, Set.of(TITLE), true);
        var hooked = parse(ui.transform(loader, TITLE, null, null, title));
        assert hooked.methods.getFirst().instructions.size() == parse(title).methods.getFirst().instructions.size();
        var render = hooked.methods.getLast().instructions;
        assert render.getLast().getOpcode() == RETURN && render.getLast().getPrevious() instanceof MethodInsnNode close
                && close.name.equals("menuRendered");
        // Even a completely unreadable optional target must not invoke failed() after mutation.
        assert new BytecodeHooks(RESTORE, Set.of(), true).transform(loader, TITLE, null, null, new byte[0]) == null;
        assert AfapAgent.isActive();
        ClassNode b = parse(restore.transform(loader, LOADER, null, null, source));
        assert b.methods.size() == 1 && b.fields.getFirst().value.equals(2f);
        body = b.methods.getFirst().instructions;
        assert body.size() == 2 && ((MethodInsnNode) body.getFirst()).name.equals("restore");
        restore.finishRestore();
        assert parse(restore.transform(loader, LOADER, null, null, source)).methods.size() == 2;
    }

    private static byte[] titleScreen() {
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(V27, ACC_PUBLIC, TITLE, null, "java/lang/Object", null);
        writer.visitField(ACC_STATIC, "initedCodex", "Z", null, null).visitEnd();
        writer.visitField(ACC_PRIVATE, "session", "Ljava/util/Map;", null, null).visitEnd();
        var init = writer.visitMethod(ACC_PUBLIC, "init", "(Ljava/util/Map;)V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitVarInsn(ALOAD, 1);
        init.visitFieldInsn(PUTFIELD, TITLE, "session", "Ljava/util/Map;");
        init.visitFieldInsn(GETSTATIC, TITLE, "initedCodex", "Z");
        var done = new Label();
        init.visitJumpInsn(IFNE, done);
        String campaign = "com/fs/starfarer/campaign/CampaignEngine";
        init.visitMethodInsn(INVOKESTATIC, campaign, "getInstance", "()L" + campaign + ";", false);
        init.visitInsn(POP);
        init.visitMethodInsn(INVOKESTATIC, "com/fs/starfarer/api/impl/codex/CodexDataV2", "init", "()V", false);
        init.visitMethodInsn(INVOKESTATIC, campaign, "resetInstance", "()V", false);
        init.visitInsn(ICONST_1);
        init.visitFieldInsn(PUTSTATIC, TITLE, "initedCodex", "Z");
        init.visitLabel(done);
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        var render = writer.visitMethod(ACC_PUBLIC, "render", "(F)V", null, null);
        render.visitCode();
        render.visitInsn(RETURN);
        render.visitMaxs(0, 0);
        render.visitEnd();
        return writer.toByteArray();
    }

    private static ClassNode parse(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }
}
