package me.cortex.voxy.client.core.gl.shader;

import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlDebug;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.ThreadUtils;
import me.cortex.voxy.common.util.TrackedObject;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.lwjgl.opengl.GL20.glDeleteProgram;
import static org.lwjgl.opengl.GL20.glUseProgram;

public class Shader extends TrackedObject {
    private final int id;
    Shader(int program) {
        id = program;
    }

    public int id() {
        return this.id;
    }

    public void bind() {
        glUseProgram(this.id);
    }

    public void free() {
        super.free0();
        glDeleteProgram(this.id);
    }


    public Shader name(String name) {
        return GlDebug.name(name, this);
    }


    public static Builder<Shader> make(IShaderProcessor... processor) {
        return makeInternal((a,b)->new Shader(b), processor);
    }

    public static Builder<AutoBindingShader> makeAuto(IShaderProcessor... processor) {
        return makeInternal(AutoBindingShader::new, processor);
    }



    static <T extends Shader> Builder<T> makeInternal(Builder.IShaderObjectConstructor<T> constructor, IShaderProcessor[] processors) {
        List<IShaderProcessor> aa = new ArrayList<>(List.of(processors));
        Collections.reverse(aa);
        IShaderProcessor applicator = (type,source)->source;
        for (IShaderProcessor processor : processors) {
            IShaderProcessor finalApplicator = applicator;
            applicator = (type, source) -> finalApplicator.process(type, processor.process(type, source));
        }
        return new Builder<>(constructor, applicator);
    }

    public static class Builder <T extends Shader> {
        protected interface IShaderObjectConstructor <J extends Shader> {
            J make(Builder<J> builder, int program);
        }
        final Map<String, String> defines = new HashMap<>();
        final Map<String, String> replacements = new LinkedHashMap<>();
        private final Map<ShaderType, String> sources = new HashMap<>();
        private final IShaderProcessor processor;
        private final IShaderObjectConstructor<T> constructor;
        private Builder(IShaderObjectConstructor<T> constructor, IShaderProcessor processor) {
            this.constructor = constructor;
            this.processor = processor;
        }

        public Builder<T> clone() {
            var clone = new Builder<>(this.constructor, this.processor);
            clone.defines.putAll(this.defines);
            clone.sources.putAll(this.sources);
            clone.replacements.putAll(this.replacements);
            return clone;
        }

        public Builder<T> define(String name) {
            this.defines.put(name, "");
            return this;
        }

        //Useful for inline setting (such as debug)
        public Builder<T> defineIf(String name, boolean condition) {
            if (condition) {
                this.defines.put(name, "");
            }
            return this;
        }

        public Builder<T> defineIf(String name, boolean condition, int value) {
            if (condition) {
                this.defines.put(name, Integer.toString(value));
            }
            return this;
        }

        public Builder<T> define(String name, int value) {
            this.defines.put(name, Integer.toString(value));
            return this;
        }

        public Builder<T> define(String name, float value) {
            this.defines.put(name, Float.toString(value)+"f");
            return this;
        }

        public Builder<T> define(String name, String value) {
            this.defines.put(name, value);
            return this;
        }

        public Builder<T> replace(String value, String replacement) {
            this.replacements.put(value, replacement);
            return this;
        }

        public Builder<T> add(ShaderType type, String id) {
            this.addSource(type, ShaderLoader.parse(id));
            return this;
        }

        public Builder<T> addSource(ShaderType type, String source) {
            this.sources.put(type, this.processor.process(type, source));
            return this;
        }

        public Builder<T> apply(Consumer<Builder<T>> applyer) {
            applyer.accept(this);
            return this;
        }


        private int compileToProgram() {
            int program = GL20C.glCreateProgram();
            int[] shaders = new int[this.sources.size()];
            {
                String defs = this.defines.entrySet().stream().map(a->"#define " + a.getKey() + " " + a.getValue() + "\n").collect(Collectors.joining());
                int i = 0;
                for (var entry : this.sources.entrySet()) {
                    String src = entry.getValue();

                    //Inject defines
                    src = src.substring(0, src.indexOf('\n')+1) +
                            defs
                            + src.substring(src.indexOf('\n')+1);

                    for (var replacement : this.replacements.entrySet()) {
                        src = src.replace(replacement.getKey(), replacement.getValue());
                    }

                    shaders[i++] = createShader(entry.getKey(), src);
                }
            }

            for (int i : shaders) {
                GL20C.glAttachShader(program, i);
            }
            GL20C.glLinkProgram(program);
            for (int i : shaders) {
                GL20C.glDetachShader(program, i);
                GL20C.glDeleteShader(i);
            }
            printProgramLinkLog(program);
            verifyProgramLinked(program);
            return program;
        }

