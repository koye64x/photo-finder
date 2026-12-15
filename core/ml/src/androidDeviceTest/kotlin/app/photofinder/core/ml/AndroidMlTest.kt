package app.photofinder.core.ml

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** ONNX Runtime and photo decoding on a device: outputs must match the JVM reference (see [MlParityFixture]). */
@RunWith(AndroidJUnit4::class)
class AndroidMlTest {
    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader!!.getResourceAsStream(name)) { "missing resource $name" }.use {
            it.readBytes()
        }

    private fun model(name: String): ByteArray =
        resource(name).also {
            assumeTrue("$name is an LFS pointer; run git lfs pull", it.size > LFS_POINTER_MAX_SIZE)
        }

    private fun jpeg(
        width: Int,
        height: Int,
        color: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }

    @Test
    fun deviceMatchesJvmReference() =
        runTest {
            val expected = MlParityFixture.parse(resource(MlParityFixture.OUTPUTS_RESOURCE).decodeToString())
            val actual =
                OrtInferenceSession.fromBytes(model(MlParityFixture.YUNET_MODEL)).use { yunet ->
                    OrtInferenceSession.fromBytes(model(MlParityFixture.SFACE_MODEL)).use { sface ->
                        MlParityFixture.compute(
                            yunet,
                            sface,
                            BitmapFactoryPhotoDecoder(),
                            resource(MlParityFixture.SCENE_RESOURCE),
                        )
                    }
                }
            MlParityFixture.assertMatches(expected, actual)
        }

    @Test
    fun decodesRgbWithPowerOfTwoSampling() =
        runTest {
            val image = BitmapFactoryPhotoDecoder().decode(jpeg(3000, 1500, Color.rgb(200, 100, 50)), maxSide = 1024)
            assertEquals(1500, image.width)
            assertEquals(750, image.height)
            val p = (750 / 2 * 1500 + 750) * RgbImage.CHANNELS
            val rgb = (0 until 3).map { image.pixels[p + it].toInt() and 0xFF }
            assertTrue(rgb[0] in 195..205 && rgb[1] in 95..105 && rgb[2] in 45..55, "pixel $rgb")
        }

    @Test
    fun keepsPixelsAsStoredDespiteExifOrientation() =
        runTest {
            val plain = jpeg(60, 40, Color.GRAY)
            val rotated = withExifOrientation(plain, orientation = 6)
            assertEquals(6, ExifOrientation.read(rotated))
            val image = BitmapFactoryPhotoDecoder().decode(rotated, maxSide = 1024)
            assertEquals(60, image.width)
            assertEquals(40, image.height)
        }

    @Test
    fun rejectsUnknownFormat() =
        runTest {
            assertFailsWith<IOException> { BitmapFactoryPhotoDecoder().decode(byteArrayOf(1, 2, 3, 4), 1024) }
        }

    @Test
    fun sampleSizeKeepsLongSideAtLeastMaxSide() {
        assertEquals(1, sampleSize(1000, 1024))
        assertEquals(1, sampleSize(2047, 1024))
        assertEquals(2, sampleSize(2048, 1024))
        assertEquals(4, sampleSize(7000, 1024))
    }

    /** Inserts an APP1 segment with a one-entry IFD0 (big-endian) right after the JPEG's SOI marker. */
    private fun withExifOrientation(
        jpeg: ByteArray,
        orientation: Int,
    ): ByteArray {
        val tiff =
            listOf(0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation, 0, 0, 0, 0, 0, 0)
        val exif = "Exif".encodeToByteArray().map { it.toInt() } + listOf(0, 0) + tiff
        val app1 = listOf(0xFF, 0xE1, (exif.size + 2) shr 8, (exif.size + 2) and 0xFF) + exif
        return jpeg.copyOfRange(0, 2) + app1.map { it.toByte() }.toByteArray() + jpeg.copyOfRange(2, jpeg.size)
    }

    private companion object {
        const val LFS_POINTER_MAX_SIZE = 1024
    }
}
