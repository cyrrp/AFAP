package io.github.cyrrp.afap;

import java.io.*;
import java.lang.reflect.Field;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntSupplier;

import static io.github.cyrrp.afap.ProfileStore.Kind.TEXTURE;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.opengl.GL43.*;
import org.lwjgl.opengl.GLContext;

/** Native resources belong to the FR render thread, including all readbacks. */
public final class GpuSnapshot {
    private static final Map<Integer, Integer> textures = new ConcurrentHashMap<>();
    private static final Map<Integer, Texture> pending = new ConcurrentHashMap<>();
    private static final Set<Integer> buffers = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> arrays = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> frames = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> renders = ConcurrentHashMap.newKeySet();
    private static ByteArrayOutputStream commands = new ByteArrayOutputStream();
    private static volatile boolean recording;
    private static volatile IOException failure;
    private static ProfileStore store;
    private static ByteBuffer scratch;
    // FR may reserve a GL name with no pixels until the first bind. Keep its callbacks
    // in the heap graph, without capturing the context, worker pool or render thread.
    private record FrTextures(Object[] states, Map<Integer, ?> callbacks, int managed, int loaded,
                              int[] targets, Map<Integer, ?> parameters) {}
    private static FrTextures frTextures;

    private GpuSnapshot() {}

    static void start(ProfileStore target) {
        store = target;
        recording = true;
    }

    static synchronized void stopCapture() {
        recording = false;
        frTextures = null;
        store = null;
        textures.clear();
        buffers.clear();
        arrays.clear();
        frames.clear();
        renders.clear();
        commands = null;
    }

    public static void track(int kind, int id) {
        if (!recording || id == 0) return;
        switch (kind) {
            case GL_ARRAY_BUFFER -> buffers.add(id);
            case GL_VERTEX_ARRAY -> arrays.add(id);
            case GL_FRAMEBUFFER -> frames.add(id);
            case GL_RENDERBUFFER -> renders.add(id);
            default -> textures.put(id, kind);
        }
    }

    public static void delete(int id) {
        if (recording) textures.remove(id);
        else pending.remove(id);
    }

    public static void delete(IntBuffer ids) {
        for (int i = ids.position(); i < ids.limit(); i++) delete(ids.get(i));
    }

    private static Field member(Object owner, String name) throws NoSuchFieldException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        return member(owner, name).get(owner);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, Object> textureMap(Object owner, String name) throws ReflectiveOperationException {
        return (Map<Integer, Object>) field(owner, name);
    }

    static Field textureRoot() throws NoSuchFieldException {
        return GpuSnapshot.class.getDeclaredField("frTextures");
    }

    private static Object optionalField(Object context, String name) throws ReflectiveOperationException {
        try { return field(context, name); }
        catch (NoSuchFieldException absent) { return null; }
    }

    static void captureFrTextures(Object context) throws ReflectiveOperationException {
        frTextures = null;
        Object manager = optionalField(context, "textureManager");
        if (manager == null) return;
        Object tracker = optionalField(context, "textureTracker");
        frTextures = new FrTextures(((Object[]) field(manager, "texturesState")).clone(),
                new HashMap<>(textureMap(manager, "loadersCache")),
                (int) field(manager, "managedNumber"), (int) field(manager, "loadedNumber"),
                tracker == null ? null : ((int[]) field(tracker, "textureTargets")).clone(),
                tracker == null ? null : new HashMap<>(textureMap(tracker, "parameterCache")));
        AfapAgent.log("FR captured lazyTextures=" + frTextures.callbacks.size());
    }

    static void restoreFrTextures() throws ReflectiveOperationException {
        if (frTextures != null) restoreFrTextures(currentContext());
    }

