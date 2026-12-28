package io.github.cyrrp.afap;

import jdk.internal.misc.Unsafe;

import java.awt.color.ColorSpace;
import java.awt.image.ComponentColorModel;
import java.io.*;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.*;
import java.lang.ref.*;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.logging.LogManager;
import java.util.logging.Logger;

import static java.lang.constant.ConstantDescs.BSM_VARHANDLE_ARRAY;
import static java.lang.constant.ConstantDescs.BSM_VARHANDLE_FIELD;
import static java.lang.constant.ConstantDescs.BSM_VARHANDLE_STATIC_FIELD;
import static java.lang.invoke.MethodHandleInfo.*;

/** Values that require a constructor, canonical identity or a process-local resource. */
final class SemanticCodecs {
    private static final int STRING = -10, CLASS = -11, ENUM = -12, FIELD = -13, METHOD = -14,
            LOADER = -15, WEAK_LOADER = -16, LOCALE = -17, PATH = -18, CALENDAR = -19,
            COLOR = -20, BUFFER = -21, THREAD = -22, POOL = -23, FUTURE = -24, LAZY = -25,
            SINGLETON = -26, BOOLEAN = -27, LOGGER = -28, PATTERN = -29,
            WEAK_REF = -30, SOFT_REF = -31, PHANTOM_REF = -32, QUEUE = -33, JUL_LOGGER = -34,
            CONSTRUCTOR = -35, ROOT_LOGGER = -36, LOG_MANAGER = -37,
            METHOD_TYPE = -38, DIRECT_HANDLE = -39, VAR_HANDLE = -40, VERSION_CHECK = -41;
    private static final Unsafe U = Unsafe.getUnsafe();

    private static final long QUEUE_OFFSET = U.objectFieldOffset(Reference.class, "queue");

    private SemanticCodecs() {}

