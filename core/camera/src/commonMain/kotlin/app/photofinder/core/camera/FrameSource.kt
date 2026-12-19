package app.photofinder.core.camera

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow

/**
 * An upright front camera frame in packed RGB (3 bytes per pixel, row-major), not mirrored. Frames are processed in
 * memory only and never stored or logged.
 */
class CameraFrame(
    val width: Int,
    val height: Int,
    val timestampMillis: Long,
    val pixels: ByteArray,
) {
    override fun toString(): String = "CameraFrame(${width}x$height, t=$timestampMillis)"
}

/** Front camera stream: CameraX (Android), AVFoundation (iOS), or a fake source in tests. */
interface FrameSource {
    /**
     * Frames while collected; the camera is on only during collection. A slow collector gets the latest frame, older
     * ones are dropped. Fails with [CameraUnavailableException] if there is no front camera or no permission to use it.
     */
    fun frames(): Flow<CameraFrame>
}

/** The front camera cannot be used: the device has none, the permission is not granted, or the camera failed. */
class CameraUnavailableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Fake source replaying prepared frames, for session tests and the desktop target. */
class ListFrameSource(
    private val frames: List<CameraFrame>,
) : FrameSource {
    override fun frames(): Flow<CameraFrame> = frames.asFlow()
}
