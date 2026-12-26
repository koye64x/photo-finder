package app.photofinder

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.photofinder.core.ml.RgbImage
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

private const val RGBA_BYTES = 4
private const val OPAQUE: Byte = -1

internal actual fun RgbImage.toImageBitmap(): ImageBitmap {
    val rgba = ByteArray(width * height * RGBA_BYTES)
    for (i in 0 until width * height) {
        pixels.copyInto(rgba, i * RGBA_BYTES, i * RgbImage.CHANNELS, (i + 1) * RgbImage.CHANNELS)
        rgba[(i + 1) * RGBA_BYTES - 1] = OPAQUE
    }
    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
    return Image.makeRaster(info, rgba, width * RGBA_BYTES).toComposeImageBitmap()
}
