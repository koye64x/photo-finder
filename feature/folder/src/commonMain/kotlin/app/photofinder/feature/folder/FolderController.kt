package app.photofinder.feature.folder

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.db.FaceIndexSpaceMismatchException
import app.photofinder.core.db.FaceIndexUnreadableException
import app.photofinder.core.db.SqlFaceIndex
import app.photofinder.core.db.faceIndexFileName
import app.photofinder.core.keys.FolderKeyLostException
import app.photofinder.core.keys.KeyWrapper
import app.photofinder.core.keys.SecureRandomBytes
import app.photofinder.core.keys.WrappedFolderKeyStore
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.storage.StorageUnavailableException
import app.photofinder.core.storage.UnsupportedFolderException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** State of the photo folder the app works with. */
sealed interface FolderState {
    /** No folder: the organizer has to pick one. */
    data object Closed : FolderState

    /** A folder was picked; its key and index are being opened. */
    data class Opening(
        val storage: FolderStorage,
    ) : FolderState

    /** The folder and its face index are ready. Use [index] only while this state is current. */
    class Open(
        val storage: FolderStorage,
        val index: FaceIndex,
    ) : FolderState

    /** The storage is out (ejected, not inserted yet) or access is lost. The index reopens when it is back. */
    data class Unavailable(
        val storage: FolderStorage,
    ) : FolderState

    /** The folder cannot be used as it is. The index file, if any, is left untouched. */
    data class Failed(
        val storage: FolderStorage,
        val reason: FolderFailure,
    ) : FolderState
}

/** Why a picked folder cannot be opened. */
enum class FolderFailure {
    /** Not on a memory card (device storage, a USB drive): another folder has to be picked. */
    UNSUPPORTED_STORAGE,

    /** The folder key cannot be unwrapped, e.g. after the app was reinstalled: the index cannot be decrypted. */
    KEY_LOST,

    /** The index file cannot be read with the folder key: corrupt, of a newer app version, or of another key. */
    INDEX_UNREADABLE,
}

/**
 * Opens the picked photo folder: unwraps its key (creates one for a new folder), opens its encrypted face index for
 * vectors of [space], and follows the storage. On eject the index is closed at once (Android kills a process that
 * still holds files on a volume being unmounted); on insert it is opened again. The app never deletes face data on
 * its own: a folder that fails to open stays [FolderState.Failed] with its files as they are.
 *
 * The folder is followed in [scope] until [close] or the next [open].
 */
class FolderController(
    private val space: EmbeddingSpace,
    private val keyWrapper: KeyWrapper,
    private val random: SecureRandomBytes,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<FolderState>(FolderState.Closed)
    private val lock = Mutex()
    private var current: Job? = null

    /** Current folder state; [FolderState.Open] carries the index. */
    val state: StateFlow<FolderState> = mutableState.asStateFlow()

    /** Closes the current folder, if any, and opens [storage]. */
    suspend fun open(storage: FolderStorage) {
        lock.withLock {
            current?.cancelAndJoin()
            mutableState.value = FolderState.Opening(storage)
            current = scope.launch { FolderWatch(storage).run() }
        }
    }

    /** Closes the current folder and its index. */
    suspend fun close() {
        lock.withLock {
            current?.cancelAndJoin()
            current = null
            mutableState.value = FolderState.Closed
        }
    }

    /** Follows the availability of one folder; owns its index. */
    private inner class FolderWatch(
        private val storage: FolderStorage,
    ) {
        private var index: SqlFaceIndex? = null

        suspend fun run() {
            try {
                storage.photos.availability.collect { available ->
                    if (available) openIndex() else closeIndex(FolderState.Unavailable(storage))
                }
            } finally {
                closeIndex(null)
            }
        }

        /** Users of the index see the new state first, then the index closes under them. */
        private fun closeIndex(next: FolderState?) {
            if (next != null) mutableState.value = next
            index?.close()
            index = null
        }

        // Not cancellable: an index opened by a cancelled call is still recorded in [index], so the caller's finally
        // closes it instead of leaking an open file on the card.
        private suspend fun openIndex() =
            withContext(NonCancellable) {
                if (index != null) return@withContext
                val next =
                    try {
                        SqlFaceIndex.open(openDriver(), space).let { opened ->
                            index = opened
                            FolderState.Open(storage, opened)
                        }
                    } catch (_: StorageUnavailableException) {
                        FolderState.Unavailable(storage)
                    } catch (_: UnsupportedFolderException) {
                        FolderState.Failed(storage, FolderFailure.UNSUPPORTED_STORAGE)
                    } catch (_: FolderKeyLostException) {
                        FolderState.Failed(storage, FolderFailure.KEY_LOST)
                    } catch (_: FaceIndexUnreadableException) {
                        FolderState.Failed(storage, FolderFailure.INDEX_UNREADABLE)
                    } catch (_: FaceIndexSpaceMismatchException) {
                        // One file per space: another space in this file means it is not what its name says.
                        FolderState.Failed(storage, FolderFailure.INDEX_UNREADABLE)
                    }
                mutableState.value = next
            }

        private suspend fun openDriver() =
            WrappedFolderKeyStore(keyWrapper, storage.keyBlobs, random).let { keys ->
                val key = keys.get(storage.folderId) ?: keys.create(storage.folderId)
                val raw = key.copyBytes()
                try {
                    storage.openIndexDriver(faceIndexFileName(space), raw)
                } finally {
                    raw.fill(0)
                    key.wipe()
                }
            }
    }
}
