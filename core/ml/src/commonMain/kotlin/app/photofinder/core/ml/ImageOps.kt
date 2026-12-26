package app.photofinder.core.ml

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_CHANNEL = 255
private const val MIN_DOWNSCALE_FOR_BOX_FILTER = 2

/** Affine map `x' = a*x + b*y + c`, `y' = d*x + e*y + f`. */
data class AffineTransform(
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val e: Float,
    val f: Float,
) {
    fun apply(p: Point): Point = Point(a * p.x + b * p.y + c, d * p.x + e * p.y + f)

    fun inverse(): AffineTransform {
        val det = a * e - b * d
        require(det != 0f) { "Transform is not invertible" }
        val ia = e / det
        val ib = -b / det
        val id = -d / det
        val ie = a / det
        return AffineTransform(ia, ib, -(ia * c + ib * f), id, ie, -(id * c + ie * f))
    }
}

/**
 * Downscales so that the longest side is at most [maxSide]; never upscales. Large reductions use a box filter
 * first to avoid aliasing, then bilinear interpolation to the exact size.
 */
fun RgbImage.scaledToFit(maxSide: Int): RgbImage {
    require(maxSide > 0) { "maxSide must be positive" }
    val longest = max(width, height)
    if (longest <= maxSide) return this
    val scale = maxSide.toFloat() / longest
    return resize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
}

/** Resizes to exactly [newWidth] x [newHeight]. */
fun RgbImage.resize(
    newWidth: Int,
    newHeight: Int,
): RgbImage {
    require(newWidth > 0 && newHeight > 0) { "Size must be positive" }
    if (newWidth == width && newHeight == height) return this
    val factor = min(width / newWidth, height / newHeight)
    val source = if (factor >= MIN_DOWNSCALE_FOR_BOX_FILTER) boxShrink(factor) else this
    return source.resizeBilinear(newWidth, newHeight)
}

/** Averages [factor] x [factor] blocks; trailing pixels that do not fill a block are dropped. */
private fun RgbImage.boxShrink(factor: Int): RgbImage {
    val w = width / factor
    val h = height / factor
    val area = factor * factor
    val sums = IntArray(w * RgbImage.CHANNELS)
    val out = ByteArray(h * sums.size)
    for (y in 0 until h) {
        sums.fill(0)
        for (row in y * factor until (y + 1) * factor) addRowToBlocks(row, factor, sums)
        val target = y * sums.size
        for (i in sums.indices) out[target + i] = (sums[i] / area).toByte()
    }
    return RgbImage(w, h, out)
}

/** Adds each run of [factor] pixels of the [row] to its block's channel [sums]. */
private fun RgbImage.addRowToBlocks(
    row: Int,
    factor: Int,
    sums: IntArray,
) {
    val source = pixels
    var i = row * width * RgbImage.CHANNELS
    for (block in sums.indices step RgbImage.CHANNELS) {
        val end = i + factor * RgbImage.CHANNELS
        while (i < end) {
            sums[block] += source[i].toInt() and MAX_CHANNEL
            sums[block + 1] += source[i + 1].toInt() and MAX_CHANNEL
            sums[block + 2] += source[i + 2].toInt() and MAX_CHANNEL
            i += RgbImage.CHANNELS
        }
    }
}

private fun RgbImage.resizeBilinear(
    newWidth: Int,
    newHeight: Int,
): RgbImage {
    val source = pixels
    val columns = AxisSamples(width, newWidth, RgbImage.CHANNELS)
    val rows = AxisSamples(height, newHeight, width * RgbImage.CHANNELS)
    val out = ByteArray(newWidth * newHeight * RgbImage.CHANNELS)
    var target = 0
    for (y in 0 until newHeight) {
        val row = rows.offset[y]
        val down = rows.next[y]
        val wy = rows.weight[y]
        for (x in 0 until newWidth) {
            val i = row + columns.offset[x]
            val right = columns.next[x]
            val wx = columns.weight[x]
            out[target] = source.bilinear(i, right, down, wx, wy)
            out[target + 1] = source.bilinear(i + 1, right, down, wx, wy)
            out[target + 2] = source.bilinear(i + 2, right, down, wx, wy)
            target += RgbImage.CHANNELS
        }
    }
    return RgbImage(newWidth, newHeight, out)
}

/**
 * Where the pixels of a resized row (or column) come from: byte [offset] of the source pixel, distance to the [next]
 * one (0 at the edge) and its [weight]. [stride] is the distance in bytes between neighbours along this axis.
 */
private class AxisSamples(
    sourceSize: Int,
    targetSize: Int,
    stride: Int,
) {
    val offset = IntArray(targetSize)
    val next = IntArray(targetSize)
    val weight = FloatArray(targetSize)

    init {
        val scale = sourceSize.toFloat() / targetSize
        val last = sourceSize - 1
        for (i in 0 until targetSize) {
            // Pixel-center alignment, as in OpenCV INTER_LINEAR.
            val position = ((i + 0.5f) * scale - 0.5f).coerceIn(0f, last.toFloat())
            val index = position.toInt()
            offset[i] = index * stride
            next[i] = if (index < last) stride else 0
            weight[i] = position - index
        }
    }
}

/**
 * One channel between four neighbouring pixels: byte index [i], the pixels [right] and [down] from it, and weights in
 * 0..1. The result cannot leave the range of the four values, so it needs no clamping.
 */
