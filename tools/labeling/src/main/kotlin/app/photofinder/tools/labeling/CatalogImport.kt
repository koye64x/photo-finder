package app.photofinder.tools.labeling

import java.io.File

/** Reference set files written by [CatalogImport] and read by the `events` command. */
object ReferenceFiles {
    const val PEOPLE = "people.csv"
    const val CAPTION_HINTS = "caption-hints.csv"
    const val SOURCES = "SOURCES.md"

    /** people.csv: `code,name`. */
    fun readPeople(testdata: File): Map<String, String> =
        readCsv(testdata.resolve(PEOPLE)).associate { it.getValue("code") to it.getValue("name") }

    /** caption-hints.csv: `photo,person` for people named in a photo's source caption. */
    fun readHints(testdata: File): Map<String, Set<String>> =
        readCsv(testdata.resolve(CAPTION_HINTS))
            .groupBy({ it.getValue("photo") }, { it.getValue("person") })
            .mapValues { it.value.toSet() }

    private fun readCsv(file: File) = if (file.isFile) Catalog.parseCsv(file.readText()) else emptyList()
}

/**
 * Imports the collector's catalog (people_photos/people_list.txt, people_photos/sources.csv, photos/people_info.txt
 * under [catalog]) into [testdata]: person codes in people.csv, selfies moved into guest-camera/<code>/ by the
 * exact file-to-person list, caption hints for event photos and SOURCES.md. Identities come only from the
 * catalog's captions and source metadata, never from faces.
 */
class CatalogImport(
    private val testdata: File,
    private val catalog: File,
) {
    private val guestCamera = testdata.resolve("guest-camera")
    private val eventPhotos = testdata.resolve("event-photos")

    fun run() {
        val people = Catalog.parsePeopleList(catalog.resolve("people_photos/people_list.txt").readLines())
        val sources = Catalog.parseCsv(catalog.resolve("people_photos/sources.csv").readText())
        val portraits = sources.filter { it["Section"] == "portraits" }
        val entries = Catalog.parseEntries(catalog.resolve("photos/people_info.txt").readText())

        val codes = assignCodes(people.map { it.name } + portraits.map { it.getValue("People") })
        val moves = portraits.map { it.getValue("File") to codes.getValue(it.getValue("People")) }
        val moved = moveSelfies(guestCamera, moves)

        val eventFiles =
            eventPhotos
                .listFiles()
                .orEmpty()
                .map { it.name }
                .toSet()
        val known = entries.filter { it.file in eventFiles }
        val hints = known.associate { entry -> entry.file to Catalog.namedPeople(entry, people).map(codes::getValue) }
        testdata.resolve(ReferenceFiles.CAPTION_HINTS).writeText(
            csv(
                listOf("photo", "person"),
                hints.toSortedMap().flatMap { (file, ps) ->
                    ps.sorted().map { listOf(file, it) }
                },
            ),
        )
        testdata.resolve(ReferenceFiles.SOURCES).writeText(sourcesMarkdown(portraits, known, codes, hints))

        val unlisted = eventFiles.filter { name -> name.isImage() && entries.none { it.file == name } }
        println("People: ${codes.size} codes in ${ReferenceFiles.PEOPLE}; selfies moved: $moved of ${moves.size}")
        println("Event photos with caption hints: ${hints.count { it.value.isNotEmpty() }} of ${known.size}")
        if (unlisted.isNotEmpty()) println("Warning: event photos missing from the catalog: $unlisted")
    }

    /** Keeps codes from an existing people.csv; new names get the next free codes in alphabetical order. */
    private fun assignCodes(names: List<String>): Map<String, String> {
        val existing = ReferenceFiles.readPeople(testdata).entries.associate { (code, name) -> name to code }
        val fresh = names.distinct().filter { it !in existing }.sortedBy { it.lowercase() }
        val generator = PersonCodes(existing.values, width = CODE_WIDTH)
        val codes = existing + fresh.associateWith { generator.next() }
        testdata.resolve(ReferenceFiles.PEOPLE).writeText(
            csv(listOf("code", "name"), codes.entries.sortedBy { it.value }.map { listOf(it.value, it.key) }),
        )
        return codes
    }

    private fun sourcesMarkdown(
        portraits: List<Map<String, String>>,
        entries: List<CatalogEntry>,
        codes: Map<String, String>,
        hints: Map<String, List<String>>,
    ): String =
        buildString {
            appendLine("# Источники")
            appendLine()
            appendLine("Фотографии публичных людей из открытых источников (правила: `docs/testdata.md`).")
            appendLine("Файл сгенерирован командой `import-catalog` утилиты `:tools:labeling` из каталога сборщика;")
            appendLine("имена людей взяты из подписей и метаданных источников, распознавание лиц не выполнялось.")
            appendLine("Коды людей и имена — в `people.csv`.")
            appendLine()
            appendLine("## Селфи (`guest-camera/`)")
            appendLine()
            appendLine("| Файл | Человек | Автор | Лицензия | Источник |")
            appendLine("| --- | --- | --- | --- | --- |")
            for (row in portraits.sortedBy { codes[it.getValue("People")] }) {
                val person = row.getValue("People")
                appendRow(
                    "${codes[person]}/${row["File"]}",
                    "${codes[person]} $person",
                    row["Author"].orEmpty(),
                    row["License"].orEmpty(),
                    row["SourcePage"].orEmpty(),
                )
            }
            appendLine()
            appendLine("## Фото мероприятия (`event-photos/`)")
            appendLine()
            appendLine("Люди по подписи — только подсказка: подписи неполные, разметка — в `labels.csv`.")
            appendLine()
            appendLine("| Файл | Люди по подписи | Автор | Лицензия | Источник |")
            appendLine("| --- | --- | --- | --- | --- |")
            for (entry in entries.sortedBy { it.file }) {
                appendRow(
                    entry.file,
                    hints[entry.file].orEmpty().sorted().joinToString(" "),
                    entry.fields["Автор"].orEmpty(),
                    entry.fields["Лицензия по источнику"] ?: "не указана",
                    entry.fields["Источник"].orEmpty(),
                )
            }
        }

    private fun StringBuilder.appendRow(vararg cells: String) {
        appendLine(cells.joinToString(" | ", "| ", " |") { it.trim().replace("|", "\\|").replace('\n', ' ') })
    }

    private fun csv(
        header: List<String>,
        rows: List<List<String>>,
    ): String =
        (listOf(header) + rows).joinToString("\n", postfix = "\n") { row ->
            row.joinToString(",") { cell ->
                if (cell.any { it == ',' || it == '"' }) "\"" + cell.replace("\"", "\"\"") + "\"" else cell
            }
        }

    private fun String.isImage() = substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png")

    private companion object {
        const val CODE_WIDTH = 3
    }
}
