package app.photofinder

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.photofinder.core.ml.RgbImage

private const val BYTE_MASK = 0xFF

internal actual fun RgbImage.toImageBitmap(): ImageBitmap {
    val argb =
        IntArray(width * height) { i ->
            val p = i * RgbImage.CHANNELS
            Color.rgb(
                pixels[p].toInt() and BYTE_MASK,
                pixels[p + 1].toInt() and BYTE_MASK,
                pixels[p + 2].toInt() and BYTE_MASK,
            )
        }
    return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