    static boolean write(DataOutputStream out, Object value, LoaderRegistry registry, ToIntFunction<Object> id,
                         long deadline, byte[] chars)
            throws IOException, ReflectiveOperationException {
        switch (value) {
            // JUL's manager, handler streams and LoggerWeakRef instances belong to this JVM.
            // An empty name identifies the root logger, while null means anonymous.
            case LogManager _ -> out.writeInt(LOG_MANAGER);
            case Logger logger when logger.getClass().getModule() == Logger.class.getModule() -> {
                out.writeInt(JUL_LOGGER);
                String name = logger.getName();
                out.writeBoolean(name != null);
                if (name != null) out.writeUTF(name);
            }
            case java.util.regex.Pattern pattern -> {
                out.writeInt(PATTERN);
                out.writeUTF(pattern.pattern());
                out.writeInt(pattern.flags());
            }
            case String s -> {
                out.writeInt(STRING);
                out.writeInt(s.length());
                // Like writeChars, preserve every UTF-16 code unit, including unpaired surrogates.
                for (int i = 0; i < s.length();) {
                    int n = Math.min(chars.length / 2, s.length() - i);
                    for (int j = 0; j < 2 * n;) {
                        char c = s.charAt(i++);
                        chars[j++] = (byte) (c >>> 8);
                        chars[j++] = (byte) c;
                    }
                    out.write(chars, 0, 2 * n);
                }
            }
            case Boolean b -> {
                out.writeInt(BOOLEAN);
                out.writeBoolean(b);
            }
            case Class<?> type -> {
                out.writeInt(CLASS);
                out.writeInt(registry.classId(type));
            }
            case MethodType type -> {
                out.writeInt(METHOD_TYPE);
                writeType(out, registry, type);
            }
            case Enum<?> e -> {
                out.writeInt(ENUM);
                out.writeInt(registry.classId(e.getDeclaringClass()));
                out.writeUTF(e.name());
            }
            case Field field -> {
                out.writeInt(FIELD);
                member(out, registry, field);
                out.writeInt(registry.classId(field.getType()));
            }
            case Method method -> {
                out.writeInt(METHOD);
                member(out, registry, method);
                out.writeInt(registry.classId(method.getReturnType()));
                writeParameters(out, registry, method);
            }
            case Constructor<?> constructor -> {
                out.writeInt(CONSTRUCTOR);
                out.writeInt(registry.classId(constructor.getDeclaringClass()));
                writeParameters(out, registry, constructor);
            }
            case ClassLoader loader -> {
                out.writeInt(LOADER);
                out.writeInt(registry.loaderId(loader));
            }
            case ReferenceQueue<?> _ -> out.writeInt(QUEUE);
            case Reference<?> ref -> {
                Object target = ref instanceof PhantomReference<?> ? null : ref.get();
                if (ref instanceof WeakReference<?> && target instanceof ClassLoader loader) {
                    out.writeInt(WEAK_LOADER);
                    out.writeInt(registry.loaderId(loader));
                } else {
                    out.writeInt(ref instanceof SoftReference<?> ? SOFT_REF
                            : ref instanceof PhantomReference<?> ? PHANTOM_REF : WEAK_REF);
                    out.writeInt(id.applyAsInt(target));
                    // Skip the VM's inactive/enqueued sentinels. Never serialize GC links or pending events.
                    Object queue = U.getReferenceVolatile(ref, QUEUE_OFFSET);
                    out.writeInt(queue.getClass() == ReferenceQueue.class ? id.applyAsInt(queue) : 0);
                }
            }
            case Locale locale -> {
                out.writeInt(LOCALE);
                out.writeUTF(locale.toLanguageTag());
            }
            case Path path -> {
                out.writeInt(PATH);
                out.writeUTF(path.toString());
            }
            case GregorianCalendar calendar -> {
                out.writeInt(CALENDAR);
                out.writeUTF(calendar.getTimeZone().getID());
                out.writeLong(calendar.getTimeInMillis());
                out.writeLong(calendar.getGregorianChange().getTime());
                out.writeBoolean(calendar.isLenient());
                out.writeInt(calendar.getFirstDayOfWeek());
                out.writeInt(calendar.getMinimalDaysInFirstWeek());
            }
            case ComponentColorModel model -> {
                out.writeInt(COLOR);
                out.writeInt(colorSpace(model.getColorSpace()));
                for (int bits : model.getComponentSize()) out.writeInt(bits);
                out.writeInt(-1);
                out.writeBoolean(model.hasAlpha());
                out.writeBoolean(model.isAlphaPremultiplied());
                out.writeInt(model.getTransparency());
                out.writeInt(model.getTransferType());
            }
            case Buffer buffer -> writeBuffer(out, buffer);
            case Thread thread -> {
                if (thread != Thread.currentThread()) throw new IOException("Unexpected thread " + thread);
                out.writeInt(THREAD);
            }
            case ThreadPoolExecutor pool -> {
                awaitIdle(pool, deadline);
                out.writeInt(POOL);
                out.writeBoolean(pool instanceof ScheduledThreadPoolExecutor);
                out.writeInt(pool.getCorePoolSize());
                out.writeInt(pool.getMaximumPoolSize());
                out.writeLong(pool.getKeepAliveTime(TimeUnit.NANOSECONDS));
                out.writeInt(pool.getQueue().remainingCapacity());
                out.writeBoolean(pool.allowsCoreThreadTimeOut());
                out.writeBoolean(pool.isShutdown());
            }
            case FutureTask<?> task -> {
                if (!task.isDone() && task.getClass() == FutureTask.class) {
                    Object check = callable(task);
                    if (versionCheck(check)) {
                        out.writeInt(VERSION_CHECK);
                        out.writeInt(id.applyAsInt(check));
                        AfapAgent.log("Deferred version check " + check.getClass().getName());
                        return true;
                    }
                }
                var state = awaitCompletion(task, deadline);
                out.writeInt(FUTURE);
                out.writeUTF(state.name());
                out.writeInt(switch (state) {
                    case SUCCESS -> id.applyAsInt(task.resultNow());
                    case FAILED -> id.applyAsInt(task.exceptionNow());
                    case CANCELLED -> 0;
                    case RUNNING -> throw new IOException("Unfinished future");
                });
            }
            default -> {
                if (value.getClass().getName().equals("jdk.internal.lang.LazyConstantImpl")) {
                    out.writeInt(LAZY);
                    out.writeInt(id.applyAsInt(((Supplier<?>) value).get()));
                    return true;
                }
                if (value.getClass().getName().equals("org.apache.log4j.spi.RootLogger")) {
                    out.writeInt(ROOT_LOGGER);
                    out.writeInt(registry.classId(value.getClass()));
                    return true;
                }
                if (value.getClass().getName().equals("org.apache.log4j.Logger")) {
                    out.writeInt(LOGGER);
                    out.writeInt(registry.classId(value.getClass()));
                    out.writeUTF((String) value.getClass().getMethod("getName").invoke(value));
                    return true;
                }
                Field constant = singleton(value);
                if (constant == null) return false;
                out.writeInt(SINGLETON);
                member(out, registry, constant);
            }
        }
        return true;
    }

