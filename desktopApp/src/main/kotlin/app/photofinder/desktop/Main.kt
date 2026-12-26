package app.photofinder.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.photofinder.App
import app.photofinder.AppModel
import app.photofinder.FacePipeline
import app.photofinder.core.keys.JavaSecureRandomBytes
import app.photofinder.core.keys.SoftwareKeyWrapper
import app.photofinder.core.ml.ImageIoPhotoDecoder
import app.photofinder.core.ml.OrtInferenceSession
import app.photofinder.feature.folder.FolderController
import app.photofinder.feature.indexing.indexingParallelism
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.swing.JFileChooser

/**
 * Desktop shell for development. Arguments, both optional: the photo folder to open at start, and a JPEG or a
 * directory of JPEGs of one person to use as camera frames.
 */
fun main(args: Array<String>) {
    val folder = args.getOrNull(0)?.let(::File)
    val cameraImages = args.getOrNull(1)?.let(::File)
    application {
        val scope = rememberCoroutineScope()
        val model by produceState<AppModel?>(null) {
            value =
                createModel(scope, cameraImages).also { if (folder != null) it.openFolder(LocalFolderStorage(folder)) }
        }
        Window(
            onCloseRequest = ::exitApplication,
            title = "Фото по лицу",
            // Tablet-like landscape size
            state = rememberWindowState(width = 1280.dp, height = 800.dp),
        ) {
            App(
                model = model,
                onPickFolder = { pickDirectory()?.let { model?.openFolder(LocalFolderStorage(it)) } },
                onFindMyPhotos = { model?.startGuest() },
            )
        }
    }
}

private suspend fun createModel(
    scope: CoroutineScope,
    cameraImages: File?,
): AppModel {
    val decoder = ImageIoPhotoDecoder()
    val faces =
        withContext(Dispatchers.IO) {
            val models = checkNotNull(System.getProperty("photofinder.models")) { "Run with ./gradlew :desktopApp:run" }

            fun session(name: String) =
                OrtInferenceSession.fromFile(File(models, name).path, FacePipeline.MODEL_THREADS)
            val runtime = Runtime.getRuntime()
            FacePipeline.sface(
                decoder,
                detector = session(FacePipeline.DETECTOR_MODEL),
                embedder = session(FacePipeline.EMBEDDER_MODEL),
                parallelism = indexingParallelism(runtime.availableProcessors(), runtime.maxMemory()),
            )
        }
    val folders = FolderController(faces.space, SoftwareKeyWrapper(), JavaSecureRandomBytes(), scope)
    return AppModel(scope, folders, faces, ImageFrameSource(cameraImages, decoder))
}

private fun pickDirectory(): File? {
    val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}
