package app.photofinder.feature.session

import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * JVM benchmark of the session search (pipeline B, steps 3-4) over 50 000 synthetic faces, for the embedding
 * sizes of both candidate models. Writes build/reports/benchmark/search.md. The target is tens of milliseconds
 * (docs/technical-design.md); the assertion is a loose budget that only catches gross regressions, so the test
 * does not flake on slow CI machines.
 */
class SearchBenchmarkTest {
    @Test
    fun searchOver50kFaces() =
        runBlocking {
            val rows =
                DIMENSIONS.map { (model, dimension) ->
                    val random = Random(SEED)
                    val query = randomEmbedding(random, dimension)
                    val index = syntheticIndex(random, query, dimension)
                    val search = FindMyPhotos(index, THRESHOLDS)
                    var found = 0
                    val ms = medianMs { found = search.find(query).let { it.sure.size + it.maybe.size } }
                    Triple(model, dimension, ms to found)
                }

            val report =
                buildString {
                    appendLine("# Search benchmark (JVM)")
                    appendLine()
                    appendLine(
                        "- $FACES faces in $PHOTOS photos, $PLANTED planted near the query, thresholds $THRESHOLDS",
                    )
                    appendLine(
                        "- FindMyPhotos.find with query expansion, median of $RUNS runs after $WARMUP warm-up runs",
                    )
                    appendLine()
                    appendLine("| model | dimension | ms per search | photos found |")
                    appendLine("| --- | --- | --- | --- |")
                    for ((model, dimension, result) in rows) {
                        appendLine(
                            "| $model | $dimension | %.1f | ${result.second} |".format(Locale.ROOT, result.first),
                        )
                    }
                }
            File("build/reports/benchmark").apply { mkdirs() }.resolve("search.md").writeText(report)

            for ((model, _, result) in rows) {
                assertTrue(result.first < BUDGET_MS, "$model: search took ${result.first} ms, budget $BUDGET_MS ms")
                assertTrue(result.second >= PLANTED, "$model: planted faces not found (${result.second})")
            }
        }

    /** Random unit vectors are nearly orthogonal; [PLANTED] faces are noisy copies of [query] (cosine ~0.7). */
    private suspend fun syntheticIndex(
        random: Random,
        query: FaceEmbedding,
        dimension: Int,
    ): InMemoryFaceIndex {
        val index = InMemoryFaceIndex()
        val queryValues = query.toFloatArray()
        val noise = sqrt(PLANTED_NOISE / dimension)
        for (photo in 0 until PHOTOS) {
            val ref = PhotoRef(PhotoId("photo-$photo.jpg"), 0L, 0L)
            val faces =
                List(FACES / PHOTOS) { face ->
                    val embedding =
                        if (face == 0 && photo < PLANTED) {
                            FaceEmbedding.of(FloatArray(dimension) { queryValues[it] + noise * gaussian(random) })
                        } else {
                            randomEmbedding(random, dimension)
                        }
                    IndexedFace(ref.id, BOX, embedding)
                }
            index.put(ref, faces)
        }
        return index
    }

    private fun randomEmbedding(
        random: Random,
        dimension: Int,
    ) = FaceEmbedding.of(FloatArray(dimension) { gaussian(random) })

    /** Sum of uniforms: close enough to a normal distribution for synthetic embeddings. */
    private fun gaussian(random: Random): Float {
        var sum = 0f
        repeat(GAUSSIAN_TERMS) { sum += random.nextFloat() }
        return sum - GAUSSIAN_TERMS / 2f
    }

    private suspend fun medianMs(block: suspend () -> Unit): Double {
        repeat(WARMUP) { block() }
        val times =
            List(RUNS) {
                val mark = TimeSource.Monotonic.markNow()
                block()
                mark.elapsedNow().inWholeMicroseconds / MICROS_PER_MS
            }
        return times.sorted()[RUNS / 2]
    }

    private companion object {
        val DIMENSIONS = listOf("sface-2021dec" to 128, "auraface-v1" to 512)
        val THRESHOLDS = MatchThresholds(sure = 0.50f, maybe = 0.40f)
        val BOX = BoundingBox(0.4f, 0.4f, 0.6f, 0.6f)
        const val FACES = 50_000
        const val PHOTOS = 25_000
        const val PLANTED = 30
        const val PLANTED_NOISE = 1.0f
        const val GAUSSIAN_TERMS = 12
        const val WARMUP = 3
        const val RUNS = 9
        const val SEED = 7
        const val BUDGET_MS = 1000.0
        const val MICROS_PER_MS = 1000.0
    }
}
