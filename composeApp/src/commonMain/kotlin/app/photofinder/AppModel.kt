package app.photofinder

import app.photofinder.core.camera.FrameSource
import app.photofinder.core.ml.MatchResult
import app.photofinder.core.storage.PhotoId
import app.photofinder.feature.folder.FolderController
import app.photofinder.feature.folder.FolderState
import app.photofinder.feature.folder.FolderStorage
import app.photofinder.feature.indexing.IndexingPipeline
import app.photofinder.feature.indexing.IndexingProgress
import app.photofinder.feature.indexing.IndexingRunner
import app.photofinder.feature.indexing.IndexingStatus
import app.photofinder.feature.indexing.asPhotoFaceExtractor
import app.photofinder.feature.session.FindMyPhotos
import app.photofinder.feature.session.ViewerSession
import app.photofinder.feature.session.ViewerSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Everything the screen shows. [guest] is null on the start screen. */
data class AppState(
    val folder: FolderState = FolderState.Closed,
    /** The folder picked last was refused before opening: it is not on a memory card. */
    val folderRejected: Boolean = false,
    val indexing: IndexingProgress? = null,
    /** Indexing stopped on an error of the index itself, not of one photo. */
    val indexingFailed: Boolean = false,
    val guest: GuestState? = null,
) {
    /** The device must not go to sleep: indexing runs in the foreground, and a guest at the camera touches nothing. */
    val keepScreenOn: Boolean
        get() = guest != null || (indexing?.status == IndexingStatus.RUNNING && !indexingFailed)
}

/** One guest, from "Find my photos" to "Done". Carries no biometric data. */
sealed interface GuestState {
    /** Waiting for indexing to stop before the camera starts. */
    data object Preparing : GuestState

    /** At the camera, or searching. */
    data class Recognizing(
        val session: ViewerSessionState,
    ) : GuestState

    /** Photos found, possibly none; [opened] is shown on the whole screen. */
    data class Results(
        val photos: MatchResult<PhotoId>,
        val images: PhotoImages,
        val opened: PhotoId? = null,
    ) : GuestState

    /** The search failed. */
    data object Failed : GuestState
}

/**
 * State of the app and what the user can do. An open folder is indexed until everything in it is done; a guest
 * session stops indexing and "Done" resumes it, which also picks up photos copied in the meantime. When the folder
 * goes away (card ejected, another folder picked), its indexing and guest session end.
 *
 * Call from the thread of [scope], which must be single-threaded (the UI thread).
 */
class AppModel(
    private val scope: CoroutineScope,
    private val folders: FolderController,
    private val faces: FacePipeline,
    private val camera: FrameSource,
) {
    private val mutableState = MutableStateFlow(AppState())
    private var workspace: Workspace? = null

    val state: StateFlow<AppState> = mutableState.asStateFlow()

    init {
        scope.launch { folders.state.collect(::onFolder) }
    }

    /** Opens a picked folder instead of the current one. */
    fun openFolder(storage: FolderStorage) {
        mutableState.update { it.copy(folderRejected = false) }
        scope.launch { folders.open(storage) }
    }

    /** The picked folder is not on a memory card. The current folder, if any, stays open. */
    fun rejectFolder() = mutableState.update { it.copy(folderRejected = true) }

    /** Looks for photos added since the last run. */
    fun indexNewPhotos() {
        if (mutableState.value.guest == null) workspace?.startIndexing()
    }

    /** "Find my photos", also to try again. The camera permission is requested before. */
    fun startGuest() {
        workspace?.startGuest()
    }

    /** "Done": forgets the guest. */
    fun finishGuest() {
        workspace?.finishGuest()
    }

    fun openPhoto(id: PhotoId) = updateResults { it.copy(opened = id) }

    fun closePhoto() = updateResults { it.copy(opened = null) }

    /** The system back button: closes the photo, then ends the guest session. */
    fun back() {
        val results = mutableState.value.guest as? GuestState.Results
        if (results?.opened != null) closePhoto() else finishGuest()
    }

    private fun updateResults(change: (GuestState.Results) -> GuestState.Results) =
        mutableState.update { state ->
            val results = state.guest as? GuestState.Results
            if (results == null) state else state.copy(guest = change(results))
        }

    private fun onFolder(folder: FolderState) {
        workspace?.close()
        workspace = null
        mutableState.update { AppState(folder = folder, folderRejected = it.folderRejected) }
        if (folder is FolderState.Open) workspace = Workspace(folder).also { it.startIndexing() }
    }

    /** Work with one open folder; valid until its index closes. */
    private inner class Workspace(
        private val folder: FolderState.Open,
    ) {
        private val workScope = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        private val runner =
            IndexingRunner(
                IndexingPipeline(
                    folder.storage.photos,
                    folder.index,
                    faces.analyzer.asPhotoFaceExtractor(),
                    faces.parallelism,
                ),
            )
        private var indexing: Job? = null
        private var guest: Job? = null

        init {
            workScope.launch {
                runner.progress.collect { progress -> mutableState.update { it.copy(indexing = progress) } }
            }
        }

        fun close() = workScope.cancel()

        fun startIndexing() {
            // A run that is done may still be returning. The next one waits for it (IndexingRunner), but is not lost.
            if (indexing?.isActive == true && runner.progress.value.status != IndexingStatus.DONE) return
            mutableState.update { it.copy(indexingFailed = false) }
            indexing =
                workScope.launch {
                    onIndexFailure({ it.copy(indexingFailed = true) }) { runner.run() }
                }
        }

        fun startGuest() {
            guest?.cancel()
            mutableState.update { it.copy(guest = GuestState.Preparing) }
            guest =
                workScope.launch {
                    indexing?.cancelAndJoin()
                    val search = FindMyPhotos(folder.index, faces.thresholds)
                    onIndexFailure({ it.copy(guest = GuestState.Failed) }) {
                        ViewerSession(camera, faces.analyzer, search, folder.storage.photos).run().collect { session ->
                            val guest = session.toGuestState()
                            mutableState.update { it.copy(guest = guest) }
                        }
                    }
                }
        }

        fun finishGuest() {
            guest?.cancel()
            guest = null
            mutableState.update { it.copy(guest = null) }
            startIndexing()
        }

        private suspend fun ViewerSessionState.toGuestState(): GuestState =
            when (this) {
                is ViewerSessionState.Found -> {
                    val images = PhotoImages(folder.storage.photos, folder.index.indexedPhotos(), faces.decoder)
                    GuestState.Results(photos, images)
                }

                else -> {
                    GuestState.Recognizing(this)
                }
            }

        /**
         * On eject the index closes under its users, so they may fail before [onFolder] cancels them: that is not an
         * error to show.
         */
        private suspend fun onIndexFailure(
            failed: (AppState) -> AppState,
            block: suspend () -> Unit,
        ) {
            try {
                block()
            } catch (
                @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
            ) {
                // Drivers and the ML runtime fail with many exception types; cancellation is rethrown here.
                currentCoroutineContext().ensureActive()
                if (folders.state.value === folder) mutableState.update(failed)
            }
        }
    }
}
