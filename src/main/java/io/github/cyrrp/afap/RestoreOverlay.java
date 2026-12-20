package io.github.cyrrp.afap;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Only this daemon draws. The game's window thread services its own input queue. */
final class RestoreOverlay implements Runnable {
    static final int AUDIO = 0, GPU = 1, CLASSES = 2, HEAP = 3, MENU = 4;
    private static final String[] NAMES = {"AUDIO", "GPU", "CLASSES", "HEAP", "MENU"};
    private static final long FRAME = 1_000_000_000L / 60;
    private static final long TIMEOUT = 60_000_000_000L;
    private final Thread worker = Thread.ofPlatform().daemon().name("AFAP overlay").unstarted(this);
    private volatile long stopped;
    volatile long started, restored;
    volatile int phase, audio, audioTotal, classes, classTotal, heapTotal;
    volatile Map<Integer, Integer> textures = Map.of();
    ExecutorService windowThread; // Published to the daemon by the volatile started write.
    final AtomicInteger heapWork = new AtomicInteger();

    void start() { worker.start(); }

    void stop() {
        stopped = System.nanoTime();
        LockSupport.unpark(worker);
    }

    private void shutdown() {
        stop();
        try { worker.join(250); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Override public void run() {
        try {
            var hook = new Thread(this::shutdown, "AFAP overlay shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try (var arena = Arena.ofConfined()) {
                var window = new OverlayWindow(arena);
                try { animate(window); }
                finally { window.destroy(); }
            } finally {
                try { Runtime.getRuntime().removeShutdownHook(hook); }
                catch (IllegalStateException ignored) { /* JVM is shutting down. */ }
            }
        } catch (Throwable failure) {
            AfapAgent.overlayError(failure);
        }
    }

    private void animate(OverlayWindow window) throws Throwable {
        var field = new StarField();
        long next = System.nanoTime(), deadline = next + TIMEOUT;
        long[] times = new long[3601];
        int frames = 0, previous = -1;
        long phaseStart = 0;
        while (stopped == 0) {
            long now = System.nanoTime();
            if (now - deadline >= 0) throw new IllegalStateException("timeout waiting for first title frame");
            if (started == 0) {
                LockSupport.parkNanos(2_000_000);
                next = System.nanoTime();
                continue;
            }
            if (window.update(windowThread) && stopped == 0) {
                int current = phase;
                if (previous != current) {
                    previous = current;
                    phaseStart = now;
                }
                double t = (now - started) * 1e-9;
                field.follow(window.mouseX, window.mouseY, window.width, window.height, t);
                field.draw(window.pixels, window.width, window.height, t);
                window.present(panel(current, t, (now - phaseStart) * 1e-9));
                long presented = System.nanoTime();
                if (frames == 0) next = presented;
                if (frames < times.length) times[frames++] = presented;
            }
            next += FRAME;
            long left = next - System.nanoTime();
            if (left < -FRAME) next = System.nanoTime();
            else if (left > 0) LockSupport.parkNanos(left);
        }
        window.hide();
        long hidden = System.nanoTime();
        if (frames > 1) {
            long span = times[frames - 1] - times[0];
            for (int i = frames - 1; i > 0; i--) times[i] -= times[i - 1];
            Arrays.sort(times, 1, frames);
            AfapAgent.log(String.format(Locale.ROOT,
                    "overlay frames=%d fps=%.2f firstMs=%.1f p95Ms=%.2f maxMs=%.2f hideMs=%.2f",
                    frames, (frames - 1) * 1e9 / span, (times[0] - started) / 1e6,
                    times[(int) Math.ceil(.95 * (frames - 1))] / 1e6, times[frames - 1] / 1e6,
                    (hidden - stopped) / 1e6));
        }
    }

    record Panel(String name, String elapsed, String detail, String percent, double fill, double offset, int color) {}

    // Stage weights approximate the critical path. Never extrapolate a resource count from time.
    Panel panel(int current, double seconds, double waiting) {
        double fill;
        String detail;
        switch (current) {
            case AUDIO -> {
                int n = audio;
                detail = n + " BUF";
                fill = .05 * n / Math.max(1, audioTotal);
            }
            case GPU -> {
                int n = textures.size();
                detail = n < 1000 ? n + " TEX" : decimal(n / 100) + "K TEX";
                fill = .05; // Texture records are terminated by a sentinel, with no upfront count.
            }
            case CLASSES -> {
                int n = classes;
                detail = n + " CLS";
                fill = .10 + .40 * n / Math.max(1, classTotal);
            }
            case HEAP -> {
                int work = heapWork.get();
                detail = decimal(Math.min(work, heapTotal) / 100_000) + "M OBJ";
                fill = .50 + .49 * work / (2.0 * Math.max(1, heapTotal));
            }
            case MENU -> {
                detail = "RESTORE " + decimal((int) ((restored - started + 50_000_000) / 100_000_000)) + "s";
                fill = .17;
            }
            default -> throw new IllegalArgumentException("phase " + current);
        }
        boolean menu = current == MENU;
        int tenths = (int) (seconds * 10 + .5);
        return new Panel(NAMES[current], (tenths < 100 ? "0" : "") + decimal(tenths) + "s", detail,
                menu ? "WAIT" : (int) (100 * fill) + "%", fill,
                menu ? .415 * (1 - Math.cos(waiting * 2.7)) : 0, menu ? 0xffd200 : 0x46deff);
    }

    private static String decimal(int tenths) { return tenths / 10 + "." + tenths % 10; }

    /** Projection from progress-flight, in half-viewport heights. */
    static final class StarField {
        private static final int[] SPECTRUM = {0x97c0e2, 0xbde0ff, 0xd7edff, 0xffe6c5, 0xf6c091};
        private final double[] field = new double[768 * 5];
        private double lookX, lookY, lastTime;

        StarField() {
            int seed = 41783;
            for (int i = 0; i < field.length; i++) {
                seed = seed * 1664525 + 1013904223;
                field[i] = Integer.toUnsignedLong(seed) * 0x1.0p-32;
            }
        }

        void follow(int x, int y, int width, int height, double t) {
            boolean inside = x >= 0 && x < width && y >= 0 && y < height;
            double targetX = inside ? 2.0 * x / width - 1 : 0;
            double targetY = inside ? 2.0 * y / height - 1 : 0;
            double blend = 1 - Math.exp(-9 * Math.clamp(t - lastTime, 0, .1));
            lastTime = t;
            lookX += (targetX - lookX) * blend;
            lookY += (targetY - lookY) * blend;
        }

        void draw(MemorySegment pixels, int width, int height, double t) {
            pixels.fill((byte) 0);
            double cx = .125 * lookX + .009 * Math.sin(t * .4);
            double cy = .084 * lookY + .006 * Math.sin(t * .66);
            double half = height * .5, aspect = (double) width / height;
            for (int i = 0; i < field.length; i += 5) {
                double x = field[i] - .5, y = field[i + 1] - .5, k = field[i + 2], s = field[i + 3];
                int rgb = SPECTRUM[(int) (field[i + 4] * 5)];
                double u, v, alpha;
                boolean near = i >= 512 * 5;
                if (!near) {
                    double f = 1 + t * (.002 + .003 * k);
                    u = x * (2 * aspect + .34) * f - cx * (1 + .06 * k);
                    v = y * 2.35 * f - cy * (1 + .06 * k);
                    alpha = .17 + .72 * s * s;
                } else {
                    double cycle = (k + t * (.128 + s * .101)) % 1;
                    double z = 1.03 - cycle * .92;
                    x = x * aspect * .81 - cx * .066;
                    y = y * .81 - cy * .066;
                    u = x / z - cx;
                    v = y / z - cy;
                    alpha = Math.min(1, cycle * 6) * Math.min(1, (1 - cycle) * 14) * (.43 + .49 * s);
                    double old = z + .009 + s * .005;
                    double dx = (u + cx - x / old) * half, dy = (v + cy - y / old) * half;
                    int length = (int) Math.max(Math.abs(dx), Math.abs(dy));
                    for (int j = 1; j < length; j++) {
                        double a = (double) j / length;
                        point(pixels, width, height, (u + aspect) * half - a * dx, (v + 1) * half - a * dy,
                                1, dim(rgb, alpha * .89 * (1 - a)));
                    }
                }
                point(pixels, width, height, (u + aspect) * half, (v + 1) * half,
                        Math.max(1, (int) Math.round(height / 820.0 * (near ? 1.35 : 1))), dim(rgb, alpha));
            }
        }

        private static int dim(int rgb, double alpha) {
            return (int) ((rgb >> 16) * alpha) << 16 | (int) ((rgb >> 8 & 255) * alpha) << 8
                    | (int) ((rgb & 255) * alpha);
        }

        private static void point(MemorySegment pixels, int w, int h, double x, double y, int size, int color) {
            if (x < 0 || y < 0 || x + size > w || y + size > h) return;
            for (int j = 0; j < size; j++)
                for (int i = 0; i < size; i++)
                    pixels.setAtIndex(JAVA_INT, ((int) y + j) * w + (int) x + i, color);
        }
    }
}
