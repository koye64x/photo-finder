package app.photofinder.feature.session

import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.ImageIoPhotoDecoder
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.ml.ModelFaceEmbedder
import app.photofinder.core.ml.OrtInferenceSession
import app.photofinder.core.ml.YuNetDetector
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.Locale
import java.util.Properties
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Accuracy test on the reference set in testdata/ (see docs/testdata.md): the acceptance criterion for any
 * ML change (AGENTS.md). Runs pipelines A and B end to end with the real models for every embedding candidate,
 * writes a threshold sweep to build/reports/accuracy/, and enforces testdata/accuracy.properties once it exists:
 * then the model it names must be present and evaluated, otherwise the test fails. Skipped when testdata/ is not
 * cloned, unless [REQUIRE_TESTDATA_ENV] is set.
 */
class AccuracyTest {
    private val root = File(System.getProperty("user.dir")).resolve("../..").canonicalFile
    private val testdata = root.resolve("testdata")
    private val models = root.resolve("models")

    private val candidates =
        listOf(
            "sface_2021dec.onnx" to EmbedderSpec.SFACE,
            "auraface_v1_glintr100.onnx" to EmbedderSpec.AURAFACE,
        )

    @Test
    fun accuracyOnReferenceSet() =
        runBlocking {
            val labels = testdata.resolve("labels.csv")
            val labeled = labels.isFile && labels.readLines().drop(1).any { it.isNotBlank() }
            val missing = "testdata/ has no labeled photos: clone the reference set (docs/testdata.md)"
            // A build that has access to the reference set (trusted CI) must not skip the gate silently.
            if (System.getenv(REQUIRE_TESTDATA_ENV).toBoolean()) {
                assertTrue(labeled, missing)
            } else {
                assumeTrue(missing, labeled)
            }
            val set = ReferenceSet.load(testdata)
            val gate = AccuracyGate.load(testdata.resolve("accuracy.properties"))
            val available = candidates.filter { models.resolve(it.first).length() > LFS_POINTER_MAX_SIZE }
            gate?.let { checkGateModelAvailable(it, available) }
            val reportDir = File("build/reports/accuracy").apply { mkdirs() }

            var gated = 0
            for ((file, spec) in available) {
                val evaluation = evaluate(set, models.resolve(file), spec)
                reportDir.resolve("${spec.name}.md").writeText(evaluation.report())
                if (gate?.model == spec.name) {
                    gate.check(evaluation)
                    gated++
                }
            }
            if (gate != null) assertEquals(1, gated, "Gate model ${gate.model} must be evaluated exactly once")
        }

    /** The model named in accuracy.properties is a known candidate, and its file is present (not an LFS pointer). */
    private fun checkGateModelAvailable(
        gate: AccuracyGate,
        available: List<Pair<String, EmbedderSpec>>,
    ) {
        val required = candidates.filter { it.second.name == gate.model }
        assertEquals(
            1,
            required.size,
            "accuracy.properties names unknown model '${gate.model}', known: ${candidates.map { it.second.name }}",
        )
        assertTrue(
            required.single() in available,
            "Gate model file models/${required.single().first} is missing or an LFS pointer: run git lfs pull",
        )
    }

    private suspend fun evaluate(
        set: ReferenceSet,
        modelFile: File,
        spec: EmbedderSpec,
    ): Evaluation {
        OrtInferenceSession.fromFile(models.resolve("yunet_2023mar.onnx").path).use { detectorSession ->
            OrtInferenceSession.fromFile(modelFile.path).use { embedderSession ->
                val analyzer =
                    FaceAnalyzer(
                        ImageIoPhotoDecoder(),
                        YuNetDetector(detectorSession),
                        ModelFaceEmbedder(embedderSession, spec),
                    )
                val index = InMemoryFaceIndex()
                val started = TimeSource.Monotonic.markNow()
                var faces = 0
                for (photo in set.photos) {
                    val ref = PhotoRef(PhotoId(photo.name), photo.lastModified(), photo.length())
                    val found = analyzer.analyzePhoto(photo.readBytes())
                    index.put(ref, found.map { IndexedFace(ref.id, it.box, it.embedding) })
                    faces += found.size
                }
                val msPerPhoto = started.elapsedNow().inWholeMilliseconds.toDouble() / set.photos.size
                val queries = set.queries.mapValues { (_, selfies) -> query(analyzer, selfies) }
                return Evaluation(spec.name, set, faces, msPerPhoto, queries, FindMyPhotosRunner(index))
            }
        }
    }

