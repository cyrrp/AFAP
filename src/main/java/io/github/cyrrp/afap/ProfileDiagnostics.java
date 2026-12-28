package io.github.cyrrp.afap;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static io.github.cyrrp.afap.AfapAgent.log;

/** Optional explanation of the fingerprint. Never used to decide whether a snapshot is safe. */
final class ProfileDiagnostics {
    static final String FILE = "last-profile.bin";
    private static final int MAGIC = 0x41464901;
    private static final int MAX_ROOT_BYTES = 128 << 20;
    private final AfapConfig config;
    boolean normalsChanged;
    private final Map<String, MessageDigest> groups = new LinkedHashMap<>();
    private final List<byte[]> scans = new ArrayList<>();

    ProfileDiagnostics(AfapConfig config) { this.config = config; }

    void add(MessageDigest fingerprint, String group, String value) {
        ProfileStore.add(fingerprint, value);
        // JVM options and classpaths may contain private values. Only persist group hashes.
        ProfileStore.add(groups.computeIfAbsent(group, _ -> ProfileStore.sha256()), value);
    }

    void files(MessageDigest fingerprint, byte[] metadata) {
        fingerprint.update(metadata);
        scans.add(metadata);
    }

    // Stage at preflight, while the metadata still describes the inputs used to select the mode.
    // ProfileStore promotes this file only after publication or a successful restore.
    Path prepare(String fingerprint, boolean capture, boolean published) {
        Path previous = config.cacheDir().resolve(FILE);
        Path pending = null;
        try {
            var hashes = new LinkedHashMap<String, String>();
            groups.forEach((key, digest) -> hashes.put(key, HexFormat.of().formatHex(digest.digest())));
            if (capture) {
                if (config.forceRebuild()) log("CAPTURE reason=forceRebuild");
                else if (normalsChanged) log("CAPTURE reason=GraphicsLib normal index changed");
                else if (published) log("CAPTURE reason=changed LunaSettings used at startup");
                else if (quarantined(fingerprint)) log("CAPTURE reason=matching snapshot quarantined");
                else log("CAPTURE reason=no published snapshot for this profile");
            }
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(previous)))) {
                if (in.readInt() != MAGIC) throw new IOException("Unknown diagnostics format");
                String last = in.readUTF();
                if (!last.matches("[a-f0-9]{64}")) throw new IOException("Invalid previous profile");
                if (last.equals(fingerprint)) {
                    if (capture && !published) log("Same profile as last successful startup, missing ready marker");
                    if (!capture) return null;
                } else if (capture) {
                    log("Cache comparison previousProfile=" + last);
                    compare(in, hashes);
                }
            } catch (NoSuchFileException e) {
                if (capture) log("No previous profile metadata available for comparison");
            } catch (IOException | RuntimeException e) {
                log("Cache comparison skipped " + e);
            }
            pending = Files.createTempFile(config.cacheDir(), ".afap-inputs-", ".tmp");
            pending.toFile().deleteOnExit(); // The player can close the game before capture starts.
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(pending)))) {
                out.writeInt(MAGIC);
                out.writeUTF(fingerprint);
                for (var entry : hashes.entrySet()) {
                    out.writeUTF(entry.getKey());
                    out.writeUTF(entry.getValue());
                }
                out.writeUTF("");
                for (byte[] bytes : scans) {
                    if (bytes.length > MAX_ROOT_BYTES) throw new IOException("Profile root too large");
                    out.writeInt(bytes.length);
                    out.write(bytes);
                }
                out.writeInt(0);
            }
            return pending;
        } catch (IOException | RuntimeException e) {
            log("Cache diagnostics skipped " + e);
            if (pending != null) {
                try { Files.deleteIfExists(pending); }
                catch (IOException | RuntimeException ignored) { /* Best effort only. */ }
            }
            return null;
        } finally {
            scans.clear();
        }
    }

    private boolean quarantined(String fingerprint) throws IOException {
        Path dir = config.cacheDir().resolve("quarantine");
        if (!Files.isDirectory(dir)) return false;
        try (var entries = Files.newDirectoryStream(dir, fingerprint + "-*")) {
            return entries.iterator().hasNext();
        }
    }

    private void compare(DataInputStream in, Map<String, String> hashes) throws IOException {
        var changed = new LinkedHashSet<>(hashes.keySet());
        for (String key; !(key = in.readUTF()).isEmpty();) {
            if (in.readUTF().equals(hashes.get(key))) changed.remove(key);
            else changed.add(key);
            if (changed.size() > 32) throw new IOException("Invalid profile groups");
        }
        var roots = new LinkedHashMap<String, byte[]>();
        for (byte[] bytes : scans) roots.put(root(bytes), bytes);
        var diff = new Diff(config.verboseLog() ? 50 : 10);
        for (int size; (size = in.readInt()) != 0;) {
            if (size < 0 || size > MAX_ROOT_BYTES) throw new IOException("Invalid profile root size");
            byte[] old = in.readNBytes(size);
            if (old.length != size) throw new EOFException();
            String root = root(old);
            byte[] current = roots.remove(root);
            if (current == null) diff.add("Removed directory " + relative(root));
            else if (!Arrays.equals(old, current)) diff.files(root, old, current);
        }
        for (String root : roots.keySet()) diff.add("Added directory " + relative(root));
        if (!changed.isEmpty()) log("Changed profile inputs: " + String.join(", ", changed));
        diff.report();
        if (changed.isEmpty() && diff.count == 0) log("Profile changed without a recorded input difference");
    }

    private static String root(byte[] bytes) throws IOException {
        return new DataInputStream(new ByteArrayInputStream(bytes)).readUTF();
    }

    private String relative(String path) {
        String prefix = config.gameDir() + File.separator;
        return path.startsWith(prefix) ? path.substring(prefix.length()) : path;
    }

    private record Stamp(long size, long modified) {}

    private final class Diff {
        private final int limit;
        private final List<String> details = new ArrayList<>();
        private int count;

        Diff(int limit) { this.limit = limit; }

        void add(String message) {
            if (count++ < limit) details.add(message.replace('\n', '?').replace('\r', '?'));
        }

        // ProfileStore.metadata writes absolute directory headers and relative file names
        // followed by size and mtime. Only index one changed root at a time.
        void files(String root, byte[] previous, byte[] current) throws IOException {
            int before = count;
            var entries = new LinkedHashMap<String, Stamp>();
            read(root, previous, entries, false);
            read(root, current, entries, true);
            for (String name : entries.keySet()) add("Removed " + name);
            if (before == count) add("Directory listing order changed in " + relative(root));
        }

        void read(String root, byte[] bytes, Map<String, Stamp> entries, boolean compare) throws IOException {
            var in = new DataInputStream(new ByteArrayInputStream(bytes));
            String prefix = root + File.separator;
            String dir = relative(in.readUTF()) + File.separator;
            while (in.available() > 0) {
                String name = in.readUTF();
                boolean directory = name.startsWith(prefix);
                if (directory) dir = relative(name) + File.separator;
                String path = directory ? dir : dir + name;
                Stamp stamp = directory ? new Stamp(0, 0) : new Stamp(in.readLong(), in.readLong());
                if (!compare) entries.put(path, stamp);
                else {
                    Stamp old = entries.remove(path);
                    if (old == null) add("Added " + path);
                    else if (!old.equals(stamp)) {
                        add("Modified " + path + " size=" + old.size + "->" + stamp.size
                                + " mtimeNs=" + old.modified + "->" + stamp.modified);
                    }
                }
            }
        }

        void report() {
            for (String line : details) log(line);
            if (count > limit) log("Additional changes omitted=" + (count - limit));
        }
    }
}
