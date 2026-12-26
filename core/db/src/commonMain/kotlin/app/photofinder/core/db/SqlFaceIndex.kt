package app.photofinder.core.db

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.EmbeddingMatrix
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * [FaceIndex] on SQLDelight. Encryption comes from the driver: in production it is opened with SQLCipher and the
 * folder key (`openFaceIndexDriver` in jvmMain and androidMain), so the same file is
 * readable on every platform that has the key.
 *
 * Every file holds vectors of one [space] only, recorded when the index is created. Open it with [open]. Keep one
 * file per space ([faceIndexFileName]): after a model or preprocessing change the app indexes into a new file next
 * to the old one, which stays untouched (the app never deletes face data on its own).
 *
 * The index owns the driver and closes it with [close] when the folder is closed or the storage is ejected.
 */
class SqlFaceIndex private constructor(
    private val driver: SqlDriver,
    val space: EmbeddingSpace,
    private val ioContext: CoroutineContext,
) : FaceIndex,
    AutoCloseable {
    private val queries = FaceIndexDatabase(driver).faceIndexQueries
    private val vectorsLock = Mutex()

    @Volatile
    private var vectors: FaceVectors? = null

    companion object {
        /**
         * Opens the index on [driver] for vectors of [space]. A new (empty) index records [space]. Throws
         * [FaceIndexSpaceMismatchException] if the file holds vectors of another space or of an unknown one (schema
         * version 1); the driver is closed then and the file is left as it is.
         */
        suspend fun open(
            driver: SqlDriver,
            space: EmbeddingSpace,
            ioContext: CoroutineContext = Dispatchers.IO,
        ): SqlFaceIndex {
            val stored =
                try {
                    withContext(ioContext) { recordSpace(FaceIndexDatabase(driver).faceIndexQueries, space) }
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Throwable,
                ) {
                    // Close on any failure, cancellation included: the caller never gets the driver back.
                    driver.close()
                    throw e
                }
            if (stored != space) {
                driver.close()
                throw FaceIndexSpaceMismatchException(stored = stored, expected = space)
            }
            return SqlFaceIndex(driver, space, ioContext)
        }

        /** The stored space; [space] is recorded first if the index is new. Null: data of an unknown space. */
        private fun recordSpace(
            queries: FaceIndexQueries,
            space: EmbeddingSpace,
        ): EmbeddingSpace? =
            queries.transactionWithResult {
                val stored =
                    queries
                        .embeddingSpace { model, preprocessing, dimension ->
                            EmbeddingSpace(model, preprocessing.toInt(), dimension.toInt())
                        }.executeAsOneOrNull()
                when {
                    stored != null -> {
                        stored
                    }

                    queries.photoCount().executeAsOne() == 0L -> {
                        queries.insertEmbeddingSpace(
                            space.model,
                            space.preprocessing.toLong(),
                            space.dimension.toLong(),
                        )
                        space
                    }

                    else -> {
                        null
                    }
                }
            }
    }

    override suspend fun putAll(photos: List<PhotoFaces>) {
        requireOwnFaces(photos)
        require(photos.all { photo -> photo.faces.all { it.embedding.dimension == space.dimension } }) {
            "Embeddings must have dimension ${space.dimension} of ${space.id}"
        }
        withContext(ioContext) {
            queries.transaction {
                photos.forEach(::replaceFaces)
            }
        }
        invalidateVectors()
    }

    private fun replaceFaces(analyzed: PhotoFaces) {
        val (photo, faces, content) = analyzed
        queries.upsertPhoto(photo.id.value, photo.lastModifiedMillis, photo.sizeBytes, content?.value)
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

    override suspend fun indexedPhotos(): Map<PhotoId, IndexedPhoto> =
        withContext(ioContext) {
            queries
                .indexedPhotos { id, lastModified, size, fingerprint ->
                    IndexedPhoto(PhotoRef(PhotoId(id), lastModified, size), fingerprint?.let(::ContentFingerprint))
                }.executeAsList()
                .associateBy { it.photo.id }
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

    /**
     * Loaded from the file on the first call and kept in memory until the next [putAll] or [clear], so repeated
     * searches in a session do not read and decrypt the index again. Dropped by [close].
     */
    override suspend fun faceVectors(): FaceVectors =
        vectorsLock.withLock {
            vectors ?: withContext(ioContext) { loadVectors() }.also { vectors = it }
        }

    private fun loadVectors(): FaceVectors {
        val rows = queries.allEmbeddings().executeAsList()
        val dimension = space.dimension
        val values = FloatArray(rows.size * dimension)
        rows.forEachIndexed { row, face ->
            check(face.embedding.size == EmbeddingCodec.byteSize(dimension)) {
                "Corrupt embedding of ${face.photo_id}: ${face.embedding.size} bytes"
            }
            EmbeddingCodec.decodeInto(face.embedding, values, row * dimension)
        }
        return FaceVectors(rows.map { PhotoId(it.photo_id) }, EmbeddingMatrix.ofNormalizedRows(dimension, values))
    }

    // Called after every write has committed, so a snapshot loaded concurrently with the write is dropped too.
    private suspend fun invalidateVectors() = vectorsLock.withLock { vectors = null }

    override suspend fun clear() {
        withContext(ioContext) {
            queries.transaction {
                queries.deleteAllFaces()
                queries.deleteAllPhotos()
            }
        }
        invalidateVectors()
    }

    override fun close() {
        vectors = null
        driver.close()
    }
}

/** The index file cannot be read: wrong or destroyed folder key, a corrupt file, or a newer format. */
class FaceIndexUnreadableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The index file holds vectors of another space than [expected]: another model or preprocessing version, or of an
 * unknown space ([stored] is null: an index from schema version 1). It must not be searched with [expected] queries.
 * The file is readable and intact: do not delete it, index into the file for [expected] instead ([faceIndexFileName]).
 */
class FaceIndexSpaceMismatchException(
    val stored: EmbeddingSpace?,
    val expected: EmbeddingSpace,
) : Exception("Face index holds vectors of ${stored?.id ?: "an unknown space"}, expected ${expected.id}")

/** File name of the face index for vectors of [space] in the folder data dir: one file per space. */
fun faceIndexFileName(space: EmbeddingSpace): String = "faces-${space.id}.db"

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
        val values = FloatArray(bytes.size / BYTES_PER_FLOAT)
        decodeInto(bytes, values, 0)
        // Values are stored normalized; FaceEmbedding.of re-normalizes, which leaves them unchanged up to rounding.
        return FaceEmbedding.of(values)
    }

    /** Writes the stored values of [bytes] into [target] from [offset], as they are (already normalized). */
    fun decodeInto(
        bytes: ByteArray,
        target: FloatArray,
        offset: Int,
    ) {
        for (i in 0 until bytes.size / BYTES_PER_FLOAT) {
            var bits = 0
            for (b in 0 until BYTES_PER_FLOAT) {
                bits = bits or ((bytes[i * BYTES_PER_FLOAT + b].toInt() and BYTE_MASK) shl (Byte.SIZE_BITS * b))
            }
            target[offset + i] = Float.fromBits(bits)
        }
    }

    fun byteSize(dimension: Int): Int = dimension * BYTES_PER_FLOAT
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
