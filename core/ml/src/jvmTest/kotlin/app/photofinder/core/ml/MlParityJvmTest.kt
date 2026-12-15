package app.photofinder.core.ml

import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** JVM side of [MlParityFixture]: the reference must match what the JVM computes today. */
class MlParityJvmTest {
    private fun model(name: String): String {
        val file = File(System.getProperty("user.dir")).resolve("../../models/$name").canonicalFile
        assumeTrue("$name is missing or an LFS pointer; run git lfs pull", file.length() > LFS_POINTER_MAX_SIZE)
        return file.path
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "missing resource $name" }.use {
            it.readBytes()
        }

    private suspend fun compute(sceneJpeg: ByteArray) =
        OrtInferenceSession.fromFile(model(MlParityFixture.YUNET_MODEL)).use { yunet ->
            OrtInferenceSession.fromFile(model(MlParityFixture.SFACE_MODEL)).use { sface ->
                MlParityFixture.compute(yunet, sface, ImageIoPhotoDecoder(), sceneJpeg)
            }
        }

    @Test
    fun jvmMatchesReference() =
        runTest {
            val expected = MlParityFixture.parse(resource(MlParityFixture.OUTPUTS_RESOURCE).decodeToString())
            MlParityFixture.assertMatches(expected, compute(resource(MlParityFixture.SCENE_RESOURCE)))
        }

    /** Writes the scene JPEG and reference outputs into `PHOTOFINDER_WRITE_ML_FIXTURE` (the fixtures folder). */
    @Test
    fun writeFixture() =
        runTest {
            val target = System.getenv("PHOTOFINDER_WRITE_ML_FIXTURE") ?: return@runTest
            val scene = MlParityFixture.scene()
            val image = BufferedImage(scene.width, scene.height, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until scene.height) {
                for (x in 0 until scene.width) {
                    val i = (y * scene.width + x) * RgbImage.CHANNELS
                    val rgb =
                        (0 until RgbImage.CHANNELS).fold(0) { acc, ch ->
                            acc shl 8 or
                                (scene.pixels[i + ch].toInt() and 0xFF)
                        }
                    image.setRGB(x, y, rgb)
                }
            }
            val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
            File(target, MlParityFixture.SCENE_RESOURCE).writeBytes(jpeg)
            File(target, MlParityFixture.OUTPUTS_RESOURCE).writeText(MlParityFixture.format(compute(jpeg)))
        }

    private companion object {
        const val LFS_POINTER_MAX_SIZE = 1024L
    }
}
