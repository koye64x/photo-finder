package app.photofinder.core.storage

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * [PhotoFolder] over a folder on removable storage picked with `ACTION_OPEN_DOCUMENT_TREE` ([treeUri], with a
 * persisted grant: see [FolderGrants]). Photos are read in place through SAF.
 *
 * App data (the encrypted face index, print lists) lives in [dataDir], the app's own folder on the same card
 * (`Android/data/<package>/files/folders/...`): SQLite cannot open files through SAF, and nothing may be written to
 * internal storage. Throws [UnsupportedFolderException] if the folder is not on removable storage. USB drives are
 * not supported: Android gives apps no folder of their own on them (see [dataDir]).
 */
class SafPhotoFolder(
    context: Context,
    val treeUri: Uri,
    private val ioContext: CoroutineContext = Dispatchers.IO,
) : PhotoFolder {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val rootId: String = DocumentsContract.getTreeDocumentId(treeUri)

    // ExternalStorageProvider document ids are "<volume uuid>:<path>"; "primary" is the device's own storage.
    private val volumeUuid: String = rootId.substringBefore(':', missingDelimiterValue = "")
    private val folderPath: String = rootId.substringAfter(':', missingDelimiterValue = "")

    // File name -> provider document id from the last listing. Ids are opaque: never built from the name.
    @Volatile
    private var documentIds: Map<String, String> = emptyMap()

    /**
     * Name of this folder's key ([folderKeyName]): the same folder path on two cards gets two keys. Known without
     * touching the card, so it is there while the card is out.
     */
    val keyName: String = folderKeyName(volumeUuid, folderPath)

    /** Number of folder listings made, for tests: listing is the expensive provider query. */
    internal val childQueries = AtomicInteger()

    init {
        if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY || volumeUuid.isEmpty() || volumeUuid == PRIMARY_VOLUME) {
            throw UnsupportedFolderException("Photo folder must be on a memory card")
        }
    }

    /**
     * App data of this photo folder, on the same card. A real path, so SQLite can keep its journal next to the index.
     * Its name depends only on the folder path ([folderDataDirName]), so reopening the folder finds the data again.
     * Throws [StorageUnavailableException] while the card is not mounted, [UnsupportedFolderException] on a USB drive.
     */
    val dataDir: File
        get() = resolveDataDir()

    override suspend fun isAvailable(): Boolean = withContext(ioContext) { rootExists() }

    override val availability: Flow<Boolean> =
        callbackFlow {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        if (intent.data?.lastPathSegment != volumeUuid) return
                        // Eject comes before the unmount, while the folder is still readable: report it at once. The
                        // system kills processes that still hold files on the volume when it unmounts.
                        if (intent.action ==
                            Intent.ACTION_MEDIA_MOUNTED
                        ) {
                            launch { send(rootExists()) }
                        } else {
                            trySend(false)
                        }
                    }
                }
            appContext.registerMediaReceiver(receiver)
            send(rootExists())
            awaitClose { appContext.unregisterReceiver(receiver) }
        }.conflate()
            .distinctUntilChanged()
            .flowOn(ioContext)

    override suspend fun listPhotos(): List<PhotoRef> =
        withContext(ioContext) {
            children()
                .filter { it.mimeType in PHOTO_MIME_TYPES && !isServiceFileName(it.name) }
                .map { PhotoRef(PhotoId(it.name), it.lastModified, it.size) }
                .sortedBy { it.id.value }
        }

    /**
     * Opens the document id remembered from the last listing, so reading a batch of listed photos makes no listing
     * queries. A full listing is the fallback for a photo not listed yet or gone since the listing.
     */
    override suspend fun readPhoto(id: PhotoId): ByteArray =
        withContext(ioContext) {
            if (isServiceFileName(id.value)) throw PhotoNotFoundException(id)
            documentIds[id.value]?.let { cached ->
                resolver.readOrNull(documentUri(cached))?.let { return@withContext it }
            }
            val document = children().firstOrNull { it.name == id.value } ?: throw PhotoNotFoundException(id)
            resolver.readOrNull(documentUri(document.id))
                ?: throw if (rootExists()) PhotoNotFoundException(id) else unavailable(null)
        }

    /** Creates [dataDir] if needed. Throws like [dataDir], or [StorageUnavailableException] if creation fails. */
    suspend fun ensureDataDir(): File =
        withContext(ioContext) {
            if (!dataDir.isDirectory && !dataDir.mkdirs()) throw StorageUnavailableException("Cannot create $dataDir")
            dataDir
        }

    /** Deletes [dataDir] with the face index and print lists, e.g. to rebuild an unreadable index. Photos stay. */
    suspend fun deleteDataDir() {
        withContext(ioContext) {
            if (dataDir.exists() && !dataDir.deleteRecursively()) {
                throw StorageUnavailableException("Cannot delete $dataDir")
            }
        }
    }

    private fun resolveDataDir(): File {
        val storageManager = appContext.getSystemService(StorageManager::class.java)
        val filesDir =
            appContext.getExternalFilesDirs(null).filterNotNull().firstOrNull { dir ->
                storageManager.getStorageVolume(dir)?.let { it.isRemovable && it.uuid == volumeUuid } == true
            }
        if (filesDir == null) {
            // getExternalFilesDirs leaves out transient volumes (USB drives): there is no app folder for the index.
            val mounted =
                storageManager.storageVolumes.any { it.uuid == volumeUuid && it.state == Environment.MEDIA_MOUNTED }
            throw if (mounted) {
                UnsupportedFolderException("USB drives are not supported: pick a folder on a memory card")
            } else {
                StorageUnavailableException("Storage $volumeUuid is not mounted")
            }
        }
        return File(filesDir, "folders/${folderDataDirName(folderPath)}")
    }

    private fun rootExists(): Boolean =
        runCatching {
            resolver.query(documentUri(rootId), arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
                it.moveToFirst()
            } == true
        }.getOrDefault(false)

    /** Lists the folder and remembers each file's document id for [readPhoto]. */
    private fun children(): List<Child> {
        childQueries.incrementAndGet()
        val cursor = queryChildren() ?: throw unavailable(null)
        return cursor.use { it.toChildren() }.also { list -> documentIds = list.associate { it.name to it.id } }
    }

    private fun queryChildren(): Cursor? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        return try {
            resolver.query(uri, CHILD_COLUMNS, null, null, null)
        } catch (e: IllegalArgumentException) {
            // ExternalStorageProvider throws this for a missing volume or folder.
            throw unavailable(e)
        } catch (e: SecurityException) {
            // The persisted grant was released.
            throw unavailable(e)
        }
    }

    private fun documentUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    private fun unavailable(cause: Throwable?) = StorageUnavailableException("Photo folder is not available", cause)

    private companion object {
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        const val PRIMARY_VOLUME = "primary"

        val PHOTO_MIME_TYPES = setOf("image/jpeg", "image/heic", "image/heif")

        val CHILD_COLUMNS =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_LAST_MODIFIED,
                Document.COLUMN_SIZE,
            )
    }
}

