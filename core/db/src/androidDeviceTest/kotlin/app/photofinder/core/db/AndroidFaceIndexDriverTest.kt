package app.photofinder.core.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AndroidFaceIndexDriverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // Test-only location with synthetic data; production files live in the photo folder on external storage.
    private val dir = File(context.cacheDir, "face-index-test").apply { mkdirs() }
    private val file = File(dir, "faces.db")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun readsFileWrittenOnJvm() =
        runTest {
            javaClass.classLoader!!.getResourceAsStream(FaceIndexFixture.RESOURCE)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }

            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertContent(it)
            }
        }

    @Test
    fun migratesV2FileWrittenOnJvm() =
        runTest {
            javaClass.classLoader!!.getResourceAsStream(FaceIndexFixture.V2_RESOURCE)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }

            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertV2Migrated(it)
            }
        }

    @Test
    fun migratesV1FileWrittenOnJvmAndKeepsIt() =
        runTest {
            javaClass.classLoader!!.getResourceAsStream(FaceIndexFixture.V1_RESOURCE)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }

            FaceIndexFixture.assertV1KeptButNotSearched { openFaceIndexDriver(context, file, FaceIndexFixture.key) }
        }

    @Test
    fun writesAndReopens() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.write(it)
            }

            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertContent(it)
            }
            val bytes = file.readBytes()
            assertFalse(bytes.startsWith("SQLite format 3".encodeToByteArray()), "Plain SQLite header found")
        }

    @Test
    fun wrongKeyFailsAndKeepsTheFile() =
        runTest {
            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.write(it)
            }
            val sizeBefore = file.length()
            val otherKey = FaceIndexFixture.key.copyOf().also { it[0] = (it[0] + 1).toByte() }

            assertFailsWith<FaceIndexUnreadableException> { openFaceIndexDriver(context, file, otherKey) }

            // Android's default error handler deletes "corrupt" databases; a wrong key must never wipe the index.
            assertTrue(file.exists(), "Index file was deleted")
            assertEquals(sizeBefore, file.length())
            SqlFaceIndex.open(openFaceIndexDriver(context, file, FaceIndexFixture.key), FaceIndexFixture.space).use {
                FaceIndexFixture.assertContent(it)
            }
        }

    private fun ByteArray.startsWith(prefix: ByteArray) =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
