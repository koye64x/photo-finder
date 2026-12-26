plugins {
    id("photofinder.android.application")
}

/** Copies the prototype's models into the APK assets. AuraFace (250 MB, not in the repository) stays out. */
abstract class CopyModelsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val models: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun copy() {
        files.sync {
            from(models)
            into(outputDir)
        }
    }
}

val copyModels =
    tasks.register<CopyModelsTask>("copyModels") {
        val dir = rootProject.layout.projectDirectory.dir("models")
        models.from(dir.file("yunet_2023mar.onnx"), dir.file("sface_2021dec.onnx"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyModels, CopyModelsTask::outputDir)
    }
}

dependencies {
    implementation(projects.composeApp)
    implementation(libs.androidx.activity.compose)
}
