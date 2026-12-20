package io.github.cyrrp.afap;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;

import static java.lang.foreign.ValueLayout.*;

/** Win64 only. Handles are pointer-sized longs, buffers use ADDRESS. No native callbacks. */
@SuppressWarnings("restricted")
final class OverlayWindow {
    private static final int WS_POPUP = 0x80000000, WS_EX_TOOLWINDOW = 0x80, WS_EX_NOACTIVATE = 0x08000000,
            WS_EX_TRANSPARENT = 0x20, WS_EX_LAYERED = 0x80000;
    private static final int SWP_NOACTIVATE = 0x10, SWP_NOOWNERZORDER = 0x200, SWP_SHOWWINDOW = 0x40;
    private static final int SRCCOPY = 0x00cc0020;
    private static final ValueLayout I = JAVA_INT, H = JAVA_LONG, P = ADDRESS;

    private final Arena arena;
    private final MemorySegment rect, pid, msg, info, bits, text, gameClass, windowClass;
    private final long module;
    private final MethodHandle unregister;
    private final MethodHandle find, process, visible, iconic, foreground, client, screen, cursor, create, layer,
            position, show, destroy, getDC, releaseDC, peek, dispatch, compatible, dib, select, delete,
            deleteDC, blit, flush, createFont, background, color, textOut;
    private long owner, hwnd, dc, bitmap, normal, small, bold;
    private int left, top;
    private boolean shown;
    private GameMessages messages;
    int mouseX, mouseY;
    int width, height;
    MemorySegment pixels;

    OverlayWindow(Arena arena) throws Throwable {
        if (ADDRESS.byteSize() != 8) throw new UnsupportedOperationException("Requires Win64");
        this.arena = arena;
        rect = arena.allocate(16, 4);
        pid = arena.allocate(JAVA_INT);
        msg = arena.allocate(48, 8);
        info = arena.allocate(40, 4);
        bits = arena.allocate(ADDRESS);
        text = arena.allocate(64);
        gameClass = arena.allocateFrom("LWJGL", StandardCharsets.UTF_16LE);
        windowClass = arena.allocateFrom("RestoreFlight", StandardCharsets.UTF_16LE);
        var u = SymbolLookup.libraryLookup("user32.dll", arena);
        var g = SymbolLookup.libraryLookup("gdi32.dll", arena);
        find = bind(u, "FindWindowExW", H, H,H,P,H);
        process = bind(u, "GetWindowThreadProcessId", I, H,P);
        visible = bind(u, "IsWindowVisible", I, H);
        iconic = bind(u, "IsIconic", I, H);
        foreground = bind(u, "GetForegroundWindow", H);
        client = bind(u, "GetClientRect", I, H,P);
        screen = bind(u, "ClientToScreen", I, H,P);
        cursor = bind(u, "GetCursorPos", I, P);
        create = bind(u, "CreateWindowExW", H, I,P,H,I,I,I,I,I,H,H,H,H);
        layer = bind(u, "SetLayeredWindowAttributes", I, H,I,JAVA_BYTE,I);
        position = bind(u, "SetWindowPos", I, H,H,I,I,I,I,I);
        show = bind(u, "ShowWindow", I, H,I);
        destroy = bind(u, "DestroyWindow", I, H);
        getDC = bind(u, "GetDC", H, H);
        releaseDC = bind(u, "ReleaseDC", I, H,H);
        peek = bind(u, "PeekMessageW", I, P,H,I,I,I);
        dispatch = bind(u, "DispatchMessageW", H, P);
        compatible = bind(g, "CreateCompatibleDC", H, H);
        dib = bind(g, "CreateDIBSection", H, H,P,I,P,H,I);
        select = bind(g, "SelectObject", H, H,H);
        delete = bind(g, "DeleteObject", I, H);
        deleteDC = bind(g, "DeleteDC", I, H);
        blit = bind(g, "BitBlt", I, H,I,I,I,I,H,I,I,I);
        flush = bind(g, "GdiFlush", I);
        createFont = bind(g, "CreateFontA", H, I,I,I,I,I,I,I,I,I,I,I,I,I,P);
        background = bind(g, "SetBkMode", I, H,I);
        color = bind(g, "SetTextColor", I, H,I);
        textOut = bind(g, "TextOutA", I, H,I,I,P,I);

        // A stock STATIC control sends WM_CTLCOLORSTATIC synchronously to its owner
        // while painting. The game won't pump that message until loading completes.
        var k = SymbolLookup.libraryLookup("kernel32.dll", arena);
        module = check((long) bind(k, "GetModuleHandleW", H, H).invokeExact(0L), "GetModuleHandleW");
        unregister = bind(u, "UnregisterClassW", I, P,H);
        var wc = arena.allocate(80, 8); // WNDCLASSEXW on Win64
        wc.set(JAVA_INT, 0, 80);
        wc.set(ADDRESS, 8, u.findOrThrow("DefWindowProcW"));
        wc.set(JAVA_LONG, 24, module);
        wc.set(ADDRESS, 64, windowClass);
        check((short) bind(u, "RegisterClassExW", JAVA_SHORT, P).invokeExact(wc), "RegisterClassExW");
    }

