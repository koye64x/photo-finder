package app.photofinder.feature.indexing

import android.os.Bundle
import android.util.Log
import java.io.File
import java.util.Locale

private const val TAG = "DeviceBenchmark"
private const val WARMUP = 3
private const val RUNS = 9

/** Markdown report of the benchmark: numbers only, no photo names and no biometric data. */
internal class BenchmarkReport {
    private val text = StringBuilder()

    fun line(line: String = "") {
        text.appendLine(line)
    }

    fun section(title: String) {
        line()
        line("## $title")
        line()
    }

    /** To logcat, and to the directory Gradle copies to `build/outputs` (absent when run without Gradle). */
    fun publish(arguments: Bundle) {
        text.lines().forEach { Log.i(TAG, it) }
        arguments.getString("additionalTestOutputDir")?.let { dir ->
            File(dir).apply { mkdirs() }.resolve("device-benchmark.md").writeText(text.toString())
        }
    }
}

internal fun String.fmt(vararg values: Any): String = format(Locale.ROOT, *values)

internal suspend fun elapsedMs(block: suspend () -> Unit): Double {
    val start = System.nanoTime()
    block()
    return (System.nanoTime() - start) / StageTimes.NANOS_PER_MS
}

internal suspend fun medianMs(block: suspend () -> Unit): Double {
    repeat(WARMUP) { block() }
    return List(RUNS) { elapsedMs(block) }.sorted()[RUNS / 2]
}
