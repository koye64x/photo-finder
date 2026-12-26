package app.photofinder.feature.indexing

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.db.IndexedPhoto
import app.photofinder.core.db.PhotoFaces
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.currentTime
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
        size: Long = 100,
    ) = PhotoRef(PhotoId(name), modified, size)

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
    fun reindexesPhotoOfAnotherSizeWithTheSameTime() =
        runTest {
            val storage = FakeStorage(listOf(photo("a.jpg")))
            val index = InMemoryFaceIndex()
            val pipeline = IndexingPipeline(storage, index, oneFace)
            pipeline.runBatch(10)

            storage.photos = listOf(photo("a.jpg", size = 101))

            assertEquals(1, pipeline.runBatch(10).processed)
            val indexed = IndexedPhoto(photo("a.jpg", size = 101), ContentFingerprint.of(ByteArray(0)))
            assertEquals(mapOf(PhotoId("a.jpg") to indexed), index.indexedPhotos())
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

    @Test
    fun analyzesPhotosInParallelUpToTheLimit() =
        runTest {
            val storage = FakeStorage((1..7).map { photo("$it.jpg") })
            val index = InMemoryFaceIndex()
            var active = 0
            var maxActive = 0
            val extractor =
                PhotoFaceExtractor { photo, bytes ->
                    maxActive = maxOf(maxActive, ++active)
                    delay(100)
                    active--
                    oneFace.extract(photo, bytes)
                }
            val pipeline = IndexingPipeline(storage, index, extractor, parallelism = 3)

            assertEquals(IndexingBatch(processed = 7, remaining = 0), pipeline.runBatch(10))

            assertEquals(3, maxActive)
            assertEquals(300, currentTime)
            assertEquals(7, index.allFaces().size)
        }

    @Test
    fun slowIndexGetsFinishedPhotosInGroupsWithoutHoldingUpTheAnalysis() =
        runTest {
            val storage = FakeStorage((1..9).map { photo("$it.jpg") })
            val writes = mutableListOf<Int>()
            val index =
                object : FaceIndex by InMemoryFaceIndex() {
                    override suspend fun putAll(photos: List<PhotoFaces>) {
                        delay(36)
                        writes += photos.size
                    }
                }
            val extractor = PhotoFaceExtractor { photo, bytes -> delay(10).let { oneFace.extract(photo, bytes) } }
            val progress = mutableListOf<IndexingBatch>()

            IndexingPipeline(storage, index, extractor).runBatch(10) { progress += it }

            // Photos are finished at 10, 20, ... 90; writes start at 10, 46, 82 and 118.
            assertEquals(listOf(1, 3, 4, 1), writes)
            assertEquals(154, currentTime)
            assertEquals(listOf(0 to 9, 1 to 8, 4 to 5, 8 to 1, 9 to 0), progress.map { it.processed to it.remaining })
        }

    @Test
    fun brokenPhotosDoNotStopParallelWork() =
        runTest {
            val storage = FakeStorage((1..6).map { photo("$it.jpg") })
            val index = InMemoryFaceIndex()
            val pipeline = IndexingPipeline(storage, index, failingOn("2.jpg"), parallelism = 4)

            assertEquals(IndexingBatch(processed = 6, remaining = 0), pipeline.runBatch(10))

            assertEquals(5, index.indexedPhotos().size)
            assertEquals(listOf(photo("2.jpg")), pipeline.failedPhotos.map { it.photo })
        }

    @Test
    fun storageLossStopsTheOtherWorkers() =
        runTest {
            val storage = FakeStorage((1..6).map { photo("$it.jpg") })
            var started = 0
            val extractor =
                PhotoFaceExtractor { photo, _ ->
                    started++
                    if (photo.id.value == "1.jpg") throw StorageUnavailableException("Ejected")
                    awaitCancellation()
                }
            val pipeline = IndexingPipeline(storage, InMemoryFaceIndex(), extractor, parallelism = 3)

            assertFailsWith<StorageUnavailableException> { pipeline.runBatch(10) }

            assertTrue(started <= 3)
            assertTrue(pipeline.failedPhotos.isEmpty())
        }

    @Test
    fun indexFailurePropagates() =
        runTest {
            val index =
                object : FaceIndex by InMemoryFaceIndex() {
                    override suspend fun putAll(photos: List<PhotoFaces>): Unit = error("Disk full")
                }
            val pipeline = IndexingPipeline(FakeStorage(listOf(photo("a.jpg"))), index, oneFace, parallelism = 2)

            assertEquals("Disk full", assertFailsWith<IllegalStateException> { pipeline.runBatch(10) }.message)
        }

    @Test
    fun parallelismFitsCoresAndHeap() {
        val mb = 1024L * 1024
        assertEquals(3, indexingParallelism(cpus = 4, maxHeapBytes = 192 * mb))
        assertEquals(4, indexingParallelism(cpus = 8, maxHeapBytes = 192 * mb))
        assertEquals(7, indexingParallelism(cpus = 8, maxHeapBytes = 512 * mb))
        assertEquals(8, indexingParallelism(cpus = 16, maxHeapBytes = Long.MAX_VALUE))
        assertEquals(1, indexingParallelism(cpus = 1, maxHeapBytes = 512 * mb))
        assertEquals(1, indexingParallelism(cpus = 8, maxHeapBytes = 16 * mb))
    }

    private fun failingOn(name: String) =
        PhotoFaceExtractor { photo, bytes ->
            if (photo.id.value == name) error("Cannot decode $name") else oneFace.extract(photo, bytes)
        }
}
