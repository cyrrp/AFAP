package io.github.cyrrp.afap;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Set;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.GeneratorAdapter;
import org.objectweb.asm.tree.*;

import static org.objectweb.asm.Opcodes.*;

/** FR has already merged its loading methods when these hooks see the game classes. */
final class BytecodeHooks implements ClassFileTransformer {
    private static final String AGENT = "io/github/cyrrp/afap/";
    private static final String LOADER = "com/fs/starfarer/loading/ResourceLoaderState";
    private static final String DISPLAY = "com/genir/renderer/bridge/commands/Display";
    private static final String SOUND = "com/genir/renderer/overrides/loading/SoundLoader";
    private static final String AL = "org/lwjgl/openal/AL10";
    private static final String GL = "org/lwjgl/opengl/";
    private static final Set<String> SHADERS = Set.of("glCreateProgram", "glCreateShader", "glShaderSource",
            "glCompileShader", "glAttachShader", "glDetachShader", "glDeleteShader", "glDeleteProgram",
            "glUseProgram", "glLinkProgram", "glBindAttribLocation", "glGetAttribLocation", "glGetUniformLocation",
            "glGetProgramResourceIndex", "glShaderStorageBlockBinding", "glUniform1i", "glUniform1f",
            "glUniform2f", "glUniform3f", "glUniform4f");

    private final boolean capture;
    private volatile Set<String> frozen;

    BytecodeHooks(AfapAgent.Mode mode, Set<String> frozen) {
        this.capture = mode == AfapAgent.Mode.CAPTURE;
        this.frozen = frozen;
    }

