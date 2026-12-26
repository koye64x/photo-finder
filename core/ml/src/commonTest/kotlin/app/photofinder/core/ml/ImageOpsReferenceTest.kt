package app.photofinder.core.ml

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The optimized image operations must give exactly the same bytes as the straightforward per-pixel code in
 * [Reference]: vectors in existing indexes were computed with it, so any difference is a change of preprocessing
 * and requires a new [PREPROCESSING_VERSION].
 */
class ImageOpsReferenceTest {
    private val random = Random(20261226)

    private fun randomImage(
        width: Int,
        height: Int,
    ) = RgbImage(width, height, random.nextBytes(width * height * RgbImage.CHANNELS))

    /** Only 0 and 255: the largest differences between neighbours, so rounding and clamping are at their limits. */
    private fun extremeImage(
        width: Int,
        height: Int,
    ) = RgbImage(width, height, ByteArray(width * height * RgbImage.CHANNELS) { if (random.nextBoolean()) -1 else 0 })

    private fun images(
        width: Int,
        height: Int,
    ) = listOf(randomImage(width, height), extremeImage(width, height))

    private fun randomSize() = random.nextInt(1, MAX_SIDE) to random.nextInt(1, MAX_SIDE)

    private fun assertSame(
        expected: RgbImage,
        actual: RgbImage,
        message: String,
    ) {
        assertEquals(expected.width to expected.height, actual.width to actual.height, message)
        assertContentEquals(expected.pixels, actual.pixels, message)
    }

    @Test
    fun resizeMatchesReference() {
        val fixed =
            listOf(
                // Bilinear only, box filter only, both; up and down; one-pixel sides; uneven factors.
                (200 to 150) to (137 to 103),
                (200 to 150) to (100 to 75),
                (301 to 203) to (64 to 43),
                (320 to 40) to (31 to 4),
                (40 to 30) to (97 to 71),
                (50 to 40) to (90 to 13),
                (1 to 1) to (5 to 7),
                (1 to 60) to (1 to 17),
                (60 to 1) to (17 to 3),
                (37 to 29) to (1 to 1),
                (2 to 2) to (3 to 3),
            )
        val generated = List(RANDOM_CASES) { randomSize() to randomSize() }
        for ((from, to) in fixed + generated) {
            val (w, h) = from
            val (newW, newH) = to
            for (image in images(w, h)) {
                val expected = Reference.resize(image, newW, newH)
                assertSame(expected, image.resize(newW, newH), "${w}x$h -> ${newW}x$newH")
            }
        }
    }

    @Test
    fun scaledToFitAndLetterboxMatchReferenceAtPipelineSizes() {
        val landscape = randomImage(1344, 1008)
        val portrait = randomImage(1512, 2016)
        for (image in listOf(landscape, portrait)) {
            val scale = 1024f / max(image.width, image.height)
            val w = (image.width * scale).roundToInt()
            val h = (image.height * scale).roundToInt()
            val scaled = image.scaledToFit(1024)
            assertSame(Reference.resize(image, w, h), scaled, "scaledToFit ${image.width}x${image.height}")

            val boxed = scaled.letterbox(640)
            val inner = Reference.resize(scaled, (w * boxed.scale).roundToInt(), (h * boxed.scale).roundToInt())
            assertSame(Reference.padded(inner, 640), boxed.image, "letterbox ${w}x$h")
        }
    }

    @Test
    fun warpAffineMatchesReference() {
        repeat(RANDOM_CASES) {
            val w = random.nextInt(1, MAX_SIDE)
            val h = random.nextInt(1, MAX_SIDE)
            // Any rotation, zoom in and out; the source center lands anywhere near the output, so the output
            // reaches over every edge of the source.
            val angle = random.nextDouble(2 * PI)
            val zoom = random.nextDouble(0.2, 5.0)
            val a = (cos(angle) * zoom).toFloat()
            val b = (sin(angle) * zoom).toFloat()
            val c = random.nextInt(-20, 80) - (a * w - b * h) / 2
            val f = random.nextInt(-20, 80) - (b * w + a * h) / 2
            val transform = AffineTransform(a, -b, c, b, a, f)
            for (image in images(w, h)) {
                val expected = Reference.warpAffine(image, transform, 61, 47)
                assertSame(expected, image.warpAffine(transform, 61, 47), "${w}x$h $transform")
            }
        }
    }

