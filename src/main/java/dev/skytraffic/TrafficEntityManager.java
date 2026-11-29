package dev.skytraffic;

import java.util.ArrayList;
import java.util.List;

/** Owns the fixed set of lightweight client-side traffic entities for one world. */
public final class TrafficEntityManager {
    private final List<TrafficShipEntity> ships;
    private long lastTick;

    public TrafficEntityManager(TrafficAssets assets, long gameTime) {
        List<TrafficShipEntity> created = new ArrayList<>();
        for (Lane lane : assets.lanes()) {
            for (int i = 0; i < lane.shipCount(); i++) {
                created.add(new TrafficShipEntity(lane, i, assets.speedBlocksPerTick(), gameTime));
            }
        }
        this.ships = List.copyOf(created);
        this.lastTick = gameTime;
    }

    public void tick(long gameTime) {
        if (gameTime <= lastTick) return;
        for (TrafficShipEntity ship : ships) ship.tick(gameTime);
        lastTick = gameTime;
    }

    /** Snapshot shared by the vanilla and optional Voxy render paths for this frame. */
    public List<TrafficSim.Ship> snapshot(double partialTick) {
        List<TrafficSim.Ship> result = new ArrayList<>(ships.size());
        for (TrafficShipEntity ship : ships) result.add(ship.interpolated(partialTick));
        return List.copyOf(result);
    }

    public int size() {
        return ships.size();
    }
}
