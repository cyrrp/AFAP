package io.github.cyrrp.afap;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Called under AfapAgent's log lock. Rotate between messages, never inside a stack trace. */
final class RollingLog implements AutoCloseable {
    private final Path file;
    private final long limit;
    private PrintStream stream;

    RollingLog(Path dir, long limit) {
        this.file = dir.resolve("afap.log");
        this.limit = limit;
        var out = output();
        if (out != null) {
            out.println();
            out.println("[AFAP] === Startup " + Instant.now() + " Java " + Runtime.version() + " ===");
        }
    }

    private PrintStream output() {
        try {
            if (Files.exists(file) && Files.size(file) >= limit) {
                close();
                for (int i = 3; i >= 1; i--) {
                    Path from = i == 1 ? file : file.resolveSibling("afap.log." + (i - 1));
                    if (Files.exists(from)) Files.move(from, file.resolveSibling("afap.log." + i), REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            System.err.println("[AFAP] Log rotation skipped " + e);
        }
        if (stream == null) {
            try {
                stream = new PrintStream(Files.newOutputStream(file, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
            } catch (IOException ignored) { /* stderr remains available. */ }
        }
        return stream;
    }

    void println(String line) {
        var out = output();
        if (out != null) out.println(line);
    }

    void trace(Throwable failure) {
        var out = output();
        if (out != null) failure.printStackTrace(out);
    }

    @Override public void close() {
        if (stream != null) stream.close();
        stream = null;
    }
}
