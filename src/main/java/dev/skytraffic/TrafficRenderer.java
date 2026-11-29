package dev.skytraffic;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * First in-world renderer for the converted Axiom geometry.
 *
 * The current pass uses the source cube geometry and material-tinted solid
 * debug quads. It intentionally does not pretend the source block textures
 * are mapped yet; UV/atlas mapping is a separate follow-up.
 */
public final class TrafficRenderer {
    private static final double MAX_RENDER_DISTANCE = 640.0;
    private static final double FAR_LOD_DISTANCE_SQ = 280.0 * 280.0;
    private static TrafficAssets assets;

    private TrafficRenderer() { }

    public static void register(TrafficAssets loadedAssets) {
        assets = loadedAssets;
        LevelRenderEvents.COLLECT_SUBMITS.register(TrafficRenderer::render);
    }

    private static void render(LevelRenderContext context) {
        TrafficAssets current = assets;
        if (current == null || current.lanes().isEmpty()) return;

        Vec3 camera = context.levelState().cameraRenderState.pos;
        double cameraX = camera.x;
        double cameraY = camera.y;
        double cameraZ = camera.z;
        double time = context.levelState().gameTime + context.levelState().worldPartialTicks;

        PoseStack poses = context.poseStack();
        for (Lane lane : current.lanes()) {
            int count = lane.shipCount();
            for (int i = 0; i < count; i++) {
                TrafficSim.Ship ship = TrafficSim.compute(lane, i, time, current.speedBlocksPerTick());
                if (ship.scale() <= 0.001) continue;

                double dx = ship.x() - cameraX;
                double dy = ship.y() - cameraY;
                double dz = ship.z() - cameraZ;
                double distanceSq = dx * dx + dy * dy + dz * dz;
                if (distanceSq > MAX_RENDER_DISTANCE * MAX_RENDER_DISTANCE) continue;

                TrafficAssets.ShipModel model = current.models().get(ship.modelIndex());
                List<TrafficAssets.ModelCube> geometry = model.cubes();
                // ship_01 has a valid hand-authored far proxy. ship_02/03 share
                // suspicious copied LOD data, so retain their real source cubes.
                if (distanceSq > FAR_LOD_DISTANCE_SQ && model.id().equals("ship_01")
                        && !model.lodFar().isEmpty()) {
                    geometry = model.lodFar();
                }

                poses.pushPose();
                poses.translate(dx, dy, dz);
                // All source models have their length on local +X; the route is +Z.
                poses.rotateDegrees(Axis.YP, -90.0F);
                float scale = (float) ship.scale();
                poses.scale(scale, scale, scale);
                poses.translate(-model.sizeX() / 2.0, -model.sizeY() / 2.0, -model.sizeZ() / 2.0);

                List<TrafficAssets.ModelCube> submittedGeometry = geometry;
                context.submitNodeCollector().submitCustomGeometry(
                        poses, RenderTypes.debugFilledBox(),
                        (pose, buffer) -> emitModel(submittedGeometry, pose, buffer));
                poses.popPose();
            }
        }
    }

    private static void emitModel(List<TrafficAssets.ModelCube> cubes,
                                  PoseStack.Pose pose, VertexConsumer buffer) {
        for (TrafficAssets.ModelCube cube : cubes) {
            float x0 = cube.x0(), y0 = cube.y0(), z0 = cube.z0();
            float x1 = cube.x1(), y1 = cube.y1(), z1 = cube.z1();
            int base = materialColor(cube.texture());

            if (cube.faces().contains("west")) {
                quad(buffer, pose, shade(base, 0.78F),
                        x0,y0,z0, x0,y0,z1, x0,y1,z1, x0,y1,z0);
            }
            if (cube.faces().contains("east")) {
                quad(buffer, pose, shade(base, 0.90F),
                        x1,y0,z1, x1,y0,z0, x1,y1,z0, x1,y1,z1);
            }
            if (cube.faces().contains("down")) {
                quad(buffer, pose, shade(base, 0.58F),
                        x0,y0,z1, x0,y0,z0, x1,y0,z0, x1,y0,z1);
            }
            if (cube.faces().contains("up")) {
                quad(buffer, pose, shade(base, 1.00F),
                        x0,y1,z0, x0,y1,z1, x1,y1,z1, x1,y1,z0);
            }
            if (cube.faces().contains("north")) {
                quad(buffer, pose, shade(base, 0.82F),
                        x1,y0,z0, x0,y0,z0, x0,y1,z0, x1,y1,z0);
            }
            if (cube.faces().contains("south")) {
                quad(buffer, pose, shade(base, 0.86F),
                        x0,y0,z1, x1,y0,z1, x1,y1,z1, x0,y1,z1);
            }
        }
    }

    private static void quad(VertexConsumer buffer, PoseStack.Pose pose, int color,
                             float ax, float ay, float az, float bx, float by, float bz,
                             float cx, float cy, float cz, float dx, float dy, float dz) {
        buffer.addVertex(pose, ax, ay, az).setColor(color);
        buffer.addVertex(pose, bx, by, bz).setColor(color);
        buffer.addVertex(pose, cx, cy, cz).setColor(color);
        buffer.addVertex(pose, dx, dy, dz).setColor(color);
    }

    private static int materialColor(String texture) {
        if (texture.endsWith("polished_andesite")) return 0xFF9A9DA0;
        if (texture.endsWith("smooth_stone")) return 0xFFB8B8B2;
        if (texture.endsWith("tuff")) return 0xFF77766F;
        if (texture.endsWith("jukebox")) return 0xFF70452F;
        if (texture.endsWith("glass")) return 0xFF8CBBC6;
        return 0xFF9A9A9A;
    }

    private static int shade(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, Math.round(((argb >>> 16) & 0xFF) * factor));
        int g = Math.min(255, Math.round(((argb >>> 8) & 0xFF) * factor));
        int b = Math.min(255, Math.round((argb & 0xFF) * factor));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
