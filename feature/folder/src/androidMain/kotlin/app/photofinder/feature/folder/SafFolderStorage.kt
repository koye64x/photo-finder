package app.photofinder.feature.folder

import android.content.Context
import android.net.Uri
import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.db.openFaceIndexDriver
import app.photofinder.core.keys.FolderId
import app.photofinder.core.keys.KeyBlobStore
import app.photofinder.core.storage.FolderGrants
import app.photofinder.core.storage.SafPhotoFolder
import app.photofinder.core.storage.StorageUnavailableException
import app.photofinder.core.storage.UnsupportedFolderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

/**
 * [FolderStorage] over a folder on a memory card picked with `ACTION_OPEN_DOCUMENT_TREE`. The face index and the
 * wrapped folder key live in [SafPhotoFolder.dataDir] on the same card. Throws [UnsupportedFolderException] if the
 * folder is not on removable storage.
 */
class SafFolderStorage(
    context: Context,
    treeUri: Uri,
) : FolderStorage {
    private val appContext = context.applicationContext

    override val photos: SafPhotoFolder = SafPhotoFolder(appContext, treeUri)

    override val folderId: FolderId = FolderId(photos.keyName)

    override val keyBlobs: KeyBlobStore = DataDirKeyBlobStore(photos)

    override suspend fun openIndexDriver(
        fileName: String,
        key: ByteArray,
    ): SqlDriver =
        withContext(Dispatchers.IO) {
            openFaceIndexDriver(appContext, File(photos.ensureDataDir(), fileName), key)
        }

    override fun toString(): String = "SafFolderStorage(${photos.treeUri})"
}

/**
 * Photo folders the app can reopen. One folder at a time: picking a new one gives the others' grants back (the system
 * limits persisted grants). Their data stays on the cards: picking a folder again finds its index and key.
 */
class SafFolders(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val grants = FolderGrants(appContext)

    /** The folder picked last, if access to it survived; null if there is none. Does not touch the card. */
    fun last(): SafFolderStorage? =
        grants.persisted().firstNotNullOfOrNull { uri ->
            try {
                SafFolderStorage(appContext, uri)
            } catch (_: UnsupportedFolderException) {
                null
            }
        }

    /**
     * Takes the tree URI returned by `ACTION_OPEN_DOCUMENT_TREE`: checks it, keeps access to it across restarts and
     * gives back the others. Throws [UnsupportedFolderException] if it is not on a memory card; nothing is kept then.
     */
    fun picked(treeUri: Uri): SafFolderStorage {
        val storage = SafFolderStorage(appContext, treeUri)
        grants.persist(treeUri)
        grants.persisted().filter { it != treeUri }.forEach(grants::release)
        return storage
    }
}

/**
 * Wrapped folder keys in the folder data dir on the card. A blob is written once and never replaced: overwriting it
 * would make the index unreadable for good.
 */
private class DataDirKeyBlobStore(
    private val folder: SafPhotoFolder,
) : KeyBlobStore {
    override suspend fun read(folderId: FolderId): ByteArray? =
        withContext(Dispatchers.IO) {
            val file = File(folder.dataDir, fileName(folderId))
            storageIo { if (file.isFile) file.readBytes() else null }
        }

    override suspend fun write(
        folderId: FolderId,
        blob: ByteArray,
    ) {
        withContext(Dispatchers.IO) {
            val dir = folder.ensureDataDir()
            val target = File(dir, fileName(folderId))
            val temp = File(dir, "${target.name}.tmp")
            storageIo {
                FileOutputStream(temp).use { out ->
                    out.write(blob)
                    out.fd.sync()
                }
                try {
                    // No options: fails instead of replacing a key written in the meantime (ATOMIC_MOVE would replace
                    // it on Linux).
                    Files.move(temp.toPath(), target.toPath())
                } catch (e: FileAlreadyExistsException) {
                    throw IllegalStateException("Folder ${folderId.value} already has a key", e)
                } finally {
                    temp.delete()
                }
            }
        }
    }

    override suspend fun delete(folderId: FolderId) {
        withContext(Dispatchers.IO) {
            val file = File(folder.dataDir, fileName(folderId))
            storageIo { if (file.exists()) Files.delete(file.toPath()) }
        }
    }

    private fun fileName(folderId: FolderId) = "key-${folderId.value}.bin"

    private inline fun <T> storageIo(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw StorageUnavailableException("Folder key file cannot be accessed", e)
        }
}
