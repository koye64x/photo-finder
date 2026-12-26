package app.photofinder.core.db

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Content of the fixture files: synthetic faces (no real biometrics) in [space] under a fixed test key.
 * [RESOURCE] (schema 3) was written on JVM by `SqlFaceIndexJvmTest.writeFixture`; every platform must read it back
 * unchanged. [V2_RESOURCE] holds the same photos and faces without sizes and fingerprints, [V1_RESOURCE]
 * is from schema 1, which did not record the space either.
 */
object FaceIndexFixture {
    const val RESOURCE = "face-index-v3.db"
    const val V2_RESOURCE = "face-index-v2.db"
    const val V1_RESOURCE = "face-index-v1.db"

    /** A literal, not `EmbedderSpec.SFACE.space`: the file keeps its space when the preprocessing version moves on. */
    val space = EmbeddingSpace("sface-2021dec", preprocessing = 1, dimension = 128)

    val key = ByteArray(32) { (it * 11 + 5).toByte() }

    val photos =
        listOf(
            PhotoRef(PhotoId("DSC_0001.jpg"), lastModifiedMillis = 1_764_000_000_000, sizeBytes = 5_000_000_000),
            PhotoRef(PhotoId("DSC_0002.jpg"), lastModifiedMillis = 1_764_000_060_000, sizeBytes = 2_345_678),
            PhotoRef(PhotoId("empty.jpg"), lastModifiedMillis = 1_764_000_120_000, sizeBytes = 1),
        )

    val faces: Map<PhotoId, List<IndexedFace>> =
        mapOf(
            photos[0].id to listOf(face(photos[0].id, 1), face(photos[0].id, 2)),
            photos[1].id to listOf(face(photos[1].id, 3)),
            photos[2].id to emptyList(),
        )

    suspend fun write(index: FaceIndex) {
        for (photo in photos) index.put(photo, faces.getValue(photo.id), contentOf(photo))
    }

    suspend fun assertContent(index: FaceIndex) {
        assertEquals(photos.associate { it.id to IndexedPhoto(it, contentOf(it)) }, index.indexedPhotos())
        assertFaces(index)
    }

    /** A schema 2 file keeps its faces, but no listed photo matches the versions in it: all get indexed again. */
    suspend fun assertV2Migrated(index: FaceIndex) {
        val expected = photos.associate { it.id to IndexedPhoto(it.copy(sizeBytes = -1), content = null) }
        assertEquals(expected, index.indexedPhotos())
        assertFaces(index)
    }

    private fun contentOf(photo: PhotoRef) = ContentFingerprint.of(photo.id.value.encodeToByteArray())

    private suspend fun assertFaces(index: FaceIndex) {
        val expected = faces.values.flatten()
        val actual = index.allFaces()
        assertEquals(expected.size, actual.size)
        for ((e, a) in expected.zip(actual)) {
            assertEquals(e.photoId, a.photoId)
            assertEquals(e.box, a.box)
            assertEquals(1f, e.embedding cosine a.embedding, absoluteTolerance = 1e-6f)
        }
    }

    /** A schema 1 file opens (it is migrated), reports vectors of an unknown space, and keeps its data. */
    suspend fun assertV1KeptButNotSearched(openDriver: () -> SqlDriver) {
        val e = assertFailsWith<FaceIndexSpaceMismatchException> { SqlFaceIndex.open(openDriver(), space) }
        assertNull(e.stored)
        val driver = openDriver()
        try {
            assertEquals(photos.size.toLong(), FaceIndexDatabase(driver).faceIndexQueries.photoCount().executeAsOne())
        } finally {
            driver.close()
        }
    }

    private fun face(
        photoId: PhotoId,
        seed: Int,
    ) = IndexedFace(
        photoId = photoId,
        box = BoundingBox(10f * seed, 20f * seed, 10f * seed + 64, 20f * seed + 80),
        embedding = FaceEmbedding.of(FloatArray(128) { ((it * seed) % 17 - 8).toFloat() }),
    )
}
