package skytraffic;

/** Запуск без JUnit: java -cp out skytraffic.TrafficSimTest */
public class TrafficSimTest {
    static int failed = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "OK   " : "FAIL ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        // Маршрут пользователя: X=757, Y=340, Z от -2128 до 1629, зоны по 50 блоков, интервал 73
        Lane lane = new Lane("sky_1", 757, 340, -2128, 757, 340, 1629,
                50, 73, 101L, 0, new double[]{1, 3, 5});
        double speed = 3.2; // блоков/тик

        check(Math.abs(lane.mainLength() - 3757) < 1e-9, "основная длина = 3757");
        check(Math.abs(lane.totalLength() - 3857) < 1e-9, "полная длина с зонами = 3857");
        check(lane.shipCount() == 53, "кораблей на полосе = 53 (получено " + lane.shipCount() + ")");
        System.out.printf("     эффективный интервал: %.3f блока%n", lane.effectiveSpacing());

        // Все корабли в границах Z [-2178, 1679], X и Y не уходят
        boolean bounds = true, fadeOk = true;
        int full = 0, partial = 0;
        for (double t = 0; t < 20000; t += 137.3) {
            for (int i = 0; i < lane.shipCount(); i++) {
                var s = TrafficSim.compute(lane, i, t, speed);
                if (s.z() < -2178 - 1e-6 || s.z() > 1679 + 1e-6 || s.x() != 757 || s.y() != 340) bounds = false;
                if (s.scale() < 0 || s.scale() > 1) fadeOk = false;
                if (s.scale() >= 0.999) full++; else partial++;
            }
        }
        check(bounds, "позиции в границах полосы (с зонами)");
        check(fadeOk, "масштаб всегда в [0,1]");
        System.out.printf("     в полном размере %.1f%%, в зонах появления/исчезновения %.1f%%%n",
                100.0 * full / (full + partial), 100.0 * partial / (full + partial));

        // Появление: у самого начала масштаб ~0, к концу зоны ~1
        // t подбираем так, чтобы корабль 0 был ровно на s=0
        var s0 = TrafficSim.compute(lane, 0, 0, speed);
        check(Math.abs(s0.z() - (-2178)) < 1e-6 && s0.scale() < 1e-9, "в начале зоны корабль нулевого размера");
        var sEnd = TrafficSim.compute(lane, 0, (3857 - 1e-6) / speed, speed);
        check(sEnd.scale() < 1e-6, "в конце зоны корабль снова ~0");
        var sMid = TrafficSim.compute(lane, 0, 600 / speed, speed);
        check(sMid.scale() > 0.999, "в середине полосы полный размер");

        // Ровность интервала: соседние корабли по расстоянию вдоль полосы
        double t = 1234.5;
        double[] zs = new double[lane.shipCount()];
        for (int i = 0; i < zs.length; i++) zs[i] = TrafficSim.compute(lane, i, t, speed).z();
        java.util.Arrays.sort(zs);
        double minGap = 1e9;
        for (int i = 1; i < zs.length; i++) minGap = Math.min(minGap, zs[i] - zs[i - 1]);
        check(Math.abs(minGap - lane.effectiveSpacing()) < 1e-6, "интервал ровный, минимальный зазор = " + minGap);

        // Детерминированность: одинаковый вход -> одинаковый результат
        var a = TrafficSim.compute(lane, 7, 99999.25, speed);
        var b = TrafficSim.compute(lane, 7, 99999.25, speed);
        check(a.equals(b), "результат детерминирован");

        // Скорость: за 3857/3.2 тиков корабль проходит весь маршрут (~60.3 с)
        double ticks = 3857 / speed;
        System.out.printf("     полный пролёт: %.0f тиков = %.1f с%n", ticks, ticks / 20);

        // Смена модели на новом проходе происходит в момент scale≈0
        boolean swapHidden = true;
        for (int i = 0; i < lane.shipCount(); i++) {
            long prev = Long.MIN_VALUE; int prevModel = -1;
            for (double tt = 0; tt < 8000; tt += 0.5) {
                var s = TrafficSim.compute(lane, i, tt, speed);
                if (prev != Long.MIN_VALUE && s.cycle() != prev && prevModel != s.modelIndex() && s.scale() > 0.05)
                    swapHidden = false;
                prev = s.cycle(); prevModel = s.modelIndex();
            }
        }
        check(swapHidden, "смена модели происходит только когда корабль почти невидим");

        // Распределение моделей соответствует весам 1:3:5
        int[] cnt = new int[3];
        for (int i = 0; i < 53; i++) for (long c = 0; c < 400; c++) cnt[TrafficSim.pickModel(lane, i, c)]++;
        double tot = cnt[0] + cnt[1] + cnt[2];
        System.out.printf("     доли моделей: %.3f / %.3f / %.3f (ожидается 0.111 / 0.333 / 0.556)%n",
                cnt[0] / tot, cnt[1] / tot, cnt[2] / tot);
        check(Math.abs(cnt[0] / tot - 1.0 / 9) < 0.02 && Math.abs(cnt[2] / tot - 5.0 / 9) < 0.02, "веса моделей работают");

        System.out.println(failed == 0 ? "\nВСЕ ТЕСТЫ ПРОЙДЕНЫ" : "\nПРОВАЛЕНО: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
