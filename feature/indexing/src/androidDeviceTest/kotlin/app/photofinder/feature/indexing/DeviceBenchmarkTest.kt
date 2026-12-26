package app.photofinder.feature.indexing

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.photofinder.core.db.SqlFaceIndex
import app.photofinder.core.ml.BitmapFactoryPhotoDecoder
import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.ExifOrientation
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.LargestFace
import app.photofinder.core.ml.ModelFaceEmbedder
import app.photofinder.core.ml.OrtInferenceSession
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.ml.YuNetDetector
import app.photofinder.core.ml.applyExifOrientation
import app.photofinder.core.ml.scaledToFit
import app.photofinder.core.ml.space
import app.photofinder.core.storage.FolderGrants
import app.photofinder.core.storage.SafPhotoFolder
import app.photofinder.core.storage.SafTestVolume
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PARTS = 10

// Default of ViewerSession.
private const val MIN_FACE_FRACTION = 0.15f

/**
 * Benchmark of the prototype on a real tablet (docs/device-benchmark.md): indexes a real photo folder on the memory
 * card with the app's own pipeline and measures the stages, recognition of a guest and the search. Skipped unless
 * the instrumentation argument `benchmarkFolder` names the folder, relative to the card root.
 *
 * Photos are only read. The index goes to the test app's data dir on the card, under a random key, and is deleted at
 * the end; the report holds numbers only. It asserts nothing about speed: times depend on the device.
 */
