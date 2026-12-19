package app.photofinder.core.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.Executors

/**
 * [FrameSource] on the front camera through CameraX `ImageAnalysis`. The camera is bound to [lifecycleOwner] while
 * frames are collected (it also pauses when the owner stops) and unbound when collection ends. Frames come at about
 * [targetSize] (landscape sensor size; the nearest one the camera offers), converted to upright RGB in common code.
 * The caller requests the CAMERA permission before collecting.
 */
class CameraXFrameSource(
    context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val targetSize: Size = Size(DEFAULT_WIDTH, DEFAULT_HEIGHT),
) : FrameSource {
    private val appContext = context.applicationContext

    override fun frames(): Flow<CameraFrame> =
        callbackFlow {
            if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                throw CameraUnavailableException("Camera permission is not granted")
            }
            val provider = ProcessCameraProvider.awaitInstance(appContext)
            val executor = Executors.newSingleThreadExecutor()
            val analysis = analysisUseCase()
            // The channel keeps only the latest frame (buffer below), so trySend never blocks the camera thread.
            analysis.setAnalyzer(executor) { image -> image.use { trySend(it.toUprightFrame()) } }
            try {
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            } catch (e: IllegalArgumentException) {
                executor.shutdown()
                throw CameraUnavailableException("No front camera", e)
            }
            awaitClose {
                provider.unbind(analysis)
                analysis.clearAnalyzer()
                executor.shutdown()
            }
        }.buffer(Channel.CONFLATED)
            // CameraX binds and unbinds on the main thread; awaitClose runs there too.
            .flowOn(Dispatchers.Main.immediate)

    private fun analysisUseCase(): ImageAnalysis =
        ImageAnalysis
            .Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector
                    .Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(targetSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    ).build(),
            ).build()

    private companion object {
        const val DEFAULT_WIDTH = 640
        const val DEFAULT_HEIGHT = 480
        const val NANOS_PER_MILLI = 1_000_000L
    }

    private fun ImageProxy.toUprightFrame(): CameraFrame {
        val plane = planes[0]
        val buffer = plane.buffer.duplicate().apply { rewind() }
        val rgba = ByteArray(buffer.remaining()).also(buffer::get)
        return uprightRgbFrame(
            rgba = rgba,
            width = width,
            height = height,
            rowStride = plane.rowStride,
            rotationDegrees = imageInfo.rotationDegrees,
            timestampMillis = imageInfo.timestamp / NANOS_PER_MILLI,
        )
    }
}