    /** Session query: the largest face of each selfie, averaged like [EmbeddingAccumulator] does for frames. */
    private suspend fun query(
        analyzer: FaceAnalyzer,
        selfies: List<File>,
    ): FaceEmbedding? {
        val embeddings =
            selfies.mapNotNull { selfie ->
                analyzer.analyzePhoto(selfie.readBytes()).maxByOrNull { it.box.width * it.box.height }?.embedding
            }
        return if (embeddings.isEmpty()) null else FaceEmbedding.average(embeddings)
    }

    private companion object {
        const val LFS_POINTER_MAX_SIZE = 1024L

        /** Set to `true` where the reference set must be present (CI with access to it): skipping is then a failure. */
        const val REQUIRE_TESTDATA_ENV = "PHOTOFINDER_REQUIRE_TESTDATA"
    }
}

/**
 * testdata/: event-photos/, guest-camera/<person>/ captures, labels "photo,person" ([expected]) and optional
 * labels-unverified.csv with appearances that are possible but not confirmed ([unverified]): finding those is
 * neither a hit nor a false positive.
 */
private class ReferenceSet(
    val photos: List<File>,
    val queries: Map<String, List<File>>,
    val expected: Map<String, Set<String>>,
    val unverified: Map<String, Set<String>>,
    val version: String,
) {
    companion object {
        /** Commit of the reference set repository, so before/after numbers can be compared on the same data. */
        private fun versionOf(dir: File): String =
            runCatching {
                val git = ProcessBuilder("git", "-C", dir.path, "describe", "--always", "--dirty").start()
                git.inputStream
                    .bufferedReader()
                    .readText()
                    .trim()
                    .ifEmpty { null }
            }.getOrNull() ?: "unknown"

        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png")

        fun load(dir: File): ReferenceSet {
            val photos = dir.resolve("event-photos").images()
            val queries =
                dir
                    .resolve("guest-camera")
                    .listFiles { f -> f.isDirectory }
                    .orEmpty()
                    .associate { it.name to it.images() }
                    .filterValues { it.isNotEmpty() }
            val expected = readPairs(dir.resolve("labels.csv"))
            val unverified = readPairs(dir.resolve("labels-unverified.csv"))
            check(photos.isNotEmpty()) { "testdata/event-photos has no photos" }
            check(photos.none { it.isLfsPointer() }) { "testdata photos are LFS pointers; run git lfs pull" }
            return ReferenceSet(photos, queries, expected, unverified, versionOf(dir))
        }

        /** "photo,person" rows grouped by person; a missing file means no rows. */
        private fun readPairs(file: File): Map<String, Set<String>> =
            if (!file.isFile) {
                emptyMap()
            } else {
                file
                    .readLines()
                    .drop(1)
                    .filter { it.isNotBlank() }
                    .map { line -> line.split(',').map { it.trim() } }
                    .groupBy({ it[1] }, { it[0] })
                    .mapValues { it.value.toSet() }
            }

        private fun File.images() =
            listFiles { f -> f.extension.lowercase() in IMAGE_EXTENSIONS }.orEmpty().sortedBy { it.name }

        private fun File.isLfsPointer() = length() < 1024 && readText().startsWith("version https://git-lfs")
    }
}

private class FindMyPhotosRunner(
    private val index: InMemoryFaceIndex,
) {
    suspend fun find(
        query: FaceEmbedding,
        thresholds: MatchThresholds,
    ): Pair<Set<String>, Set<String>> {
        val result = FindMyPhotos(index, thresholds).find(query, index.indexedPhotos().values.map { it.photo })
        return result.sure.map { it.key.value }.toSet() to result.maybe.map { it.key.value }.toSet()
    }
}

private data class Score(
    val recallSure: Double,
    val precisionSure: Double,
    val recallAll: Double,
    val precisionAll: Double,
)

