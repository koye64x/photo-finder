package app.photofinder.desktop

import app.photofinder.core.camera.CameraFrame
import app.photofinder.core.camera.CameraUnavailableException
import app.photofinder.core.camera.FrameSource
import app.photofinder.core.ml.ExifOrientation
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.ml.applyExifOrientation
import app.photofinder.core.ml.scaledToFit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File

private const val FRAME_SIDE = 640
private const val FRAME_MILLIS = 200L

/** Stands in for the camera on desktop: repeats the JPEGs of [source] (a file or a directory) as frames. */
class ImageFrameSource(
    private val source: File?,
    private val decoder: PhotoDecoder,
) : FrameSource {
    override fun frames(): Flow<CameraFrame> =
        flow {
            val images = images()
            if (images.isEmpty()) throw CameraUnavailableException("No images to use as camera frames")
            while (true) {
                for (image in images) {
                    emit(CameraFrame(image.width, image.height, System.currentTimeMillis(), image.pixels))
                    delay(FRAME_MILLIS)
                }
            }
        }.flowOn(Dispatchers.Default)

    private suspend fun images(): List<RgbImage> =
        source
            ?.walkTopDown()
            .orEmpty()
            .filter { it.isFile && it.extension.lowercase() in setOf("jpg", "jpeg") }
            .toList()
            .map { file ->
                val bytes = file.readBytes()
                decoder
                    .decode(bytes, FRAME_SIDE)
                    .applyExifOrientation(ExifOrientation.read(bytes))
                    .scaledToFit(FRAME_SIDE)
            }
}
