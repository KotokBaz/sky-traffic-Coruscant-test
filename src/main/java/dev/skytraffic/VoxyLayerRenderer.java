package dev.skytraffic;

import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL15C.*;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.opengl.GL30C.*;

/**
 * Optional Voxy bridge. Voxy composites its LOD depth into the active terrain
 * target before renderOpaque returns. This renderer draws into that same target,
 * so the normal depth test lets distant terrain occlude traffic.
 */
public final class VoxyLayerRenderer {
    private static final Logger LOGGER = SkyTrafficClient.LOGGER;
    private static final double MAX_DISTANCE = 8192.0;
    private static final double FAR_LOD_DISTANCE_SQ = 512.0 * 512.0;
    private static final float[] SHIP_COLOR = {0.78F, 0.84F, 0.92F, 1.0F};
    private static final Map<String, GpuMesh> MESHES = new HashMap<>();

    private static int program;
    private static int mvpLocation;
    private static int colorLocation;
    private static boolean failed;
    private static volatile long lastHookNanos;

    private VoxyLayerRenderer() { }

    public static boolean isActive() {
        return System.nanoTime() - lastHookNanos < 1_000_000_000L;
    }

    public static void render(Object viewport) {
        if (failed || viewport == null) return;
        TrafficAssets assets = TrafficRenderer.assets();
        if (assets == null || assets.lanes().isEmpty()) return;
        lastHookNanos = System.nanoTime();

        try {
            Matrix4f projection = (Matrix4f) field(viewport, "projection");
            Matrix4f modelView = (Matrix4f) field(viewport, "modelView");
            double cameraX = ((Number) field(viewport, "cameraX")).doubleValue();
            double cameraY = ((Number) field(viewport, "cameraY")).doubleValue();
            double cameraZ = ((Number) field(viewport, "cameraZ")).doubleValue();
            draw(assets, projection, modelView, cameraX, cameraY, cameraZ);
        } catch (Throwable error) {
            failed = true;
            LOGGER.error("Sky Traffic Voxy layer disabled after an error", error);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getField(name);
        return field.get(owner);
    }

    private static void draw(TrafficAssets assets, Matrix4f projection, Matrix4f modelView,
                             double cameraX, double cameraY, double cameraZ) {
        ensureProgram();

        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldArrayBuffer = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int oldDepthFunc = glGetInteger(GL_DEPTH_FUNC);
        boolean oldDepthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean depthWasEnabled = glIsEnabled(GL_DEPTH_TEST);
        boolean cullWasEnabled = glIsEnabled(GL_CULL_FACE);
        boolean blendWasEnabled = glIsEnabled(GL_BLEND);

        try {
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(GL_LEQUAL);
            glDepthMask(true);
            glDisable(GL_CULL_FACE);
            glDisable(GL_BLEND);
            glUseProgram(program);
            glUniform4f(colorLocation, SHIP_COLOR[0], SHIP_COLOR[1], SHIP_COLOR[2], SHIP_COLOR[3]);

            double time = TrafficRenderer.renderTime();
            for (Lane lane : assets.lanes()) {
                for (int i = 0; i < lane.shipCount(); i++) {
                    TrafficSim.Ship ship = TrafficSim.compute(lane, i, time, assets.speedBlocksPerTick());
                    if (ship.scale() <= 0.001) continue;

                    double dx = ship.x() - cameraX;
                    double dy = ship.y() - cameraY;
                    double dz = ship.z() - cameraZ;
                    double distanceSq = dx * dx + dy * dy + dz * dz;
                    if (distanceSq > MAX_DISTANCE * MAX_DISTANCE) continue;

                    TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
                    boolean farLod = distanceSq > FAR_LOD_DISTANCE_SQ
                            && model.id().equals("ship_01") && !model.lodFar().isEmpty();
                    GpuMesh mesh = mesh(model, farLod);
                    if (mesh.vertexCount() == 0) continue;

                    Matrix4f mvp = new Matrix4f(projection)
                            .mul(modelView)
                            .translate((float) dx, (float) dy, (float) dz)
                            .rotateY((float) (-Math.PI / 2.0))
                            .scale((float) ship.scale())
                            .translate((float) (-model.sizeX() / 2.0), (float) (-model.sizeY() / 2.0), (float) (-model.sizeZ() / 2.0));

                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        FloatBuffer matrix = mvp.get(stack.mallocFloat(16));
                        glUniformMatrix4fv(mvpLocation, false, matrix);
                    }
                    glBindVertexArray(mesh.vao());
                    glDrawArrays(GL_TRIANGLES, 0, mesh.vertexCount());
                }
            }
        } finally {
            glDepthFunc(oldDepthFunc);
            glDepthMask(oldDepthMask);
            if (depthWasEnabled) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            if (cullWasEnabled) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            if (blendWasEnabled) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            glUseProgram(oldProgram);
            glBindVertexArray(oldVao);
            glBindBuffer(GL_ARRAY_BUFFER, oldArrayBuffer);
        }
    }