private fun ByteArray.bilinear(
    i: Int,
    right: Int,
    down: Int,
    wx: Float,
    wy: Float,
): Byte {
    val v00 = (this[i].toInt() and MAX_CHANNEL).toFloat()
    val v10 = (this[i + right].toInt() and MAX_CHANNEL).toFloat()
    val v01 = (this[i + down].toInt() and MAX_CHANNEL).toFloat()
    val v11 = (this[i + down + right].toInt() and MAX_CHANNEL).toFloat()
    val top = v00 + (v10 - v00) * wx
    val bottom = v01 + (v11 - v01) * wx
    return (top + (bottom - top) * wy).roundToInt().toByte()
}

/**
 * Warps the image into an [outWidth] x [outHeight] output; [transform] maps source coordinates to output
 * coordinates (as in OpenCV warpAffine). Pixels that fall outside the source are black.
 */
fun RgbImage.warpAffine(
    transform: AffineTransform,
    outWidth: Int,
    outHeight: Int,
): RgbImage {
    val inverse = transform.inverse()
    val source = pixels
    val down = width * RgbImage.CHANNELS
    val lastX = (width - 1).toFloat()
    val lastY = (height - 1).toFloat()
    val out = ByteArray(outWidth * outHeight * RgbImage.CHANNELS)
    var target = 0
    for (y in 0 until outHeight) {
        // The same order of operations as in AffineTransform.apply, otherwise rounding differs.
        val rowX = inverse.b * y
        val rowY = inverse.e * y
        for (x in 0 until outWidth) {
            val fx = inverse.a * x + rowX + inverse.c
            val fy = inverse.d * x + rowY + inverse.f
            val inside = fx >= 0f && fx < lastX && fy >= 0f && fy < lastY
            if (inside) {
                val x0 = fx.toInt()
                val y0 = fy.toInt()
                val i = y0 * down + x0 * RgbImage.CHANNELS
                val wx = fx - x0
                val wy = fy - y0
                out[target] = source.bilinear(i, RgbImage.CHANNELS, down, wx, wy)
                out[target + 1] = source.bilinear(i + 1, RgbImage.CHANNELS, down, wx, wy)
                out[target + 2] = source.bilinear(i + 2, RgbImage.CHANNELS, down, wx, wy)
            } else {
                writeAtEdge(fx, fy, out, target)
            }
            target += RgbImage.CHANNELS
        }
    }
    return RgbImage(outWidth, outHeight, out)
}

/** Samples a pixel on or outside the image edge into [out]; outside is black (OpenCV BORDER_CONSTANT). */
private fun RgbImage.writeAtEdge(
    fx: Float,
    fy: Float,
    out: ByteArray,
    offset: Int,
) {
    val x0 = floor(fx).toInt()
    val y0 = floor(fy).toInt()
    val wx = fx - x0
    val wy = fy - y0
    for (ch in 0 until RgbImage.CHANNELS) {
        val v00 = channelOrBlack(x0, y0, ch)
        val v10 = channelOrBlack(x0 + 1, y0, ch)
        val v01 = channelOrBlack(x0, y0 + 1, ch)
        val v11 = channelOrBlack(x0 + 1, y0 + 1, ch)
        val top = v00 + (v10 - v00) * wx
        val bottom = v01 + (v11 - v01) * wx
        out[offset + ch] = (top + (bottom - top) * wy).roundToInt().coerceIn(0, MAX_CHANNEL).toByte()
    }
}

private fun RgbImage.channelOrBlack(
    x: Int,
    y: Int,
    ch: Int,
): Float {
    if (x !in 0 until width || y !in 0 until height) return 0f
    return (pixels[(y * width + x) * RgbImage.CHANNELS + ch].toInt() and MAX_CHANNEL).toFloat()
}

/** Result of [letterbox]: the square model input and the factor from original to input coordinates. */
class Letterboxed(
    val image: RgbImage,
    val scale: Float,
)

/**
 * Fits the image into a [size] x [size] square, keeping the aspect ratio. The image sits in the top-left corner
 * and the rest is black, so input coordinates map back to the original by dividing by [Letterboxed.scale].
 */
fun RgbImage.letterbox(size: Int): Letterboxed {
    require(size > 0) { "size must be positive" }
    val scale = size.toFloat() / max(width, height)
    val resized = resize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
    val out = ByteArray(size * size * RgbImage.CHANNELS)
    val rowBytes = resized.width * RgbImage.CHANNELS
    for (y in 0 until resized.height) {
        resized.pixels.copyInto(out, y * size * RgbImage.CHANNELS, y * rowBytes, (y + 1) * rowBytes)
    }
    return Letterboxed(RgbImage(size, size, out), scale)
}

/** Channel order of a model input. */
enum class ChannelOrder { RGB, BGR }

/** Planar CHW float input: `(value - mean) / std` per channel, in the given channel [order]. */
fun RgbImage.toChw(
    order: ChannelOrder,
    mean: Float,
    std: Float,
): FloatArray {
    require(std != 0f) { "std must not be zero" }
    // A channel has only 256 values: normalize each of them once.
    val normalized = FloatArray(MAX_CHANNEL + 1) { (it.toFloat() - mean) / std }
    val source = pixels
    val plane = width * height
    val red = if (order == ChannelOrder.RGB) 0 else 2 * plane
    val blue = 2 * plane - red
    val out = FloatArray(plane * RgbImage.CHANNELS)
    var i = 0
    for (p in 0 until plane) {
        out[red + p] = normalized[source[i].toInt() and MAX_CHANNEL]
        out[plane + p] = normalized[source[i + 1].toInt() and MAX_CHANNEL]
        out[blue + p] = normalized[source[i + 2].toInt() and MAX_CHANNEL]
        i += RgbImage.CHANNELS
    }
    return out
}