    private static void writeType(DataOutputStream out, LoaderRegistry registry, MethodType type) throws IOException {
        out.writeInt(registry.classId(type.returnType()));
        out.writeInt(type.parameterCount());
        for (Class<?> param : type.parameterList()) out.writeInt(registry.classId(param));
    }

    private static MethodType readType(DataInputStream in, LoaderRegistry registry) throws IOException {
        return MethodType.methodType(registry.resolveClass(in.readInt()), readParameters(in, registry));
    }

    sealed interface Handle {
        void write(DataOutputStream out, LoaderRegistry registry) throws IOException;
    }

    static Handle direct(MethodHandle mh) throws IOException, ReflectiveOperationException {
        var info = LoaderRegistry.trustedLookup().revealDirect(mh);
        Class<?> owner = info.getDeclaringClass();
        int kind = info.getReferenceKind();
        // The nominal descriptor omits the receiver, which may be narrower than the owner.
        Class<?> receiver = switch (kind) {
            case REF_getStatic, REF_putStatic, REF_invokeStatic, REF_newInvokeSpecial -> owner;
            default -> mh.type().parameterType(0);
        };
        PatchLibBridge.checkHandleOwner(owner);
        PatchLibBridge.checkHandleOwner(receiver);
        return new Direct(kind, owner, receiver, info.getName(), info.getMethodType(), mh.isVarargsCollector());
    }

    private record Direct(int kind, Class<?> owner, Class<?> receiver, String name, MethodType type,
                          boolean varargs) implements Handle {
        public void write(DataOutputStream out, LoaderRegistry registry) throws IOException {
            out.writeInt(DIRECT_HANDLE);
            out.writeByte(kind);
            out.writeInt(registry.classId(owner));
            out.writeInt(registry.classId(receiver));
            out.writeUTF(name);
            writeType(out, registry, type);
            out.writeBoolean(varargs);
        }

        MethodHandle restore() throws ReflectiveOperationException, IOException {
            PatchLibBridge.checkHandleOwner(owner);
            PatchLibBridge.checkHandleOwner(receiver);
            // A super call needs private access as the original special caller.
            var lookup = LoaderRegistry.trustedLookup().in(kind == REF_invokeSpecial ? receiver : owner);
            MethodHandle mh = switch (kind) {
                case REF_getField -> lookup.findGetter(receiver, name, type.returnType());
                case REF_putField -> lookup.findSetter(receiver, name, type.parameterType(0));
                case REF_getStatic -> lookup.findStaticGetter(owner, name, type.returnType());
                case REF_putStatic -> lookup.findStaticSetter(owner, name, type.parameterType(0));
                case REF_invokeVirtual, REF_invokeInterface -> lookup.findVirtual(receiver, name, type);
                case REF_invokeStatic -> lookup.findStatic(owner, name, type);
                case REF_invokeSpecial -> lookup.findSpecial(owner, name, type, receiver);
                case REF_newInvokeSpecial -> lookup.findConstructor(owner, type);
                default -> throw new IOException("Unknown method handle kind " + kind);
            };
            if (!varargs) mh = mh.asFixedArity();
            else if (!mh.isVarargsCollector()) mh = mh.asVarargsCollector(mh.type().lastParameterType());
            if (!equals(direct(mh))) throw new IOException("Changed method handle " + this);
            return mh;
        }
    }

