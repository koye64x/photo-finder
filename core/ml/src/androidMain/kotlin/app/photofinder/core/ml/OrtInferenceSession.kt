package app.photofinder.core.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * [InferenceSession] on ONNX Runtime for Android (onnxruntime-android). Thin adapter, the same as the JVM one: no
 * pre- or post-processing, default CPU execution provider, so vectors match the JVM tests (AGENTS.md, rule 5).
 */
class OrtInferenceSession private constructor(
    private val session: OrtSession,
) : InferenceSession {
    private val inputName: String = session.inputNames.single()

    override suspend fun run(input: FloatTensor): Map<String, FloatTensor> {
        val shape = LongArray(input.shape.size) { input.shape[it].toLong() }
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input.data), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                return result.associate { (name, value) ->
                    val onnx = value as OnnxTensor
                    val buffer = onnx.floatBuffer
                    val data = FloatArray(buffer.remaining()).also { buffer.get(it) }
                    name to
                        FloatTensor(
                            onnx.info.shape
                                .map { it.toInt() }
                                .toIntArray(),
                            data,
                        )
                }
            }
        }
    }

    override fun close() = session.close()

    companion object {
        private val environment: OrtEnvironment by lazy {
            // ERROR level: AuraFace triggers harmless graph-optimization warnings on every load.
            OrtEnvironment
                .getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR, "photo-finder")
                .apply { setTelemetry(false) }
        }

        /** Loads a model from a file path. [threads] per inference; null: ONNX Runtime's default, one per core. */
        fun fromFile(
            path: String,
            threads: Int? = null,
        ): OrtInferenceSession =
            sessionOptions(threads).use { options ->
                OrtInferenceSession(environment.createSession(path, options))
            }

        /** Loads a model from its bytes, e.g. read from the APK's assets. [threads] as in [fromFile]. */
        fun fromBytes(
            model: ByteArray,
            threads: Int? = null,
        ): OrtInferenceSession =
            sessionOptions(threads).use { options ->
                OrtInferenceSession(environment.createSession(model, options))
            }

        private fun sessionOptions(threads: Int?) =
            OrtSession.SessionOptions().apply { threads?.let(::setIntraOpNumThreads) }
    }
}
