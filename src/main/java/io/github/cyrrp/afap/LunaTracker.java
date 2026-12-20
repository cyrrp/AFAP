package io.github.cyrrp.afap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;

/** Track the map itself, including callers that bypass LunaSettings' typed getters. */
public final class LunaTracker {
    static final String LOADER = "lunalib.backend.ui.settings.LunaSettingsLoader";
    private static final String SUFFIX = ".json.data";
    private static final Set<String> reads = Collections.synchronizedSortedSet(new TreeSet<>());
    private static Class<?> owner;
    private static TrackingMap map;

    private LunaTracker() {}

    private static final class TrackingMap extends HashMap<String, Object> {
        @Serial private static final long serialVersionUID = 1L;
        private transient boolean active = true;

        TrackingMap(Map<String, ?> source) { super(source); }

        private void record(Object id) {
            if (active && id instanceof String key) reads.add(key);
        }

        @Override public synchronized Object get(Object key) { record(key); return super.get(key); }
        @Override public synchronized Object getOrDefault(Object key, Object fallback) {
            record(key);
            return super.getOrDefault(key, fallback);
        }
        @Override public synchronized boolean containsKey(Object key) { record(key); return super.containsKey(key); }
        @Override public synchronized Object put(String key, Object value) { return super.put(key, value); }
        @Override public synchronized Set<Entry<String, Object>> entrySet() { record("*"); return super.entrySet(); }
        @Override public synchronized Set<String> keySet() { record("*"); return super.keySet(); }
        @Override public synchronized Collection<Object> values() { record("*"); return super.values(); }
        @Override public synchronized void forEach(BiConsumer<? super String, ? super Object> action) {
            record("*");
            super.forEach(action);
        }
    }

    // Only installed around load(), never around loadSettings() or calls from gameplay.
    public static synchronized void loading() {
        if (map != null) synchronized (map) { map.active = false; }
    }

    @SuppressWarnings("unchecked")
    public static synchronized void loaded(Class<?> type) throws ReflectiveOperationException {
        if (!AfapAgent.isActive()) return;
        var settings = (Map<String, ?>) type.getMethod("getSettings").invoke(null);
        if (map != null && settings == map) {
            synchronized (map) { map.active = true; }
        } else {
            if (owner != null) {
                loading();
                reads.add("*");
            }
            owner = type;
            map = new TrackingMap(settings);
            owner.getMethod("setSettings", Map.class).invoke(null, map);
        }
    }

    static synchronized Set<String> stop() throws ReflectiveOperationException {
        if (map == null) return Set.of("*");
        loading();
        if (owner.getMethod("getSettings").invoke(null) == map)
            owner.getMethod("setSettings", Map.class).invoke(null, new HashMap<>(map));
        else reads.add("*");
        map = null;
        owner = null;
        var result = new TreeSet<>(reads);
        reads.clear();
        return result;
    }

    private static SortedMap<String, String> hashes(Path saves) throws IOException {
        var result = new TreeMap<String, String>();
        Path dir = saves.resolve("common/LunaSettings");
        if (Files.notExists(dir)) return result;
        try (var files = Files.newDirectoryStream(dir, "*" + SUFFIX)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - SUFFIX.length());
                result.put(id, HexFormat.of().formatHex(ProfileStore.sha256().digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    private static String lunaHash(Map<String, String> files) {
        var digest = ProfileStore.sha256();
        files.forEach((id, hash) -> {
            digest.update(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update(HexFormat.of().parseHex(hash));
        });
        return HexFormat.of().formatHex(digest.digest());
    }

    static byte[] snapshot(Path saves, Set<String> startupReadMods) throws IOException {
        var files = hashes(saves); // Includes defaults created by LunaLib during this boot.
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeUTF(lunaHash(files));
        out.writeInt(startupReadMods.size());
        for (String id : startupReadMods) out.writeUTF(id);
        for (var entry : files.entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeUTF(entry.getValue());
        }
        AfapAgent.log("LunaSettings startupReadMods=" + startupReadMods);
        return bytes.toByteArray();
    }

    // Empty Optional requires capture. An empty set is the common unchanged case.
    static Optional<Set<String>> changes(Path saves, byte[] snapshot) throws IOException {
        var files = hashes(saves);
        var in = new DataInputStream(new ByteArrayInputStream(snapshot));
        if (in.readUTF().equals(lunaHash(files))) return Optional.of(Set.of());
        var startup = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (int n = in.readInt(); n > 0; n--) startup.add(in.readUTF());
        var changed = new TreeSet<>(files.keySet());
        while (in.available() > 0) {
            String id = in.readUTF();
            if (in.readUTF().equals(files.get(id))) changed.remove(id);
            else changed.add(id);
        }
        if (startup.contains("*") || changed.stream().anyMatch(startup::contains)) {
            AfapAgent.log("rebuilding for LunaSettings mods=" + changed + " startupReadMods=" + startup);
            return Optional.empty();
        }
        return Optional.of(changed);
    }

    static void reload(LoaderRegistry registry, Set<String> changed) throws ReflectiveOperationException {
        if (changed.isEmpty()) return;
        long start = System.nanoTime();
        Class<?> loader = registry.restoredClass(LOADER);
        Class<?> api = Class.forName("lunalib.lunaSettings.LunaSettings", true, loader.getClassLoader());
        var settings = (Map<?, ?>) loader.getMethod("getSettings").invoke(null);
        changed.forEach(settings::remove); // LunaLib skips deleted and empty files.
        loader.getMethod("loadSettings", String.class, boolean.class)
                .invoke(loader.getField("INSTANCE").get(null), "", false);
        var report = api.getMethod("reportSettingsChanged", String.class);
        for (String id : changed) report.invoke(null, id);
        AfapAgent.log("hot-reloaded LunaSettings mods=" + changed + " ms=" + (System.nanoTime() - start) / 1e6);
    }
}
