package dev.skytraffic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Loads immutable traffic definitions and model geometry from the mod jar. */
public final class TrafficAssets {
    private final List<ShipModel> models;
    private final List<Lane> lanes;
    private final double speedBlocksPerTick;

    private TrafficAssets(List<ShipModel> models, List<Lane> lanes, double speedBlocksPerTick) {
        this.models = List.copyOf(models);
        this.lanes = List.copyOf(lanes);
        this.speedBlocksPerTick = speedBlocksPerTick;
    }

    public static TrafficAssets load() {
        try {
            JsonObject config = readObject("traffic.json");
            double speed = config.get("speedBlocksPerTick").getAsDouble();

            List<ShipModel> models = new ArrayList<>();
            JsonArray modelDefs = requiredArray(config, "models");
            for (JsonElement element : modelDefs) {
                JsonObject def = element.getAsJsonObject();
                String id = def.get("id").getAsString();
                String resource = def.get("file").getAsString();
                JsonObject model = readObject(resource);
                if (!"skytraffic-model-1".equals(model.get("format").getAsString())) {
                    throw new IllegalStateException("Unsupported model format: " + resource);
                }
                JsonArray size = requiredArray(model, "size");
                List<ModelCube> cubes = readCubes(requiredArray(model, "cubes"));
                List<ModelBlock> inventory = model.has("blockInventory")
                        ? readInventory(requiredArray(model, "blockInventory")) : List.of();
                List<ModelBlockInstance> blockInstances = model.has("blockInstances")
                        ? readBlockInstances(requiredArray(model, "blockInstances")) : List.of();
                double sizeX = size.get(0).getAsDouble();
                double sizeY = size.get(1).getAsDouble();
                double sizeZ = size.get(2).getAsDouble();
                String lengthAxis = model.get("lengthAxis").getAsString();
                double rotationDegrees = model.has("rotationDegrees")
                        ? model.get("rotationDegrees").getAsDouble()
                        : ("x".equals(lengthAxis) ? -90.0 : 0.0);
                models.add(new ShipModel(id, resource, sizeX, sizeY, sizeZ, lengthAxis,
                        rotationDegrees, cubes, inventory, blockInstances));
            }

            double[] weights = new double[models.size()];
            for (int i = 0; i < modelDefs.size(); i++) {
                weights[i] = modelDefs.get(i).getAsJsonObject().get("weight").getAsDouble();
            }

            List<Lane> lanes = new ArrayList<>();
            for (JsonElement element : requiredArray(config, "lanes")) {
                JsonObject lane = element.getAsJsonObject();
                JsonArray from = requiredArray(lane, "from");
                JsonArray to = requiredArray(lane, "to");
                lanes.add(new Lane(
                        lane.get("id").getAsString(),
                        from.get(0).getAsDouble(), from.get(1).getAsDouble(), from.get(2).getAsDouble(),
                        to.get(0).getAsDouble(), to.get(1).getAsDouble(), to.get(2).getAsDouble(),
                        lane.get("marginBlocks").getAsDouble(),
                        lane.get("spacing").getAsDouble(),
                        lane.get("seed").getAsLong(),
                        lane.get("phase").getAsDouble(),
                        weights.clone()));
            }
            if (lanes.isEmpty()) throw new IllegalStateException("traffic.json has no lanes");
            return new TrafficAssets(models, lanes, speed);
        } catch (IOException | RuntimeException exception) {
            throw new IllegalStateException("Could not load Sky Traffic assets", exception);
        }
    }

    private static List<ModelCube> readCubes(JsonArray array) {
        List<ModelCube> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            JsonObject cube = element.getAsJsonObject();
            JsonArray from = requiredArray(cube, "from");
            JsonArray to = requiredArray(cube, "to");
            Set<String> faces = requiredArray(cube, "faces").asList().stream()
                    .map(JsonElement::getAsString).collect(Collectors.toUnmodifiableSet());
            String blockId = cube.has("block") ? cube.get("block").getAsString() : "unknown";
            if ("minecraft:light".equals(blockId)) continue;
            result.add(new ModelCube(
                    from.get(0).getAsFloat(), from.get(1).getAsFloat(), from.get(2).getAsFloat(),
                    to.get(0).getAsFloat(), to.get(1).getAsFloat(), to.get(2).getAsFloat(),
                    cube.get("tex").getAsString(), faces, blockId,
                    cube.has("properties") ? cube.get("properties").toString() : "{}"));
        }
        return List.copyOf(result);
    }

    private static List<ModelBlockInstance> readBlockInstances(JsonArray array) {
        List<ModelBlockInstance> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            JsonObject block = element.getAsJsonObject();
            if ("minecraft:light".equals(block.get("block").getAsString())) continue;
            JsonArray at = requiredArray(block, "at");
            result.add(new ModelBlockInstance(
                    at.get(0).getAsFloat(), at.get(1).getAsFloat(), at.get(2).getAsFloat(),
                    block.get("block").getAsString(), block.get("properties").toString()));
        }
        return List.copyOf(result);
    }

    private static List<ModelBlock> readInventory(JsonArray array) {
        List<ModelBlock> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            JsonObject block = element.getAsJsonObject();
            if ("minecraft:light".equals(block.get("block").getAsString())) continue;
            result.add(new ModelBlock(block.get("block").getAsString(),
                    block.get("properties").toString(), block.get("count").getAsInt()));
        }
        return List.copyOf(result);
    }

    private static JsonObject readObject(String path) throws IOException {
        try (InputStream stream = TrafficAssets.class.getClassLoader().getResourceAsStream(path)) {
            if (stream == null) throw new IOException("Missing mod resource: " + path);
            try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        }
    }

    private static JsonArray requiredArray(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonArray()) {
            throw new IllegalStateException("Expected array property: " + key);
        }
        return value.getAsJsonArray();
    }

    public int modelCount() { return models.size(); }
    public int laneCount() { return lanes.size(); }
    public List<ShipModel> models() { return models; }
    public List<Lane> lanes() { return lanes; }
    public double speedBlocksPerTick() { return speedBlocksPerTick; }

    public record ModelCube(float x0, float y0, float z0, float x1, float y1, float z1,
                            String texture, Set<String> faces, String blockId, String properties) { }

    public record ModelBlock(String blockId, String properties, int count) { }

    public record ModelBlockInstance(float x, float y, float z, String blockId, String properties) { }

    public record ShipModel(String id, String resource, double sizeX, double sizeY,
                            double sizeZ, String lengthAxis, double rotationDegrees, List<ModelCube> cubes,
                            List<ModelBlock> inventory, List<ModelBlockInstance> blockInstances) {
        public ShipModel {
            cubes = List.copyOf(cubes);
            inventory = List.copyOf(inventory);
            blockInstances = List.copyOf(blockInstances);
        }
    }
}
