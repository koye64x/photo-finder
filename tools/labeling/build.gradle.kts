import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    id("photofinder.lint")
}

// Developer tool for drafting the reference set labels in testdata/ (docs/testdata.md). Not part of the app.
kotlin {
    compilerOptions {
        jvmTarget.set(
            JvmTarget.fromTarget(
                libs.versions.jvm.target
                    .get(),
            ),
        )
    }
}

java {
    sourceCompatibility =
        JavaVersion.toVersion(
            libs.versions.jvm.target
                .get(),
        )
    targetCompatibility =
        JavaVersion.toVersion(
            libs.versions.jvm.target
                .get(),
        )
}

dependencies {
    implementation(projects.core.ml)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test)
}

application {
    mainClass = "app.photofinder.tools.labeling.MainKt"
}

tasks.named<JavaExec>("run") {
    // Paths testdata/ and models/ are resolved from the project root.
    workingDir = rootDir
}

tasks.test {
    useJUnitPlatform()
}
