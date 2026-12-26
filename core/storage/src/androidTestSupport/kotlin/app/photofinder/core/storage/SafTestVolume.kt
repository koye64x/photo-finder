package app.photofinder.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * A real SAF folder on the removable volume for device tests. The folder is created by the shell and picked through
 * the system folder picker (driven by UiAutomator), exactly as an organizer would pick it, so the app gets the same
 * grant and the same ExternalStorageProvider descriptors as in production.
 *
 * On the emulator create the volume first: `adb shell sm set-virtual-disk true`, then
 * `adb shell sm partition <disk from sm list-disks> public`. [find] returns null when there is none.
 */
class SafTestVolume private constructor(
    private val context: Context,
    val uuid: String,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val resolver = context.contentResolver

    // Resolved while mounted: an unmounted volume is listed without its uuid.
    private val volumeId: String =
        shell("sm list-volumes public").lineSequence().first { it.contains(uuid) }.substringBefore(' ')

    /** Creates an empty folder [name] in the volume root and picks it in the system picker. Returns the tree URI. */
    fun pickNewFolder(name: String): Uri {
        shell("rm -rf /storage/$uuid/$name")
        shell("mkdir -p /storage/$uuid/$name")
        return pickFolder(name)
    }

    /** Picks the existing folder [path] (relative to the volume root) in the system picker without changing it. */
    fun pickFolder(path: String): Uri {
        FolderPickerActivity.result = null
        FolderPickerActivity.done = CountDownLatch(1)
        val initial = DocumentsContract.buildDocumentUri(AUTHORITY, "$uuid:$path")
        context.startActivity(
            Intent(context, FolderPickerActivity::class.java)
                .putExtra(FolderPickerActivity.EXTRA_INITIAL, initial.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val device = UiDevice.getInstance(instrumentation)
        clickWhenShown(device, USE_FOLDER)
        clickWhenShown(device, ALLOW)
        check(FolderPickerActivity.done.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "No picker result" }
        val tree = checkNotNull(FolderPickerActivity.result) { "Picker was cancelled" }
        // For a missing folder the picker opens another one.
        val picked = DocumentsContract.getTreeDocumentId(tree)
        check(picked == "$uuid:$path") { "Picked $picked instead of $uuid:$path: does the folder exist?" }
        return tree
    }

    private fun clickWhenShown(
        device: UiDevice,
        text: Pattern,
    ) {
        val button = device.wait(Until.findObject(By.text(text).clickable(true)), UI_TIMEOUT_MS)
        if (button == null) {
            val screen =
                java.io
                    .ByteArrayOutputStream()
                    .also { device.dumpWindowHierarchy(it) }
                    .toString()
            error("Folder picker did not show \"$text\". Screen:\n$screen")
        }
        button.click()
    }

    /** Empties the folder [name] in the volume root, keeping the folder (and the grant on it). */
    fun clearFolder(name: String) {
        shell("find /storage/$uuid/$name -mindepth 1 -delete")
    }

    /** Releases the grant on [tree] and removes the folder [name] from the volume root. */
    fun deleteFolder(
        name: String,
        tree: Uri,
    ) {
        FolderGrants(context).release(tree)
        shell("rm -rf /storage/$uuid/$name")
    }

    /** Deletes [file] in the folder [name] behind the app's back, as a file manager would. */
    fun deleteFile(
        name: String,
        file: String,
    ) {
        shell("rm /storage/$uuid/$name/$file")
    }

    fun writeFile(
        tree: Uri,
        name: String,
        mimeType: String,
        bytes: ByteArray,
    ) {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val uri = DocumentsContract.createDocument(resolver, parent, mimeType, name)!!
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
    }

    /** File names in [path] relative to the volume root (e.g. `photos/sub`), as the shell sees them. */
    fun list(path: String): List<String> =
        shell("ls -a /storage/$uuid/$path")
            .lines()
            .map { it.trim() }
            .filter {
                it.isNotEmpty() && it != "." &&
                    it != ".."
            }.sorted()

    /** Simulates pulling the card out (and back in) through the storage manager. */
    fun unmount() {
        shell("sm unmount $volumeId")
    }

    fun mount() {
        shell("sm mount $volumeId")
    }

    private fun shell(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
    }

    companion object {
        private const val AUTHORITY = "com.android.externalstorage.documents"
        private const val UI_TIMEOUT_MS = 10_000L

        // English and Russian system languages.
        private val USE_FOLDER = Pattern.compile("(?iu)use this folder|использовать эту папку")
        private val ALLOW = Pattern.compile("(?iu)allow|разрешить")

        fun find(context: Context): SafTestVolume? {
            val volume =
                context
                    .getSystemService(StorageManager::class.java)
                    .storageVolumes
                    .firstOrNull { it.isRemovable && it.uuid != null } ?: return null
            return SafTestVolume(context, volume.uuid!!)
        }
    }
}
