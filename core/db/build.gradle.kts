plugins {
    id("photofinder.kmp.library")
    alias(libs.plugins.sqldelight)
}

kotlin {
    sourceSets.commonMain.dependencies {
        api(projects.core.ml)
        api(projects.core.storage)
        api(libs.sqldelight.runtime)
    }
    sourceSets.jvmMain.dependencies {
        implementation(libs.sqldelight.sqlite.driver)
        implementation(libs.sqlite.jdbc.crypt)
    }
    // A face index file written on JVM and its expected content: JVM and Android tests both read it,
    // so the on-disk format is checked across platforms (see fixtures/README.md).
    sourceSets.jvmTest {
        kotlin.srcDir("src/fixtureTest/kotlin")
        resources.srcDir("fixtures")
    }

    // androidMain exists only when the Android SDK is present (see settings.gradle.kts).
    sourceSets.findByName("androidMain")?.dependencies {
        implementation(libs.sqldelight.android.driver)
        implementation(libs.sqlcipher.android)
    }
    sourceSets.findByName("androidDeviceTest")?.apply {
        kotlin.srcDir("src/fixtureTest/kotlin")
        resources.srcDir("fixtures")
        // Real SAF folder on a removable volume, shared with :core:storage device tests.
        kotlin.srcDir("../storage/src/androidTestSupport/kotlin")
        dependencies {
            implementation(libs.androidx.test.uiautomator)
        }
    }
}

// sqlite-driver brings org.xerial:sqlite-jdbc; the SQLCipher-capable fork replaces it (both ship org.sqlite).
configurations.matching { it.name.startsWith("jvm") }.configureEach {
    exclude(group = "org.xerial", module = "sqlite-jdbc")
}

sqldelight {
    databases {
        create("FaceIndexDatabase") {
            packageName.set("app.photofinder.core.db")
        }
    }
}