    static void restoreFrTextures(Object context) throws ReflectiveOperationException {
        var saved = frTextures;
        frTextures = null;
        if (saved == null) return;
        Object manager = optionalField(context, "textureManager");
        if (manager == null) return;
        var callbacks = textureMap(manager, "loadersCache");
        callbacks.clear();
        callbacks.putAll(saved.callbacks);
        member(manager, "texturesState").set(manager, saved.states);
        member(manager, "managedNumber").setInt(manager, saved.managed);
        member(manager, "loadedNumber").setInt(manager, saved.loaded);
        filter(context, "texGenerator", callbacks.keySet());
        Object tracker = optionalField(context, "textureTracker");
        int count = 0;
        if (tracker != null) {
            var parameters = textureMap(tracker, "parameterCache");
            if (saved.targets != null) {
                parameters.clear();
                parameters.putAll(saved.parameters);
                member(tracker, "textureTargets").set(tracker, saved.targets);
            }
            filter(context, "texGenerator", parameters.keySet());
            count = parameters.size();
        }
        AfapAgent.log("FR restored lazyTextures=" + callbacks.size() + " parameters=" + count);
    }

    private static void filter(Object context, String name, Set<Integer> reserved) throws ReflectiveOperationException {
        Object generator = field(context, name);
        synchronized (generator) {
            ((Collection<?>) field(generator, "cache")).removeIf(reserved::contains);
        }
    }

    private static Object currentContext() throws ReflectiveOperationException {
        Class<?> manager = Class.forName("com.genir.renderer.bridge.context.ContextManager");
        return manager.getMethod("getThreadContext").invoke(null);
    }

    static ExecutorService windowThread() throws ReflectiveOperationException {
        return (ExecutorService) field(field(currentContext(), "exec"), "execActual");
    }

