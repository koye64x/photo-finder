package app.photofinder.core.camera

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FrameConversionTest {
    // 3 x 2 source, each pixel's red channel is its number, padded rows of 16 bytes, last row unpadded:
    // 1 2 3
    // 4 5 6
    private val stride = 16
    private val rgba =
        ByteArray(stride + 3 * 4).also { buffer ->
            for (y in 0 until 2) {
                for (x in 0 until 3) {
                    val p = y * stride + x * 4
                    buffer[p] = (y * 3 + x + 1).toByte()
                    buffer[p + 1] = 100
                    buffer[p + 2] = (-1).toByte()
                    buffer[p + 3] = 7 // alpha is dropped
                }
            }
        }

    private fun reds(frame: CameraFrame) = (0 until frame.width * frame.height).map { frame.pixels[it * 3].toInt() }

    private fun convert(rotation: Int) = uprightRgbFrame(rgba, 3, 2, stride, rotation, timestampMillis = 42)

    @Test
    fun keepsAnUprightFrameAndDropsAlphaAndPadding() {
        val frame = convert(0)

        assertEquals(3, frame.width)
        assertEquals(2, frame.height)
        assertEquals(42, frame.timestampMillis)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), reds(frame))
        assertContentEquals(byteArrayOf(1, 100, -1), frame.pixels.copyOfRange(0, 3))
    }

    @Test
    fun rotatesClockwise() {
        // 90: 4 1    180: 6 5 4    270: 3 6
        //     5 2         3 2 1         2 5
        //     6 3                       1 4
        assertEquals(listOf(4, 1, 5, 2, 6, 3), reds(convert(90)).also { assertEquals(2, convert(90).width) })
        assertEquals(listOf(6, 5, 4, 3, 2, 1), reds(convert(180)))
        assertEquals(listOf(3, 6, 2, 5, 1, 4), reds(convert(270)))
        assertEquals(reds(convert(270)), reds(convert(-90)))
    }

    @Test
    fun rejectsShortBuffersAndOddRotations() {
        assertFailsWith<IllegalArgumentException> { uprightRgbFrame(rgba.copyOf(20), 3, 2, stride, 0, 0) }
        assertFailsWith<IllegalArgumentException> { uprightRgbFrame(rgba, 3, 2, 8, 0, 0) }
        assertFailsWith<IllegalArgumentException> { convert(45) }
    }
}
