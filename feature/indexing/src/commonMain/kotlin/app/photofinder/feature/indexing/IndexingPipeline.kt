package app.photofinder.feature.indexing

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import kotlin.coroutines.cancellation.CancellationException

/** Pipeline A steps 2-5: decode, detect, align, embed. Implemented on top of the shared ML runtime. */
fun interface PhotoFaceExtractor {
    suspend fun extract(
        photo: PhotoRef,
        bytes: ByteArray,
    ): List<IndexedFace>
}

/** Photos that are new or changed since they were indexed (by name and modification time). */
fun selectPhotosToIndex(
    photos: List<PhotoRef>,
    indexed: Map<PhotoId, Long>,
): List<PhotoRef> = photos.filter { indexed[it.id] != it.lastModifiedMillis }

/**
 * Pipeline A: background indexing of new photos on the external storage. Runs in batches so it can be paused
 * for a user session and to limit thermal throttling. Platform schedulers (WorkManager etc.) call [runBatch].
 *
 * A photo that cannot be read or analyzed (truncated or still copying JPEG, unsupported encoding, deleted after
 * listing) does not stop the queue: that version of the file is recorded in [failedPhotos], skipped, and retried
 * once the file changes (other modification time or size) or a new pipeline is created, e.g. after a restart.
 * It is not written to the index, so "failed" stays distinct from "no faces". Cancellation and
 * [StorageUnavailableException] abort the whole batch.
 *
 * Not thread-safe: run batches from one coroutine at a time.
 */
class IndexingPipeline(
    private val storage: PhotoFolder,
    private val index: FaceIndex,
    private val extractor: PhotoFaceExtractor,
) {
    private val failed = LinkedHashMap<PhotoId, FailedPhoto>()

    /** Versions of photos that failed to index since this pipeline was created, by name. */
    val failedPhotos: List<FailedPhoto>
        get() = failed.values.toList()

    /** Indexes up to [batchSize] pending photos. */
    suspend fun runBatch(batchSize: Int): IndexingBatch {
        require(batchSize > 0) { "batchSize must be positive" }
        val photos = storage.listPhotos()
        val pending =
            selectPhotosToIndex(photos, index.indexedPhotos())
                .filter { failed[it.id]?.photo != it }
        val batch = pending.take(batchSize)
        for (photo in batch) {
            index(photo)
        }
        val listed = photos.mapTo(HashSet()) { it.id }
        failed.keys.retainAll(listed)
        return IndexingBatch(processed = batch.size, remaining = pending.size - batch.size)
    }

    private suspend fun index(photo: PhotoRef) {
        val faces =
            try {
                extractor.extract(photo, storage.readPhoto(photo.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: StorageUnavailableException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                // Decoders and the ML runtime fail with many exception types; any of them only concerns this file.
                failed[photo.id] = FailedPhoto(photo, e)
                return
            }
        index.put(photo, faces)
        failed.remove(photo.id)
    }
}

/**
 * Result of [IndexingPipeline.runBatch]: [processed] photos, failed ones included, and photos still [remaining]
 * as of the listing at the start of the batch.
 */
data class IndexingBatch(
    val processed: Int,
    val remaining: Int,
)

/** A version of a photo that could not be indexed, and why. The organizer can be shown which files to check. */
data class FailedPhoto(
    val photo: PhotoRef,
    val cause: Exception,
)
