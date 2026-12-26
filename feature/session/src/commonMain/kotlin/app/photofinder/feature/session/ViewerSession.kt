package app.photofinder.feature.session

import app.photofinder.core.camera.CameraFrame
import app.photofinder.core.camera.CameraUnavailableException
import app.photofinder.core.camera.FrameSource
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.LargestFace
import app.photofinder.core.ml.MatchResult
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlin.math.min

/** What the viewer should do so that the camera can recognize them. */
enum class ViewerHint {
    /** No face in the frame. */
    LOOK_AT_CAMERA,

    /** The face is too small. */
    COME_CLOSER,

    /** The face is blurred. */
    HOLD_STILL,
}

/** State of one viewer's session. Carries no biometric data. */
sealed interface ViewerSessionState {
    /** The camera is on; [collected] of [required] frames are good. [hint] is null while everything is fine. */
    data class Looking(
        val hint: ViewerHint?,
        val collected: Int,
        val required: Int,
    ) : ViewerSessionState

    /** The viewer is recognized, the camera is off, the search is running. */
    data object Searching : ViewerSessionState

    /** Final state: photos of the viewer, possibly none. */
    data class Found(
        val photos: MatchResult<PhotoId>,
    ) : ViewerSessionState

    /** Final state: no camera, no permission, or the frame stream ended before the viewer was recognized. */
    data object CameraUnavailable : ViewerSessionState
}

/**
 * Settings of [ViewerSession]. [requiredFrames] good frames are averaged into the query. A face must be at least
 * [minFaceFraction] of the shorter frame side, so that people in the background do not start a search (0.15 is
 * roughly one metre from a tablet). A frame less similar than [samePersonSimilarity] to the ones collected before is
 * another person. The defaults are estimates, to be checked on a tablet (docs/roadmap.md, stage 3).
 */
data class ViewerSessionConfig(
    val requiredFrames: Int = 5,
    val minFaceFraction: Float = 0.15f,
    val samePersonSimilarity: Float = 0.4f,
)

/**
 * Pipeline B for one viewer: the largest face in front of the camera is averaged over several frames and searched
 * in the index of the open [folder].
 */
class ViewerSession(
    private val camera: FrameSource,
    private val analyzer: FaceAnalyzer,
    private val findMyPhotos: FindMyPhotos,
    private val folder: PhotoFolder,
    private val config: ViewerSessionConfig = ViewerSessionConfig(),
) {
    /**
     * Runs a session while collected; every collection is a new session. The camera is on only in
     * [ViewerSessionState.Looking]. The viewer's embeddings live inside the collection and are dropped as soon as the
     * search ends or the collection is cancelled, so after "Done" only the shown photos are left to forget. Failures
     * of the index and the folder (e.g. the storage was ejected) propagate to the collector.
     *
     * The folder is listed while the viewer looks at the camera: on a card with thousands of photos that takes
     * seconds. A photo replaced after that is caught when it is read (`readUnchangedPhoto`).
     */
    fun run(): Flow<ViewerSessionState> =
        flow {
            coroutineScope {
                val listed = async { folder.listPhotos() }
                emit(ViewerSessionState.Looking(ViewerHint.LOOK_AT_CAMERA, 0, config.requiredFrames))
                val query =
                    try {
                        recognizeViewer()
                    } catch (_: CameraUnavailableException) {
                        null
                    }
                if (query == null) {
                    listed.cancel()
                    emit(ViewerSessionState.CameraUnavailable)
                } else {
                    emit(ViewerSessionState.Searching)
                    emit(ViewerSessionState.Found(findMyPhotos.find(query, listed.await())))
                }
            }
        }

    /** Query embedding of the viewer, or null if the frames ended too early. */
    private suspend fun FlowCollector<ViewerSessionState>.recognizeViewer(): FaceEmbedding? {
        val frames = EmbeddingAccumulator(config.requiredFrames)
        return try {
            camera
                .frames()
                .mapNotNull { frame ->
                    val hint = frames.addViewer(frame)
                    emit(ViewerSessionState.Looking(hint, frames.size, config.requiredFrames))
                    frames.query()
                }.firstOrNull()
        } finally {
            frames.clear()
        }
    }

    /** Adds the viewer's face from [frame], or returns what prevents it. */
    private suspend fun EmbeddingAccumulator.addViewer(frame: CameraFrame): ViewerHint? {
        val minFaceSize = config.minFaceFraction * min(frame.width, frame.height)
        return when (val seen = analyzer.analyzeLargest(frame.toRgbImage(), minFaceSize)) {
            LargestFace.None -> {
                ViewerHint.LOOK_AT_CAMERA
            }

            LargestFace.TooSmall -> {
                ViewerHint.COME_CLOSER
            }

            LargestFace.Blurred -> {
                ViewerHint.HOLD_STILL
            }

            is LargestFace.Found -> {
                addSamePerson(seen.face.embedding)
                null
            }
        }
    }

    /** Starts over when another person took the viewer's place: averaging two people would find neither. */
    private fun EmbeddingAccumulator.addSamePerson(embedding: FaceEmbedding) {
        val similarity = similarityTo(embedding)
        if (similarity != null && similarity < config.samePersonSimilarity) clear()
        add(embedding)
    }

    private fun CameraFrame.toRgbImage() = RgbImage(width, height, pixels)
}
