import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** KMP library + Compose Multiplatform UI. Apply instead of `photofinder.kmp.library` in UI modules. */
class KmpComposeConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(KmpLibraryConventionPlugin::class.java)
        pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
        pluginManager.apply("org.jetbrains.compose")

        extensions.configure<KotlinMultiplatformExtension> {
            sourceSets.getByName("commonMain").dependencies {
                implementation(libs.library("compose-runtime"))
                implementation(libs.library("compose-foundation"))
                implementation(libs.library("compose-ui"))
                implementation(libs.library("compose-material3"))
                implementation(libs.library("compose-ui-tooling-preview"))
            }
        }

        // Compose Multiplatform 1.12.2 registers this task for the KMP androidDeviceTest component but never wires
        // its outputDirectory, so `connectedAndroidTest` fails validation. UI modules have no device tests yet;
        // remove this once Compose wires the task or a UI module gets device tests that need Compose resources.
        tasks
            .matching { it.name == "copyAndroidDeviceTestComposeResourcesToAndroidAssets" }
            .configureEach { enabled = false }
    }
}
