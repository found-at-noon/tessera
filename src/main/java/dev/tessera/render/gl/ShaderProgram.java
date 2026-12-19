package dev.tessera.render.gl;

import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL30C.*;

public final class ShaderProgram implements AutoCloseable {
    private final int program;
    private final Map<String, Integer> uniforms = new HashMap<>();

    private static final String[] DEFAULT_ATTRIBUTES = {"aPos", "aUV", "aLight", "aColor"};

    public ShaderProgram(String vertexSource, String fragmentSource) {
        this(vertexSource, fragmentSource, DEFAULT_ATTRIBUTES);
    }

    public ShaderProgram(String vertexSource, String fragmentSource, String[] attributes) {
        int vs = compile(GL_VERTEX_SHADER, vertexSource);
        int fs = compile(GL_FRAGMENT_SHADER, fragmentSource);

        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        // GLSL 150 has no layout qualifiers; bind fixed attribute and output slots.
        for (int i = 0; i < attributes.length; i++) {
            glBindAttribLocation(program, i, attributes[i]);
        }
        glBindFragDataLocation(program, 0, "fragColor");
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            String log = glGetProgramInfoLog(program);
            glDeleteProgram(program);
            throw new IllegalStateException("Tessera shader link failed: " + log);
        }
        glDetachShader(program, vs);
        glDetachShader(program, fs);
        glDeleteShader(vs);
        glDeleteShader(fs);
    }

    private static int compile(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException("Tessera shader compile failed: " + log);
        }
        return shader;
    }

    public void use() {
        glUseProgram(program);
    }

    private int location(String name) {
        Integer location = uniforms.get(name);
        if (location == null) {
            location = glGetUniformLocation(program, name);
            uniforms.put(name, location);
        }
        return location;
    }

    public void setInt(String name, int value) {
        glUniform1i(location(name), value);
    }

    public void setFloat(String name, float value) {
        glUniform1f(location(name), value);
    }

    public void setVec3(String name, float x, float y, float z) {
        glUniform3f(location(name), x, y, z);
    }

    public void setVec3i(String name, int x, int y, int z) {
        glUniform3i(location(name), x, y, z);
    }

    public void setMat4(String name, float[] m) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer buf = stack.mallocFloat(16);
            buf.put(m).flip();
            glUniformMatrix4fv(location(name), false, buf);
        }
    }

    @Override
    public void close() {
        glDeleteProgram(program);
    }
}