@RunWith(AndroidJUnit4::class)
class DeviceBenchmarkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments: Bundle = InstrumentationRegistry.getArguments()
    private val device = DeviceState(context)
    private val report = BenchmarkReport()
    private val search = SearchBenchmark(context, report)

    @Test
    fun benchmark() {
        val path = arguments.getString("benchmarkFolder")
        assumeTrue("Pass benchmarkFolder to run", path != null)
        val volume = checkNotNull(SafTestVolume.find(context)) { "No memory card" }
        val tree = volume.pickFolder(path!!)
        val folder = SafPhotoFolder(context, tree)
        val screen = keepScreenOn()
        try {
            // runBlocking, not runTest: real time, and no test timeout.
            runBlocking { benchmark(folder) }
        } finally {
            instrumentation.runOnMainSync { screen.finish() }
            cleanUp(folder, tree)
            report.publish(arguments)
        }
    }

    private suspend fun benchmark(folder: SafPhotoFolder) {
        folder.deleteDataDir() // Left by an interrupted run.
        report.line("# Device benchmark")
        report.line()
        report.line("- ${device.describe()}")
        if (device.debuggable) report.line("- Debuggable build: common Kotlin code runs slower than in a release build")

        val comparison = arguments.getString("benchmarkParallelism")
        if (comparison != null) {
            val values = comparison.split(',').map { it.trim().toInt() }
            val limit = intArgument("benchmarkPhotos", ALL_PHOTOS)
            OrtInferenceSession.fromBytes(resource(YUNET_MODEL), MODEL_THREADS).use { yunet ->
                OrtInferenceSession.fromBytes(resource(SFACE_MODEL), MODEL_THREADS).use { sface ->
                    ParallelismBenchmark(report, device, search, yunet, sface).run(folder, values, limit)
                }
            }
            return
        }

        // SFace first: peak memory only grows, so the larger model must not hide it.
        indexFolder(folder, EmbedderSpec.SFACE, intArgument("benchmarkPhotos", ALL_PHOTOS)) {
            OrtInferenceSession.fromBytes(resource(SFACE_MODEL), MODEL_THREADS)
        }
        val auraFace = File(AURAFACE_PATH)
        if (auraFace.canRead()) {
            val photos = intArgument("benchmarkAuraFacePhotos", AURAFACE_PHOTOS)
            // From the file: the model is larger than the Java heap.
            indexFolder(
                folder,
                EmbedderSpec.AURAFACE,
                photos,
            ) { OrtInferenceSession.fromFile(AURAFACE_PATH, MODEL_THREADS) }
        } else {
            report.line()
            report.line("AuraFace skipped: no $AURAFACE_PATH")
        }
        report.section("Search over ${SearchBenchmark.FACES} synthetic faces, SQLCipher on the card")
        for (spec in listOf(EmbedderSpec.SFACE, EmbedderSpec.AURAFACE)) {
            search.largeIndex(folder.ensureDataDir(), spec)
        }
        report.line("- Peak process memory: ${device.peakMemoryMb()} MB")
    }

    private suspend fun indexFolder(
        folder: SafPhotoFolder,
        spec: EmbedderSpec,
        limit: Int,
        openModel: () -> OrtInferenceSession,
    ) {
        OrtInferenceSession.fromBytes(resource(YUNET_MODEL), MODEL_THREADS).use { yunet ->
            openModel().use { session ->
                report.section("Indexing, ${spec.name}")
                val times = StageTimes()
                val analyzer =
                    FaceAnalyzer(
                        times.decoder(BitmapFactoryPhotoDecoder()),
                        times.detector(YuNetDetector(yunet)),
                        times.embedder(ModelFaceEmbedder(session, spec)),
                    )
                val file = File(folder.ensureDataDir(), "benchmark-${spec.name}.db")
                search.openIndex(file, spec.space).use { runIndexing(folder, it, analyzer, times, limit) }
                search.openIndex(file, spec.space).use { search.ownFaces(it) }

                recognize(
                    folder,
                    FaceAnalyzer(BitmapFactoryPhotoDecoder(), YuNetDetector(yunet), ModelFaceEmbedder(session, spec)),
                )
                report.line("- Peak process memory so far: ${device.peakMemoryMb()} MB")
            }
        }
    }

    private suspend fun runIndexing(
        folder: SafPhotoFolder,
        index: SqlFaceIndex,
        analyzer: FaceAnalyzer,
        times: StageTimes,
        limit: Int,
    ) {
        val extractor = analyzer.asPhotoFaceExtractor()
        val timed = PhotoFaceExtractor { photo, bytes -> times.measure(ANALYZE) { extractor.extract(photo, bytes) } }
        val pipeline = IndexingPipeline(times.folder(folder, limit), times.index(index), timed, defaultParallelism())
        val runner = IndexingRunner(pipeline)
        val heatBefore = device.heat()
        val start = System.nanoTime()
        runner.run()
        val totalMs = (System.nanoTime() - start) / StageTimes.NANOS_PER_MS

        val progress = runner.progress.value
        assertEquals(IndexingStatus.DONE, progress.status)
        val photos = times.finishedPhotos.size
        assertTrue(photos > 0, "No photos indexed, ${progress.failed} failed")
        val faces = times.count(StageTimes.EMBED)
        report.line("- $photos photos, $faces faces, ${progress.failed} failed; total %.0f s".fmt(totalMs / MS_PER_S))
        report.line("- **%.0f ms per photo**, ${defaultParallelism()} photos at once".fmt(totalMs / photos))
        report.line(
            "- First and last tenth of the run: %s ms per photo".format(firstAndLastTenth(start, times.finishedPhotos)),
        )
        report.line("- Heat before: $heatBefore; after: ${device.heat()}")
        report.line()
        report.line("Photos overlap, so the stages add up to more than the total.")
        report.line()
        report.line("| stage | calls | ms per call | ms per photo |")
        report.line("| --- | --- | --- | --- |")
        val inAnalyzer = listOf(StageTimes.DECODE, StageTimes.DETECT, StageTimes.EMBED)
        for (stage in listOf(StageTimes.LIST, StageTimes.READ) + inAnalyzer + StageTimes.WRITE) {
            val total = times.totalMs(stage)
            val calls = times.count(stage)
            report.line("| $stage | $calls | %.1f | %.1f |".fmt(total / maxOf(calls, 1), total / photos))
        }
        val common = times.totalMs(ANALYZE) - inAnalyzer.sumOf(times::totalMs)
        report.line("| EXIF, downscale, align | - | - | %.1f |".fmt(common / photos))
        report.line()
    }

    /** Per-frame time of a guest session on a photo scaled to the size of a camera frame; the camera is not timed. */
    private suspend fun recognize(
        folder: SafPhotoFolder,
        analyzer: FaceAnalyzer,
    ) {
        val frame = findFrame(folder, analyzer)
        if (frame == null) {
            report.line("- Recognition: no photo with a face large enough")
            return
        }
        val ms = medianMs { analyzer.analyzeLargest(frame, minFaceSize(frame)) }
        report.line("- Recognition: %.0f ms per frame, %.0f ms for $SESSION_FRAMES frames".fmt(ms, ms * SESSION_FRAMES))
    }

    private suspend fun findFrame(
        folder: SafPhotoFolder,
        analyzer: FaceAnalyzer,
    ): RgbImage? {
        for (photo in folder.listPhotos().take(FRAME_CANDIDATES)) {
            val bytes = folder.readPhoto(photo.id)
            val image =
                runCatching { BitmapFactoryPhotoDecoder().decode(bytes, FRAME_SIDE) }
                    .getOrNull()
                    ?.applyExifOrientation(ExifOrientation.read(bytes))
                    ?.scaledToFit(FRAME_SIDE) ?: continue
            if (analyzer.analyzeLargest(image, minFaceSize(image)) is LargestFace.Found) return image
        }
        return null
    }

    private fun keepScreenOn() =
        instrumentation.startActivitySync(
            Intent(context, KeepScreenOnActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )

    private fun cleanUp(
        folder: SafPhotoFolder,
        tree: Uri,
    ) {
        runBlocking { folder.deleteDataDir() }
        FolderGrants(context).release(tree)
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader!!.getResourceAsStream(name)) { "missing resource $name" }
            .use { it.readBytes() }
            .also { check(it.size > LFS_POINTER_MAX_SIZE) { "$name is an LFS pointer; run git lfs pull" } }

    private fun intArgument(
        name: String,
        default: Int,
    ): Int = arguments.getString(name)?.toInt() ?: default

    private companion object {
        const val YUNET_MODEL = "yunet_2023mar.onnx"
        const val SFACE_MODEL = "sface_2021dec.onnx"
        const val AURAFACE_PATH = "/data/local/tmp/auraface_v1_glintr100.onnx"
        const val LFS_POINTER_MAX_SIZE = 1024
        const val ANALYZE = "analyze"
        const val ALL_PHOTOS = Int.MAX_VALUE
        const val AURAFACE_PHOTOS = 200
        const val MS_PER_S = 1000.0

        // FacePipeline.MODEL_THREADS of :composeApp.
        const val MODEL_THREADS = 1

        // Defaults of ViewerSession and CameraXFrameSource; feature modules do not depend on each other.
        const val SESSION_FRAMES = 5
        const val FRAME_SIDE = 640
        const val FRAME_CANDIDATES = 100
    }
}

/** Slows down towards the end if the device throttles. */
private fun firstAndLastTenth(
    start: Long,
    finished: List<Long>,
): String {
    val part = maxOf(finished.size / PARTS, 1)
    val first = (finished[part - 1] - start) / StageTimes.NANOS_PER_MS / part
    val lastStart = if (finished.size > part) finished[finished.size - part - 1] else start
    val last = (finished.last() - lastStart) / StageTimes.NANOS_PER_MS / part
    return "%.0f and %.0f".fmt(first, last)
}

/** The default of `ViewerSession`. */
private fun minFaceSize(frame: RgbImage) = min(frame.width, frame.height) * MIN_FACE_FRACTION
