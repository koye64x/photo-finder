package app.photofinder.feature.indexing

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager

/** Test-only: keeps the benchmark in the foreground with the screen on, like the app while it indexes. */
class KeepScreenOnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
