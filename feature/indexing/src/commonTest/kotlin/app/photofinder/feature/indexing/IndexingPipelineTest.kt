package app.photofinder.feature.indexing

import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IndexingPipelineTest {
    private class FakeStorage(
        var photos: List<PhotoRef>,
    ) : PhotoFolder {
        override suspend fun isAvailable() = true

        override val availability = flowOf(true)

        override suspend fun listPhotos() = photos

        override suspend fun readPhoto(id: PhotoId) = ByteArray(0)
    }

    private val oneFace =
        PhotoFaceExtractor { photo, _ ->
            listOf(IndexedFace(photo.id, BoundingBox(0f, 0f, 1f, 1f), FaceEmbedding.of(floatArrayOf(1f, 0f))))
        }

    private fun photo(
        name: String,
        modified: Long = 1,
    ) = PhotoRef(PhotoId(name), modified, 100)

    @Test
    fun indexesInBatchesAndSkipsAlreadyIndexed() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg"), photo("b.jpg"), photo("c.jpg")))
            val index = InMemoryFaceIndex()
            val pipeline = IndexingPipeline(storage, index, oneFace)

            assertEquals(IndexingBatch(processed = 2, remaining = 1), pipeline.runBatch(2))
            assertEquals(IndexingBatch(processed = 1, remaining = 0), pipeline.runBatch(2))
            assertEquals(IndexingBatch(processed = 0, remaining = 0), pipeline.runBatch(2))
            assertEquals(3, index.allFaces().size)
        }

    @Test
    fun reindexesChangedPhotoWithoutDuplicates() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg", modified = 1)))
            val index = InMemoryFaceIndex()
            val pipeline = IndexingPipeline(storage, index, oneFace)
            pipeline.runBatch(10)

            storage.photos = listOf(photo("a.jpg", modified = 2))

            assertEquals(1, pipeline.runBatch(10).processed)
            assertEquals(1, index.allFaces().size)
        }

    @Test
    fun brokenPhotoDoesNotBlockTheQueue() =
        runTest {
            val storage = FakeStorage(listOf(photo("a-broken.jpg"), photo("b.jpg"), photo("c.jpg")))
            val index = InMemoryFaceIndex()
            val pipeline = IndexingPipeline(storage, index, failingOn("a-broken.jpg"))

            repeat(3) { pipeline.runBatch(1) }

            assertEquals(setOf(PhotoId("b.jpg"), PhotoId("c.jpg")), index.indexedPhotos().keys)
            assertEquals(listOf(photo("a-broken.jpg")), pipeline.failedPhotos.map { it.photo })
            assertEquals(
                "Cannot decode a-broken.jpg",
                pipeline.failedPhotos
                    .single()
                    .cause.message,
            )
            assertEquals(0, pipeline.runBatch(1).processed)
        }

    @Test
    fun failedPhotoIsRetriedOnceItChanges() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg")))
            val index = InMemoryFaceIndex()
            var broken = true
            val extractor =
                PhotoFaceExtractor { photo, bytes ->
                    if (broken) error("Truncated JPEG") else oneFace.extract(photo, bytes)
                }
            val pipeline = IndexingPipeline(storage, index, extractor)
            pipeline.runBatch(10)
            assertTrue(index.indexedPhotos().isEmpty())

            broken = false
            storage.photos = listOf(photo("a.jpg", modified = 2))

            assertEquals(1, pipeline.runBatch(10).processed)
            assertEquals(setOf(PhotoId("a.jpg")), index.indexedPhotos().keys)
            assertTrue(pipeline.failedPhotos.isEmpty())
        }

    @Test
    fun forgetsFailuresOfPhotosNoLongerInTheFolder() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg")))
            val pipeline = IndexingPipeline(storage, InMemoryFaceIndex(), failingOn("a.jpg"))
            pipeline.runBatch(10)

            storage.photos = emptyList()
            pipeline.runBatch(10)

            assertTrue(pipeline.failedPhotos.isEmpty())
        }

    @Test
    fun storageLossAbortsTheBatch() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg"), photo("b.jpg")))
            val index = InMemoryFaceIndex()
            val extractor = PhotoFaceExtractor { _, _ -> throw StorageUnavailableException("Ejected") }
            val pipeline = IndexingPipeline(storage, index, extractor)

            assertFailsWith<StorageUnavailableException> { pipeline.runBatch(10) }
            assertTrue(pipeline.failedPhotos.isEmpty())
        }

    @Test
    fun cancellationAbortsTheBatch() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg"), photo("b.jpg")))
            val index = InMemoryFaceIndex()
            val extractor = PhotoFaceExtractor { _, _ -> throw CancellationException("Session started") }
            val pipeline = IndexingPipeline(storage, index, extractor)

            assertFailsWith<CancellationException> { pipeline.runBatch(10) }
            assertTrue(pipeline.failedPhotos.isEmpty())
        }

    private fun failingOn(name: String) =
        PhotoFaceExtractor { photo, bytes ->
            if (photo.id.value == name) error("Cannot decode $name") else oneFace.extract(photo, bytes)
        }
}