    void finishRestore() { frozen = Set.of(); }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!AfapAgent.isActive() || loader == null || loader == ClassLoader.getPlatformClassLoader() || name == null
                || name.startsWith(AGENT) || name.startsWith("org/objectweb/asm/")
                || name.startsWith("com/github/luben/zstd/")) return null;
        try {
            if (capture) LoaderRegistry.remember(loader, name, bytes);
            boolean freeze = frozen.contains(name);
            boolean gpu = name.startsWith(GL) && switch (name.substring(GL.length())) {
                case "GL11", "GL30", "ARBFramebufferObject", "EXTFramebufferObject" -> true;
                case "GL15", "GL20", "GL43" -> capture;
                case "GL32" -> !capture;
                default -> false;
            };
            boolean display = !capture && name.equals(DISPLAY);
            if (!display && !freeze && !gpu && !name.equals(LOADER) && !name.equals("sound/new")
                    && !name.equals(capture ? SOUND : AL)) return null;

            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            if (freeze) {
                node.methods.removeIf(m -> m.name.equals("<clinit>"));
                for (FieldNode field : node.fields) field.value = constant(field.desc, field.value);
            }
            for (MethodNode method : node.methods) {
                if (name.equals(LOADER) && method.name.equals("init") && method.desc.equals("(Ljava/util/Map;)V"))
                    gate(method);
                if (display && method.name.equals("create") && method.desc.equals("(Lorg/lwjgl/opengl/PixelFormat;)V"))
                    method.instructions.insert(call("AfapAgent", "prepare", "()V"));
                if (gpu) graphics(method);
                if (name.equals("sound/new") || name.equals(SOUND) || name.equals(AL)) audio(name, method);
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            if (!AfapAgent.isActive() || freeze && !frozen.contains(name)) return null;
            if (freeze || !capture && name.equals(LOADER)) AfapAgent.mutating();
            return writer.toByteArray();
        } catch (Throwable failure) {
            AfapAgent.failed(new IllegalStateException("Hooking " + name, failure));
            return null;
        }
    }

    private static Object constant(String descriptor, Object value) {
        return switch (value) {
            case null -> null;
            case Integer i -> switch (descriptor) {
                case "F" -> i.floatValue();
                case "I", "Z", "B", "S", "C" -> i;
                default -> null;
            };
            case Float _ -> descriptor.equals("F") ? value : null;
            case Double _ -> descriptor.equals("D") ? value : null;
            case Long _ -> descriptor.equals("J") ? value : null;
            case String _ -> descriptor.equals("Ljava/lang/String;") ? value : null;
            default -> null;
        };
    }

    private static MethodInsnNode call(String owner, String name, String descriptor) {
        return new MethodInsnNode(INVOKESTATIC, AGENT + owner, name, descriptor, false);
    }

    private static void atReturn(MethodNode method, java.util.function.Supplier<InsnList> hook) {
        for (var insn : method.instructions.toArray())
            if (insn.getOpcode() == RETURN || insn.getOpcode() == IRETURN)
                method.instructions.insertBefore(insn, hook.get());
    }

    private void gate(MethodNode method) {
        if (capture) {
            method.instructions.insert(call("AfapAgent", "begin", "()V"));
            atReturn(method, () -> {
                var code = new InsnList();
                code.add(call("AfapAgent", "capture", "()V"));
                return code;
            });
        } else {
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables = null;
            method.visibleLocalVariableAnnotations = null;
            method.invisibleLocalVariableAnnotations = null;
            method.instructions.add(call("AfapAgent", "restore", "()V"));
            method.instructions.add(new InsnNode(RETURN));
        }
    }

    private void audio(String owner, MethodNode method) {
        if (owner.equals("sound/new") && method.name.equals("<init>")) {
            atReturn(method, () -> {
                var code = new InsnList();
                code.add(new VarInsnNode(ALOAD, 0));
                code.add(new FieldInsnNode(GETFIELD, owner, "for", "Ljava/util/HashMap;"));
                code.add(call("AudioSnapshot", "register", "(Ljava/util/Map;)V"));
                return code;
            });
        }
        if (capture) {
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode upload && upload.owner.equals(AL) && upload.name.equals("alBufferData")
                        && upload.desc.equals("(IILjava/nio/ByteBuffer;I)V")) {
                    upload.owner = AGENT + "AudioSnapshot";
                    upload.name = "upload";
                }
            }
        } else if (method.name.equals("alSourcei") && method.desc.equals("(III)V")) {
            var code = new InsnList();
            code.add(new VarInsnNode(ILOAD, 1));
            code.add(new VarInsnNode(ILOAD, 2));
            code.add(call("AudioSnapshot", "bind", "(II)V"));
            method.instructions.insert(code);
        } else if (method.name.equals("alGetBufferi") && method.desc.equals("(II)I")) {
            atReturn(method, () -> {
                var code = new InsnList();
                code.add(new VarInsnNode(ILOAD, 0));
                code.add(new VarInsnNode(ILOAD, 1));
                code.add(call("AudioSnapshot", "metadata", "(III)I"));
                return code;
            });
        }
    }

    private void graphics(MethodNode method) {
        String name = method.name;
        if (capture && SHADERS.contains(name)) {
            for (var insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.name.startsWith("ngl")) {
                    atReturn(method, () -> shader(method));
                    break;
                }
            }
        } else if (name.equals("glDeleteTextures")) {
            atReturn(method, () -> {
                var code = new InsnList();
                code.add(new VarInsnNode(method.desc.equals("(I)V") ? ILOAD : ALOAD, 0));
                code.add(call("GpuSnapshot", "delete", method.desc));
                return code;
            });
        } else if (!capture && name.startsWith("glFramebufferTexture")) {
            var code = new InsnList();
            int slot = method.desc.equals("(IIII)V") || name.contains("Layer") ? 2 : 3;
            code.add(new VarInsnNode(ILOAD, slot));
            code.add(call("GpuSnapshot", "touch", "(I)V"));
            method.instructions.insert(code);
        } else if (capture || name.equals("glBindTexture")) {
            int kind = switch (name) {
                case "glBindTexture" -> 0;
                case "glBindBuffer" -> 0x8892;
                case "glBindVertexArray" -> 0x8074;
                case "glBindRenderbuffer", "glBindRenderbufferEXT" -> 0x8D41;
                case "glBindFramebuffer", "glBindFramebufferEXT" -> 0x8D40;
                default -> -1;
            };
            if (kind >= 0) atReturn(method, () -> {
                var code = new InsnList();
                code.add(kind == 0 ? new VarInsnNode(ILOAD, 0) : new LdcInsnNode(kind));
                code.add(new VarInsnNode(ILOAD, method.desc.equals("(I)V") ? 0 : 1));
                code.add(call("GpuSnapshot", capture ? "track" : "bind", "(II)V"));
                return code;
            });
        }
    }

    private static InsnList shader(MethodNode method) {
        var node = new MethodNode();
        var code = new GeneratorAdapter(node, method.access, method.name, method.desc);
        if (Type.getReturnType(method.desc) == Type.INT_TYPE) code.dup();
        else code.push(0);
        code.push(method.name);
        code.loadArgArray();
        node.instructions.add(call("GpuSnapshot", "record", "(ILjava/lang/String;[Ljava/lang/Object;)V"));
        return node.instructions;
    }
}
