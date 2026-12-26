package app.photofinder

import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.InferenceSession
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.ml.ModelFaceEmbedder
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.YuNetDetector
import app.photofinder.core.ml.space

/**
 * The ML side of the app: everything that depends on the chosen embedding model goes together. [parallelism] photos are
 * indexed at the same time (`indexingParallelism`).
 */
class FacePipeline(
    val decoder: PhotoDecoder,
    val analyzer: FaceAnalyzer,
    val space: EmbeddingSpace,
    val thresholds: MatchThresholds,
    val parallelism: Int = 1,
) {
    companion object {
        /** Model files the shells load, from `models/`. */
        const val DETECTOR_MODEL = "yunet_2023mar.onnx"
        const val EMBEDDER_MODEL = "sface_2021dec.onnx"

        /**
         * ONNX Runtime threads per inference, for the sessions the shells open. Indexing gains more from analyzing
         * several photos at once than from splitting each inference; a camera frame alone gets only slightly slower.
         * Vectors are the same for any number of threads.
         */
        const val MODEL_THREADS = 1

        /** The accuracy gate's thresholds for SFace (`testdata/accuracy.properties`); preliminary, as the gate is. */
        private val SFACE_THRESHOLDS = MatchThresholds(sure = 0.50f, maybe = 0.40f)

        /** YuNet and SFace, the prototype pair (docs/roadmap.md). The sessions are used until the process ends. */
        fun sface(
            decoder: PhotoDecoder,
            detector: InferenceSession,
            embedder: InferenceSession,
            parallelism: Int,
        ): FacePipeline =
            FacePipeline(
                decoder = decoder,
                analyzer =
                    FaceAnalyzer(decoder, YuNetDetector(detector), ModelFaceEmbedder(embedder, EmbedderSpec.SFACE)),
                space = EmbedderSpec.SFACE.space,
                thresholds = SFACE_THRESHOLDS,
                parallelism = parallelism,
            )
    }
}