    @Test
    fun warpAffineMatchesReferenceAtExactEdges() {
        // Integer and half-pixel shifts: samples fall exactly on the first and last row and column.
        for (image in images(9, 7)) {
            for (shiftX in listOf(-9f, -8.5f, -1f, -0.5f, -0f, 0f, 0.5f, 1f, 8f)) {
                for (shiftY in listOf(-7f, -6.5f, -1f, 0f, 0.5f, 1f, 6f)) {
                    val transform = AffineTransform(1f, 0f, shiftX, 0f, 1f, shiftY)
                    val expected = Reference.warpAffine(image, transform, 11, 10)
                    assertSame(expected, image.warpAffine(transform, 11, 10), "$transform")
                }
            }
        }
    }

    @Test
    fun warpAffineRejectsDegenerateTransformsLikeReference() {
        val image = randomImage(5, 5)
        // Nearly zero scale: source coordinates become NaN, or infinite from the fifth column on.
        for (scale in listOf(2e-39f, 1e-38f)) {
            val transform = AffineTransform(scale, 0f, 0f, 0f, 1f, 0f)
            assertFailsWith<IllegalArgumentException>("$scale") { Reference.warpAffine(image, transform, 5, 5) }
            assertFailsWith<IllegalArgumentException>("$scale") { image.warpAffine(transform, 5, 5) }
        }
    }

    @Test
    fun exifOrientationMatchesReference() {
        val sizes = listOf(1 to 1, 1 to 9, 9 to 1, 2 to 3, 64 to 64, 65 to 63, 130 to 71, 71 to 200)
        for ((w, h) in sizes) {
            val image = randomImage(w, h)
            for (orientation in 0..9) {
                assertSame(
                    Reference.applyExifOrientation(image, orientation),
                    image.applyExifOrientation(orientation),
                    "${w}x$h orientation $orientation",
                )
            }
        }
    }

    @Test
    fun toChwMatchesReference() {
        val normalizations = listOf(0f to 1f, 127.5f to 127.5f, 127.5f to 128f, 0f to 255f, 103.94f to -57.3f)
        // 256 pixels per channel value: every byte appears in every channel.
        val allValues = RgbImage(256, 1, ByteArray(256 * RgbImage.CHANNELS) { (it / 3 + it % 3 * 85).toByte() })
        for (image in listOf(allValues, randomImage(31, 17), randomImage(1, 1))) {
            for (order in ChannelOrder.entries) {
                for ((mean, std) in normalizations) {
                    assertContentEquals(
                        Reference.toChw(image, order, mean, std),
                        image.toChw(order, mean, std),
                        "$order mean=$mean std=$std",
                    )
                }
            }
        }
    }

    private companion object {
        const val RANDOM_CASES = 150
        const val MAX_SIDE = 90
    }
}

/** Straightforward implementation: every pixel and channel on its own. Do not optimize. */
private object Reference {
    private const val MAX_CHANNEL = 255

    fun resize(
        image: RgbImage,
        newWidth: Int,
        newHeight: Int,
    ): RgbImage {
        if (newWidth == image.width && newHeight == image.height) return image
        val factor = min(image.width / newWidth, image.height / newHeight)
        val source = if (factor >= 2) boxShrink(image, factor) else image
        return resizeBilinear(source, newWidth, newHeight)
    }

    private fun boxShrink(
        image: RgbImage,
        factor: Int,
    ): RgbImage {
        val w = image.width / factor
        val h = image.height / factor
        return build(w, h) { x, y, ch ->
            var sum = 0
            for (sy in y * factor until (y + 1) * factor) {
                for (sx in x * factor until (x + 1) * factor) sum += image.value(sx, sy, ch)
            }
            sum / (factor * factor)
        }
    }

