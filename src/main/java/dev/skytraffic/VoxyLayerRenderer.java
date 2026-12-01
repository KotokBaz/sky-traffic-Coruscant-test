package dev.skytraffic;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.util.LightCoordsUtil;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL12C.*;
import static org.lwjgl.opengl.GL13C.*;
import static org.lwjgl.opengl.GL14C.*;
import static org.lwjgl.opengl.GL15C.*;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33C.*;

/** Optional Voxy bridge for drawing the same client-side traffic entities. */
public final class VoxyLayerRenderer {

    private static final Map<String, ShadowMesh> IRIS_SHADOW_MESHES = new HashMap<>();
    private static final Vector4f SHADOW_WHITE = new Vector4f(1.0F, 1.0F, 1.0F, 1.0F);
    private static final Matrix4f SHADOW_IDENTITY = new Matrix4f();

    private static final Logger LOGGER = SkyTrafficClient.LOGGER;
    // The world is a 3759-block square (centre 957, -249), so the longest possible
    // horizontal view of a ship is its diagonal, about 5316 blocks. Keep margin for altitude.
    private static final double MAX_DISTANCE = 6000.0;
    private static final double VANILLA_HANDOFF_DISTANCE = 384.0;
    private static final float[] SHIP_COLOR = {1.0F, 1.0F, 1.0F, 1.0F};
    private static final Map<String, GpuMesh> MESHES = new HashMap<>();
    private static TextureAtlas cachedBlockAtlas;

    private static int program;
    private static int mvpLocation;
    private static int colorLocation;
    private static int sceneDepthLocation;
    private static int sourceDepthLocation;
    private static int sourceDepthEnabledLocation;
    private static int destinationDepthCompareLocation;
    private static int viewportOriginLocation;
    private static int viewportSizeLocation;
    private static int depthCompareLocation;
    private static int farClipModeLocation;
    private static int depthMvpLocation;
    private static int depthClipModeLocation;
    private static int atlasSamplerLocation;
    private static int shipDepthLocation;
    private static int useShipDepthLocation;
    private static int depthPrepassLocation;
    private static int shipDepthFramebuffer;
    private static int shipDepthTexture;
    private static int shipDepthWidth = -1;
    private static int shipDepthHeight = -1;
    private static int depthSampler;
    private static volatile long retryAfterNanos;
    private static int consecutiveFailures;
    private static int shadowProgram;
    private static int shadowMvpLocation;
    private static boolean hookLogged;
    private static boolean depthWarningLogged;
    private static volatile long lastSuccessfulRenderNanos;
    private static int irisProgram;
    private static int irisMvpLocation;
    private static int irisAtlasLocation;
    private static int irisLightLocation;
    private static boolean pathLogged;
    // Diagnostics, logged every few seconds so a test run shows where traffic stops.
    private static long statHookCalls;
    private static long statDrawnFrames;
    private static long lastStatsNanos;
    private static String statPath = "none";
    private static int statTotalShips;
    private static int statDrawnShips;
    private static double statNearest = -1;
    private static double statFarthest = -1;
    private static int statDrawBuffer0;
    private static int statFramebuffer;
    private static int statGlError;

    private VoxyLayerRenderer() { }

    public static boolean isActive() {
        return System.nanoTime() - lastSuccessfulRenderNanos < 1_000_000_000L;
    }

