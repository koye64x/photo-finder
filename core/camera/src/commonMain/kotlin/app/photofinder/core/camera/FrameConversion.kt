package app.photofinder.core.camera

private const val RGBA_BYTES = 4
private const val RGB_BYTES = 3
private const val QUARTER_TURN = 90
private const val HALF_TURN = 180
private const val THREE_QUARTER_TURN = 270
private const val FULL_TURN = 360

/**
 * Upright packed RGB frame from an RGBA_8888 camera buffer of [width] x [height] pixels with [rowStride] bytes per
 * row (rows may be padded; the last one may be cut short). [rotationDegrees] is the clockwise rotation that makes the
 * image upright (CameraX `ImageInfo.rotationDegrees`): 0, 90, 180 or 270. The frame is not mirrored: front camera
 * analysis frames show the face as others see it, like event photos do.
 */
fun uprightRgbFrame(
    rgba: ByteArray,
    width: Int,
    height: Int,
    rowStride: Int,
    rotationDegrees: Int,
    timestampMillis: Long,
): CameraFrame {
    require(width > 0 && height > 0) { "Frame size must be positive" }
    require(rowStride >= width * RGBA_BYTES) { "Row stride $rowStride is shorter than a row" }
    require(rgba.size >= rowStride * (height - 1) + width * RGBA_BYTES) { "Buffer is shorter than the frame" }
    val rotation = ((rotationDegrees % FULL_TURN) + FULL_TURN) % FULL_TURN
    require(rotation % QUARTER_TURN == 0) { "Rotation must be a multiple of 90 degrees: $rotationDegrees" }

    val sideways = rotation == QUARTER_TURN || rotation == THREE_QUARTER_TURN
    val outWidth = if (sideways) height else width
    val outHeight = if (sideways) width else height
    val rgb = ByteArray(outWidth * outHeight * RGB_BYTES)
    var out = 0
    for (y in 0 until outHeight) {
        for (x in 0 until outWidth) {
            // Source pixel that lands at (x, y) after rotating the source clockwise.
            val sourceX: Int
            val sourceY: Int
            when (rotation) {
                QUARTER_TURN -> {
                    sourceX = y
                    sourceY = height - 1 - x
                }

                HALF_TURN -> {
                    sourceX = width - 1 - x
                    sourceY = height - 1 - y
                }

                THREE_QUARTER_TURN -> {
                    sourceX = width - 1 - y
                    sourceY = x
                }

                else -> {
                    sourceX = x
                    sourceY = y
                }
            }
            val src = sourceY * rowStride + sourceX * RGBA_BYTES
            rgb[out] = rgba[src]
            rgb[out + 1] = rgba[src + 1]
            rgb[out + 2] = rgba[src + 2]
            out += RGB_BYTES
        }
    }
    return CameraFrame(outWidth, outHeight, timestampMillis, rgb)
}
