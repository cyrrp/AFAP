package io.github.cyrrp.afap;

import java.io.*;
import jdk.internal.misc.VM;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ForkJoinTask;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** One writer per cache. A profile becomes visible only after publish succeeds. */
public final class ProfileStore implements AutoCloseable {
    public enum Kind { TEXTURE, AUDIO }
    public record MediaRef(Kind kind, String hash) {}
    private record Slice(long offset, int length) {}

    private final Path cache, profile, media;
    private final int level;
    private final Map<MediaRef, Slice> index = new HashMap<>();
    private boolean dirty;
    private Path stage;

    public ProfileStore(AfapConfig config, String fingerprint) throws IOException {
        cache = config.cacheDir();
        level = config.compressionLevel();
        profile = cache.resolve("profiles").resolve(segment(fingerprint));
        media = cache.resolve("media");
        Files.createDirectories(profile.getParent());
        Files.createDirectories(media);
    }

    private boolean indexed;
    private FileChannel writer;

    synchronized void openMedia(boolean capture) throws IOException {
        if (capture && writer == null) {
            var channel = FileChannel.open(media.resolve(".lock"), CREATE, WRITE);
            try {
                if (channel.tryLock() == null) throw new IOException("Media cache busy: " + media);
                writer = channel;
            } catch (IOException | OverlappingFileLockException e) {
                channel.close();
                throw new IOException("Cannot lock media cache " + media, e);
            }
            // A reader upgraded to a writer must reload the index under the lock.
            indexed = false;
            index.clear();
        }
        if (indexed) return;
        Path file = media.resolve("index.zst");
        try {
            if (!Files.notExists(file)) readIndex(file);
        } catch (IOException e) {
            if (!capture) throw e;
            Path bad = Files.createTempDirectory(Files.createDirectories(cache.resolve("quarantine")), "media-");
            for (Kind kind : Kind.values()) {
                Path pack = packFile(kind);
                if (Files.exists(pack)) Files.move(pack, bad.resolve(pack.getFileName()));
            }
            Files.move(file, bad.resolve(file.getFileName()));
            index.clear();
            AfapAgent.log("Reset corrupt media cache, quarantined at " + bad + ": " + e);
        }
        indexed = true;
    }

    private void readIndex(Path file) throws IOException {
        var in = ByteBuffer.wrap(unpack(Files.readAllBytes(file)));
        if (in.remaining() % 45 != 0) throw new IOException("Truncated media index");
        while (in.hasRemaining()) {
            int ordinal = in.get() & 255;
            if (ordinal >= Kind.values().length) throw new IOException("Unknown media kind");
            var kind = Kind.values()[ordinal];
            byte[] hash = new byte[32];
            in.get(hash);
            var key = new MediaRef(kind, HexFormat.of().formatHex(hash));
            var slice = new Slice(in.getLong(), in.getInt());
            if (slice.offset < 0 || slice.length <= 0 || index.put(key, slice) != null)
                throw new IOException("Invalid media index entry");
        }
    }

