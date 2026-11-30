package dev.skytraffic;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds ship geometry from Minecraft's own baked block-state models.
 * Geometry and per-face materials therefore follow the active resource pack.
 */
public final class TrafficModelBaker {
    private static final Direction[] DIRECTIONS = Direction.values();

    private TrafficModelBaker() { }

    public static Geometry bake(TrafficAssets.ShipModel model) {
        Minecraft minecraft = Minecraft.getInstance();
        if (model.blockInstances().isEmpty()) {
            SkyTrafficClient.LOGGER.warn("Model {} has no blockInstances; using legacy cuboid renderer", model.id());
            return Geometry.empty();
        }

        Map<String, BlockState> statesByKey = new HashMap<>();
        Map<BlockPosKey, BlockState> statesByPosition = new HashMap<>();
        for (TrafficAssets.ModelBlockInstance instance : model.blockInstances()) {
            if ("minecraft:light".equals(instance.blockId())) continue;
            BlockState state = statesByKey.computeIfAbsent(
                    instance.blockId() + "|" + instance.properties(),
                    ignored -> resolveState(instance.blockId(), instance.properties()));
            statesByPosition.put(new BlockPosKey((int) instance.x(), (int) instance.y(), (int) instance.z()), state);
        }

        List<Quad> solid = new ArrayList<>();
        List<Quad> cutout = new ArrayList<>();
        List<Quad> translucent = new ArrayList<>();
        Map<String, List<LocalQuad>> localCache = new HashMap<>();
        int missingStates = 0;

        for (TrafficAssets.ModelBlockInstance instance : model.blockInstances()) {
            if ("minecraft:light".equals(instance.blockId())) continue;
            String key = instance.blockId() + "|" + instance.properties();
            BlockState state = statesByKey.get(key);
            if (state == null || state.isAir()) continue;

            List<LocalQuad> localQuads = localCache.computeIfAbsent(key, ignored -> {
                List<LocalQuad> baked = bakeState(minecraft, state);
                java.util.Set<String> sprites = baked.stream()
                        .map(quad -> quad.sprite().contents().name().toString())
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                TrafficDiagnostics.bakedState(model.id(), instance.blockId(), instance.properties(),
                        baked.size(), sprites);
                return baked;
            });
            if (localQuads.isEmpty()) {
                missingStates++;
                continue;
            }

            int bx = (int) instance.x();
            int by = (int) instance.y();
            int bz = (int) instance.z();
            for (LocalQuad local : localQuads) {
                if (isOccluded(local, bx, by, bz, statesByPosition, minecraft.level)) continue;
                Quad placed = local.offset(instance.x(), instance.y(), instance.z());
                switch (local.layer()) {
                    case SOLID -> solid.add(placed);
                    case CUTOUT -> cutout.add(placed);
                    case TRANSLUCENT -> translucent.add(placed);
                }
            }
        }

        SkyTrafficClient.LOGGER.info(
                "Baked ship model {} from {} source blocks: solid={}, cutout={}, translucent={}, unresolved={}",
                model.id(), model.blockInstances().size(), solid.size(), cutout.size(), translucent.size(), missingStates);
        return new Geometry(List.copyOf(solid), List.copyOf(cutout), List.copyOf(translucent),
                RenderTypes.entitySolid(TextureAtlas.LOCATION_BLOCKS),
                RenderTypes.entityCutout(TextureAtlas.LOCATION_BLOCKS),
                RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS));
    }

    private static BlockState resolveState(String blockId, String propertiesJson) {
        Identifier id;
        try {
            id = Identifier.parse(blockId);
        } catch (RuntimeException exception) {
            SkyTrafficClient.LOGGER.warn("Invalid block identifier in ship model: {}", blockId);
            return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }

        Block block = BuiltInRegistries.BLOCK.getValue(id);
        if (block == null) {
            SkyTrafficClient.LOGGER.warn("Unknown block in ship model: {}", blockId);
            return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }

        BlockState state = block.defaultBlockState();
        try {
            com.google.gson.JsonObject properties = com.google.gson.JsonParser.parseString(propertiesJson).getAsJsonObject();
            for (Map.Entry<String, com.google.gson.JsonElement> entry : properties.entrySet()) {
                Property<?> property = block.getStateDefinition().getProperty(entry.getKey());
                if (property == null) {
                    SkyTrafficClient.LOGGER.debug("Ignoring unknown property {} on {}", entry.getKey(), blockId);
                    continue;
                }
                state = applyProperty(state, property, entry.getValue().getAsString());
            }
        } catch (RuntimeException exception) {
            SkyTrafficClient.LOGGER.warn("Could not parse block properties for {}: {}", blockId, propertiesJson, exception);
        }
        return state;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState applyProperty(BlockState state, Property property, String value) {
        return (BlockState) property.getValue(value)
                .map(parsed -> state.setValue(property, (Comparable) parsed))
                .orElse(state);
    }

    private static List<LocalQuad> bakeState(Minecraft minecraft, BlockState state) {
        BlockStateModel model = minecraft.getModelManager().getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(42L), parts);
        List<LocalQuad> quads = new ArrayList<>();

        for (BlockStateModelPart part : parts) {
            appendQuads(quads, part.getQuads(null));
            for (Direction direction : DIRECTIONS) {
                appendQuads(quads, part.getQuads(direction));
            }
        }
        return List.copyOf(quads);
    }

    private static void appendQuads(List<LocalQuad> output, List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            ChunkSectionLayer layer = quad.materialInfo().layer();
            Vertex[] vertices = new Vertex[4];
            for (int i = 0; i < 4; i++) {
                Vector3fc position = quad.position(i);
                long packedUv = quad.packedUV(i);
                float u = Float.intBitsToFloat((int) (packedUv >>> 32));
                float v = Float.intBitsToFloat((int) packedUv);
                vertices[i] = new Vertex(position.x(), position.y(), position.z(), u, v);
            }
            Direction direction = quad.direction();
            output.add(new LocalQuad(vertices, sprite, direction, layer));
        }
    }

    private static boolean isOccluded(LocalQuad quad, int x, int y, int z,
                                      Map<BlockPosKey, BlockState> positions,
                                      net.minecraft.world.level.BlockGetter level) {
        if (quad.direction() == null || level == null) return false;
        Direction direction = quad.direction();
        int nx = x + direction.getStepX();
        int ny = y + direction.getStepY();
        int nz = z + direction.getStepZ();
        BlockPosKey neighbourKey = new BlockPosKey(nx, ny, nz);
        BlockState neighbour = positions.get(neighbourKey);
        if (neighbour == null) return false;
        // A stair/slab/fence may occlude only part of a face. Never discard the
        // whole neighbouring quad unless the adjacent block fills its full cell.
        if (!neighbour.isCollisionShapeFullBlock(level, new net.minecraft.core.BlockPos(nx, ny, nz))) return false;

        float plane = switch (direction.getAxisDirection()) {
            case POSITIVE -> 1.0F;
            case NEGATIVE -> 0.0F;
        };
        for (Vertex vertex : quad.vertices()) {
            float coordinate = switch (direction.getAxis()) {
                case X -> vertex.x();
                case Y -> vertex.y();
                case Z -> vertex.z();
            };
            if (Math.abs(coordinate - plane) > 1.0e-4F) return false;
        }
        return true;
    }

    public static void emit(List<Quad> quads, PoseStack.Pose pose, VertexConsumer buffer, int packedLight) {
        for (Quad quad : quads) {
            Direction direction = quad.direction();
            float nx = direction == null ? 0.0F : direction.getStepX();
            float ny = direction == null ? 1.0F : direction.getStepY();
            float nz = direction == null ? 0.0F : direction.getStepZ();
            for (Vertex vertex : quad.vertices()) {
                buffer.addVertex(pose, vertex.x(), vertex.y(), vertex.z())
                        .setColor(0xFFFFFFFF)
                        .setUv(vertex.u(), vertex.v())
                        .setOverlay(OverlayTexture.NO_OVERLAY)
                        .setLight(packedLight)
                        .setNormal(pose, nx, ny, nz);
            }
        }
    }

    public record Geometry(List<Quad> solid, List<Quad> cutout, List<Quad> translucent,
                           RenderType solidType, RenderType cutoutType, RenderType translucentType) {
        static Geometry empty() {
            return new Geometry(List.of(), List.of(), List.of(), null, null, null);
        }
    }

    public record Quad(Vertex[] vertices, TextureAtlasSprite sprite, Direction direction, ChunkSectionLayer layer) { }
    private record LocalQuad(Vertex[] vertices, TextureAtlasSprite sprite, Direction direction, ChunkSectionLayer layer) {
        Quad offset(float x, float y, float z) {
            Vertex[] moved = new Vertex[4];
            for (int i = 0; i < 4; i++) {
                Vertex vertex = vertices[i];
                moved[i] = new Vertex(vertex.x() + x, vertex.y() + y, vertex.z() + z, vertex.u(), vertex.v());
            }
            return new Quad(moved, sprite, direction, layer);
        }
    }
    public record Vertex(float x, float y, float z, float u, float v) { }
    private record BlockPosKey(int x, int y, int z) { }
}
