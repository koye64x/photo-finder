package app.photofinder.core.db

import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlFaceIndexJvmTest {
    private val dir: Path = Files.createTempDirectory("face-index-test")
    private val file: Path = dir.resolve("faces.db")
    private val key = ByteArray(32) { (it * 7 + 3).toByte() }

    @AfterTest
    fun cleanUp() {
        Files.list(dir).use { files -> files.forEach { it.deleteIfExists() } }
        dir.deleteIfExists()
    }

    @Test
    fun storesAndReadsFaces() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f), face("a.jpg", 2f)))
                index.put(photo("empty.jpg", 200), emptyList())

                assertEquals(mapOf(PhotoId("a.jpg") to 100L, PhotoId("empty.jpg") to 200L), index.indexedPhotos())
                val faces = index.allFaces()
                assertEquals(2, faces.size)
                assertEquals(BoundingBox(1f, 2f, 11f, 12f), faces[0].box)
                assertEquals(1f, faces[0].embedding cosine embedding(1f), absoluteTolerance = 1e-6f)
            }
        }

    @Test
    fun putReplacesFacesOfChangedPhoto() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f), face("a.jpg", 2f)))
                index.put(photo("a.jpg", 300), listOf(face("a.jpg", 3f)))

                assertEquals(mapOf(PhotoId("a.jpg") to 300L), index.indexedPhotos())
                assertEquals(1, index.allFaces().size)
            }
        }

    @Test
    fun rejectsFacesOfAnotherPhoto() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                assertFailsWith<IllegalArgumentException> { index.put(photo("a.jpg", 1), listOf(face("b.jpg", 1f))) }
                assertTrue(index.indexedPhotos().isEmpty())
            }
        }

    @Test
    fun survivesReopen() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { it.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f))) }

            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                assertEquals(setOf(PhotoId("a.jpg")), index.indexedPhotos().keys)
                assertEquals(1, index.allFaces().size)
            }
        }

    @Test
    fun clearRemovesEverything() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f)))
                index.clear()

                assertTrue(index.indexedPhotos().isEmpty())
                assertTrue(index.allFaces().isEmpty())
            }
        }

    @Test
    fun wrongKeyCannotOpen() =
        runTest {
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { it.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f))) }
            val otherKey = key.copyOf().also { it[0] = (it[0] + 1).toByte() }

            assertFailsWith<FaceIndexUnreadableException> { openFaceIndexDriver(file, otherKey) }
        }

    @Test
    fun fileIsEncrypted() =
        runTest {
            val embedding = embedding(1f)
            SqlFaceIndex(openFaceIndexDriver(file, key)).use { index ->
                index.put(
                    photo("secret-name.jpg", 100),
                    listOf(IndexedFace(PhotoId("secret-name.jpg"), box(1f), embedding)),
                )
            }

            val bytes = file.readBytes()
            assertFalse(bytes.containsSequence("SQLite format 3".encodeToByteArray()), "Plain SQLite header found")
            assertFalse(bytes.containsSequence("secret-name".encodeToByteArray()), "Photo name stored in plain text")
            assertFalse(bytes.containsSequence(EmbeddingCodec.encode(embedding)), "Embedding stored in plain text")
        }

    @Test
    fun readsFixtureFile() =
        runTest {
            javaClass.classLoader.getResourceAsStream(FaceIndexFixture.RESOURCE)!!.use { Files.copy(it, file) }

            SqlFaceIndex(openFaceIndexDriver(file, FaceIndexFixture.key)).use { FaceIndexFixture.assertContent(it) }
        }

    /**
     * Regenerates the fixture when the schema changes:
     * `PHOTOFINDER_WRITE_DB_FIXTURE=core/db/fixtures/face-index-v2.db ./gradlew :core:db:jvmTest`, then point
     * [FaceIndexFixture.RESOURCE] at the new file. Keep the old files: the new version must still read them.
     */
    @Test
    fun writeFixture() =
        runTest {
            val target = System.getenv("PHOTOFINDER_WRITE_DB_FIXTURE") ?: return@runTest
            SqlFaceIndex(openFaceIndexDriver(file, FaceIndexFixture.key)).use { FaceIndexFixture.write(it) }
            Files.copy(file, Path.of(target))
        }

    private fun photo(
        name: String,
        modified: Long,
    ) = PhotoRef(PhotoId(name), modified, sizeBytes = 1)

    private fun face(
        name: String,
        seed: Float,
    ) = IndexedFace(PhotoId(name), box(seed), embedding(seed))

    private fun box(seed: Float) = BoundingBox(seed, seed + 1, seed + 10, seed + 11)

    private fun embedding(seed: Float) = FaceEmbedding.of(FloatArray(128) { seed + it % 5 })

    private fun ByteArray.containsSequence(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
}
