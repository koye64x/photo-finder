package app.photofinder.feature.folder

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.keys.FolderId
import app.photofinder.core.keys.KeyBlobStore
import app.photofinder.core.storage.PhotoFolder

/**
 * Platform side of a picked photo folder: its photos, its key and where the face index is opened. Android:
 * `SafFolderStorage`. Everything except [folderId] lives on the removable storage.
 */
interface FolderStorage {
    /** The photos, and the availability signal that opens and closes the index. */
    val photos: PhotoFolder

    /** Name of the folder key on this device. Known without the storage, so it does not change while it is out. */
    val folderId: FolderId

    /**
     * Wrapped folder key, kept in the folder data dir next to the index, so the two go together. Read and write throw
     * `StorageUnavailableException` while the storage is out; a stored blob is never overwritten.
     */
    val keyBlobs: KeyBlobStore

    /**
     * Opens (and creates if missing) the encrypted face index [fileName] in the folder data dir with the raw folder
     * [key]; the caller wipes [key]. Throws `StorageUnavailableException` if the storage is out,
     * `UnsupportedFolderException` if the folder can have no data dir (a USB drive), `FaceIndexUnreadableException`
     * if the file cannot be read with [key].
     */
    suspend fun openIndexDriver(
        fileName: String,
        key: ByteArray,
    ): SqlDriver
}
