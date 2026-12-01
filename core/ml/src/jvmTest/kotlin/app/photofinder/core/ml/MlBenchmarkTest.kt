package app.photofinder.core.ml

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.TimeSource

/**
 * JVM benchmark of pipeline A stages on a synthetic phone-sized JPEG (no real faces: people photos are not
 * committed, see docs/testdata.md). Writes build/reports/benchmark/ml.md to track regressions between runs on
 * the same machine; it asserts nothing, because absolute times depend on the machine. Per-photo time on real
 * photos is in the accuracy report.
 */
class MlBenchmarkTest {
    private val models = File(System.getProperty("user.dir")).resolve("../../models").canonicalFile

    @Test
    fun pipelineStages() =
        runBlocking {
            val yunet = models.resolve("yunet_2023mar.onnx")
            assumeTrue("yunet is missing or an LFS pointer; run git lfs pull", yunet.isModel())
            val jpeg = syntheticJpeg()
            val decoder = ImageIoPhotoDecoder()
            val config = AnalyzerConfig()

            val decodeMs = medianMs { decoder.decode(jpeg, config.maxSide).scaledToFit(config.maxSide) }
            val image = decoder.decode(jpeg, config.maxSide).scaledToFit(config.maxSide)
            val detectMs =
                OrtInferenceSession.fromFile(yunet.path).use { session ->
                    val detector = YuNetDetector(session)
                    medianMs { detector.detect(image) }
                }
            val crop = RgbImage(ALIGNED_FACE_SIZE, ALIGNED_FACE_SIZE, Random(1).nextBytes(CROP_BYTES))
            val embedMs =
                EMBEDDERS
                    .filter { (file, _) -> models.resolve(file).isModel() }
                    .map { (file, spec) ->
                        OrtInferenceSession.fromFile(models.resolve(file).path).use { session ->
                            val embedder = ModelFaceEmbedder(session, spec)
                            spec.name to medianMs { embedder.embed(crop) }
                        }
                    }

            val report =
                buildString {
                    appendLine("# ML pipeline benchmark (JVM)")
                    appendLine()
                    appendLine("- Input: synthetic JPEG ${PHOTO_WIDTH}x$PHOTO_HEIGHT, analyzed at ${config.maxSide} px")
                    val cpus = Runtime.getRuntime().availableProcessors()
                    appendLine("- Median of $RUNS runs after $WARMUP warm-up runs, $cpus CPUs")
                    appendLine()
                    appendLine("| stage | ms |")
                    appendLine("| --- | --- |")
                    appendLine(row("decode + downscale", decodeMs))
                    appendLine(row("detect (YuNet)", detectMs))
                    for ((model, ms) in embedMs) appendLine(row("embed one face ($model)", ms))
                    appendLine()
                    appendLine("Estimated per photo with $TYPICAL_FACES faces (decode + detect + embed):")
                    appendLine()
                    for ((model, ms) in embedMs) {
                        appendLine("- $model: %.0f ms".format(Locale.ROOT, decodeMs + detectMs + TYPICAL_FACES * ms))
                    }
                }
            File("build/reports/benchmark").apply { mkdirs() }.resolve("ml.md").writeText(report)
        }

    /** Smooth gradients with noise: compresses and decodes like a photo, unlike flat color or pure noise. */
    private fun syntheticJpeg(): ByteArray {
        val random = Random(SEED)
        val image = BufferedImage(PHOTO_WIDTH, PHOTO_HEIGHT, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until PHOTO_HEIGHT) {
            for (x in 0 until PHOTO_WIDTH) {
                val r = (x * CHANNEL_MAX / PHOTO_WIDTH + random.nextInt(NOISE)) and CHANNEL_MAX
                val g = (y * CHANNEL_MAX / PHOTO_HEIGHT + random.nextInt(NOISE)) and CHANNEL_MAX
                val b = ((x + y) * CHANNEL_MAX / (PHOTO_WIDTH + PHOTO_HEIGHT)) and CHANNEL_MAX
                image.setRGB(x, y, (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b)
            }
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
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

    private fun row(
        stage: String,
        ms: Double,
    ) = "| $stage | %.1f |".format(Locale.ROOT, ms)

    private fun File.isModel() = length() > LFS_POINTER_MAX_SIZE

    private companion object {
        val EMBEDDERS =
            listOf(
                "sface_2021dec.onnx" to EmbedderSpec.SFACE,
                "auraface_v1_glintr100.onnx" to EmbedderSpec.AURAFACE,
            )
        const val PHOTO_WIDTH = 4032
        const val PHOTO_HEIGHT = 3024
        const val CROP_BYTES = ALIGNED_FACE_SIZE * ALIGNED_FACE_SIZE * RgbImage.CHANNELS
        const val TYPICAL_FACES = 3
        const val WARMUP = 3
        const val RUNS = 9
        const val SEED = 42
        const val NOISE = 24
        const val CHANNEL_MAX = 255
        const val RED_SHIFT = 16
        const val GREEN_SHIFT = 8
        const val MICROS_PER_MS = 1000.0
        const val LFS_POINTER_MAX_SIZE = 1024L
    }
}
