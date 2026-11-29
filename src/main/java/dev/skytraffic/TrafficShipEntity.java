package dev.skytraffic;

/**
 * Lightweight client-side traffic entity.
 *
 * It deliberately is not inserted into the Minecraft world entity list:
 * traffic ships have no collision, AI, networking or server authority.
 * Their previous/current states are ticked like entities and interpolated
 * by the renderer using the current frame's partial tick.
 */
public final class TrafficShipEntity {
    private final Lane lane;
    private final int index;
    private final double speed;
    private long lastTick;
    private TrafficSim.Ship previous;
    private TrafficSim.Ship current;

    public TrafficShipEntity(Lane lane, int index, double speed, long gameTime) {
        this.lane = lane;
        this.index = index;
        this.speed = speed;
        this.lastTick = gameTime;
        this.previous = TrafficSim.compute(lane, index, gameTime - 1.0, speed);
        this.current = TrafficSim.compute(lane, index, gameTime, speed);
    }

    public void tick(long gameTime) {
        if (gameTime <= lastTick) return;

        if (gameTime == lastTick + 1) {
            previous = current;
        } else {
            // Recover cleanly after a pause or a long client tick stall.
            previous = TrafficSim.compute(lane, index, gameTime - 1.0, speed);
        }
        current = TrafficSim.compute(lane, index, gameTime, speed);
        lastTick = gameTime;
    }

    public TrafficSim.Ship interpolated(double partialTick) {
        double alpha = Math.max(0.0, Math.min(1.0, partialTick));

        // The route wraps while the ship is hidden in its fade-out/fade-in
        // margins. Never interpolate across the entire route at that seam.
        if (previous.cycle() != current.cycle()) return current;

        return new TrafficSim.Ship(
                current.index(),
                current.cycle(),
                alpha < 0.5 ? previous.modelIndex() : current.modelIndex(),
                lerp(previous.x(), current.x(), alpha),
                lerp(previous.y(), current.y(), alpha),
                lerp(previous.z(), current.z(), alpha),
                current.dirX(),
                current.dirY(),
                current.dirZ(),
                lerp(previous.scale(), current.scale(), alpha)
        );
    }

    private static double lerp(double from, double to, double alpha) {
        return from + (to - from) * alpha;
    }
}
