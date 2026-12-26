package app.photofinder.core.db

import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.EmbeddingMatrix
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef

data class IndexedFace(
    val photoId: PhotoId,
    val box: BoundingBox,
    val embedding: FaceEmbedding,
)

/** What indexing found in one version of a photo. [content] is of the bytes that were analyzed. */
data class PhotoFaces(
    val photo: PhotoRef,
    val faces: List<IndexedFace>,
    val content: ContentFingerprint?,
)

/** The version of a photo that is in the index. Without [content] the photo cannot be shown (`readUnchangedPhoto`). */
data class IndexedPhoto(
    val photo: PhotoRef,
    val content: ContentFingerprint?,
)

/**
 * Face index of one photo folder. Production implementation: SQLite + SQLCipher on the external storage,
 * key in Android Keystore / Keychain. The app never deletes face data on its own; [clear] serves rebuilding the index.
 */
interface FaceIndex {
    /** [putAll] for one photo. */
    suspend fun put(
        photo: PhotoRef,
        faces: List<IndexedFace>,
        content: ContentFingerprint? = null,
    ) = putAll(listOf(PhotoFaces(photo, faces, content)))

    /**
     * Replaces all faces of every photo in [photos] (re-indexing a changed file), all of them or none. A photo without
     * faces is still recorded. One call for several photos is much cheaper than a call for each: every call waits for
     * the memory card once.
     */
    suspend fun putAll(photos: List<PhotoFaces>)

    /**
     * Indexed photos in the version they were indexed at. Photos deleted from the folder since then stay here, so
     * compare with the current listing before use.
     */
    suspend fun indexedPhotos(): Map<PhotoId, IndexedPhoto>

    suspend fun allFaces(): List<IndexedFace>

    /**
     * All faces in compact form for search, in the order of [allFaces]. [SqlFaceIndex] keeps it in memory between
     * searches; the default builds it from [allFaces].
     */
    suspend fun faceVectors(): FaceVectors = FaceVectors.of(allFaces())

    suspend fun clear()
}

internal fun requireOwnFaces(photos: List<PhotoFaces>) {
    for ((photo, faces) in photos) {
        require(faces.all { it.photoId == photo.id }) { "All faces must belong to ${photo.id}" }
    }
}

/** In-memory index for tests and the desktop target until the encrypted implementation exists. */
class InMemoryFaceIndex : FaceIndex {
    private val photos = LinkedHashMap<PhotoId, IndexedPhoto>()
    private val faces = LinkedHashMap<PhotoId, List<IndexedFace>>()

    override suspend fun putAll(photos: List<PhotoFaces>) {
        requireOwnFaces(photos)
        for ((photo, faces, content) in photos) {
            this.photos[photo.id] = IndexedPhoto(photo, content)
            this.faces[photo.id] = faces
        }
    }

    override suspend fun indexedPhotos(): Map<PhotoId, IndexedPhoto> = photos.toMap()

    override suspend fun allFaces(): List<IndexedFace> = faces.values.flatten()

    override suspend fun clear() {
        photos.clear()
        faces.clear()
    }
}

/**
 * Faces of the index for search: [photoIds] and [embeddings] share row numbers. Immutable snapshot; biometric data,
 * kept in memory only.
 */
class FaceVectors(
    val photoIds: List<PhotoId>,
    val embeddings: EmbeddingMatrix,
) {
    init {
        require(photoIds.size == embeddings.size) { "${photoIds.size} photo ids for ${embeddings.size} embeddings" }
    }

    override fun toString(): String = "FaceVectors(size=${photoIds.size})"

    companion object {
        fun of(faces: List<IndexedFace>): FaceVectors =
            FaceVectors(faces.map { it.photoId }, EmbeddingMatrix.of(faces.map { it.embedding }))
    }
}
