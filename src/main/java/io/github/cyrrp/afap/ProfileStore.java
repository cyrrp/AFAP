package io.github.cyrrp.afap;

import java.io.*;
import jdk.internal.misc.VM;
import java.lang.reflect.Constructor;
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
    static final String FORMAT_VERSION = "afap-v11";
    public enum Kind { TEXTURE, AUDIO, SCRIPTS }
    public record MediaRef(Kind kind, String hash) {}
    private record Slice(long offset, int length) {}

    private final Path profile, media, decode, cache;
    private final int level;
    private final Map<MediaRef, Slice> index = new HashMap<>();
    private final Map<MediaRef, byte[]> pending = new LinkedHashMap<>();
    private final Map<MediaRef, Slice> decoded = new HashMap<>();
    private final Map<MediaRef, byte[]> additions = new HashMap<>();
    private final long mediaLimit, decodeLimit;
    private long pendingBytes, decodeBytes;
    private int batches, mediaCount;
    // Original pack lengths until index.zst commits all drained batches.
    private final Map<Path, Long> uncommitted = new HashMap<>();
    private boolean mediaFailed;
    private Path stage;
    private Path pendingInputs;
    private final Set<String> incomplete = new HashSet<>();

    public ProfileStore(AfapConfig config, String fingerprint) throws IOException {
        this(config, fingerprint, 128L << 20, 256L << 20);
    }

    ProfileStore(AfapConfig config, String fingerprint, long mediaLimit, long decodeLimit) throws IOException {
        this.mediaLimit = mediaLimit;
        this.decodeLimit = decodeLimit;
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

    // A snapshot can outlive the normals another mod selection writes to the shared cache.
    // The marker describes the index AFTER startup, so the first capture is immediately reusable.
    private byte[] normalIndex = new byte[0];

    private static byte[] normalIndex(Path normals) throws IOException {
        if (normals == null) return new byte[0];
        Path file = normals.resolve("prepatcher-normal-content.bin");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new byte[0];
        var hash = sha256();
        try (var in = new java.security.DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), hash)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return hash.digest();
    }

    void captureNormals(Path normals) throws IOException {
        normalIndex = normalIndex(normals);
    }

    boolean matchesNormals(Path normals) throws IOException {
        try (var marker = Files.newInputStream(profile.resolve("ready"))) {
            return Arrays.equals(marker.readNBytes(33), normalIndex(normals));
        }
    }

    Path patchLibReplay() { return profile.resolve("patchlib-replay.bin"); }

    public boolean published() {
        return Files.isRegularFile(profile.resolve("ready"));
    }

    void trackInputs(ProfileDiagnostics inputs, boolean capture, boolean published) {
        pendingInputs = inputs.prepare(profile.getFileName().toString(), capture, published);
    }

    void commitInputs() {
        if (pendingInputs == null) return;
        try {
            Files.move(pendingInputs, cache.resolve(ProfileDiagnostics.FILE), ATOMIC_MOVE, REPLACE_EXISTING);
            pendingInputs = null;
        } catch (IOException | RuntimeException e) {
            AfapAgent.log("Cache diagnostics commit skipped " + e);
            discardInputs();
        }
    }

    void discardInputs() {
        if (pendingInputs == null) return;
        try { Files.deleteIfExists(pendingInputs); }
        catch (IOException | RuntimeException e) { AfapAgent.log("Cache diagnostics cleanup skipped " + e); }
        pendingInputs = null;
    }

    private Path staged(String name) throws IOException {
        segment(name);
        if (stage == null) stage = Files.createTempDirectory(profile.getParent(), ".stage-");
        incomplete.add(name);
        return stage.resolve(name + ".zst");
    }

    public void writeBlob(String name, byte[] data) throws IOException {
        long start = System.nanoTime();
        try (var file = Files.newOutputStream(staged(name))) {
            pack(file, data, level);
        }
        incomplete.remove(name);
        AfapAgent.log("wrote " + name + " bytes=" + data.length + " writeMs=" + (System.nanoTime() - start) / 1e6);
    }

    @FunctionalInterface
    interface BlobWriter {
        void write(DataOutputStream out) throws IOException, ReflectiveOperationException;
    }

    void writeBlob(String name, BlobWriter encoder) throws IOException, ReflectiveOperationException {
        long start = System.nanoTime();
        int size;
        try (var file = Files.newOutputStream(staged(name));
             var zstd = Zstd.OUTPUT.newInstance(file, level, false, true)) {
            // Overlap default-level compression with traversal. One native worker bounds the queue.
            if (level == 1) Zstd.WORKERS.invoke(zstd, 1);
            var out = new DataOutputStream(new BufferedOutputStream(zstd, 256 * 1024));
            encoder.write(out);
            out.flush();
            size = out.size();
            // DataOutputStream saturates here. v8 offsets and the restore array require signed ints.
            if (size == Integer.MAX_VALUE) throw new IOException("Snapshot too large: " + name);
        }
        Files.writeString(stage.resolve(name + ".size"), Integer.toString(size));
        incomplete.remove(name);
        AfapAgent.log("streamed " + name + " bytes=" + size + " encodeWriteMs=" + (System.nanoTime() - start) / 1e6);
    }

    public byte[] readBlob(String name) throws IOException {
        if (!published()) throw new FileNotFoundException(profile.toString());
        long start = System.nanoTime();
        try (var file = new FileInputStream(profile.resolve(segment(name) + ".zst").toFile())) {
            // Inspect only the maximum Zstd header. A streaming frame needs no compressed array.
            byte[] header = file.readNBytes(18);
            // zstd-jni 1.5.7-4 throws for UNKNOWN (-1). No FCS bits and no single-segment
            // flag in the frame descriptor means the content length is absent.
            long size = header.length >= 6 && (header[4] & 0xe0) == 0 ? -1 : (long) Zstd.call(Zstd.SIZE, header);
            file.getChannel().position(0);
            byte[] data = size >= 0 ? decompress(file.readAllBytes(), size)
                    : readStream(file, profile.resolve(name + ".size"));
            if (name.equals("heap")) AfapAgent.log("read heap bytes=" + data.length
                    + " stream=" + (size < 0) + " readMs=" + (System.nanoTime() - start) / 1e6);
            return data;
        }
    }

    private static byte[] readStream(InputStream file, Path length) throws IOException {
        try (var in = Zstd.input(file)) {
            if (Files.notExists(length)) return in.readAllBytes();
            int size;
            try {
                size = Integer.parseInt(Files.readString(length).strip());
            } catch (NumberFormatException e) {
                throw new IOException("Invalid size: " + length, e);
            }
            if (size < 0 || size == Integer.MAX_VALUE) throw new IOException("Invalid size: " + length);
            byte[] data = new byte[size];
            // Consume the trailer (including checksum) and reject either direction of mismatch.
            if (in.readNBytes(data, 0, size) != size || in.read() != -1)
                throw new IOException("Wrong uncompressed size: " + length);
            return data;
        }
    }

    private void drainBatch() throws IOException {
        if (pending.isEmpty()) return;
        mediaFailed = true;
        append(pending, index, media, level, uncommitted);
        mediaFailed = false;
        batches++;
        pendingBytes = 0;
    }

    synchronized void flushMedia() throws IOException {
        if (mediaFailed) throw new IOException("Incomplete media write");
        long start = System.nanoTime();
        int decodeCount = additions.size();
        drainBatch();
        if (!uncommitted.isEmpty()) {
            mediaFailed = true;
            saveIndex(index, media, level);
            uncommitted.clear();
            mediaFailed = false;
        }
        long split = System.nanoTime();
        if (!additions.isEmpty()) {
            try {
                Files.createDirectories(decode);
                append(additions, decoded, decode, 1, null);
                saveIndex(decoded, decode, 1);
            } catch (IOException e) {
                AfapAgent.log("decode cache write skipped " + e);
            } finally {
                additions.clear();
            }
        }
        AfapAgent.log("media=" + mediaCount + " batches=" + batches + " flushMediaMs=" + (split - start) / 1e6
                + " decode=" + decodeCount + " decodeBytes=" + decodeBytes
                + " flushDecodeMs=" + (System.nanoTime() - split) / 1e6);
        batches = mediaCount = 0;
        decodeBytes = 0;
    }

    public void publish() throws IOException {
        if (stage == null) throw new IllegalStateException("No staged profile");
        if (!incomplete.isEmpty()) throw new IOException("Incomplete blobs in stage: " + incomplete);
        if (mediaFailed || !uncommitted.isEmpty() || !pending.isEmpty() || !additions.isEmpty()) flushMedia();
        Files.write(stage.resolve("ready"), normalIndex, CREATE_NEW);
        Path previous = moveToQuarantine(profile);
        try {
            Files.move(stage, profile, ATOMIC_MOVE);
        } catch (IOException failure) {
            if (previous != null) {
                try { Files.move(previous, profile, ATOMIC_MOVE); }
                catch (IOException rollback) { failure.addSuppressed(rollback); }
            }
            throw failure;
        }
        stage = null;
        commitInputs();
        if (previous != null) {
            try { Files.writeString(previous.resolve("reason.txt"), "Rebuilt"); }
            catch (IOException e) { AfapAgent.log("quarantine note skipped " + e); }
        }
    }

    public void quarantine(String fingerprint, String reason) throws IOException {
        Path dest = moveToQuarantine(profile.resolveSibling(segment(fingerprint)));
        if (dest != null) Files.writeString(dest.resolve("reason.txt"), reason);
    }

    private Path moveToQuarantine(Path source) throws IOException {
        if (!Files.exists(source)) return null;
        Path dir = Files.createDirectories(cache.resolve("quarantine"));
        return Files.move(source, dir.resolve(source.getFileName() + "-" + UUID.randomUUID()), ATOMIC_MOVE);
    }

    private static String packFile(Kind kind) {
        return switch (kind) {
            case TEXTURE -> "textures.pack";
            case AUDIO -> "audio.pack";
            case SCRIPTS -> "janino.pack";
        };
    }

    public MediaRef putMedia(Kind kind, byte[] bytes) throws IOException {
        return putMedia(kind, ByteBuffer.wrap(bytes));
    }

    // Hash the caller's view before copying. The GL scratch buffer and OpenAL PCM
    // are reusable immediately after this call, including on a cache hit.
    MediaRef putMedia(Kind kind, ByteBuffer source) throws IOException {
        return putMedia(mediaKey(kind, source), source);
    }

    static MediaRef mediaKey(Kind kind, ByteBuffer source) {
        var digest = sha256();
        digest.update(source.duplicate());
        return new MediaRef(kind, HexFormat.of().formatHex(digest.digest()));
    }

    MediaRef putMedia(MediaRef key, ByteBuffer source) throws IOException {
        synchronized (this) {
            openMedia(true);
            if (mediaFailed) throw new IOException("Incomplete media write");
            if (index.containsKey(key) || pending.containsKey(key)) return key;
            int size = source.remaining();
            if (pendingBytes + size > mediaLimit) drainBatch();
            byte[] copy = new byte[size];
            source.duplicate().get(copy);
            pending.put(key, copy);
            pendingBytes += size;
            mediaCount++;
            // An oversized mip gets a batch of its own.
            if (pendingBytes >= mediaLimit) drainBatch();
            return key;
        }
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
        Slice slice;
        synchronized (this) {
            byte[] recent = additions.get(key);
            if (recent != null) return recent;
            slice = decoded.get(key);
        }
        if (slice == null) return null;
        return read(decode.resolve(packFile(key.kind)), slice);
    }

    // Bound optional PNG/OGG references independently of the single Janino script bundle.
    synchronized boolean canDecode(long size) {
        return size <= decodeLimit - decodeBytes;
    }

    synchronized boolean remember(MediaRef key, byte[] bytes) {
        if (writer == null) throw new IllegalStateException("Missing cache lock");
        if (key.kind != Kind.SCRIPTS && !canDecode(bytes.length)) return false;
        if (additions.putIfAbsent(key, bytes) != null) return false;
        if (key.kind != Kind.SCRIPTS) decodeBytes += bytes.length;
        return true;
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

    private static void append(Map<MediaRef, byte[]> entries, Map<MediaRef, Slice> target, Path dir,
                               int compression, Map<Path, Long> originalSizes) throws IOException {
        for (Kind kind : Kind.values()) {
            if (entries.keySet().stream().noneMatch(key -> key.kind == kind)) continue;
            Path path = dir.resolve(packFile(kind));
            try (var file = Files.newOutputStream(path, CREATE, APPEND)) {
                long offset = Files.size(path);
                if (originalSizes != null) originalSizes.putIfAbsent(path, offset);
                for (var it = entries.entrySet().iterator(); it.hasNext();) {
                    var entry = it.next();
                    if (entry.getKey().kind != kind) continue;
                    int length = pack(file, entry.getValue(), compression);
                    target.put(entry.getKey(), new Slice(offset, length));
                    offset += length;
                    it.remove();
                }
            }
        }
    }

    private static void saveIndex(Map<MediaRef, Slice> target, Path dir, int compression) throws IOException {
        var out = ByteBuffer.allocate(target.size() * 45);
        target.forEach((key, slice) -> out.put((byte) key.kind.ordinal()).put(HexFormat.of().parseHex(key.hash))
                .putLong(slice.offset).putInt(slice.length));
        Path temp = Files.createTempFile(dir, "index-", ".tmp");
        try {
            try (var file = Files.newOutputStream(temp)) {
                pack(file, out.array(), compression);
            }
            Files.move(temp, dir.resolve("index.zst"), ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public synchronized void close() throws IOException {
        discardInputs();
        pending.clear();
        additions.clear();
        var lock = writer;
        writer = null;
        try (lock) {
            for (var pack : uncommitted.entrySet()) {
                try (var file = FileChannel.open(pack.getKey(), WRITE)) {
                    file.truncate(pack.getValue());
                } catch (IOException e) {
                    AfapAgent.log("media rollback failed " + e);
                }
            }
            uncommitted.clear();
            if (stage != null) {
                try (var files = Files.newDirectoryStream(stage)) {
                    for (Path file : files) Files.delete(file);
                }
                Files.delete(stage);
                stage = null;
            }
        }
    }

    // Only this loader can see the shaded JNI classes and their matching native library.
    private static final class Zstd {
        static final Method COMPRESS, DECOMPRESS, BOUND, SIZE, WORKERS;
        static final Constructor<? extends InputStream> INPUT;
        static final Constructor<? extends OutputStream> OUTPUT;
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
                INPUT = isolated.loadClass("com.github.luben.zstd.ZstdInputStream")
                        .asSubclass(InputStream.class).getConstructor(InputStream.class);
                OUTPUT = isolated.loadClass("com.github.luben.zstd.ZstdOutputStream")
                        .asSubclass(OutputStream.class).getConstructor(OutputStream.class, int.class, boolean.class, boolean.class);
                WORKERS = OUTPUT.getDeclaringClass().getMethod("setWorkers", int.class);
            } catch (ReflectiveOperationException | IOException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        // Windows holds the loaded DLL open. Reuse a verified, version-specific copy
        // instead of leaving a new temp file on disk after each game launch.
        private static void loadNative(ClassLoader isolated) throws IOException, ReflectiveOperationException {
            boolean linux = "Linux".equals(System.getProperty("os.name"));
            String resource = linux ? "linux/amd64/libzstd-jni-1.5.7-4.so" : "win/amd64/libzstd-jni-1.5.7-4.dll";
            byte[] binary;
            try (var in = isolated.getResourceAsStream(resource)) {
                if (in == null) throw new IOException("Missing " + resource + ". Install AFAP for your platform.");
                binary = in.readAllBytes();
            }
            if (linux) {
                // Linux keeps the mapping alive after unlink. Avoid sharing a predictable path in /tmp.
                Path so = Files.createTempFile("afap-zstd-", ".so");
                try {
                    Files.write(so, binary);
                    loadLibrary(isolated, so.toAbsolutePath());
                } finally {
                    Files.deleteIfExists(so);
                }
                return;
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
            loadLibrary(isolated, dll);
        }

        private static void loadLibrary(ClassLoader isolated, Path path) throws ReflectiveOperationException {
            Class<?> nativeApi = isolated.loadClass("com.github.luben.zstd.util.Native");
            Method load = nativeApi.getDeclaredMethod("loadLibraryFile", String.class);
            load.setAccessible(true);
            load.invoke(null, path.toString());
            nativeApi.getMethod("assumeLoaded").invoke(null);
        }

        static InputStream input(InputStream file) throws IOException {
            try { return INPUT.newInstance(file); }
            catch (ReflectiveOperationException e) { throw new IOException("Zstd input", e); }
        }

        static Object call(Method method, Object... args) throws IOException {
            try {
                return method.invoke(null, args);
            } catch (ReflectiveOperationException e) {
                throw new IOException("Zstd " + method.getName(), e);
            }
        }
    }

    private static int pack(OutputStream out, byte[] data, int level) throws IOException {
        int capacity = Math.toIntExact((long) Zstd.call(Zstd.BOUND, (long) data.length));
        byte[] frame = new byte[capacity];
        // Standard Zstd frame with embedded content length and checksum.
        long size = (long) Zstd.call(Zstd.COMPRESS, frame, data, level, true);
        if (size <= 0 || size > capacity) throw new IOException("Zstd compression failed");
        out.write(frame, 0, (int) size);
        return (int) size;
    }

    private static byte[] unpack(byte[] encoded) throws IOException {
        return decompress(encoded, (long) Zstd.call(Zstd.SIZE, encoded));
    }

    private static byte[] decompress(byte[] encoded, long size) throws IOException {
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

    record Profile(String fingerprint, Path patchLib, Path normals) {}

    static Profile profile(AfapConfig config, List<String> flags) throws IOException {
        return profile(config, flags, new ProfileDiagnostics(config));
    }

    static Profile profile(AfapConfig config, List<String> flags, ProfileDiagnostics inputs) throws IOException {
        Path core = coreDir(config);
        Path mods = modsDir(config);
        Path enabledFile = mods.resolve("enabled_mods.json");
        Path cache = config.cacheDir();
        var scans = new ArrayList<ForkJoinTask<byte[]>>();
        scans.add(scan(core, 3, cache, null, core, config.gameDir()));
        Path miko = config.gameDir().resolve("mikohime");
        if (Files.isDirectory(miko)) scans.add(scan(miko, 1, cache));
        Path dds = mods.resolve("DDSCache");
        boolean hasDds = Files.isDirectory(dds);
        if (hasDds) scans.add(scan(dds, 3, cache));
        String enabled = readJson(enabledFile);
        var active = enabledMods(config, mods, enabled);
        for (Path dir : active.roots()) {
            Path generated = null;
            if (dir.equals(active.prepatcher())) generated = dir.resolve("cache/bindings.cache");
            if (dir.equals(active.graphicsLib())) generated = dir.resolve("cache");
            scans.add(scan(dir, 3, cache, generated));
        }
        var digest = sha256();
        inputs.add(digest, "snapshot format", FORMAT_VERSION);
        // Older cold snapshots can lack maps written after FR indexed the mods.
        if (active.graphicsLib() != null) inputs.add(digest, "GraphicsLib", "GraphicsLib live normals v1");
        inputs.add(digest, "DDSCache", hasDds ? "DDSCache" : "no DDSCache");
        inputs.add(digest, "Java version", Runtime.version().toString());
        if (active.patchLib() != null) inputs.add(digest, "Java vendor", System.getProperty("java.vendor"));
        // VM.getRuntimeArguments() omits -cp. Track the resolved classpath even without PatchLib.
        inputs.add(digest, "classpath", System.getProperty("java.class.path"));
        if (active.patchLib() != null) PatchLibBridge.fingerprint(active.patchLib(), digest);
        inputs.add(digest, "game directory", config.gameDir().toString());
        if (flags == null) flags = List.of(VM.getRuntimeArguments());
        for (String flag : flags) {
            String clean = flag.strip().replace('\\', '/');
            if (ignoredFlag(clean)) continue;
            inputs.add(digest, "JVM arguments", clean);
        }
        for (Path dir : active.roots()) inputs.add(digest, "enabled mods or load order", dir.getFileName().toString());
        try {
            for (var scan : scans) inputs.files(digest, scan.join());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        Path normals = active.graphicsLib() == null ? null : active.graphicsLib().resolve("cache");
        return new Profile(HexFormat.of().formatHex(digest.digest()), active.patchLib(), normals);
    }

    private static boolean ignoredFlag(String flag) {
        if (flag.startsWith("-XX:")) {
            int value = flag.indexOf('=');
            return switch (value < 0 ? flag : flag.substring(0, value)) {
                case "-XX:StartFlightRecording", "-XX:FlightRecorderOptions", "-XX:+FlightRecorder", "-XX:-FlightRecorder",
                     "-XX:+UnlockDiagnosticVMOptions", "-XX:-UnlockDiagnosticVMOptions",
                     "-XX:+DebugNonSafepoints", "-XX:-DebugNonSafepoints",
                     "-XX:+PreserveFramePointer", "-XX:-PreserveFramePointer",
                     "-XX:+HeapDumpOnOutOfMemoryError", "-XX:-HeapDumpOnOutOfMemoryError",
                     "-XX:+CreateCoredumpOnCrash", "-XX:-CreateCoredumpOnCrash",
                     "-XX:HeapDumpPath", "-XX:HeapDumpGzipLevel", "-XX:ErrorFile" -> true;
                default -> false;
            };
        }
        return flag.startsWith("-Xms") || flag.startsWith("-Xmx") || flag.startsWith("-Xss")
                || flag.startsWith("-Xlog:") || flag.startsWith("-Dafap.")
                || flag.startsWith("-Djdk.xml.") || flag.startsWith("-Djava.xml.")
                || (flag.startsWith("-javaagent:") && flag.contains("AFAPAgent.jar"));
    }

    private record EnabledMods(List<Path> roots, Path patchLib, Path prepatcher, Path graphicsLib) {}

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
        Path patchLib = null, prepatcher = null, graphicsLib = null;
        for (String id : wanted) {
            if (!found.containsKey(id)) {
                AfapAgent.log("skipping missing enabled mod " + id);
                continue;
            }
            if (id.equals("patchlib")) {
                if (found.get(id).size() != 1) throw new IOException("Ambiguous PatchLib installation " + found.get(id));
                patchLib = found.get(id).getFirst();
            }
            if (found.get(id).size() == 1) {
                if (id.equals("starsector_prepatcher")) prepatcher = found.get(id).getFirst();
                if (id.equals("shaderLib")) graphicsLib = found.get(id).getFirst();
            }
            // Preserve enabledMods order, but enumerate copies of the same mod deterministically.
            found.get(id).sort(null);
            for (Path dir : found.get(id)) if (!dir.equals(config.modDir())) roots.add(dir);
        }
        return new EnabledMods(roots, patchLib, prepatcher, graphicsLib);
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
        roots.add(coreDir(config));
        Path miko = config.gameDir().resolve("mikohime");
        if (Files.exists(miko)) roots.add(miko);
        roots.addAll(enabledMods(config, mods, enabled).roots());
        byte[] buffer = new byte[65536];
        for (Path root : roots) {
            var paths = new ArrayList<Path>();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (root.equals(config.gameDir()) && !root.equals(dir) && root.equals(dir.getParent())
                            && !coreFolder(dir)) return FileVisitResult.SKIP_SUBTREE;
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

    private static final Set<String> PROJECT_DIRS = Set.of(".idea", ".vscode", ".vs", ".fleet", ".settings");

    private static boolean skipDirectory(Path root, Path dir, Path cache) {
        if (dir.equals(cache)) return true;
        if (dir.equals(root)) return false;
        String name = dir.getFileName().toString();
        return name.equals(".git") || name.equals(".build")
                || name.startsWith(".") && PROJECT_DIRS.contains(name.toLowerCase(Locale.ROOT))
                || name.equalsIgnoreCase("cache")
                && dir.getParent().getFileName().toString().toLowerCase(Locale.ROOT).contains("graphicslib");
    }

    private static Path coreDir(AfapConfig config) {
        Path game = config.gameDir();
        Path nested = game.resolve("starsector-core");
        return !Files.isDirectory(nested) && Files.isRegularFile(game.resolve("starfarer.api.jar")) ? game : nested;
    }

    // On flat Linux installations, mods, saves and launcher state sit beside the core assets.
    private static boolean coreFolder(Path dir) {
        return switch (dir.getFileName().toString()) {
            case "data", "graphics", "sounds", "native" -> true;
            default -> false;
        };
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
                : coreDir(config).resolve(path).normalize();
    }

    private static ForkJoinTask<byte[]> scan(Path root, int depth, Path skip) {
        return scan(root, depth, skip, null);
    }

    // Keep the extension check anchored. A mod can ship real assets like foo.log.json.
    private static final Pattern LOG_SUFFIX = Pattern.compile(
            "(?:[._-][0-9]+)*(?:\\.(?:gz|zip|bz2|xz|zst|lz4|lck|lock))?");
    private static final Set<String> TEXT_LOGS = Set.of("log.txt", "debuglog.txt", "crashlog.txt", "gpu_log.txt");
    private static final Set<String> LAUNCH_FILES = Set.of("vmparams", "fr.vmparams", "fr.linux.vmparams", "miko_simple.txt");
    private static final Pattern CORE_DUMP = Pattern.compile("core(?:\\.[0-9]+)?");

    private static boolean ignoredFile(Path file, Path base, boolean coreRoot) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        // The JVM has already expanded the launch files. A mod may use the same names for data.
        if (coreRoot && (LAUNCH_FILES.contains(name) || name.startsWith("core") && CORE_DUMP.matcher(name).matches()))
            return true;
        if (name.endsWith(".jfr") || name.endsWith(".jfr.gz") || name.endsWith(".jfr.part") || name.endsWith(".jfc")
                || name.endsWith(".hprof") || name.endsWith(".hprof.gz") || name.endsWith(".mdmp")
                || name.startsWith("hs_err_pid") && name.endsWith(".dmp")
                || name.equals(".project") || name.equals(".classpath") || name.endsWith(".iml")
                || name.endsWith(".ipr") || name.endsWith(".iws") || name.endsWith(".code-workspace"))
            return true;
        if (name.endsWith(".bak") || name.endsWith(".old") || name.endsWith(".tmp")
                || name.endsWith(".swp") || name.endsWith("~") || name.contains(".afap-")
                || name.equals("thumbs.db") || name.equals("desktop.ini") || name.equals(".ds_store"))
            return true;
        int log = name.lastIndexOf(".log");
        if (log >= 0 && LOG_SUFFIX.matcher(name).region(log + 4, name.length()).matches()) return true;
        if (!TEXT_LOGS.contains(name)) return false;
        Path parent = file.getParent();
        return parent.equals(base) || parent.endsWith("bin") || parent.getFileName().toString().equalsIgnoreCase("logs");
    }

    private static ForkJoinTask<byte[]> scan(Path root, int depth, Path skip, Path generated) {
        return scan(root, depth, skip, generated, root, null);
    }

    private static ForkJoinTask<byte[]> scan(Path root, int depth, Path skip, Path generated, Path base, Path game) {
        return ForkJoinTask.adapt(() -> {
            try { return metadata(root, depth, skip, generated, base, game); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }).fork();
    }

    private record FileStamp(String name, long size, long modified) {}

    private static byte[] metadata(Path root, int depth, Path skip, Path generated, Path base, Path game) throws IOException {
        var files = new ArrayList<FileStamp>();
        var children = new TreeMap<String, ForkJoinTask<byte[]>>();
        int prefix = root.toString().length() + 1;
        // Sort within each work item, including the recursive walk below the parallelism limit.
        // Never open assets to hash their contents.
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(generated) || skipDirectory(root, dir, skip)) return FileVisitResult.SKIP_SUBTREE;
                if (depth == 0 || root.equals(dir)) return FileVisitResult.CONTINUE;
                if (root.equals(game) && !coreFolder(dir)) return FileVisitResult.SKIP_SUBTREE;
                children.put(dir.getFileName().toString(), scan(dir, depth - 1, skip, generated, base, null));
                return FileVisitResult.SKIP_SUBTREE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!file.equals(generated) && !ignoredFile(file, base, game != null)) {
                    files.add(new FileStamp(file.toString().substring(prefix), attrs.size(),
                            attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                if (error instanceof NoSuchFileException && ignoredFile(file, base, game != null)) return FileVisitResult.CONTINUE;
                throw error;
            }
        });
        files.sort((a, b) -> a.name().compareTo(b.name()));
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeUTF(root.toString());
        int header = bytes.size();
        for (var file : files) {
            out.writeUTF(file.name());
            out.writeLong(file.size());
            out.writeLong(file.modified());
        }
        for (var child : children.values()) out.write(child.join());
        // Root presence matters (especially DDSCache). Empty descendants are incidental.
        if (!root.equals(base) && bytes.size() == header) return new byte[0];
        return bytes.toByteArray();
    }

    static void add(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
