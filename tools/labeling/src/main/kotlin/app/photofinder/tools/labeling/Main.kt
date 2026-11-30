package app.photofinder.tools.labeling

import app.photofinder.core.ml.AnalyzedFace
import app.photofinder.core.ml.AnalyzerConfig
import app.photofinder.core.ml.EmbedderSpec
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.ImageIoPhotoDecoder
import app.photofinder.core.ml.ModelFaceEmbedder
import app.photofinder.core.ml.OrtInferenceSession
import app.photofinder.core.ml.YuNetDetector
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.system.exitProcess

/**
 * Drafts the reference set labels (docs/testdata.md) with the project's own pipeline, for manual review:
 *
 * - `selfies`: groups the flat guest-camera/ selfies by person and writes a review page;
 * - `apply-selfies <csv>`: moves the selfies into guest-camera/<person>/ as listed in the reviewed CSV;
 * - `events`: proposes who is on each event photo and writes a review page that exports labels.csv;
 * - `import-catalog <dir>`: imports the collector's catalog of public photos (see [CatalogImport]).
 *
 * Review pages go to testdata/.labeling/ and reference the photos in place: no face crops or embeddings are
 * written to disk or printed.
 */
fun main(args: Array<String>) {
    val options =
        try {
            Options.parse(args.toList())
        } catch (e: IllegalArgumentException) {
            System.err.println(e.message)
            System.err.println(USAGE)
            exitProcess(2)
        }
    val tool = LabelingTool(File(".").canonicalFile, options)
    try {
        runBlocking {
            when (options.command) {
                "selfies" -> {
                    tool.selfies()
                }

                "apply-selfies" -> {
                    tool.applySelfies(File(options.argument ?: error("apply-selfies needs a CSV path")))
                }

                "events" -> {
                    tool.events()
                }

                "auto-labels" -> {
                    tool.autoLabels()
                }

                "import-catalog" -> {
                    CatalogImport(
                        File("testdata").canonicalFile,
                        File(options.argument ?: error("import-catalog needs the catalog folder")),
                    ).run()
                }

                else -> {
                    throw IllegalArgumentException("Unknown command ${options.command}")
                }
            }
        }
    } catch (e: IllegalStateException) {
        System.err.println("Error: ${e.message}")
        exitProcess(1)
    }
}

private val USAGE =
    """
    Usage: ./gradlew :tools:labeling:run --args="<command> [options]"
      selfies                 group guest-camera/*.jpg by person -> testdata/.labeling/selfies.html
      apply-selfies <csv>     move selfies into guest-camera/<person>/ as listed in the reviewed selfies.csv
      events                  propose labels for event-photos/ -> testdata/.labeling/events.html
      auto-labels             write labels.csv from faces where the model and the caption agree,
                              other possible appearances to labels-unverified.csv (not scored)
      import-catalog <dir>    import a collector catalog (people_list.txt, sources.csv, people_info.txt):
                              people.csv, guest-camera/<code>/, caption-hints.csv, SOURCES.md
    Options:
      --model auraface|sface  embedding model (default: auraface if present in models/, else sface)
      --cluster <cos>         selfies: merge threshold of the groups
      --sure <cos>            events: pre-filled as a reliable match
      --maybe <cos>           events: pre-filled but flagged for checking
    """.trimIndent()

/** Embedding model and its starting thresholds; the review page shows scores, so these only shape the draft. */
enum class Model(
    val file: String,
    val spec: EmbedderSpec,
    val sure: Float,
    val maybe: Float,
    val cluster: Float,
) {
    AURAFACE("auraface_v1_glintr100.onnx", EmbedderSpec.AURAFACE, sure = 0.45f, maybe = 0.25f, cluster = 0.40f),
    SFACE("sface_2021dec.onnx", EmbedderSpec.SFACE, sure = 0.50f, maybe = 0.30f, cluster = 0.45f),
}

class Options(
    val command: String,
    val argument: String?,
    val model: Model?,
    val sure: Float?,
    val maybe: Float?,
    val cluster: Float?,
) {
    companion object {
        fun parse(args: List<String>): Options {
            require(args.isNotEmpty()) { "No command given" }
            val values = mutableMapOf<String, String>()
            val positional = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                val arg = args[i]
                if (arg.startsWith("--")) {
                    require(i + 1 < args.size) { "Missing value for $arg" }
                    values[arg.removePrefix("--")] = args[i + 1]
                    i += 2
                } else {
                    positional += arg
                    i++
                }
            }
            val unknown = values.keys - setOf("model", "sure", "maybe", "cluster")
            require(unknown.isEmpty()) { "Unknown options: $unknown" }
            return Options(
                command = positional.first(),
                argument = positional.getOrNull(1),
                model =
                    values["model"]?.let { name ->
                        Model.entries.first { it.name.equals(name, ignoreCase = true) }
                    },
                sure = values["sure"]?.toFloat(),
                maybe = values["maybe"]?.toFloat(),
                cluster = values["cluster"]?.toFloat(),
            )
        }
    }
}

