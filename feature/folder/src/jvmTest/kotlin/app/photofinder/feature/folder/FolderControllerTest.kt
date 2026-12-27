package app.photofinder.feature.folder

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.db.IndexedPhoto
import app.photofinder.core.db.SqlFaceIndex
import app.photofinder.core.db.faceIndexFileName
import app.photofinder.core.db.openFaceIndexDriver
import app.photofinder.core.keys.FolderId
import app.photofinder.core.keys.InMemoryKeyBlobStore
import app.photofinder.core.keys.JavaSecureRandomBytes
import app.photofinder.core.keys.KeyWrapper
import app.photofinder.core.keys.SoftwareKeyWrapper
import app.photofinder.core.keys.WrappedFolderKeyStore
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import app.photofinder.core.storage.UnsupportedFolderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FolderControllerTest {
    private val dir: Path = Files.createTempDirectory("folder-controller-test")
    private val wrapper = SoftwareKeyWrapper()

    @AfterTest
    fun deleteDir() {
        @OptIn(kotlin.io.path.ExperimentalPathApi::class)
        dir.deleteRecursively()
    }

    @Test
    fun opensIndexAndFindsItAgainAfterReopen() =
        runTest {
            val storage = FakeStorage(dir)
            val controller = controller()

            controller.open(storage)
            controller.awaitOpen().index.put(PHOTO, emptyList())
            controller.close()

            assertEquals(FolderState.Closed, controller.state.value)
            assertTrue(storage.drivers.single().closed)

            controller.open(storage)
            assertEquals(
                mapOf(PHOTO.id to IndexedPhoto(PHOTO, content = null)),
                controller.awaitOpen().index.indexedPhotos(),
            )
            controller.close()
        }

    @Test
    fun indexIsReadableAfterSimultaneousFirstOpenings() =
        runTest {
            val storage = FakeStorage(dir)
            val keys =
                List(4) {
                    async(Dispatchers.Default) {
                        WrappedFolderKeyStore(wrapper, storage.blobs, JavaSecureRandomBytes())
                            .getOrCreate(storage.folderId)
                            .copyBytes()
                    }
                }.awaitAll()
            // Whichever opening wrote the index, the others and a restarted app have to read it.
            val fileName = faceIndexFileName(SPACE)
            SqlFaceIndex.open(storage.openIndexDriver(fileName, keys.first()), SPACE).use { it.put(PHOTO, emptyList()) }
            keys.forEach { key ->
                SqlFaceIndex.open(storage.openIndexDriver(fileName, key), SPACE).use {
                    assertEquals(setOf(PHOTO.id), it.indexedPhotos().keys)
                }
            }

            val restarted = controller()
            restarted.open(storage)
            assertEquals(
                setOf(PHOTO.id),
                restarted
                    .awaitOpen()
                    .index
                    .indexedPhotos()
                    .keys,
            )
            restarted.close()
        }

    @Test
    fun ejectClosesIndexAndInsertReopensIt() =
        runTest {
            val storage = FakeStorage(dir)
            val controller = controller()
            controller.open(storage)
            controller.awaitOpen().index.put(PHOTO, emptyList())

            storage.available.value = false

            assertEquals(FolderState.Unavailable(storage), controller.state.first { it is FolderState.Unavailable })
            assertTrue(storage.drivers.single().closed)

            storage.available.value = true

            assertEquals(
                1,
                controller
                    .awaitOpen()
                    .index
                    .indexedPhotos()
                    .size,
            )
            assertEquals(2, storage.drivers.size)
            controller.close()
        }

    @Test
    fun waitsForTheCardWithoutCreatingAKey() =
        runTest {
            val storage = FakeStorage(dir, available = false)
            val controller = controller()

            controller.open(storage)

            assertIs<FolderState.Unavailable>(controller.state.first { it !is FolderState.Opening })
            assertEquals(null, storage.blobs.read(storage.folderId))
            controller.close()
        }

    @Test
    fun cardEjectedWhileOpeningLeavesNoOpenIndex() =
        runTest {
            // The availability says the card is in, but it is gone before the index file opens.
            val storage = FakeStorage(dir, failDriver = StorageUnavailableException("Ejected"))
            val controller = controller()

            controller.open(storage)

            assertIs<FolderState.Unavailable>(controller.state.first { it !is FolderState.Opening })
            assertTrue(storage.drivers.isEmpty())
            controller.close()
        }

    @Test
    fun openingAnotherFolderClosesThePreviousIndex() =
        runTest {
            val first = FakeStorage(dir.resolve("first").also(Files::createDirectories), id = "first")
            val second = FakeStorage(dir.resolve("second").also(Files::createDirectories), id = "second")
            val controller = controller()
            controller.open(first)
            controller.awaitOpen()

            controller.open(second)

            assertEquals(second, controller.awaitOpen().storage)
            assertTrue(first.drivers.single().closed)
            controller.close()
        }

    @Test
    fun lostKeyKeepsTheIndexFile() =
        runTest {
            val storage = FakeStorage(dir)
            controller().run {
                open(storage)
                awaitOpen().index.put(PHOTO, emptyList())
                close()
            }
            val indexFile = dir.resolve(faceIndexFileName(SPACE))
            val before = indexFile.readBytes()

            // Reinstalled app: the card still has the wrapped key, the device no longer has its master key.
            val controller = controller(SoftwareKeyWrapper())
            controller.open(storage)

            assertEquals(
                FolderState.Failed(storage, FolderFailure.KEY_LOST),
                controller.state.first { it !is FolderState.Opening },
            )
            assertContentEquals(before, indexFile.readBytes())
            controller.close()
        }

    @Test
    fun indexOfAnotherKeyIsNotTouched() =
        runTest {
            val storage = FakeStorage(dir)
            controller().run {
                open(storage)
                awaitOpen()
                close()
            }
            val indexFile = dir.resolve(faceIndexFileName(SPACE))
            val before = indexFile.readBytes()
            // The key file is gone: a new key is made, and it cannot read the existing index.
            storage.blobs.delete(storage.folderId)

            val controller = controller()
            controller.open(storage)

            assertEquals(
                FolderState.Failed(storage, FolderFailure.INDEX_UNREADABLE),
                controller.state.first { it !is FolderState.Opening },
            )
            assertTrue(indexFile.exists())
            assertContentEquals(before, indexFile.readBytes())
            controller.close()
        }

    @Test
    fun folderOnUnsupportedStorageFails() =
        runTest {
            val storage = FakeStorage(dir, failDriver = UnsupportedFolderException("USB drive"))
            val controller = controller()

            controller.open(storage)

            assertEquals(
                FolderState.Failed(storage, FolderFailure.UNSUPPORTED_STORAGE),
                controller.state.first { it !is FolderState.Opening },
            )
            controller.close()
        }

    private fun TestScope.controller(keyWrapper: KeyWrapper = wrapper) =
        FolderController(SPACE, keyWrapper, JavaSecureRandomBytes(), backgroundScope)

    private suspend fun FolderController.awaitOpen(): FolderState.Open =
        state.first { it is FolderState.Open || it is FolderState.Failed }.let { assertIs<FolderState.Open>(it) }

    private class FakeStorage(
        private val dir: Path,
        id: String = "folder",
        available: Boolean = true,
        private val failDriver: Exception? = null,
    ) : FolderStorage {
        val available = MutableStateFlow(available)
        val blobs = InMemoryKeyBlobStore()
        val drivers = mutableListOf<TrackingDriver>()

        override val photos: PhotoFolder =
            object : PhotoFolder {
                override suspend fun isAvailable() = this@FakeStorage.available.value

                override val availability = this@FakeStorage.available

                override suspend fun listPhotos() = emptyList<PhotoRef>()

                override suspend fun readPhoto(id: PhotoId): ByteArray = error("No photos")
            }

        override val folderId = FolderId(id)

        override val keyBlobs = blobs

        override suspend fun openIndexDriver(
            fileName: String,
            key: ByteArray,
        ): SqlDriver {
            failDriver?.let { throw it }
            if (!available.value) throw StorageUnavailableException("Card is out")
            return TrackingDriver(openFaceIndexDriver(dir.resolve(fileName), key)).also { drivers += it }
        }
    }

    private class TrackingDriver(
        private val delegate: SqlDriver,
    ) : SqlDriver by delegate {
        var closed = false

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    private companion object {
        val SPACE = EmbeddingSpace("sface-2021dec", 1, 128)
        val PHOTO = PhotoRef(PhotoId("IMG_0001.JPG"), lastModifiedMillis = 1_000L, sizeBytes = 10L)
    }
}
