plugins {
    id("photofinder.kmp.compose")
}

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    sourceSets.commonMain.dependencies {
        // api: the platform shells build AppModel from these modules' adapters.
        api(projects.feature.folder)
        api(projects.feature.indexing)
        api(projects.feature.session)
        implementation(projects.feature.print)
        implementation(projects.feature.share)
    }
    sourceSets.jvmTest.dependencies {
        // Skia binaries for image tests.
        implementation(compose.desktop.currentOs)
    }
}
