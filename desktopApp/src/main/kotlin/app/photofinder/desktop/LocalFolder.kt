package app.photofinder.desktop

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.db.openInMemoryFaceIndexDriver
import app.photofinder.core.keys.FolderId
import app.photofinder.core.keys.InMemoryKeyBlobStore
import app.photofinder.core.keys.KeyBlobStore
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoNotFoundException
import app.photofinder.core.storage.PhotoRef
import app.photofinder.core.storage.StorageUnavailableException
import app.photofinder.core.storage.folderKeyName
import app.photofinder.core.storage.isServiceFileName
import app.photofinder.feature.folder.FolderStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val POLL_MILLIS = 500L

/** JPEG photos in a local directory. Rename the directory to see what an ejected card does. */
class LocalPhotoFolder(
    private val dir: File,
) : PhotoFolder {
    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) { dir.isDirectory }

    override val availability: Flow<Boolean> =
        flow {
            while (true) {
                emit(isAvailable())
                delay(POLL_MILLIS)
            }
        }.distinctUntilChanged()

    override suspend fun listPhotos(): List<PhotoRef> =
        withContext(Dispatchers.IO) {
            val files = dir.listFiles() ?: throw StorageUnavailableException("$dir is not available")
            files
                .filter { it.isFile && it.extension.lowercase() in JPEG && !isServiceFileName(it.name) }
                .map { PhotoRef(PhotoId(it.name), it.lastModified(), it.length()) }
                .sortedBy { it.id.value }
        }

    override suspend fun readPhoto(id: PhotoId): ByteArray =
        withContext(Dispatchers.IO) {
            try {
                File(dir, id.value).readBytes()
            } catch (e: IOException) {
                if (!dir.isDirectory) throw StorageUnavailableException("$dir is not available", e)
                throw PhotoNotFoundException(id)
            }
        }

    private companion object {
        val JPEG = setOf("jpg", "jpeg")
    }
}

/** [FolderStorage] for the desktop shell. The index and the key stay in memory: face data never reaches the disk. */
class LocalFolderStorage(
    dir: File,
) : FolderStorage {
    override val photos: PhotoFolder = LocalPhotoFolder(dir)

    override val folderId: FolderId = FolderId(folderKeyName("local", dir.absolutePath))

    override val keyBlobs: KeyBlobStore = InMemoryKeyBlobStore()

    override suspend fun openIndexDriver(
        fileName: String,
        key: ByteArray,
    ): SqlDriver = withContext(Dispatchers.IO) { openInMemoryFaceIndexDriver() }
}