    private static MethodHandle bind(SymbolLookup lib, String name, ValueLayout result, MemoryLayout... args) {
        return Linker.nativeLinker().downcallHandle(lib.findOrThrow(name), FunctionDescriptor.of(result, args));
    }

    private static long check(long value, String operation) {
        if (value == 0) throw new IllegalStateException(operation + " failed");
        return value;
    }

    private boolean belongsToGame(long window) throws Throwable {
        return (int) process.invokeExact(window, pid) != 0 && pid.get(JAVA_INT, 0) == (int) ProcessHandle.current().pid();
    }

    boolean update(ExecutorService windowThread) throws Throwable {
        for (int i = 0; i < 64 && (int) peek.invokeExact(msg, 0L, 0, 0, 1) != 0; i++)
            dispatch.invoke(msg);
        if (owner == 0) {
            long candidate = 0;
            for (int i = 0; i < 256; i++) {
                candidate = (long) find.invokeExact(0L, candidate, gameClass, 0L);
                if (candidate == 0) break;
                if (belongsToGame(candidate) && (int) visible.invokeExact(candidate) != 0) {
                    owner = candidate;
                    break;
                }
            }
            if (owner == 0) return false;
        }
        if (!belongsToGame(owner)) throw new IllegalStateException("game window closed");
        if (windowThread != null) {
            if (messages == null) messages = new GameMessages(owner);
            messages.request(windowThread);
        }
        if ((int) visible.invokeExact(owner) == 0 || (int) iconic.invokeExact(owner) != 0
                || (long) foreground.invokeExact() != owner) {
            hide();
            return false;
        }
        check((int) client.invokeExact(owner, rect), "GetClientRect");
        int w = rect.get(JAVA_INT, 8), h = rect.get(JAVA_INT, 12);
        if (w < 242 || h < 64) {
            hide();
            return false;
        }
        check((int) screen.invokeExact(owner, rect), "ClientToScreen");
        int x = rect.get(JAVA_INT, 0), y = rect.get(JAVA_INT, 4);
        if ((int) cursor.invokeExact(rect) != 0) {
            mouseX = rect.get(JAVA_INT, 0) - x;
            mouseY = rect.get(JAVA_INT, 4) - y;
        } else {
            mouseX = mouseY = -1; // Cursor unavailable, e.g. on a secure desktop.
        }
        if (hwnd == 0) {
            // An opaque layered window makes WS_EX_TRANSPARENT pass mouse hits across threads.
            int style = WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE | WS_EX_TRANSPARENT | WS_EX_LAYERED;
            hwnd = check((long) create.invokeExact(style, windowClass, 0L, WS_POPUP,
                    x, y, w, h, owner, 0L, module, 0L), "CreateWindowExW");
            check((int) layer.invokeExact(hwnd, 0, (byte) 255, 2), "SetLayeredWindowAttributes");
            normal = font("Consolas", 13, 400);
            small = font("Consolas", 11, 400);
            bold = font("Bahnschrift", 12, 600);
        }
        boolean resize = width != w || height != h;
        if (resize) resize(w, h);
        if (!shown || resize || x != left || y != top) {
            check((int) position.invokeExact(hwnd, 0L, x, y, w, h,
                    SWP_NOACTIVATE | SWP_NOOWNERZORDER | SWP_SHOWWINDOW), "SetWindowPos");
            left = x;
            top = y;
            shown = true;
        }
        return true;
    }

