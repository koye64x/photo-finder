package app.photofinder

import androidx.compose.ui.graphics.ImageBitmap
import app.photofinder.core.db.IndexedPhoto
import app.photofinder.core.ml.ExifOrientation
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.ml.applyExifOrientation
import app.photofinder.core.ml.scaledToFit
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.readUnchangedPhoto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Photos of one guest's results for the screen, upright and scaled down. Images stay in memory and go with this
 * object when the guest is done. A photo whose file is no longer the one in [indexed] is not shown: it may be a picture
 * of somebody else.
 */
class PhotoImages(
    private val folder: PhotoFolder,
    private val indexed: Map<PhotoId, IndexedPhoto>,
    private val decoder: PhotoDecoder,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val thumbnails = LinkedHashMap<PhotoId, ImageBitmap>()
    private val lock = Mutex()

    // A grid asks for a screenful at once, and every photo is several megabytes before it is decoded.
    private val loads = Semaphore(MAX_PARALLEL_LOADS)

    /** Small image for the grid, or null if the photo cannot be shown. The latest ones are kept in memory. */
    suspend fun thumbnail(id: PhotoId): ImageBitmap? {
        val cached = lock.withLock { thumbnails[id] }
        return cached ?: load(id, THUMBNAIL_SIDE)?.also { image ->
            lock.withLock {
                thumbnails[id] = image
                if (thumbnails.size > MAX_THUMBNAILS) thumbnails.remove(thumbnails.keys.first())
            }
        }
    }

    /** Image for viewing one photo on the whole screen, or null if the photo cannot be shown. */
    suspend fun fullScreen(id: PhotoId): ImageBitmap? = load(id, FULL_SCREEN_SIDE)

    private suspend fun load(
        id: PhotoId,
        maxSide: Int,
    ): ImageBitmap? =
        loads.withPermit {
            try {
                withContext(dispatcher) {
                    val bytes = folder.readUnchangedPhoto(id, indexed[id]?.content)
                    decodeUpright(bytes, maxSide).toImageBitmap()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
            ) {
                // Deleted, replaced, ejected or broken file (decoders throw many types): the guest sees a placeholder.
                null
            }
        }

    private suspend fun decodeUpright(
        bytes: ByteArray,
        maxSide: Int,
    ): RgbImage = decoder.decode(bytes, maxSide).applyExifOrientation(ExifOrientation.read(bytes)).scaledToFit(maxSide)

    private companion object {
        const val THUMBNAIL_SIDE = 400
        const val FULL_SCREEN_SIDE = 1600
        const val MAX_THUMBNAILS = 60
        const val MAX_PARALLEL_LOADS = 2
    }
}

/** Copies the pixels into a platform bitmap for Compose. */
internal expect fun RgbImage.toImageBitmap(): ImageBitmap
