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

        shutdown(config);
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
        assert body.get(1).getOpcode() == NOP && ((MethodInsnNode) body.get(2)).name.equals("capture");
        mode.set(null, RESTORE);
        ClassNode b = parse(restore.transform(loader, LOADER, null, null, source));
        assert b.methods.size() == 1 && b.fields.getFirst().value.equals(2f);
        body = b.methods.getFirst().instructions;
        assert body.size() == 2 && ((MethodInsnNode) body.getFirst()).name.equals("restore");
        restore.finishRestore();
        assert parse(restore.transform(loader, LOADER, null, null, source)).methods.size() == 2;
    }

    private static ClassNode parse(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }
}