/**
 * Bytes of the document, or null if it cannot be opened. ExternalStorageProvider reports a deleted file and a missing
 * volume alike (`FileNotFoundException`, or `IllegalArgumentException` from its tree check), so the caller tells
 * them apart by listing the folder.
 */
private fun ContentResolver.readOrNull(uri: Uri): ByteArray? =
    try {
        openInputStream(uri)?.use { it.readBytes() }
    } catch (_: FileNotFoundException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }

private class Child(
    val id: String,
    val name: String,
    val mimeType: String,
    val lastModified: Long,
    val size: Long,
)

private fun Cursor.toChildren(): List<Child> {
    val id = getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
    val name = getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
    val mimeType = getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
    val lastModified = getColumnIndexOrThrow(Document.COLUMN_LAST_MODIFIED)
    val size = getColumnIndexOrThrow(Document.COLUMN_SIZE)
    val result = ArrayList<Child>(count)
    while (moveToNext()) {
        result +=
            Child(
                id = getString(id),
                name = getString(name),
                mimeType = getString(mimeType),
                lastModified = if (isNull(lastModified)) 0L else getLong(lastModified),
                size = if (isNull(size)) 0L else getLong(size),
            )
    }
    return result
}

private val MEDIA_ACTIONS =
    listOf(
        Intent.ACTION_MEDIA_MOUNTED,
        Intent.ACTION_MEDIA_EJECT,
        Intent.ACTION_MEDIA_UNMOUNTED,
        Intent.ACTION_MEDIA_REMOVED,
        Intent.ACTION_MEDIA_BAD_REMOVAL,
    )

private fun Context.registerMediaReceiver(receiver: BroadcastReceiver) {
    val filter =
        IntentFilter().apply {
            MEDIA_ACTIONS.forEach(::addAction)
            addDataScheme("file")
        }
    // System broadcasts still reach a not-exported receiver.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        registerReceiver(receiver, filter)
    }
}
