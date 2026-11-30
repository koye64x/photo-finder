package app.photofinder.tools.labeling

import java.text.Normalizer

/** A person of the source catalog: [characters] are role names that captions may use instead of the actor's name. */
data class CatalogPerson(
    val name: String,
    val characters: List<String> = emptyList(),
)

/** One entry of the event photo catalog: field name ("Исходная подпись", "Источник"…) to value. */
class CatalogEntry(
    val file: String,
    val fields: Map<String, String>,
)

/**
 * Parsers for the text catalog the reference set was collected with (people_list.txt, people_info.txt,
 * sources.csv) and caption matching. Names come from source captions, never from face recognition.
 */
object Catalog {
    private const val CHARACTER_MARKER = "персонажа из каталога:"
    private const val NAME_SEPARATOR = " — "
    private const val MIN_SPACELESS_MATCH = 5

    /** Caption fields that name people on the photo; group background notes are deliberately not used. */
    val NAMING_FIELDS = listOf("Исходная подпись", "Люди / статус сведений")

    /** Lines like `020. Christopher Livingston — Актёр, исполнитель персонажа из каталога: Wayne Williams`. */
    fun parsePeopleList(lines: List<String>): List<CatalogPerson> =
        lines
            .map { it.removePrefix(BOM).trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val body = line.replace(Regex("^\\d+\\.\\s*"), "")
                val name = body.substringBefore(NAME_SEPARATOR).trim()
                val note = body.substringAfter(NAME_SEPARATOR, "")
                val characters =
                    if (CHARACTER_MARKER in note) listOf(note.substringAfter(CHARACTER_MARKER).trim()) else emptyList()
                CatalogPerson(name, characters)
            }

    /** Blocks starting with `ФАЙЛ: <name>` and holding `Field: value` lines. */
    fun parseEntries(text: String): List<CatalogEntry> {
        val entries = mutableListOf<CatalogEntry>()
        var file: String? = null
        var fields = mutableMapOf<String, String>()
        for (raw in text.removePrefix(BOM).lines()) {
            val line = raw.trim()
            val key = line.substringBefore(':', "")
            when {
                key == "ФАЙЛ" -> {
                    file?.let { entries += CatalogEntry(it, fields) }
                    file = line.substringAfter(':').trim()
                    fields = mutableMapOf()
                }

                file != null && key.isNotEmpty() && key.length <= MAX_KEY_LENGTH -> {
                    fields[key] = line.substringAfter(':').trim()
                }
            }
        }
        file?.let { entries += CatalogEntry(it, fields) }
        return entries
    }

    /** Minimal RFC 4180 reader: quoted fields, doubled quotes, commas inside quotes. First row is the header. */
    fun parseCsv(text: String): List<Map<String, String>> {
        val rows = CsvParser(text.removePrefix(BOM)).rows()
        val header = rows.firstOrNull() ?: return emptyList()
        return rows.drop(1).map { values -> header.indices.associate { header[it] to values.getOrElse(it) { "" } } }
    }

    /**
     * People named in the caption fields of [entry]. A caption is split into comma-separated phrases; a person
     * matches when their name or role appears as whole words in a phrase, ignoring case, accents and hyphens, or
     * equals a phrase without spaces ("Jungkook" = "Jung Kook").
     */
    fun namedPeople(
        entry: CatalogEntry,
        people: List<CatalogPerson>,
    ): Set<String> {
        val phrases =
            NAMING_FIELDS
                .mapNotNull { entry.fields[it] }
                .flatMap { it.split(',', ';', '—', '(', ')') }
                .map(::normalize)
                .filter { it.isNotEmpty() }
        return people
            .filter { person ->
                (listOf(person.name) + person.characters).map(::normalize).any { alias ->
                    phrases.any { phrase -> matches(phrase, alias) }
                }
            }.map { it.name }
            .toSet()
    }

    private fun matches(
        phrase: String,
        alias: String,
    ): Boolean {
        val spaceless = alias.replace(" ", "")
        return alias.isNotEmpty() &&
            (
                " $alias " in " $phrase " ||
                    (spaceless.length >= MIN_SPACELESS_MATCH && phrase.replace(" ", "") == spaceless)
            )
    }

    /** Lowercase, accents removed, everything but letters and digits turned into single spaces. */
    fun normalize(text: String): String =
        Normalizer
            .normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private const val MAX_KEY_LENGTH = 40
}

/** Character-level CSV state machine behind [Catalog.parseCsv]; rows that are entirely empty are dropped. */
private class CsvParser(
    private val src: String,
) {
    private val rows = mutableListOf<List<String>>()
    private var row = mutableListOf<String>()
    private val cell = StringBuilder()
    private var quoted = false

    fun rows(): List<List<String>> {
        var i = 0
        while (i < src.length) {
            i += step(i)
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    /** Consumes the character at [i] (and its pair for "" and \r\n); returns how many characters were used. */
    private fun step(i: Int): Int {
        val c = src[i]
        val next = src.getOrNull(i + 1)
        return if (quoted) quotedStep(c, next) else plainStep(c, next)
    }

    private fun quotedStep(
        c: Char,
        next: Char?,
    ): Int =
        when {
            c == '"' && next == '"' -> 2.also { cell.append('"') }
            c == '"' -> 1.also { quoted = false }
            else -> 1.also { cell.append(c) }
        }

    private fun plainStep(
        c: Char,
        next: Char?,
    ): Int =
        when {
            c == '"' -> 1.also { quoted = true }
            c == ',' -> 1.also { endCell() }
            c == CR && next == LF -> 2.also { endRow() }
            c == LF || c == CR -> 1.also { endRow() }
            else -> 1.also { cell.append(c) }
        }

    private fun endCell() {
        row += cell.toString()
        cell.clear()
    }

    private fun endRow() {
        endCell()
        if (row.any { it.isNotEmpty() }) rows += row
        row = mutableListOf()
    }
}

private const val CR = '\r'
private const val LF = '\n'

/** Byte order mark that Windows tools put at the start of UTF-8 text files. */
private val BOM = Char(0xFEFF).toString()
