package dev.skytraffic;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Renders client-side traffic entities using cached model geometry. */
public final class TrafficRenderer {
    // Vanilla only owns the near field; the optional Voxy pass owns the distant field.
    private static final double MAX_RENDER_DISTANCE = 384.0;
    private static final Map<String, ResolvedGeometry> GEOMETRY_CACHE = new ConcurrentHashMap<>();
    private static TrafficAssets assets;
    private static ClientLevel boundLevel;
    private static TrafficEntityManager entityManager;
    private static volatile List<TrafficSim.Ship> frameShips = List.of();

    private TrafficRenderer() { }

    public static void register(TrafficAssets loadedAssets) {
        assets = loadedAssets;
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientLevel level = client.level;
            if (level == null) {
                boundLevel = null;
                entityManager = null;
                frameShips = List.of();
                return;
            }
            ensureEntityManager(level, level.getGameTime());
            entityManager.tick(level.getGameTime());
            // Keep the Voxy path supplied even if vanilla's submit-collection
            // stage is skipped while the camera is outside loaded vanilla chunks.
            frameShips = entityManager.snapshot(0.0);
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(TrafficRenderer::render);
    }

    private static void ensureEntityManager(ClientLevel level, long gameTime) {
        if (level == null) return;
        if (entityManager == null || boundLevel != level) {
            boundLevel = level;
            entityManager = new TrafficEntityManager(assets, gameTime);
            frameShips = List.of();
            SkyTrafficClient.LOGGER.info("Created {} client-side traffic entities", entityManager.size());
        }
    }

    private static void render(LevelRenderContext context) {
        TrafficAssets current = assets;
        if (current == null || current.lanes().isEmpty()) return;

        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null) return;
        ensureEntityManager(level, context.levelState().gameTime);
        entityManager.tick(context.levelState().gameTime);

        List<TrafficSim.Ship> ships = frameShips(context.levelState().worldPartialTicks);

        Vec3 camera = context.levelState().cameraRenderState.pos;
        double cameraX = camera.x;
        double cameraY = camera.y;
        double cameraZ = camera.z;

        // Submit opaque traffic from far to near. The depth buffer remains
        // authoritative, but deterministic ordering also protects renderers
        // that batch custom geometry without preserving submission order.
        ships = ships.stream()
                .sorted(Comparator.comparingDouble((TrafficSim.Ship ship) -> {
                    double dx = ship.x() - cameraX;
                    double dy = ship.y() - cameraY;
                    double dz = ship.z() - cameraZ;
                    return dx * dx + dy * dy + dz * dz;
                }).reversed())
                .toList();

