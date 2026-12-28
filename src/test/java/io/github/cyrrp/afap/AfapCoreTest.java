package io.github.cyrrp.afap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.*;
import java.lang.invoke.*;
import java.lang.ref.*;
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
    private static byte[][] payload;

    public static void main(String[] args) throws Throwable {
        if (!AfapCoreTest.class.desiredAssertionStatus()) throw new AssertionError("Tests require -ea");
        System.clearProperty("afap.gameDir");
        System.clearProperty("afap.cacheDir");
        System.out.println("AFAP on " + Runtime.version());
        Path dir = Files.createTempDirectory("afap-test-");
        try {
            var config = fixture(dir);
            if (args.length == 1 && args[0].equals("limited")) {
                limitedMedia(config);
                limitedCapture(config);
                return;
            }
            malformedJars(config);
            ddsCache(config);
            profiles(config);
            profiling(fixture(Files.createDirectory(dir.resolve("profiling"))));
            flatLayout(fixture(Files.createDirectory(dir.resolve("flat"))));
            profileInputs(fixture(Files.createDirectory(dir.resolve("profile-inputs"))));
            diagnostics(fixture(Files.createDirectory(dir.resolve("diagnostics"))));
            mediaBatches(config);
            generatedCaches(fixture(Files.createDirectory(dir.resolve("generated"))));
            streamedHeap(config);
            abortedCapture(config);
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx64m", "-XX:-UsePerfData", "-ea", "--enable-native-access=ALL-UNNAMED",
                    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                    "-cp", System.getProperty("java.class.path"), AfapCoreTest.class.getName(), "limited")
                    .inheritIO().start();
            if (child.waitFor() != 0) throw new AssertionError("Limited heap capture failed");
            luna(config);
            warm(config);
            loaders(config);
            customUrlLoaders(config);
            futures();
            versionChecks(config);
            shaders();
            lazyTextures(config);
            handles(config);
            missingFieldTypes(config);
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
        assert defaults.cacheDir().equals(afap.resolve("cache")) && defaults.overlay();
        Files.writeString(afap.resolve("afap.properties"), "cacheDir=../../cache\nverboseLog=true\noverlay=false\n");
        System.setProperty("afap.forceRebuild", "true");
        try {
            var config = AfapConfig.load(afap);
            assert config.cacheDir().equals(game.resolve("cache")) && config.verboseLog() && config.forceRebuild();
            assert !config.overlay();
            System.setProperty("afap.overlay", "true");
            assert AfapConfig.load(afap).overlay();
            System.setProperty("afap.overlay", "false");
            assert !AfapConfig.load(afap).overlay();
        } finally {
            System.clearProperty("afap.overlay");
            System.clearProperty("afap.forceRebuild");
        }
        System.out.println("PASS configuration and overrides");
        return AfapConfig.load(afap);
    }

    private static void malformedJars(AfapConfig config) throws Exception {
        Path dir = Files.createDirectories(config.gameDir().resolve("mods/Demo Mod/jars"));
        Path jar = dir.resolve("Placeholder.JAR");
        String original = ProfileStore.fingerprint(config, FLAGS);
        Files.createFile(jar);
        String empty = ProfileStore.fingerprint(config, FLAGS);
        assert !empty.equals(original);
        Files.writeString(jar, "fixture");
        String fixture = ProfileStore.fingerprint(config, FLAGS);
        assert !fixture.equals(empty);
        assert fixture.equals(ProfileStore.fingerprint(config, FLAGS));
        Files.delete(jar);
        assert original.equals(ProfileStore.fingerprint(config, FLAGS));
        // .build directories and missing enabled mod IDs are ignored instead of failing startup.
        Path buildJar = Files.createDirectories(config.gameDir().resolve("mods/Demo Mod/.build")).resolve("fake.jar");
        var scriptKey = ProfileStore.scriptKey(config);
        Files.writeString(buildJar, "not-a-zip");
        assert original.equals(ProfileStore.fingerprint(config, FLAGS));
        assert scriptKey.equals(ProfileStore.scriptKey(config));
        Files.delete(buildJar);
        Files.writeString(config.gameDir().resolve("mods/enabled_mods.json"), "{\"enabledMods\":[\"demo\",\"missing_mod_id\",\"patchlib\"]}");
        assert original.equals(ProfileStore.fingerprint(config, FLAGS));
        Files.writeString(config.gameDir().resolve("mods/enabled_mods.json"), "{\"enabledMods\":[\"demo\"]}");
        System.out.println("PASS malformed JARs, .build skip, and missing enabled mod tolerance");
    }

    private static void ddsCache(AfapConfig config) throws Exception {
        String key = "com.fs.starfarer.settings.paths.mods";
        Path mods = Files.createDirectory(config.gameDir().resolve("alternate"));
        Path enabled = Files.writeString(mods.resolve("enabled_mods.json"), "{\"enabledMods\":[]}");
        Files.write(enabled, new byte[]{(byte) 0xff}, StandardOpenOption.APPEND);
        System.setProperty(key, "../alternate");
        try {
            String missing = ProfileStore.fingerprint(config, FLAGS);
            Path dds = Files.createDirectory(mods.resolve("DDSCache"));
            String empty = ProfileStore.fingerprint(config, FLAGS);
            assert !missing.equals(empty);
            Path file = Files.writeString(dds.resolve("ship.dds"), "one");
            String first = ProfileStore.fingerprint(config, FLAGS);
            assert !first.equals(empty);
            Files.writeString(file, "changed");
            String changed = ProfileStore.fingerprint(config, FLAGS);
            assert !first.equals(changed);
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1234567890000L));
            String touched = ProfileStore.fingerprint(config, FLAGS);
            assert !touched.equals(changed);
            Files.delete(file);
            assert empty.equals(ProfileStore.fingerprint(config, FLAGS));
            Files.delete(dds);
            assert missing.equals(ProfileStore.fingerprint(config, FLAGS));
        } finally {
            System.clearProperty(key);
        }
        System.out.println("PASS DDSCache creation, edits, mtime and removal under custom mods path");
    }

    private static void profiling(AfapConfig cfg) throws Exception {
        String normal = ProfileStore.fingerprint(cfg, FLAGS);
        Path core = cfg.gameDir().resolve("starsector-core");
        for (String file : List.of("fr.vmparams", "fr.linux.vmparams", "vmparams", "Miko_Simple.txt", "core", "core.1234"))
            Files.writeString(core.resolve(file), "-XX:StartFlightRecording=filename=one.jfr");
        var flags = new ArrayList<>(FLAGS);
        flags.addAll(List.of("-XX:StartFlightRecording", "-XX:FlightRecorderOptions=stackdepth=128",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints", "-XX:+PreserveFramePointer",
                "-XX:+HeapDumpOnOutOfMemoryError", "-XX:HeapDumpPath=./dump.hprof", "-XX:ErrorFile=hs_err_pid%p.log"));
        assert normal.equals(ProfileStore.fingerprint(cfg, flags));
        flags.set(FLAGS.size(), "-XX:StartFlightRecording=settings=profile,filename=two.jfr,dumponexit=true");
        Files.writeString(core.resolve("hotspot-pid-6232-id-1-2026_12_28_13_18_31.jfr"), "output");
        assert normal.equals(ProfileStore.fingerprint(cfg, flags));
        assert normal.equals(ProfileStore.fingerprint(cfg, FLAGS));
        for (String input : List.of("-XX:StartFlightRecordingOther=1", "-XX:+UseG1GC", "-Dexample=test.jfr",
                "-javaagent:profiler.jar", "-agentpath:profiler.so", "-agentlib:jdwp=transport=dt_socket")) {
            flags.add(input);
            assert !normal.equals(ProfileStore.fingerprint(cfg, flags)) : input;
            flags.removeLast();
        }
        String cp = System.getProperty("java.class.path");
        try {
            System.setProperty("java.class.path", cp + File.pathSeparator + "extra.jar");
            assert !normal.equals(ProfileStore.fingerprint(cfg, FLAGS));
        } finally {
            System.setProperty("java.class.path", cp);
        }
        System.out.println("PASS JFR on/off, launch files, classpath and agents");
    }

    private static void flatLayout(AfapConfig cfg) throws Exception {
        Path game = cfg.gameDir(), nested = game.resolve("starsector-core");
        try (var files = Files.list(nested)) {
            for (var file : files.toList()) Files.move(file, game.resolve(file.getFileName()));
        }
        Files.delete(nested);
        Files.createFile(game.resolve("starfarer.api.jar"));
        String paths = "com.fs.starfarer.settings.paths.";
        System.setProperty(paths + "mods", "./mods");
        System.setProperty(paths + "saves", "./saves");
        try {
            assert ProfileStore.savesDir(cfg).equals(game.resolve("saves"));
            String initial = ProfileStore.fingerprint(cfg, FLAGS);
            var scripts = ProfileStore.scriptKey(cfg);
            Files.writeString(game.resolve("Miko_Simple.txt"), "-XX:StartFlightRecording");
            Files.writeString(game.resolve("session.jfr"), "output");
            for (String folder : List.of("mods/Disabled", "saves", "screenshots", "prefs")) {
                Files.writeString(Files.createDirectories(game.resolve(folder)).resolve("ignored.java"), "A");
            }
            assert initial.equals(ProfileStore.fingerprint(cfg, FLAGS));
            assert scripts.equals(ProfileStore.scriptKey(cfg));
            for (String folder : List.of("data/scripts", "graphics", "sounds", "native/linux", "mods/Demo Mod")) {
                Path file = Files.createDirectories(game.resolve(folder)).resolve("included.java");
                Files.writeString(file, "A");
                assert !initial.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
                assert !scripts.equals(ProfileStore.scriptKey(cfg)) : file;
                Files.delete(file);
            }
            assert initial.equals(ProfileStore.fingerprint(cfg, FLAGS));
            Files.writeString(game.resolve("fr.jar"), "new");
            assert !initial.equals(ProfileStore.fingerprint(cfg, FLAGS));
            assert !scripts.equals(ProfileStore.scriptKey(cfg));
        } finally {
            System.clearProperty(paths + "mods");
            System.clearProperty(paths + "saves");
        }
        System.out.println("PASS flat Linux game paths, assets, scripts and exclusions");
    }

    private static void profileInputs(AfapConfig cfg) throws Exception {
        Path game = cfg.gameDir(), mod = game.resolve("mods/Demo Mod");
        Path miko = Files.createDirectories(game.resolve("mikohime"));
        String original = ProfileStore.fingerprint(cfg, FLAGS);
        for (Path root : List.of(game.resolve("starsector-core"), miko, mod)) {
            for (String name : List.of("session.LOG", "miko.log.1", "miko.LOG.2.GZ", "events.log.2026-12-25.zip",
                    "debug.log-2026-12-25", "debug.log.lck", "debug.log.2.lock", "debug.log.xz", "starsector.log.3",
                    "afap.log.1", "Log.txt", "logs/DebugLog.txt", "bin/GPU_log.txt", "editor.swp", "settings.json~",
                    "logs/2026/12/25/a.log", "logs/empty/.DS_Store", "nested/subdir/file.tmp",
                    "profile.JFR", "trace.jfr.gz", "trace.jfr.part", "profile.jfc", "java_pid321.hprof",
                    "dump.hprof.gz", "hs_err_pid321.mdmp", "hs_err_pid543.dmp", ".idea/workspace.xml",
                    ".vscode/settings.json", ".settings/org.eclipse.jdt.core.prefs", ".project", ".classpath",
                    "mod.iml", "project.iws", "mod.ipr", "project.code-workspace")) {
                Path file = root.resolve(name);
                Files.createDirectories(file.getParent());
                Files.writeString(file, "begin");
                assert original.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
                Files.writeString(file, "begin and end");
                assert original.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
                Files.delete(file);
                assert original.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
            }
        }
        var scripts = ProfileStore.scriptKey(cfg);
        Files.writeString(mod.resolve(".idea/temp.java"), "not a script");
        assert scripts.equals(ProfileStore.scriptKey(cfg));
        for (String path : List.of("logs/settings.json", "logs/a.log.jar", "data/log.txt", "starsector.log.json",
                "test.jfr.json", "data/ship.hprof.csv", ".idea-data/mod_info.json", "settings.json",
                "vmparams", "fr.vmparams", "fr.linux.vmparams", "Miko_Simple.txt", "core", "core.123", "data/.vscode.json",
                "logs/2026/12/25/settings.csv", "logging/full.properties", "asset.zip", "mod.log.1.json")) {
            Path file = mod.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "A");
            String added = ProfileStore.fingerprint(cfg, FLAGS);
            assert !original.equals(added) : file;
            var time = Files.getLastModifiedTime(file);
            Files.writeString(file, "B");
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(time.toMillis() + 2000));
            assert !added.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
            Files.delete(file);
            assert original.equals(ProfileStore.fingerprint(cfg, FLAGS)) : file;
        }

        // Recreate with identical timestamps in reverse order, including below the fork limit.
        var names = List.of("z.json", "A.json", "mid.json", "b/data/x", "a/data/y",
                "a/data/deep/sub/z", "a/data/deep/sub/a", "a/data/deep/new/file");
        var time = java.nio.file.attribute.FileTime.fromMillis(1700000000000L);
        Path tree = mod.resolve("ordering");
        String expected = null;
        for (var order : List.of(names, names.reversed())) {
            for (String name : order) {
                Path file = tree.resolve(name);
                Files.createDirectories(file.getParent());
                Files.setLastModifiedTime(Files.writeString(file, name), time);
            }
            String key = ProfileStore.fingerprint(cfg, FLAGS);
            if (expected != null) assert expected.equals(key);
            expected = key;
            try (var paths = Files.walk(tree)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        assert original.equals(ProfileStore.fingerprint(cfg, FLAGS));
        Path other = Files.createDirectories(game.resolve("mods/Other"));
        Files.writeString(other.resolve("mod_info.json"), "{\"id\":\"other\"}");
        Path enabled = game.resolve("mods/enabled_mods.json");
        Files.writeString(enabled, "{\"enabledMods\":[\"demo\",\"other\"]}");
        String ordered = ProfileStore.fingerprint(cfg, FLAGS);
        Files.writeString(enabled, "{\"enabledMods\":[\"other\",\"demo\"]}");
        assert !ordered.equals(ProfileStore.fingerprint(cfg, FLAGS));
        System.out.println("PASS rotated logs, empty subtrees, sorted metadata and preserved mod order");
    }

    private static void diagnostics(AfapConfig cfg) throws Exception {
        Path game = cfg.gameDir(), mod = game.resolve("mods/Demo Mod");
        Path baseline = cfg.cacheDir().resolve(ProfileDiagnostics.FILE);
        var original = System.err;
        var buffer = new ByteArrayOutputStream();
        try (var err = new PrintStream(buffer, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setErr(err);
            var first = new ProfileDiagnostics(cfg);
            String key = ProfileStore.profile(cfg, FLAGS, first).fingerprint();
            try (var store = new ProfileStore(cfg, key)) {
                store.trackInputs(first, true, false);
                assert !Files.exists(baseline);
                store.writeBlob("test", new byte[]{1});
                store.publish();
                assert Files.isRegularFile(baseline);
            }
            assert buffer.toString().contains("No previous profile metadata");
            byte[] good = Files.readAllBytes(baseline);
            buffer.reset();
            var hit = new ProfileDiagnostics(cfg);
            assert key.equals(ProfileStore.profile(cfg, FLAGS, hit).fingerprint());
            assert hit.prepare(key, false, true) == null && buffer.size() == 0;
            Files.writeString(mod.resolve("asset.txt"), "ABC");
            Files.delete(game.resolve("starsector-core/vmparams"));
            Files.delete(game.resolve("starsector-core/fr.jar"));
            Files.writeString(Files.createDirectories(mod.resolve("logs/day")).resolve("settings.json"), "new");
            var next = new ProfileDiagnostics(cfg);
            String changed = ProfileStore.profile(cfg, List.of("-Dsecret=privateValue"), next).fingerprint();
            try (var store = new ProfileStore(cfg, changed)) {
                store.trackInputs(next, true, false);
                // Interrupted captures must not replace the baseline.
            }
            String text = buffer.toString(java.nio.charset.StandardCharsets.UTF_8).replace('\\', '/');
            assert text.contains("Modified mods/Demo Mod/asset.txt size=1->3 mtimeNs=") : text;
            assert text.contains("Removed starsector-core/fr.jar") && !text.contains("vmparams") : text;
            assert text.contains("Added mods/Demo Mod/logs/day/settings.json") : text;
            assert text.contains("JVM arguments") && !text.contains("privateValue") : text;
            assert Arrays.equals(good, Files.readAllBytes(baseline));
            buffer.reset();
            for (int i = 0; i < 65; i++) Files.writeString(mod.resolve("file" + i), "1");
            var many = new ProfileDiagnostics(cfg);
            String manyKey = ProfileStore.profile(cfg, FLAGS, many).fingerprint();
            try (var store = new ProfileStore(cfg, manyKey)) {
                store.trackInputs(many, true, false);
            }
            assert buffer.toString().contains("Additional changes omitted=") : buffer;
            buffer.reset();
            Files.write(baseline, new byte[]{1, 2});
            var recover = new ProfileDiagnostics(cfg);
            ProfileStore.profile(cfg, FLAGS, recover);
            try (var store = new ProfileStore(cfg, manyKey)) {
                store.trackInputs(recover, true, false);
                store.writeBlob("test", new byte[]{2});
                store.publish();
                assert store.published();
                store.quarantine(manyKey, "test");
                var again = new ProfileDiagnostics(cfg);
                ProfileStore.profile(cfg, FLAGS, again);
                store.trackInputs(again, true, false);
            }
            assert buffer.toString().contains("Cache comparison skipped") : buffer;
            assert buffer.toString().contains("matching snapshot quarantined") : buffer;
            assert buffer.toString().contains("Same profile") : buffer;
            Files.delete(baseline);
            var previous = new ProfileDiagnostics(cfg);
            ProfileStore.profile(cfg, FLAGS, previous);
            try (var store = new ProfileStore(cfg, manyKey)) {
                store.trackInputs(previous, false, true);
                assert !Files.exists(baseline);
                store.commitInputs();
                assert Files.isRegularFile(baseline);
            }
        } finally {
            System.setErr(original);
        }
        try (var files = Files.newDirectoryStream(cfg.cacheDir(), ".afap-inputs-*")) {
            assert !files.iterator().hasNext();
        }
        System.out.println("PASS cache diagnostics, bounded changes, rollback, corruption, quarantine and restore");
    }

    private static void profiles(AfapConfig config) throws Exception {
        Files.createDirectories(config.gameDir().resolve("mikohime/windows"));
        String fingerprint = ProfileStore.fingerprint(config, FLAGS);
        assert !fingerprint.equals(ProfileStore.fingerprint(config, FLAGS.reversed()));
        assert fingerprint.equals(ProfileStore.fingerprint(config, FLAGS));
        // Non-semantic JVM flags, afap.properties, and raw launcher files must not bust the cache.
        assert fingerprint.equals(ProfileStore.fingerprint(config, List.of(
                "-Xmx16g", "-Xms16g", "-Xlog:gc+init", "-Dafap.verboseLog=true", "-Dafap.forceRebuild=true",
                "-Djdk.xml.maxElementDepth=0", "-javaagent:../mods/AFAP/agent/AFAPAgent.jar",
                "-javaagent:fr.jar", "-javaagent:prepatcher.jar")));
        for (String ignored : List.of("mods/AFAP/afap.properties", "Miko_Simple.txt",
                "mods/Demo Mod/afap.log.1", "mods/Demo Mod/afap.log.2", "mods/Demo Mod/afap.log.3",
                "starsector-core/fr.vmparams.afap-install-1")) {
            Files.writeString(config.gameDir().resolve(ignored), " ", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            assert fingerprint.equals(ProfileStore.fingerprint(config, FLAGS)) : ignored;
        }
        for (String file : List.of("mods/Demo Mod/asset.txt", "mods/Duplicate/mod_info.json",
                "mikohime/windows/OpenAL64.dll", "mikohime/miko_jxp.properties")) {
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
        assert withLuna.equals(fingerprint);
        Files.writeString(luna.resolve("demo.json.data"), "{\"enabled\":false}");
        String editedLuna = ProfileStore.fingerprint(config, FLAGS);
        assert editedLuna.equals(withLuna);
        Path agent = Files.createDirectories(config.modDir().resolve("agent")).resolve("AFAPAgent.jar");
        Files.writeString(agent, "build 1");
        assert withLuna.equals(ProfileStore.fingerprint(config, FLAGS));
        Files.writeString(agent, "build 2");
        assert withLuna.equals(ProfileStore.fingerprint(config, FLAGS));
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
            assert !Files.exists(pack);
            store.writeBlob("test", data);
            store.writeBlob("empty", new byte[0]);
            assert !store.published();
            try {
                store.readBlob("test");
                throw new AssertionError("Read an unpublished profile");
            } catch (FileNotFoundException expected) { /* staging is private */ }
            store.publish();
            assert store.published() && Arrays.equals(store.readBlob("test"), data);
            assert Files.size(pack) < 128;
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
            store.writeBlob("test", data);
            store.publish();
            assert !Files.exists(pack.resolveSibling("audio.pack"));
        }
        try (var reader = new ProfileStore(config, fingerprint)) {
            assert Arrays.equals(data, reader.readMedia(texture));
        }
        System.out.println("PASS Zstd, shared packs, writer lock, atomic publish and quarantine");
    }

    private static void generatedCaches(AfapConfig config) throws Throwable {
        Path mods = config.gameDir().resolve("mods");
        Path prepatcher = Files.createDirectory(mods.resolve("Renamed prepatcher"));
        Path shaders = Files.createDirectory(mods.resolve("Renamed shaders"));
        Files.writeString(prepatcher.resolve("mod_info.json"), "{\"id\":\"starsector_prepatcher\"}");
        Files.writeString(shaders.resolve("mod_info.json"), "{\"id\":\"shaderLib\"}");
        Files.writeString(mods.resolve("enabled_mods.json"),
                "{\"enabledMods\":[\"demo\",\"starsector_prepatcher\",\"shaderLib\"]}");
        var profile = ProfileStore.profile(config, FLAGS);
        Path bindings = Files.createDirectory(prepatcher.resolve("cache")).resolve("bindings.cache");
        assert profile.equals(ProfileStore.profile(config, FLAGS));
        Files.writeString(bindings, "cold");
        Path normal = Files.createDirectory(profile.normals()).resolve("ship_normal.png");
        Files.write(normal, new byte[]{42});
        assert profile.equals(ProfileStore.profile(config, FLAGS));
        Files.writeString(bindings, "rewritten");
        Files.write(normal, new byte[]{43, 44});
        assert profile.equals(ProfileStore.profile(config, FLAGS));
        Files.writeString(bindings.resolveSibling("other.bin"), "asset");
        var other = ProfileStore.profile(config, FLAGS);
        assert !profile.equals(other);
        Files.delete(bindings);
        assert other.equals(ProfileStore.profile(config, FLAGS));
        Files.writeString(prepatcher.resolve("prepatcher.properties"), "patch.enabled=false");
        assert !other.equals(ProfileStore.profile(config, FLAGS));

        try (var store = new ProfileStore(config, "generated")) {
            WarmCapture.start(store, config, profile.normals());
            String path = "cache/ship_normal.png";
            var loader = new com.genir.renderer.overrides.loading.FileLoaderFast();
            try (var input = loader.loadInputStream(path, null, false)) {
                assert Arrays.equals(input.readAllBytes(), new byte[]{43, 44});
            }
            Files.write(profile.normals().resolve("indexed_normal.png"), new byte[]{2});
            try (var input = loader.loadInputStream("cache/indexed_normal.png", null, false)) {
                assert input.read() == 1;
            }
            expectMiss(path, "another-mod", false);
            expectMiss(path, null, true);
            expectMiss("cache/../cache/ship_normal.png", null, false);
            expectMiss("cache/missing_normal.png", null, false);
            var busy = new RuntimeException("busy");
            try {
                WarmCapture.generatedNormal(busy, path, null, false);
                throw new AssertionError("Masked unrelated error");
            } catch (RuntimeException e) { assert e == busy; }
            WarmCapture.finish();
            expectMiss(path, null, false);
        }
        Path index = profile.normals().resolve("prepatcher-normal-content.bin");
        try (var store = new ProfileStore(config, "switch-normal-set")) {
            store.writeBlob("test", new byte[]{1});
            store.publish();
            assert store.matchesNormals(null) && store.matchesNormals(profile.normals());
            Files.write(index, new byte[]{1, 2, 3});
            var modified = Files.getLastModifiedTime(index);
            assert !store.matchesNormals(profile.normals());
            store.writeBlob("test", new byte[]{2});
            store.captureNormals(profile.normals());
            store.publish();
            assert store.matchesNormals(profile.normals());
            Files.write(index, new byte[]{3, 2, 1});
            Files.setLastModifiedTime(index, modified);
            assert !store.matchesNormals(profile.normals());
            Files.write(index, new byte[]{1, 2, 3});
            assert store.matchesNormals(profile.normals());
            Files.delete(index);
            assert !store.matchesNormals(profile.normals());
        }
        System.out.println("PASS published normal index and profile switching");
        System.out.println("PASS generated caches, normal lookups and mod filters");
    }

    private static RuntimeException missingResource(String path) {
        return new RuntimeException("Resource [" + path + "] not found in game and mod resources.");
    }

    private static void expectMiss(String path, String filter, boolean withoutMods) throws Throwable {
        var missing = missingResource(path);
        try {
            WarmCapture.generatedNormal(missing, path, filter, withoutMods);
            throw new AssertionError("Unexpected fallback for " + path);
        } catch (RuntimeException e) { assert e == missing; }
    }

    private static void mediaBatches(AfapConfig base) throws Exception {
        Path cache = base.cacheDir().resolve("batches");
        var config = new AfapConfig(base.modDir(), base.gameDir(), cache, 1, true, false, false);
        Path pack = cache.resolve("media/textures.pack");
        Path index = pack.resolveSibling("index.zst");
        var scratch = ByteBuffer.allocateDirect(6).putInt(1, 123).position(1).limit(5);
        var original = ByteBuffer.allocate(4).putInt(123).array();
        ProfileStore.MediaRef first, large, exact;
        try (var store = new ProfileStore(config, "batch", 8, 4)) {
            store.openDecode();
            first = store.putMedia(TEXTURE, scratch);
            assert scratch.position() == 1 && scratch.limit() == 5;
            scratch.putInt(1, 456);
            assert first.equals(store.putMedia(TEXTURE, original));
            assert !Files.exists(pack);
            store.putMedia(AUDIO, scratch); // exactly fills first batch
            long size = Files.size(pack);
            assert first.equals(store.putMedia(TEXTURE, original));
            assert !Files.exists(index);
            assert store.remember(first, original) && !store.canDecode(1);
            assert !store.remember(new ProfileStore.MediaRef(AUDIO, first.hash()), original);
            assert store.remember(new ProfileStore.MediaRef(SCRIPTS, first.hash()), original);
            store.flushMedia();
            assert Files.size(pack) == size && store.canDecode(4);
            store.putMedia(AUDIO, new byte[3]);
            large = store.putMedia(TEXTURE, new byte[17]);
            exact = store.putMedia(TEXTURE, new byte[8]);
            store.writeBlob("test", original);
            store.publish(); // no pending bytes, but a dirty index
        }
        long size = Files.size(pack);
        try (var store = new ProfileStore(config, "batch", 8, 4)) {
            assert Arrays.equals(store.readMedia(first), original);
            assert store.readMedia(large).length == 17 && store.readMedia(exact).length == 8;
            store.openDecode();
            assert Arrays.equals(store.decoded(first), original);
            store.putMedia(TEXTURE, new byte[11]);
            assert Files.size(pack) > size;
        }
        assert Files.size(pack) == size; // discarded before the next index commit

        Path blocked = pack.resolveSibling("janino.pack");
        Files.createDirectory(blocked);
        try (var store = new ProfileStore(config, "batch", 8, 4)) {
            store.writeBlob("test", new byte[1]);
            store.putMedia(TEXTURE, new byte[13]);
            try {
                store.putMedia(SCRIPTS, new byte[8]);
                throw new AssertionError("Expected failed pack write");
            } catch (IOException expected) { /* path is a directory */ }
            try {
                store.publish();
                throw new AssertionError("Published after a failed batch");
            } catch (IOException expected) { assert expected.getMessage().contains("Incomplete media"); }
        }
        Files.delete(blocked);
        assert Files.size(pack) == size;
        try (var store = new ProfileStore(config, "batch")) {
            assert Arrays.equals(original, store.readBlob("test"));
            assert Arrays.equals(original, store.readMedia(first));
        }
        System.out.println("PASS media batching, buffer ownership, decode budget, rollback and publication");
    }

    private static void limitedMedia(AfapConfig config) throws Exception {
        var buffer = ByteBuffer.allocateDirect(256 * 1024);
        var refs = new ArrayList<ProfileStore.MediaRef>();
        try (var store = new ProfileStore(config, "media-stress", 4L << 20, 1L << 20)) {
            for (int i = 0; i < 512; i++) refs.add(store.putMedia(TEXTURE, buffer.putInt(0, i)));
            store.writeBlob("test", new byte[1]);
            store.publish();
        }
        try (var store = new ProfileStore(config, "media-stress")) {
            for (int i = 0; i < refs.size(); i++)
                assert ByteBuffer.wrap(store.readMedia(refs.get(i))).getInt() == i;
        }
        System.out.println("PASS 128 MiB of unique media under -Xmx64m");
    }

    private static void limitedCapture(AfapConfig config) throws Exception {
        // More than one chunk. The live arrays and even one extra full copy cannot fit together.
        payload = new byte[5120][8192];
        try (var store = new ProfileStore(config, "limited")) {
            HeapSnapshot.capture(store, new LoaderRegistry(GAME), root("payload"));
            store.publish();
            int size = Integer.parseInt(Files.readString(config.cacheDir().resolve("profiles/limited/heap.size")));
            assert size > 40 * 1024 * 1024 && size * 2L > Runtime.getRuntime().maxMemory();
            System.out.println("PASS streamed " + size + " bytes with -Xmx64m");
        }
    }

    private static void streamedHeap(AfapConfig config) throws Exception {
        Path profile = config.cacheDir().resolve("profiles/stream");
        Path length = profile.resolve("heap.size");
        Path frame = profile.resolve("heap.zst");
        byte[] data = new byte[1024 * 1024 + 17];
        new Random(73).nextBytes(data);
        try (var store = new ProfileStore(config, "stream")) {
            store.writeBlob("heap", out -> out.write(data));
            store.publish();
            assert Integer.parseInt(Files.readString(length)) == data.length;
            assert Arrays.equals(data, store.readBlob("heap"));
            for (String invalid : List.of("-1", "invalid", "" + (data.length - 1), "" + (data.length + 1))) {
                Files.writeString(length, invalid);
                try {
                    store.readBlob("heap");
                    throw new AssertionError("Wrong length accepted: " + invalid);
                } catch (IOException expected) { /* must validate the supplied size */ }
            }
            Files.delete(length);
            assert Arrays.equals(data, store.readBlob("heap"));
            Files.writeString(length, Integer.toString(data.length));
            byte[] corrupt = Files.readAllBytes(frame);
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(frame, corrupt);
            try {
                store.readBlob("heap");
                throw new AssertionError("Corrupt streaming checksum accepted");
            } catch (IOException expected) { /* consume the trailer even with an exact buffer */ }
            store.writeBlob("heap", data); // v8 one-shot Zstd.compress
            store.publish();
            assert Files.notExists(length) && Arrays.equals(data, store.readBlob("heap"));
        }
        System.out.println("PASS streaming heap, exact size, fallback, checksum and v8 frame");
    }

    private static void abortedCapture(AfapConfig config) throws Exception {
        Path profiles = config.cacheDir().resolve("profiles");
        byte[] previous = {42};
        try (var store = new ProfileStore(config, "abort")) {
            store.writeBlob("heap", previous);
            store.publish();
            store.openDecode();
            var sample = store.putMedia(AUDIO, previous);
            assert store.remember(sample, previous);
            store.flushMedia();
            previous[0] = 7;
            assert store.readMedia(sample)[0] == 42 && store.decoded(sample)[0] == 42;
            store.writeBlob("gpu", new byte[100]);
            try (var dirs = Files.newDirectoryStream(profiles, ".stage-*")) {
                assert Files.isRegularFile(dirs.iterator().next().resolve("gpu.zst"));
            }
            try {
                store.writeBlob("heap", out -> {
                    out.writeInt(7);
                    throw new IOException("cancelled");
                });
                throw new AssertionError("Lost writer error");
            } catch (IOException expected) { assert expected.getMessage().equals("cancelled"); }
            try {
                store.publish();
                throw new AssertionError("Published a partial blob");
            } catch (IOException expected) { assert expected.getMessage().contains("Incomplete"); }
        }
        try (var dirs = Files.newDirectoryStream(profiles, ".stage-*");
             var reader = new ProfileStore(config, "abort")) {
            assert !dirs.iterator().hasNext();
            assert Arrays.equals(new byte[]{42}, reader.readBlob("heap"));
        }
        System.out.println("PASS aborted capture removes stage and preserves the published profile");
    }

    public static final class Luna {
        private static Map<String, ?> settings;
        public static Map<String, ?> getSettings() { return settings; }
        public static void setSettings(Map<String, ?> next) { settings = next; }
    }

    private static void luna(AfapConfig config) throws Exception {
        Path saves = ProfileStore.savesDir(config);
        Path dir = saves.resolve("common/LunaSettings");
        Path demo = dir.resolve("demo.json.data"), dynamic = dir.resolve("dynamic.json.data");
        Luna.settings = new HashMap<>(Map.of("demo", "1", "dynamic", "2"));
        LunaTracker.loaded(Luna.class);
        LunaTracker.loading();
        Luna.settings.values();
        LunaTracker.loaded(Luna.class);
        assert Luna.settings.get("demo").equals("1");
        assert !Luna.settings.containsKey("missing");
        var reads = LunaTracker.stop();
        assert reads.equals(Set.of("demo", "missing")) && Luna.settings.getClass() == HashMap.class;
        Files.writeString(dynamic, "defaults");
        var snapshot = LunaTracker.snapshot(saves, reads);
        assert LunaTracker.changes(saves, snapshot).orElseThrow().isEmpty();
        Files.writeString(dynamic, "edit");
        assert LunaTracker.changes(saves, snapshot).orElseThrow().equals(Set.of("dynamic"));
        Files.delete(dynamic);
        assert LunaTracker.changes(saves, snapshot).orElseThrow().equals(Set.of("dynamic"));
        Path missing = Files.writeString(dir.resolve("missing.json.data"), "new");
        assert LunaTracker.changes(saves, snapshot).isEmpty();
        Files.delete(missing);
        Files.writeString(demo, "changed");
        assert LunaTracker.changes(saves, snapshot).isEmpty();
        Files.delete(demo);
        assert LunaTracker.changes(saves, snapshot).isEmpty();
        for (int i = 0; i < 4; i++) {
            LunaTracker.loaded(Luna.class);
            switch (i) {
                case 0 -> Luna.settings.values();
                case 1 -> Luna.settings.entrySet();
                case 2 -> Luna.settings.keySet();
                default -> Luna.settings.forEach((_, _) -> {});
            }
            assert LunaTracker.stop().equals(Set.of("*"));
        }
        assert LunaTracker.changes(saves, LunaTracker.snapshot(saves, Set.of("*"))).isPresent();
        var wildcard = LunaTracker.snapshot(saves, Set.of("*"));
        Files.writeString(dynamic, "any");
        assert LunaTracker.changes(saves, wildcard).isEmpty();
        System.out.println("PASS LunaSettings startup reads, iteration, defaults, add/edit/delete and hot reload");
    }

    public static final class Texture {
        public int imageWidth = 2, imageHeight = 1, width = 2, height = 1;
        public boolean hasAlpha = true;
        public ByteBuffer buffer = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).putLong(123).flip();
        public java.awt.Color mean = java.awt.Color.GRAY, weighted = java.awt.Color.RED, median = java.awt.Color.BLUE;
    }

    public static final class Sound {
        public int channels, freq;
        public ByteBuffer buffer;
    }

    private static int decodes;

    public Sound decode(InputStream stream) throws Exception {
        decodes++;
        Thread.sleep(5);
        var sound = new Sound();
        sound.channels = 2;
        sound.freq = 44100;
        sound.buffer = ByteBuffer.wrap(stream.readAllBytes());
        return sound;
    }

    private static InputStream png(String mode) throws IOException {
        byte[] source = ByteBuffer.allocate(9).putLong(0x89504e470d0a1a0aL).array();
        return WarmCapture.png(new ByteArrayInputStream(source), mode, "renamed.png", Texture.class);
    }

    private static void warm(AfapConfig config) throws Throwable {
        assert !WarmCapture.expensive(1_999_999) && WarmCapture.expensive(2_000_000);
        var decoder = new AfapCoreTest();
        var load = MethodHandles.lookup().findVirtual(AfapCoreTest.class, "decode",
                MethodType.methodType(Sound.class, InputStream.class));
        byte[] code;
        try (var in = Script.class.getResourceAsStream("AfapCoreTest$Script.class")) {
            code = Objects.requireNonNull(in).readAllBytes();
        }
        var scripts = new HashMap<String, byte[]>();
        try (var store = new ProfileStore(config, "cold")) {
            WarmCapture.start(store, config, null);
            WarmCapture.seed(scripts);
            assert scripts.isEmpty();
            scripts.put("script", code);
            var input = png("normal");
            assert WarmCapture.hit(input) == null;
            var texture = new Texture();
            Thread.sleep(5);
            WarmCapture.analyzed(texture, input);
            // A decode reference alone cannot supply the pixels.
            assert WarmCapture.hit(png("normal")) == null;
            store.putMedia(TEXTURE, texture.buffer);
            texture.buffer.putLong(0, 0);
            WarmCapture.ogg(decoder, new ByteArrayInputStream(code), load, "channels");
            store.putMedia(AUDIO, code);
            WarmCapture.finish();
            store.writeBlob("test", code);
            store.publish();
        }
        try (var store = new ProfileStore(config, "warm")) {
            WarmCapture.start(store, config, null);
            var next = new HashMap<String, byte[]>();
            WarmCapture.seed(next);
            assert Arrays.equals(next.get("script"), code);
            assert WarmCapture.hit(png("TEXTURE_ALPHA_ADDER")) == null;
            var first = (Texture) WarmCapture.hit(png("normal"));
            assert first.buffer.isDirect() && first.buffer.getLong() == 123 && first.hasAlpha;
            first.buffer.putLong(0, 0);
            var second = (Texture) WarmCapture.hit(png("normal"));
            assert first != second && second.buffer.getLong() == 123 && second.median.equals(java.awt.Color.BLUE);
            var sound = (Sound) WarmCapture.ogg(decoder, new ByteArrayInputStream(code), load, "channels");
            assert decodes == 1 && sound.channels == 2 && sound.freq == 44100;
            sound.buffer.put(0, (byte) 0);
            var other = (Sound) WarmCapture.ogg(decoder, new ByteArrayInputStream(code), load, "channels");
            assert sound != other && other.buffer.get(0) == code[0] && decodes == 1;
            WarmCapture.finish();
        }
        var key = ProfileStore.scriptKey(config);
        Path script = config.gameDir().resolve("starsector-core/demo.java");
        Files.writeString(script, "class Demo {}");
        assert !key.equals(ProfileStore.scriptKey(config));
        Files.delete(script);
        assert key.equals(ProfileStore.scriptKey(config));
        Path fr = config.gameDir().resolve("starsector-core/fr.jar");
        byte[] jar = Files.readAllBytes(fr);
        Files.write(fr, new byte[]{42}, StandardOpenOption.APPEND);
        assert !key.equals(ProfileStore.scriptKey(config));
        Files.write(fr, jar);
        for (String pack : List.of("textures", "audio", "janino"))
            Files.writeString(config.cacheDir().resolve("decode/" + pack + ".pack"), "corrupt");
        try (var store = new ProfileStore(config, "corrupt")) {
            WarmCapture.start(store, config, null);
            var next = new HashMap<String, byte[]>();
            WarmCapture.seed(next);
            assert next.isEmpty() && WarmCapture.hit(png("normal")) == null;
            WarmCapture.ogg(decoder, new ByteArrayInputStream(code), load, "channels");
            assert decodes == 2;
            WarmCapture.finish();
        }
        System.out.println("PASS cross-profile PNG/OGG, Janino, missing media and corrupt fallback");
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
        HashMap<Object, Object> bonuses = new HashMap<>() {{
            put(key, nodes);
            put(AUDIO, key);
        }};
        IdentityHashMap<Object, Object> identities = new IdentityHashMap<>();
        ConcurrentHashMap<Object, Object> concurrent = new ConcurrentHashMap<>();
        WeakHashMap<Object, Object> weak = new WeakHashMap<>();
        FutureTask<Object> task = new FutureTask<>(() -> key);
        FutureTask<Object> failure = new FutureTask<>(() -> { throw new IOException("expected"); });
        ComponentColorModel color = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_sRGB),
                true, false, Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
        Constructor<?> constructor = StringBuilder.class.getDeclaredConstructor(int.class);
        java.util.logging.LogManager manager = java.util.logging.LogManager.getLogManager();
        ScheduledExecutorService scheduled = new ScheduledThreadPoolExecutor(2);
        ShortBuffer shorts = ShortBuffer.wrap(new short[]{1, -2, 3}).position(1);
        CharBuffer text = CharBuffer.wrap("abc\u03bb").position(1).limit(3);
        CharBuffer chars = ByteBuffer.allocateDirect(6).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().put(1, 'X');
        LongBuffer longs = LongBuffer.wrap(new long[]{Long.MIN_VALUE, 42});
        DoubleBuffer doubles = ByteBuffer.allocateDirect(16).asDoubleBuffer().put(0, -0.75).asReadOnlyBuffer();
        Thread mainThread = Thread.currentThread();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 3, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<>(8));
        ByteBuffer bytes = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer ints = ByteBuffer.allocateDirect(32).asIntBuffer();
        FloatBuffer floats = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        ClassLoader loader = new URLClassLoader(new URL[0], GAME);
        WeakReference<ClassLoader> weakLoader = new WeakReference<>(loader);
        ReferenceQueue<Node> queue = new ReferenceQueue<>();
        WeakReference<Node> weakNode;
        SoftReference<Node> softNode;
        WeakReference<SoftReference<Node>> chain;
        PhantomReference<Node> phantom;
        WeakReference<Node> cleared = new WeakReference<>(null);
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger("afap.test");
        java.util.logging.Logger rootLogger = java.util.logging.Logger.getLogger("");
        java.util.logging.Logger anonymous = java.util.logging.Logger.getAnonymousLogger();
        IntUnaryOperator op = plus(41);
        Comparator<String> byLength = Comparator.comparing(String::length);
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
            weakNode = new WeakReference<>(nodes[9999], queue);
            softNode = new SoftReference<>(nodes[7777]);
            chain = new WeakReference<>(softNode);
            phantom = new PhantomReference<>(nodes[123], queue);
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

    public static final class Check implements Callable<String> {
        private final List<String> localVersions = List.of("one", "two");

        @Override public String call() {
            return Thread.currentThread().getName() + "/" + Thread.currentThread().isDaemon() + "/" + localVersions.size();
        }
    }

    private static Object[] checks;

    private static void versionChecks(AfapConfig config) throws Exception {
        // Use the two mod class names in an isolated loader without shipping either jar.
        try (var mod = new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader());
             var store = new ProfileStore(config, "version-checks")) {
            var registry = new LoaderRegistry(GAME);
            var originals = new ArrayList<FutureTask<?>>();
            for (String pkg : List.of("lunalib.backend.ui", "exerelin.utilities")) {
                String name = pkg + ".versionchecker.VersionChecker$MainTask";
                String source = Check.class.getName().replace('.', '/');
                var writer = new ClassWriter(0);
                try (var in = GAME.getResourceAsStream(source + ".class")) {
                    new ClassReader(in).accept(new ClassRemapper(writer,
                            new SimpleRemapper(Opcodes.ASM9, source, name.replace('.', '/'))), 0);
                }
                var type = registry.defineOrLoad(mod, name, writer.toByteArray(), null);
                originals.add(new FutureTask<>((Callable<?>) type.getConstructor().newInstance()));
            }
            checks = new Object[]{originals.get(0), originals.get(1), originals.get(0), new WeakReference<>(originals.get(1))};
            HeapSnapshot.capture(store, registry, root("checks"));
            store.publish();
            assert originals.stream().noneMatch(Future::isDone);
            checks = null;
            var pending = HeapSnapshot.restore(store.readBlob("heap"), LoaderRegistry.restore(store, GAME));
            assert pending.size() == 2 && pending.stream().noneMatch(Future::isDone);
            assert checks[0] == checks[2] && checks[1] == ((WeakReference<?>) checks[3]).get();
            HeapSnapshot.startVersionChecks(pending);
            for (int i = 0; i < 2; i++) {
                assert checks[i] != originals.get(i);
                assert ((Future<?>) checks[i]).get(5, TimeUnit.SECONDS).equals("Thread-VC-Main/true/2");
            }
            assert originals.stream().noneMatch(Future::isDone);
            checks = null;
        }
        System.out.println("PASS deferred LunaLib and Nexerelin checks, identity and background restart");
    }

    private static void futures() throws Exception {
        var task = new FutureTask<>(() -> 42);
        try {
            SemanticCodecs.awaitCompletion(task, System.nanoTime());
            throw new AssertionError("Captured a pending task");
        } catch (IOException expected) {
            assert expected.getCause() instanceof TimeoutException && !task.isDone();
            assert expected.getMessage().contains("callable=" + AfapCoreTest.class.getName());
        }
        Thread.startVirtualThread(task);
        assert SemanticCodecs.awaitCompletion(task, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) == Future.State.SUCCESS;
        assert task.resultNow() == 42;
        try (var pool = new ScheduledThreadPoolExecutor(1)) {
            var pending = pool.schedule(() -> 42, 1, TimeUnit.DAYS);
            try {
                SemanticCodecs.awaitIdle(pool, System.nanoTime());
                throw new AssertionError("Captured a busy pool");
            } catch (IOException expected) {
                assert expected.getMessage().contains("Busy executor");
            } finally {
                pending.cancel(false);
                pool.purge();
            }
            pool.schedule(() -> 42, 10, TimeUnit.MILLISECONDS);
            SemanticCodecs.awaitIdle(pool, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        }
        System.out.println("PASS asynchronous task completion and timeout");
    }

    private static void shaders() throws Exception {
        String source = "\u03bb".repeat(40000);
        GpuSnapshot.start(null);
        GpuSnapshot.record(0, "glShaderSource", new Object[]{11, new CharSequence[]{"prefix", source}});
        var field = GpuSnapshot.class.getDeclaredField("commands");
        field.setAccessible(true);
        var bytes = (ByteArrayOutputStream) field.get(null);
        var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assert in.readUTF().equals("glShaderSource") && in.readInt() == 11;
        assert GpuSnapshot.readShaderSource(in).equals("prefix" + source) && in.available() == 0;
        GpuSnapshot.stopCapture();
        System.out.println("PASS multi-part shader source over 64 KiB");
    }

    private static void lazyTextures(AfapConfig config) throws Exception {
        class Manager {
            String[] texturesState = {null, "unloaded", "loaded"};
            Map<Integer, IntUnaryOperator> loadersCache = new HashMap<>();
            int managedNumber, loadedNumber;
            Thread worker = new Thread();
        }
        class Tracker {
            int[] textureTargets = {0, 3553, 3552};
            Map<Integer, Integer> parameterCache = new ConcurrentHashMap<>();
        }
        class Generator {
            List<Integer> cache = new ArrayList<>(List.of(1, 2, 3));
        }
        record Context(Manager textureManager, Tracker textureTracker, Generator texGenerator) {}
        record Legacy(Manager textureManager, Generator texGenerator) {}
        var source = new Context(new Manager(), new Tracker(), new Generator());
        source.textureManager.managedNumber = 3;
        source.textureManager.loadedNumber = 2;
        source.textureManager.loadersCache.put(1, plus(7));
        source.textureTracker.parameterCache.put(2, 512);
        var root = GpuSnapshot.textureRoot();
        try (var store = new ProfileStore(config, "fr-textures")) {
            GpuSnapshot.captureFrTextures(source);
            source.textureManager.texturesState[1] = "changed";
            source.textureManager.loadersCache.clear();
            source.textureTracker.textureTargets[1] = -1;
            source.textureTracker.parameterCache.clear();
            HeapSnapshot.capture(store, new LoaderRegistry(GAME), root);
            store.publish();
            GpuSnapshot.stopCapture();
            HeapSnapshot.restore(store, LoaderRegistry.restore(store, GAME), root);
            var fresh = new Context(new Manager(), new Tracker(), new Generator());
            Thread worker = fresh.textureManager.worker;
            GpuSnapshot.restoreFrTextures(fresh);
            assert fresh.textureManager.worker == worker;
            assert fresh.textureManager.managedNumber == 3 && fresh.textureManager.loadedNumber == 2;
            assert fresh.textureManager.texturesState != source.textureManager.texturesState;
            assert fresh.textureManager.texturesState[1].equals("unloaded");
            assert fresh.textureManager.loadersCache.get(1).applyAsInt(2) == 9;
            assert fresh.textureTracker.textureTargets != source.textureTracker.textureTargets;
            assert fresh.textureTracker.textureTargets[1] == 3553 && fresh.textureTracker.parameterCache.get(2) == 512;
            assert fresh.texGenerator.cache.equals(List.of(3));
            GpuSnapshot.captureFrTextures(new Legacy(fresh.textureManager, new Generator()));
            var legacy = new Context(new Manager(), null, new Generator());
            GpuSnapshot.restoreFrTextures(legacy);
            assert legacy.textureManager.loadersCache.get(1) == fresh.textureManager.loadersCache.get(1);
            assert legacy.texGenerator.cache.equals(List.of(2, 3));
            GpuSnapshot.captureFrTextures(legacy);
            GpuSnapshot.captureFrTextures(new Legacy(null, new Generator()));
            GpuSnapshot.restoreFrTextures(source);
            assert source.textureManager.loadersCache.isEmpty();
        }
        System.out.println("PASS deferred texture callbacks and parameters with fresh FR workers");
    }

    private interface Counter {
        int count();
    }

    private static class HandleTarget implements Counter {
        private int n;
        private static String text;

        private HandleTarget(int n) { this.n = n; }
        public int count() { return n; }
        private static int sum(int... values) { return Arrays.stream(values).sum(); }
    }

    private static final class Derived extends HandleTarget {
        Derived() { super(5); }
        @Override public int count() { return -1; }
    }

    private static Map<String, Object> cachedHandles;

    private static void handles(AfapConfig config) throws Throwable {
        var target = HandleTarget.class;
        var lookup = MethodHandles.lookup().in(target);
        var count = MethodType.methodType(int.class);
        var sum = lookup.findStatic(target, "sum", MethodType.methodType(int.class, int[].class));
        MethodHandle[] refs = {
                lookup.findGetter(target, "n", int.class),
                lookup.findStaticGetter(target, "text", String.class),
                lookup.findSetter(target, "n", int.class),
                lookup.findStaticSetter(target, "text", String.class),
                lookup.findVirtual(target, "count", count),
                sum,
                lookup.findSpecial(target, "count", count, target),
                lookup.findConstructor(target, MethodType.methodType(void.class, int.class)),
                lookup.findVirtual(Counter.class, "count", count),
                sum.asFixedArity(),
                lookup.in(Derived.class).findSpecial(target, "count", count, Derived.class),
                lookup.unreflectGetter(target.getDeclaredField("n"))
        };
        assert refs[0].getClass().getName().equals("java.lang.invoke.DirectMethodHandle$Accessor");
        assert refs[1].getClass().getName().endsWith("$StaticAccessor");
        var signature = MethodType.methodType(String[].class, target, long.class, int[][].class);
        cachedHandles = new HashMap<>();
        cachedHandles.put("refs", refs);
        cachedHandles.put("alias", refs[0]);
        cachedHandles.put("type", signature);
        cachedHandles.put("instance", lookup.findVarHandle(target, "n", int.class).withInvokeExactBehavior());
        cachedHandles.put("static", lookup.findStaticVarHandle(target, "text", String.class));
        cachedHandles.put("array", MethodHandles.arrayElementVarHandle(String[].class));
        Field root = root("cachedHandles");
        try (var store = new ProfileStore(config, "handles")) {
            HeapSnapshot.capture(store, new LoaderRegistry(GAME), root);
            store.publish();
            cachedHandles = null;
            HeapSnapshot.restore(store, LoaderRegistry.restore(store, GAME), root);
        }
        var h = (MethodHandle[]) cachedHandles.get("refs");
        assert h != refs && cachedHandles.get("alias") == h[0];
        assert cachedHandles.get("type") == signature;
        for (int i = 0; i < 9; i++) {
            assert lookup.revealDirect(h[i]).getReferenceKind() == i + 1;
            assert h[i].type().equals(refs[i].type());
        }
        var obj = (HandleTarget) h[7].invokeExact(7);
        assert (int) h[0].invokeExact(obj) == 7;
        h[2].invokeExact(obj, 42);
        assert (int) h[11].invokeExact(obj) == 42;
        h[3].invokeExact("set");
        assert ((String) h[1].invokeExact()).equals("set");
        HandleTarget sub = new Derived();
        assert (int) h[4].invokeExact(sub) == -1;
        assert (int) h[6].invokeExact(sub) == 5;
        assert (int) h[10].invokeExact((Derived) sub) == 5;
        assert (int) h[8].invokeExact((Counter) obj) == 42;
        assert h[5].isVarargsCollector() && (int) h[5].invoke(2, 3) == 5;
        assert !h[9].isVarargsCollector() && (int) h[9].invokeExact(new int[]{3, 4}) == 7;
        var instance = (VarHandle) cachedHandles.get("instance");
        assert instance.hasInvokeExactBehavior() && instance.compareAndSet(obj, 42, 43) && obj.n == 43;
        var stat = (VarHandle) cachedHandles.get("static");
        stat.setVolatile("changed");
        assert !stat.hasInvokeExactBehavior() && HandleTarget.text.equals("changed");
        var element = (VarHandle) cachedHandles.get("array");
        String[] array = {"before"};
        element.set(array, 0, "after");
        assert element.get(array, 0).equals("after") && array[0].equals("after");
        cachedHandles = null;
        System.out.println("PASS heap private Accessor, all 9 direct kinds, special dispatch, varargs/fixed, MethodType and VarHandles");
    }

    public static final class OptionalUi {}
    public static final class Hud {
        private OptionalUi ui;
        private final int[] bars = colors;
        private long nextScan;
        private boolean failed;
        private static final int[] colors = {1};
        private static long count;
        private static Object current;
    }
    public static final class MissingStatic {
        private static OptionalUi ui;
    }

    // Load only the HUD class, leaving its optional dependency outside the mod loader.
    private static Class<?> isolated(Class<?> source, ClassLoader mod) throws Exception {
        String name = source.getName();
        try (var in = GAME.getResourceAsStream(name.replace('.', '/') + ".class")) {
            var type = new LoaderRegistry(GAME).defineOrLoad(mod, name, Objects.requireNonNull(in).readAllBytes(), null);
            return Class.forName(type.getName(), true, mod);
        }
    }

    private static void missingFieldTypes(AfapConfig config) throws Throwable {
        var lookup = LoaderRegistry.trustedLookup();
        try (var mod = new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            Class<?> hud = isolated(Hud.class, mod);
            try {
                hud.getDeclaredFields();
                throw new AssertionError("Expected missing instance type");
            } catch (NoClassDefFoundError expected) { assert expected.getMessage().contains("OptionalUi"); }
            int[] colors = (int[]) lookup.findStaticGetter(hud, "colors", int[].class).invoke();
            colors[0] = 123;
            lookup.findStaticSetter(hud, "count", long.class).invoke(12345678901L);
            var current = lookup.findStaticSetter(hud, "current", Object.class);
            current.invoke(colors);
            try (var store = new ProfileStore(config, "missing-instance-type")) {
                HeapSnapshot.capture(store, Set.of(hud), Set.of());
                store.publish();
                assert HeapSnapshot.frozen(store).contains(hud.getName().replace('.', '/'));
                var registry = LoaderRegistry.restore(store, GAME);
                var restored = registry.restoredClass(hud.getName());
                assert restored != hud;
                assert lookup.findStaticGetter(restored, "colors", int[].class).invoke() == null;
                HeapSnapshot.restore(store.readBlob("heap"), registry);
                int[] copy = (int[]) lookup.findStaticGetter(restored, "colors", int[].class).invoke();
                assert copy != colors && copy[0] == 123;
                assert lookup.findStaticGetter(restored, "current", Object.class).invoke() == copy;
                assert (long) lookup.findStaticGetter(restored, "count", long.class).invoke() == 12345678901L;
            }
            try (var store = new ProfileStore(config, "missing-live-type")) {
                HeapSnapshot.capture(store, Set.of(hud), Set.of(hud));
                store.publish();
                assert HeapSnapshot.frozen(store).isEmpty();
                var registry = LoaderRegistry.restore(store, GAME);
                var restored = registry.restoredClass(hud.getName());
                var get = lookup.findStaticGetter(restored, "colors", int[].class);
                assert ((int[]) get.invoke())[0] == 1;
                HeapSnapshot.restore(store.readBlob("heap"), registry);
                assert ((int[]) get.invoke())[0] == 123;
            }
            Object first = hud.getConstructor().newInstance();
            Object second = hud.getConstructor().newInstance();
            lookup.findSetter(hud, "nextScan", long.class).invoke(second, 12345678901L);
            lookup.findSetter(hud, "failed", boolean.class).invoke(second, true);
            current.invoke(new Object[]{first, second});
            for (boolean live : List.of(false, true)) {
                try (var store = new ProfileStore(config, "missing-reachable-" + live)) {
                    HeapSnapshot.capture(store, Set.of(hud), live ? Set.of(hud) : Set.of());
                    store.publish();
                    var registry = LoaderRegistry.restore(store, GAME);
                    var restored = registry.restoredClass(hud.getName());
                    HeapSnapshot.restore(store.readBlob("heap"), registry);
                    var views = (Object[]) lookup.findStaticGetter(restored, "current", Object.class).invoke();
                    var bars = lookup.findGetter(restored, "bars", int[].class);
                    assert views[0] != views[1] && views[1].getClass() == restored;
                    assert bars.invoke(views[0]) == bars.invoke(views[1]);
                    assert bars.invoke(views[1]) == lookup.findStaticGetter(restored, "colors", int[].class).invoke();
                    assert !(boolean) lookup.findGetter(restored, "failed", boolean.class).invoke(views[0]);
                    assert (boolean) lookup.findGetter(restored, "failed", boolean.class).invoke(views[1]);
                    assert (long) lookup.findGetter(restored, "nextScan", long.class).invoke(views[1]) == 12345678901L;
                    byte[] data = store.readBlob("heap");
                    // ui is the last field of the last object in this single chunk.
                    var buffer = ByteBuffer.wrap(data);
                    int ui = buffer.getInt(data.length - 4) - Integer.BYTES;
                    assert buffer.getInt(ui) == 0;
                    buffer.putInt(ui, 1);
                    try {
                        HeapSnapshot.restore(data, registry);
                        throw new AssertionError("Non-null reference accepted for an unresolved field");
                    } catch (IOException expected) {
                        assert expected.getCause() instanceof IOException cause
                                && cause.getMessage().contains("Expected null at") : expected;
                    }
                    assert lookup.findStaticGetter(restored, "current", Object.class).invoke() == views;
                }
            }
            Class<?> broken = isolated(MissingStatic.class, mod);
            try (var store = new ProfileStore(config, "missing-static-type")) {
                try {
                    HeapSnapshot.capture(store, Set.of(broken), Set.of());
                    throw new AssertionError("Missing static type accepted");
                } catch (ClassNotFoundException expected) { assert expected.getMessage().contains("OptionalUi"); }
                assert !store.published();
            }
        }
        System.out.println("PASS missing instance type, static identity and required field checks");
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
            assert state.bonuses.getClass() == original.bonuses.getClass();
            assert state.bonuses.get(state.key) == state.nodes && state.bonuses.get(AUDIO) == state.key;
            assert state.identities.get(null) == state.key && state.hash.get(original.key) == null;
            assert state.concurrent.get(state.key) == state.nodes && state.concurrent.get(original.key) == null;
            assert state.concurrent.get(State.class) == state.key;
            assert state.weak.size() == 1 && state.weak.get(state.key) == state.nodes;
            assert state.task.isDone() && state.task.get() == state.key;
            assert state.failure.exceptionNow() instanceof IOException && state.failure.exceptionNow().getMessage().equals("expected");
            assert state.color.equals(original.color);
            assert state.constructor.equals(original.constructor);
            assert ((StringBuilder) state.constructor.newInstance(34)).capacity() == 34;
            assert state.manager == java.util.logging.LogManager.getLogManager();
            assert state.scheduled instanceof ScheduledThreadPoolExecutor scheduler && scheduler.getCorePoolSize() == 2;
            assert state.scheduled.schedule(() -> 7, 0, TimeUnit.MILLISECONDS).get() == 7;
            assert state.shorts.position() == 1 && state.shorts.get() == -2;
            assert state.text.isReadOnly() && state.text.toString().equals("bc") && state.text.clear().equals(original.text.duplicate().clear());
            assert state.chars.isDirect() && state.chars.order() == ByteOrder.LITTLE_ENDIAN && state.chars.get(1) == 'X';
            assert state.longs.get() == Long.MIN_VALUE && state.longs.get() == 42;
            assert state.doubles.isDirect() && state.doubles.isReadOnly() && state.doubles.get() == -0.75;
            assert state.mainThread == Thread.currentThread();
            assert state.pool != original.pool && state.pool.getCorePoolSize() == 1 && state.pool.getMaximumPoolSize() == 3;
            assert state.pool.allowsCoreThreadTimeOut() && state.pool.getQueue().remainingCapacity() == 8;
            assert state.bytes.position() == 2 && state.bytes.limit() == 6 && state.bytes.isDirect();
            assert state.bytes.clear().getLong() == 0x0102030405060708L;
            assert state.ints.isDirect() && state.ints.position() == 3 && state.ints.limit() == 4 && state.ints.clear().get(7) == 42;
            assert state.floats.isDirect() && state.floats.position() == 2 && state.floats.limit() == 5;
            assert state.floats.get(2) == 1.25f && state.floats.clear().get(7) == -99.5f;
            assert state.loader != original.loader && state.weakLoader.get() == state.loader;
            assert state.logger == original.logger && state.rootLogger == original.rootLogger;
            assert state.anonymous != original.anonymous && state.anonymous.getName() == null;
            assert state.anonymous.getParent() == state.rootLogger;
            System.out.println("PASS process-local JUL named, root and anonymous loggers");
            assert state.weakNode.get() == state.nodes[9999] && state.softNode.get() == state.nodes[7777];
            assert state.chain.get() == state.softNode && state.cleared.get() == null;
            assert state.phantom.refersTo(null) && state.queue != original.queue && state.queue.poll() == null;
            assert state.weakNode.enqueue() && state.queue.poll() == state.weakNode;
            assert state.phantom.enqueue() && state.queue.poll() == state.phantom;
            System.out.println("PASS weak/soft graph and loader references, cleared phantom and fresh queue");
            assert state.marker == Sentinel.INSTANCE && state.method.equals(original.method) && state.field.equals(original.field);
            assert state.kind == AUDIO && state.type == original.type;
            assert state.op.getClass() != original.op.getClass() && state.op.applyAsInt(1) == 42;
            assert original.byLength.getClass().isHidden() && original.byLength.getClass().getClassLoader() == null;
            assert state.byLength.getClass() != original.byLength.getClass();
            assert state.byLength.getClass().isHidden() && state.byLength.getClass().getClassLoader() == null;
            assert state.byLength.compare("z", "aa") < 0 && state.byLength.compare("abc", "xyz") == 0;
            System.out.println("PASS bootstrap Comparator.comparing with application key extractor");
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
            original.scheduled.shutdown();
            ((URLClassLoader) original.loader).close();
            if (state != null) {
                state.pool.shutdown();
                state.scheduled.shutdown();
                ((URLClassLoader) state.loader).close();
            }
        }
    }

    private static URLClassLoader customLoaderRoot;
    private static Class<?> customLoadedClass;

    public static final class CustomCoreLoader extends URLClassLoader {
        private final ConcurrentHashMap<String, Class<?>> cache = new ConcurrentHashMap<>();

        public CustomCoreLoader() throws MalformedURLException {
            super(new URL[]{Path.of(".").toUri().toURL()}, ClassLoader.getSystemClassLoader());
        }

        @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
            Class<?> cached = cache.get(name);
            return cached != null ? cached : super.loadClass(name);
        }
    }

    private static final class CustomBootstrapLoader extends URLClassLoader {
        static int ctorCalls;
        private final URLClassLoader asmLoader;
        private final Map<String, String> cache;
        private final int marker;

        CustomBootstrapLoader() throws MalformedURLException {
            super(new URL[]{AfapCoreTest.class.getProtectionDomain().getCodeSource().getLocation()}, GAME);
            ctorCalls++;
            this.asmLoader = new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader());
            this.cache = new LinkedHashMap<>();
            this.cache.put("a", "b");
            this.marker = 42;
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            try {
                return asmLoader.loadClass(name);
            } catch (ClassNotFoundException ignored) {
                if (name.equals(CustomCoreLoader.class.getName())) {
                    Class<?> found = findLoadedClass(name);
                    if (found == null) found = findClass(name);
                    if (resolve) resolveClass(found);
                    return found;
                }
                return super.loadClass(name, resolve);
            }
        }
    }

    private static void customUrlLoaders(AfapConfig config) throws Exception {
        CustomBootstrapLoader.ctorCalls = 0;
        var bootstrap = new CustomBootstrapLoader();
        Class<?> coreType = Class.forName(CustomCoreLoader.class.getName(), true, bootstrap);
        assert coreType.getClassLoader() == bootstrap;
        var original = (URLClassLoader) coreType.getDeclaredConstructor().newInstance();
        byte[] scriptBytes;
        try (var in = AfapCoreTest.class.getResourceAsStream("/" + Script.class.getName().replace('.', '/') + ".class")) {
            scriptBytes = Objects.requireNonNull(in).readAllBytes();
        }
        var captureReg = new LoaderRegistry(GAME);
        Class<?> definedInCore = captureReg.defineOrLoad(original, Script.class.getName(), scriptBytes, null);
        assert definedInCore.getClassLoader() == original;
        customLoaderRoot = original;
        customLoadedClass = definedInCore;
        Field[] roots = {root("customLoaderRoot"), root("customLoadedClass")};
        try (var store = new ProfileStore(config, "custom-loader")) {
            HeapSnapshot.capture(store, captureReg, roots);
            store.publish();
            customLoaderRoot = null;
            customLoadedClass = null;
            int beforeRestore = CustomBootstrapLoader.ctorCalls;
            var registry = LoaderRegistry.restore(store, GAME);
            assert registry.restoredClass(Script.class.getName()).getClassLoader().loadClass(String.class.getName()) == String.class;
            HeapSnapshot.restore(store, registry, roots);
            assert CustomBootstrapLoader.ctorCalls == beforeRestore;
            assert customLoaderRoot != null && customLoaderRoot != original;
            assert customLoadedClass != null && customLoadedClass != definedInCore;
            assert customLoadedClass.getClassLoader() == customLoaderRoot;
            assert customLoaderRoot.getClass().getName().equals(CustomCoreLoader.class.getName());
            assert customLoaderRoot.getClass().getClassLoader() instanceof CustomBootstrapLoader;
            var restoredBootstrap = (CustomBootstrapLoader) customLoaderRoot.getClass().getClassLoader();
            assert restoredBootstrap != bootstrap;
            assert restoredBootstrap.asmLoader != null && restoredBootstrap.asmLoader != bootstrap.asmLoader;
            assert restoredBootstrap.cache != null && restoredBootstrap.cache.equals(Map.of("a", "b"));
            assert restoredBootstrap.marker == 42;
            // Verify restored CoreLoader can load classes without NPE (cache is restored).
            assert customLoaderRoot.loadClass(String.class.getName()) == String.class;
            System.out.println("PASS custom URLClassLoader chain (BootstrapLoader -> asmLoader -> CoreLoader + defineClass)");
        } finally {
            original.close();
            bootstrap.asmLoader.close();
            bootstrap.close();
            if (customLoaderRoot != null) {
                if (customLoaderRoot.getClass().getClassLoader() instanceof CustomBootstrapLoader b) {
                    if (b.asmLoader != null) b.asmLoader.close();
                    b.close();
                }
                customLoaderRoot.close();
            }
            customLoaderRoot = null;
            customLoadedClass = null;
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
