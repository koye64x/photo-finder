plugins {
    id("photofinder.kmp.library")
}

// Models for DeviceBenchmarkTest. AuraFace (250 MB) is pushed with adb instead, see docs/device-benchmark.md.
val deviceTestModels =
    tasks.register<Sync>("deviceTestModels") {
        from(rootProject.layout.projectDirectory.dir("models")) {
            include("yunet_2023mar.onnx", "sface_2021dec.onnx")
        }
        into(layout.buildDirectory.dir("deviceTestModels"))
    }

kotlin {
    sourceSets.commonMain.dependencies {
        api(projects.core.ml)
        api(projects.core.db)
        api(projects.core.storage)
    }
    // Exists only when the Android SDK is present (see settings.gradle.kts).
    sourceSets.findByName("androidDeviceTest")?.apply {
        resources.srcDir(deviceTestModels)
        // Real SAF folder on a removable volume, shared with :core:storage device tests.
        kotlin.srcDir("../../core/storage/src/androidTestSupport/kotlin")
        dependencies {
            implementation(libs.androidx.test.uiautomator)
        }
    }
}
