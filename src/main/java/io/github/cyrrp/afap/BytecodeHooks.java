package io.github.cyrrp.afap;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.util.Arrays;
import java.util.Objects;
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
    private static final String TITLE = "com/fs/starfarer/title/TitleScreenState";
    private static final String CODEX = "com/fs/starfarer/api/impl/codex/CodexDataV2";
    private static final String CAMPAIGN = "com/fs/starfarer/campaign/CampaignEngine";
    private static final String DISPLAY = "com/genir/renderer/bridge/commands/Display";
    private static final String SOUND = "com/genir/renderer/overrides/loading/SoundLoader";
    private static final String AL = "org/lwjgl/openal/AL10";
    private static final String GL = "org/lwjgl/opengl/";
    private static final Set<String> SHADERS = Set.of("glCreateProgram", "glCreateShader", "glShaderSource",
            "glCompileShader", "glAttachShader", "glDetachShader", "glDeleteShader", "glDeleteProgram",
            "glUseProgram", "glLinkProgram", "glBindAttribLocation", "glGetAttribLocation", "glGetUniformLocation",
            "glGetProgramResourceIndex", "glShaderStorageBlockBinding", "glUniform1i", "glUniform1f",
            "glUniform2f", "glUniform3f", "glUniform4f");

    private static final String FR = "com/genir/renderer/overrides/loading/";
    private static final String FAST_LOADER = FR + "FileLoaderFast";
    private static final String TEXTURE = "com/fs/graphics/TextureLoader";
    private static final String SETTINGS = "com/fs/starfarer/settings/StarfarerSettings$1";
    private static final String UTILS = "com/fs/starfarer/loading/LoadingUtils";
    private static final String JANINO = FR + "MultiThreadedJaninoClassLoader";
    private static final String LUNA = LunaTracker.LOADER.replace('.', '/');
    private static final Set<String> TEMPORARY = Set.of(FAST_LOADER, TEXTURE, SOUND, SETTINGS, UTILS, JANINO,
            JANINO + "$JavaSourceCompiler", LUNA);
    private Temporary temporary;
    private final boolean capture;
    private final boolean overlay;
    private volatile Set<String> frozen;

    BytecodeHooks(AfapAgent.Mode mode, Set<String> frozen) {
        this(mode, frozen, false);
    }

    BytecodeHooks(AfapAgent.Mode mode, Set<String> frozen, boolean overlay) {
        this.capture = mode == AfapAgent.Mode.CAPTURE;
        this.overlay = overlay && mode == AfapAgent.Mode.RESTORE;
        this.frozen = frozen;
    }

    void finishRestore() { frozen = Set.of(); }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!AfapAgent.isActive() || loader == null || loader == ClassLoader.getPlatformClassLoader() || name == null
                || name.startsWith(AGENT) || name.startsWith("org/objectweb/asm/")
                || name.startsWith("com/github/luben/zstd/")) return null;
        try {
            if (capture) LoaderRegistry.remember(loader, name, domain, bytes);
            if (name.startsWith("patchlib/")) return PatchLibBridge.hook(loader, name, bytes);
            boolean freeze = frozen.contains(name);
            if (overlay && name.equals(TITLE) && !freeze) return menuHook(bytes);
            boolean gpu = name.startsWith(GL) && switch (name.substring(GL.length())) {
                case "GL11", "GL30", "ARBFramebufferObject", "EXTFramebufferObject" -> true;
                case "GL15", "GL20", "GL43" -> capture;
                case "GL32" -> !capture;
                default -> false;
            };
            boolean display = !capture && name.equals(DISPLAY);
            boolean title = capture && name.equals(TITLE);
            boolean soundCandidate = name.startsWith("sound/");
            boolean instrument = display || title || gpu || name.equals(LOADER) || name.equals(capture ? SOUND : AL);
            if (!instrument && !freeze && !soundCandidate) return null;

            var reader = new ClassReader(bytes);
            ClassNode node = null;
            String soundMapField = null;
            if (instrument || soundCandidate) {
                node = new ClassNode();
                reader.accept(node, 0);
                if (soundCandidate) soundMapField = soundBufferMapField(node);
            }
            if (!instrument && soundMapField == null) {
                if (!freeze) return null;
                byte[] result = freezeOnly(reader);
                if (!AfapAgent.isActive() || !frozen.contains(name)) return null;
                if (result != null) AfapAgent.mutating();
                if (overlay && name.equals(TITLE)) {
                    byte[] hooked = menuHook(result == null ? bytes : result);
                    if (hooked != null) return hooked;
                }
                return result;
            }
            if (freeze) {
                node.methods.removeIf(m -> m.name.equals("<clinit>"));
                for (FieldNode field : node.fields) field.value = constant(field.desc, field.value);
            }
            if (title) hookCodex(node);
            for (MethodNode method : node.methods) {
                if (name.equals(LOADER) && method.name.equals("init") && method.desc.equals("(Ljava/util/Map;)V"))
                    gate(method);
                if (display && method.name.equals("create") && method.desc.equals("(Lorg/lwjgl/opengl/PixelFormat;)V"))
                    method.instructions.insert(call("AfapAgent", "prepare", "()V"));
                if (gpu) graphics(method);
                if (soundMapField != null || name.equals(SOUND) || name.equals(AL)) audio(name, method, soundMapField);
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

    // Delegate directly to ClassWriter so ASM can copy each unchanged method from the reader.
    private static byte[] freezeOnly(ClassReader reader) {
        var writer = new ClassWriter(reader, 0);
        var visitor = new ClassVisitor(ASM9, writer) {
            boolean changed;

            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                                       String[] exceptions) {
                if (!name.equals("<clinit>")) return super.visitMethod(access, name, desc, signature, exceptions);
                changed = true;
                return null;
            }

            @Override public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                Object fixed = constant(desc, value);
                if (!Objects.equals(value, fixed)) changed = true;
                return super.visitField(access, name, desc, signature, fixed);
            }
        };
        reader.accept(visitor, 0);
        return visitor.changed ? writer.toByteArray() : null;
    }

    // Keep the optional edit separate so even a failed rewrite preserves the frozen class.
    private static byte[] menuHook(byte[] bytes) {
        try {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            var render = node.methods.stream().filter(m -> m.name.equals("render") && m.desc.equals("(F)V"))
                    .findFirst().orElseThrow();
            atReturn(render, () -> {
                var code = new InsnList();
                code.add(call("AfapAgent", "menuRendered", "()V"));
                return code;
            });
            var writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        } catch (Throwable failure) {
            AfapAgent.overlayError(failure);
            AfapAgent.menuRendered();
            return null;
        }
    }

    // Retransformation reapplies the earlier FR/AFAP transformations without the startup caches.
    void installTemporary(Instrumentation inst) {
        temporary = new Temporary();
        inst.addTransformer(temporary, true);
    }

    void removeTemporary(Instrumentation inst) {
        if (temporary == null) return;
        inst.removeTransformer(temporary);
        temporary = null;
        var targets = Arrays.stream(inst.getAllLoadedClasses())
                .filter(c -> TEMPORARY.contains(c.getName().replace('.', '/')) && inst.isModifiableClass(c))
                .toArray(Class<?>[]::new);
        try {
            inst.retransformClasses(targets);
        } catch (UnmodifiableClassException | RuntimeException | LinkageError e) {
            AfapAgent.log("disabled startup hooks in place " + e);
        }
    }

    private static final class Temporary implements ClassFileTransformer {
        @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain,
                                          byte[] bytes) {
            if (name == null || !TEMPORARY.contains(name)) return null;
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
            for (var method : node.methods) {
                if (name.equals(LUNA) && method.name.equals("load") && method.desc.equals("()V")) {
                    method.instructions.insert(call("LunaTracker", "loading", "()V"));
                    atReturn(method, () -> {
                        var code = new InsnList();
                        code.add(new LdcInsnNode(Type.getObjectType(name)));
                        code.add(call("LunaTracker", "loaded", "(Ljava/lang/Class;)V"));
                        return code;
                    });
                }
                if (name.equals(JANINO) && method.name.equals("<init>")) {
                    atReturn(method, () -> {
                        var code = new InsnList();
                        code.add(new VarInsnNode(ALOAD, 0));
                        code.add(new FieldInsnNode(GETFIELD, name, "bytecodeCache", "Ljava/util/Map;"));
                        code.add(call("WarmCapture", "seed", "(Ljava/util/Map;)V"));
                        return code;
                    });
                }
                if (name.equals(FAST_LOADER) && method.name.equals("loadInputStream")
                        && method.desc.equals("(Ljava/lang/String;Ljava/lang/String;Z)Ljava/io/InputStream;")
                        && (method.access & ACC_STATIC) == 0) {
                    normalMapLookup(method);
                }
                if (name.equals(TEXTURE) && method.name.equals("loadTextureData")
                        && method.desc.equals("(Ljava/lang/String;Ljava/lang/String;)L" + FR + "textures/TextureData;"))
                    texture(method);
                if (name.equals(SOUND) && method.name.equals("loadOgg")) sound(method);
                if (name.equals(SETTINGS) && method.name.equals("loadJSON") && Type.getArgumentCount(method.desc) == 2)
                    json(method, true);
                if (name.equals(UTILS) && method.desc.equals("(Ljava/lang/String;)Lorg/json/JSONObject;"))
                    json(method, false);
                if (name.startsWith(JANINO) && method.name.equals("getBytecode")) {
                    for (var insn : method.instructions) {
                        if (insn instanceof MethodInsnNode get && get.owner.equals("java/util/Map") && get.name.equals("get")) {
                            var code = new InsnList();
                            code.add(new InsnNode(DUP));
                            code.add(new VarInsnNode(ALOAD, 1));
                            code.add(call("WarmCapture", "used", "(Ljava/lang/Object;Ljava/lang/String;)V"));
                            method.instructions.insert(get, code);
                            break;
                        }
                    }
                }
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            return writer.toByteArray();
        }
    }

    // A missing file throws inside the plural lookup, before FR filters by mod.
    private static void normalMapLookup(MethodNode method) {
        var body = method.instructions;
        for (var insn : body) {
            if (!(insn instanceof MethodInsnNode lookup) || !lookup.owner.equals(FAST_LOADER)
                    || !lookup.name.equals("loadInputStreams")
                    || !lookup.desc.equals("(Ljava/lang/String;)Ljava/util/List;")) continue;
            var start = new LabelNode();
            var end = new LabelNode();
            var handler = new LabelNode();
            body.insertBefore(lookup, start);
            body.insert(lookup, end);
            String exception = "java/lang/RuntimeException";
            method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, exception));
            body.add(handler);
            body.add(new FrameNode(F_NEW, 4, new Object[]{FAST_LOADER, "java/lang/String", "java/lang/String", INTEGER},
                    1, new Object[]{exception}));
            body.add(new VarInsnNode(ALOAD, 1));
            body.add(new VarInsnNode(ALOAD, 2));
            body.add(new VarInsnNode(ILOAD, 3));
            body.add(call("WarmCapture", "generatedNormal",
                    "(Ljava/lang/Throwable;Ljava/lang/String;Ljava/lang/String;Z)Ljava/io/InputStream;"));
            body.add(new InsnNode(ARETURN));
            return;
        }
    }

    private static void json(MethodNode method, boolean select) {
        var body = method.instructions;
        for (var insn : body.toArray()) {
            if (!(insn instanceof MethodInsnNode read) || !read.owner.equals(UTILS)) continue;
            if (select && read.desc.equals("(Ljava/lang/String;)Lorg/json/JSONObject;")) {
                var code = new InsnList();
                code.add(new InsnNode(DUP));
                boolean scoped = method.desc.startsWith("(Ljava/lang/String;Ljava/lang/String;");
                code.add(scoped ? new VarInsnNode(ALOAD, 2) : new InsnNode(ACONST_NULL));
                code.add(scoped ? new InsnNode(ICONST_1) : new VarInsnNode(ILOAD, 2));
                code.add(call("WarmCapture", "select", "(Ljava/lang/String;Ljava/lang/String;Z)V"));
                body.insertBefore(read, code);
            } else if (!select && read.desc.equals("(Ljava/lang/String;)Ljava/lang/String;")) {
                body.insertBefore(read, new LdcInsnNode(new Handle(H_INVOKESTATIC, UTILS, read.name, read.desc, false)));
                body.set(read, call("WarmCapture", "source",
                        "(Ljava/lang/String;Ljava/lang/invoke/MethodHandle;)Ljava/lang/String;"));
            }
        }
    }

    private static void sound(MethodNode method) {
        MethodInsnNode load = null;
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode invoke && invoke.owner.endsWith("$OggLoaderWrapperInterface")
                    && invoke.name.equals("load")) load = invoke;
            if (load == null || !(insn instanceof FieldInsnNode channels) || !channels.desc.equals("I")) continue;
            var code = new InsnList();
            code.add(new LdcInsnNode(new Handle(H_INVOKEINTERFACE, load.owner, load.name, load.desc, true)));
            code.add(new LdcInsnNode(channels.name));
            code.add(call("WarmCapture", "ogg", "(Ljava/lang/Object;Ljava/io/InputStream;Ljava/lang/invoke/MethodHandle;"
                    + "Ljava/lang/String;)Ljava/lang/Object;"));
            code.add(new TypeInsnNode(CHECKCAST, Type.getReturnType(load.desc).getInternalName()));
            method.instructions.insertBefore(load, code);
            method.instructions.remove(load);
            return;
        }
    }

    private static void texture(MethodNode method) {
        // FR's merged method has already tried DDS when it constructs the buffered PNG stream.
        var body = method.instructions;
        var type = Type.getReturnType(method.desc);
        FrameNode frame = null;
        for (var insn : body.toArray()) {
            if (insn instanceof FrameNode current) frame = current;
            if (frame != null && insn instanceof TypeInsnNode make && make.getOpcode() == NEW
                    && make.desc.equals("java/io/BufferedInputStream")) {
                var code = new InsnList();
                var miss = new LabelNode();
                code.add(new VarInsnNode(ALOAD, 4));
                code.add(new VarInsnNode(ALOAD, 1));
                code.add(new VarInsnNode(ALOAD, 2));
                code.add(new LdcInsnNode(type));
                code.add(call("WarmCapture", "png", "(Ljava/io/InputStream;Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/Class;)Ljava/io/InputStream;"));
                code.add(new InsnNode(DUP));
                code.add(new VarInsnNode(ASTORE, 4));
                code.add(call("WarmCapture", "hit", "(Ljava/io/InputStream;)Ljava/lang/Object;"));
                code.add(new InsnNode(DUP));
                code.add(new JumpInsnNode(IFNULL, miss));
                code.add(new TypeInsnNode(CHECKCAST, type.getInternalName()));
                code.add(new InsnNode(ARETURN));
                code.add(miss);
                code.add(new FrameNode(F_NEW, frame.local.size(), frame.local.toArray(),
                        1, new Object[]{"java/lang/Object"}));
                code.add(new InsnNode(POP));
                body.insertBefore(make, code);
            }
            if (insn instanceof MethodInsnNode analyze && analyze.name.equals("readAndAnalyzeImage")) {
                var code = new InsnList();
                code.add(new InsnNode(DUP));
                code.add(new VarInsnNode(ALOAD, 4));
                code.add(call("WarmCapture", "analyzed", "(Ljava/lang/Object;Ljava/io/InputStream;)V"));
                body.insert(analyze, code);
            }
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

    // RC8 and RC10 share the return with the already-initialized branch. Only
    // capture on the fall-through path, before that branch's target label.
    private static void hookCodex(ClassNode node) {
        var method = node.methods.stream().filter(m -> m.name.equals("init") && m.desc.equals("(Ljava/util/Map;)V"))
                .findFirst().orElseThrow();
        var code = Arrays.stream(method.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        int end = code.size() - 1;
        if (end < 4 || code.get(end).getOpcode() != RETURN
                || !(code.get(end - 1) instanceof FieldInsnNode flag) || flag.getOpcode() != PUTSTATIC
                || !flag.owner.equals(TITLE) || !flag.name.equals("initedCodex") || !flag.desc.equals("Z")
                || code.get(end - 2).getOpcode() != ICONST_1
                || !methodInsn(code.get(end - 3), CAMPAIGN, "resetInstance", "()V")
                || !methodInsn(code.get(end - 4), CODEX, "init", "()V"))
            throw new IllegalStateException("Unrecognized TitleScreenState.init Codex checkpoint");
        method.instructions.insert(flag, call("AfapAgent", "capture", "()V"));
    }

    // Locate the obfuscated sound manager's HashMap<String, Integer> buffer table structurally (works on RC8 and RC10).
    static String soundBufferMapField(ClassNode node) {
        String map = "java/util/HashMap";
        for (FieldNode field : node.fields) {
            if (!field.desc.equals("L" + map + ";") || (field.access & ACC_STATIC) != 0) continue;
            boolean init = false, match = false;
            for (MethodNode method : node.methods) {
                int state = 0;
                for (var insn : method.instructions) {
                    if (method.name.equals("<init>") && fieldInsn(insn, node.name, field, PUTFIELD)) init = true;
                    if (state == 0 && fieldInsn(insn, node.name, field, GETFIELD)) state = 1;
                    if (state == 1 && methodInsn(insn, map, "get", "(Ljava/lang/Object;)Ljava/lang/Object;")) state = 2;
                    if (state == 2 && methodInsn(insn, AL, "alGenBuffers", "(Ljava/nio/IntBuffer;)V")) state = 3;
                    if (state == 3 && methodInsn(insn, AL, "alBufferData", "(IILjava/nio/ByteBuffer;I)V")) state = 4;
                    if (state == 4 && fieldInsn(insn, node.name, field, GETFIELD)) state = 5;
                    if (state == 5 && methodInsn(insn, map, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
                        match = true;
                }
            }
            if (init && match) return field.name;
        }
        return null;
    }

    private static boolean fieldInsn(AbstractInsnNode insn, String owner, FieldNode field, int opcode) {
        return insn instanceof FieldInsnNode f && f.getOpcode() == opcode
                && f.owner.equals(owner) && f.name.equals(field.name) && f.desc.equals(field.desc);
    }

    private static boolean methodInsn(AbstractInsnNode insn, String owner, String name, String desc) {
        return insn instanceof MethodInsnNode m && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    private void audio(String owner, MethodNode method, String soundMapField) {
        if (soundMapField != null && method.name.equals("<init>")) {
            atReturn(method, () -> {
                var code = new InsnList();
                code.add(new VarInsnNode(ALOAD, 0));
                code.add(new FieldInsnNode(GETFIELD, owner, soundMapField, "Ljava/util/HashMap;"));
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
