package io.github.cyrrp.afap;

import patchlib.agent.spec.*;
import patchlib.api.spec.ClassQuerySpec;
import patchlib.api.spec.MethodQuerySpec;

import java.io.*;
import java.lang.constant.*;
import java.lang.reflect.*;
import java.util.*;

import org.objectweb.asm.ClassReader;

/** Pure values only. Site numbers are list offsets, installation numbers index the sorted handlers. */
record PatchLibPlan(int modLoader, List<Handler> handlers, List<State> states, List<String> subtypes,
                    List<Discovered> classes, List<Advice> advice, List<Redirect> redirects, List<Code> code) {
    record Handler(String owner, String method, String mod, int order, ClassQuerySpec target,
                   MethodQuerySpec query, PatchSpec patch) {}
    record State(String handler, boolean enabled) {}
    record Discovered(String name, String mod, boolean game) {}
    record Advice(String key, boolean virtual, List<Integer> before, List<Integer> after, List<Integer> except) {}
    record Redirect(String key, List<Integer> handlers, PatchHandlerSpec.RedirectType type, boolean receiver,
                    DirectMethodHandleDesc.Kind kind, String owner, String name, String descriptor) {
        DirectMethodHandleDesc original() {
            return MethodHandleDesc.of(kind, ClassDesc.ofDescriptor(owner), name, descriptor);
        }
    }
    // Two empty arrays reserve a host and its site IDs without installing any bytecode.
    // Previously published v9 plans contain only nonempty outputs.
    record Code(String name, int loader, String source, byte[] inputHash, byte[] output) {
        boolean skipped() { return inputHash.length == 0 && output.length == 0; }
    }

    static String[] member(String key) {
        return key.split(" - ", 2)[0].split(":", 3);
    }

    void validate() throws IOException {
        // Even a standalone 1.1.2 installation has both types of sites in its startup tests.
        if (modLoader <= 0 || handlers.isEmpty() || advice.isEmpty() || redirects.isEmpty())
            throw new IOException("Incomplete PatchLib plan");
        var registered = new HashSet<String>();
        for (var state : states) {
            if (!registered.add(state.handler)) throw new IOException("Duplicate PatchLib state " + state.handler);
        }
        for (var h : handlers) {
            if (!registered.contains(h.owner)) throw new IOException("Missing PatchLib state " + h.owner);
        }
        var names = new HashSet<String>();
        for (var c : code) {
            if (c.name.isEmpty() || !names.add(c.name) || c.loader <= 0)
                throw new IOException("Invalid PatchLib host " + c.name);
            if (c.skipped()) continue;
            if (c.inputHash.length != 32 || c.output.length == 0 || !new ClassReader(c.output).getClassName().equals(c.name))
                throw new IOException("Invalid PatchLib bytecode for " + c.name);
        }
        var keys = new HashSet<String>();
        for (var site : advice) {
            checkKey(site.key, keys, names);
            if (site.before.isEmpty() && site.after.isEmpty() && site.except.isEmpty())
                throw new IOException("Empty PatchLib advice " + site.key);
            checkAdvice(site.before, AdviceSpec.AdviceType.BEFORE);
            checkAdvice(site.after, AdviceSpec.AdviceType.AFTER);
            checkAdvice(site.except, AdviceSpec.AdviceType.EXCEPT);
        }
        for (var site : redirects) {
            checkKey(site.key, keys, names);
            site.original();
            if (site.handlers.isEmpty() || !site.key.contains(" - " + site.type + " - "))
                throw new IOException("Invalid PatchLib redirect " + site.key);
            Class<?> expected = switch (site.type) {
                case METHOD_CALL -> RedirectMethodCallSpec.class;
                case CONSTRUCTOR_CALL -> RedirectConstructorCallSpec.class;
                case FIELD_READ -> RedirectFieldReadSpec.class;
                case FIELD_WRITE -> RedirectFieldWriteSpec.class;
            };
            for (int id : site.handlers) {
                if (!expected.isInstance(handlers.get(id).patch))
                    throw new IOException("Invalid PatchLib redirect handler " + id);
            }
        }
    }

    private static void checkKey(String key, Set<String> keys, Set<String> names) throws IOException {
        String[] parts = member(key);
        if (!keys.add(key) || parts.length != 3 || !names.contains(parts[0].replace('.', '/')))
            throw new IOException("Missing or ambiguous PatchLib site " + key);
    }

    private void checkAdvice(List<Integer> ids, AdviceSpec.AdviceType type) throws IOException {
        for (int id : ids) {
            if (!(handlers.get(id).patch instanceof AdviceSpec spec) || spec.adviceType() != type)
                throw new IOException("Invalid PatchLib " + type + " handler " + id);
        }
    }

    // The pinned ABI is a tree of records, lists, enums and primitives. Follow the declared
    // schema in both directions. No class names, constructors or reflective paths come from disk.
    private static final List<Class<? extends PatchSpec>> KINDS = List.of(AdviceSpec.class,
            RedirectConstructorCallSpec.class, RedirectMethodCallSpec.class,
            RedirectFieldReadSpec.class, RedirectFieldWriteSpec.class);

    private record Schema(RecordComponent[] fields, Constructor<?> constructor) {}
    private static final ClassValue<Schema> SCHEMAS = new ClassValue<>() {
        @Override protected Schema computeValue(Class<?> type) {
            var fields = type.getRecordComponents();
            try {
                return new Schema(fields, type.getDeclaredConstructor(
                        Arrays.stream(fields).map(RecordComponent::getType).toArray(Class<?>[]::new)));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Unsupported PatchLib record " + type, e);
            }
        }
    };

    byte[] encode(String fingerprint) throws IOException, ReflectiveOperationException {
        validate();
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeUTF(fingerprint);
        write(out, this);
        return bytes.toByteArray();
    }

    static PatchLibPlan decode(byte[] bytes, String fingerprint) throws IOException, ReflectiveOperationException {
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (!in.readUTF().equals(fingerprint)) throw new IOException("Wrong PatchLib profile");
        var plan = (PatchLibPlan) read(in, PatchLibPlan.class);
        if (in.available() != 0) throw new IOException("Trailing PatchLib data");
        plan.validate();
        return plan;
    }

    private static void write(DataOutputStream out, Object value) throws IOException, ReflectiveOperationException {
        switch (value) {
            case String s -> out.writeUTF(s);
            case Integer i -> out.writeInt(i);
            case Boolean b -> out.writeBoolean(b);
            case Enum<?> e -> out.writeUTF(e.name());
            case byte[] bytes -> {
                out.writeInt(bytes.length);
                out.write(bytes);
            }
            case List<?> list -> {
                out.writeInt(list.size());
                for (Object item : list) write(out, item);
            }
            case Record record -> {
                if (record instanceof PatchSpec) {
                    int kind = KINDS.indexOf(record.getClass());
                    if (kind < 0) throw new IOException("Unsupported PatchLib specification " + record.getClass());
                    out.writeByte(kind);
                }
                for (var field : SCHEMAS.get(record.getClass()).fields)
                    write(out, field.getAccessor().invoke(record));
            }
            default -> throw new IOException("Unexpected PatchLib value " + value.getClass());
        }
    }

    private static int size(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > in.available()) throw new IOException("Invalid PatchLib length " + n);
        return n;
    }

    private static Object read(DataInputStream in, Type type) throws IOException, ReflectiveOperationException {
        if (type == String.class) return in.readUTF();
        if (type == Integer.class || type == int.class) return in.readInt();
        if (type == boolean.class) return in.readBoolean();
        if (type == byte[].class) return in.readNBytes(size(in));
        if (type instanceof ParameterizedType list && list.getRawType() == List.class) {
            Type element = list.getActualTypeArguments()[0];
            var values = new ArrayList<>();
            for (int i = size(in); i > 0; i--) values.add(read(in, element));
            return List.copyOf(values);
        }
        Class<?> c = type == PatchSpec.class ? KINDS.get(in.readUnsignedByte()) : (Class<?>) type;
        if (c.isEnum()) {
            String name = in.readUTF();
            for (var item : c.getEnumConstants()) if (((Enum<?>) item).name().equals(name)) return item;
            throw new IOException("Unknown PatchLib enum value " + name);
        }
        var schema = SCHEMAS.get(c);
        Object[] args = new Object[schema.fields.length];
        for (int i = 0; i < args.length; i++) args[i] = read(in, schema.fields[i].getGenericType());
        return schema.constructor.newInstance(args);
    }
}