        public T compile() {
            this.defineIf("IS_INTEL", Capabilities.INSTANCE.isIntel);
            this.defineIf("IS_WINDOWS", ThreadUtils.isWindows);
            return this.constructor.make(this, this.compileToProgram());
        }

        private static void printProgramLinkLog(int program) {
            String log = GL20C.glGetProgramInfoLog(program);

            if (!log.isEmpty()) {
                Logger.error(log);
            }
        }

        private static void verifyProgramLinked(int program) {
            int result = GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS);

            if (result != GL20C.GL_TRUE) {
                throw new RuntimeException("Shader program linking failed, see log for details");
            }
        }

        private static int createShader(ShaderType type, String src) {
            String attemptSrc = src;
            // Self-healing pass for shaderpack patch assembly: a shaderpack's Voxy/DH program
            // gets its uniform list preprocessed per MC_VERSION, but the included library code
            // may still reference an identifier whose declaration was version-gated away
            // (measured: ComplementaryUnbound 5.10.1 on MC 26.3 -- volumetricLight.glsl uses
            // inIceCaves inside the SULFUR_CAVE_FOG block, while uniforms.glsl only declares it
            // for MC >= 26.4, and the LOD assembly does not include uniforms.glsl at all).
            // The driver names the exact identifier; supplying a zero-initialised global for it
            // is exactly what the pack's own fallback does, and only this patch program is
            // affected. Bounded to a few identifiers and two attempts.
            for (int attempt = 0; attempt < 2; attempt++) {
                int shader = GL20C.glCreateShader(type.gl);
                {//https://github.com/CaffeineMC/sodium/blob/fc42a7b19836c98a35df46e63303608de0587ab6/src/main/java/me/jellysquid/mods/sodium/client/gl/shader/ShaderWorkarounds.java
                    long ptr = MemoryUtil.memAddress(MemoryUtil.memUTF8(attemptSrc, true));
                    try (var stack = MemoryStack.stackPush()) {
                        GL20C.nglShaderSource(shader, 1, stack.pointers(ptr).address0(), 0);
                    }
                    MemoryUtil.nmemFree(ptr);
                }
                GL20C.glCompileShader(shader);
                String log = GL20C.glGetShaderInfoLog(shader);

                if (!log.isEmpty()) {
                    Logger.warn(log);
                }

                int result = GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS);

                if (result == GL20C.GL_TRUE) {
                    return shader;
                }

                GL20C.glDeleteShader(shader);

                // Collect "'X' : undeclared identifier" names and inject zero-initialised globals.
                java.util.LinkedHashSet<String> undeclared = new java.util.LinkedHashSet<>();
                java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("'([A-Za-z_][A-Za-z0-9_]*)'\\s*:\\s*undeclared identifier")
                    .matcher(log);
                while (m.find() && undeclared.size() < 16) {
                    undeclared.add(m.group(1));
                }
                if (undeclared.isEmpty() || attempt == 1) {
                    try {
                        Files.writeString(Path.of("SHADER_DUMP.txt"), attemptSrc);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    throw new RuntimeException("Shader compilation failed of type " + type.name() + ", see log for details, dumped shader");
                }

                StringBuilder inject = new StringBuilder();
                for (String name : undeclared) {
                    inject.append("float ").append(name).append(" = 0.0;\n");
                }
                Logger.warn("Injecting declarations for undeclared identifiers "
                    + undeclared + " and retrying the " + type.name() + " shader");
                // Insert right after the #version line so the declarations precede all user code.
                int vIdx = attemptSrc.indexOf('\n');
                attemptSrc = vIdx == -1
                    ? inject + attemptSrc
                    : attemptSrc.substring(0, vIdx + 1) + inject + attemptSrc.substring(vIdx + 1);
            }
            throw new IllegalStateException("unreachable");
        }
    }
}