private class LabelingTool(
    root: File,
    private val options: Options,
) {
    private val testdata = root.resolve("testdata")
    private val models = root.resolve("models")
    private val guestCamera = testdata.resolve("guest-camera")
    private val eventPhotos = testdata.resolve("event-photos")
    private val output = testdata.resolve(".labeling")

    private val model: Model by lazy {
        val chosen = options.model ?: Model.entries.first { models.resolve(it.file).isModel() }
        check(models.resolve(chosen.file).isModel()) { "models/${chosen.file} is missing or an LFS pointer" }
        println("Model: ${chosen.spec.name}")
        chosen
    }

    suspend fun selfies() {
        val selfies = guestCamera.images()
        check(selfies.isNotEmpty()) { "No selfies directly in ${guestCamera.path}: nothing to group" }
        val faces = mutableListOf<Pair<File, AnalyzedFace>>()
        val noFace = mutableListOf<File>()
        withAnalyzer(AnalyzerConfig()) { analyzer ->
            selfies.forEachIndexed { i, selfie ->
                progress("Selfies", i, selfies.size)
                val face = analyzer.analyzePhoto(selfie.readBytes()).largest()
                if (face == null) noFace += selfie else faces += selfie to face
            }
        }
        val embeddings = faces.map { it.second.embedding }
        println("Nearest-neighbour cosine, quantiles 10/25/50/75/90%: ${nearestNeighbourQuantiles(embeddings)}")
        val clusters = clusterFaces(embeddings, options.cluster ?: model.cluster)
        val existing = guestCamera.personDirs().map { it.name }
        val codes = PersonCodes(existing, width = (clusters.size + existing.size).toString().length.coerceAtLeast(2))
        val groups =
            clusters.map { cluster ->
                SelfieGroup(codes.next(), cluster.map { SelfieItem(faces[it].first.name, faces[it].second.box) })
            }
        val page = ReviewPages.selfies(groups, noFace.map { SelfieItem(it.name, null) }, "../guest-camera/")
        val file = write("selfies.html", page)
        println("${selfies.size} selfies: ${groups.size} groups, ${noFace.size} without a detected face")
        println("Review: ${file.path}")
    }

    fun applySelfies(csv: File) {
        check(csv.isFile) { "No such file: ${csv.path}" }
        val moves =
            csv
                .readLines()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line -> line.split(',').map { it.trim() }.let { it[0] to it.getOrElse(1) { "" } } }
                .filter { (_, person) -> person !in SKIP_CODES }
        val moved = moveSelfies(guestCamera, moves)
        println("Moved $moved selfies into ${guestCamera.path}/<person>/")
        println("Next: ./gradlew :tools:labeling:run --args=\"events\"")
    }

    suspend fun events() {
        val labeled = readLabels(testdata.resolve(LABELS))
        val (portraits, pages) = draftEvents(labeled)
        val page = ReviewPages.events(portraits, pages, "../event-photos/", "../guest-camera/")
        val file = write("events.html", page)
        val byConfidence = pages.flatMap { it.faces }.groupingBy { it.assignment.confidence }.eachCount()
        println("${pages.size} photos, faces: $byConfidence, already labeled photos: ${labeled.size}")
        println("Review: ${file.path}")
    }

    /** Writes labels.csv (model and caption agree) and labels-unverified.csv (possible, not confirmed). */
    suspend fun autoLabels() {
        val labelsFile = testdata.resolve(LABELS)
        check(readLabels(labelsFile).isEmpty()) { "${labelsFile.path} already has labels: move it away first" }
        val (_, pages) = draftEvents(emptyMap())
        val auto = autoLabels(pages)
        labelsFile.writeText(pairsCsv(auto.confirmed))
        testdata.resolve(UNVERIFIED).writeText(pairsCsv(auto.unverified))
        val people =
            auto.confirmed.values
                .flatten()
                .toSet()
        println(
            "Confirmed: ${auto.confirmed.values.sumOf { it.size }} pairs on ${auto.confirmed.size} photos, " +
                "${people.size} people -> $LABELS",
        )
        println("Unverified: ${auto.unverified.values.sumOf { it.size }} pairs -> $UNVERIFIED (not scored)")
    }

    private suspend fun draftEvents(labeled: Map<String, Set<String>>): Pair<List<PersonInfo>, List<EventPhoto>> {
        val people = guestCamera.personDirs()
        check(people.isNotEmpty()) { "No guest-camera/<person>/ folders yet: run selfies and apply-selfies first" }
        val photos = eventPhotos.images()
        check(photos.isNotEmpty()) { "No photos in ${eventPhotos.path}" }
        val thresholds =
            AssignThresholds(sure = options.sure ?: model.sure, maybe = options.maybe ?: model.maybe)

        val names = ReferenceFiles.readPeople(testdata)
        val hints = ReferenceFiles.readHints(testdata)

        // Queries as in AccuracyTest: the largest face of each selfie, averaged per person.
        val queries = mutableMapOf<String, FaceEmbedding>()
        val portraits = mutableListOf<PersonInfo>()
        withAnalyzer(AnalyzerConfig()) { analyzer ->
            for (dir in people) {
                val faces =
                    dir.images().mapNotNull { file ->
                        analyzer.analyzePhoto(file.readBytes()).largest()?.let {
                            file to
                                it
                        }
                    }
                if (faces.isEmpty()) {
                    println("Warning: no face in any selfie of ${dir.name}")
                    continue
                }
                queries[dir.name] = FaceEmbedding.average(faces.map { it.second.embedding })
                val (file, face) = faces.first()
                portraits += PersonInfo(dir.name, names[dir.name].orEmpty(), "${dir.name}/${file.name}", face.box)
            }
        }
        // Larger input and no size filter than the app uses: labels should list small faces too.
        val pages = mutableListOf<EventPhoto>()
        withAnalyzer(AnalyzerConfig(maxSide = LABELING_MAX_SIDE, minFaceSize = LABELING_MIN_FACE)) { analyzer ->
            photos.forEachIndexed { i, photo ->
                progress("Event photos", i, photos.size)
                val faces = analyzer.analyzePhoto(photo.readBytes())
                val photoHints = hints[photo.name].orEmpty()
                val proposed =
                    applyCaptionHints(assignFaces(faces.map { it.embedding }, queries, thresholds), photoHints)
                val existing = labeled[photo.name]
                val reconciled = if (existing == null) proposed else reconcileWithLabels(proposed, existing)
                val extra = existing.orEmpty() - reconciled.mapNotNull { it.person }.toSet()
                val reviewFaces = faces.zip(reconciled) { face, assignment -> EventFace(face.box, assignment) }
                pages +=
                    EventPhoto(
                        photo.name,
                        reviewFaces,
                        extra.sorted(),
                        reviewed = existing != null,
                        hints = photoHints.sorted(),
                    )
            }
        }
        return portraits to pages
    }

    private suspend fun withAnalyzer(
        config: AnalyzerConfig,
        block: suspend (FaceAnalyzer) -> Unit,
    ) {
        OrtInferenceSession.fromFile(models.resolve(DETECTOR).path).use { detector ->
            OrtInferenceSession.fromFile(models.resolve(model.file).path).use { embedder ->
                block(
                    FaceAnalyzer(
                        ImageIoPhotoDecoder(),
                        YuNetDetector(detector),
                        ModelFaceEmbedder(embedder, model.spec),
                        config,
                    ),
                )
            }
        }
    }

    private fun write(
        name: String,
        content: String,
    ): File {
        output.mkdirs()
        return output.resolve(name).apply { writeText(content) }
    }

    private fun progress(
        label: String,
        index: Int,
        total: Int,
    ) {
        if (index % PROGRESS_STEP == 0 || index == total - 1) println("$label: ${index + 1}/$total")
    }

    private companion object {
        const val DETECTOR = "yunet_2023mar.onnx"
        const val LABELS = "labels.csv"
        const val UNVERIFIED = "labels-unverified.csv"
        const val LABELING_MAX_SIDE = 2048
        const val LABELING_MIN_FACE = 0f
        const val PROGRESS_STEP = 10
        val SKIP_CODES = setOf("", "-")
    }
}

/**
 * Sequential person codes p01, p02… that skip codes already used by guest-camera/ folders. Zero-padded to [width]
 * so they sort in order.
 */
class PersonCodes(
    existing: Collection<String>,
    private val width: Int = 2,
) {
    private val used = existing.toMutableSet()
    private var counter = 0

    fun next(): String {
        var code: String
        do {
            counter++
            code = "p" + counter.toString().padStart(width, '0')
        } while (code in used)
        used += code
        return code
    }
}