    private static final int INSTANCE = 1, STATIC = 2, ARRAY = 3;

    static Handle variable(VarHandle vh) throws IOException, ReflectiveOperationException {
        var desc = vh.describeConstable().orElseThrow(() -> new IOException("No symbolic VarHandle descriptor"));
        var coords = vh.coordinateTypes();
        int kind;
        Class<?> owner;
        if (desc.bootstrapMethod().equals(BSM_VARHANDLE_FIELD) && coords.size() == 1) {
            kind = INSTANCE;
            owner = coords.getFirst();
        } else if (desc.bootstrapMethod().equals(BSM_VARHANDLE_STATIC_FIELD) && coords.isEmpty()) {
            kind = STATIC;
            // ClassDesc contains no loader. JDK 27/28 keep the actual class on the handle
            // (at different superclass depths). Never guess a mod loader from a binary name.
            var lookup = LoaderRegistry.trustedLookup();
            VarHandle field = vh;
            if (vh.getClass().getName().equals("java.lang.invoke.LazyInitializingVarHandle")) {
                // Inspect the target without accessing the static field or running its <clinit>.
                field = (VarHandle) lookup.unreflectVarHandle(vh.getClass().getDeclaredField("target")).get(vh);
            }
            owner = (Class<?>) lookup.findVarHandle(field.getClass(), "declaringClass", Class.class).get(field);
        } else if (desc.bootstrapMethod().equals(BSM_VARHANDLE_ARRAY) && coords.size() == 2) {
            kind = ARRAY;
            owner = coords.getFirst();
        } else throw new IOException("Unsupported VarHandle " + desc);
        PatchLibBridge.checkHandleOwner(owner);
        if (!owner.describeConstable().orElseThrow().equals(desc.bootstrapArgsList().getFirst())
                || !vh.varType().describeConstable().orElseThrow().equals(desc.varType()))
            throw new IOException("Mismatched VarHandle " + desc);
        return new Variable(kind, owner, desc.constantName(), vh.varType(), vh.hasInvokeExactBehavior());
    }

    private record Variable(int kind, Class<?> owner, String name, Class<?> type, boolean exact) implements Handle {
        public void write(DataOutputStream out, LoaderRegistry registry) throws IOException {
            out.writeInt(VAR_HANDLE);
            out.writeByte(kind);
            out.writeInt(registry.classId(owner));
            out.writeUTF(name);
            out.writeInt(registry.classId(type));
            out.writeBoolean(exact);
        }

        VarHandle restore() throws IOException, ReflectiveOperationException {
            PatchLibBridge.checkHandleOwner(owner);
            VarHandle vh = switch (kind) {
                case INSTANCE -> LoaderRegistry.trustedLookup().in(owner).findVarHandle(owner, name, type);
                case STATIC -> LoaderRegistry.trustedLookup().in(owner).findStaticVarHandle(owner, name, type);
                case ARRAY -> MethodHandles.arrayElementVarHandle(owner);
                default -> throw new IOException("Unknown VarHandle kind " + kind);
            };
            if (exact) vh = vh.withInvokeExactBehavior();
            if (!equals(variable(vh))) throw new IOException("Changed VarHandle " + this);
            return vh;
        }
    }

    private static void writeParameters(DataOutputStream out, LoaderRegistry registry, Executable method) throws IOException {
        out.writeInt(method.getParameterCount());
        for (Class<?> param : method.getParameterTypes()) out.writeInt(registry.classId(param));
    }