    private static void ensureProgram() {
        if (program != 0) return;
        String vertexSource = """
                #version 330 core
                layout(location = 0) in vec3 aPosition;
                uniform mat4 uMvp;
                void main() {
                    gl_Position = uMvp * vec4(aPosition, 1.0);
                }
                """;
        String fragmentSource = """
                #version 330 core
                uniform vec4 uColor;
                out vec4 fragColor;
                void main() {
                    fragColor = uColor;
                }
                """;
        int vertex = compileShader(GL_VERTEX_SHADER, vertexSource);
        int fragment = compileShader(GL_FRAGMENT_SHADER, fragmentSource);
        int linked = glCreateProgram();
        glAttachShader(linked, vertex);
        glAttachShader(linked, fragment);
        glLinkProgram(linked);
        if (glGetProgrami(linked, GL_LINK_STATUS) == GL_FALSE) {
            String log = glGetProgramInfoLog(linked);
            glDeleteProgram(linked);
            glDeleteShader(vertex);
            glDeleteShader(fragment);
            throw new IllegalStateException("Voxy traffic shader link failed: " + log);
        }
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        program = linked;
        mvpLocation = glGetUniformLocation(program, "uMvp");
        colorLocation = glGetUniformLocation(program, "uColor");
        LOGGER.info("Sky Traffic Voxy depth-tested layer initialized");
    }

    private static int compileShader(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException("Voxy traffic shader compile failed: " + log);
        }
        return shader;
    }

    private static GpuMesh mesh(TrafficAssets.ShipModel model, boolean farLod) {
        String key = model.id() + (farLod ? ":far" : ":near");
        return MESHES.computeIfAbsent(key, ignored -> upload(farLod ? model.lodFar() : model.cubes()));
    }

    private static GpuMesh upload(List<TrafficAssets.ModelCube> cubes) {
        FloatBuilder vertices = new FloatBuilder();
        for (TrafficAssets.ModelCube cube : cubes) {
            float x0 = cube.x0(), y0 = cube.y0(), z0 = cube.z0();
            float x1 = cube.x1(), y1 = cube.y1(), z1 = cube.z1();
            Set<String> faces = cube.faces();
            if (faces.contains("west")) face(vertices, x0,y0,z0, x0,y0,z1, x0,y1,z1, x0,y1,z0);
            if (faces.contains("east")) face(vertices, x1,y0,z1, x1,y0,z0, x1,y1,z0, x1,y1,z1);
            if (faces.contains("down")) face(vertices, x0,y0,z1, x0,y0,z0, x1,y0,z0, x1,y0,z1);
            if (faces.contains("up")) face(vertices, x0,y1,z0, x0,y1,z1, x1,y1,z1, x1,y1,z0);
            if (faces.contains("north")) face(vertices, x1,y0,z0, x0,y0,z0, x0,y1,z0, x1,y1,z0);
            if (faces.contains("south")) face(vertices, x0,y0,z1, x1,y0,z1, x1,y1,z1, x0,y1,z1);
        }

        float[] data = vertices.toArray();
        int vao = glGenVertexArrays();
        int vbo = glGenBuffers();
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferData(GL_ARRAY_BUFFER, data, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 3 * Float.BYTES, 0L);
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        return new GpuMesh(vao, vbo, data.length / 3);
    }

    private static void face(FloatBuilder out,
                             float ax, float ay, float az,
                             float bx, float by, float bz,
                             float cx, float cy, float cz,
                             float dx, float dy, float dz) {
        out.add(ax,ay,az); out.add(bx,by,bz); out.add(cx,cy,cz);
        out.add(ax,ay,az); out.add(cx,cy,cz); out.add(dx,dy,dz);
    }

    private record GpuMesh(int vao, int vbo, int vertexCount) { }

    private static final class FloatBuilder {
        private float[] values = new float[4096];
        private int size;

        void add(float x, float y, float z) {
            ensure(3);
            values[size++] = x;
            values[size++] = y;
            values[size++] = z;
        }

        private void ensure(int count) {
            if (size + count > values.length) {
                values = java.util.Arrays.copyOf(values, Math.max(values.length * 2, size + count));
            }
        }

        float[] toArray() {
            return java.util.Arrays.copyOf(values, size);
        }
    }
}
