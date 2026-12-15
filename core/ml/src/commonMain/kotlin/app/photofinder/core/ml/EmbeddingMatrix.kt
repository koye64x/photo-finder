package app.photofinder.core.ml

/**
 * Many L2-normalized embeddings of one [dimension] packed row by row into one array: the in-memory form of the face
 * index for search, without an object per face. Rows are addressed by their position. Immutable.
 *
 * Holds biometric data: keep it in memory only, never log or persist it.
 */
class EmbeddingMatrix private constructor(
    val dimension: Int,
    private val values: FloatArray,
) {
    /** Number of embeddings. */
    val size: Int get() = if (dimension == 0) 0 else values.size / dimension

    /** Cosine similarity of [query] to every row, in row order. */
    fun similarities(query: FaceEmbedding): FloatArray {
        if (size == 0) return FloatArray(0)
        require(query.dimension == dimension) { "Dimension mismatch: ${query.dimension} vs $dimension" }
        val q = query.toFloatArray()
        return FloatArray(size) { row ->
            val offset = row * dimension
            var dot = 0f
            for (i in 0 until dimension) dot += q[i] * values[offset + i]
            dot
        }
    }

    /** The embedding in [row], with exactly the stored values (rows are normalized already). */
    fun row(row: Int): FaceEmbedding {
        require(row in 0 until size) { "Row $row out of 0 until $size" }
        return FaceEmbedding(values.copyOfRange(row * dimension, (row + 1) * dimension))
    }

    override fun toString(): String = "EmbeddingMatrix(size=$size, dimension=$dimension)"

    companion object {
        /** No embeddings: matches nothing, whatever the query dimension. */
        val EMPTY = EmbeddingMatrix(0, FloatArray(0))

        fun of(embeddings: List<FaceEmbedding>): EmbeddingMatrix {
            if (embeddings.isEmpty()) return EMPTY
            val dimension = embeddings.first().dimension
            val values = FloatArray(embeddings.size * dimension)
            embeddings.forEachIndexed { row, embedding ->
                require(embedding.dimension == dimension) { "Dimension mismatch in row $row" }
                embedding.toFloatArray().copyInto(values, row * dimension)
            }
            return EmbeddingMatrix(dimension, values)
        }

        /**
         * Wraps [values]: [dimension] values per row, each row already L2-normalized (as stored in the face index).
         * Takes ownership of the array: the caller must not change it afterwards.
         */
        fun ofNormalizedRows(
            dimension: Int,
            values: FloatArray,
        ): EmbeddingMatrix {
            if (values.isEmpty()) return EMPTY
            require(
                dimension > 0 && values.size % dimension == 0,
            ) { "${values.size} values do not fit rows of $dimension" }
            return EmbeddingMatrix(dimension, values)
        }
    }
}
