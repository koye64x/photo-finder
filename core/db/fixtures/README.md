# Фикстуры индекса лиц

`face-index-v1.db` — файл индекса в формате схемы версии 1 (SQLCipher 4, сырой ключ). Он записан на JVM тестом `SqlFaceIndexJvmTest.writeFixture`. Содержимое и тестовый ключ описаны в `src/fixtureTest/kotlin/.../FaceIndexFixture.kt`. Лица синтетические, реальной биометрии в файле нет.

Файл читают JVM-тесты и инструментальные тесты на Android. Так проверяется, что носитель, подготовленный на одной платформе, читается на другой (`docs/technical-design.md`).

При изменении схемы:

1. Добавь миграцию (`.sqm`) и подними версию схемы.
2. Сгенерируй новый файл: `PHOTOFINDER_WRITE_DB_FIXTURE=<абсолютный путь>/core/db/fixtures/face-index-v2.db ./gradlew :core:db:jvmTest --tests '*writeFixture' --no-configuration-cache`.
3. Старые файлы не удаляй: новая версия должна открывать и их.
