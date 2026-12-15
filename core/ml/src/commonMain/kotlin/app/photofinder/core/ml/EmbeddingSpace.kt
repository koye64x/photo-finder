package app.photofinder.core.ml

/**
 * What a stored embedding can be compared with: vectors of different spaces must never be compared. Two embeddings
 * share a space when the same [model] produced them from crops made by the same [preprocessing] version and they
 * have the same [dimension]. The face index records its space and refuses vectors of another one.
 */
data class EmbeddingSpace(
    val model: String,
    val preprocessing: Int,
    val dimension: Int,
) {
    init {
        require(model.isNotEmpty() && model.all { it in 'a'..'z' || it in '0'..'9' || it in "._-" }) {
            "Model name must be lowercase letters, digits, '.', '_' or '-': '$model'"
        }
        require(preprocessing > 0) { "Preprocessing version must be positive" }
        require(dimension > 0) { "Dimension must be positive" }
    }

    /** Short stable id, safe in file names: `sface-2021dec.p1.d128`. */
    val id: String
        get() = "$model.p$preprocessing.d$dimension"

    companion object {
        /**
         * Version of everything between the photo bytes and the embedder input that changes vector values: decoding
         * and downscaling, EXIF orientation, alignment template and crop. Bump it with such a change: indexes made
         * before it are then rebuilt instead of being compared with new queries. Changes that only decide which
         * faces are indexed (detector thresholds, quality filter) keep the vectors comparable.
         */
        const val PREPROCESSING_VERSION = 1
    }
}

/** Space of the vectors this model produces with the current preprocessing. */
val EmbedderSpec.space: EmbeddingSpace
    get() = EmbeddingSpace(name, EmbeddingSpace.PREPROCESSING_VERSION, dimension)
