package app.photofinder.core.db

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * [FaceIndex] on SQLDelight. Encryption comes from the [driver]: in production it is opened with SQLCipher and the
 * folder key (`openFaceIndexDriver` in jvmMain and androidMain), so the same file is
 * readable on every platform that has the key.
 *
 * The caller owns the driver and closes it with [close] when the folder is closed or the storage is ejected.
 */
class SqlFaceIndex(
    private val driver: SqlDriver,
    private val ioContext: CoroutineContext = Dispatchers.IO,
) : FaceIndex,
    AutoCloseable {
    private val queries = FaceIndexDatabase(driver).faceIndexQueries

    override suspend fun put(
        photo: PhotoRef,
        faces: List<IndexedFace>,
    ) {
        require(faces.all { it.photoId == photo.id }) { "All faces must belong to ${photo.id}" }
        withContext(ioContext) {
            queries.transaction {
                queries.upsertPhoto(photo.id.value, photo.lastModifiedMillis)
                queries.deleteFacesOf(photo.id.value)
                for (face in faces) {
                    queries.insertFace(
                        photo_id = photo.id.value,
                        box_left = face.box.left.toDouble(),
                        box_top = face.box.top.toDouble(),
                        box_right = face.box.right.toDouble(),
                        box_bottom = face.box.bottom.toDouble(),
                        embedding = EmbeddingCodec.encode(face.embedding),
                    )
                }
            }
        }
    }

    override suspend fun indexedPhotos(): Map<PhotoId, Long> =
        withContext(ioContext) {
            queries.indexedPhotos().executeAsList().associate { PhotoId(it.id) to it.last_modified }
        }

    override suspend fun allFaces(): List<IndexedFace> =
        withContext(ioContext) {
            queries
                .allFaces { photoId, left, top, right, bottom, embedding ->
                    IndexedFace(
                        photoId = PhotoId(photoId),
                        box = BoundingBox(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
                        embedding = EmbeddingCodec.decode(embedding),
                    )
                }.executeAsList()
        }

    override suspend fun clear() {
        withContext(ioContext) {
            queries.transaction {
                queries.deleteAllFaces()
                queries.deleteAllPhotos()
            }
        }
    }

    override fun close() = driver.close()
}

/** The index file cannot be read: wrong or destroyed folder key, a corrupt file, or a newer format. */
class FaceIndexUnreadableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Embedding as little-endian float32: the on-disk format shared by all platforms. */
internal object EmbeddingCodec {
    private const val BYTES_PER_FLOAT = 4
    private const val BYTE_MASK = 0xFF

    fun encode(embedding: FaceEmbedding): ByteArray {
        val values = embedding.toFloatArray()
        val bytes = ByteArray(values.size * BYTES_PER_FLOAT)
        for (i in values.indices) {
            val bits = values[i].toRawBits()
            for (b in 0 until BYTES_PER_FLOAT) {
                bytes[i * BYTES_PER_FLOAT + b] = (bits ushr (Byte.SIZE_BITS * b)).toByte()
            }
        }
        return bytes
    }

    fun decode(bytes: ByteArray): FaceEmbedding {
        require(bytes.isNotEmpty() && bytes.size % BYTES_PER_FLOAT == 0) { "Corrupt embedding: ${bytes.size} bytes" }
        val values =
            FloatArray(bytes.size / BYTES_PER_FLOAT) { i ->
                var bits = 0
                for (b in 0 until BYTES_PER_FLOAT) {
                    bits = bits or ((bytes[i * BYTES_PER_FLOAT + b].toInt() and BYTE_MASK) shl (Byte.SIZE_BITS * b))
                }
                Float.fromBits(bits)
            }
        // Values are stored normalized; FaceEmbedding.of re-normalizes, which leaves them unchanged up to rounding.
        return FaceEmbedding.of(values)
    }
}

/** SQLCipher key literal for a raw 256-bit key: `x'<64 hex digits>'`. A raw key skips the passphrase KDF. */
internal fun sqlCipherRawKey(key: ByteArray): String {
    require(key.size == RAW_KEY_BYTES) { "Folder key must be $RAW_KEY_BYTES bytes, got ${key.size}" }
    return key.joinToString(separator = "", prefix = "x'", postfix = "'") { byte ->
        (byte.toInt() and BYTE_MASK).toString(radix = HEX_RADIX).padStart(2, '0')
    }
}

private const val RAW_KEY_BYTES = 32
private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16
