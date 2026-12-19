package app.photofinder.feature.indexing

import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.ml.ARCFACE_TEMPLATE
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.DetectedFace
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceDetector
import app.photofinder.core.ml.FaceEmbedder
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IndexingRunnerTest {
    private class FakeStorage(
        private val photos: List<PhotoRef>,
    ) : PhotoFolder {
        var available = true

        override suspend fun isAvailable() = available

        override val availability = flowOf(true)

        override suspend fun listPhotos(): List<PhotoRef> {
            if (!available) throw StorageUnavailableException("Ejected")
            return photos
        }

        override suspend fun readPhoto(id: PhotoId) = id.value.encodeToByteArray()
    }

    private val photos = (1..5).map { PhotoRef(PhotoId("IMG_$it.JPG"), lastModifiedMillis = 1, sizeBytes = 10) }

    private fun TestScope.runner(
        storage: PhotoFolder,
        extractor: PhotoFaceExtractor,
        index: InMemoryFaceIndex = InMemoryFaceIndex(),
    ) = IndexingRunner(IndexingPipeline(storage, index, extractor), 2, StandardTestDispatcher(testScheduler))

    @Test
    fun indexesEveryPhotoInBatchesAndReportsProgress() =
        runTest {
            val index = InMemoryFaceIndex()
            val seen = mutableListOf<Int?>()
            lateinit var runner: IndexingRunner
            runner =
                runner(FakeStorage(photos), { _, _ ->
                    emptyList<Nothing>().also {
                        seen +=
                            runner.progress.value.remaining
                    }
                }, index)

            assertEquals(IndexingStatus.IDLE, runner.progress.value.status)
            runner.run()

            assertEquals(
                IndexingProgress(IndexingStatus.DONE, processed = 5, remaining = 0, failed = 0),
                runner.progress.value,
            )
            assertEquals(5, index.indexedPhotos().size)
            // Remaining is unknown during the first batch, then counts down batch by batch.
            assertEquals(listOf(null, null, 3, 3, 1), seen)
        }

    @Test
    fun cancelledRunStopsAndTheNextOneContinues() =
        runTest {
            val index = InMemoryFaceIndex()
            val blocked = CompletableDeferred<Unit>()
            var block = true
            val runner =
                runner(FakeStorage(photos), { photo, _ ->
                    if (block && photo.id == photos[2].id) {
                        blocked.complete(Unit)
                        awaitCancellation()
                    }
                    emptyList()
                }, index)

            val job = launch { runner.run() }
            blocked.await()
            job.cancel()
            job.join()

            assertEquals(IndexingStatus.STOPPED, runner.progress.value.status)
            assertEquals(2, index.indexedPhotos().size)

            block = false
            runner.run()

            assertEquals(
                IndexingProgress(IndexingStatus.DONE, processed = 3, remaining = 0, failed = 0),
                runner.progress.value,
            )
            assertEquals(5, index.indexedPhotos().size)
        }

    @Test
    fun ejectedStorageEndsTheRun() =
        runTest {
            val storage = FakeStorage(photos)
            val runner = runner(storage, { _, _ -> emptyList<Nothing>().also { storage.available = false } })

            runner.run()

            assertEquals(
                IndexingProgress(IndexingStatus.STORAGE_UNAVAILABLE, processed = 2, remaining = 3, failed = 0),
                runner.progress.value,
            )
        }

    @Test
    fun failedPhotosAreCounted() =
        runTest {
            val runner =
                runner(FakeStorage(photos), { photo, _ ->
                    if (photo.id ==
                        photos[0].id
                    ) {
                        error("Broken JPEG")
                    } else {
                        emptyList()
                    }
                })

            runner.run()

            assertEquals(
                IndexingProgress(IndexingStatus.DONE, processed = 5, remaining = 0, failed = 1),
                runner.progress.value,
            )
        }

    @Test
    fun analyzerFacesBecomeIndexedFacesOfThePhoto() =
        runTest {
            val decoder =
                object : PhotoDecoder {
                    override suspend fun decode(
                        bytes: ByteArray,
                        maxSide: Int,
                    ) = RgbImage(112, 112, ByteArray(112 * 112 * RgbImage.CHANNELS))
                }
            val detector =
                object : FaceDetector {
                    override suspend fun detect(image: RgbImage) =
                        listOf(DetectedFace(BoundingBox(0f, 0f, 56f, 112f), ARCFACE_TEMPLATE, 0.9f))
                }
            val embedding = FaceEmbedding.of(floatArrayOf(1f, 0f))
            val embedder =
                object : FaceEmbedder {
                    override suspend fun embed(alignedFace: RgbImage) = embedding
                }
            val extractor =
                FaceAnalyzer(decoder, detector, embedder, dispatcher = StandardTestDispatcher(testScheduler))
                    .asPhotoFaceExtractor()

            val face = extractor.extract(photos[0], ByteArray(0)).single()

            assertEquals(photos[0].id, face.photoId)
            assertEquals(BoundingBox(0f, 0f, 0.5f, 1f), face.box)
            assertEquals(embedding, face.embedding)
        }
}
