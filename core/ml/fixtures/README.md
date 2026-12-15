# Фикстуры совпадения ML на платформах

Эталонные выходы, записанные на JVM тестом `MlParityJvmTest.writeFixture`. JVM-тест и инструментальный тест на Android (`AndroidMlTest`) сравнивают с ними свои результаты, так проверяется, что ONNX Runtime и декодер фото дают на устройстве то же, что в JVM-тестах. Входы синтетические (шум и сгенерированная картинка), биометрии в файлах нет.

- `ml-parity-scene.jpg` — синтетическая сцена 320×240, закодированная ImageIO.
- `ml-parity.txt` — размер и средние по блокам 8×8 декодированной сцены, каждое 37-е значение выходов YuNet на сцене, векторы SFace для трёх шумовых кропов. Допуски — в `MlParityFixture.assertMatches`.

Перегенерировать после смены моделей, входов или JVM-декодера:

```bash
PHOTOFINDER_WRITE_ML_FIXTURE=<абсолютный путь>/core/ml/fixtures ./gradlew :core:ml:jvmTest --tests '*writeFixture' --rerun
```
