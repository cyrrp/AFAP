package io.github.cyrrp.afap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public record AfapConfig(Path modDir, Path gameDir, Path cacheDir, int compressionLevel,
                         boolean enabled, boolean forceRebuild, boolean verboseLog, boolean overlay) {
    public AfapConfig(Path modDir, Path gameDir, Path cacheDir, int compressionLevel,
                      boolean enabled, boolean forceRebuild, boolean verboseLog) {
        this(modDir, gameDir, cacheDir, compressionLevel, enabled, forceRebuild, verboseLog, true);
    }

    public AfapConfig {
        if (compressionLevel < 1 || compressionLevel > 22)
            throw new IllegalArgumentException("Expected compressionLevel in 1..22");
    }

    public static AfapConfig load(Path modDir) throws IOException {
        modDir = modDir.toAbsolutePath().normalize();
        var properties = new Properties();
        Path file = modDir.resolve("afap.properties");
        if (Files.exists(file)) {
            try (var reader = Files.newBufferedReader(file)) {
                properties.load(reader);
            }
        }
        String game = option(properties, "gameDir", "");
        Path root = game.isBlank() ? modDir.getParent().getParent() : Path.of(game).toAbsolutePath().normalize();
        String cache = option(properties, "cacheDir", "");
        Path directory = cache.isBlank() ? modDir.resolve("cache") : modDir.resolve(cache).normalize();
        return new AfapConfig(modDir, root, directory, Integer.parseInt(option(properties, "compressionLevel", "1")),
                flag(properties, "enabled", true), flag(properties, "forceRebuild", false),
                flag(properties, "verboseLog", false), Boolean.parseBoolean(option(properties, "overlay", "true")));
    }

    private static String option(Properties p, String key, String fallback) {
        return System.getProperty("afap." + key, p.getProperty(key, fallback)).strip();
    }

    private static boolean flag(Properties p, String key, boolean fallback) {
        return switch (option(p, key, Boolean.toString(fallback)).toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Expected true or false for " + key);
        };
    }
}
