package app.photofinder.feature.indexing

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.db.IndexedPhoto
import app.photofinder.core.db.PhotoFaces
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pipeline A steps 2-5: decode, detect, align, embed. Implemented on top of the shared ML runtime. Called for several
 * photos at the same time.
 */
fun interface PhotoFaceExtractor {
    suspend fun extract(
        photo: PhotoRef,
        bytes: ByteArray,
    ): List<IndexedFace>
}

/** Photos that are new or changed since they were indexed (by name, modification time and size). */
fun selectPhotosToIndex(
    photos: List<PhotoRef>,
    indexed: Map<PhotoId, IndexedPhoto>,
): List<PhotoRef> = photos.filter { indexed[it.id]?.photo != it }

/**
 * How many photos to analyze at the same time on a device with [cpus] cores and a heap limit of [maxHeapBytes].
 *
 * One core stays free for the UI and for the writer of the index: with every core busy it hardly gets to run. The heap
 * limits the rest: Android gives an app 192-512 MB whatever the size of the device's memory.
 */
fun indexingParallelism(
    cpus: Int,
    maxHeapBytes: Long,
): Int = minOf((cpus - 1).toLong(), maxHeapBytes / HEAP_BYTES_PER_PHOTO, MAX_PARALLELISM).coerceAtLeast(1L).toInt()

/** The file, the decoded photo (up to twice the analyzed size) and its rotated copy, with room for the collector. */
private const val HEAP_BYTES_PER_PHOTO = 48L * 1024 * 1024

/** More made no difference on a 16-core PC. */
private const val MAX_PARALLELISM = 8L

/**
 * Pipeline A: background indexing of new photos on the external storage. Runs in batches so it can be paused
 * for a user session and to limit thermal throttling. Platform schedulers (WorkManager etc.) call [runBatch].
 *
 * [parallelism] photos are read and analyzed at the same time ([indexingParallelism]), each held in memory decoded.
 * Meanwhile one writer saves whatever is finished in one transaction, so a slow memory card gets fewer, larger writes
 * instead of holding up the analysis.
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
    private val parallelism: Int = 1,
) {
    init {
        require(parallelism > 0) { "parallelism must be positive" }
    }

    private val failed = LinkedHashMap<PhotoId, FailedPhoto>()

    /** Versions of photos that failed to index since this pipeline was created, by name. */
    val failedPhotos: List<FailedPhoto>
        get() = failed.values.toList()

    /**
     * Indexes up to [batchSize] pending photos. [onProgress] is called once the folder is listed and after every write,
     * never concurrently; photos it reports as processed are saved.
     */
    suspend fun runBatch(
        batchSize: Int,
        onProgress: (IndexingBatch) -> Unit = {},
    ): IndexingBatch {
        require(batchSize > 0) { "batchSize must be positive" }
        val photos = storage.listPhotos()
        val listed = photos.mapTo(HashSet()) { it.id }
        failed.keys.retainAll(listed)
        val pending =
            selectPhotosToIndex(photos, index.indexedPhotos())
                .filter { failed[it.id]?.photo != it }
        val batch = pending.take(batchSize)
        var progress = IndexingBatch(processed = 0, remaining = pending.size)
        onProgress(progress)
        coroutineScope {
            val queue = Channel<PhotoRef>(Channel.UNLIMITED)
            batch.forEach { queue.send(it) }
            queue.close()
            // Unlimited: results are small, and at most a batch of them.
            val results = Channel<AnalyzedPhoto>(Channel.UNLIMITED)
            launch {
                for (first in results) {
                    val finished = listOf(first) + results.receiveAvailable()
                    save(finished)
                    progress = IndexingBatch(progress.processed + finished.size, progress.remaining - finished.size)
                    onProgress(progress)
                }
            }
            // async, not launch: a CancellationException from one photo has to abort the batch, not only its worker.
            List(minOf(parallelism, batch.size)) {
                async { for (photo in queue) results.send(analyze(photo)) }
            }.awaitAll()
            results.close()
        }
        return progress
    }

    private suspend fun analyze(photo: PhotoRef): AnalyzedPhoto =
        try {
            val bytes = storage.readPhoto(photo.id)
            AnalyzedPhoto.Faces(PhotoFaces(photo, extractor.extract(photo, bytes), ContentFingerprint.of(bytes)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageUnavailableException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            // Decoders and the ML runtime fail with many exception types; any of them only concerns this file.
            AnalyzedPhoto.Failure(FailedPhoto(photo, e))
        }

    private suspend fun save(photos: List<AnalyzedPhoto>) {
        val analyzed = photos.filterIsInstance<AnalyzedPhoto.Faces>().map { it.found }
        if (analyzed.isNotEmpty()) index.putAll(analyzed)
        analyzed.forEach { failed.remove(it.photo.id) }
        photos.filterIsInstance<AnalyzedPhoto.Failure>().forEach { failed[it.failed.photo.id] = it.failed }
    }
}

private sealed interface AnalyzedPhoto {
    class Faces(
        val found: PhotoFaces,
    ) : AnalyzedPhoto

    class Failure(
        val failed: FailedPhoto,
    ) : AnalyzedPhoto
}

/** Everything already in the channel, without waiting. */
private fun <T : Any> ReceiveChannel<T>.receiveAvailable(): List<T> =
    generateSequence { tryReceive().getOrNull() }.toList()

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