    private fun resizeBilinear(
        image: RgbImage,
        newWidth: Int,
        newHeight: Int,
    ): RgbImage {
        val sx = image.width.toFloat() / newWidth
        val sy = image.height.toFloat() / newHeight
        return build(newWidth, newHeight) { x, y, ch ->
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (image.width - 1).toFloat())
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (image.height - 1).toFloat())
            bilinear(image, fx, fy, ch, clampToEdge = true)
        }
    }

    fun warpAffine(
        image: RgbImage,
        transform: AffineTransform,
        outWidth: Int,
        outHeight: Int,
    ): RgbImage {
        val inverse = transform.inverse()
        return build(outWidth, outHeight) { x, y, ch ->
            val src = inverse.apply(Point(x.toFloat(), y.toFloat()))
            bilinear(image, src.x, src.y, ch, clampToEdge = false)
        }
    }

    private fun bilinear(
        image: RgbImage,
        fx: Float,
        fy: Float,
        ch: Int,
        clampToEdge: Boolean,
    ): Int {
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val wx = fx - x0
        val wy = fy - y0
        val v00 = image.valueOrBorder(x0, y0, ch, clampToEdge)
        val v10 = image.valueOrBorder(x0 + 1, y0, ch, clampToEdge)
        val v01 = image.valueOrBorder(x0, y0 + 1, ch, clampToEdge)
        val v11 = image.valueOrBorder(x0 + 1, y0 + 1, ch, clampToEdge)
        val top = v00 + (v10 - v00) * wx
        val bottom = v01 + (v11 - v01) * wx
        return (top + (bottom - top) * wy).roundToInt().coerceIn(0, MAX_CHANNEL)
    }

    fun padded(
        image: RgbImage,
        size: Int,
    ) = build(size, size) { x, y, ch -> if (x < image.width && y < image.height) image.value(x, y, ch) else 0 }

    fun applyExifOrientation(
        image: RgbImage,
        orientation: Int,
    ): RgbImage {
        if (orientation !in 2..8) return image
        val w = image.width
        val h = image.height
        return build(if (orientation >= 5) h else w, if (orientation >= 5) w else h) { x, y, ch ->
            when (orientation) {
                2 -> image.value(w - 1 - x, y, ch)
                3 -> image.value(w - 1 - x, h - 1 - y, ch)
                4 -> image.value(x, h - 1 - y, ch)
                5 -> image.value(y, x, ch)
                6 -> image.value(y, h - 1 - x, ch)
                7 -> image.value(w - 1 - y, h - 1 - x, ch)
                else -> image.value(w - 1 - y, x, ch)
            }
        }
    }

    fun toChw(
        image: RgbImage,
        order: ChannelOrder,
        mean: Float,
        std: Float,
    ): FloatArray {
        val plane = image.width * image.height
        return FloatArray(plane * RgbImage.CHANNELS) { i ->
            val channel = i / plane
            val source = if (order == ChannelOrder.RGB) channel else 2 - channel
            (image.value(i % plane % image.width, i % plane / image.width, source).toFloat() - mean) / std
        }
    }

    private inline fun build(
        width: Int,
        height: Int,
        value: (x: Int, y: Int, ch: Int) -> Int,
    ): RgbImage {
        val out = ByteArray(width * height * RgbImage.CHANNELS)
        for (y in 0 until height) {
            for (x in 0 until width) {
                for (ch in 0 until RgbImage.CHANNELS) {
                    out[(y * width + x) * RgbImage.CHANNELS + ch] = value(x, y, ch).toByte()
                }
            }
        }
        return RgbImage(width, height, out)
    }

    private fun RgbImage.value(
        x: Int,
        y: Int,
        ch: Int,
    ): Int = pixels[(y * width + x) * RgbImage.CHANNELS + ch].toInt() and MAX_CHANNEL

    private fun RgbImage.valueOrBorder(
        x: Int,
        y: Int,
        ch: Int,
        clampToEdge: Boolean,
    ): Float =
        if (clampToEdge || (x in 0 until width && y in 0 until height)) {
            value(x.coerceIn(0, width - 1), y.coerceIn(0, height - 1), ch).toFloat()
        } else {
            0f
        }
}
