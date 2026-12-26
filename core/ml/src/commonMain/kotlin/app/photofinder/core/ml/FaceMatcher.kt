package app.photofinder.core.ml

import kotlin.math.max

/** Two similarity thresholds: matches above [sure] are shown as "mine", between [maybe] and [sure] as "possibly". */
data class MatchThresholds(
    val sure: Float,
    val maybe: Float,
) {
    init {
        require(maybe <= sure) { "maybe ($maybe) must not exceed sure ($sure)" }
    }
}

/** A face from the index, identified by an arbitrary [key] (e.g. photo id + face number). */
data class FaceCandidate<K>(
    val key: K,
    val embedding: FaceEmbedding,
)

data class Match<K>(
    val key: K,
    val similarity: Float,
)

/** Matches sorted by descending similarity. */
data class MatchResult<K>(
    val sure: List<Match<K>>,
    val maybe: List<Match<K>>,
) {
    companion object {
        fun <K> empty(): MatchResult<K> = MatchResult(emptyList(), emptyList())
    }
}

/**
 * Brute-force cosine search; fast enough for tens of thousands of faces per event. The [EmbeddingMatrix] overloads
 * are the implementation (keys are row numbers); the [FaceCandidate] ones wrap them. Keys must be unique.
 */
object FaceMatcher {
    fun search(
        query: FaceEmbedding,
        matrix: EmbeddingMatrix,
        thresholds: MatchThresholds,
    ): MatchResult<Int> = classify(matrix.similarities(query), thresholds)

    /**
     * Query expansion: searches again with the centroid of the query and its sure matches, which helps find
     * photos where the face differs from the selfie (angle, lighting). Each row keeps its best similarity. Rows that
     * are not [included] take no part: they are neither returned nor used in the centroid.
     */
    fun searchExpanded(
        query: FaceEmbedding,
        matrix: EmbeddingMatrix,
        thresholds: MatchThresholds,
        included: (Int) -> Boolean = { true },
    ): MatchResult<Int> {
        val first = matrix.similarities(query)
        val sureRows = first.indices.filter { first[it] >= thresholds.sure && included(it) }
        if (sureRows.isEmpty()) return classify(first, thresholds, included)

        val centroid = FaceEmbedding.average(listOf(query) + sureRows.map(matrix::row))
        val second = matrix.similarities(centroid)
        return classify(FloatArray(first.size) { max(first[it], second[it]) }, thresholds, included)
    }

    fun <K> search(
        query: FaceEmbedding,
        candidates: Collection<FaceCandidate<K>>,
        thresholds: MatchThresholds,
    ): MatchResult<K> = search(query, candidates.matrix(), thresholds).keyedBy(candidates)

    fun <K> searchExpanded(
        query: FaceEmbedding,
        candidates: Collection<FaceCandidate<K>>,
        thresholds: MatchThresholds,
    ): MatchResult<K> = searchExpanded(query, candidates.matrix(), thresholds).keyedBy(candidates)

    private fun classify(
        similarities: FloatArray,
        thresholds: MatchThresholds,
        included: (Int) -> Boolean = { true },
    ): MatchResult<Int> {
        val matches =
            similarities.indices
                .filter { similarities[it] >= thresholds.maybe && included(it) }
                .map { Match(it, similarities[it]) }
                .sortedByDescending { it.similarity }
        return MatchResult(
            sure = matches.filter { it.similarity >= thresholds.sure },
            maybe = matches.filter { it.similarity < thresholds.sure },
        )
    }

    private fun <K> Collection<FaceCandidate<K>>.matrix() = EmbeddingMatrix.of(map { it.embedding })

    private fun <K> MatchResult<Int>.keyedBy(candidates: Collection<FaceCandidate<K>>): MatchResult<K> {
        val keys = candidates.map { it.key }
        return MatchResult(
            sure.map { Match(keys[it.key], it.similarity) },
            maybe.map { Match(keys[it.key], it.similarity) },
        )
    }
}