    private static Class<?>[] readParameters(DataInputStream in, LoaderRegistry registry) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 255) throw new IOException("Invalid parameter count " + count);
        Class<?>[] params = new Class<?>[count];
        for (int i = 0; i < params.length; i++) params[i] = registry.resolveClass(in.readInt());
        return params;
    }

    static void awaitIdle(ThreadPoolExecutor pool, long deadline) throws IOException {
        while (!pool.getQueue().isEmpty() || pool.getActiveCount() != 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Busy executor");
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(2)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for executor", interrupted);
            }
        }
    }

    private static Object callable(FutureTask<?> task) {
        return U.getReferenceVolatile(task, U.objectFieldOffset(FutureTask.class, "callable"));
    }

    // Both checkers keep only the local version list in MainTask. Their network
    // requests, worker pools and partial results are local to call(), never saved.
    private static boolean versionCheck(Object value) {
        if (!(value instanceof Callable<?>)) return false;
        Class<?> type = value.getClass();
        if (!type.getName().equals("exerelin.utilities.versionchecker.VersionChecker$MainTask")
                && !type.getName().equals("lunalib.backend.ui.versionchecker.VersionChecker$MainTask")) return false;
        if (type.getSuperclass() != Object.class) return false;
        var fields = Arrays.stream(type.getDeclaredFields()).filter(f -> !Modifier.isStatic(f.getModifiers())).toList();
        return fields.size() == 1 && fields.getFirst().getName().equals("localVersions")
                && fields.getFirst().getType() == List.class && Modifier.isFinal(fields.getFirst().getModifiers());
    }

    record PendingCheck(int target) {
        FutureTask<?> resolve(Object[] graph) throws IOException {
            Object value = graph[target];
            if (!versionCheck(value)) throw new IOException("Invalid version check");
            return new FutureTask<>((Callable<?>) value);
        }
    }

    static Future.State awaitCompletion(FutureTask<?> task, long deadline) throws IOException {
        if (!task.isDone()) {
            try {
                task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (ExecutionException | CancellationException done) {
                // Failed and cancelled tasks also have a stable state to encode.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for future", interrupted);
            } catch (TimeoutException timeout) {
                Object work = callable(task);
                throw new IOException("Unfinished future " + task.getClass().getName()
                        + (work == null ? "" : " callable=" + work.getClass().getName()), timeout);
            }
        }
        return task.state();
    }

    static Object read(int tag, DataInputStream in, LoaderRegistry registry, Object[] graph,
                       List<Runnable> completions, Thread main) throws IOException, ReflectiveOperationException {
        return switch (tag) {
            case LOG_MANAGER -> LogManager.getLogManager();
            case ROOT_LOGGER -> registry.resolveClass(in.readInt()).getMethod("getRootLogger").invoke(null);
            case JUL_LOGGER -> in.readBoolean() ? Logger.getLogger(in.readUTF()) : Logger.getAnonymousLogger();
            case PATTERN -> java.util.regex.Pattern.compile(in.readUTF(), in.readInt());
            case LOGGER -> registry.resolveClass(in.readInt()).getMethod("getLogger", String.class).invoke(null, in.readUTF());
            case STRING -> {
                int length = in.readInt();
                if (length < 0 || length > in.available() / 2) throw new IOException("Invalid string length");
                char[] chars = new char[length];
                readArray(in, chars);
                yield new String(chars);
            }
            case BOOLEAN -> in.readBoolean();
            case CLASS -> registry.resolveClass(in.readInt());
            case METHOD_TYPE -> readType(in, registry);
            case DIRECT_HANDLE -> new Direct(in.readUnsignedByte(), registry.resolveClass(in.readInt()),
                    registry.resolveClass(in.readInt()), in.readUTF(), readType(in, registry), in.readBoolean()).restore();
            case VAR_HANDLE -> new Variable(in.readUnsignedByte(), registry.resolveClass(in.readInt()),
                    in.readUTF(), registry.resolveClass(in.readInt()), in.readBoolean()).restore();
            case ENUM -> {
                var type = registry.resolveClass(in.readInt());
                String name = in.readUTF();
                yield Arrays.stream(type.getEnumConstants()).filter(e -> ((Enum<?>) e).name().equals(name))
                        .findFirst().orElseThrow(() -> new IOException("Missing enum " + name));
            }
            case FIELD -> {
                Field field = registry.resolveClass(in.readInt()).getDeclaredField(in.readUTF());
                if (field.getType() != registry.resolveClass(in.readInt())) throw new IOException("Changed " + field);
                field.trySetAccessible();
                yield field;
            }
            case METHOD -> {
                Class<?> owner = registry.resolveClass(in.readInt());
                String name = in.readUTF();
                Class<?> result = registry.resolveClass(in.readInt());
                Class<?>[] params = readParameters(in, registry);
                Method method = Arrays.stream(owner.getDeclaredMethods()).filter(m -> m.getName().equals(name)
                        && m.getReturnType() == result && Arrays.equals(m.getParameterTypes(), params))
                        .findFirst().orElseThrow(() -> new NoSuchMethodException(name));
                method.trySetAccessible();
                yield method;
            }
            case CONSTRUCTOR -> {
                Class<?> owner = registry.resolveClass(in.readInt());
                var constructor = owner.getDeclaredConstructor(readParameters(in, registry));
                constructor.trySetAccessible();
                yield constructor;
            }
            case SINGLETON -> constant(registry.resolveClass(in.readInt()).getDeclaredField(in.readUTF()));
            case LOADER -> registry.loader(in.readInt());
            case WEAK_LOADER -> new WeakReference<>(registry.loader(in.readInt()));
            case QUEUE -> new ReferenceQueue<>();
            case WEAK_REF, SOFT_REF, PHANTOM_REF -> new PendingReference(tag,
                    Objects.checkIndex(in.readInt(), graph.length), Objects.checkIndex(in.readInt(), graph.length));
            case LOCALE -> Locale.forLanguageTag(in.readUTF());
            case PATH -> Path.of(in.readUTF());
            case CALENDAR -> {
                var calendar = new GregorianCalendar(TimeZone.getTimeZone(in.readUTF()));
                long time = in.readLong();
                calendar.setGregorianChange(new Date(in.readLong()));
                calendar.setLenient(in.readBoolean());
                calendar.setFirstDayOfWeek(in.readInt());
                calendar.setMinimalDaysInFirstWeek(in.readInt());
                calendar.setTimeInMillis(time);
                yield calendar;
            }
            case COLOR -> {
                var space = ColorSpace.getInstance(in.readInt());
                int[] bits = new int[space.getNumComponents() + 1];
                int n = 0;
                for (int size; (size = in.readInt()) != -1;) bits[n++] = size;
                yield new ComponentColorModel(space, Arrays.copyOf(bits, n), in.readBoolean(), in.readBoolean(),
                        in.readInt(), in.readInt());
            }
            case BUFFER -> readBuffer(in);
            case THREAD -> main;
            case POOL -> {
                boolean scheduled = in.readBoolean();
                int core = in.readInt(), max = in.readInt();
                long keepAlive = in.readLong();
                int capacity = in.readInt();
                ThreadPoolExecutor pool;
                if (scheduled) {
                    pool = new ScheduledThreadPoolExecutor(core);
                    pool.setMaximumPoolSize(max);
                    pool.setKeepAliveTime(keepAlive, TimeUnit.NANOSECONDS);
                } else {
                    pool = new ThreadPoolExecutor(core, max, keepAlive, TimeUnit.NANOSECONDS,
                            capacity == 0 ? new SynchronousQueue<>() : new LinkedBlockingQueue<>(capacity));
                }
                pool.allowCoreThreadTimeOut(in.readBoolean());
                if (in.readBoolean()) pool.shutdown();
                yield pool;
            }
            case VERSION_CHECK -> new PendingCheck(Objects.checkIndex(in.readInt(), graph.length));
            case FUTURE -> {
                var state = Future.State.valueOf(in.readUTF());
                if (state == Future.State.RUNNING) throw new IOException("Invalid unfinished future");
                int result = Objects.checkIndex(in.readInt(), graph.length);
                var task = new FutureTask<>(() -> {
                    Object outcome = graph[result];
                    if (state == Future.State.FAILED) {
                        if (outcome instanceof Error error) throw error;
                        throw (Exception) outcome;
                    }
                    return outcome;
                });
                if (state == Future.State.CANCELLED) task.cancel(false);
                else completions.add(task);
                yield task;
            }
            case LAZY -> {
                // LazyConstant is a preview API. Resolve it at runtime on both JDKs.
                int target = Objects.checkIndex(in.readInt(), graph.length);
                Object[] cell = new Object[1];
                completions.add(() -> cell[0] = graph[target]);
                yield Class.forName("java.lang.LazyConstant").getMethod("of", Supplier.class)
                        .invoke(null, (Supplier<Object>) () -> cell[0]);
            }
            default -> throw new IOException("Unknown object tag " + tag);
        };
    }

    // Targets may live in later chunks. Construct references after allocation, before fields take their identities.
    record PendingReference(int tag, int target, int queue) {
        @SuppressWarnings("unchecked")
        static Object resolve(Object[] graph, int index) throws IOException {
            if (!(graph[index] instanceof PendingReference ref)) return graph[index];
            graph[index] = null;
            Object target = resolve(graph, ref.target);
            if (ref.target != 0 && target == null) throw new IOException("Cyclic reference chain");
            if (ref.queue != 0 && !(graph[ref.queue] instanceof ReferenceQueue<?>))
                throw new IOException("Invalid reference queue");
            var queue = (ReferenceQueue<Object>) graph[ref.queue];
            return graph[index] = switch (ref.tag) {
                case WEAK_REF -> new WeakReference<>(target, queue);
                case SOFT_REF -> new SoftReference<>(target, queue);
                case PHANTOM_REF -> new PhantomReference<>(null, queue);
                default -> throw new IOException("Invalid reference kind");
            };
        }
    }

    private static void member(DataOutputStream out, LoaderRegistry registry, Member member) throws IOException {
        out.writeInt(registry.classId(member.getDeclaringClass()));
        out.writeUTF(member.getName());
    }

    // Kotlin objects and Java sentinels advertise their identity through a static final
    // field. Restrict this to stateless types so mutable application state is still walked.
    private static final ClassValue<List<Field>> CONSTANTS = new ClassValue<>() {
        @Override protected List<Field> computeValue(Class<?> type) {
            if (type == Object.class) {
                try {
                    return List.of(HashSet.class.getDeclaredField("PRESENT"), TreeSet.class.getDeclaredField("PRESENT"),
                            Class.forName("java.util.ImmutableCollections").getDeclaredField("EMPTY"));
                } catch (ReflectiveOperationException e) {
                    throw new ExceptionInInitializerError(e);
                }
            }
            var fields = new ArrayList<Field>();
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                Field[] declared;
                try {
                    declared = c.getDeclaredFields();
                } catch (NoClassDefFoundError missing) {
                    var model = HeapSnapshot.recordedModel(c, missing);
                    if (model.fields().stream().anyMatch(f -> !Modifier.isStatic(f.flags().flagsMask())))
                        return List.of(); // The instance layout will validate each field.
                    throw missing;
                }
                for (Field f : declared) {
                    if (!Modifier.isStatic(f.getModifiers())) return List.of();
                    if (Modifier.isFinal(f.getModifiers()) && f.getType() == type) fields.add(f);
                }
            }
            return fields;
        }
    };

    private static Field singleton(Object value) throws IOException {
        var fields = CONSTANTS.get(value.getClass());
        for (int i = 0; i < fields.size(); i++) {
            Field field = fields.get(i);
            if (constant(field) == value) return field;
        }
        return null;
    }

    private static Object constant(Field field) throws IOException {
        if (!Modifier.isStatic(field.getModifiers()) || !Modifier.isFinal(field.getModifiers())
                || field.getType().isPrimitive()) throw new IOException("Invalid singleton " + field);
        U.ensureClassInitialized(field.getDeclaringClass());
        return U.getReference(U.staticFieldBase(field), U.staticFieldOffset(field));
    }

    private static int colorSpace(ColorSpace space) throws IOException {
        for (int id : new int[]{ColorSpace.CS_sRGB, ColorSpace.CS_GRAY, ColorSpace.CS_LINEAR_RGB,
                ColorSpace.CS_CIEXYZ, ColorSpace.CS_PYCC})
            if (ColorSpace.getInstance(id) == space) return id;
        throw new IOException("Unknown color space " + space);
    }

    private static void writeBuffer(DataOutputStream out, Buffer buffer) throws IOException {
        out.writeInt(BUFFER);
        ByteOrder order;
        switch (buffer) {
            case ByteBuffer b -> { out.writeByte('B'); order = b.order(); }
            case IntBuffer b -> { out.writeByte('I'); order = b.order(); }
            case FloatBuffer b -> { out.writeByte('F'); order = b.order(); }
            case ShortBuffer b -> { out.writeByte('S'); order = b.order(); }
            case CharBuffer b -> { out.writeByte('C'); order = b.order(); }
            case LongBuffer b -> { out.writeByte('J'); order = b.order(); }
            case DoubleBuffer b -> { out.writeByte('D'); order = b.order(); }
            default -> throw new IOException("Unsupported buffer " + buffer);
        }
        out.writeBoolean(buffer.isDirect());
        out.writeBoolean(buffer.isReadOnly());
        out.writeBoolean(order == ByteOrder.LITTLE_ENDIAN);
        out.writeInt(buffer.position());
        out.writeInt(buffer.limit());
        if (buffer instanceof CharBuffer chars && !chars.isDirect() && !chars.hasArray()) {
            // A CharSequence-backed buffer has no addressable memory segment.
            var copy = ByteBuffer.allocate(Math.multiplyExact(chars.capacity(), Character.BYTES)).order(order);
            copy.asCharBuffer().put(chars.duplicate().clear());
            out.writeInt(copy.capacity());
            out.write(copy.array());
            return;
        }
        var bytes = MemorySegment.ofBuffer(buffer.duplicate().clear());
        out.writeInt(Math.toIntExact(bytes.byteSize()));
        out.write(bytes.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    }

    private static Buffer readBuffer(DataInputStream in) throws IOException {
        int kind = in.readByte();
        boolean direct = in.readBoolean(), readOnly = in.readBoolean();
        var order = in.readBoolean() ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        int position = in.readInt(), limit = in.readInt(), size = in.readInt();
        if (size < 0 || size > in.available()) throw new IOException("Invalid buffer size");
        ByteBuffer data = direct ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size);
        data.put(in.readNBytes(size)).flip();
        if (readOnly) data = data.asReadOnlyBuffer();
        data.order(order);
        Buffer result = switch (kind) {
            case 'B' -> data;
            case 'I' -> data.asIntBuffer();
            case 'F' -> data.asFloatBuffer();
            case 'S' -> data.asShortBuffer();
            case 'C' -> data.asCharBuffer();
            case 'J' -> data.asLongBuffer();
            case 'D' -> data.asDoubleBuffer();
            default -> throw new IOException("Unknown buffer type");
        };
        return result.limit(limit).position(position);
    }

    static void writeArray(DataOutputStream out, Object array) throws IOException {
        switch (array) {
            case byte[] a -> out.write(a);
            case boolean[] a -> { for (boolean v : a) out.writeBoolean(v); }
            case char[] a -> { for (char v : a) out.writeChar(v); }
            case short[] a -> { for (short v : a) out.writeShort(v); }
            case int[] a -> { for (int v : a) out.writeInt(v); }
            case float[] a -> { for (float v : a) out.writeInt(Float.floatToRawIntBits(v)); }
            case long[] a -> { for (long v : a) out.writeLong(v); }
            case double[] a -> { for (double v : a) out.writeLong(Double.doubleToRawLongBits(v)); }
            default -> throw new IOException("Invalid primitive array");
        }
    }

    static void readArray(DataInputStream in, Object array) throws IOException {
        switch (array) {
            case byte[] a -> in.readFully(a);
            case boolean[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readBoolean(); }
            case char[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readChar(); }
            case short[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readShort(); }
            case int[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readInt(); }
            case float[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readFloat(); }
            case long[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readLong(); }
            case double[] a -> { for (int i = 0; i < a.length; i++) a[i] = in.readDouble(); }
            default -> throw new IOException("Invalid primitive array");
        }
    }
}
