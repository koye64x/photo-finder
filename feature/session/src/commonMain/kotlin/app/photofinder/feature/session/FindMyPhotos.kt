package app.photofinder.feature.session

import app.photofinder.core.db.FaceIndex
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.FaceMatcher
import app.photofinder.core.ml.Match
import app.photofinder.core.ml.MatchResult
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Accumulates embeddings of one viewer over several frames and averages them (pipeline B, step 2).
 * Lives in memory only; call [clear] when the session ends ("Done").
 */
class EmbeddingAccumulator(
    private val requiredFrames: Int,
) {
    private val frames = mutableListOf<FaceEmbedding>()

    init {
        require(requiredFrames > 0) { "requiredFrames must be positive" }
    }

    /** Frames collected so far. */
    val size: Int get() = frames.size

    val isReady: Boolean get() = size >= requiredFrames

    fun add(embedding: FaceEmbedding) {
        frames += embedding
    }

    /** Similarity of [embedding] to the frames collected so far, or null if there are none. */
    fun similarityTo(embedding: FaceEmbedding): Float? =
        if (frames.isEmpty()) null else FaceEmbedding.average(frames) cosine embedding

    /** Averaged query embedding, or null if not enough frames yet. */
    fun query(): FaceEmbedding? = if (isReady) FaceEmbedding.average(frames.takeLast(requiredFrames)) else null

    fun clear() = frames.clear()
}

/**
 * Pipeline B, steps 3-4: search photos of one viewer in the event index, one result per photo. Uses the index's
 * in-memory vectors ([FaceIndex.faceVectors]); the comparison runs on [dispatcher] (CPU-heavy).
 */
class FindMyPhotos(
    private val index: FaceIndex,
    private val thresholds: MatchThresholds,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /**
     * Searches only photos that are in the folder now, in the version that was indexed; [listed] is the current
     * listing. The index also keeps deleted photos and, until they are indexed again, old faces of replaced ones:
     * they are left out before the query is expanded, so they cannot affect other results either.
     */
    suspend fun find(
        query: FaceEmbedding,
        listed: List<PhotoRef>,
    ): MatchResult<PhotoId> {
        val indexed = index.indexedPhotos()
        val vectors = index.faceVectors()
        return withContext(dispatcher) {
            val current = listed.filter { indexed[it.id]?.photo == it }.mapTo(HashSet()) { it.id }
            val result =
                FaceMatcher.searchExpanded(query, vectors.embeddings, thresholds) { vectors.photoIds[it] in current }

            // A photo may contain several faces close to the query; keep the best one per photo.
            val best =
                (result.sure + result.maybe)
                    .groupBy { vectors.photoIds[it.key] }
                    .map { (photoId, matches) -> Match(photoId, matches.maxOf { it.similarity }) }
                    .sortedByDescending { it.similarity }
            MatchResult(
                sure = best.filter { it.similarity >= thresholds.sure },
                maybe = best.filter { it.similarity < thresholds.sure },
            )
        }
    }
}