    private static String segment(String name) {
        if (!name.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException(name);
        return name;
    }

    public boolean published() {
        return Files.isRegularFile(profile.resolve("ready"));
    }

    public void writeBlob(String name, byte[] data) throws IOException {
        if (stage == null) stage = Files.createTempDirectory(profile.getParent(), ".stage-");
        Files.write(stage.resolve(segment(name) + ".zst"), pack(data));
    }

    public byte[] readBlob(String name) throws IOException {
        if (!published()) throw new FileNotFoundException(profile.toString());
        return unpack(Files.readAllBytes(profile.resolve(segment(name) + ".zst")));
    }

    public void publish() throws IOException {
        if (stage == null) throw new IllegalStateException("No staged profile");
        flushIndex();
        Files.createFile(stage.resolve("ready"));
        if (Files.exists(profile)) quarantine(profile.getFileName().toString(), "Rebuilt");
        Files.move(stage, profile, ATOMIC_MOVE);
        stage = null;
    }

    public void quarantine(String fingerprint, String reason) throws IOException {
        Path source = profile.resolveSibling(segment(fingerprint));
        if (!Files.exists(source)) return;
        Path dest = Files.createDirectories(cache.resolve("quarantine")).resolve(fingerprint + "-" + UUID.randomUUID());
        Files.move(source, dest, ATOMIC_MOVE);
        Files.writeString(dest.resolve("reason.txt"), reason);
    }

    private Path packFile(Kind kind) {
        return media.resolve(kind == Kind.TEXTURE ? "textures.pack" : "audio.pack");
    }

    public synchronized MediaRef putMedia(Kind kind, byte[] bytes) throws IOException {
        openMedia(true);
        var key = new MediaRef(kind, HexFormat.of().formatHex(sha256().digest(bytes)));
        if (!index.containsKey(key)) {
            byte[] frame = pack(bytes);
            Path file = packFile(kind);
            long start = Files.exists(file) ? Files.size(file) : 0;
            Files.write(file, frame, CREATE, APPEND);
            index.put(key, new Slice(start, frame.length));
            dirty = true;
        }
        return key;
    }

    public byte[] readMedia(MediaRef ref) throws IOException {
        Slice slice;
        synchronized (this) {
            openMedia(false);
            slice = index.get(ref);
        }
        if (slice == null) throw new IOException("Unknown media " + ref);
        try (var file = new RandomAccessFile(packFile(ref.kind).toFile(), "r")) {
            file.seek(slice.offset);
            byte[] data = new byte[slice.length];
            file.readFully(data);
            byte[] raw = unpack(data);
            if (!HexFormat.of().formatHex(sha256().digest(raw)).equals(ref.hash))
                throw new IOException("Wrong media content " + ref);
            return raw;
        }
    }

    private synchronized void flushIndex() throws IOException {
        if (!dirty) return;
        var out = ByteBuffer.allocate(index.size() * (1 + 32 + 8 + 4));
        index.forEach((key, slice) -> out.put((byte) key.kind.ordinal()).put(HexFormat.of().parseHex(key.hash))
                .putLong(slice.offset).putInt(slice.length));
        Path temp = Files.createTempFile(media, "index-", ".tmp");
        Files.write(temp, pack(out.array()));
        Files.move(temp, media.resolve("index.zst"), ATOMIC_MOVE, REPLACE_EXISTING);
        dirty = false;
    }

    @Override public synchronized void close() throws IOException {
        if (writer != null) {
            try { flushIndex(); }
            finally {
                writer.close();
                writer = null;
            }
        }
        if (stage != null) {
            try (var files = Files.list(stage)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(stage);
            stage = null;
        }
    }

    // Only this loader can see the shaded JNI classes and their matching Windows DLL.
    private static final class Zstd {
        static final Method COMPRESS, DECOMPRESS, BOUND, SIZE;
        static {
            try {
                URL agent = ProfileStore.class.getProtectionDomain().getCodeSource().getLocation();
                URL root = URI.create("jar:" + agent.toExternalForm() + "!/afap-libs/").toURL();
                var isolated = new URLClassLoader(new URL[]{root}, ClassLoader.getPlatformClassLoader());
                loadNative(isolated);
                Class<?> zstd = Class.forName("com.github.luben.zstd.Zstd", true, isolated);
                BOUND = zstd.getMethod("compressBound", long.class);
                SIZE = zstd.getMethod("getFrameContentSize", byte[].class);
                COMPRESS = zstd.getMethod("compress", byte[].class, byte[].class, int.class, boolean.class);
                DECOMPRESS = zstd.getMethod("decompress", byte[].class, int.class);
            } catch (ReflectiveOperationException | IOException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        // Windows holds the loaded DLL open. Reuse a verified, version-specific copy
        // instead of leaving a new temp file on disk after each game launch.
        private static void loadNative(ClassLoader isolated) throws IOException, ReflectiveOperationException {
            byte[] binary;
            try (var in = isolated.getResourceAsStream("win/amd64/libzstd-jni-1.5.7-4.dll")) {
                binary = Objects.requireNonNull(in).readAllBytes();
            }
            String hash = HexFormat.of().formatHex(sha256().digest(binary));
            Path dll = Path.of(System.getProperty("java.io.tmpdir"), "afap-zstd-" + hash + ".dll").toAbsolutePath();
            if (!Files.exists(dll)) {
                Path temp = Files.createTempFile(dll.getParent(), "afap-", ".tmp");
                Files.write(temp, binary);
                Files.move(temp, dll, ATOMIC_MOVE);
            }
            if (!Arrays.equals(binary, Files.readAllBytes(dll))) throw new IOException("Wrong Zstd DLL");
            Class<?> nativeApi = isolated.loadClass("com.github.luben.zstd.util.Native");
            Method load = nativeApi.getDeclaredMethod("loadLibraryFile", String.class);
            load.setAccessible(true);
            load.invoke(null, dll.toString());
            nativeApi.getMethod("assumeLoaded").invoke(null);
        }

        static Object call(Method method, Object... args) throws IOException {
            try {
                return method.invoke(null, args);
            } catch (ReflectiveOperationException e) {
                throw new IOException("Zstd " + method.getName(), e);
            }
        }
    }

    private byte[] pack(byte[] data) throws IOException {
        int capacity = Math.toIntExact((long) Zstd.call(Zstd.BOUND, (long) data.length));
        byte[] frame = new byte[capacity];
        // Standard Zstd frame with embedded content length and checksum.
        long size = (long) Zstd.call(Zstd.COMPRESS, frame, data, level, true);
        if (size <= 0 || size > capacity) throw new IOException("Zstd compression failed");
        return Arrays.copyOf(frame, (int) size);
    }

    private static byte[] unpack(byte[] encoded) throws IOException {
        long size = (long) Zstd.call(Zstd.SIZE, encoded);
        if (size < 0 || size > Integer.MAX_VALUE) throw new IOException("Invalid frame size");
        return (byte[]) Zstd.call(Zstd.DECOMPRESS, encoded, (int) size);
    }

    public static String fingerprint(AfapConfig config) throws IOException {
        return fingerprint(config, null);
    }

    private static final Pattern MOD_ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern ENABLED = Pattern.compile("\"enabledMods\"\\s*:\\s*\\[([^]]*)]");
    private static final Pattern STRING = Pattern.compile("\"([^\"]+)\"");

    static String fingerprint(AfapConfig config, List<String> flags) throws IOException {
        Path core = config.gameDir().resolve("starsector-core");
        Path mods = config.gameDir().resolve("mods");
        Path enabledFile = mods.resolve("enabled_mods.json");
        Path cache = config.cacheDir();
        var scans = new ArrayList<ForkJoinTask<byte[]>>();
        scans.add(scan(core, 3, cache));
        Path miko = config.gameDir().resolve("mikohime");
        if (Files.isDirectory(miko)) scans.add(scan(miko, 1, cache));
        String enabled = Files.readString(enabledFile);
        var array = ENABLED.matcher(enabled);
        if (!array.find()) throw new IOException("Missing enabledMods");
        Set<String> wanted = new HashSet<>();
        Set<String> found = new HashSet<>();
        STRING.matcher(array.group(1)).results().forEach(m -> wanted.add(m.group(1)));
        try (var entries = Files.newDirectoryStream(mods)) {
            for (Path dir : entries) {
                Path info = dir.resolve("mod_info.json");
                if (!Files.isRegularFile(info)) continue;
                var id = MOD_ID.matcher(new String(Files.readAllBytes(info), StandardCharsets.UTF_8));
                if (id.find() && wanted.contains(id.group(1))) {
                    found.add(id.group(1));
                    scans.add(scan(dir, 3, cache));
                }
            }
        }
        wanted.removeAll(found);
        if (!wanted.isEmpty()) throw new IOException("Missing enabled mods " + wanted);
        var digest = sha256();
        add(digest, Runtime.version().toString());
        add(digest, config.gameDir().toString());
        if (flags == null) flags = List.of(VM.getRuntimeArguments());
        for (String flag : flags) add(digest, flag.strip().replace('\\', '/'));
        add(digest, enabled);
        for (Path file : List.of(config.modDir().resolve("afap.properties"),
                config.modDir().resolve("agent/AFAPAgent.jar"), config.gameDir().resolve("Miko_Simple.txt"),
                core.resolve("Miko_Simple.txt"),
                core.resolve("vmparams"), core.resolve("fr.vmparams"))) {
            add(digest, file.getFileName().toString());
            if (Files.exists(file)) digest.update(Files.readAllBytes(file));
        }
        Path luna = savesDir(config, core, flags).resolve("common").resolve("LunaSettings");
        if (Files.isDirectory(luna)) {
            List<Path> files;
            try (var stream = Files.walk(luna)) {
                files = stream.filter(Files::isRegularFile).sorted().toList();
            }
            for (Path file : files) {
                add(digest, "LunaSettings/" + luna.relativize(file).toString().replace('\\', '/'));
                digest.update(Files.readAllBytes(file));
            }
        }
        try {
            for (var scan : scans) digest.update(scan.join());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Path savesDir(AfapConfig config, Path core, List<String> flags) {
        String prefix = "-Dcom.fs.starfarer.settings.paths.saves=";
        for (String flag : flags) {
            String trimmed = flag.strip();
            if (trimmed.startsWith(prefix)) {
                String value = trimmed.substring(prefix.length()).replace("\"", "");
                if (!value.isBlank()) return core.resolve(value).normalize();
            }
        }
        return config.gameDir().resolve("saves");
    }

    private static ForkJoinTask<byte[]> scan(Path root, int depth, Path skip) {
        return ForkJoinTask.adapt(() -> {
            try { return metadata(root, depth, skip); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }).fork();
    }

    private static byte[] metadata(Path root, int depth, Path skip) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeUTF(root.toString());
        var children = new ArrayList<ForkJoinTask<byte[]>>();
        int prefix = root.toString().length() + 1;
        // NTFS enumerates names in order. Never open assets to hash their contents.
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(skip)) return FileVisitResult.SKIP_SUBTREE;
                if (!dir.equals(root) && dir.getParent().getFileName().toString().equals("GraphicsLib")
                        && dir.getFileName().toString().equals("cache")) return FileVisitResult.SKIP_SUBTREE;
                if (depth == 0 || root.equals(dir)) return FileVisitResult.CONTINUE;
                children.add(scan(dir, depth - 1, skip));
                return FileVisitResult.SKIP_SUBTREE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = file.toString().substring(prefix);
                if (name.endsWith(".log") || name.startsWith("starsector.log.")) return FileVisitResult.CONTINUE;
                out.writeUTF(name);
                out.writeLong(attrs.size());
                out.writeLong(attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS));
                if (name.regionMatches(true, name.length() - 4, ".jar", 0, 4)) {
                    try (var jar = new ZipFile(file.toFile()); var header = Files.newInputStream(file)) {
                        out.write(header.readNBytes(64));
                        out.writeInt(jar.size());
                        var manifest = jar.getEntry("META-INF/MANIFEST.MF");
                        out.writeLong(manifest == null ? -1 : manifest.getCrc());
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        for (var child : children) out.write(child.join());
        return bytes.toByteArray();
    }

    private static void add(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