    void hide() throws Throwable {
        if (shown) show.invoke(hwnd, 0);
        shown = false;
    }

    private long font(String face, int size, int weight) throws Throwable {
        return check((long) createFont.invokeExact(-size, 0, 0, 0, weight, 0, 0, 0, 1, 0, 0, 4, 0,
                arena.allocateFrom(face)), "CreateFontA");
    }

    private void resize(int w, int h) throws Throwable {
        freeSurface();
        long bytes = Math.multiplyExact(Math.multiplyExact(w, h), 4);
        dc = check((long) compatible.invokeExact(0L), "CreateCompatibleDC");
        info.set(JAVA_INT, 0, 40);
        info.set(JAVA_INT, 4, w);
        info.set(JAVA_INT, 8, -h); // Top-down BI_RGB
        info.set(JAVA_SHORT, 12, (short) 1);
        info.set(JAVA_SHORT, 14, (short) 32);
        bitmap = check((long) dib.invokeExact(dc, info, 0, bits, 0L, 0), "CreateDIBSection");
        check((long) select.invokeExact(dc, bitmap), "SelectObject(bitmap)");
        check((int) background.invokeExact(dc, 1), "SetBkMode");
        pixels = bits.get(ADDRESS, 0).reinterpret(bytes);
        width = w;
        height = h;
    }

    void present(RestoreOverlay.Panel panel) throws Throwable {
        int x = width - 242, y = height - 64;
        for (int row = 0; row < 44; row++) {
            int cut = Math.max(0, 9 - row);
            long start = (long) (y + row) * width + x;
            for (int i = cut; i < 220; i++) {
                boolean edge = i == cut || i == 219 || row == 0 || row == 43;
                int rgb = i == cut && row <= 9 ? panel.color() : edge ? 0x4284ab : 0x0a1622;
                pixels.setAtIndex(JAVA_INT, start + i, rgb);
            }
        }
        int begin = (int) Math.round(197 * panel.offset()), end = begin + (int) Math.round(197 * panel.fill());
        for (int row = 0; row < 2; row++)
            for (int i = 0; i < 197; i++)
                pixel(x + 12 + i, y + 36 + row, i >= begin && i < end ? panel.color() : 0x173448);
        for (int row = 0; row < 5; row++)
            for (int i = 0; i < 5; i++) pixel(x + 12 + i, y + 10 + row, panel.color());

        label(x + 24, y + 5, bold, 0xcbf5ff, panel.name());
        label(x + 173, y + 5, normal, 0x9be4ff, panel.elapsed());
        label(x + 12, y + 20, small, 0x89abba, panel.detail());
        label(x + 209 - panel.percent().length() * 6, y + 20, small, panel.color(), panel.percent());
        long target = check((long) getDC.invokeExact(hwnd), "GetDC");
        try {
            check((int) blit.invokeExact(target, 0, 0, width, height, dc, 0, 0, SRCCOPY), "BitBlt");
            check((int) flush.invokeExact(), "GdiFlush");
        } finally {
            check((int) releaseDC.invokeExact(hwnd, target), "ReleaseDC");
        }
    }