    /** Called after Voxy has composited its colour and depth into the destination framebuffer. */
    public static void render(Object voxySystem, Object viewport, int sourceDepthTexture) {
        statHookCalls++;
        maybeLogStats();
        if (viewport == null || voxySystem == null || System.nanoTime() < retryAfterNanos) return;
        TrafficAssets assets = TrafficRenderer.assets();
        double partialTick = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
        List<TrafficSim.Ship> ships = TrafficRenderer.frameShips(partialTick);
        if (!hookLogged) {
            hookLogged = true;
            LOGGER.info("Sky Traffic: Voxy renderOpaque hook reached; assetsLoaded={}, trafficShips={}",
                    assets != null, ships.size());
        }
        if (assets == null || ships.isEmpty()) return;

        try {
            Matrix4f projection = (Matrix4f) field(viewport, "projection");
            Matrix4f vanillaProjection = (Matrix4f) field(viewport, "vanillaProjection");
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
            Object pipeline = field(voxySystem, "pipeline");
            if (pipeline.getClass().getSimpleName().equals("IrisVoxyRenderPipeline")) {
                logPathOnce("iris-voxy-gbuffer");
                drawIrisPipeline(assets, ships, pipeline, viewport, projection, modelView,
                        cameraX, cameraY, cameraZ, depthCompare);
                statDrawnFrames++;
                lastSuccessfulRenderNanos = System.nanoTime();
                consecutiveFailures = 0;
                retryAfterNanos = 0L;
                return;
            }
            logPathOnce("normal-voxy-depth-texture");
            int sceneDepthTexture = readSceneDepthTexture(voxySystem, sourceDepthTexture);
            if (sceneDepthTexture == 0) return;
            int farClipMode = readFarClipMode(voxySystem, depthCompare);
            draw(assets, ships, projection, vanillaProjection, modelView, cameraX, cameraY, cameraZ,
                    depthCompare, farClipMode, sceneDepthTexture, sourceDepthTexture);
            statDrawnFrames++;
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
    private static int readSceneDepthTexture(Object voxySystem, int sourceDepthTexture) {
        // The source texture belongs to vanilla terrain. Voxy's own depth
        // attachment contains copied vanilla depth and the distant terrain
        // rendered with Voxy's projection, so it is the correct occlusion source.
        try {
            Object pipeline = field(voxySystem, "pipeline");
            Object depthFramebuffer = field(pipeline, "fb");
            Method getDepthTex = depthFramebuffer.getClass().getMethod("getDepthTex");
            Object texture = getDepthTex.invoke(depthFramebuffer);
            int voxyDepth = ((Number) field(texture, "id")).intValue();
            if (voxyDepth != 0) return voxyDepth;
        } catch (ReflectiveOperationException | RuntimeException error) {
            LOGGER.warn("Could not access Voxy opaque depth texture; distant ships will be skipped to avoid drawing over Voxy terrain", error);
        }
        return 0;
    }

    private static void draw(TrafficAssets assets, List<TrafficSim.Ship> ships,
                             Matrix4f projection, Matrix4f vanillaProjection, Matrix4f modelView,
                             double cameraX, double cameraY, double cameraZ,
                             int depthCompare, int farClipMode, int sceneDepthTexture, int sourceDepthTexture) {
        ensureProgram();

        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldArrayBuffer = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int oldDepthFunc = glGetInteger(GL_DEPTH_FUNC);
        // The Voxy depth convention belongs to its sampled depth texture. The
        // destination framebuffer may use a different convention, so preserve
        // its active comparison for ship-to-ship depth testing.
        int destinationDepthCompare = oldDepthFunc == GL_LESS || oldDepthFunc == GL_LEQUAL
                || oldDepthFunc == GL_GREATER || oldDepthFunc == GL_GEQUAL
                ? oldDepthFunc : GL_LESS;
        int oldFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean oldDepthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean depthWasEnabled = glIsEnabled(GL_DEPTH_TEST);
        boolean cullWasEnabled = glIsEnabled(GL_CULL_FACE);
        int oldCullFaceMode = glGetInteger(GL_CULL_FACE_MODE);
        int oldFrontFace = glGetInteger(GL_FRONT_FACE);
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
        int oldTexture2;
        int oldSampler2;
        int oldTexture3;
        int oldSampler3;
        int oldReadFramebuffer = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        double oldDepthClear = glGetDouble(GL_DEPTH_CLEAR_VALUE);
        ByteBuffer oldColorMask;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            oldColorMask = stack.malloc(4);
            glGetBooleanv(GL_COLOR_WRITEMASK, oldColorMask);
            oldColorMask = ByteBuffer.allocate(4).put(oldColorMask.get(0)).put(oldColorMask.get(1))
                    .put(oldColorMask.get(2)).put(oldColorMask.get(3));
        }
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
        glActiveTexture(GL_TEXTURE2);
        oldTexture2 = glGetInteger(GL_TEXTURE_BINDING_2D);
        oldSampler2 = glGetIntegeri(GL_SAMPLER_BINDING, 2);
        glActiveTexture(GL_TEXTURE3);
        oldTexture3 = glGetInteger(GL_TEXTURE_BINDING_2D);
        oldSampler3 = glGetIntegeri(GL_SAMPLER_BINDING, 3);

        try {
            // Voxy restores the destination framebuffer after writing its depth
            // through vanillaProjection. Hardware depth must use that same mapping;
            // the Voxy-projection depth is checked separately in the fragment shader.
            glDisable(GL_SCISSOR_TEST);
            // Ships here are beyond the vanilla far plane, so their depth in the
            // destination buffer's (vanillaProjection) convention saturates at 1.0 and
            // can never pass a hardware test against it. Occlusion by terrain is done in
            // the fragment shader against Voxy's own depth (correct for all distances);
            // back faces are culled and ships are drawn far-to-near instead.
            glDisable(GL_DEPTH_TEST);
            glDepthMask(false);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, sceneDepthTexture);
            glBindSampler(0, depthSampler);
            glEnable(GL_CULL_FACE);
            glCullFace(GL_BACK);
            glFrontFace(GL_CCW);
            glDisable(GL_BLEND);
            glUseProgram(program);
            glUniform4f(colorLocation, SHIP_COLOR[0], SHIP_COLOR[1], SHIP_COLOR[2], SHIP_COLOR[3]);
            glUniform1i(sceneDepthLocation, 0);
            glUniform1i(sourceDepthLocation, 2);
            glUniform1i(sourceDepthEnabledLocation, 0); // vanilla-projection depth saturates beyond its far plane
            glUniform1i(destinationDepthCompareLocation, destinationDepthCompare);
            glUniform2f(viewportOriginLocation, oldViewport[0], oldViewport[1]);
            glUniform2f(viewportSizeLocation, oldViewport[2], oldViewport[3]);
            glUniform1i(depthCompareLocation, depthCompare);
            glUniform1i(farClipModeLocation, farClipMode);
            glUniform1i(atlasSamplerLocation, 1);
            glUniform1i(shipDepthLocation, 3);
            int atlasTexture = blockAtlasTextureId();
            if (atlasTexture == 0) throw new IllegalStateException("Could not resolve Minecraft block atlas texture");
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, atlasTexture);
            glBindSampler(1, 0);
            glActiveTexture(GL_TEXTURE2);
            glBindTexture(GL_TEXTURE_2D, sourceDepthTexture);
            glBindSampler(2, depthSampler);
            glActiveTexture(GL_TEXTURE0);
            int shipDepth = ensureShipDepthBuffer(oldViewport[2], oldViewport[3]);

            // Build commands directly from the immutable frame snapshot. Sorting
            // commands avoids allocating a second, sorted ship list every hook call.
            List<DrawCommand> commands = new ArrayList<>(ships.size());
            double nearest = Double.MAX_VALUE;
            double farthest = 0.0;
            for (TrafficSim.Ship ship : ships) {
                if (ship.scale() <= 0.001) continue;

                double dx = ship.x() - cameraX;
                double dy = ship.y() - cameraY;
                double dz = ship.z() - cameraZ;
                double distanceSq = dx * dx + dy * dy + dz * dz;
                if (distanceSq > MAX_DISTANCE * MAX_DISTANCE || distanceSq <= VANILLA_HANDOFF_DISTANCE * VANILLA_HANDOFF_DISTANCE) continue;

                TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
                GpuMesh mesh = mesh(model);
                if (mesh.opaque().vertexCount() == 0 && mesh.translucent().vertexCount() == 0) continue;

                Matrix4f shipModelView = new Matrix4f(modelView)
                        .translate((float) dx, (float) dy, (float) dz)
                        .rotateY((float) Math.toRadians(model.rotationDegrees() + TrafficSim.headingDegrees(ship)))
                        .scale((float) ship.scale())
                        .translate((float) (-model.sizeX() / 2.0), (float) (-model.sizeY() / 2.0), (float) (-model.sizeZ() / 2.0));
                Matrix4f mvp = new Matrix4f(projection).mul(shipModelView);
                // Voxy composites its depth into the destination framebuffer using
                // vanillaProjection. Match that convention for hardware depth tests.
                Matrix4f depthMvp = new Matrix4f(vanillaProjection).mul(shipModelView);
                commands.add(new DrawCommand(mesh, mvp, depthMvp, 0.0F, 1.0F, distanceSq));
                double distance = Math.sqrt(distanceSq);
                nearest = Math.min(nearest, distance);
                farthest = Math.max(farthest, distance);
            }
            commands.sort(Comparator.comparingDouble(DrawCommand::distanceSq).reversed());
            statTotalShips = ships.size();
            statDrawnShips = commands.size();
            statNearest = commands.isEmpty() ? -1.0 : nearest;
            statFarthest = commands.isEmpty() ? -1.0 : farthest;

            // First render a depth-only traffic layer into a private depth buffer.
            // This gives opaque ships normal per-fragment self-occlusion without
            // writing incompatible vanilla-projection depth into Minecraft's buffer.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, shipDepthFramebuffer);
            glViewport(0, 0, oldViewport[2], oldViewport[3]);
            glDrawBuffer(GL_NONE);
            glColorMask(false, false, false, false);
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(depthCompare);
            glDepthMask(true);
            glClearDepth(depthCompare == GL_GEQUAL ? 0.0 : 1.0);
            glClear(GL_DEPTH_BUFFER_BIT);
            glUniform1i(depthPrepassLocation, 1);
            glUniform1i(useShipDepthLocation, 0);
            glUniform2f(viewportOriginLocation, 0.0F, 0.0F);
            for (DrawCommand command : commands) {
                drawPart(command.mvp(), command.depthMvp(), command.mesh().opaque());
            }

            // Then shade only the nearest ship surface at each pixel. World/Voxy
            // occlusion is still tested against the original scene depth texture.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldFramebuffer);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, oldReadFramebuffer);
            glViewport(oldViewport[0], oldViewport[1], oldViewport[2], oldViewport[3]);
            glClearDepth(oldDepthClear);
            glColorMask(oldColorMask.get(0) != 0, oldColorMask.get(1) != 0,
                    oldColorMask.get(2) != 0, oldColorMask.get(3) != 0);
            glColorMask(true, true, true, true);
            glDisable(GL_DEPTH_TEST);
            glDepthMask(false);
            glUniform1i(depthPrepassLocation, 0);
            glUniform1i(useShipDepthLocation, 1);
            glUniform2f(viewportOriginLocation, oldViewport[0], oldViewport[1]);
            glActiveTexture(GL_TEXTURE3);
            glBindTexture(GL_TEXTURE_2D, shipDepth);
            glBindSampler(3, depthSampler);
            glActiveTexture(GL_TEXTURE0);
            for (DrawCommand command : commands) {
                drawPart(command.mvp(), command.depthMvp(), command.mesh().opaque());
            }

        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldFramebuffer);
            glViewport(oldViewport[0], oldViewport[1], oldViewport[2], oldViewport[3]);
            glScissor(oldScissorBox[0], oldScissorBox[1], oldScissorBox[2], oldScissorBox[3]);
            if (scissorWasEnabled) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
            glActiveTexture(GL_TEXTURE2);
            glBindTexture(GL_TEXTURE_2D, oldTexture2);
            glBindSampler(2, oldSampler2);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, oldTexture1);
            glBindSampler(1, oldSampler1);
            glActiveTexture(GL_TEXTURE3);
            glBindTexture(GL_TEXTURE_2D, oldTexture3);
            glBindSampler(3, oldSampler3);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, oldTexture0);
            glBindSampler(0, oldSampler0);
            glActiveTexture(oldActiveTexture);
            glDepthFunc(oldDepthFunc);
            glBlendFuncSeparate(oldBlendSrcRgb, oldBlendDstRgb, oldBlendSrcAlpha, oldBlendDstAlpha);
            glDepthMask(oldDepthMask);
            glCullFace(oldCullFaceMode);
            glFrontFace(oldFrontFace);
            if (depthWasEnabled) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            if (cullWasEnabled) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            if (blendWasEnabled) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            glUseProgram(oldProgram);
            glBindVertexArray(oldVao);
            glBindBuffer(GL_ARRAY_BUFFER, oldArrayBuffer);
        }
    }


    /**
     * Draws traffic into Iris' shadow framebuffer using the same prepared render types
     * as the main renderer. The callback runs after opaque terrain, with the shadow
     * projection already active; per-ship transforms are supplied through DynamicTransforms.
     */
    public static void renderShadow(Matrix4f shadowModelView,
                                    double cameraX, double cameraY, double cameraZ, float tickDelta) {
        TrafficAssets assets = TrafficRenderer.assets();
        List<TrafficSim.Ship> ships = TrafficRenderer.frameShips(tickDelta);
        if (assets == null || ships.isEmpty()) return;

        try {
            RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "Sky Traffic Iris shadows",
                    target.getColorTextureView(), Optional.empty(),
                    target.getDepthTextureView(), OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);

                for (TrafficSim.Ship ship : ships) {
                    if (ship.scale() <= 0.001) continue;
                    double dx = ship.x() - cameraX;
                    double dy = ship.y() - cameraY;
                    double dz = ship.z() - cameraZ;
                    if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE * MAX_DISTANCE) continue;

                    TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
                    TrafficModelBaker.Geometry geometry = TrafficRenderer.resolveGeometry(model);

                    Matrix4f transform = new Matrix4f(shadowModelView)
                            .translate((float) dx, (float) dy, (float) dz)
                            .rotateY((float) Math.toRadians(model.rotationDegrees() + TrafficSim.headingDegrees(ship)))
                            .scale((float) ship.scale())
                            .translate((float) (-model.sizeX() / 2.0), (float) (-model.sizeY() / 2.0), (float) (-model.sizeZ() / 2.0));

                    if (!geometry.solid().isEmpty()) {
                        ShadowMesh mesh = shadowMesh(model.id() + ":solid", geometry.solid(), geometry.solidType());
                        drawShadowMesh(pass, mesh, transform);
                    }
                    if (!geometry.cutout().isEmpty()) {
                        ShadowMesh mesh = shadowMesh(model.id() + ":cutout", geometry.cutout(), geometry.cutoutType());
                        drawShadowMesh(pass, mesh, transform);
                    }
                }
            }
        } catch (Throwable error) {
            LOGGER.error("Sky Traffic: Iris shadow render pass failed; normal traffic rendering remains enabled", error);
        }
    }

    private static ShadowMesh shadowMesh(String key, List<TrafficModelBaker.Quad> quads, RenderType renderType) {
        return IRIS_SHADOW_MESHES.computeIfAbsent(key, ignored -> {
            int vertexCount = quads.size() * 4;
            int bytes = Math.max(256, Math.multiplyExact(vertexCount, renderType.format().getVertexSize()));
            try (ByteBufferBuilder allocator = new ByteBufferBuilder(bytes)) {
                BufferBuilder builder = new BufferBuilder(
                        allocator, renderType.primitiveTopology(), renderType.format());
                PoseStack identity = new PoseStack();
                TrafficModelBaker.emit(quads, identity.last(), builder, LightCoordsUtil.pack(0, 15));
                MeshData built = builder.build();
                if (built == null) return null;
                try (built) {
                    var drawState = built.drawState();
                    GpuBuffer vertexBuffer = RenderSystem.getDevice().createBuffer(
                            () -> "Sky Traffic shadow vertices " + key,
                            GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                            built.vertexBuffer());
                    GpuBuffer indexBuffer;
                    IndexType indexType;
                    if (built.indexBuffer() != null) {
                        indexBuffer = RenderSystem.getDevice().createBuffer(
                                () -> "Sky Traffic shadow indices " + key,
                                GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST,
                                built.indexBuffer());
                        indexType = drawState.indexType();
                    } else {
                        var sequential = RenderSystem.getSequentialBuffer(drawState.primitiveTopology());
                        indexBuffer = sequential.getBuffer(drawState.indexCount());
                        indexType = sequential.type();
                    }
                    return new ShadowMesh(vertexBuffer, indexBuffer, drawState.indexCount(),
                            indexType, drawState.primitiveTopology(), renderType);
                }
            }
        });
    }

    private static void drawShadowMesh(RenderPass pass, ShadowMesh mesh, Matrix4f transform) {
        if (mesh == null || mesh.indexCount() <= 0) return;
        PreparedRenderType prepared = mesh.renderType().prepare();
        GpuBufferSliceHolder holder = writeShadowTransform(transform);
        pass.setUniform("DynamicTransforms", holder.slice());
        StagedVertexBuffer.ExecuteInfo info = new StagedVertexBuffer.ExecuteInfo(
                mesh.vertexBuffer(), mesh.indexBuffer(), mesh.indexType(),
                0, 0, mesh.indexCount(), mesh.primitiveTopology());
        prepared.drawFromBuffer(info, pass);
    }

    private static GpuBufferSliceHolder writeShadowTransform(Matrix4f transform) {
        var slices = RenderSystem.getDynamicUniforms().writeTransforms(new DynamicGpuData.Transform[] {
                new DynamicGpuData.Transform(transform, SHADOW_WHITE, new Vector3f(), SHADOW_IDENTITY)
        });
        return new GpuBufferSliceHolder(slices[0]);
    }

    private record GpuBufferSliceHolder(com.mojang.renderpearl.api.buffers.GpuBufferSlice slice) { }

    private record ShadowMesh(GpuBuffer vertexBuffer, GpuBuffer indexBuffer, int indexCount,
                              IndexType indexType, PrimitiveTopology primitiveTopology,
                              RenderType renderType) { }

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
                        MeshPart opaque = mesh(model).opaque();
                        if (opaque.vertexCount() == 0) continue;

                        Matrix4f mvp = new Matrix4f(projection)
                                .mul(modelView)
                                .translate((float) dx, (float) dy, (float) dz)
                                .rotateY((float) Math.toRadians(model.rotationDegrees() + TrafficSim.headingDegrees(ship)))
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


    /**
     * Shader-pack path. With Iris, Voxy renders its terrain into its own framebuffers
     * (an opaque one holding the packed gbuffer and a translucent one) and the shader
     * pack reads LOD depth from those depth textures, not from the vanilla depth
     * buffer. Photon even sets excludeLodsFromVanillaDepth, so anything drawn into the
     * vanilla target is invisible to it. Draw the ships into Voxy's own buffers using
     * the same projection, with hardware depth testing and the packed gbuffer format.
     */
    private static void drawIrisPipeline(TrafficAssets assets, List<TrafficSim.Ship> ships, Object pipeline,
                                         Object viewport, Matrix4f projection, Matrix4f modelView,
                                         double cameraX, double cameraY, double cameraZ,
                                         int depthCompare) throws ReflectiveOperationException {
        int opaqueFbo = framebufferId(field(pipeline, "fb"));
        int translucentFbo = framebufferId(field(pipeline, "fbTranslucent"));
        int width = ((Number) field(viewport, "width")).intValue();
        int height = ((Number) field(viewport, "height")).intValue();
        ensureIrisProgram();
        int atlasTexture = blockAtlasTextureId();
        if (atlasTexture == 0) throw new IllegalStateException("Could not resolve Minecraft block atlas texture");

        ClientLevel level = Minecraft.getInstance().level;
        List<DrawCommand> commands = new ArrayList<>();
        int inRange = 0;
        double nearest = Double.MAX_VALUE, farthest = 0;
        for (TrafficSim.Ship ship : ships) {
            if (ship.scale() <= 0.001) continue;
            double dx = ship.x() - cameraX, dy = ship.y() - cameraY, dz = ship.z() - cameraZ;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            if (distanceSq > MAX_DISTANCE * MAX_DISTANCE || distanceSq <= VANILLA_HANDOFF_DISTANCE * VANILLA_HANDOFF_DISTANCE) continue;
            inRange++;
            TrafficAssets.ShipModel model = assets.models().get(ship.modelIndex());
            GpuMesh mesh = mesh(model);
            if (mesh.opaque().vertexCount() == 0) continue;
            Matrix4f mvp = new Matrix4f(projection)
                    .mul(modelView)
                    .translate((float) dx, (float) dy, (float) dz)
                    .rotateY((float) Math.toRadians(model.rotationDegrees() + TrafficSim.headingDegrees(ship)))
                    .scale((float) ship.scale())
                    .translate((float) (-model.sizeX() / 2.0), (float) (-model.sizeY() / 2.0), (float) (-model.sizeZ() / 2.0));
            float[] light = TrafficRenderer.skyAndBlockLight(level, ship.x(), ship.y(), ship.z());
            commands.add(new DrawCommand(mesh, mvp, light[0], light[1], distanceSq));
            double distance = Math.sqrt(distanceSq);
            nearest = Math.min(nearest, distance);
            farthest = Math.max(farthest, distance);
        }
        statTotalShips = ships.size();
        statDrawnShips = commands.size();
        statNearest = commands.isEmpty() ? -1 : nearest;
        statFarthest = commands.isEmpty() ? -1 : farthest;
        if (commands.isEmpty()) return;

        GlSnapshot snapshot = GlSnapshot.capture();
        statFramebuffer = snapshot.drawFramebuffer;
        statDrawBuffer0 = glGetInteger(GL_DRAW_BUFFER0);
        try {
            glViewport(0, 0, width, height);
            glDisable(GL_SCISSOR_TEST);
            // Voxy marks pixels covered by vanilla terrain with stencil 0 and only draws LOD
            // where stencil == 1. Ships must obey the same mask, otherwise they show through
            // (and over) vanilla blocks once Voxy has reset depth there for the shader pack.
            glEnable(GL_STENCIL_TEST);
            glStencilFunc(GL_EQUAL, 1, 0xFF);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            glDisable(GL_BLEND);
            glDisable(GL_CULL_FACE);
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(depthCompare);
            glDepthMask(true);
            glUseProgram(irisProgram);
            glUniform1i(irisAtlasLocation, 1);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, atlasTexture);
            glBindSampler(1, 0);

            // Pass 1: packed gbuffer + depth into Voxy's opaque framebuffer.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, opaqueFbo);
            glColorMask(true, true, true, true);
            for (DrawCommand command : commands) {
                glUniform2f(irisLightLocation, command.blockLight(), command.skyLight());
                drawPart(irisMvpLocation, command.mvp(), command.mesh().opaque());
            }

            // Pass 2: depth only into the translucent framebuffer. The shader pack
            // reads this depth texture for LOD detection, so ships must be in it too.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, translucentFbo);
            glColorMask(false, false, false, false);
            for (DrawCommand command : commands) {
                drawPart(irisMvpLocation, command.mvp(), command.mesh().opaque());
            }
            statGlError = glGetError();
        } finally {
            snapshot.restore();
        }
    }

    private static int framebufferId(Object depthFramebuffer) throws ReflectiveOperationException {
        return ((Number) field(field(depthFramebuffer, "framebuffer"), "id")).intValue();
    }

    private static void ensureIrisProgram() {
        if (irisProgram != 0) return;
        String vertexSource = """
                #version 330 core
                layout(location = 0) in vec3 aPosition;
                layout(location = 1) in vec3 aNormal;
                layout(location = 2) in vec2 aUv;
                uniform mat4 uMvp;
                out vec3 vNormal;
                out vec2 vUv;
                void main() {
                    // The model is rotated by -90 degrees around Y in the MVP.
                    vNormal = normalize(vec3(-aNormal.z, aNormal.y, aNormal.x));
                    vUv = aUv;
                    gl_Position = uMvp * vec4(aPosition, 1.0);
                }
                """;
        // Same packing as Photon's voxy_opaque.glsl / include/utility/encoding.glsl.
        String fragmentSource = """
                #version 330 core
                uniform sampler2D uBlockAtlas;
                uniform vec2 uLightMap; // x = block light, y = sky light, 0..1
                in vec3 vNormal;
                in vec2 vUv;
                layout(location = 0) out vec4 gbufferData0;
                vec2 signNonZero(vec2 v) {
                    return vec2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0);
                }
                vec2 encodeUnitVector(vec3 v) {
                    vec2 p = v.xy * (1.0 / (abs(v.x) + abs(v.y) + abs(v.z)));
                    p = v.z <= 0.0 ? ((1.0 - abs(p.yx)) * signNonZero(p)) : p;
                    return 0.5 * p + 0.5;
                }
                float packUnorm2x8(vec2 v) {
                    return dot(floor(255.0 * v + 0.5), vec2(1.0 / 65535.0, 256.0 / 65535.0));
                }
                void main() {
                    vec4 texel = texture(uBlockAtlas, vUv);
                    if (texel.a < 0.08) discard;
                    vec3 normal = normalize(vNormal);
                    gbufferData0.x = packUnorm2x8(texel.rg);
                    gbufferData0.y = packUnorm2x8(vec2(texel.b, 0.0));
                    gbufferData0.z = packUnorm2x8(encodeUnitVector(normal));
                    gbufferData0.w = packUnorm2x8(uLightMap);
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
            throw new IllegalStateException("Sky Traffic Iris gbuffer shader link failed: " + log);
        }
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        irisProgram = linked;
        irisMvpLocation = glGetUniformLocation(irisProgram, "uMvp");
        irisAtlasLocation = glGetUniformLocation(irisProgram, "uBlockAtlas");
        irisLightLocation = glGetUniformLocation(irisProgram, "uLightMap");
        LOGGER.info("Sky Traffic: Iris/Voxy packed-gbuffer ship shader initialized");
    }

    private static void logPathOnce(String path) {
        statPath = path;
        if (pathLogged) return;
        pathLogged = true;
        LOGGER.info("Sky Traffic: Voxy render path selected: {}", path);
    }

    private static void maybeLogStats() {
        long now = System.nanoTime();
        if (now - lastStatsNanos < 5_000_000_000L) return;
        lastStatsNanos = now;
        LOGGER.info("Sky Traffic Voxy stats: path={} hookCalls={} drawnFrames={} ships(total/drawn)={}/{} "
                        + "nearest={} farthest={} fbo={} drawBuffer0={} glError={}",
                statPath, statHookCalls, statDrawnFrames, statTotalShips, statDrawnShips,
                Math.round(statNearest), Math.round(statFarthest), statFramebuffer, statDrawBuffer0, statGlError);
    }

    /** Captures and restores the GL state the ship pass touches. */
    private static final class GlSnapshot {
        int program, vao, arrayBuffer, depthFunc, drawFramebuffer, activeTexture, texture0, sampler0, texture1, sampler1;
        int blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha;
        boolean depthMask, depthTest, cull, blend, stencil, scissor;
        int stencilFunc, stencilRef, stencilMaskValue, stencilFail, stencilZFail, stencilZPass;
        final int[] viewport = new int[4];
        final int[] scissorBox = new int[4];
        final boolean[] colorMask = new boolean[4];

        static GlSnapshot capture() {
            GlSnapshot s = new GlSnapshot();
            s.program = glGetInteger(GL_CURRENT_PROGRAM);
            s.vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
            s.arrayBuffer = glGetInteger(GL_ARRAY_BUFFER_BINDING);
            s.depthFunc = glGetInteger(GL_DEPTH_FUNC);
            s.drawFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            s.depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            s.depthTest = glIsEnabled(GL_DEPTH_TEST);
            s.cull = glIsEnabled(GL_CULL_FACE);
            s.blend = glIsEnabled(GL_BLEND);
            s.stencil = glIsEnabled(GL_STENCIL_TEST);
            s.stencilFunc = glGetInteger(GL_STENCIL_FUNC);
            s.stencilRef = glGetInteger(GL_STENCIL_REF);
            s.stencilMaskValue = glGetInteger(GL_STENCIL_VALUE_MASK);
            s.stencilFail = glGetInteger(GL_STENCIL_FAIL);
            s.stencilZFail = glGetInteger(GL_STENCIL_PASS_DEPTH_FAIL);
            s.stencilZPass = glGetInteger(GL_STENCIL_PASS_DEPTH_PASS);
            s.scissor = glIsEnabled(GL_SCISSOR_TEST);
            s.blendSrcRgb = glGetInteger(GL_BLEND_SRC_RGB);
            s.blendDstRgb = glGetInteger(GL_BLEND_DST_RGB);
            s.blendSrcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA);
            s.blendDstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
            glGetIntegerv(GL_VIEWPORT, s.viewport);
            glGetIntegerv(GL_SCISSOR_BOX, s.scissorBox);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer mask = stack.malloc(4);
                glGetBooleanv(GL_COLOR_WRITEMASK, mask);
                for (int i = 0; i < 4; i++) s.colorMask[i] = mask.get(i) != 0;
            }
            s.activeTexture = glGetInteger(GL_ACTIVE_TEXTURE);
            glActiveTexture(GL_TEXTURE0);
            s.texture0 = glGetInteger(GL_TEXTURE_BINDING_2D);
            s.sampler0 = glGetIntegeri(GL_SAMPLER_BINDING, 0);
            glActiveTexture(GL_TEXTURE1);
            s.texture1 = glGetInteger(GL_TEXTURE_BINDING_2D);
            s.sampler1 = glGetIntegeri(GL_SAMPLER_BINDING, 1);
            glActiveTexture(s.activeTexture);
            return s;
        }

        void restore() {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFramebuffer);
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
            if (scissor) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
            glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, texture1);
            glBindSampler(1, sampler1);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture0);
            glBindSampler(0, sampler0);
            glActiveTexture(activeTexture);
            glDepthFunc(depthFunc);
            glDepthMask(depthMask);
            glBlendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
            if (depthTest) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            if (cull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            if (blend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            glStencilFunc(stencilFunc, stencilRef, stencilMaskValue);
            glStencilOp(stencilFail, stencilZFail, stencilZPass);
            if (stencil) glEnable(GL_STENCIL_TEST); else glDisable(GL_STENCIL_TEST);
            glUseProgram(program);
            glBindVertexArray(vao);
            glBindBuffer(GL_ARRAY_BUFFER, arrayBuffer);
        }
    }

    private static void ensureProgram() {
        if (program != 0) return;
        String vertexSource = """
                #version 330 core
                layout(location = 0) in vec3 aPosition;
                layout(location = 1) in vec3 aNormal;
                layout(location = 2) in vec2 aUv;
                uniform mat4 uMvp;
                uniform mat4 uDepthMvp;
                uniform int uFarClipMode;
                uniform int uDepthClipMode;
                out vec3 vNormal;
                out vec2 vUv;
                noperspective out float vDestinationDepth;
                void main() {
                    // The model is rotated by -90 degrees around Y in the MVP.
                    vNormal = normalize(vec3(-aNormal.z, aNormal.y, aNormal.x));
                    vUv = aUv;
                    vec4 clipPosition = uMvp * vec4(aPosition, 1.0);
                    vec4 destinationClipPosition = uDepthMvp * vec4(aPosition, 1.0);
                    float destinationNdcDepth = destinationClipPosition.z / destinationClipPosition.w;
                    // The destination framebuffer stores Voxy depth transformed
                    // back through vanillaProjection. Match its clip convention.
                    vDestinationDepth = uDepthClipMode == 2
                            ? destinationNdcDepth : destinationNdcDepth * 0.5 + 0.5;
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
        uniform sampler2D uSourceDepth;
        uniform int uHasSourceDepth;
        uniform int uDestinationDepthCompare;
                uniform sampler2D uBlockAtlas;
                uniform sampler2D uShipDepth;
                uniform int uUseShipDepth;
                uniform int uDepthPrepass;
                uniform vec2 uViewportOrigin;
                uniform vec2 uViewportSize;
                uniform int uDepthCompare;
                in vec3 vNormal;
                in vec2 vUv;
                noperspective in float vDestinationDepth;
                out vec4 fragColor;
                void main() {
                    vec2 uv = (gl_FragCoord.xy - uViewportOrigin) / uViewportSize;
                    float sceneDepth = texture(uSceneDepth, uv).r;
                    // GL_LEQUAL for normal depth, GL_GEQUAL for reverse-Z.
                    if (uDepthCompare == 515 && gl_FragCoord.z > sceneDepth + 0.000002) discard;
                    if (uDepthCompare == 518 && gl_FragCoord.z < sceneDepth - 0.000002) discard;
                    // The input depth texture is in vanillaProjection space, whereas
                    // Voxy's opaque attachment uses its own projection. Test both
                    // independently so vanilla terrain and distant LOD terrain each
                    // occlude traffic in their own depth convention.
                    if (uHasSourceDepth != 0) {
                        float sourceDepth = texture(uSourceDepth, uv).r;
                        if (uDestinationDepthCompare == 513 && vDestinationDepth >= sourceDepth) discard;
                        if (uDestinationDepthCompare == 515 && vDestinationDepth > sourceDepth + 0.000002) discard;
                        if (uDestinationDepthCompare == 516 && vDestinationDepth <= sourceDepth) discard;
                        if (uDestinationDepthCompare == 518 && vDestinationDepth < sourceDepth - 0.000002) discard;
                    }

                    if (uUseShipDepth != 0) {
                        float nearestShipDepth = texture(uShipDepth, uv).r;
                        if (uDepthCompare == 515 && gl_FragCoord.z > nearestShipDepth + 0.000002) discard;
                        if (uDepthCompare == 518 && gl_FragCoord.z < nearestShipDepth - 0.000002) discard;
                    }
                    // The private prepass needs Voxy-projection depth for self-occlusion.
                    // The colour pass writes the compatible destination depth value.
                    if (uDepthPrepass != 0) gl_FragDepth = gl_FragCoord.z;
                    else gl_FragDepth = clamp(vDestinationDepth, 0.0, 1.0);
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
        sourceDepthLocation = glGetUniformLocation(program, "uSourceDepth");
        sourceDepthEnabledLocation = glGetUniformLocation(program, "uHasSourceDepth");
        destinationDepthCompareLocation = glGetUniformLocation(program, "uDestinationDepthCompare");
        viewportOriginLocation = glGetUniformLocation(program, "uViewportOrigin");
        viewportSizeLocation = glGetUniformLocation(program, "uViewportSize");
        depthCompareLocation = glGetUniformLocation(program, "uDepthCompare");
        farClipModeLocation = glGetUniformLocation(program, "uFarClipMode");
        depthMvpLocation = glGetUniformLocation(program, "uDepthMvp");
        depthClipModeLocation = glGetUniformLocation(program, "uDepthClipMode");
        atlasSamplerLocation = glGetUniformLocation(program, "uBlockAtlas");
        shipDepthLocation = glGetUniformLocation(program, "uShipDepth");
        useShipDepthLocation = glGetUniformLocation(program, "uUseShipDepth");
        depthPrepassLocation = glGetUniformLocation(program, "uDepthPrepass");
        depthSampler = glGenSamplers();
        glSamplerParameteri(depthSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(depthSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        LOGGER.info("Sky Traffic Voxy depth-texture-occluded lit layer initialized");
    }

    private static int ensureShipDepthBuffer(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid Voxy viewport " + width + "x" + height);
        if (shipDepthFramebuffer == 0) shipDepthFramebuffer = glGenFramebuffers();
        if (shipDepthTexture == 0) shipDepthTexture = glGenTextures();
        if (width != shipDepthWidth || height != shipDepthHeight) {
            glActiveTexture(GL_TEXTURE3);
            glBindTexture(GL_TEXTURE_2D, shipDepthTexture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT32F, width, height, 0,
                    GL_DEPTH_COMPONENT, GL_FLOAT, (ByteBuffer) null);
            int previousDrawFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int previousReadFramebuffer = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            glBindFramebuffer(GL_FRAMEBUFFER, shipDepthFramebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, shipDepthTexture, 0);
            glDrawBuffer(GL_NONE);
            glReadBuffer(GL_NONE);
            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, previousReadFramebuffer);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("Sky Traffic private depth framebuffer is incomplete: 0x"
                        + Integer.toHexString(status));
            }
            shipDepthWidth = width;
            shipDepthHeight = height;
        }
        return shipDepthTexture;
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

    private static GpuMesh mesh(TrafficAssets.ShipModel model) {
        return MESHES.computeIfAbsent(model.id(),
                ignored -> upload(TrafficRenderer.resolveGeometry(model)));
    }

    private static GpuMesh upload(TrafficModelBaker.Geometry geometry) {
        // Keep the distant pass visually consistent with vanilla: it uploads the
        // exact baked vertices and atlas UVs, not the converter's old guessed cubes.
        // Cutout and translucent block geometry remains opaque in this pass, as before.
        FloatBuilder opaque = new FloatBuilder();
        appendBakedQuads(opaque, geometry.solid());
        appendBakedQuads(opaque, geometry.cutout());
        appendBakedQuads(opaque, geometry.translucent());
        return new GpuMesh(uploadPart(opaque), new MeshPart(0, 0, 0));
    }

    private static void appendBakedQuads(FloatBuilder out, List<TrafficModelBaker.Quad> quads) {
        for (TrafficModelBaker.Quad quad : quads) {
            TrafficModelBaker.Vertex[] v = quad.vertices();
            if (v.length != 4) continue;
            var direction = quad.direction();
            float nx = direction == null ? 0.0F : direction.getStepX();
            float ny = direction == null ? 1.0F : direction.getStepY();
            float nz = direction == null ? 0.0F : direction.getStepZ();
            if (direction == null) {
                float ax = v[1].x() - v[0].x(), ay = v[1].y() - v[0].y(), az = v[1].z() - v[0].z();
                float bx = v[2].x() - v[0].x(), by = v[2].y() - v[0].y(), bz = v[2].z() - v[0].z();
                nx = ay * bz - az * by;
                ny = az * bx - ax * bz;
                nz = ax * by - ay * bx;
                float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (length > 1.0e-6F) { nx /= length; ny /= length; nz /= length; }
            }
            addBakedVertex(out, v[0], nx, ny, nz);
            addBakedVertex(out, v[1], nx, ny, nz);
            addBakedVertex(out, v[2], nx, ny, nz);
            addBakedVertex(out, v[0], nx, ny, nz);
            addBakedVertex(out, v[2], nx, ny, nz);
            addBakedVertex(out, v[3], nx, ny, nz);
        }
    }

    private static void addBakedVertex(FloatBuilder out, TrafficModelBaker.Vertex vertex,
                                       float nx, float ny, float nz) {
        out.add(vertex.x(), vertex.y(), vertex.z(), nx, ny, nz, vertex.u(), vertex.v());
    }

    private static TextureAtlasSprite spriteForFace(Minecraft minecraft, String modelId,
                                                       TrafficAssets.ModelCube cube, String face) {
        Identifier textureId = TrafficRenderer.faceTextureId(cube.texture(), face);
        TextureAtlasSprite sprite = minecraft.getAtlasManager().get(
                new SpriteId(TextureAtlas.LOCATION_BLOCKS, textureId));
        TrafficDiagnostics.texture(modelId, cube, face, textureId, sprite);
        return sprite;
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
        drawPart(mvpLocation, mvp, part);
    }

    private static void drawPart(Matrix4f mvp, Matrix4f depthMvp, MeshPart part) {
        if (part.vertexCount() == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matrix = mvp.get(stack.mallocFloat(16));
            glUniformMatrix4fv(mvpLocation, false, matrix);
            FloatBuffer depthMatrix = depthMvp.get(stack.mallocFloat(16));
            glUniformMatrix4fv(depthMvpLocation, false, depthMatrix);
        }
        glBindVertexArray(part.vao());
        glDrawArrays(GL_TRIANGLES, 0, part.vertexCount());
    }

    private static void drawPart(int mvpUniform, Matrix4f mvp, MeshPart part) {
        if (part.vertexCount() == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer matrix = mvp.get(stack.mallocFloat(16));
            glUniformMatrix4fv(mvpUniform, false, matrix);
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
        // Match the near renderer: one complete atlas sprite per source block tile.
        int uSteps = Math.max(1, (int) Math.ceil(Math.sqrt(
                (bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az)) - 1.0e-5));
        int vSteps = Math.max(1, (int) Math.ceil(Math.sqrt(
                (dx - ax) * (dx - ax) + (dy - ay) * (dy - ay) + (dz - az) * (dz - az)) - 1.0e-5));
        float u0 = sprite.getU0(), u1 = sprite.getU1();
        float v0 = sprite.getV0(), v1 = sprite.getV1();
        for (int u = 0; u < uSteps; u++) {
            float ua = u / (float) uSteps, ub = (u + 1) / (float) uSteps;
            for (int v = 0; v < vSteps; v++) {
                float va = v / (float) vSteps, vb = (v + 1) / (float) vSteps;
                float[] p0 = bilerp(ax, ay, az, bx, by, bz, cx, cy, cz, dx, dy, dz, ua, va);
                float[] p1 = bilerp(ax, ay, az, bx, by, bz, cx, cy, cz, dx, dy, dz, ub, va);
                float[] p2 = bilerp(ax, ay, az, bx, by, bz, cx, cy, cz, dx, dy, dz, ub, vb);
                float[] p3 = bilerp(ax, ay, az, bx, by, bz, cx, cy, cz, dx, dy, dz, ua, vb);
                out.add(p0[0],p0[1],p0[2],nx,ny,nz,u0,v1);
                out.add(p1[0],p1[1],p1[2],nx,ny,nz,u1,v1);
                out.add(p2[0],p2[1],p2[2],nx,ny,nz,u1,v0);
                out.add(p0[0],p0[1],p0[2],nx,ny,nz,u0,v1);
                out.add(p2[0],p2[1],p2[2],nx,ny,nz,u1,v0);
                out.add(p3[0],p3[1],p3[2],nx,ny,nz,u0,v0);
            }
        }
    }

    private static float[] bilerp(float ax, float ay, float az, float bx, float by, float bz,
                                  float cx, float cy, float cz, float dx, float dy, float dz,
                                  float u, float v) {
        float abx = ax + (bx - ax) * u, aby = ay + (by - ay) * u, abz = az + (bz - az) * u;
        float dcx = dx + (cx - dx) * u, dcy = dy + (cy - dy) * u, dcz = dz + (cz - dz) * u;
        return new float[] {abx + (dcx - abx) * v, aby + (dcy - aby) * v, abz + (dcz - abz) * v};
    }

    private static int blockAtlasTextureId() {
        // In 26.3 AtlasManager.getAtlasOrThrow expects an atlas ID, while
        // TextureAtlas.LOCATION_BLOCKS is the atlas texture resource ID.
        // Resolve the atlas by its actual texture location instead.
        var manager = Minecraft.getInstance().getAtlasManager();
        TextureAtlas atlas = cachedBlockAtlas;
        if (atlas == null || !(atlas.getTexture() instanceof GlTexture cachedTexture)
                || cachedTexture.isClosed()) {
            TextureAtlas[] found = new TextureAtlas[1];
            manager.forEach((atlasId, candidate) -> {
                if (TextureAtlas.LOCATION_BLOCKS.equals(candidate.location())) {
                    found[0] = candidate;
                }
            });
            atlas = found[0];
            cachedBlockAtlas = atlas;
        }

        if (atlas == null) {
            LOGGER.warn("Sky Traffic could not find the block atlas in AtlasManager");
            return 0;
        }

        var texture = atlas.getTexture();
        if (texture instanceof GlTexture glTexture && !glTexture.isClosed()) {
            return glTexture.glId();
        }

        LOGGER.warn("Sky Traffic Voxy renderer requires the OpenGL texture backend; block atlas is {}",
                texture == null ? "not initialized" : texture.getClass().getName());
        return 0;
    }

    private record MeshPart(int vao, int vbo, int vertexCount) { }
    private record GpuMesh(MeshPart opaque, MeshPart translucent) { }
    private record DrawCommand(GpuMesh mesh, Matrix4f mvp, Matrix4f depthMvp,
                               float blockLight, float skyLight, double distanceSq) {
        DrawCommand(GpuMesh mesh, Matrix4f mvp) {
            this(mesh, mvp, mvp, 0.0F, 1.0F, 0.0);
        }

        DrawCommand(GpuMesh mesh, Matrix4f mvp, float blockLight, float skyLight, double distanceSq) {
            this(mesh, mvp, mvp, blockLight, skyLight, distanceSq);
        }
    }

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
