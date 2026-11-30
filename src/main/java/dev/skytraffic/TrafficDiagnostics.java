package dev.skytraffic;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** File-based diagnostics for model conversion, texture resolution and render snapshots. */
public final class TrafficDiagnostics {
    private static BufferedWriter writer;
    private static final Set<String> textureEntries = new HashSet<>();
    private static long lastFrameLogNanos;

    private TrafficDiagnostics() { }

    public static synchronized void start(TrafficAssets assets) {
        try {
            Path log = FabricLoader.getInstance().getGameDir().resolve("logs").resolve("sky-traffic-debug.log");
            Files.createDirectories(log.getParent());
            writer = Files.newBufferedWriter(log, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            write("Sky Traffic diagnostic log");
            write("Started: " + Instant.now());
            write("Game directory: " + FabricLoader.getInstance().getGameDir());
            for (TrafficAssets.ShipModel model : assets.models()) {
                Map<String, Integer> inventory = new HashMap<>();
                if (!model.inventory().isEmpty()) {
                    for (TrafficAssets.ModelBlock block : model.inventory()) {
                        inventory.put(block.blockId() + " | state=" + block.properties(), block.count());
                    }
                } else {
                    for (TrafficAssets.ModelCube cube : model.cubes()) {
                        String key = cube.blockId() + " | state=" + cube.properties();
                        inventory.merge(key, 1, Integer::sum);
                    }
                }
                Map<String, String> textures = new HashMap<>();
                for (TrafficAssets.ModelCube cube : model.cubes()) {
                    textures.put(cube.blockId() + " | state=" + cube.properties(), cube.texture());
                }
                write("MODEL " + model.id() + " source=" + model.resource()
                        + " sourceBlocks=" + inventory.values().stream().mapToInt(Integer::intValue).sum()
                        + " cubes=" + model.cubes().size() + " uniqueBlockStates=" + inventory.size());
                inventory.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                        write("BLOCK " + model.id() + " count=" + entry.getValue() + " " + entry.getKey()
                                + " guessedTexture=" + textures.getOrDefault(entry.getKey(), "NO_VISIBLE_CUBE")));
            }
            write("End of source block inventory; texture resolution details follow.");
        } catch (IOException error) {
            SkyTrafficClient.LOGGER.error("Could not create Sky Traffic diagnostic log", error);
        }
    }

    public static synchronized void texture(String modelId, TrafficAssets.ModelCube cube,
                                             String face, Identifier requested, TextureAtlasSprite sprite) {
        if (writer == null) return;
        String actual = spriteName(sprite);
        String key = modelId + "|" + cube.blockId() + "|" + cube.properties() + "|"
                + requested + "|" + actual + "|" + face;
        if (!textureEntries.add(key)) return;
        write((requested.toString().equals(actual) ? "SPRITE " : "SPRITE_MISMATCH ")
                + "model=" + modelId + " block=" + cube.blockId()
                + " state=" + cube.properties() + " face=" + face
                + " requested=" + requested + " atlasSprite=" + actual);
    }

    public static synchronized void frameSnapshot(double partialTick, List<TrafficSim.Ship> ships) {
        if (writer == null) return;
        long now = System.nanoTime();
        if (now - lastFrameLogNanos < 5_000_000_000L) return;
        lastFrameLogNanos = now;
        String sample = ships.isEmpty() ? "none" : ships.getFirst().index() + ":"
                + String.format(java.util.Locale.ROOT, "%.3f,%.3f,%.3f",
                ships.getFirst().x(), ships.getFirst().y(), ships.getFirst().z());
        write("FRAME partialTick=" + String.format(java.util.Locale.ROOT, "%.4f", partialTick)
                + " ships=" + ships.size() + " firstShip=" + sample);
    }

    private static String spriteName(TextureAtlasSprite sprite) {
        return sprite.contents().name().toString();
    }

    private static void write(String line) {
        try {
            writer.write("[" + Instant.now() + "] " + line);
            writer.newLine();
            writer.flush();
        } catch (IOException error) {
            SkyTrafficClient.LOGGER.error("Could not write Sky Traffic diagnostic log", error);
            try { writer.close(); } catch (IOException ignored) { }
            writer = null;
        }
    }
}
