package app.photofinder.tools.labeling

import app.photofinder.core.ml.AnalyzedFace
import java.io.File

private const val LFS_POINTER_MAX_SIZE = 1024L
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png")

/** JPEG and PNG files directly in this folder, sorted by name (what the accuracy test reads). */
internal fun File.images(): List<File> =
    listFiles { f -> f.isFile && f.extension.lowercase() in IMAGE_EXTENSIONS }.orEmpty().sortedBy { it.name }

/** Per-person subfolders of guest-camera/, hidden folders excluded. */
internal fun File.personDirs(): List<File> =
    listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name }

/** A real model file rather than a Git LFS pointer. */
internal fun File.isModel(): Boolean = length() > LFS_POINTER_MAX_SIZE

internal fun List<AnalyzedFace>.largest(): AnalyzedFace? = maxByOrNull { it.box.width * it.box.height }

/** "photo,person" rows grouped by photo; a missing file means no labels. */
internal fun readLabels(file: File): Map<String, Set<String>> =
    if (!file.isFile) {
        emptyMap()
    } else {
        file
            .readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { line -> line.split(',').map { it.trim() } }
            .groupBy({ it[0] }, { it[1] })
            .mapValues { it.value.toSet() }
    }

/** Writes photo-to-people pairs as "photo,person" CSV, sorted. */
internal fun pairsCsv(pairs: Map<String, Set<String>>): String =
    (listOf("photo,person") + pairs.toSortedMap().flatMap { (photo, ps) -> ps.sorted().map { "$photo,$it" } })
        .joinToString("\n", postfix = "\n")
