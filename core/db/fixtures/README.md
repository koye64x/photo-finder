# Фикстуры индекса лиц

Файлы индекса (SQLCipher 4, сырой ключ), записанные на JVM тестом `SqlFaceIndexJvmTest.writeFixture`. Содержимое, тестовый ключ и пространство векторов описаны в `src/fixtureTest/kotlin/.../FaceIndexFixture.kt`. Лица синтетические, реальной биометрии в файлах нет.

- `face-index-v2.db` — схема версии 2: таблица `embedding_space` хранит модель, версию предобработки и размерность векторов (`sface-2021dec`, 1, 128). Текущий формат.
- `face-index-v1.db` — схема версии 1, без записи о модели. Открывается с миграцией до версии 2, данные сохраняются, но `SqlFaceIndex.open` сообщает о неизвестном пространстве векторов (`FaceIndexSpaceMismatchException`): по такому индексу не ищут.

Файлы читают JVM-тесты и инструментальные тесты на Android. Так проверяется, что носитель, подготовленный на одной платформе, читается на другой (`docs/technical-design.md`).

При изменении схемы:

1. Добавь миграцию (`.sqm`) и подними версию схемы.
2. Сгенерируй новый файл: `PHOTOFINDER_WRITE_DB_FIXTURE=<абсолютный путь>/core/db/fixtures/face-index-v3.db ./gradlew :core:db:jvmTest --tests '*writeFixture' --no-configuration-cache --rerun` и укажи его в `FaceIndexFixture.RESOURCE`.
3. Старые файлы не удаляй: новая версия должна открывать и их.
