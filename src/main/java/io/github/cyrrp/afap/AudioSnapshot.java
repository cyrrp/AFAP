package io.github.cyrrp.afap;

import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.openal.AL;

import static io.github.cyrrp.afap.ProfileStore.Kind.AUDIO;
import static org.lwjgl.openal.AL10.*;

/** Static effects only. The new sound manager owns the sources, listener and music stream. */
public final class AudioSnapshot {
    private record Sample(int format, int rate, int size, String hash) {}

    private static volatile Map<String, Integer> names;
    private static final Map<Integer, Sample> samples = new ConcurrentHashMap<>();
    private static volatile ProfileStore store;
    private static volatile boolean recording;
    private static IOException failure;

    private AudioSnapshot() {}

    public static void register(Map<String, Integer> buffers) {
        if (AfapAgent.isActive()) names = buffers;
    }

    static void start(ProfileStore target) {
        store = target;
        recording = true;
    }

    static void stopCapture() {
        recording = false;
        store = null;
        names = null;
        samples.clear();
    }

    /** Replaces the two loaders' upload call sites during capture. */
    public static void upload(int id, int format, ByteBuffer pcm, int rate) {
        alBufferData(id, format, pcm, rate);
        if (!recording) return;
        try {
            byte[] data = new byte[pcm.remaining()];
            pcm.duplicate().get(data);
            var ref = store.putMedia(AUDIO, data);
            samples.put(id, new Sample(format, rate, data.length, ref.hash()));
        } catch (IOException e) {
            failure = e;
            recording = false;
        }
    }

    static void capture() throws IOException {
        recording = false;
        if (failure != null) throw failure;
        if (names == null || names.isEmpty() || !samples.keySet().containsAll(names.values()))
            throw new IOException("Incomplete sound buffer table");
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeInt(samples.size());
        for (var entry : samples.entrySet()) {
            Sample sample = entry.getValue();
            out.writeInt(entry.getKey());
            out.writeInt(sample.format);
            out.writeInt(sample.rate);
            out.writeInt(sample.size);
            out.writeUTF(sample.hash);
        }
        out.writeInt(names.size());
        for (var entry : names.entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeInt(entry.getValue());
        }
        store.writeBlob("audio", bytes.toByteArray());
        AfapAgent.log("audio captured=" + samples.size() + " names=" + names.size());
        samples.clear();
    }

    static void restore(ProfileStore source, byte[] data) throws IOException {
        if (!AL.isCreated() || names == null) throw new IOException("Missing OpenAL context or sound manager");
        store = source;
        var in = new DataInputStream(new ByteArrayInputStream(data));
        var entries = new TreeMap<Integer, Sample>();
        var progress = AfapAgent.overlay;
        int total = in.readInt();
        if (progress != null) progress.audioTotal = total;
        for (int n = total; n > 0; n--) {
            int id = in.readInt();
            var sample = new Sample(in.readInt(), in.readInt(), in.readInt(), in.readUTF());
            if (id <= 0 || id > 100000 || entries.put(id, sample) != null) throw new IOException("Invalid AL ID " + id);
            if (progress != null && (n & 127) == 1) progress.audio = entries.size();
        }
        var saved = new HashMap<String, Integer>();
        for (int n = in.readInt(); n > 0; n--) saved.put(in.readUTF(), in.readInt());
        if (in.available() != 0 || saved.isEmpty() || !entries.keySet().containsAll(saved.values())
                || !saved.entrySet().containsAll(names.entrySet())) throw new IOException("Changed AL mapping");

        // OpenAL Soft can leave gaps between samples for streaming buffers.
        Set<Integer> existing = new HashSet<>(names.values());
        Set<Integer> missing = new HashSet<>();
        for (int id : entries.keySet()) {
            if (!alIsBuffer(id)) missing.add(id);
            else if (!existing.contains(id)) throw new IOException("Occupied AL buffer " + id);
        }
        existing.forEach(entries::remove);
        int limit = missing.stream().mapToInt(Integer::intValue).max().orElse(0);
        for (int n = 0; !missing.isEmpty(); n++) {
            int id = alGenBuffers();
            if (n >= limit || id <= 0 || id > limit) throw new IOException("Cannot reserve AL ID " + id);
            missing.remove(id);
        }
        if (alGetError() != AL_NO_ERROR) throw new IOException("AL reservation failed");
        entries.values().removeIf(sample -> sample.size == 0);
        samples.putAll(entries);
        names.putAll(saved);
        AfapAgent.log("audio restored=" + saved.size() + " pending=" + samples.size());
    }

    // Sound duration is queried before playback, when the native buffer is still empty.
    public static int metadata(int original, int id, int key) {
        Sample sample = samples.get(id);
        if (sample == null) return original;
        return switch (key) {
            case AL_SIZE -> sample.size;
            case AL_FREQUENCY -> sample.rate;
            case AL_CHANNELS -> sample.format >= AL_FORMAT_STEREO8 ? 2 : 1;
            case AL_BITS -> (sample.format & 1) == 1 ? 16 : 8;
            default -> original;
        };
    }

    public static void bind(int key, int id) {
        if (key == AL_BUFFER && id != 0 && samples.containsKey(id)) hydrate(id);
    }

    private static synchronized void hydrate(int id) {
        Sample sample = samples.get(id);
        if (sample == null) return;
        try {
            if (!AL.isCreated()) throw new IOException("Missing OpenAL context");
            byte[] bytes = store.readMedia(new ProfileStore.MediaRef(AUDIO, sample.hash));
            if (bytes.length != sample.size) throw new IOException("Invalid PCM size");
            var buffer = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
            int err = AL_NO_ERROR;
            for (int n = 0; n < 32 && (err = alGetError()) != AL_NO_ERROR; n++) {}
            if (err != AL_NO_ERROR) throw new IOException("Stuck OpenAL error 0x" + Integer.toHexString(err));
            alBufferData(id, sample.format, buffer.put(bytes).flip(), sample.rate);
            if (alGetError() != AL_NO_ERROR) throw new IOException("AL upload failed for " + id);
            samples.remove(id);
            if (alGetBufferi(id, AL_SIZE) != sample.size || alGetBufferi(id, AL_FREQUENCY) != sample.rate)
                throw new IOException("AL metadata mismatch for " + id);
        } catch (Exception e) {
            samples.remove(id);
            AfapAgent.failed(new IOException("AL buffer upload failed for " + id, e));
        }
    }
}
