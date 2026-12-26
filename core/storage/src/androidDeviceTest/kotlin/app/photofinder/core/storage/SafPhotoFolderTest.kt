package app.photofinder.core.storage

import android.net.Uri
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Runs against a real folder on a removable volume, picked through the system picker (see [SafTestVolume]). */
@RunWith(AndroidJUnit4::class)
// One class on purpose: every test class picks its own folder through the system picker, which is slow.
@Suppress("TooManyFunctions")
class SafPhotoFolderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var storage: SafPhotoFolder

    @Before
    fun setUp() {
        assumeTrue("No removable storage mounted", volume != null)
        volume!!.mount()
        volume!!.clearFolder(FOLDER)
        storage = SafPhotoFolder(context, tree)
    }

    @After
    fun tearDown() {
        volume?.mount()
    }

    @Test
    fun grantSurvivesAsPersisted() {
        assertTrue(tree in FolderGrants(context).persisted())
    }

    @Test
    fun listsOnlyPhotosInTheFolder() =
        runTest {
            volume!!.writeFile(tree, "b.jpg", "image/jpeg", ByteArray(10))
            volume!!.writeFile(tree, "a.heic", "image/heic", ByteArray(20))
            volume!!.writeFile(tree, "notes.txt", "text/plain", ByteArray(5))

            val photos = storage.listPhotos()

            assertEquals(listOf("a.heic", "b.jpg"), photos.map { it.id.value })
            assertEquals(listOf(20L, 10L), photos.map { it.sizeBytes })
            assertTrue(photos.all { it.lastModifiedMillis > 0 })
        }

    @Test
    fun skipsServiceFiles() =
        runTest {
            volume!!.writeFile(tree, "IMG_0001.JPG", "image/jpeg", ByteArray(10))
            volume!!.writeFile(tree, "._IMG_0001.JPG", "image/jpeg", ByteArray(4))
            volume!!.writeFile(tree, ".trashed-1700000000-IMG_0002.jpg", "image/jpeg", ByteArray(4))

            assertEquals(listOf("IMG_0001.JPG"), storage.listPhotos().map { it.id.value })
            assertFailsWith<PhotoNotFoundException> { storage.readPhoto(PhotoId("._IMG_0001.JPG")) }
        }

    @Test
    fun dataDirIsNamedByPathHash() {
        assertEquals(folderDataDirName(FOLDER), storage.dataDir.name)
        assertEquals("folders", storage.dataDir.parentFile?.name)
    }

    @Test
    fun readsPhotoBytes() =
        runTest {
            val bytes = ByteArray(1000) { it.toByte() }
            volume!!.writeFile(tree, "a.jpg", "image/jpeg", bytes)

            assertContentEquals(bytes, storage.readPhoto(PhotoId("a.jpg")))
            assertFailsWith<PhotoNotFoundException> { storage.readPhoto(PhotoId("missing.jpg")) }
        }

    @Test
    fun readsListedPhotosWithoutListingAgain() =
        runTest {
            val names = (1..5).map { "IMG_000$it.jpg" }
            names.forEach { volume!!.writeFile(tree, it, "image/jpeg", it.encodeToByteArray()) }
            storage.listPhotos()
            val listings = storage.childQueries.get()

            for (name in names) assertContentEquals(name.encodeToByteArray(), storage.readPhoto(PhotoId(name)))

            assertEquals(listings, storage.childQueries.get(), "reading listed photos must not list the folder")
        }

    @Test
    fun fallsBackToListingForChangedFolder() =
        runTest {
            volume!!.writeFile(tree, "a.jpg", "image/jpeg", ByteArray(10))
            storage.listPhotos()
            volume!!.deleteFile(FOLDER, "a.jpg")
            volume!!.writeFile(tree, "b.jpg", "image/jpeg", ByteArray(20))

            assertFailsWith<PhotoNotFoundException> { storage.readPhoto(PhotoId("a.jpg")) }
            assertEquals(20, storage.readPhoto(PhotoId("b.jpg")).size, "a photo added after the listing is read")
        }

    @Test
    fun reportsEjectedStorageForListedPhoto() =
        runTest {
            volume!!.writeFile(tree, "a.jpg", "image/jpeg", ByteArray(10))
            storage.listPhotos()

            volume!!.unmount()

            assertFailsWith<StorageUnavailableException> { storage.readPhoto(PhotoId("a.jpg")) }
        }

    @Test
    fun dataDirIsOnTheSameCardAndDeletedWithoutTouchingPhotos() =
        runTest {
            volume!!.writeFile(tree, "a.jpg", "image/jpeg", ByteArray(10))

            val dir = storage.ensureDataDir()
            File(dir, "faces.db").writeBytes(byteArrayOf(1, 2, 3))

            assertTrue(dir.path.startsWith("/storage/${volume!!.uuid}/"), "Data dir $dir is not on the card")
            assertTrue(Environment.isExternalStorageRemovable(dir))
            assertEquals(dir, SafPhotoFolder(context, tree).dataDir, "Data dir must not change between openings")

            storage.deleteDataDir()

            assertFalse(dir.exists())
            assertEquals(listOf("a.jpg"), volume!!.list(FOLDER))
        }

    @Test
    fun rejectsFolderOnDeviceStorage() {
        val deviceFolder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM")

        assertFailsWith<UnsupportedFolderException> { SafPhotoFolder(context, deviceFolder) }
    }

    @Test
    fun reportsEjectedStorage() =
        runTest {
            assertTrue(storage.isAvailable())

            volume!!.unmount()

            assertFalse(storage.isAvailable())
            assertFailsWith<StorageUnavailableException> { storage.listPhotos() }
            assertFailsWith<StorageUnavailableException> { storage.readPhoto(PhotoId("a.jpg")) }
            assertFailsWith<StorageUnavailableException> { storage.dataDir }
        }

    // Real broadcasts arrive in real time: runBlocking, not runTest with its virtual clock.
    @Test
    fun availabilityFollowsEjectAndInsert() =
        runBlocking {
            val values = Channel<Boolean>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) { storage.availability.collect { values.send(it) } }
            try {
                assertTrue(withTimeout(TIMEOUT_MS) { values.receive() })

                volume!!.unmount()
                assertFalse(withTimeout(TIMEOUT_MS) { values.receive() })

                volume!!.mount()
                assertTrue(withTimeout(TIMEOUT_MS) { values.receive() })
            } finally {
                collector.cancel()
            }
        }

    /**
     * A file still open at the unmount gets the process killed, so this test crashes if the eject does not close it.
     * Reads run back to back, so one is in progress whenever the eject comes.
     */
    @Test
    fun ejectStopsReadsInProgress() =
        runBlocking {
            volume!!.writeFile(tree, "big.jpg", "image/jpeg", ByteArray(BIG_FILE_BYTES))
            storage.listPhotos()
            val values = Channel<Boolean>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) { storage.availability.collect { values.send(it) } }
            try {
                assertTrue(withTimeout(TIMEOUT_MS) { values.receive() })
                val reads = AtomicInteger()
                val failure =
                    async(Dispatchers.Default) {
                        runCatching {
                            while (true) {
                                storage.readPhoto(PhotoId("big.jpg"))
                                reads.incrementAndGet()
                            }
                        }.exceptionOrNull()
                    }
                withTimeout(TIMEOUT_MS) { while (reads.get() == 0) delay(POLL_MS) }

                volume!!.unmount()

                assertFalse(withTimeout(TIMEOUT_MS) { values.receive() })
                assertIs<StorageUnavailableException>(withTimeout(TIMEOUT_MS) { failure.await() })

                volume!!.mount()
                assertTrue(withTimeout(TIMEOUT_MS) { values.receive() })
                assertEquals(BIG_FILE_BYTES, storage.readPhoto(PhotoId("big.jpg")).size)
            } finally {
                collector.cancel()
            }
        }

    companion object {
        private const val FOLDER = "photofinder-saf-test"
        private const val TIMEOUT_MS = 20_000L
        private const val POLL_MS = 10L
        private const val BIG_FILE_BYTES = 30_000_000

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
