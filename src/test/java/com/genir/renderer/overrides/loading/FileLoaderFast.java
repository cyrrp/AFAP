package com.genir.renderer.overrides.loading;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;

/** Exercise the real AFAP transformer. FR throws in the plural lookup on an index miss. */
public final class FileLoaderFast {
    public InputStream loadInputStream(String path, String filter, boolean withoutMods) {
        return loadInputStreams(path).getFirst();
    }

    public List<InputStream> loadInputStreams(String path) {
        if (path.equals("cache/indexed_normal.png")) return List.of(new ByteArrayInputStream(new byte[]{1}));
        throw new RuntimeException("Resource [" + path + "] not found in game and mod resources.");
    }
}
