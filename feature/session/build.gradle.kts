plugins {
    id("photofinder.kmp.library")
}

kotlin {
    sourceSets.commonMain.dependencies {
        api(projects.core.ml)
        api(projects.core.db)
        api(projects.core.camera)
    }
}

// AccuracyTest reads the reference set and the models from outside the module: declare them as inputs, so replacing
// either reruns the test instead of reusing a cached result, and the accuracy report as an output.
tasks.named<Test>("jvmTest") {
    inputs
        .files(
            fileTree(layout.settingsDirectory.dir("testdata")) { exclude(".git/**") },
            fileTree(layout.settingsDirectory.dir("models")) { include("*.onnx") },
        ).withPropertyName("referenceSetAndModels")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("requireTestdata", providers.environmentVariable("PHOTOFINDER_REQUIRE_TESTDATA").orElse(""))
    outputs.dir(layout.buildDirectory.dir("reports/accuracy")).withPropertyName("accuracyReports")
}
