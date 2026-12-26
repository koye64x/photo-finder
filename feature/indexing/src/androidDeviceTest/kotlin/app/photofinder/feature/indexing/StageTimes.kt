package app.photofinder.feature.indexing

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.DetectedFace
import app.photofinder.core.ml.FaceDetector
import app.photofinder.core.ml.FaceEmbedder
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef

/**
 * Time and number of calls per stage of pipeline A, collected by wrapping its parts, so the benchmark runs the same
 * [IndexingPipeline] as the app. Photos are analyzed in parallel, so the stages add up to more than the total time.
 */
internal class StageTimes {
    private val nanos = LinkedHashMap<String, Long>()
    private val calls = LinkedHashMap<String, Int>()

    /** When each photo was finished, `System.nanoTime()`. Only the pipeline's single writer adds to it. */
    val finishedPhotos = ArrayList<Long>()

    inline fun <T> measure(
        stage: String,
        block: () -> T,
    ): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            add(stage, System.nanoTime() - start)
        }
    }

    @Synchronized
    fun add(
        stage: String,
        elapsed: Long,
    ) {
        nanos[stage] = (nanos[stage] ?: 0L) + elapsed
        calls[stage] = count(stage) + 1
    }

    @Synchronized
    fun totalMs(stage: String): Double = (nanos[stage] ?: 0L) / NANOS_PER_MS

    @Synchronized
    fun count(stage: String): Int = calls[stage] ?: 0

    fun decoder(decoder: PhotoDecoder) =
        object : PhotoDecoder {
            override suspend fun decode(
                bytes: ByteArray,
                maxSide: Int,
            ): RgbImage = measure(DECODE) { decoder.decode(bytes, maxSide) }
        }

    fun detector(detector: FaceDetector) =
        object : FaceDetector {
            override suspend fun detect(image: RgbImage): List<DetectedFace> =
                measure(DETECT) { detector.detect(image) }
        }

    fun embedder(embedder: FaceEmbedder) =
        object : FaceEmbedder {
            override suspend fun embed(alignedFace: RgbImage): FaceEmbedding =
                measure(EMBED) { embedder.embed(alignedFace) }
        }

    /** Only the first [limit] photos of [folder]. */
    fun folder(
        folder: PhotoFolder,
        limit: Int,
    ) = object : PhotoFolder by folder {
        override suspend fun listPhotos(): List<PhotoRef> = measure(LIST) { folder.listPhotos() }.take(limit)

        override suspend fun readPhoto(id: PhotoId): ByteArray = measure(READ) { folder.readPhoto(id) }
    }

    fun index(index: FaceIndex) =
        object : FaceIndex by index {
            override suspend fun putAll(photos: Map<PhotoRef, List<IndexedFace>>) {
                measure(WRITE) { index.putAll(photos) }
                repeat(photos.size) { finishedPhotos += System.nanoTime() }
            }
        }

    companion object {
        const val LIST = "list folder (SAF)"
        const val READ = "read photo (SAF)"
        const val DECODE = "decode"
        const val DETECT = "detect (YuNet)"
        const val EMBED = "embed face"
        const val WRITE = "write to index"
        const val NANOS_PER_MS = 1e6
    }
}
