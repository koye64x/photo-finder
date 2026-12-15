package app.photofinder.core.ml

import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Cross-platform check of the ML runtime and photo decoding (docs/roadmap.md, stage 3). The JVM writes reference
 * outputs to fixtures/[OUTPUTS_RESOURCE]; JVM tests and Android device tests compare their own outputs with it.
 * All inputs are synthetic (noise and a generated scene), so the fixture holds no biometrics.
 *
 * Regenerate after changing the models, the inputs below or the JVM decoder:
 * `PHOTOFINDER_WRITE_ML_FIXTURE=<absolute path>/core/ml/fixtures ./gradlew :core:ml:jvmTest --tests '*writeFixture'
 * --rerun`.
 */
object MlParityFixture {
    /** JPEG of [scene], encoded by the JVM. */
    const val SCENE_RESOURCE = "ml-parity-scene.jpg"
    const val OUTPUTS_RESOURCE = "ml-parity.txt"
    const val YUNET_MODEL = "yunet_2023mar.onnx"
    const val SFACE_MODEL = "sface_2021dec.onnx"

    /** YuNet has a fixed 640x640 input; every n-th output value keeps the fixture small. */
    private const val YUNET_INPUT = 640
    private const val YUNET_STRIDE = 37
    private const val BLOCK = 8
    private const val SCENE_WIDTH = 320
    private const val SCENE_HEIGHT = 240
    private const val MAX_BLOCK_DIFF = 4f
    private const val TENSOR_TOLERANCE = 1e-3f
    private const val MIN_COSINE = 0.9999f
    private val FACE_SEEDS = intArrayOf(1, 2, 3)

    /** Smooth gradients, stripes and mild noise: stable under JPEG, but not flat. */
    fun scene(): RgbImage {
        val random = Random(SEED)
        val pixels = ByteArray(SCENE_WIDTH * SCENE_HEIGHT * RgbImage.CHANNELS)
        for (y in 0 until SCENE_HEIGHT) {
            for (x in 0 until SCENE_WIDTH) {
                val i = (y * SCENE_WIDTH + x) * RgbImage.CHANNELS
                val stripe = if ((x / STRIPE + y / STRIPE) % 2 == 0) STRIPE_LIFT else 0
                val wave = (WAVE_AMPLITUDE * sin(x * WAVE_FREQUENCY)).toInt()
                pixels[i] = channel(x * 255 / SCENE_WIDTH + stripe + random.nextInt(NOISE))
                pixels[i + 1] = channel(y * 255 / SCENE_HEIGHT + wave + random.nextInt(NOISE))
                pixels[i + 2] = channel(BLUE_BASE + stripe - wave + random.nextInt(NOISE))
            }
        }
        return RgbImage(SCENE_WIDTH, SCENE_HEIGHT, pixels)
    }

    /** Outputs on this platform: decoded scene, sampled raw YuNet outputs on [scene], SFace vectors of noise crops. */
    suspend fun compute(
        yunet: InferenceSession,
        sface: InferenceSession,
        decoder: PhotoDecoder,
        sceneJpeg: ByteArray,
    ): Map<String, FloatArray> {
        val result = linkedMapOf<String, FloatArray>()
        val decoded = decoder.decode(sceneJpeg, maxSide = 1024)
        result["scene.size"] = floatArrayOf(decoded.width.toFloat(), decoded.height.toFloat())
        result["scene.blocks"] = blockAverages(decoded)

        val boxed = scene().letterbox(YUNET_INPUT)
        val input =
            FloatTensor(
                intArrayOf(1, RgbImage.CHANNELS, YUNET_INPUT, YUNET_INPUT),
                boxed.image.toChw(ChannelOrder.BGR, 0f, 1f),
            )
        yunet.run(input).toSortedMap().forEach { (name, tensor) -> result["yunet.$name"] = tensor.data.sampled() }

        val embedder = ModelFaceEmbedder(sface, EmbedderSpec.SFACE)
        for (seed in FACE_SEEDS) result["sface.$seed"] = embedder.embed(noiseFace(seed)).toFloatArray()
        return result
    }

    /** Checks [actual] against the reference with per-kind tolerances. */
    fun assertMatches(
        expected: Map<String, FloatArray>,
        actual: Map<String, FloatArray>,
    ) {
        assertEquals(expected.keys, actual.keys, "output names")
        for ((name, want) in expected) {
            val got = actual.getValue(name)
            assertEquals(want.size, got.size, "$name: size")
            when {
                name == "scene.size" -> {
                    assertContentEquals(want, got, name)
                }

                name == "scene.blocks" -> {
                    assertWithin(name, want, got) { MAX_BLOCK_DIFF }
                }

                name.startsWith("sface.") -> {
                    val cosine = want.indices.fold(0f) { acc, i -> acc + want[i] * got[i] }
                    assertTrue(cosine >= MIN_COSINE, "$name: cosine $cosine < $MIN_COSINE")
                }

                else -> {
                    assertWithin(name, want, got) { TENSOR_TOLERANCE * (1 + abs(it)) }
                }
            }
        }
    }

    fun format(outputs: Map<String, FloatArray>): String =
        buildString {
            appendLine("# Reference outputs of MlParityFixture, written on the JVM. Do not edit by hand.")
            for ((name, values) in outputs) appendLine("$name ${values.joinToString(" ")}")
        }

    fun parse(text: String): Map<String, FloatArray> =
        text
            .lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line ->
                val parts = line.trim().split(' ')
                parts.first() to FloatArray(parts.size - 1) { parts[it + 1].toFloat() }
            }

    private inline fun assertWithin(
        name: String,
        want: FloatArray,
        got: FloatArray,
        tolerance: (Float) -> Float,
    ) {
        for (i in want.indices) {
            if (abs(want[i] - got[i]) > tolerance(want[i])) fail("$name[$i]: expected ${want[i]}, got ${got[i]}")
        }
    }

    private fun blockAverages(image: RgbImage): FloatArray {
        val cols = image.width / BLOCK
        val rows = image.height / BLOCK
        val out = FloatArray(cols * rows * RgbImage.CHANNELS)
        for (y in 0 until rows * BLOCK) {
            for (x in 0 until cols * BLOCK) {
                val block = ((y / BLOCK) * cols + x / BLOCK) * RgbImage.CHANNELS
                val pixel = (y * image.width + x) * RgbImage.CHANNELS
                for (ch in 0 until RgbImage.CHANNELS) out[block + ch] += image.pixels[pixel + ch].toInt() and BYTE_MASK
            }
        }
        return FloatArray(out.size) { out[it] / (BLOCK * BLOCK) }
    }

    private fun FloatArray.sampled() = FloatArray((size + YUNET_STRIDE - 1) / YUNET_STRIDE) { this[it * YUNET_STRIDE] }

    private fun noiseFace(seed: Int) =
        RgbImage(
            ALIGNED_FACE_SIZE,
            ALIGNED_FACE_SIZE,
            Random(seed).nextBytes(ALIGNED_FACE_SIZE * ALIGNED_FACE_SIZE * RgbImage.CHANNELS),
        )

    private fun channel(value: Int): Byte = value.coerceIn(0, BYTE_MASK).toByte()

    private const val SEED = 42
    private const val STRIPE = 40
    private const val STRIPE_LIFT = 40
    private const val NOISE = 12
    private const val WAVE_AMPLITUDE = 30
    private const val WAVE_FREQUENCY = 0.05f
    private const val BLUE_BASE = 120
    private const val BYTE_MASK = 0xFF
}