    private static Object render(Callable<Void> operation) throws Exception {
        Object context = currentContext();
        Object executor = field(context, "exec");
        var flush = (Future<?>) executor.getClass().getMethod("swapFramesAndSync").invoke(executor);
        if (flush != null) flush.get();
        ((ExecutorService) field(executor, "execActual")).submit(() -> {
            int one = glGetInteger(GL_TEXTURE_BINDING_1D);
            int texture = glGetInteger(GL_TEXTURE_BINDING_2D), tbo = glGetInteger(GL_TEXTURE_BINDING_BUFFER);
            int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING), vbo = glGetInteger(GL_ARRAY_BUFFER_BINDING);
            int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING), draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int rbo = glGetInteger(GL_RENDERBUFFER_BINDING);
            try {
                drainErrors();
                operation.call();
            } finally {
                glBindTexture(GL_TEXTURE_1D, one);
                glBindTexture(GL_TEXTURE_2D, texture);
                glBindTexture(GL_TEXTURE_BUFFER, tbo);
                glBindVertexArray(vao);
                glBindBuffer(GL_ARRAY_BUFFER, vbo);
                glBindRenderbuffer(GL_RENDERBUFFER, rbo);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                scratch = null;
            }
            check("state reset");
            return null;
        }).get();
        return context;
    }

    static void capture() throws Exception {
        var data = new ByteArrayOutputStream();
        var out = new DataOutputStream(data);
        Object context = render(() -> {
            recording = false;
            if (failure != null) throw failure;
            if (textures.isEmpty()) throw new IOException("Missing texture hooks");
            commands.writeTo(out);
            out.writeUTF("");
            out.writeInt(glGetInteger(GL_CURRENT_PROGRAM));
            saveBuffers(out);
            saveTextures(out);
            saveFrames(out);
            return null;
        });
        captureFrTextures(context);
        store.writeBlob("gpu", data.toByteArray());
        report();
    }

    static void restore(ProfileStore source, byte[] data) throws Exception {
        var progress = AfapAgent.overlay;
        if (progress != null) progress.textures = textures;
        store = source;
        var in = new DataInputStream(new ByteArrayInputStream(data));
        Object context = render(() -> {
            replay(in);
            loadBuffers(in);
            loadTextures(in);
            loadFrames(in);
            if (in.available() != 0) throw new IOException("Trailing GPU data");
            return null;
        });
        filter(context, "texGenerator", textures.keySet());
        filter(context, "bufferGenerator", buffers);
        filter(context, "arrayGenerator", arrays);
        report();
    }

    private static void report() {
        AfapAgent.log("GPU textures=" + textures.size() + " pending=" + pending.size() + " VBO=" + buffers.size()
                + " VAO=" + arrays.size() + " TBO=" + Collections.frequency(textures.values(), GL_TEXTURE_BUFFER)
                + " RBO=" + renders.size() + " FBO=" + frames.size());
    }

    private static void drainErrors() throws IOException {
        int error = GL_NO_ERROR;
        for (int n = 0; n < 32 && (error = glGetError()) != GL_NO_ERROR; n++) {}
        if (error != GL_NO_ERROR) throw new IOException("Stuck GL error 0x" + Integer.toHexString(error));
    }

    private static void check(String step) throws IOException {
        int error = glGetError();
        if (error != GL_NO_ERROR) throw new IOException("GL error 0x" + Integer.toHexString(error) + " at " + step);
    }

    // Only the capture JVM records the RC10 shader calls. Replay has a fixed instruction set.
    public static synchronized void record(int result, String method, Object[] args) {
        if (!recording) return;
        try {
            var out = new DataOutputStream(commands);
            out.writeUTF(method);
            for (Object arg : args) {
                switch (arg) {
                    case Integer i -> out.writeInt(i);
                    case Float f -> out.writeFloat(f);
                    case CharSequence s -> writeText(out, method, s.toString());
                    case CharSequence[] parts -> writeText(out, method, String.join("", parts));
                    case ByteBuffer b -> {
                        byte[] bytes = new byte[b.remaining()];
                        b.duplicate().get(bytes);
                        writeText(out, method, new String(bytes, StandardCharsets.UTF_8).replace("\0", ""));
                    }
                    default -> throw new IOException("Unsupported " + method + " argument " + arg.getClass());
                }
            }
            if (method.startsWith("glCreate") || method.startsWith("glGet")) out.writeInt(result);
        } catch (IOException e) {
            failure = e;
        }
    }

    private static void writeText(DataOutputStream out, String method, String text) throws IOException {
        if (!method.equals("glShaderSource")) {
            out.writeUTF(text);
            return;
        }
        byte[] source = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(source.length);
        out.write(source);
    }

    static String readShaderSource(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) throw new IOException("Invalid shader length");
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    private static void exact(int actual, int expected) throws IOException {
        if (actual != expected) throw new IOException("GL ID or location " + actual + " expected " + expected);
    }

    private static void replay(DataInputStream in) throws IOException {
        int compiled = 0, linked = 0, locations = 0;
        for (String op; !(op = in.readUTF()).isEmpty();) {
            int id = in.readInt();
            switch (op) {
                case "glCreateProgram" -> exact(glCreateProgram(), id);
                case "glCreateShader" -> exact(glCreateShader(id), in.readInt());
                case "glShaderSource" -> glShaderSource(id, readShaderSource(in));
                case "glCompileShader" -> {
                    glCompileShader(id);
                    if (glGetShaderi(id, GL_COMPILE_STATUS) == 0) throw new IOException(glGetShaderInfoLog(id, 4096));
                    compiled++;
                }
                case "glLinkProgram" -> {
                    glLinkProgram(id);
                    if (glGetProgrami(id, GL_LINK_STATUS) == 0) throw new IOException(glGetProgramInfoLog(id, 4096));
                    linked++;
                }
                case "glAttachShader" -> glAttachShader(id, in.readInt());
                case "glDetachShader" -> glDetachShader(id, in.readInt());
                case "glDeleteShader" -> glDeleteShader(id);
                case "glDeleteProgram" -> glDeleteProgram(id);
                case "glUseProgram" -> glUseProgram(id);
                case "glBindAttribLocation" -> glBindAttribLocation(id, in.readInt(), in.readUTF());
                case "glGetAttribLocation" -> exact(glGetAttribLocation(id, in.readUTF()), in.readInt());
                case "glGetUniformLocation" -> {
                    exact(glGetUniformLocation(id, in.readUTF()), in.readInt());
                    locations++;
                }
                case "glGetProgramResourceIndex" ->
                        exact(glGetProgramResourceIndex(id, in.readInt(), in.readUTF()), in.readInt());
                case "glShaderStorageBlockBinding" -> glShaderStorageBlockBinding(id, in.readInt(), in.readInt());
                case "glUniform1i" -> glUniform1i(id, in.readInt());
                case "glUniform1f" -> glUniform1f(id, in.readFloat());
                case "glUniform2f" -> glUniform2f(id, in.readFloat(), in.readFloat());
                case "glUniform3f" -> glUniform3f(id, in.readFloat(), in.readFloat(), in.readFloat());
                case "glUniform4f" -> glUniform4f(id, in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat());
                default -> throw new IOException("Unknown GL command " + op);
            }
        }
        exact(glGetInteger(GL_CURRENT_PROGRAM), in.readInt());
        check("shader replay");
        AfapAgent.log("shaders compiled=" + compiled + " linked=" + linked + " locations=" + locations);
    }

    private static final int[] PARAMS = {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER, GL_TEXTURE_WRAP_S,
            GL_TEXTURE_WRAP_T, GL_TEXTURE_BASE_LEVEL, GL_TEXTURE_MAX_LEVEL, 0x8191, 0x884C, 0x884D,
            0x8E42, 0x8E43, 0x8E44, 0x8E45};
    private static final int[] FLOATS = {GL_TEXTURE_MIN_LOD, GL_TEXTURE_MAX_LOD, 0x8501, 0x84FE};

    private record Level(int width, int height, int internal, int format, int type, String hash) {}
    private record Texture(int[] params, float[] floats, List<Level> levels) {}

    private static ByteBuffer buffer(int size) {
        if (scratch == null || scratch.capacity() < size)
            scratch = ByteBuffer.allocateDirect(Math.max(size, 1 << 20)).order(ByteOrder.nativeOrder());
        return scratch.clear().limit(size);
    }

    private static void pixelStore(boolean pack) {
        glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
        int start = pack ? GL_PACK_SWAP_BYTES : GL_UNPACK_SWAP_BYTES;
        for (int i = 0; i < 5; i++) glPixelStorei(start + i, 0);
        glPixelStorei(start + 5, 1);
        glBindBuffer(pack ? 0x88EB : 0x88EC, 0);
    }

    private static void saveTextures(DataOutputStream out) throws IOException {
        pixelStore(true);
        try {
            for (var entry : new TreeMap<>(textures).entrySet()) {
                int id = entry.getKey(), target = entry.getValue();
                if (!glIsTexture(id)) continue;
                glBindTexture(target, id);
                out.writeInt(id);
                out.writeInt(target);
                if (target == GL_TEXTURE_BUFFER) {
                    out.writeInt(glGetTexLevelParameteri(target, 0, GL_TEXTURE_BUFFER_DATA_STORE_BINDING));
                    out.writeInt(glGetTexLevelParameteri(target, 0, GL_TEXTURE_INTERNAL_FORMAT));
                } else if (target == GL_TEXTURE_2D || target == GL_TEXTURE_1D) {
                    for (int key : PARAMS) out.writeInt(glGetTexParameteri(target, key));
                    for (int key : FLOATS) {
                        boolean supported = key != 0x84FE || GLContext.getCapabilities().GL_EXT_texture_filter_anisotropic;
                        out.writeFloat(supported ? glGetTexParameterf(target, key) : 0);
                    }
                    for (int level = 0; level < 16; level++) {
                        int width = glGetTexLevelParameteri(target, level, GL_TEXTURE_WIDTH);
                        if (width == 0) break;
                        int height = target == GL_TEXTURE_1D ? 1 : glGetTexLevelParameteri(target, level, GL_TEXTURE_HEIGHT);
                        readback(out, target, level, width, height);
                        if (width == 1 && height == 1) break;
                    }
                    out.writeInt(0);
                } else throw new IOException("Unsupported texture target " + target);
                check("texture " + id);
            }
            out.writeInt(0);
        } finally {
            glPopClientAttrib();
        }
    }

    private static void readback(DataOutputStream out, int target, int level, int width, int height) throws IOException {
        int internal = glGetTexLevelParameteri(target, level, GL_TEXTURE_INTERNAL_FORMAT);
        int format = GL_RGBA, type = GL_UNSIGNED_BYTE, stride = 4;
        switch (internal) {
            case GL_DEPTH_COMPONENT, 0x81A5, 0x81A6, 0x81A7, 0x8CAC -> { format = GL_DEPTH_COMPONENT; type = GL_FLOAT; }
            case 0x88F0, 0x84F9 -> { format = GL_DEPTH_STENCIL; type = GL_UNSIGNED_INT_24_8; }
            case GL_R16F, GL_R32F -> { format = GL_RED; type = GL_FLOAT; }
            case GL_RGBA32UI, GL_R32UI -> { format = GL_RGBA_INTEGER; type = GL_UNSIGNED_INT; stride = 16; }
            case GL_RGBA32I, GL_R32I -> { format = GL_RGBA_INTEGER; type = GL_INT; stride = 16; }
            case GL_RGB16, GL_RGBA16, GL_RGB16F, GL_RGBA16F, GL_RGB32F, GL_RGBA32F, GL_RG16F, GL_RG32F -> {
                type = GL_FLOAT;
                stride = 16;
            }
        }
        ByteBuffer pixels;
        if (glGetTexLevelParameteri(target, level, GL_TEXTURE_COMPRESSED) != 0) {
            format = 0;
            pixels = buffer(glGetTexLevelParameteri(target, level, GL_TEXTURE_COMPRESSED_IMAGE_SIZE));
            glGetCompressedTexImage(target, level, pixels);
        } else {
            pixels = buffer(Math.multiplyExact(Math.multiplyExact(width, height), stride));
            glGetTexImage(target, level, format, type, pixels);
        }
        check("readback");
        byte[] bytes = new byte[pixels.remaining()];
        pixels.get(bytes);
        out.writeInt(width);
        out.writeInt(height);
        out.writeInt(internal);
        out.writeInt(format);
        out.writeInt(type);
        out.writeUTF(store.putMedia(TEXTURE, bytes).hash());
    }

    private static void loadTextures(DataInputStream in) throws IOException {
        var reserved = new HashMap<Integer, Texture>();
        for (int id; (id = in.readInt()) != 0;) {
            int target = in.readInt();
            if (textures.put(id, target) != null) throw new IOException("Duplicate texture " + id);
            glBindTexture(target, id);
            if (target == GL_TEXTURE_BUFFER) {
                int buffer = in.readInt(), format = in.readInt();
                if (buffer != 0) glTexBuffer(target, format, buffer);
            } else {
                int[] params = new int[PARAMS.length];
                float[] floats = new float[FLOATS.length];
                for (int i = 0; i < params.length; i++) params[i] = in.readInt();
                for (int i = 0; i < floats.length; i++) floats[i] = in.readFloat();
                var levels = new ArrayList<Level>();
                for (int width; (width = in.readInt()) != 0;)
                    levels.add(new Level(width, in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readUTF()));
                reserved.put(id, new Texture(params, floats, levels));
            }
        }
        check("texture reservation");
        pending.putAll(reserved);
    }

    public static void touch(int id) {
        if (!pending.containsKey(id)) return;
        int old = glGetInteger(GL_TEXTURE_BINDING_2D);
        try { glBindTexture(GL_TEXTURE_2D, id); }
        finally { glBindTexture(GL_TEXTURE_2D, old); }
    }

    public static void bind(int target, int id) {
        if (target != GL_TEXTURE_2D && target != GL_TEXTURE_1D || id == 0 || pending.isEmpty()) return;
        Texture texture = pending.get(id);
        if (texture == null) return;
        try { drainErrors(); } catch (IOException e) { AfapAgent.failed(e); return; }
        pixelStore(false);
        try {
            for (int i = 0; i < PARAMS.length; i++) glTexParameteri(target, PARAMS[i], texture.params[i]);
            for (int i = 0; i < FLOATS.length; i++)
                if (FLOATS[i] != 0x84FE || texture.floats[i] >= 1) glTexParameterf(target, FLOATS[i], texture.floats[i]);
            int level = 0;
            for (Level mip : texture.levels) {
                byte[] bytes = store.readMedia(new ProfileStore.MediaRef(TEXTURE, mip.hash));
                ByteBuffer data = buffer(bytes.length).put(bytes).flip();
                if (target == GL_TEXTURE_1D) {
                    if (mip.format == 0) glCompressedTexImage1D(target, level, mip.internal, mip.width, 0, data);
                    else glTexImage1D(target, level, mip.internal, mip.width, 0, mip.format, mip.type, data);
                } else if (mip.format == 0)
                    glCompressedTexImage2D(target, level, mip.internal, mip.width, mip.height, 0, data);
                else glTexImage2D(target, level, mip.internal, mip.width, mip.height, 0, mip.format, mip.type, data);
                level++;
            }
            check("upload " + id);
        } catch (Exception e) {
            AfapAgent.failed(new IOException("GL texture upload failed for " + id, e));
        } finally {
            pending.remove(id, texture);
            glPopClientAttrib();
        }
    }

    private static final int[] ATTRIBUTES = {GL_VERTEX_ATTRIB_ARRAY_ENABLED, GL_VERTEX_ATTRIB_ARRAY_SIZE,
            GL_VERTEX_ATTRIB_ARRAY_TYPE, GL_VERTEX_ATTRIB_ARRAY_NORMALIZED, GL_VERTEX_ATTRIB_ARRAY_STRIDE,
            GL_VERTEX_ATTRIB_ARRAY_INTEGER, GL_VERTEX_ATTRIB_ARRAY_DIVISOR};

    private static int attribute(int index, int key) {
        IntBuffer query = buffer(64).asIntBuffer();
        glGetVertexAttrib(index, key, query);
        return query.get(0);
    }

    private static void saveBuffers(DataOutputStream out) throws IOException {
        buffers.removeIf(id -> !glIsBuffer(id));
        for (int id : new TreeSet<>(buffers)) {
            glBindBuffer(GL_ARRAY_BUFFER, id);
            int size = glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE);
            out.writeInt(id);
            out.writeInt(glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_USAGE));
            out.writeInt(size);
            if (size > 0) {
                var bytes = buffer(size);
                glGetBufferSubData(GL_ARRAY_BUFFER, 0, bytes);
                out.write(java.lang.foreign.MemorySegment.ofBuffer(bytes).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
            }
        }
        out.writeInt(0);
        arrays.removeIf(id -> !glIsVertexArray(id));
        for (int id : new TreeSet<>(arrays)) {
            glBindVertexArray(id);
            out.writeInt(id);
            out.writeInt(glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING));
            int count = glGetInteger(GL_MAX_VERTEX_ATTRIBS);
            for (int i = 0; i < count; i++) {
                int vbo = attribute(i, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING);
                if (vbo == 0) continue;
                out.writeInt(i);
                out.writeInt(vbo);
                for (int key : ATTRIBUTES) out.writeInt(attribute(i, key));
                var pointer = buffer(64);
                glGetVertexAttribPointer(i, GL_VERTEX_ATTRIB_ARRAY_POINTER, pointer);
                out.writeLong(pointer.getLong(0));
            }
            out.writeInt(-1);
        }
        out.writeInt(0);
        check("buffer capture");
    }

    private static void reserve(int id, IntSupplier generate) throws IOException {
        for (int i = 0; i < id; i++) {
            int allocated = generate.getAsInt();
            if (allocated == id) return;
            if (allocated <= 0 || allocated > id) break;
        }
        throw new IOException("Cannot reserve GL object " + id);
    }

    private static void loadBuffers(DataInputStream in) throws IOException {
        for (int id; (id = in.readInt()) != 0;) {
            buffers.add(id);
            glBindBuffer(GL_ARRAY_BUFFER, id);
            int usage = in.readInt(), size = in.readInt();
            if (size > 0) glBufferData(GL_ARRAY_BUFFER, buffer(size).put(in.readNBytes(size)).flip(), usage);
        }
        for (int id; (id = in.readInt()) != 0;) {
            arrays.add(id);
            if (!glIsVertexArray(id)) reserve(id, () -> glGenVertexArrays());
            glBindVertexArray(id);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, in.readInt());
            for (int i; (i = in.readInt()) != -1;) {
                glBindBuffer(GL_ARRAY_BUFFER, in.readInt());
                int enabled = in.readInt(), size = in.readInt(), type = in.readInt(), normalized = in.readInt();
                int stride = in.readInt(), integer = in.readInt(), divisor = in.readInt();
                long offset = in.readLong();
                if (integer != 0) glVertexAttribIPointer(i, size, type, stride, offset);
                else glVertexAttribPointer(i, size, type, normalized != 0, stride, offset);
                glVertexAttribDivisor(i, divisor);
                if (enabled != 0) glEnableVertexAttribArray(i);
                else glDisableVertexAttribArray(i);
            }
        }
        check("buffer restore");
    }

    private static int attachment(int slot, int key) {
        return glGetFramebufferAttachmentParameteri(GL_FRAMEBUFFER, slot, key);
    }

    private static void saveFrames(DataOutputStream out) throws IOException {
        renders.removeIf(id -> !glIsRenderbuffer(id));
        for (int id : new TreeSet<>(renders)) {
            glBindRenderbuffer(GL_RENDERBUFFER, id);
            out.writeInt(id);
            for (int key : new int[]{GL_RENDERBUFFER_INTERNAL_FORMAT, GL_RENDERBUFFER_WIDTH,
                    GL_RENDERBUFFER_HEIGHT, GL_RENDERBUFFER_SAMPLES})
                out.writeInt(glGetRenderbufferParameteri(GL_RENDERBUFFER, key));
        }
        out.writeInt(0);
        frames.removeIf(id -> !glIsFramebuffer(id));
        for (int id : new TreeSet<>(frames)) {
            glBindFramebuffer(GL_FRAMEBUFFER, id);
            out.writeInt(id);
            out.writeInt(glCheckFramebufferStatus(GL_FRAMEBUFFER));
            out.writeInt(glGetInteger(GL_READ_BUFFER));
            int draws = glGetInteger(GL_MAX_DRAW_BUFFERS), colors = glGetInteger(GL_MAX_COLOR_ATTACHMENTS);
            out.writeInt(draws);
            for (int i = 0; i < draws; i++) out.writeInt(glGetInteger(GL_DRAW_BUFFER0 + i));
            for (int i = -2; i < colors; i++) {
                int slot = i == -2 ? GL_DEPTH_ATTACHMENT : i == -1 ? GL_STENCIL_ATTACHMENT : GL_COLOR_ATTACHMENT0 + i;
                int type = attachment(slot, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
                if (type == GL_NONE) continue;
                out.writeInt(slot);
                out.writeInt(type);
                out.writeInt(attachment(slot, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME));
                if (type == GL_TEXTURE) out.writeInt(attachment(slot, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL));
            }
            out.writeInt(0);
        }
        out.writeInt(0);
        check("framebuffer capture");
    }

    private static void loadFrames(DataInputStream in) throws IOException {
        for (int id; (id = in.readInt()) != 0;) {
            renders.add(id);
            if (!glIsRenderbuffer(id)) reserve(id, () -> glGenRenderbuffers());
            glBindRenderbuffer(GL_RENDERBUFFER, id);
            int format = in.readInt(), width = in.readInt(), height = in.readInt(), samples = in.readInt();
            if (width > 0 && height > 0) glRenderbufferStorageMultisample(GL_RENDERBUFFER, samples, format, width, height);
        }
        for (int id; (id = in.readInt()) != 0;) {
            frames.add(id);
            if (!glIsFramebuffer(id)) reserve(id, () -> glGenFramebuffers());
            glBindFramebuffer(GL_FRAMEBUFFER, id);
            int status = in.readInt(), read = in.readInt(), count = in.readInt();
            var draws = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
            for (int i = 0; i < count; i++) draws.put(in.readInt());
            for (int slot; (slot = in.readInt()) != 0;) {
                int type = in.readInt(), object = in.readInt();
                if (type == GL_TEXTURE) glFramebufferTexture2D(GL_FRAMEBUFFER, slot, GL_TEXTURE_2D, object, in.readInt());
                else glFramebufferRenderbuffer(GL_FRAMEBUFFER, slot, GL_RENDERBUFFER, object);
            }
            glReadBuffer(read);
            glDrawBuffers(draws.flip());
            check("framebuffer " + id);
            exact(glCheckFramebufferStatus(GL_FRAMEBUFFER), status);
        }
    }
}
