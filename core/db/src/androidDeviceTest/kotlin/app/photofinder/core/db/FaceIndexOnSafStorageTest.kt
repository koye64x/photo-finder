package app.photofinder.core.db

import android.net.Uri
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.photofinder.core.storage.SafPhotoFolder
import app.photofinder.core.storage.SafTestVolume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The encrypted index of a photo folder that was picked through SAF on a removable volume (see [SafTestVolume]):
 * it lives in the folder data dir on the same card.
 */
@RunWith(AndroidJUnit4::class)
class FaceIndexOnSafStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var storage: SafPhotoFolder

    @Before
    fun setUp() {
        assumeTrue("No removable storage mounted", volume != null)
        volume!!.mount()
        volume!!.clearFolder(FOLDER)
        storage = SafPhotoFolder(context, tree)
        runBlocking { storage.deleteDataDir() }
    }

    @Test
    fun indexLivesOnlyInTheDataDirOnTheCard() =
        runTest {
            val internalBefore = internalFiles()

            SqlFaceIndex.open(openIndex(), FaceIndexFixture.space).use { FaceIndexFixture.write(it) }
            SqlFaceIndex.open(openIndex(), FaceIndexFixture.space).use { FaceIndexFixture.assertContent(it) }

            // Index and journal sit in the data dir on the card; nothing in internal storage or the photo folder.
            val dir = storage.dataDir
            assertTrue(Environment.isExternalStorageRemovable(dir))
            assertTrue(
                dir.list()!!.all { it == INDEX_FILE || it == "$INDEX_FILE-journal" },
                dir.list()!!.joinToString(),
            )
            assertEquals(internalBefore, internalFiles())
            assertEquals(emptyList(), volume!!.list(FOLDER))
        }

    @Test
    fun wrongKeyKeepsTheIndex() =
        runTest {
            SqlFaceIndex.open(openIndex(), FaceIndexFixture.space).use { FaceIndexFixture.write(it) }
            val otherKey = FaceIndexFixture.key.copyOf().also { it[0] = (it[0] + 1).toByte() }

            assertFailsWith<FaceIndexUnreadableException> {
                openFaceIndexDriver(context, indexFile(), otherKey)
            }

            SqlFaceIndex.open(openIndex(), FaceIndexFixture.space).use { FaceIndexFixture.assertContent(it) }
        }

    /**
     * Android kills a process that still holds files on a volume being unmounted. Closing the index as soon as
     * [SafPhotoFolder.availability] reports the eject keeps the app alive, and committed data survives.
     * Real broadcasts arrive in real time: runBlocking, not runTest.
     */
    @Test
    fun closingOnEjectKeepsProcessAliveAndData() =
        runBlocking {
            val index = SqlFaceIndex.open(openIndex(), FaceIndexFixture.space)
            FaceIndexFixture.write(index)
            val watching = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val watcher =
                launch(Dispatchers.Default) {
                    storage.availability.collect { available ->
                        if (available) {
                            watching.complete(Unit)
                        } else if (!closed.isCompleted) {
                            index.close()
                            closed.complete(Unit)
                        }
                    }
                }
            withTimeout(TIMEOUT_MS) { watching.await() }

            volume!!.unmount()
            withTimeout(TIMEOUT_MS) { closed.await() }
            watcher.cancel()
            volume!!.mount()

            SqlFaceIndex.open(openIndex(), FaceIndexFixture.space).use { FaceIndexFixture.assertContent(it) }
        }

    private suspend fun indexFile() = File(storage.ensureDataDir(), INDEX_FILE)

    private suspend fun openIndex() = openFaceIndexDriver(context, indexFile(), FaceIndexFixture.key)

    private fun internalFiles(): Set<String> =
        context.dataDir
            .walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(context.dataDir).path }
            .toSet()

    companion object {
        private const val FOLDER = "photofinder-index-test"
        private const val INDEX_FILE = "faces.db"
        private const val TIMEOUT_MS = 20_000L

        private var volume: SafTestVolume? = null
        private lateinit var tree: Uri

        @BeforeClass
        @JvmStatic
        fun pickFolder() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val found = SafTestVolume.find(context) ?: return
            tree = found.pickNewFolder(FOLDER)
            volume = found // Set last: cleanup runs only for a folder that was actually picked.
        }

        @AfterClass
        @JvmStatic
        fun deleteFolder() {
            volume?.run {
                mount()
                deleteFolder(FOLDER, tree)
            }
        }
    }
}
