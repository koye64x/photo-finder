package app.photofinder.feature.indexing

import app.photofinder.core.ml.BitmapFactoryPhotoDecoder
import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.InferenceSession
import app.photofinder.core.ml.ModelFaceEmbedder
import app.photofinder.core.ml.YuNetDetector
import app.photofinder.core.ml.space
import app.photofinder.core.storage.SafPhotoFolder
import java.io.File

private const val WARMUP_PHOTOS = 20

/** The number of photos the app analyzes at once on this device. */
internal fun defaultParallelism(): Int {
    val runtime = Runtime.getRuntime()
    return indexingParallelism(runtime.availableProcessors(), runtime.maxMemory())
}

/** Indexing with SFace, once per number of photos analyzed at the same time, to choose [indexingParallelism]. */
internal class ParallelismBenchmark(
    private val report: BenchmarkReport,
    private val device: DeviceState,
    private val search: SearchBenchmark,
    yunet: InferenceSession,
    sface: InferenceSession,
) {
    private val extractor =
        FaceAnalyzer(
            BitmapFactoryPhotoDecoder(),
            YuNetDetector(yunet),
            ModelFaceEmbedder(sface, EmbedderSpec.SFACE),
        ).asPhotoFaceExtractor()

    suspend fun run(
        folder: SafPhotoFolder,
        values: List<Int>,
        limit: Int,
    ) {
        report.section("Indexing by parallelism, ${EmbedderSpec.SFACE.name}")
        report.line("The app's choice on this device: ${defaultParallelism()} photos at once.")
        report.line()
        report.line("| photos at once | ms per photo | writes | peak memory so far, MB | heat after |")
        report.line("| --- | --- | --- | --- | --- |")
        index(folder, values.first(), WARMUP_PHOTOS)
        for (value in values) {
            val (times, ms) = index(folder, value, limit)
            val writes = times.count(StageTimes.WRITE)
            report.line("| $value | %.0f | $writes | ${device.peakMemoryMb()} | ${device.heat()} |".fmt(ms))
        }
    }

    /** Indexes into a new index; returns the stage times and ms per photo. */
    private suspend fun index(
        folder: SafPhotoFolder,
        parallelism: Int,
        limit: Int,
    ): Pair<StageTimes, Double> {
        val times = StageTimes()
        val file = File(folder.ensureDataDir(), "benchmark-parallelism.db")
        val ms =
            search.openIndex(file, EmbedderSpec.SFACE.space).use { index ->
                index.clear()
                val pipeline =
                    IndexingPipeline(times.folder(folder, limit), times.index(index), extractor, parallelism)
                elapsedMs { IndexingRunner(pipeline).run() }
            }
        return times to ms / times.finishedPhotos.size
    }
}
