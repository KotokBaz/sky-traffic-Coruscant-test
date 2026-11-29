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
    private static final double FAR_LOD_DISTANCE = 192.0;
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

        List<TrafficSim.Ship> ships = entityManager.snapshot(context.levelState().worldPartialTicks);
        frameShips = ships;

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
            boolean useFarLod = distanceSq >= FAR_LOD_DISTANCE * FAR_LOD_DISTANCE
                    && hasUsableFarLod(model);
            ResolvedGeometry geometry = resolveGeometry(model, useFarLod);

            poses.pushPose();
            poses.translate(dx, dy, dz);
            // Source models have their length on local +X; the route is +Z.
            poses.rotateDegrees(Axis.YP, -90.0F);
            float scale = (float) ship.scale();
            poses.scale(scale, scale, scale);
            poses.translate(-model.sizeX() / 2.0, -model.sizeY() / 2.0, -model.sizeZ() / 2.0);

            BlockPos lightPos = BlockPos.containing(ship.x(), ship.y(), ship.z());
            int packedLight = LightCoordsUtil.pack(
                    level.getBrightness(LightLayer.BLOCK, lightPos),
                    level.getBrightness(LightLayer.SKY, lightPos));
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

    static TrafficAssets assets() { return assets; }

    static List<TrafficSim.Ship> frameShips() { return frameShips; }

    private static ResolvedGeometry resolveGeometry(TrafficAssets.ShipModel model, boolean farLod) {
        String cacheKey = model.id() + (farLod ? ":far" : ":full");
        return GEOMETRY_CACHE.computeIfAbsent(cacheKey, ignored -> {
            Minecraft minecraft = Minecraft.getInstance();
            List<TrafficAssets.ModelCube> source = farLod ? model.lodFar() : model.cubes();
            float scaleX = 1.0F, scaleY = 1.0F, scaleZ = 1.0F;
            if (farLod) {
                float maxX = (float) source.stream().mapToDouble(TrafficAssets.ModelCube::x1).max().orElse(0);
                float maxY = (float) source.stream().mapToDouble(TrafficAssets.ModelCube::y1).max().orElse(0);
                float maxZ = (float) source.stream().mapToDouble(TrafficAssets.ModelCube::z1).max().orElse(0);
                scaleX = (float) model.sizeX() / maxX;
                scaleY = (float) model.sizeY() / maxY;
                scaleZ = (float) model.sizeZ() / maxZ;
            }
            final float sx = scaleX, sy = scaleY, sz = scaleZ;
            List<ResolvedCube> resolved = source.stream().map(cube -> {
                TrafficAssets.ModelCube geometryCube = farLod
                        ? new TrafficAssets.ModelCube(
                                cube.x0() * sx, cube.y0() * sy, cube.z0() * sz,
                                cube.x1() * sx, cube.y1() * sy, cube.z1() * sz,
                                cube.texture(), cube.faces())
                        : cube;
                Map<String, TextureAtlasSprite> faceSprites = new HashMap<>();
                for (String face : geometryCube.faces()) {
                    Identifier textureId = faceTextureId(geometryCube.texture(), face);
                    TextureAtlasSprite sprite = minecraft.getAtlasManager()
                            .get(new SpriteId(TextureAtlas.LOCATION_BLOCKS, textureId));
                    faceSprites.put(face, sprite);
                }
                return new ResolvedCube(geometryCube, Map.copyOf(faceSprites));
            }).toList();
            Identifier atlasTexture = resolved.getFirst().faceSprites().values().iterator().next().atlasLocation();
            List<ResolvedCube> opaque = resolved.stream()
                    .filter(cube -> !isTranslucentTexture(cube.cube().texture())).toList();
            List<ResolvedCube> translucent = resolved.stream()
                    .filter(cube -> isTranslucentTexture(cube.cube().texture())).toList();
            return new ResolvedGeometry(opaque, translucent,
                    RenderTypes.entitySolid(atlasTexture), RenderTypes.entityTranslucent(atlasTexture));
        });
    }

    static boolean hasUsableFarLod(TrafficAssets.ShipModel model) {
        if (model.lodFar().isEmpty()) return false;
        double maxX = 0, maxY = 0, maxZ = 0;
        for (TrafficAssets.ModelCube cube : model.lodFar()) {
            maxX = Math.max(maxX, cube.x1());
            maxY = Math.max(maxY, cube.y1());
            maxZ = Math.max(maxZ, cube.z1());
        }
        return maxX > 0 && maxY > 0 && maxZ > 0
                && maxX <= model.sizeX() * 1.10
                && maxY <= model.sizeY() * 1.10
                && maxZ <= model.sizeZ() * 1.10;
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
        if (path.equals("minecraft:block/verdant_froglight") || path.equals("block/verdant_froglight")) {
            suffix = face.equals("up") ? "top" : face.equals("down") ? "bottom" : "side";
        } else if (path.equals("minecraft:block/jukebox") || path.equals("block/jukebox")) {
            suffix = face.equals("up") ? "top" : face.equals("down") ? "bottom" : "side";
        }

        if (suffix == null) return Identifier.parse(namespace + ":" + path);
        return Identifier.parse(namespace + ":" + path + "_" + suffix);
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
                quad(buffer, pose, sprite, packedLight, alpha, -1, 0, 0,
                        x0,y0,z0, u0,v1, x0,y0,z1, u1,v1,
                        x0,y1,z1, u1,v0, x0,y1,z0, u0,v0);
            }
            if (cube.faces().contains("east")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("east");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                quad(buffer, pose, sprite, packedLight, alpha, 1, 0, 0,
                        x1,y0,z1, u0,v1, x1,y0,z0, u1,v1,
                        x1,y1,z0, u1,v0, x1,y1,z1, u0,v0);
            }
            if (cube.faces().contains("down")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("down");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                quad(buffer, pose, sprite, packedLight, alpha, 0, -1, 0,
                        x0,y0,z1, u0,v1, x0,y0,z0, u0,v0,
                        x1,y0,z0, u1,v0, x1,y0,z1, u1,v1);
            }
            if (cube.faces().contains("up")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("up");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                quad(buffer, pose, sprite, packedLight, alpha, 0, 1, 0,
                        x0,y1,z0, u0,v1, x0,y1,z1, u0,v0,
                        x1,y1,z1, u1,v0, x1,y1,z0, u1,v1);
            }
            if (cube.faces().contains("north")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("north");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                quad(buffer, pose, sprite, packedLight, alpha, 0, 0, -1,
                        x1,y0,z0, u0,v1, x0,y0,z0, u1,v1,
                        x0,y1,z0, u1,v0, x1,y1,z0, u0,v0);
            }
            if (cube.faces().contains("south")) {
                TextureAtlasSprite sprite = resolved.faceSprites().get("south");
                float u0 = sprite.getU0(), u1 = sprite.getU1();
                float v0 = sprite.getV0(), v1 = sprite.getV1();
                quad(buffer, pose, sprite, packedLight, alpha, 0, 0, 1,
                        x0,y0,z1, u0,v1, x1,y0,z1, u1,v1,
                        x1,y1,z1, u1,v0, x0,y1,z1, u0,v0);
            }
        }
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
