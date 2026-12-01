package dev.skytraffic;

/**
 * Чистая математика трафика: без состояния и без зависимостей от Minecraft.
 * Один и тот же результат у любого клиента при одинаковых (gameTime, seed).
 */
public final class TrafficSim {
    private TrafficSim() {}

    /** Состояние одного корабля в один момент времени. */
    public record Ship(
            int index, long cycle, int modelIndex,
            double x, double y, double z,
            double dirX, double dirY, double dirZ,
            double scale // 0..1, множитель размера на краях (появление/исчезновение)
    ) {}

    
    /** Heading in degrees: model's forward +Z aligned to the ship's travel vector. */
    public static double headingDegrees(Ship ship) {
        return Math.toDegrees(Math.atan2(ship.dirX(), ship.dirZ()));
    }

    /**
     * @param t     время мира в тиках с долей (gameTime + partialTick)
     * @param speed общая скорость, блоков в тик
     */
    public static Ship compute(Lane lane, int i, double t, double speed) {
        double total = lane.totalLength();
        double raw = t * speed + i * lane.effectiveSpacing() + lane.phase();
        double s = mod(raw, total);
        long cycle = (long) Math.floor(raw / total);

        double main = lane.mainLength();
        double ux = (lane.bx() - lane.ax()) / main;
        double uy = (lane.by() - lane.ay()) / main;
        double uz = (lane.bz() - lane.az()) / main;

        // s = 0 соответствует точке на margin блоков "до" A
        double along = s - lane.margin();
        double x = lane.ax() + ux * along;
        double y = lane.ay() + uy * along;
        double z = lane.az() + uz * along;

        double scale = 1.0;
        if (lane.margin() > 0) {
            double inFade = smoothstep(s / lane.margin());
            double outFade = smoothstep((total - s) / lane.margin());
            scale = inFade * outFade;
        }

        int model = pickModel(lane, i, cycle);
        return new Ship(i, cycle, model, x, y, z, ux, uy, uz, scale);
    }

    /** Детерминированный выбор модели по весам. Меняется на новом проходе (cycle). */
    public static int pickModel(Lane lane, int i, long cycle) {
        double[] w = lane.modelWeights();
        double sum = 0;
        for (double v : w) sum += v;
        double r = unit(hash(lane.seed(), lane.id().hashCode(), i, cycle)) * sum;
        for (int k = 0; k < w.length; k++) {
            r -= w[k];
            if (r < 0) return k;
        }
        return w.length - 1;
    }

    static double smoothstep(double x) {
        double c = Math.max(0, Math.min(1, x));
        return c * c * (3 - 2 * c);
    }

    static double mod(double a, double m) {
        double r = a % m;
        return r < 0 ? r + m : r;
    }

    /** SplitMix64-подобный хеш: быстрый и одинаковый на любой платформе. */
    static long hash(long a, long b, long c, long d) {
        long h = a * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 30); h += b * 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27); h += c * 0x94D049BB133111EBL;
        h ^= (h >>> 31); h += d * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 30); h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27); h *= 0x94D049BB133111EBL;
        h ^= (h >>> 31);
        return h;
    }

    /** long -> [0,1) */
    static double unit(long h) {
        return (h >>> 11) * (1.0 / (1L << 53));
    }
}
