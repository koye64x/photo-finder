package app.photofinder.core.db

import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.EmbeddingSpace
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlFaceIndexJvmTest {
    private val dir: Path = Files.createTempDirectory("face-index-test")
    private val file: Path = dir.resolve("faces.db")
    private val key = ByteArray(32) { (it * 7 + 3).toByte() }
    private val space = EmbeddingSpace("sface-2021dec", preprocessing = 1, dimension = 128)

    @AfterTest
    fun cleanUp() {
        Files.list(dir).use { files -> files.forEach { it.deleteIfExists() } }
        dir.deleteIfExists()
    }

    @Test
    fun storesAndReadsFaces() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f), face("a.jpg", 2f)))
                index.put(photo("empty.jpg", 200), emptyList())

                assertEquals(mapOf(PhotoId("a.jpg") to 100L, PhotoId("empty.jpg") to 200L), index.modified())
                val faces = index.allFaces()
                assertEquals(2, faces.size)
                assertEquals(BoundingBox(1f, 2f, 11f, 12f), faces[0].box)
                assertEquals(1f, faces[0].embedding cosine embedding(1f), absoluteTolerance = 1e-6f)
            }
        }

    @Test
    fun faceVectorsMatchStoredFacesAndStayInMemoryUntilWrite() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                assertEquals(0, index.faceVectors().photoIds.size)
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f), face("a.jpg", 2f)))
                index.put(photo("b.jpg", 100), listOf(face("b.jpg", 3f)))

                val vectors = index.faceVectors()
                assertEquals(index.allFaces().map { it.photoId }, vectors.photoIds)
                listOf(1f, 2f, 3f).forEachIndexed { row, seed ->
                    assertContentEquals(embedding(seed).toFloatArray(), vectors.embeddings.row(row).toFloatArray())
                }
                assertTrue(vectors === index.faceVectors(), "repeated searches must reuse the loaded vectors")

                index.put(photo("a.jpg", 200), listOf(face("a.jpg", 4f)))
                assertEquals(listOf("b.jpg", "a.jpg"), index.faceVectors().photoIds.map { it.value })

                index.clear()
                assertEquals(0, index.faceVectors().embeddings.size)
            }
        }

    @Test
    fun putReplacesFacesOfChangedPhoto() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f), face("a.jpg", 2f)))
                index.put(photo("a.jpg", 300), listOf(face("a.jpg", 3f)))

                assertEquals(mapOf(PhotoId("a.jpg") to 300L), index.modified())
                assertEquals(1, index.allFaces().size)
            }
        }

    @Test
    fun putAllSavesSeveralPhotosOrNone() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f)))
                index.putAll(
                    listOf(
                        PhotoFaces(photo("a.jpg", 200), listOf(face("a.jpg", 2f), face("a.jpg", 3f)), null),
                        PhotoFaces(photo("b.jpg", 200), listOf(face("b.jpg", 4f)), null),
                        PhotoFaces(photo("empty.jpg", 200), emptyList(), null),
                    ),
                )
                val indexed = mapOf("a.jpg" to 200L, "b.jpg" to 200L, "empty.jpg" to 200L).mapKeys { PhotoId(it.key) }
                assertEquals(indexed, index.modified())
                assertEquals(listOf("a.jpg", "a.jpg", "b.jpg"), index.allFaces().map { it.photoId.value })

                assertFailsWith<IllegalArgumentException> {
                    index.putAll(
                        listOf(
                            PhotoFaces(photo("c.jpg", 1), emptyList(), null),
                            PhotoFaces(photo("d.jpg", 1), listOf(face("a.jpg", 1f)), null),
                        ),
                    )
                }
                assertEquals(indexed, index.modified())
            }
        }

    @Test
    fun rejectsFacesOfAnotherPhoto() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                assertFailsWith<IllegalArgumentException> { index.put(photo("a.jpg", 1), listOf(face("b.jpg", 1f))) }
                assertTrue(index.indexedPhotos().isEmpty())
            }
        }

    @Test
    fun survivesReopen() =
        runTest {
            SqlFaceIndex
                .open(
                    openFaceIndexDriver(file, key),
                    space,
                ).use { it.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f))) }

            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                assertEquals(setOf(PhotoId("a.jpg")), index.indexedPhotos().keys)
                assertEquals(1, index.allFaces().size)
            }
        }

    @Test
    fun clearRemovesEverything() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                index.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f)))
                index.clear()

                assertTrue(index.indexedPhotos().isEmpty())
                assertTrue(index.allFaces().isEmpty())
            }
        }

    @Test
    fun newIndexRecordsItsSpace() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { it.put(photo("a.jpg", 1), emptyList()) }

            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { assertEquals(space, it.space) }
        }

    @Test
    fun refusesIndexOfAnotherSpaceAndKeepsIt() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use {
                it.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f)))
            }
            val auraFace = EmbeddingSpace("auraface-v1", preprocessing = 1, dimension = 512)
            val newerPreprocessing = space.copy(preprocessing = 2)

            for (other in listOf(auraFace, newerPreprocessing)) {
                val e =
                    assertFailsWith<FaceIndexSpaceMismatchException> {
                        SqlFaceIndex.open(openFaceIndexDriver(file, key), other)
                    }
                assertEquals(space, e.stored)
                assertEquals(other, e.expected)
            }
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { assertEquals(1, it.allFaces().size) }
        }

    @Test
    fun emptyIndexKeepsItsSpaceAfterClear() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { it.clear() }

            assertFailsWith<FaceIndexSpaceMismatchException> {
                SqlFaceIndex.open(openFaceIndexDriver(file, key), space.copy(model = "auraface-v1", dimension = 512))
            }
        }

    @Test
    fun rejectsEmbeddingsOfAnotherDimension() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
                val wide = IndexedFace(PhotoId("a.jpg"), box(1f), FaceEmbedding.of(FloatArray(512) { 1f }))
                assertFailsWith<IllegalArgumentException> { index.put(photo("a.jpg", 1), listOf(wide)) }
                assertTrue(index.indexedPhotos().isEmpty())
            }
        }

    @Test
    fun indexFileNameDependsOnSpace() {
        assertEquals("faces-sface-2021dec.p1.d128.db", faceIndexFileName(space))
    }

    @Test
    fun wrongKeyCannotOpen() =
        runTest {
            SqlFaceIndex
                .open(
                    openFaceIndexDriver(file, key),
                    space,
                ).use { it.put(photo("a.jpg", 100), listOf(face("a.jpg", 1f))) }
            val otherKey = key.copyOf().also { it[0] = (it[0] + 1).toByte() }

            assertFailsWith<FaceIndexUnreadableException> { openFaceIndexDriver(file, otherKey) }
        }

    @Test
    fun fileIsEncrypted() =
        runTest {
            val embedding = embedding(1f)
            SqlFaceIndex.open(openFaceIndexDriver(file, key), space).use { index ->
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

            SqlFaceIndex.open(openFaceIndexDriver(file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertContent(it)
            }
        }

    @Test
    fun migratesV2Fixture() =
        runTest {
            javaClass.classLoader.getResourceAsStream(FaceIndexFixture.V2_RESOURCE)!!.use { Files.copy(it, file) }

            SqlFaceIndex.open(openFaceIndexDriver(file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertV2Migrated(it)
                FaceIndexFixture.write(it)
                FaceIndexFixture.assertContent(it)
            }
        }

    @Test
    fun keepsV1FixtureButDoesNotSearchIt() =
        runTest {
            javaClass.classLoader.getResourceAsStream(FaceIndexFixture.V1_RESOURCE)!!.use { Files.copy(it, file) }

            FaceIndexFixture.assertV1KeptButNotSearched { openFaceIndexDriver(file, FaceIndexFixture.key) }
        }

    /**
     * Regenerates the fixture when the schema changes:
     * `PHOTOFINDER_WRITE_DB_FIXTURE=core/db/fixtures/face-index-v4.db ./gradlew :core:db:jvmTest`, then point
     * [FaceIndexFixture.RESOURCE] at the new file. Keep the old files: the new version must still read them.
     */
    @Test
    fun writeFixture() =
        runTest {
            val target = System.getenv("PHOTOFINDER_WRITE_DB_FIXTURE") ?: return@runTest
            SqlFaceIndex.open(openFaceIndexDriver(file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.write(it)
            }
            Files.copy(file, Path.of(target))
        }

    private suspend fun FaceIndex.modified() = indexedPhotos().mapValues { it.value.photo.lastModifiedMillis }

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
