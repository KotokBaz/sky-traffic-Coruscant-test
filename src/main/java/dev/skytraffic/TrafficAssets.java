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

/**
 * Loads immutable traffic definitions and model metadata from the mod jar.
 * Rendering is deliberately kept separate from asset parsing.
 */
public final class TrafficAssets {
    private final JsonObject config;
    private final List<ShipModel> models;
    private final JsonArray lanes;

    private TrafficAssets(JsonObject config, List<ShipModel> models, JsonArray lanes) {
        this.config = config;
        this.models = List.copyOf(models);
        this.lanes = lanes;
    }

    public static TrafficAssets load() {
        try {
            JsonObject config = readObject("traffic.json");
            JsonArray modelDefs = requiredArray(config, "models");
            List<ShipModel> models = new ArrayList<>();
            for (JsonElement element : modelDefs) {
                JsonObject def = element.getAsJsonObject();
                String id = def.get("id").getAsString();
                String resource = def.get("file").getAsString();
                JsonObject model = readObject(resource);
                if (!"skytraffic-model-1".equals(model.get("format").getAsString())) {
                    throw new IllegalStateException("Unsupported model format: " + resource);
                }
                JsonArray size = requiredArray(model, "size");
                JsonArray cubes = requiredArray(model, "cubes");
                models.add(new ShipModel(id, resource,
                        size.get(0).getAsDouble(),
                        size.get(1).getAsDouble(),
                        size.get(2).getAsDouble(),
                        cubes.size()));
            }
            JsonArray lanes = requiredArray(config, "lanes");
            if (lanes.isEmpty()) throw new IllegalStateException("traffic.json has no lanes");
            return new TrafficAssets(config, models, lanes);
        } catch (IOException | RuntimeException exception) {
            throw new IllegalStateException("Could not load Sky Traffic assets", exception);
        }
    }

    private static JsonObject readObject(String path) throws IOException {
        try (InputStream stream = SkyTrafficClient.class.getClassLoader().getResourceAsStream(path)) {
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
    public JsonObject config() { return config; }

    public record ShipModel(String id, String resource, double sizeX, double sizeY,
                            double sizeZ, int cubeCount) { }
}
