plugins {
    id("photofinder.kmp.library")
}

kotlin {
    // androidMain exists only when the Android SDK is present (see settings.gradle.kts).
    sourceSets.findByName("androidMain")?.dependencies {
        implementation(libs.androidx.camera.camera2)
        implementation(libs.androidx.camera.lifecycle)
    }
    sourceSets.findByName("androidDeviceTest")?.dependencies {
        // CameraX alone resolves lifecycle 2.0, older than the app's.
        implementation(libs.androidx.lifecycle.runtime)
    }
}
