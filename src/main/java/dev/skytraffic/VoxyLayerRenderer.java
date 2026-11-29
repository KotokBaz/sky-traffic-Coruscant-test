package dev.skytraffic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL13C.*;
import static org.lwjgl.opengl.GL14C.*;
import static org.lwjgl.opengl.GL15C.*;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33C.*;

/** Optional Voxy bridge for drawing the same client-side traffic entities. */
public final class VoxyLayerRenderer {
    private static final Logger LOGGER = SkyTrafficClient.LOGGER;
    private static final double MAX_DISTANCE = 8192.0;
    private static final double VANILLA_HANDOFF_DISTANCE = 384.0;
    private static final float[] SHIP_COLOR = {1.0F, 1.0F, 1.0F, 1.0F};
    private static final double FAR_LOD_DISTANCE = 1800.0;
    private static final Map<String, GpuMesh> MESHES = new HashMap<>();

    private static int program;
    private static int mvpLocation;
    private static int colorLocation;
    private static int sceneDepthLocation;
    private static int viewportOriginLocation;
    private static int viewportSizeLocation;
    private static int depthCompareLocation;
    private static int farClipModeLocation;
    private static int atlasSamplerLocation;
    private static int depthSampler;
    private static volatile long retryAfterNanos;
    private static int consecutiveFailures;
    private static int shadowProgram;
    private static int shadowMvpLocation;
    private static boolean hookLogged;
    private static boolean depthWarningLogged;
    private static volatile long lastSuccessfulRenderNanos;

    private VoxyLayerRenderer() { }

    public static boolean isActive() {
        return System.nanoTime() - lastSuccessfulRenderNanos < 1_000_000_000L;
    }