private class Evaluation(
    val model: String,
    val set: ReferenceSet,
    val faces: Int,
    val msPerPhoto: Double,
    val queries: Map<String, FaceEmbedding?>,
    val runner: FindMyPhotosRunner,
) {
    /** Micro-averaged over people with a query: "sure" alone and "sure + maybe" (what the guest sees). */
    suspend fun score(thresholds: MatchThresholds): Score {
        var tpSure = 0
        var fpSure = 0
        var tpAll = 0
        var fpAll = 0
        var relevant = 0
        for ((person, query) in queries) {
            val truth = set.expected[person].orEmpty()
            relevant += truth.size
            if (query == null) continue
            val ignored = set.unverified[person].orEmpty() - truth
            val (sure, maybe) = runner.find(query, thresholds).let { (s, m) -> (s - ignored) to (m - ignored) }
            tpSure += sure.count { it in truth }
            fpSure += sure.count { it !in truth }
            tpAll += (sure + maybe).count { it in truth }
            fpAll += (sure + maybe).count { it !in truth }
        }
        return Score(
            recallSure = ratio(tpSure, relevant),
            precisionSure = ratio(tpSure, tpSure + fpSure),
            recallAll = ratio(tpAll, relevant),
            precisionAll = ratio(tpAll, tpAll + fpAll),
        )
    }

    suspend fun report(): String =
        buildString {
            appendLine("# Accuracy: $model")
            appendLine()
            appendLine("- Reference set version: ${set.version}")
            appendLine("- Photos: ${set.photos.size}, faces found: $faces, people with queries: ${queries.size}")
            appendLine(
                "- Labeled appearances: ${set.expected.values.sumOf { it.size }}, " +
                    "unverified (not scored): ${set.unverified.values.sumOf { it.size }}",
            )
            appendLine("- Queries without a detected face: ${queries.filterValues { it == null }.keys.sorted()}")
            appendLine("- Indexing on this machine: ${msPerPhoto.roundToInt()} ms per photo")
            appendLine()
            appendLine("| sure | maybe | recall sure | precision sure | recall all | precision all |")
            appendLine("| --- | --- | --- | --- | --- | --- |")
            for (step in SWEEP_STEPS) {
                val sure = SWEEP_START + step * SWEEP_STEP
                val t = MatchThresholds(sure = sure, maybe = (sure - MAYBE_GAP).coerceAtLeast(0f))
                val s = score(t)
                appendLine(
                    "| %.2f | %.2f | %.3f | %.3f | %.3f | %.3f |"
                        .format(
                            Locale.ROOT,
                            t.sure,
                            t.maybe,
                            s.recallSure,
                            s.precisionSure,
                            s.recallAll,
                            s.precisionAll,
                        ),
                )
            }
        }

    private fun ratio(
        numerator: Int,
        denominator: Int,
    ) = if (denominator == 0) 0.0 else numerator.toDouble() / denominator

    private companion object {
        const val SWEEP_START = 0.2f
        const val SWEEP_STEP = 0.05f
        const val MAYBE_GAP = 0.1f
        val SWEEP_STEPS = 0..12
    }
}

/**
 * Fixed acceptance thresholds (testdata/accuracy.properties): `model`, `sure`, `maybe`, `minRecallAll`,
 * `minPrecisionSure`. Changed only in a dedicated PR with before/after numbers.
 */
private class AccuracyGate(
    val model: String,
    private val thresholds: MatchThresholds,
    private val minRecallAll: Double,
    private val minPrecisionSure: Double,
) {
    suspend fun check(evaluation: Evaluation) {
        val score = evaluation.score(thresholds)
        assertTrue(score.recallAll >= minRecallAll, "$model: recall (sure + maybe) ${score.recallAll} < $minRecallAll")
        assertTrue(
            score.precisionSure >= minPrecisionSure,
            "$model: precision (sure) ${score.precisionSure} < $minPrecisionSure",
        )
    }

    companion object {
        fun load(file: File): AccuracyGate? {
            if (!file.isFile) return null
            val p = Properties().apply { file.inputStream().use { load(it) } }
            return AccuracyGate(
                model = p.getProperty("model"),
                thresholds = MatchThresholds(p.getProperty("sure").toFloat(), p.getProperty("maybe").toFloat()),
                minRecallAll = p.getProperty("minRecallAll").toDouble(),
                minPrecisionSure = p.getProperty("minPrecisionSure").toDouble(),
            )
        }
    }
}
