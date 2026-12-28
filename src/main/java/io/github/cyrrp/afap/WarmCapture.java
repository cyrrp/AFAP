package io.github.cyrrp.afap;

import java.awt.Color;
import java.io.*;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import io.github.cyrrp.afap.ProfileStore.MediaRef;
import static io.github.cyrrp.afap.ProfileStore.Kind.*;

/** Disposable startup caches. FR still resolves paths, chooses DDS, uploads and owns every buffer. */
public final class WarmCapture {
    static boolean expensive(long nanos) { return nanos >= 2_000_000; }
    private static volatile WarmCapture active;
    private final ProfileStore store;
    private final Path normals;
    private final LongAdder generatedNormals = new LongAdder();
    private final FutureTask<MediaRef> environment;
    private final List<Map<String, byte[]>> compilers = new ArrayList<>();
    private final Set<String> preloaded = ConcurrentHashMap.newKeySet();
    private final LongAdder janinoHits = new LongAdder();
    private final Stats png = new Stats(), ogg = new Stats();
    private static final class Stats {
        final LongAdder hits = new LongAdder(), misses = new LongAdder(), saved = new LongAdder();
        final LongAdder stored = new LongAdder(), corrupt = new LongAdder();

        @Override public String toString() {
            return "hits=" + hits + " misses=" + misses + " stored=" + stored + " corrupt=" + corrupt
                    + " savedMs=" + saved.sum() / 1e6;
        }
    }

    private WarmCapture(ProfileStore store, AfapConfig config, Path normals) throws IOException {
        this.store = store;
        this.normals = normals;
        store.openDecode();
        environment = new FutureTask<>(() -> ProfileStore.scriptKey(config));
        Thread.ofPlatform().daemon().name("AFAP script fingerprint").start(environment);
    }

    static void start(ProfileStore store, AfapConfig config, Path normals) throws IOException {
        active = new WarmCapture(store, config, normals);
    }

    static void discard() { active = null; }

    static void finish() throws IOException {
        var cache = active;
        discard();
        cache.store.captureNormals(cache.normals);
        cache.saveScripts();
        if (cache.generatedNormals.sum() != 0)
            AfapAgent.log("GraphicsLib newly generated normals loaded=" + cache.generatedNormals.sum());
        AfapAgent.log("DecodeCache PNG " + cache.png + " OGG " + cache.ogg);
        AfapAgent.log("Janino preloaded=" + cache.preloaded.size() + " hits=" + cache.janinoHits);
    }

    private static String missing(String path) {
        return "Resource [" + path + "] not found in game and mod resources.";
    }

    // FR indexes files before GraphicsLib writes its normal maps. Only handle a
    // confirmed miss for an unfiltered mod lookup during this startup.
    public static InputStream generatedNormal(Throwable failure, String path, String filter, boolean withoutMods)
            throws Throwable {
        var cache = active;
        if (cache == null || cache.normals == null || withoutMods || filter != null || path == null
                || !path.startsWith("cache/") || !path.endsWith("_normal.png")
                || failure.getClass() != RuntimeException.class || !missing(path).equals(failure.getMessage()))
            throw failure;
        String name = path.substring(6);
        if (name.contains("/") || name.contains("\\") || name.contains(":") || name.indexOf(0) >= 0)
            throw failure;
        try {
            Path file = cache.normals.resolve(name);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw failure;
            var input = Files.newInputStream(file);
            cache.generatedNormals.increment();
            return input;
        } catch (IOException | InvalidPathException e) {
            failure.addSuppressed(e);
            throw failure;
        }
    }

    public static void seed(Map<String, byte[]> bytecodes) {
        var cache = active;
        if (cache == null) return;
        synchronized (cache.compilers) {
            cache.compilers.add(bytecodes);
            try {
                byte[] data = cache.store.decoded(cache.environment.get());
                if (data == null) return;
                var in = new DataInputStream(new ByteArrayInputStream(data));
                var scripts = new HashMap<String, byte[]>();
                while (in.available() > 0) {
                    String name = in.readUTF();
                    int size = in.readInt();
                    if (size < 4 || size > in.available()) throw new IOException("Invalid Janino entry");
                    byte[] code = in.readNBytes(size);
                    if (ByteBuffer.wrap(code).getInt() != 0xcafebabe) throw new IOException("Invalid class");
                    scripts.put(name, code);
                }
                cache.preloaded.addAll(scripts.keySet());
                bytecodes.putAll(scripts);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | ExecutionException e) {
                AfapAgent.log("Janino cache miss " + e);
            }
        }
    }

    public static void used(Object code, String name) {
        var cache = active;
        if (cache != null && code != null && cache.preloaded.contains(name)) cache.janinoHits.increment();
    }