        PoseStack poses = context.poseStack();
        for (TrafficSim.Ship ship : ships) {
            if (ship.scale() <= 0.001) continue;

            double dx = ship.x() - cameraX;
            double dy = ship.y() - cameraY;
            double dz = ship.z() - cameraZ;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            if (distanceSq > MAX_RENDER_DISTANCE * MAX_RENDER_DISTANCE) continue;

            TrafficAssets.ShipModel model = current.models().get(ship.modelIndex());
            ResolvedGeometry geometry = resolveGeometry(model);

            poses.pushPose();
            poses.translate(dx, dy, dz);
            // Convert the source model's detected horizontal length axis to route +Z.
            poses.rotateDegrees(Axis.YP, "x".equals(model.lengthAxis()) ? -90.0F : 0.0F);
            float scale = (float) ship.scale();
            poses.scale(scale, scale, scale);
            poses.translate(-model.sizeX() / 2.0, -model.sizeY() / 2.0, -model.sizeZ() / 2.0);

            float[] light = skyAndBlockLight(level, ship.x(), ship.y(), ship.z());
            int packedLight = LightCoordsUtil.pack(Math.round(light[0] * 15.0F), Math.round(light[1] * 15.0F));
            if (!geometry.opaqueCubes().isEmpty()) {
                context.submitNodeCollector().submitCustomGeometry(
                        poses, geometry.opaqueRenderType(),
                        (pose, buffer) -> emitModel(geometry.opaqueCubes(), pose, buffer, packedLight, 255));
            }
            if (!geometry.translucentCubes().isEmpty()) {
                context.submitNodeCollector().submitCustomGeometry(
                        poses, geometry.translucentRenderType(),
                        (pose, buffer) -> emitModel(geometry.translucentCubes(), pose, buffer, packedLight, 112));
            }
            poses.popPose();
        }
    }

    /**
     * Block and sky light as 0..1 values, in that order. Ships far from the player
     * sit in chunks that are not loaded, where the light engine reports 0 and would
     * render them black, so assume open sky and no block light there.
     */
    static float[] skyAndBlockLight(ClientLevel level, double x, double y, double z) {
        if (level == null) return new float[] {0.0F, 1.0F};
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!level.hasChunkAt(pos)) return new float[] {0.0F, 1.0F};
        return new float[] {
                level.getBrightness(LightLayer.BLOCK, pos) / 15.0F,
                level.getBrightness(LightLayer.SKY, pos) / 15.0F};
    }

    static TrafficAssets assets() { return assets; }

    static List<TrafficSim.Ship> frameShips() { return frameShips; }

    /** Fresh interpolated snapshot for render hooks that run even when vanilla submit collection is skipped. */
    public static List<TrafficSim.Ship> frameShips(double partialTick) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || assets == null) return List.of();
        ensureEntityManager(level, level.getGameTime());
        entityManager.tick(level.getGameTime());
        List<TrafficSim.Ship> snapshot = entityManager.snapshot(partialTick);
        frameShips = snapshot;
        TrafficDiagnostics.frameSnapshot(partialTick, snapshot);
        return snapshot;
    }

    private static ResolvedGeometry resolveGeometry(TrafficAssets.ShipModel model) {
        return GEOMETRY_CACHE.computeIfAbsent(model.id(), ignored -> {
            Minecraft minecraft = Minecraft.getInstance();
            List<ResolvedCube> resolved = model.cubes().stream().map(cube -> {
                Map<String, TextureAtlasSprite> faceSprites = new HashMap<>();
                for (String face : cube.faces()) {
                    Identifier textureId = faceTextureId(cube.texture(), face);
                    TextureAtlasSprite sprite = minecraft.getAtlasManager()
                            .get(new SpriteId(TextureAtlas.LOCATION_BLOCKS, textureId));
                    TrafficDiagnostics.texture(model.id(), cube, face, textureId, sprite);
                    faceSprites.put(face, sprite);
                }
                return new ResolvedCube(cube, Map.copyOf(faceSprites));
            }).toList();
            Identifier atlasTexture = resolved.getFirst().faceSprites().values().iterator().next().atlasLocation();
            // Keep every ship surface opaque so other ships cannot show through it.
            List<ResolvedCube> opaque = resolved;
            List<ResolvedCube> translucent = List.of();
            return new ResolvedGeometry(opaque, translucent,
                    RenderTypes.entitySolid(atlasTexture), RenderTypes.entityTranslucent(atlasTexture));
        });
    }

    /**
     * Some vanilla block models use different sprites on their top, bottom and
     * sides. Model exports store the block texture stem, so resolve the actual
     * atlas sprite per face instead of asking the atlas for a nonexistent
     * combined sprite (for example block/verdant_froglight).
     */
    static Identifier faceTextureId(String texture, String face) {
        String namespace = "minecraft";
        String path = texture;
        int separator = texture.indexOf(':');
        if (separator >= 0) {
            namespace = texture.substring(0, separator);
            path = texture.substring(separator + 1);
        }

        String suffix = null;
        String block = path.startsWith("block/") ? path.substring(6) : path;
        if (block.equals("verdant_froglight") || block.equals("jukebox")) {
            suffix = face.equals("up") ? "top" : face.equals("down") ? "bottom" : "side";
        } else if (block.matches(".*_(log|stem|hyphae)")) {
            suffix = (face.equals("up") || face.equals("down")) ? "top" : null;
        } else if (block.equals("grass_block") || block.equals("podzol")
                || block.equals("mycelium") || block.equals("dirt_path")) {
            suffix = face.equals("up") ? "top" : face.equals("down") ? "bottom" : "side";
            if (face.equals("down")) return Identifier.parse(namespace + ":block/dirt");
        } else if (block.equals("hay_block") || block.equals("bone_block")
                || block.equals("quartz_pillar") || block.equals("purpur_pillar")) {
            suffix = (face.equals("up") || face.equals("down")) ? "top" : null;
        }

        if (suffix == null) return Identifier.parse(namespace + ":" + path);
        return Identifier.parse(namespace + ":block/" + block + "_" + suffix);
    }

    private static boolean isTranslucentTexture(String texture) {
        String path = texture.substring(texture.indexOf(':') + 1);
        return path.endsWith("_stained_glass") || path.equals("glass");
    }

    private static void emitModel(List<ResolvedCube> cubes, PoseStack.Pose pose, VertexConsumer buffer,
                                  int packedLight, int alpha) {
        for (ResolvedCube resolved : cubes) {
            TrafficAssets.ModelCube cube = resolved.cube();
            float x0 = cube.x0(), y0 = cube.y0(), z0 = cube.z0();
            float x1 = cube.x1(), y1 = cube.y1(), z1 = cube.z1();
            if (cube.faces().contains("west")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("west");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, -1, 0, 0,
                        x0,y0,z0, u0,v1, x0,y0,z1, u1,v1,
                        x0,y1,z1, u1,v0, x0,y1,z0, u0,v0);
            }
            if (cube.faces().contains("east")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("east");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, 1, 0, 0,
                        x1,y0,z1, u0,v1, x1,y0,z0, u1,v1,
                        x1,y1,z0, u1,v0, x1,y1,z1, u0,v0);
            }
            if (cube.faces().contains("down")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("down");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, 0, -1, 0,
                        x0,y0,z1, u0,v1, x0,y0,z0, u0,v0,
                        x1,y0,z0, u1,v0, x1,y0,z1, u1,v1);
            }
            if (cube.faces().contains("up")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("up");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, 0, 1, 0,
                        x0,y1,z0, u0,v1, x0,y1,z1, u0,v0,
                        x1,y1,z1, u1,v0, x1,y1,z0, u1,v1);
            }
            if (cube.faces().contains("north")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("north");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, 0, 0, -1,
                        x1,y0,z0, u0,v1, x0,y0,z0, u1,v1,
                        x0,y1,z0, u1,v0, x1,y1,z0, u0,v0);
            }
            if (cube.faces().contains("south")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("south");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                tiledQuad(buffer, pose, sprite, packedLight, alpha, 0, 0, 1,
                        x0,y0,z1, u0,v1, x1,y0,z1, u1,v1,
                        x1,y1,z1, u1,v0, x0,y1,z1, u0,v0);
            }
        }
    }

    /**
     * Greedy model compression combines adjacent equal blocks into long cuboids.
     * Split each visible face back into block-sized UV tiles so the atlas sprite
     * repeats once per source block instead of stretching across the whole cuboid.
     */
    private static void tiledQuad(VertexConsumer buffer, PoseStack.Pose pose, TextureAtlasSprite sprite,
                                  int packedLight, int alpha, float nx, float ny, float nz,
                                  float ax, float ay, float az, float au, float av,
                                  float bx, float by, float bz, float bu, float bv,
                                  float cx, float cy, float cz, float cu, float cv,
                                  float dx, float dy, float dz, float du, float dv) {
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
                quad(buffer, pose, sprite, packedLight, alpha, nx, ny, nz,
                        p0[0],p0[1],p0[2],u0,v1, p1[0],p1[1],p1[2],u1,v1,
                        p2[0],p2[1],p2[2],u1,v0, p3[0],p3[1],p3[2],u0,v0);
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

    private static void quad(VertexConsumer buffer, PoseStack.Pose pose, TextureAtlasSprite sprite, int packedLight, int alpha,
                             float nx, float ny, float nz,
                             float ax, float ay, float az, float au, float av,
                             float bx, float by, float bz, float bu, float bv,
                             float cx, float cy, float cz, float cu, float cv,
                             float dx, float dy, float dz, float du, float dv) {
        vertex(buffer, pose, ax, ay, az, au, av, nx, ny, nz, packedLight, alpha);
        vertex(buffer, pose, bx, by, bz, bu, bv, nx, ny, nz, packedLight, alpha);
        vertex(buffer, pose, cx, cy, cz, cu, cv, nx, ny, nz, packedLight, alpha);
        vertex(buffer, pose, dx, dy, dz, du, dv, nx, ny, nz, packedLight, alpha);
    }

    private static void vertex(VertexConsumer buffer, PoseStack.Pose pose,
                               float x, float y, float z, float u, float v,
                               float nx, float ny, float nz, int packedLight, int alpha) {
        buffer.addVertex(pose, x, y, z)
                .setColor((alpha << 24) | 0x00FFFFFF)
                .setUv(u, v)
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(packedLight)
                .setNormal(pose, nx, ny, nz);
    }

    private record ResolvedCube(TrafficAssets.ModelCube cube, Map<String, TextureAtlasSprite> faceSprites) { }
    private record ResolvedGeometry(List<ResolvedCube> opaqueCubes, List<ResolvedCube> translucentCubes,
                                    RenderType opaqueRenderType, RenderType translucentRenderType) { }
}