    /** Called after Voxy has composited its colour and depth into the destination framebuffer. */
    public static void render(Object voxySystem, Object viewport, int sourceDepthTexture) {
        if (viewport == null || voxySystem == null || System.nanoTime() < retryAfterNanos) return;
        TrafficAssets assets = TrafficRenderer.assets();
        List<TrafficSim.Ship> ships = TrafficRenderer.frameShips();
        if (!hookLogged) {
            hookLogged = true;
            long distantCandidates = ships.stream().filter(ship -> {
                double dx = ship.x(), dy = ship.y(), dz = ship.z();
                return dx * dx + dy * dy + dz * dz > VANILLA_HANDOFF_DISTANCE * VANILLA_HANDOFF_DISTANCE;
            }).count();
            LOGGER.info("Sky Traffic: Voxy renderOpaque hook reached; assetsLoaded={}, trafficShips={}, distantCandidates={}",
                    assets != null, ships.size(), distantCandidates);
        }
        if (assets == null || ships.isEmpty()) return;

        try {
            Matrix4f projection = (Matrix4f) field(viewport, "projection");
            Matrix4f modelView = (Matrix4f) field(viewport, "modelView");
            double cameraX = ((Number) field(viewport, "cameraX")).doubleValue();
            double cameraY = ((Number) field(viewport, "cameraY")).doubleValue();
            double cameraZ = ((Number) field(viewport, "cameraZ")).doubleValue();

            int depthCompare = readDepthCompare(voxySystem);
            if (depthCompare == 0) {
                if (!depthWarningLogged) {
                    depthWarningLogged = true;
                    LOGGER.error("Sky Traffic: could not determine Voxy depth mode; skipping distant ships rather than drawing them through terrain");
                }
                return;
            }
            int sceneDepthTexture = readSceneDepthTexture(voxySystem, sourceDepthTexture);
            if (sceneDepthTexture == 0) return;
            int farClipMode = readFarClipMode(voxySystem, depthCompare);
            draw(assets, ships, projection, modelView, cameraX, cameraY, cameraZ,
                    depthCompare, farClipMode, sceneDepthTexture);
            lastSuccessfulRenderNanos = System.nanoTime();
            consecutiveFailures = 0;
            retryAfterNanos = 0L;
        } catch (Throwable error) {
            consecutiveFailures++;
            retryAfterNanos = System.nanoTime() + 5_000_000_000L;
            LOGGER.error("Sky Traffic Voxy render attempt failed ({} consecutive); will retry in 5 seconds",
                    consecutiveFailures, error);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Class<?> type = owner.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static int readDepthCompare(Object voxySystem) {
        try {
            Object properties = field(voxySystem, "properties");
            Method compareMethod;
            try {
                compareMethod = properties.getClass().getMethod("closerEqualDepthCompare");
            } catch (NoSuchMethodException ignored) {
                compareMethod = properties.getClass().getDeclaredMethod("closerEqualDepthCompare");
                compareMethod.setAccessible(true);
            }
            int compare = ((Number) compareMethod.invoke(properties)).intValue();
            return compare == GL_LEQUAL || compare == GL_GEQUAL ? compare : 0;
        } catch (ReflectiveOperationException | RuntimeException error) {
            LOGGER.warn("Could not read Voxy depth mode; distant ships will be skipped to preserve terrain occlusion", error);
            return 0;
        }
    }


    /**
     * 0 = conventional depth (far clip at +w), 1 = reverse-Z with -1..1 clip
     * space (far clip at -w), 2 = reverse-Z with 0..1 clip space (far at 0).
     */
    private static int readFarClipMode(Object voxySystem, int depthCompare) {
        try {
            Object properties = field(voxySystem, "properties");
            boolean reverseZ = invokeBoolean(properties, "isReverseZ");
            boolean zeroToOne = invokeBoolean(properties, "isZero2One");
            return reverseZ ? (zeroToOne ? 2 : 1) : 0;
        } catch (ReflectiveOperationException | RuntimeException error) {
            // The depth comparison function is a reliable reverse-Z fallback.
            return depthCompare == GL_GEQUAL ? 1 : 0;
        }
    }

    private static boolean invokeBoolean(Object owner, String methodName) throws ReflectiveOperationException {
        Method method;
        try {
            method = owner.getClass().getMethod(methodName);
        } catch (NoSuchMethodException ignored) {
            method = owner.getClass().getDeclaredMethod(methodName);
            method.setAccessible(true);
        }
        return (Boolean) method.invoke(owner);
    }

    /**
     * Voxy may composite its colour without copying its depth into Minecraft's
     * destination framebuffer (notably with Iris shader packs). Read the depth
     * attachment owned by Voxy's active pipeline so both Voxy terrain and
     * vanilla terrain occlude traffic consistently.
     */
    private static int readSceneDepthTexture(Object voxySystem, int fallbackTexture) {
        try {
            Object pipeline = field(voxySystem, "pipeline");
            Object depthFramebuffer;
            try {
                depthFramebuffer = field(pipeline, "fbTranslucent");
            } catch (NoSuchFieldException ignored) {
                depthFramebuffer = field(pipeline, "fb");
            }
            Method getDepthTex = depthFramebuffer.getClass().getMethod("getDepthTex");
            Object texture = getDepthTex.invoke(depthFramebuffer);
            int id = ((Number) field(texture, "id")).intValue();
            return id != 0 ? id : fallbackTexture;
        } catch (ReflectiveOperationException | RuntimeException error) {
            LOGGER.warn("Could not access Voxy pipeline depth texture; falling back to vanilla scene depth", error);
            return fallbackTexture;
        }
    }

    private static void draw(TrafficAssets assets, List<TrafficSim.Ship> ships,
                             Matrix4f projection, Matrix4f modelView,
                             double cameraX, double cameraY, double cameraZ,
                             int depthCompare, int farClipMode, int sceneDepthTexture) {
        ensureProgram();

        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldArrayBuffer = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int oldDepthFunc = glGetInteger(GL_DEPTH_FUNC);
        int oldFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean oldDepthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean depthWasEnabled = glIsEnabled(GL_DEPTH_TEST);
        boolean cullWasEnabled = glIsEnabled(GL_CULL_FACE);
        boolean blendWasEnabled = glIsEnabled(GL_BLEND);
        int oldBlendSrcRgb = glGetInteger(GL_BLEND_SRC_RGB);
        int oldBlendDstRgb = glGetInteger(GL_BLEND_DST_RGB);
        int oldBlendSrcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA);
        int oldBlendDstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
        int oldActiveTexture = glGetInteger(GL_ACTIVE_TEXTURE);
        int oldTexture0;
        int oldSampler0;
        int oldTexture1;
        int oldSampler1;
        int[] oldViewport = new int[4];
        int[] oldScissorBox = new int[4];
        glGetIntegerv(GL_VIEWPORT, oldViewport);
        glGetIntegerv(GL_SCISSOR_BOX, oldScissorBox);
        boolean scissorWasEnabled = glIsEnabled(GL_SCISSOR_TEST);
        glActiveTexture(GL_TEXTURE0);
        oldTexture0 = glGetInteger(GL_TEXTURE_BINDING_2D);
        oldSampler0 = glGetIntegeri(GL_SAMPLER_BINDING, 0);
        glActiveTexture(GL_TEXTURE1);
        oldTexture1 = glGetInteger(GL_TEXTURE_BINDING_2D);
        oldSampler1 = glGetIntegeri(GL_SAMPLER_BINDING, 1);

        try {
            // A shader pack or Voxy pass may leave a restricted scissor region.
            // Traffic uses the full viewport and performs its own scene-depth test.
            glDisable(GL_SCISSOR_TEST);
            // Sample Voxy's own depth for world occlusion, while using the
            // destination depth buffer to correctly sort ships against each other.
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(depthCompare);
            glDepthMask(true);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, sceneDepthTexture);
            glBindSampler(0, depthSampler);
            glDisable(GL_CULL_FACE);
            glDisable(GL_BLEND);
            glUseProgram(program);
            glUniform4f(colorLocation, SHIP_COLOR[0], SHIP_COLOR[1], SHIP_COLOR[2], SHIP_COLOR[3]);
            glUniform1i(sceneDepthLocation, 0);
            glUniform2f(viewportOriginLocation, oldViewport[0], oldViewport[1]);
            glUniform2f(viewportSizeLocation, oldViewport[2], oldViewport[3]);
            glUniform1i(depthCompareLocation, depthCompare);
            glUniform1i(farClipModeLocation, farClipMode);
            glUniform1i(atlasSamplerLocation, 1);
            int atlasTexture = blockAtlasTextureId();
            if (atlasTexture == 0) throw new IllegalStateException("Could not resolve Minecraft block atlas texture");
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, atlasTexture);
            glBindSampler(1, 0);
            glActiveTexture(GL_TEXTURE0);

            List<TrafficSim.Ship> orderedShips = ships.stream()
                    .sorted(Comparator.comparingDouble((TrafficSim.Ship ship) -> {
                        double x = ship.x() - cameraX, y = ship.y() - cameraY, z = ship.z() - cameraZ;
                        return x * x + y * y + z * z;
                    }).reversed())
                    .toList();

            List<DrawCommand> commands = new ArrayList<>();
            for (TrafficSim.Ship ship : orderedShips) {
                if (ship.scale() <= 0.001) continue;

                double dx = ship.x() - cameraX;
                double dy = ship.y() - cameraY;
                double dz = ship.z() - cameraZ;
                double distanceSq = dx * dx + dy * dy + dz * dz;
                if (distanceSq > MAX_DISTANCE * MAX_DISTANCE || distanceSq <= VANILLA_HANDOFF_DISTANCE * VANILLA_HANDOFF_DISTANCE) continue;

                TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
                boolean useFarLod = distanceSq >= FAR_LOD_DISTANCE * FAR_LOD_DISTANCE
                        && hasUsableFarLod(model);
                GpuMesh mesh = mesh(model, useFarLod);
                if (mesh.opaque().vertexCount() == 0 && mesh.translucent().vertexCount() == 0) continue;

                Matrix4f mvp = new Matrix4f(projection)
                        .mul(modelView)
                        .translate((float) dx, (float) dy, (float) dz)
                        .rotateY((float) (-Math.PI / 2.0))
                        .scale((float) ship.scale())
                        .translate((float) (-model.sizeX() / 2.0), (float) (-model.sizeY() / 2.0), (float) (-model.sizeZ() / 2.0));
                commands.add(new DrawCommand(mesh, mvp));
            }

            // Voxy's scene depth is checked explicitly in the fragment shader.
            // The destination depth may be stale when Iris owns composition.
            // Draw opaque ships far-to-near and write their depth for glass.
            glDisable(GL_BLEND);
            glDepthFunc(GL_ALWAYS);
            glDepthMask(true);
            glUniform4f(colorLocation, 1.0F, 1.0F, 1.0F, 1.0F);
            for (DrawCommand command : commands) {
                drawPart(command.mvp(), command.mesh().opaque());
            }

            // Stained-glass engine panels are blended back-to-front and do not
            // write depth, so the light behind them remains visible.
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            // Opaque ships have populated the destination depth buffer.
            glDepthFunc(depthCompare);
            glDepthMask(false);
            glUniform4f(colorLocation, 1.0F, 1.0F, 1.0F, 0.44F);
            for (DrawCommand command : commands) {
                drawPart(command.mvp(), command.mesh().translucent());
            }
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldFramebuffer);
            glScissor(oldScissorBox[0], oldScissorBox[1], oldScissorBox[2], oldScissorBox[3]);
            if (scissorWasEnabled) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, oldTexture1);
            glBindSampler(1, oldSampler1);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, oldTexture0);
            glBindSampler(0, oldSampler0);
            glActiveTexture(oldActiveTexture);
            glDepthFunc(oldDepthFunc);
            glBlendFuncSeparate(oldBlendSrcRgb, oldBlendDstRgb, oldBlendSrcAlpha, oldBlendDstAlpha);
            glDepthMask(oldDepthMask);
            if (depthWasEnabled) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            if (cullWasEnabled) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            if (blendWasEnabled) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            glUseProgram(oldProgram);
            glBindVertexArray(oldVao);
            glBindBuffer(GL_ARRAY_BUFFER, oldArrayBuffer);
        }
    }


    /**
     * Draws opaque traffic geometry into Iris' active shadow depth target.
     * Iris invokes this callback after opaque terrain with shadow-camera matrices.
     */
    public static void renderShadow(Matrix4f projection, Matrix4f modelView,
                                    double cameraX, double cameraY, double cameraZ) {
        TrafficAssets assets = TrafficRenderer.assets();
        List<TrafficSim.Ship> ships = TrafficRenderer.frameShips();
        if (assets == null || ships.isEmpty()) return;

        try {
            ensureShadowProgram();
            int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
            int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
            int oldArrayBuffer = glGetInteger(GL_ARRAY_BUFFER_BINDING);
            int oldDepthFunc = glGetInteger(GL_DEPTH_FUNC);
            boolean oldDepthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            boolean depthWasEnabled = glIsEnabled(GL_DEPTH_TEST);
            boolean cullWasEnabled = glIsEnabled(GL_CULL_FACE);
            boolean blendWasEnabled = glIsEnabled(GL_BLEND);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer oldColorMask = stack.malloc(4);
                glGetBooleanv(GL_COLOR_WRITEMASK, oldColorMask);
                try {
                    glEnable(GL_DEPTH_TEST);
                    glDepthMask(true);
                    glColorMask(false, false, false, false);
                    glDisable(GL_BLEND);
                    glDisable(GL_CULL_FACE);
                    glUseProgram(shadowProgram);

                    for (TrafficSim.Ship ship : ships) {
                        if (ship.scale() <= 0.001) continue;
                        double dx = ship.x() - cameraX;
                        double dy = ship.y() - cameraY;
                        double dz = ship.z() - cameraZ;
                        double distanceSq = dx * dx + dy * dy + dz * dz;
                        if (distanceSq > MAX_DISTANCE * MAX_DISTANCE) continue;

                        TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
                        MeshPart opaque = mesh(model, false).opaque();
                        if (opaque.vertexCount() == 0) continue;

                        Matrix4f mvp = new Matrix4f(projection)
                                .mul(modelView)
                                .translate((float) dx, (float) dy, (float) dz)
                                .rotateY((float) (-Math.PI / 2.0))
                                .scale((float) ship.scale())
                                .translate((float) (-model.sizeX() / 2.0),
                                        (float) (-model.sizeY() / 2.0),
                                        (float) (-model.sizeZ() / 2.0));
                        drawShadowPart(mvp, opaque);
                    }
                } finally {
                    glColorMask(oldColorMask.get(0) != 0, oldColorMask.get(1) != 0,
                            oldColorMask.get(2) != 0, oldColorMask.get(3) != 0);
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
        } catch (Throwable error) {
            LOGGER.error("Sky Traffic: Iris shadow geometry pass failed; normal traffic rendering remains enabled", error);
        }
    }

    private static void ensureShadowProgram() {
        if (shadowProgram != 0) return;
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
                void main() { }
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
            throw new IllegalStateException("Iris shadow shader link failed: " + log);
        }
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        shadowProgram = linked;
        shadowMvpLocation = glGetUniformLocation(shadowProgram, "uMvp");
        LOGGER.info("Sky Traffic: Iris shadow depth renderer initialized");
    }

    private static void drawShadowPart(Matrix4f mvp, MeshPart part) {
        if (part.vertexCount() == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matrix = mvp.get(stack.mallocFloat(16));
            glUniformMatrix4fv(shadowMvpLocation, false, matrix);
        }
        glBindVertexArray(part.vao());
        glDrawArrays(GL_TRIANGLES, 0, part.vertexCount());
    }

    private static void ensureProgram() {
        if (program != 0) return;
        String vertexSource = """
                #version 330 core
                layout(location = 0) in vec3 aPosition;
                layout(location = 1) in vec3 aNormal;
                layout(location = 2) in vec2 aUv;
                uniform mat4 uMvp;
                uniform int uFarClipMode;
                out vec3 vNormal;
                out vec2 vUv;
                void main() {
                    // The model is rotated by -90 degrees around Y in the MVP.
                    vNormal = normalize(vec3(-aNormal.z, aNormal.y, aNormal.x));
                    vUv = aUv;
                    vec4 clipPosition = uMvp * vec4(aPosition, 1.0);
                    // Voxy's projection far plane can be shorter than the traffic
                    // range (especially with Iris dynamic far-plane settings).
                    // Clamp only the far side: x/y and the original depth mapping
                    // stay intact, so Voxy's scene-depth occlusion remains valid.
                    float epsilon = max(abs(clipPosition.w) * 0.000001, 0.0000001);
                    if (uFarClipMode == 0) {
                        clipPosition.z = min(clipPosition.z, clipPosition.w - epsilon);
                    } else if (uFarClipMode == 1) {
                        clipPosition.z = max(clipPosition.z, -clipPosition.w + epsilon);
                    } else {
                        clipPosition.z = max(clipPosition.z, epsilon);
                    }
                    gl_Position = clipPosition;
                }
                """;
        String fragmentSource = """
                #version 330 core
                uniform vec4 uColor;
                uniform sampler2D uSceneDepth;
                uniform sampler2D uBlockAtlas;
                uniform vec2 uViewportOrigin;
                uniform vec2 uViewportSize;
                uniform int uDepthCompare;
                in vec3 vNormal;
                in vec2 vUv;
                out vec4 fragColor;
                void main() {
                    vec2 uv = (gl_FragCoord.xy - uViewportOrigin) / uViewportSize;
                    float sceneDepth = texture(uSceneDepth, uv).r;
                    // GL_LEQUAL for normal depth, GL_GEQUAL for reverse-Z.
                    if (uDepthCompare == 515 && gl_FragCoord.z > sceneDepth + 0.000002) discard;
                    if (uDepthCompare == 518 && gl_FragCoord.z < sceneDepth - 0.000002) discard;

                    vec4 texel = texture(uBlockAtlas, vUv) * uColor;
                    if (texel.a < 0.08) discard;
                    vec3 normal = normalize(vNormal);
                    vec3 lightDir = normalize(vec3(-0.4, 0.8, 0.3));
                    float diffuse = max(dot(normal, lightDir), 0.0);
                    float lighting = 0.48 + 0.52 * diffuse;
                    fragColor = vec4(texel.rgb * lighting, texel.a);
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
        sceneDepthLocation = glGetUniformLocation(program, "uSceneDepth");
        viewportOriginLocation = glGetUniformLocation(program, "uViewportOrigin");
        viewportSizeLocation = glGetUniformLocation(program, "uViewportSize");
        depthCompareLocation = glGetUniformLocation(program, "uDepthCompare");
        farClipModeLocation = glGetUniformLocation(program, "uFarClipMode");
        atlasSamplerLocation = glGetUniformLocation(program, "uBlockAtlas");
        depthSampler = glGenSamplers();
        glSamplerParameteri(depthSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(depthSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        LOGGER.info("Sky Traffic Voxy depth-texture-occluded lit layer initialized");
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

    private static boolean hasUsableFarLod(TrafficAssets.ShipModel model) {
        if (model.lodFar().isEmpty()) return false;
        float maxX = 0, maxY = 0, maxZ = 0;
        for (TrafficAssets.ModelCube cube : model.lodFar()) {
            if (cube.x0() < -0.01F || cube.y0() < -0.01F || cube.z0() < -0.01F) return false;
            maxX = Math.max(maxX, cube.x1());
            maxY = Math.max(maxY, cube.y1());
            maxZ = Math.max(maxZ, cube.z1());
        }
        // Some imported LODs were copied from another ship. Reject those
        // rather than drawing a distant, incorrectly-sized silhouette.
        return maxX > 0 && maxY > 0 && maxZ > 0
                && maxX <= model.sizeX() * 1.10
                && maxY <= model.sizeY() * 1.10
                && maxZ <= model.sizeZ() * 1.10;
    }

    private static GpuMesh mesh(TrafficAssets.ShipModel model, boolean farLod) {
        String key = model.id() + (farLod ? ":far" : ":full");
        return MESHES.computeIfAbsent(key, ignored -> upload(farLod ? model.lodFar() : model.cubes(), model, farLod));
    }

    private static GpuMesh upload(List<TrafficAssets.ModelCube> cubes, TrafficAssets.ShipModel model, boolean farLod) {
        FloatBuilder opaque = new FloatBuilder();
        FloatBuilder translucent = new FloatBuilder();
        Minecraft minecraft = Minecraft.getInstance();
        float maxX = 1, maxY = 1, maxZ = 1;
        if (farLod) {
            maxX = (float) cubes.stream().mapToDouble(TrafficAssets.ModelCube::x1).max().orElse(model.sizeX());
            maxY = (float) cubes.stream().mapToDouble(TrafficAssets.ModelCube::y1).max().orElse(model.sizeY());
            maxZ = (float) cubes.stream().mapToDouble(TrafficAssets.ModelCube::z1).max().orElse(model.sizeZ());
        }
        float scaleX = farLod ? (float) model.sizeX() / maxX : 1.0F;
        float scaleY = farLod ? (float) model.sizeY() / maxY : 1.0F;
        float scaleZ = farLod ? (float) model.sizeZ() / maxZ : 1.0F;
        for (TrafficAssets.ModelCube cube : cubes) {
            FloatBuilder target = isTranslucentTexture(cube.texture()) ? translucent : opaque;
            float x0 = cube.x0() * scaleX, y0 = cube.y0() * scaleY, z0 = cube.z0() * scaleZ;
            float x1 = cube.x1() * scaleX, y1 = cube.y1() * scaleY, z1 = cube.z1() * scaleZ;
            Set<String> faces = cube.faces();
            if (faces.contains("west")) face(target, spriteForFace(minecraft, cube.texture(), "west"), -1,0,0, x0,y0,z0, x0,y0,z1, x0,y1,z1, x0,y1,z0);
            if (faces.contains("east")) face(target, spriteForFace(minecraft, cube.texture(), "east"), 1,0,0, x1,y0,z1, x1,y0,z0, x1,y1,z0, x1,y1,z1);
            if (faces.contains("down")) face(target, spriteForFace(minecraft, cube.texture(), "down"), 0,-1,0, x0,y0,z1, x0,y0,z0, x1,y0,z0, x1,y0,z1);
            if (faces.contains("up")) face(target, spriteForFace(minecraft, cube.texture(), "up"), 0,1,0, x0,y1,z0, x0,y1,z1, x1,y1,z1, x1,y1,z0);
            if (faces.contains("north")) face(target, spriteForFace(minecraft, cube.texture(), "north"), 0,0,-1, x1,y0,z0, x0,y0,z0, x0,y1,z0, x1,y1,z0);
            if (faces.contains("south")) face(target, spriteForFace(minecraft, cube.texture(), "south"), 0,0,1, x0,y0,z1, x1,y0,z1, x1,y1,z1, x0,y1,z1);
        }
        return new GpuMesh(uploadPart(opaque), uploadPart(translucent));
    }

    private static TextureAtlasSprite spriteForFace(Minecraft minecraft, String texture, String face) {
        Identifier textureId = TrafficRenderer.faceTextureId(texture, face);
        return minecraft.getAtlasManager().get(new SpriteId(TextureAtlas.LOCATION_BLOCKS, textureId));
    }

    private static boolean isTranslucentTexture(String texture) {
        String path = texture.substring(texture.indexOf(':') + 1);
        return path.endsWith("_stained_glass") || path.equals("glass");
    }

    private static MeshPart uploadPart(FloatBuilder vertices) {
        float[] data = vertices.toArray();
        if (data.length == 0) return new MeshPart(0, 0, 0);
        int vao = glGenVertexArrays();
        int vbo = glGenBuffers();
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferData(GL_ARRAY_BUFFER, data, GL_STATIC_DRAW);
        int stride = 8 * Float.BYTES;
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, 0L);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 3, GL_FLOAT, false, stride, 3L * Float.BYTES);
        glEnableVertexAttribArray(2);
        glVertexAttribPointer(2, 2, GL_FLOAT, false, stride, 6L * Float.BYTES);
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        return new MeshPart(vao, vbo, data.length / 8);
    }

    private static void drawPart(Matrix4f mvp, MeshPart part) {
        if (part.vertexCount() == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matrix = mvp.get(stack.mallocFloat(16));
            glUniformMatrix4fv(mvpLocation, false, matrix);
        }
        glBindVertexArray(part.vao());
        glDrawArrays(GL_TRIANGLES, 0, part.vertexCount());
    }

    private static void face(FloatBuilder out, TextureAtlasSprite sprite,
                             float nx, float ny, float nz,
                             float ax, float ay, float az,
                             float bx, float by, float bz,
                             float cx, float cy, float cz,
                             float dx, float dy, float dz) {
        float u0 = sprite.getU0(), u1 = sprite.getU1();
        float v0 = sprite.getV0(), v1 = sprite.getV1();
        out.add(ax,ay,az,nx,ny,nz,u0,v1); out.add(bx,by,bz,nx,ny,nz,u1,v1); out.add(cx,cy,cz,nx,ny,nz,u1,v0);
        out.add(ax,ay,az,nx,ny,nz,u0,v1); out.add(cx,cy,cz,nx,ny,nz,u1,v0); out.add(dx,dy,dz,nx,ny,nz,u0,v0);
    }

    private static int blockAtlasTextureId() {
        try {
            Object textureManager = Minecraft.class.getMethod("getTextureManager").invoke(Minecraft.getInstance());
            Object texture = null;
            for (Method method : textureManager.getClass().getMethods()) {
                if (method.getName().equals("getTexture") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                    texture = method.invoke(textureManager, TextureAtlas.LOCATION_BLOCKS);
                    break;
                }
            }
            if (texture == null) return 0;
            for (String methodName : List.of("getId", "getTextureId", "getGlId")) {
                try {
                    Object value = texture.getClass().getMethod(methodName).invoke(texture);
                    if (value instanceof Number number) return number.intValue();
                } catch (ReflectiveOperationException ignored) { }
            }
            Class<?> type = texture.getClass();
            while (type != null) {
                for (String fieldName : List.of("id", "glId", "textureId")) {
                    try {
                        var field = type.getDeclaredField(fieldName);
                        field.setAccessible(true);
                        Object value = field.get(texture);
                        if (value instanceof Number number) return number.intValue();
                    } catch (ReflectiveOperationException ignored) { }
                }
                type = type.getSuperclass();
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            LOGGER.warn("Could not resolve block atlas GL texture", error);
        }
        return 0;
    }

    private record MeshPart(int vao, int vbo, int vertexCount) { }
    private record GpuMesh(MeshPart opaque, MeshPart translucent) { }
    private record DrawCommand(GpuMesh mesh, Matrix4f mvp) { }

    private static final class FloatBuilder {
        private float[] values = new float[8192];
        private int size;

        void add(float x, float y, float z, float nx, float ny, float nz, float u, float v) {
            ensure(8);
            values[size++] = x;
            values[size++] = y;
            values[size++] = z;
            values[size++] = nx;
            values[size++] = ny;
            values[size++] = nz;
            values[size++] = u;
            values[size++] = v;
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
