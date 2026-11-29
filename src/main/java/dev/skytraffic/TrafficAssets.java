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
import java.util.Comparator;
import java.util.LinkedHashSet;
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
                double sizeX = size.get(0).getAsDouble();
                double sizeY = size.get(1).getAsDouble();
                double sizeZ = size.get(2).getAsDouble();
                List<ModelCube> lodFar = model.has("lodFar")
                        ? readCubes(requiredArray(model, "lodFar")) : List.of();
                if (!hasUsableFarLod(lodFar, sizeX, sizeY, sizeZ)) {
                    lodFar = createFallbackFarLod(cubes);
                }
                models.add(new ShipModel(id, resource, sizeX, sizeY, sizeZ, cubes, lodFar));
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

    private static boolean hasUsableFarLod(List<ModelCube> cubes, double sizeX, double sizeY, double sizeZ) {
        if (cubes.isEmpty()) return false;
        double maxX = 0, maxY = 0, maxZ = 0;
        for (ModelCube cube : cubes) {
            maxX = Math.max(maxX, cube.x1());
            maxY = Math.max(maxY, cube.y1());
            maxZ = Math.max(maxZ, cube.z1());
        }
        return maxX > 0 && maxY > 0 && maxZ > 0
                && maxX <= sizeX * 1.10
                && maxY <= sizeY * 1.10
                && maxZ <= sizeZ * 1.10;
    }

    /**
     * Older exports may contain a copied or out-of-bounds far LOD. Build a
     * conservative fallback from the largest source cuboids, keeping a few
     * emissive/glass pieces so distant ships retain their engine signature.
     */
    private static List<ModelCube> createFallbackFarLod(List<ModelCube> cubes) {
        if (cubes.isEmpty()) return List.of();
        Comparator<ModelCube> byArea = Comparator.comparingDouble(TrafficAssets::surfaceArea).reversed();
        LinkedHashSet<ModelCube> selected = new LinkedHashSet<>();
        cubes.stream()
                .filter(cube -> isDistinctiveTexture(cube.texture()))
                .sorted(byArea)
                .limit(8)
                .forEach(selected::add);
        cubes.stream()
                .sorted(byArea)
                .filter(cube -> !selected.contains(cube))
                .limit(Math.max(0, 32 - selected.size()))
                .forEach(selected::add);
        return List.copyOf(selected);
    }

    private static double surfaceArea(ModelCube cube) {
        double x = Math.max(0, cube.x1() - cube.x0());
        double y = Math.max(0, cube.y1() - cube.y0());
        double z = Math.max(0, cube.z1() - cube.z0());
        return x * y + y * z + z * x;
    }

    private static boolean isDistinctiveTexture(String texture) {
        String path = texture.substring(texture.indexOf(':') + 1);
        return path.endsWith("_stained_glass")
                || path.contains("sea_lantern")
                || path.contains("froglight")
                || path.contains("glowstone")
                || path.contains("shroomlight")
                || path.contains("redstone_lamp");
    }

    private static List<ModelCube> readCubes(JsonArray array) {
        List<ModelCube> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            JsonObject cube = element.getAsJsonObject();
            JsonArray from = requiredArray(cube, "from");
            JsonArray to = requiredArray(cube, "to");
            Set<String> faces = requiredArray(cube, "faces").asList().stream()
                    .map(JsonElement::getAsString).collect(Collectors.toUnmodifiableSet());
            result.add(new ModelCube(
                    from.get(0).getAsFloat(), from.get(1).getAsFloat(), from.get(2).getAsFloat(),
                    to.get(0).getAsFloat(), to.get(1).getAsFloat(), to.get(2).getAsFloat(),
                    cube.get("tex").getAsString(), faces));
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
                            String texture, Set<String> faces) { }

    public record ShipModel(String id, String resource, double sizeX, double sizeY,
                            double sizeZ, List<ModelCube> cubes, List<ModelCube> lodFar) {
        public ShipModel {
            cubes = List.copyOf(cubes);
            lodFar = List.copyOf(lodFar);
        }
    }
}
