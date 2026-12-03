package app.photofinder.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Access to photo folders across restarts. The system keeps persisted SAF grants itself, so the app stores neither
 * the folder path nor anything else in internal storage to reopen the folder.
 */
class FolderGrants(
    context: Context,
) {
    private val resolver = context.applicationContext.contentResolver

    /** Call with the tree URI returned by `ACTION_OPEN_DOCUMENT_TREE` (ActivityResultContracts.OpenDocumentTree). */
    fun persist(treeUri: Uri) {
        resolver.takePersistableUriPermission(treeUri, READ_WRITE)
    }

    /** Folders the app can still read and write, most recently granted first. */
    fun persisted(): List<Uri> =
        resolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .sortedByDescending { it.persistedTime }
            .map { it.uri }

    /** Gives the folder back, e.g. when another folder is picked (the system limits persisted grants). */
    fun release(treeUri: Uri) {
        resolver.releasePersistableUriPermission(treeUri, READ_WRITE)
    }

    private companion object {
        const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
