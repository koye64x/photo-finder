package app.photofinder.feature.indexing

import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.storage.StorageUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** Pipeline A on the shared ML pipeline: faces of a photo from [FaceAnalyzer], boxes normalized to 0..1. */
fun FaceAnalyzer.asPhotoFaceExtractor(): PhotoFaceExtractor =
    PhotoFaceExtractor { photo, bytes ->
        analyzePhoto(bytes).map { IndexedFace(photo.id, it.box, it.embedding) }
    }

/** What [IndexingRunner] is doing. */
enum class IndexingStatus {
    /** Not started yet. */
    IDLE,

    /** Indexing batches. */
    RUNNING,

    /** Every photo listed at the last batch is indexed (or failed). Photos copied later need another run. */
    DONE,

    /** Cancelled, e.g. because a guest session started. Another run continues where this one stopped. */
    STOPPED,

    /** The storage was ejected or access was lost. Run again once the folder is back. */
    STORAGE_UNAVAILABLE,
}

/**
 * Progress for the organizer's indexing screen. [processed] counts photos of the current run, failed ones included;
 * [remaining] is null until the first batch has listed the folder; [failed] are versions of photos that could not be
 * indexed ([IndexingPipeline.failedPhotos]).
 */
data class IndexingProgress(
    val status: IndexingStatus,
    val processed: Int,
    val remaining: Int?,
    val failed: Int,
)

/**
 * Indexing in the foreground: runs [pipeline] batch after batch on [dispatcher] until nothing is pending, and
 * publishes [progress]. Cancel the coroutine of [run] to stop, e.g. when a guest session starts: photos being analyzed
 * are dropped, and a later [run] continues with them. Only one run at a time: a second call waits for the first.
 */
class IndexingRunner(
    private val pipeline: IndexingPipeline,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val mutableProgress = MutableStateFlow(IndexingProgress(IndexingStatus.IDLE, 0, null, 0))
    private val lock = Mutex()

    init {
        require(batchSize > 0) { "batchSize must be positive" }
    }

    /** Current progress; updated after every write to the index. */
    val progress: StateFlow<IndexingProgress> = mutableProgress.asStateFlow()

    /**
     * Indexes until nothing is pending. Returns normally when done or when the storage is gone (see [progress]);
     * other failures of the index propagate.
     */
    suspend fun run() {
        lock.withLock {
            withContext(dispatcher) {
                var processed = 0
                publish(IndexingStatus.RUNNING, processed, mutableProgress.value.remaining)
                try {
                    do {
                        val before = processed
                        val batch =
                            pipeline.runBatch(batchSize) {
                                processed = before + it.processed
                                publish(IndexingStatus.RUNNING, processed, it.remaining)
                            }
                    } while (batch.remaining > 0)
                    publish(IndexingStatus.DONE, processed, 0)
                } catch (e: CancellationException) {
                    publish(IndexingStatus.STOPPED, processed, mutableProgress.value.remaining)
                    throw e
                } catch (_: StorageUnavailableException) {
                    publish(IndexingStatus.STORAGE_UNAVAILABLE, processed, mutableProgress.value.remaining)
                }
            }
        }
    }

    private fun publish(
        status: IndexingStatus,
        processed: Int,
        remaining: Int?,
    ) {
        mutableProgress.value = IndexingProgress(status, processed, remaining, pipeline.failedPhotos.size)
    }

    companion object {
        /**
         * Photos per batch. The folder is listed once per batch, and SAF listings take time proportional to the number
         * of photos in the folder: with small batches, indexing thousands of photos would mostly list them.
         */
        const val DEFAULT_BATCH_SIZE = 500
    }
}
