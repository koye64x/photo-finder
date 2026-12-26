package app.photofinder.feature.indexing

import android.content.Context
import app.photofinder.core.db.FaceIndexDatabase
import app.photofinder.core.db.SqlFaceIndex
import app.photofinder.core.db.openFaceIndexDriver
import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.FaceMatcher
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.ml.space
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.test.assertEquals

/** Search on encrypted indexes on the card, under a random key that lives only in this object. */
internal class SearchBenchmark(
    private val context: Context,
    private val report: BenchmarkReport,
) {
    private val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

    suspend fun openIndex(
        file: File,
        space: EmbeddingSpace,
    ): SqlFaceIndex = SqlFaceIndex.open(openFaceIndexDriver(context, file, key), space)

    /** Searches the folder's own, just opened [index] with one of its faces, as a guest session does. */
    suspend fun ownFaces(index: SqlFaceIndex) {
        val load = elapsedMs { index.faceVectors() }
        val faces = index.faceVectors().embeddings
        if (faces.size == 0) return
        val query = faces.row(0)
        val search = medianMs { FaceMatcher.searchExpanded(query, index.faceVectors().embeddings, THRESHOLDS) }
        report.line("- Search over ${faces.size} faces: load vectors %.0f ms, search %.1f ms".fmt(load, search))
    }

    /** The size the design is meant for. The Java heap may be too small for it: that is a result, not a failure. */
    suspend fun largeIndex(
        dir: File,
        spec: EmbedderSpec,
    ) {
        val file = File(dir, "benchmark-large-${spec.name}.db")
        openIndex(file, spec.space).close() // Creates the schema and records the space.
        val query = writeSyntheticFaces(file, spec.dimension)
        openIndex(file, spec.space).use { index ->
            val name = "${spec.dimension}-d (${spec.name})"
            try {
                val load = elapsedMs { assertEquals(FACES, index.faceVectors().embeddings.size) }
                val ms = medianMs { FaceMatcher.searchExpanded(query, index.faceVectors().embeddings, THRESHOLDS) }
                report.line("- $name: load vectors %.0f ms, search %.1f ms".fmt(load, ms))
            } catch (e: OutOfMemoryError) {
                val heapMb = Runtime.getRuntime().maxMemory() / BYTES_PER_MB
                report.line("- $name: **out of memory**, Java heap limit $heapMb MB: ${e.message}")
            }
        }
    }

    /** One transaction: [SqlFaceIndex.put] commits per photo, which would take minutes. Returns one of the faces. */
    private fun writeSyntheticFaces(
        file: File,
        dimension: Int,
    ): FaceEmbedding {
        val random = Random(SEED)

        fun face() = FaceEmbedding.of(FloatArray(dimension) { random.nextFloat() - 0.5f })
        val query = face()
        openFaceIndexDriver(context, file, key).use { driver ->
            val queries = FaceIndexDatabase(driver).faceIndexQueries
            queries.transaction {
                repeat(FACES) { i ->
                    val photo = "photo-${i / FACES_PER_PHOTO}.jpg"
                    if (i % FACES_PER_PHOTO == 0) queries.upsertPhoto(photo, 0L, 0L, null)
                    val values = (if (i == 0) query else face()).toFloatArray()
                    val bytes = ByteBuffer.allocate(dimension * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asFloatBuffer().put(values)
                    queries.insertFace(photo, 0.4, 0.4, 0.6, 0.6, bytes.array())
                }
            }
        }
        return query
    }

    companion object {
        const val FACES = 50_000
        private const val FACES_PER_PHOTO = 2
        private const val KEY_BYTES = 32
        private const val SEED = 7
        private const val BYTES_PER_MB = 1024 * 1024
        private val THRESHOLDS = MatchThresholds(sure = 0.50f, maybe = 0.40f)
    }
}
