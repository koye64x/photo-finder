package app.photofinder.core.ml

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import java.io.IOException
import kotlin.math.max

private const val BYTE_MASK = 0xFF
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8

/**
 * [PhotoDecoder] on `BitmapFactory` (JPEG, PNG, HEIC, WebP), converted to sRGB. Decodes with a power-of-two sample
 * size (for JPEG libjpeg-turbo scales in the DCT domain, which filters), so the result is never below [maxSide]
 * and at most about twice it; [FaceAnalyzer] downsizes the rest in common code.
 *
 * Not `ImageDecoder`: it always applies EXIF orientation, while [PhotoDecoder] must return the pixels as stored so
 * common code rotates them the same way on every platform.
 */
class BitmapFactoryPhotoDecoder : PhotoDecoder {
    override suspend fun decode(
        bytes: ByteArray,
        maxSide: Int,
    ): RgbImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Unsupported image format")
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize(max(bounds.outWidth, bounds.outHeight), maxSide)
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
        val bitmap =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw IOException("Cannot decode image")
        try {
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val pixels = ByteArray(argb.size * RgbImage.CHANNELS)
            for (i in argb.indices) {
                pixels[i * RgbImage.CHANNELS] = (argb[i] shr RED_SHIFT and BYTE_MASK).toByte()
                pixels[i * RgbImage.CHANNELS + 1] = (argb[i] shr GREEN_SHIFT and BYTE_MASK).toByte()
                pixels[i * RgbImage.CHANNELS + 2] = (argb[i] and BYTE_MASK).toByte()
            }
            return RgbImage(bitmap.width, bitmap.height, pixels)
        } finally {
            bitmap.recycle()
        }
    }
}

/** Largest power of two that keeps the longer side at or above [maxSide]. */
internal fun sampleSize(
    longSide: Int,
    maxSide: Int,
): Int {
    require(maxSide > 0) { "maxSide must be positive" }
    var size = 1
    while (longSide / (size * 2) >= maxSide) size *= 2
    return size
}