    private void saveScripts() {
        var scripts = new TreeMap<String, byte[]>();
        synchronized (compilers) {
            for (var map : compilers) scripts.putAll(map);
        }
        if (scripts.isEmpty() || preloaded.equals(scripts.keySet())) return;
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            for (var entry : scripts.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue().length);
                out.write(entry.getValue());
            }
            store.remember(environment.get(), bytes.toByteArray());
            AfapAgent.log("Janino stored=" + scripts.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException e) {
            AfapAgent.log("Janino cache write skipped " + e);
        }
    }

    // On a miss this stream replays the original bytes to FR, with no second disk/zip read.
    private static final class Decode extends ByteArrayInputStream {
        final MediaRef key;
        final Stats stats;
        final Object hit;
        final long start;

        Decode(byte[] source, WarmCapture cache, Class<?> type, String channels, boolean alpha, Class<?> provider) {
            super(source);
            long lookup = System.nanoTime();
            boolean audio = channels != null;
            stats = audio ? cache.ogg : cache.png;
            var digest = ProfileStore.sha256();
            digest.update((byte) 2); // Version 2 references, separate namespaces for PNG and PCM.
            if (!audio) digest.update(PNG_RECIPE);
            if (audio) {
                String shape = provider.getName() + "\0" + type.getName() + "\0" + channels + "\0" + ByteOrder.nativeOrder() + "\0";
                digest.update(shape.getBytes(StandardCharsets.UTF_8));
            }
            digest.update((byte) (audio ? 2 : alpha ? 1 : 0));
            key = new MediaRef(audio ? AUDIO : TEXTURE, HexFormat.of().formatHex(digest.digest(source)));
            Object result = null;
            try {
                byte[] data = cache.store.decoded(key);
                if (data != null) {
                    var in = ByteBuffer.wrap(data);
                    long nanos = in.getLong();
                    result = type.getConstructor().newInstance();
                    if (audio) sound(result, channels, in, cache.store, key);
                    else texture(result, in, cache.store, key);
                    stats.hits.increment();
                    stats.saved.add(nanos - (System.nanoTime() - lookup));
                }
            } catch (IOException | ReflectiveOperationException | RuntimeException e) {
                stats.corrupt.increment();
                result = null;
            }
            if (result == null) stats.misses.increment();
            hit = result;
            start = System.nanoTime();
        }

        void save(Object value, String channels) {
            long nanos = System.nanoTime() - start;
            var cache = active;
            if (cache == null || (channels == null && !expensive(nanos))) return;
            try {
                ByteBuffer data = channels == null ? texture(value, null, cache.store, key)
                        : sound(value, channels, null, cache.store, key);
                if (data == null) return;
                data.putLong(0, nanos);
                data.put(binding(key, data.array()));
                if (cache.store.remember(key, data.array())) stats.stored.increment();
            } catch (IOException | ReflectiveOperationException | RuntimeException e) {
                stats.corrupt.increment();
            }
        }
    }

    public static InputStream png(InputStream input, String mode, String path, Class<?> type) throws IOException {
        var cache = active;
        if (cache == null || !path.regionMatches(true, path.length() - 4, ".png", 0, 4)) return input;
        byte[] source;
        try (input) { source = input.readAllBytes(); }
        if (source.length < 8 || ByteBuffer.wrap(source).getLong() != 0x89504e470d0a1a0aL)
            return new ByteArrayInputStream(source);
        return new Decode(source, cache, type, null, "TEXTURE_ALPHA_ADDER".equals(mode), null);
    }

    public static Object hit(InputStream input) { return input instanceof Decode d ? d.hit : null; }

    public static void analyzed(Object value, InputStream input) {
        if (input instanceof Decode d) d.save(value, null);
    }

    public static Object ogg(Object decoder, InputStream input, MethodHandle load, String channels) throws Throwable {
        var cache = active;
        if (cache == null) return load.invoke(decoder, input);
        byte[] source;
        try (input) { source = input.readAllBytes(); }
        var stream = new Decode(source, cache, load.type().returnType(), channels, false, decoder.getClass());
        if (stream.hit != null) return stream.hit;
        Object result = load.invoke(decoder, stream);
        stream.save(result, channels);
        return result;
    }

    private static ByteBuffer pixels(ByteBuffer in) {
        return ByteBuffer.allocateDirect(in.remaining()).order(ByteOrder.nativeOrder()).put(in).flip();
    }

    // Isolated decoder epoch for these FR builds and the default JDK reader only.
    private static final byte[] PNG_RECIPE = ("FR-1.0.10/PNG1/" + Runtime.version() + "/"
            + System.getProperty("java.vendor")).getBytes(StandardCharsets.UTF_8);

    private static byte[] rgbaHash(ByteBuffer pixels, int width, boolean alpha) {
        var hash = ProfileStore.sha256();
        if (alpha) hash.update(pixels);
        else {
            var row = new byte[width * 4];
            for (int i = 3; i < row.length; i += 4) row[i] = -1;
            while (pixels.hasRemaining()) {
                for (int i = 0; i < row.length; i += 4) pixels.get(row, i, 3);
                hash.update(row);
            }
        }
        return hash.digest();
    }

    private static ByteBuffer texture(Object value, ByteBuffer data, ProfileStore store, MediaRef key) throws ReflectiveOperationException, IOException {
        boolean read = data != null;
        Class<?> type = value.getClass();
        Field buffer = type.getField("buffer");
        ByteBuffer pixels = read ? null : ((ByteBuffer) buffer.get(value)).duplicate();
        if (!read) {
            int size = 104;
            // Leave room for short OGG references within the shared decode budget.
            if (!store.canDecode((long) size + (1 << 20))) return null;
            data = ByteBuffer.allocate(size).position(8);
        }
        for (String name : List.of("imageWidth", "imageHeight", "width", "height")) {
            Field field = type.getField(name);
            if (read) field.setInt(value, data.getInt());
            else data.putInt(field.getInt(value));
        }
        Field alpha = type.getField("hasAlpha");
        if (read) alpha.setBoolean(value, data.getInt() != 0);
        else data.putInt(alpha.getBoolean(value) ? 1 : 0);
        for (String name : List.of("mean", "weighted", "median")) {
            Field field = type.getField(name);
            if (read) field.set(value, new Color(data.getInt(), true));
            else data.putInt(((Color) field.get(value)).getRGB());
        }
        int width = data.getInt(16), height = data.getInt(20);
        boolean hasAlpha = alpha.getBoolean(value);
        int count = Math.multiplyExact(width, height);
        if (width <= 0 || height <= 0 || data.getInt(8) != width || data.getInt(12) != height
                || data.getInt(24) != (hasAlpha ? 1 : 0)) throw new IllegalArgumentException();
        int rawSize = Math.multiplyExact(count, hasAlpha ? 4 : 3);
        if (!read) {
            if (pixels.remaining() != rawSize) return null;
            data.put(rgbaHash(pixels, width, hasAlpha));
        } else {
            byte[] ref = data.array();
            if (ref.length != 104 || !Arrays.equals(ref, 72, 104, binding(key, ref), 0, 32))
                throw new IOException("Invalid PNG link");
            byte[] rgba = store.readMedia(new MediaRef(TEXTURE, HexFormat.of().formatHex(ref, 40, 72)));
            if (rgba.length != Math.multiplyExact(count, 4)
                    || !Arrays.equals(ref, 40, 72, ProfileStore.sha256().digest(rgba), 0, 32)) throw new IOException("Wrong PNG media");
            if (!hasAlpha) for (int i = 0, j = 0; i < rgba.length; i += 4) {
                if (rgba[i + 3] != -1) throw new IllegalArgumentException();
                rgba[j++] = rgba[i]; rgba[j++] = rgba[i + 1]; rgba[j++] = rgba[i + 2];
            }
            buffer.set(value, pixels(ByteBuffer.wrap(rgba, 0, rawSize)));
        }
        return data;
    }

    // Bind decode cost, metadata and media reference to the source key.
    private static byte[] binding(MediaRef key, byte[] ref) {
        var digest = ProfileStore.sha256();
        digest.update(HexFormat.of().parseHex(key.hash()));
        digest.update(ref, 0, ref.length - 32);
        return digest.digest();
    }

    // RC10 reuses one obfuscated name for both a ByteBuffer and an int.
    private static ByteBuffer sound(Object value, String channels, ByteBuffer data, ProfileStore store, MediaRef key)
            throws ReflectiveOperationException, IOException {
        Field pcm = null, rate = null, count = null;
        for (Field field : value.getClass().getFields()) {
            if (field.getType() == ByteBuffer.class) pcm = field;
            if (field.getType() != int.class) continue;
            if (field.getName().equals(channels)) count = field;
            else rate = field;
        }
        if (data != null) {
            byte[] ref = data.array();
            if (ref.length != 80 || !Arrays.equals(ref, 48, 80, binding(key, ref), 0, 32))
                throw new IOException("Invalid PCM link");
            byte[] pcmBytes = store.readMedia(new MediaRef(AUDIO, HexFormat.of().formatHex(ref, 16, 48)));
            if (!Arrays.equals(ref, 16, 48, ProfileStore.sha256().digest(pcmBytes), 0, 32))
                throw new IOException("Wrong PCM media");
            count.setInt(value, data.getInt());
            rate.setInt(value, data.getInt());
            pcm.set(value, pixels(ByteBuffer.wrap(pcmBytes)));
            return data;
        }
        var digest = ProfileStore.sha256();
        digest.update(((ByteBuffer) pcm.get(value)).duplicate());
        return ByteBuffer.allocate(80).position(8)
                .putInt(count.getInt(value)).putInt(rate.getInt(value)).put(digest.digest());
    }
}
