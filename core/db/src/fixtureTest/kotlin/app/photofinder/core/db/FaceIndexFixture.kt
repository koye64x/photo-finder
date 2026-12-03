package app.photofinder.core.db

import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlin.test.assertEquals

/**
 * Content of `fixtures/face-index-v1.db`: synthetic faces (no real biometrics) under a fixed test key.
 * The file was written on JVM by `SqlFaceIndexJvmTest.writeFixture`; every platform must read it back unchanged.
 */
object FaceIndexFixture {
    const val RESOURCE = "face-index-v1.db"

    val key = ByteArray(32) { (it * 11 + 5).toByte() }

    val photos =
        listOf(
            PhotoRef(PhotoId("DSC_0001.jpg"), lastModifiedMillis = 1_764_000_000_000, sizeBytes = 1),
            PhotoRef(PhotoId("DSC_0002.jpg"), lastModifiedMillis = 1_764_000_060_000, sizeBytes = 1),
            PhotoRef(PhotoId("empty.jpg"), lastModifiedMillis = 1_764_000_120_000, sizeBytes = 1),
        )

    val faces: Map<PhotoId, List<IndexedFace>> =
        mapOf(
            photos[0].id to listOf(face(photos[0].id, 1), face(photos[0].id, 2)),
            photos[1].id to listOf(face(photos[1].id, 3)),
            photos[2].id to emptyList(),
        )

    suspend fun write(index: FaceIndex) {
        for (photo in photos) index.put(photo, faces.getValue(photo.id))
    }

    suspend fun assertContent(index: FaceIndex) {
        assertEquals(photos.associate { it.id to it.lastModifiedMillis }, index.indexedPhotos())
        val expected = faces.values.flatten()
        val actual = index.allFaces()
        assertEquals(expected.size, actual.size)
        for ((e, a) in expected.zip(actual)) {
            assertEquals(e.photoId, a.photoId)
            assertEquals(e.box, a.box)
            assertEquals(1f, e.embedding cosine a.embedding, absoluteTolerance = 1e-6f)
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
