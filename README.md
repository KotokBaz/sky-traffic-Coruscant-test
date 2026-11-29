# Sky Traffic: что уже сделано и проверено

Полный план: SKY_TRAFFIC_PROJECT.md (в чате). Здесь только реальное состояние кода.

## Готово и проверено (запускалось)
- core/: математика трафика (Lane, TrafficSim), чистая Java без Minecraft. Тесты проходят:
  `cd core && javac -d out src/main/java/skytraffic/*.java src/test/java/skytraffic/*.java && java -cp out skytraffic.TrafficSimTest`
- tools/bp_to_model.py: конвертер Axiom .bp -> JSON-модель (кубы + текстуры блоков + дальний LOD).
  `python3 -I tools/bp_to_model.py in.bp out.json`
- config/traffic.json: твой маршрут (757,340,-2128) -> (757,340,1629), зоны 50, интервал 73, скорость 3.2.

## НЕ сделано (нельзя было проверить здесь)
- Сам Fabric-мод (рендер, звук, загрузка конфига в игре). Сеть здесь закрыта для Maven Fabric и Mojang,
  скомпилировать против Minecraft 26.3 нельзя. Версии из официального блога Fabric (2026-09-15):
  Loader 0.19.5, Loom 1.17, Gradle 9.6.0, Fabric API 0.155.0+26.3. Рендер в 26.3 переписан, API нужно смотреть по месту.
