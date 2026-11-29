package dev.skytraffic;

/**
 * Одна полоса движения (прямая A->B) плюс зоны появления/исчезновения.
 * Основной отрезок: (ax,ay,az) -> (bx,by,bz). Корабль появляется за margin блоков до A
 * и исчезает через margin блоков после B (вдоль того же направления).
 */
public record Lane(
        String id,
        double ax, double ay, double az,
        double bx, double by, double bz,
        double margin,      // длина зоны появления/исчезновения, блоков (у тебя 50)
        double spacing,     // желаемый интервал между кораблями, блоков (у тебя 73)
        long seed,
        double phase,       // сдвиг вдоль полосы, блоков
        double[] modelWeights // веса типов моделей, индекс = номер модели
) {
    public double mainLength() {
        return Math.sqrt(sq(bx - ax) + sq(by - ay) + sq(bz - az));
    }

    /** Полная длина с зонами появления и исчезновения. */
    public double totalLength() {
        return mainLength() + 2 * margin;
    }

    /** Число кораблей на полосе: округляем, чтобы интервал был ровным и на стыке цикла. */
    public int shipCount() {
        return Math.max(1, (int) Math.round(totalLength() / spacing));
    }

    /** Реальный интервал: L / N (чуть отличается от заданного, зато без "дыры" на стыке). */
    public double effectiveSpacing() {
        return totalLength() / shipCount();
    }

    private static double sq(double v) {
        return v * v;
    }
}
