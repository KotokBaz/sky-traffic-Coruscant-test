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
    private static final Set<String> bakedStateEntries = new HashSet<>();
    private static long lastFrameLogNanos;
    private static double lastRenderTime = Double.NaN;
    private static double lastX, lastY, lastZ;
    private static long lastCycle = Long.MIN_VALUE;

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

    public static synchronized void bakedState(String modelId, String blockId, String properties, int quadCount,
                                               Set<String> sprites) {
        if (writer == null) return;
        String key = modelId + "|" + blockId + "|" + properties;
        if (!bakedStateEntries.add(key)) return;
        write("BAKED_STATE model=" + modelId + " block=" + blockId + " state=" + properties
                + " quads=" + quadCount + " sprites=" + String.join(",", sprites));
    }

    public static synchronized void frameSnapshot(long gameTime, double partialTick, List<TrafficSim.Ship> ships) {
        if (writer == null) return;
        long now = System.nanoTime();
        if (now - lastFrameLogNanos < 100_000_000L) return;
        lastFrameLogNanos = now;
        if (ships.isEmpty()) {
            write("FRAME gameTime=" + gameTime + " partialTick="
                    + String.format(java.util.Locale.ROOT, "%.4f", partialTick) + " ships=0");
            return;
        }

        TrafficSim.Ship first = ships.getFirst();
        double renderTime = gameTime + partialTick;
        String delta = "initial";
        if (!Double.isNaN(lastRenderTime) && first.cycle() == lastCycle) {
            delta = String.format(java.util.Locale.ROOT, "%.3f,%.3f,%.3f",
                    first.x() - lastX, first.y() - lastY, first.z() - lastZ);
        } else if (lastCycle != Long.MIN_VALUE) {
            delta = "cycle-change";
        }
        write("FRAME gameTime=" + gameTime
                + " partialTick=" + String.format(java.util.Locale.ROOT, "%.4f", partialTick)
                + " renderTime=" + String.format(java.util.Locale.ROOT, "%.4f", renderTime)
                + " ships=" + ships.size() + " firstShip=" + first.index()
                + " cycle=" + first.cycle()
                + " pos=" + String.format(java.util.Locale.ROOT, "%.3f,%.3f,%.3f", first.x(), first.y(), first.z())
                + " delta=" + delta);
        lastRenderTime = renderTime;
        lastX = first.x();
        lastY = first.y();
        lastZ = first.z();
        lastCycle = first.cycle();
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
