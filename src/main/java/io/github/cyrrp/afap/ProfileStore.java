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

import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** One writer per cache. A profile becomes visible only after publish succeeds. */
public final class ProfileStore implements AutoCloseable {
    // Bump when snapshot layout or restore semantics change. Agent builds are not profile inputs.
    static final String FORMAT_VERSION = "afap-v8";
    public enum Kind { TEXTURE, AUDIO, SCRIPTS }
    public record MediaRef(Kind kind, String hash) {}
    private record Slice(long offset, int length) {}

    private final Path profile, media, decode, cache;
    private final int level;
    private final Map<MediaRef, Slice> index = new HashMap<>();
    private final Map<String, byte[]> blobs = new LinkedHashMap<>();
    private final Map<MediaRef, byte[]> pending = new LinkedHashMap<>();
    private final Map<MediaRef, Slice> decoded = new HashMap<>();
    private final Map<MediaRef, byte[]> additions = new HashMap<>();
    private Path stage;

    public ProfileStore(AfapConfig config, String fingerprint) throws IOException {
        cache = config.cacheDir();
        level = config.compressionLevel();
        profile = cache.resolve("profiles").resolve(segment(fingerprint));
        media = cache.resolve("media");
        decode = cache.resolve("decode");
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
            if (!Files.notExists(file)) readIndex(file, index);
        } catch (IOException e) {
            if (!capture) throw e;
            Path bad = Files.createTempDirectory(Files.createDirectories(cache.resolve("quarantine")), "media-");
            for (Kind kind : Kind.values()) {
                Path pack = media.resolve(packFile(kind));
                if (Files.exists(pack)) Files.move(pack, bad.resolve(pack.getFileName()));
            }
            Files.move(file, bad.resolve(file.getFileName()));
            index.clear();
            AfapAgent.log("Reset corrupt media cache, quarantined at " + bad + ": " + e);
        }
        indexed = true;
    }

    private static void readIndex(Path file, Map<MediaRef, Slice> index) throws IOException {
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

    // Snapshot producers transfer ownership of fresh arrays. No native state escapes to the writer.
    public void writeBlob(String name, byte[] data) {
        blobs.put(segment(name), data);
    }

    public byte[] readBlob(String name) throws IOException {
        if (!published()) throw new FileNotFoundException(profile.toString());
        return unpack(Files.readAllBytes(profile.resolve(segment(name) + ".zst")));
    }

    public void publish() throws IOException {
        if (blobs.isEmpty()) throw new IllegalStateException("No staged profile");
        stage = Files.createTempDirectory(profile.getParent(), ".stage-");
        for (var entry : blobs.entrySet())
            Files.write(stage.resolve(entry.getKey() + ".zst"), pack(entry.getValue()));
        blobs.clear();
        if (!pending.isEmpty()) append(pending, index, media, level);
        if (!additions.isEmpty()) {
            try {
                Files.createDirectories(decode);
                append(additions, decoded, decode, 1);
            } catch (IOException e) {
                AfapAgent.log("decode cache write skipped " + e);
            }
        }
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

    private static String packFile(Kind kind) {
        return switch (kind) {
            case TEXTURE -> "textures.pack";
            case AUDIO -> "audio.pack";
            case SCRIPTS -> "janino.pack";
        };
    }

    public synchronized MediaRef putMedia(Kind kind, byte[] bytes) throws IOException {
        openMedia(true);
        var key = new MediaRef(kind, HexFormat.of().formatHex(sha256().digest(bytes)));
        if (!index.containsKey(key)) pending.putIfAbsent(key, bytes);
        return key;
    }

    public byte[] readMedia(MediaRef ref) throws IOException {
        Slice slice;
        synchronized (this) {
            openMedia(false);
            slice = index.get(ref);
        }
        if (slice == null) throw new IOException("Unknown media " + ref);
        return read(media.resolve(packFile(ref.kind)), slice);
    }

    // Decode entries share the writer lock, never the restore index. A broken entry is replaceable.
    void openDecode() throws IOException {
        openMedia(true);
        Path file = decode.resolve("index.zst");
        if (Files.exists(file)) {
            try { readIndex(file, decoded); }
            catch (IOException e) {
                decoded.clear();
                AfapAgent.log("ignoring corrupt decode index " + e);
            }
        }
    }

    byte[] decoded(MediaRef key) throws IOException {
        synchronized (this) {
            byte[] recent = additions.get(key);
            if (recent != null) return recent;
        }
        Slice slice = decoded.get(key);
        if (slice == null) return null;
        return read(decode.resolve(packFile(key.kind)), slice);
    }

    synchronized boolean remember(MediaRef key, byte[] bytes) {
        if (writer == null) throw new IllegalStateException("Missing cache lock");
        return additions.putIfAbsent(key, bytes) == null;
    }

    private static byte[] read(Path path, Slice slice) throws IOException {
        try (var file = new RandomAccessFile(path.toFile(), "r")) {
            if (slice.offset > file.length() - slice.length) throw new IOException("Truncated pack");
            file.seek(slice.offset);
            byte[] data = new byte[slice.length];
            file.readFully(data);
            return unpack(data);
        }
    }

    private static void append(Map<MediaRef, byte[]> entries, Map<MediaRef, Slice> target, Path dir, int compression)
            throws IOException {
        for (Kind kind : Kind.values()) {
            if (entries.keySet().stream().noneMatch(key -> key.kind == kind)) continue;
            Path path = dir.resolve(packFile(kind));
            try (var file = Files.newOutputStream(path, CREATE, APPEND)) {
                long offset = Files.size(path);
                for (var it = entries.entrySet().iterator(); it.hasNext();) {
                    var entry = it.next();
                    if (entry.getKey().kind != kind) continue;
                    byte[] frame = pack(entry.getValue(), compression);
                    file.write(frame);
                    target.put(entry.getKey(), new Slice(offset, frame.length));
                    offset += frame.length;
                    it.remove();
                }
            }
        }
        var out = ByteBuffer.allocate(target.size() * 45);
        target.forEach((key, slice) -> out.put((byte) key.kind.ordinal()).put(HexFormat.of().parseHex(key.hash))
                .putLong(slice.offset).putInt(slice.length));
        Path temp = Files.createTempFile(dir, "index-", ".tmp");
        Files.write(temp, pack(out.array(), compression));
        Files.move(temp, dir.resolve("index.zst"), ATOMIC_MOVE, REPLACE_EXISTING);
    }

    @Override public synchronized void close() throws IOException {
        if (writer != null) {
            writer.close();
            writer = null;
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
                try {
                    Files.write(temp, binary);
                    Files.move(temp, dll, ATOMIC_MOVE);
                } catch (FileAlreadyExistsException concurrent) {
                    // Another launcher won the race. Verify its copy below.
                } finally {
                    Files.deleteIfExists(temp);
                }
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

    private byte[] pack(byte[] data) throws IOException { return pack(data, level); }

    private static byte[] pack(byte[] data, int level) throws IOException {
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
        return profile(config, flags).fingerprint();
    }

    record Profile(String fingerprint, Path patchLib) {}

    static Profile profile(AfapConfig config, List<String> flags) throws IOException {
        Path core = config.gameDir().resolve("starsector-core");
        Path mods = modsDir(config);
        Path enabledFile = mods.resolve("enabled_mods.json");
        Path cache = config.cacheDir();
        var scans = new ArrayList<ForkJoinTask<byte[]>>();
        scans.add(scan(core, 3, cache));
        Path miko = config.gameDir().resolve("mikohime");
        if (Files.isDirectory(miko)) scans.add(scan(miko, 1, cache));
        Path dds = mods.resolve("DDSCache");
        boolean hasDds = Files.isDirectory(dds);
        if (hasDds) scans.add(scan(dds, 3, cache));
        String enabled = readJson(enabledFile);
        var active = enabledMods(config, mods, enabled);
        for (Path dir : active.roots()) scans.add(scan(dir, 3, cache));
        var digest = sha256();
        add(digest, FORMAT_VERSION);
        add(digest, hasDds ? "DDSCache" : "no DDSCache");
        add(digest, Runtime.version().toString());
        if (active.patchLib() != null) {
            add(digest, System.getProperty("java.vendor"));
            add(digest, System.getProperty("java.class.path"));
            PatchLibBridge.fingerprint(active.patchLib(), digest);
        }
        add(digest, config.gameDir().toString());
        if (flags == null) flags = List.of(VM.getRuntimeArguments());
        for (String flag : flags) {
            String clean = flag.strip().replace('\\', '/');
            if (ignoredFlag(clean)) continue;
            add(digest, clean);
        }
        for (Path dir : active.roots()) add(digest, dir.getFileName().toString());
        try {
            for (var scan : scans) digest.update(scan.join());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return new Profile(HexFormat.of().formatHex(digest.digest()), active.patchLib());
    }

    private static boolean ignoredFlag(String flag) {
        return flag.startsWith("-Xms") || flag.startsWith("-Xmx") || flag.startsWith("-Xss")
                || flag.startsWith("-Xlog:") || flag.startsWith("-Dafap.")
                || flag.startsWith("-Djdk.xml.") || flag.startsWith("-Djava.xml.")
                || (flag.startsWith("-javaagent:") && flag.contains("AFAPAgent.jar"));
    }

    private record EnabledMods(List<Path> roots, Path patchLib) {}

    private static EnabledMods enabledMods(AfapConfig config, Path mods, String enabled) throws IOException {
        var array = ENABLED.matcher(enabled);
        if (!array.find()) throw new IOException("Missing enabledMods");
        Set<String> wanted = new LinkedHashSet<>();
        var found = new HashMap<String, List<Path>>();
        STRING.matcher(array.group(1)).results().forEach(m -> wanted.add(m.group(1)));
        try (var entries = Files.newDirectoryStream(mods)) {
            for (Path dir : entries) {
                Path info = dir.resolve("mod_info.json");
                if (!Files.isRegularFile(info)) continue;
                var id = MOD_ID.matcher(readJson(info));
                if (id.find() && wanted.contains(id.group(1))) {
                    found.computeIfAbsent(id.group(1), _ -> new ArrayList<>()).add(dir);
                }
            }
        }
        var roots = new ArrayList<Path>();
        Path patchLib = null;
        for (String id : wanted) {
            if (!found.containsKey(id)) {
                AfapAgent.log("skipping missing enabled mod " + id);
                continue;
            }
            if (id.equals("patchlib")) {
                if (found.get(id).size() != 1) throw new IOException("Ambiguous PatchLib installation " + found.get(id));
                patchLib = found.get(id).getFirst();
            }
            for (Path dir : found.get(id)) if (!dir.equals(config.modDir())) roots.add(dir);
        }
        return new EnabledMods(roots, patchLib);
    }

    // Capture only. Hash entire jars (including scripts, headers and manifests) in resolution order.
    static MediaRef scriptKey(AfapConfig config) throws IOException {
        var digest = sha256();
        add(digest, "janino-1");
        add(digest, Runtime.version().toString());
        add(digest, System.getProperty("java.class.path"));
        Path mods = modsDir(config);
        String enabled = readJson(mods.resolve("enabled_mods.json"));
        add(digest, enabled);
        var roots = new ArrayList<Path>();
        roots.add(config.gameDir().resolve("starsector-core"));
        Path miko = config.gameDir().resolve("mikohime");
        if (Files.exists(miko)) roots.add(miko);
        roots.addAll(enabledMods(config, mods, enabled).roots());
        byte[] buffer = new byte[65536];
        for (Path root : roots) {
            var paths = new ArrayList<Path>();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return skipDirectory(root, dir, config.cacheDir()) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (name.endsWith(".jar") || name.endsWith(".java") || name.equals("mod_info.json")) paths.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
            paths.sort(null);
            for (Path path : paths) {
                add(digest, path.toString());
                add(digest, Long.toString(Files.size(path)));
                try (var in = Files.newInputStream(path)) {
                    for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
                }
            }
        }
        return new MediaRef(Kind.SCRIPTS, HexFormat.of().formatHex(digest.digest()));
    }

    static String readJson(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static boolean skipDirectory(Path root, Path dir, Path cache) {
        if (dir.equals(cache)) return true;
        if (dir.equals(root)) return false;
        String name = dir.getFileName().toString();
        return name.equals(".git") || name.equals(".build") || name.equalsIgnoreCase("cache")
                && dir.getParent().getFileName().toString().toLowerCase(Locale.ROOT).contains("graphicslib");
    }

    private static Path modsDir(AfapConfig config) {
        return gamePath(config, "mods");
    }

    static Path savesDir(AfapConfig config) {
        return gamePath(config, "saves");
    }

    private static Path gamePath(AfapConfig config, String name) {
        String path = System.getProperty("com.fs.starfarer.settings.paths." + name, "");
        return path.isBlank() ? config.gameDir().resolve(name)
                : config.gameDir().resolve("starsector-core").resolve(path).normalize();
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
                if (skipDirectory(root, dir, skip)) return FileVisitResult.SKIP_SUBTREE;
                if (depth == 0 || root.equals(dir)) return FileVisitResult.CONTINUE;
                children.add(scan(dir, depth - 1, skip));
                return FileVisitResult.SKIP_SUBTREE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = file.toString().substring(prefix);
                String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".log") || lower.endsWith(".bak") || lower.endsWith(".old")
                        || lower.endsWith(".tmp") || lower.contains(".afap-") || lower.startsWith("starsector.log.")
                        || lower.equals("thumbs.db") || lower.equals("desktop.ini") || lower.equals(".ds_store"))
                    return FileVisitResult.CONTINUE;
                out.writeUTF(name);
                out.writeLong(attrs.size());
                out.writeLong(attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS));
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

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
