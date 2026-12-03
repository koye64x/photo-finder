package app.photofinder.core.storage

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import java.util.concurrent.CountDownLatch

/** Test-only: opens the system folder picker and hands its result to [SafTestVolume]. Declared in the test manifest. */
class FolderPickerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val picker =
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(intent.getStringExtra(EXTRA_INITIAL)))
            @Suppress("DEPRECATION") // A plain Activity keeps the test APK free of androidx.activity.
            startActivityForResult(picker, REQUEST)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        // The grant from the picker is temporary and dies with this activity: persist it right here, as the app must.
        result = data?.data?.also { FolderGrants(this).persist(it) }
        done.countDown()
        finish()
    }

    companion object {
        const val EXTRA_INITIAL = "initial"
        private const val REQUEST = 1

        @Volatile var result: Uri? = null
        var done = CountDownLatch(1)
    }
}
