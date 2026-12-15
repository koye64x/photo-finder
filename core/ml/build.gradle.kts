plugins {
    id("photofinder.kmp.library")
}

// Models for device tests: only the prototype pair. AuraFace (250 MB) would bloat the test APK.
val deviceTestModels =
    tasks.register<Sync>("deviceTestModels") {
        from(rootProject.layout.projectDirectory.dir("models")) {
            include("yunet_2023mar.onnx", "sface_2021dec.onnx")
        }
        into(layout.buildDirectory.dir("deviceTestModels"))
    }

kotlin {
    sourceSets.jvmMain.dependencies {
        // Same runtime as Android (onnxruntime-android) and iOS; no ML Kit / Apple Vision (AGENTS.md, rule 5).
        implementation(libs.onnxruntime)
    }
    // Reference outputs written on the JVM; JVM and Android tests compare against them (MlParityFixture).
    sourceSets.jvmTest {
        kotlin.srcDir("src/fixtureTest/kotlin")
        resources.srcDir("fixtures")
    }

    // androidMain exists only when the Android SDK is present (see settings.gradle.kts).
    sourceSets.findByName("androidMain")?.dependencies {
        implementation(libs.onnxruntime.android)
    }
    sourceSets.findByName("androidDeviceTest")?.apply {
        kotlin.srcDir("src/fixtureTest/kotlin")
        resources.srcDir("fixtures")
        resources.srcDir(deviceTestModels)
    }
}
