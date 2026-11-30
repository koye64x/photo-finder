package app.photofinder.tools.labeling

import app.photofinder.core.ml.FaceEmbedding
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Quantiles (10, 25, 50, 75, 90 %) of each face's cosine to its most similar other face, formatted for the console:
 * a hint for choosing the clustering threshold. Aggregate numbers only, no per-face data.
 */
fun nearestNeighbourQuantiles(embeddings: List<FaceEmbedding>): String {
    if (embeddings.size < 2) return "n/a"
    val nearest =
        embeddings
            .mapIndexed { i, e -> embeddings.indices.filter { it != i }.maxOf { e cosine embeddings[it] } }
            .sorted()
    return QUANTILES.joinToString(" / ") { q ->
        String.format(Locale.ROOT, "%.2f", nearest[((nearest.size - 1) * q).roundToInt()])
    }
}

private val QUANTILES = listOf(0.1, 0.25, 0.5, 0.75, 0.9)

/**
 * Average-linkage agglomerative clustering: repeatedly merges the two clusters with the highest mean pairwise
 * cosine similarity while it is at least [threshold]. Returns clusters as lists of input indices, largest first.
 * Quadratic memory and cubic time: meant for a few hundred selfies.
 */
fun clusterFaces(
    embeddings: List<FaceEmbedding>,
    threshold: Float,
): List<List<Int>> {
    val n = embeddings.size
    val similarity = Array(n) { i -> FloatArray(n) { j -> embeddings[i] cosine embeddings[j] } }
    val clusters = MutableList(n) { mutableListOf(it) }

    fun linkage(
        a: List<Int>,
        b: List<Int>,
    ): Float {
        var sum = 0f
        for (i in a) for (j in b) sum += similarity[i][j]
        return sum / (a.size * b.size)
    }

    while (clusters.size > 1) {
        var bestScore = Float.NEGATIVE_INFINITY
        var bestA = -1
        var bestB = -1
        for (a in clusters.indices) {
            for (b in a + 1 until clusters.size) {
                val score = linkage(clusters[a], clusters[b])
                if (score > bestScore) {
                    bestScore = score
                    bestA = a
                    bestB = b
                }
            }
        }
        if (bestScore < threshold) break
        clusters[bestA].addAll(clusters.removeAt(bestB))
    }
    return clusters
        .map { it.sorted() }
        .sortedWith(compareByDescending<List<Int>> { it.size }.thenBy { it.first() })
}
