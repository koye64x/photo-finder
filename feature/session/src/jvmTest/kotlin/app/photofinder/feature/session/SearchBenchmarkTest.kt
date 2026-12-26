package app.photofinder.feature.session

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.FaceIndexDatabase
import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.db.SqlFaceIndex
import app.photofinder.core.db.openFaceIndexDriver
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * JVM benchmark of the session search (pipeline B, steps 3-4) over 50 000 synthetic faces, for the embedding
 * sizes of both candidate models, on the in-memory index and on the encrypted [SqlFaceIndex]. For the latter the
 * first search loads the vectors from the file, later ones reuse them. Writes build/reports/benchmark/search.md.
 * The target is tens of milliseconds (docs/technical-design.md); the assertion is a loose budget that only catches
 * gross regressions, so the test does not flake on slow CI machines.
 */
class SearchBenchmarkTest {
    private class Row(
        val model: String,
        val dimension: Int,
        val index: String,
        val firstMs: Double,
        val searchMs: Double,
        val found: Int,
    )

    @Test
    fun searchOver50kFaces() =
        runBlocking {
            val rows =
                DIMENSIONS.flatMap { (model, dimension) ->
                    val random = Random(SEED)
                    val query = randomEmbedding(random, dimension)
                    val photos = syntheticFaces(random, query, dimension)
                    val inMemory = InMemoryFaceIndex().apply { photos.forEach { (ref, faces) -> put(ref, faces) } }
                    val dir = Files.createTempDirectory("search-benchmark")
                    try {
                        val file = dir.resolve("faces.db")
                        // Opening records the space; the faces then go in through the raw queries.
                        SqlFaceIndex.open(openFaceIndexDriver(file, KEY), EmbeddingSpace(model, 1, dimension)).close()
                        openFaceIndexDriver(file, KEY).use { writeInOneTransaction(it, photos) }
                        // Reopen: the first search reads the vectors from the encrypted file, as at session start.
                        SqlFaceIndex.open(openFaceIndexDriver(file, KEY), EmbeddingSpace(model, 1, dimension)).use {
                            listOf(
                                measure(model, dimension, "in-memory", inMemory, query),
                                measure(model, dimension, "SQLCipher", it, query),
                            )
                        }
                    } finally {
                        dir.toFile().deleteRecursively()
                    }
                }

            val report =
                buildString {
                    appendLine("# Search benchmark (JVM)")
                    appendLine()
                    appendLine(
                        "- $FACES faces in $PHOTOS photos, $PLANTED planted near the query, thresholds $THRESHOLDS",
                    )
                    appendLine("- FindMyPhotos.find with query expansion; first search includes loading the vectors,")
                    appendLine("  then the median of $RUNS runs after $WARMUP warm-up runs")
                    appendLine()
                    appendLine("| model | dimension | index | first search, ms | ms per search | photos found |")
                    appendLine("| --- | --- | --- | --- | --- | --- |")
                    for (row in rows) {
                        appendLine(
                            "| ${row.model} | ${row.dimension} | ${row.index} | %.1f | %.1f | ${row.found} |"
                                .format(Locale.ROOT, row.firstMs, row.searchMs),
                        )
                    }
                }
            File("build/reports/benchmark").apply { mkdirs() }.resolve("search.md").writeText(report)

            for (row in rows) {
                val name = "${row.model} ${row.index}"
                assertTrue(row.searchMs < BUDGET_MS, "$name: search took ${row.searchMs} ms, budget $BUDGET_MS ms")
                assertTrue(row.firstMs < FIRST_BUDGET_MS, "$name: first search took ${row.firstMs} ms")
                assertTrue(row.found >= PLANTED, "$name: planted faces not found (${row.found})")
            }
        }

    private suspend fun measure(
        model: String,
        dimension: Int,
        name: String,
        index: FaceIndex,
        query: FaceEmbedding,
    ): Row {
        val search = FindMyPhotos(index, THRESHOLDS)
        val listed = index.indexedPhotos().values.map { it.photo }
        var found = 0
        val first = elapsedMs { found = search.find(query, listed).let { it.sure.size + it.maybe.size } }
        val ms = medianMs { search.find(query, listed) }
        return Row(model, dimension, name, first, ms, found)
    }

    /**
     * Writes all faces in one transaction: [SqlFaceIndex.put] commits per photo, which makes the setup take minutes.
     * Embeddings in the on-disk format: little-endian float32.
     */
    private fun writeInOneTransaction(
        driver: SqlDriver,
        photos: List<Pair<PhotoRef, List<IndexedFace>>>,
    ) {
        val queries = FaceIndexDatabase(driver).faceIndexQueries
        queries.transaction {
            for ((ref, faces) in photos) {
                queries.upsertPhoto(ref.id.value, ref.lastModifiedMillis, ref.sizeBytes, null)
                for (face in faces) {
                    val values = face.embedding.toFloatArray()
                    val bytes = ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                    values.forEach { bytes.putFloat(it) }
                    queries.insertFace(ref.id.value, 0.4, 0.4, 0.6, 0.6, bytes.array())
                }
            }
        }
    }

    /** Random unit vectors are nearly orthogonal; [PLANTED] faces are noisy copies of [query] (cosine ~0.7). */
    private fun syntheticFaces(
        random: Random,
        query: FaceEmbedding,
        dimension: Int,
    ): List<Pair<PhotoRef, List<IndexedFace>>> {
        val queryValues = query.toFloatArray()
        val noise = sqrt(PLANTED_NOISE / dimension)
        return List(PHOTOS) { photo ->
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
            ref to faces
        }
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

    private suspend fun elapsedMs(block: suspend () -> Unit): Double {
        val mark = TimeSource.Monotonic.markNow()
        block()
        return mark.elapsedNow().inWholeMicroseconds / MICROS_PER_MS
    }

    private suspend fun medianMs(block: suspend () -> Unit): Double {
        repeat(WARMUP) { block() }
        return List(RUNS) { elapsedMs(block) }.sorted()[RUNS / 2]
    }

    private companion object {
        val DIMENSIONS = listOf("sface-2021dec" to 128, "auraface-v1" to 512)
        val THRESHOLDS = MatchThresholds(sure = 0.50f, maybe = 0.40f)
        val BOX = BoundingBox(0.4f, 0.4f, 0.6f, 0.6f)
        val KEY = ByteArray(32) { it.toByte() }
        const val FACES = 50_000
        const val PHOTOS = 25_000
        const val PLANTED = 30
        const val PLANTED_NOISE = 1.0f
        const val GAUSSIAN_TERMS = 12
        const val WARMUP = 3
        const val RUNS = 9
        const val SEED = 7
        const val BUDGET_MS = 1000.0
        const val FIRST_BUDGET_MS = 10_000.0
        const val MICROS_PER_MS = 1000.0
    }
}
