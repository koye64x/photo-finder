plugins {
    id("photofinder.kmp.library")
}

kotlin {
    // Device-test helpers for a real SAF folder on a removable volume (picked through the system folder picker);
    // :core:db's device tests use them too.
    sourceSets.findByName("androidDeviceTest")?.apply {
        kotlin.srcDir("src/androidTestSupport/kotlin")
        dependencies {
            implementation(libs.androidx.test.uiautomator)
        }
    }
}
