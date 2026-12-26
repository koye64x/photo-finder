package app.photofinder.core.storage

import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

/** Stable photo identifier: the file name inside the photo folder on the external storage. */
@JvmInline
value class PhotoId(
    val value: String,
)

/**
 * A photo file in the photo folder. All three together are a version of the file: if any differs from the index, the
 * file is indexed again, and its old faces are not searched.
 */
data class PhotoRef(
    val id: PhotoId,
    val lastModifiedMillis: Long,
    val sizeBytes: Long,
)

/**
 * Photo folder on external storage (microSD/USB) chosen by the user via SAF (Android) or
 * UIDocumentPicker (iOS). All app data lives here; nothing is written to internal storage.
 */
interface PhotoFolder {
    /** False when the storage was removed or access to the folder was revoked. */
    suspend fun isAvailable(): Boolean

    /**
     * Current availability, then every change (storage ejected, inserted again). On `false` the app must stop working
     * with the folder at once: close the index and every open photo, stop indexing and the session. Android kills a
     * process that still holds files on a volume being unmounted; `false` arrives on eject, before the unmount.
     * A busy collector never misses a `false`, even if the storage is back by then: files opened before are invalid.
     */
    val availability: Flow<Boolean>

    /** Photos directly in the photo folder (JPEG, HEIC). Throws [StorageUnavailableException] if it is gone. */
    suspend fun listPhotos(): List<PhotoRef>

    /** Throws [StorageUnavailableException] if the storage is gone, [PhotoNotFoundException] if the file is. */
    suspend fun readPhoto(id: PhotoId): ByteArray
}

/** The photo folder cannot be reached: the storage was ejected or access was revoked. */
class StorageUnavailableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The photo is no longer in the photo folder (deleted or renamed since it was listed). */
class PhotoNotFoundException(
    val id: PhotoId,
) : Exception("Photo not found: ${id.value}")

/**
 * The picked folder cannot be used: it is not on a memory card (device storage, a USB drive, another provider).
 * Waiting does not help: another folder has to be picked.
 */
class UnsupportedFolderException(
    message: String,
) : Exception(message)