    private void pixel(int x, int y, int rgb) {
        pixels.setAtIndex(JAVA_INT, (long) y * width + x, rgb);
    }

    private void label(int x, int y, long font, int rgb, String value) throws Throwable {
        check((long) select.invokeExact(dc, font), "SelectObject(font)");
        int bgr = Integer.reverseBytes(rgb) >>> 8;
        if ((int) color.invokeExact(dc, bgr) == -1) throw new IllegalStateException("SetTextColor failed");
        text.setString(0, value);
        check((int) textOut.invokeExact(dc, x, y, text, value.length()), "TextOutA");
    }

    private static void release(MethodHandle function, long handle, String name) {
        if (handle == 0) return;
        try { check((int) function.invokeExact(handle), name); }
        catch (Throwable failure) { AfapAgent.overlayError(failure); }
    }

    private void freeSurface() {
        release(deleteDC, dc, "DeleteDC"); // Deselects the bitmap and font.
        release(delete, bitmap, "DeleteObject(bitmap)");
        bitmap = dc = 0;
        pixels = null;
    }

    void destroy() {
        if (messages != null) messages.closed = true;
        release(destroy, hwnd, "DestroyWindow");
        freeSurface();
        release(delete, bold, "DeleteObject(bold)");
        release(delete, normal, "DeleteObject(normal)");
        release(delete, small, "DeleteObject(small)");
        try { check((int) unregister.invokeExact(windowClass, module), "UnregisterClassW"); }
        catch (Throwable failure) { AfapAgent.overlayError(failure); }
    }

    // The LWJGL HWND belongs to FR-Render. During restore its executor normally
    // sleeps for seconds, so even a title-bar click can trigger Windows ghosting.
    // Never wait for the owner, queue a backlog, or share the overlay's confined arena.
    private static final class GameMessages implements Runnable {
        private static final int WM_QUIT = 0x12, PM_REMOVE = 1;
        private final long owner;
        private final MemorySegment msg;
        private final MethodHandle thread, current, peek, translate, dispatch, quit;
        private volatile boolean pending, closed;

        GameMessages(long owner) {
            this.owner = owner;
            // A final task may still be returning from a native drag loop after teardown.
            var shared = Arena.ofAuto();
            msg = shared.allocate(48, 8);
            var user = SymbolLookup.libraryLookup("user32.dll", shared);
            var kernel = SymbolLookup.libraryLookup("kernel32.dll", shared);
            thread = bind(user, "GetWindowThreadProcessId", I, H,H);
            current = bind(kernel, "GetCurrentThreadId", I);
            peek = bind(user, "PeekMessageW", I, P,H,I,I,I);
            translate = bind(user, "TranslateMessage", I, P);
            dispatch = bind(user, "DispatchMessageW", H, P);
            quit = Linker.nativeLinker().downcallHandle(user.findOrThrow("PostQuitMessage"),
                    FunctionDescriptor.ofVoid(I));
        }

        void request(ExecutorService executor) {
            if (closed || pending) return;
            pending = true;
            executor.execute(this);
        }

        @Override public void run() {
            try {
                if (closed) return;
                if ((int) thread.invokeExact(owner, 0L) != (int) current.invokeExact())
                    throw new IllegalStateException("wrong game window thread");
                for (int i = 0; i < 64 && !closed; i++) {
                    if ((int) peek.invokeExact(msg, owner, 0, 0, PM_REMOVE) == 0) break;
                    if (msg.get(JAVA_INT, 8) == WM_QUIT) {
                        closed = true;
                        quit.invokeExact((int) msg.get(JAVA_LONG, 16));
                        break;
                    }
                    translate.invoke(msg);
                    dispatch.invoke(msg);
                }
            } catch (Throwable failure) {
                closed = true;
                AfapAgent.overlayError(failure);
            } finally {
                pending = false;
            }
        }
    }
}
