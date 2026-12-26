package app.photofinder

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.lifecycleScope
import app.photofinder.core.camera.CameraXFrameSource
import app.photofinder.core.keys.AndroidKeystoreKeyWrapper
import app.photofinder.core.keys.JavaSecureRandomBytes
import app.photofinder.core.ml.BitmapFactoryPhotoDecoder
import app.photofinder.core.ml.OrtInferenceSession
import app.photofinder.core.storage.UnsupportedFolderException
import app.photofinder.feature.folder.FolderController
import app.photofinder.feature.folder.SafFolders
import app.photofinder.feature.indexing.indexingParallelism
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android shell: builds [AppModel] on the Android adapters and handles the folder picker and the camera permission. */
class MainActivity : ComponentActivity() {
    private val folders by lazy { SafFolders(this) }

    // Results of the picker may arrive before the model is loaded (the process was killed meanwhile): they wait.
    private lateinit var model: Deferred<AppModel>

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) withModel { it.openPicked(uri) }
        }

    // Without the permission the session itself reports that the camera is unavailable.
    private val askForCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { withModel { it.startGuest() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        model = lifecycleScope.async { createModel() }
        val back =
            object : OnBackPressedCallback(enabled = false) {
                override fun handleOnBackPressed() = withModel { it.back() }
            }
        onBackPressedDispatcher.addCallback(this, back)
        withModel { ready ->
            ready.state.collect { state ->
                back.isEnabled = state.guest != null
                keepScreenOn(state.keepScreenOn)
            }
        }
        setContent {
            val ready by produceState<AppModel?>(null) { value = model.await() }
            App(
                model = ready,
                onPickFolder = { pickFolder.launch(null) },
                onFindMyPhotos = { askForCamera.launch(Manifest.permission.CAMERA) },
            )
        }
    }

    private fun withModel(block: suspend (AppModel) -> Unit) {
        lifecycleScope.launch { block(model.await()) }
    }

    private suspend fun createModel(): AppModel {
        val faces = FaceModels.get(this)
        // Keystore calls block, so the folder is opened off the main thread.
        val controller =
            FolderController(
                faces.space,
                AndroidKeystoreKeyWrapper(),
                JavaSecureRandomBytes(),
                lifecycleScope + Dispatchers.Default,
            )
        return AppModel(lifecycleScope, controller, faces, CameraXFrameSource(this, this)).also { model ->
            folders.last()?.let(model::openFolder)
        }
    }

    private fun AppModel.openPicked(uri: Uri) {
        try {
            openFolder(folders.picked(uri))
        } catch (_: UnsupportedFolderException) {
            rejectFolder()
        }
    }

    private fun keepScreenOn(on: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) window.addFlags(flag) else window.clearFlags(flag)
    }
}

/** ML models from the APK assets, loaded once per process and never closed: inference may outlive an activity. */
private object FaceModels {
    private val lock = Mutex()
    private var loaded: FacePipeline? = null

    suspend fun get(context: Context): FacePipeline =
        lock.withLock {
            loaded ?: withContext(Dispatchers.IO) { load(context.applicationContext) }.also { loaded = it }
        }

    private fun load(context: Context): FacePipeline {
        fun session(name: String) =
            OrtInferenceSession.fromBytes(
                context.assets.open(name).use { it.readBytes() },
                FacePipeline.MODEL_THREADS,
            )
        val runtime = Runtime.getRuntime()
        return FacePipeline.sface(
            BitmapFactoryPhotoDecoder(),
            detector = session(FacePipeline.DETECTOR_MODEL),
            embedder = session(FacePipeline.EMBEDDER_MODEL),
            parallelism = indexingParallelism(runtime.availableProcessors(), runtime.maxMemory()),
        )
    }
}
