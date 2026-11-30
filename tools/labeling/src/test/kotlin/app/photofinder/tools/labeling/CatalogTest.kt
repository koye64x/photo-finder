package app.photofinder.tools.labeling

import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogTest {
    private val people =
        listOf(
            CatalogPerson("Jung Kook"),
            CatalogPerson("V"),
            CatalogPerson("Rosé"),
            CatalogPerson("Lisa"),
            CatalogPerson("j-hope"),
            CatalogPerson("Clarke Peters", characters = listOf("Lester Freamon")),
            CatalogPerson("Jin"),
        )

    private fun entry(
        caption: String,
        status: String = "",
        background: String = "",
    ) = CatalogEntry(
        "a.jpg",
        mapOf("Исходная подпись" to caption, "Люди / статус сведений" to status, "Справочная информация" to background),
    )

    @Test
    fun parsesPeopleListWithRoles() {
        val parsed =
            Catalog.parsePeopleList(
                listOf(
                    Char(0xFEFF) + "001. Adam Scott — Реальное имя в people_info.txt",
                    "022. Clarke Peters — Актёр, исполнитель персонажа из каталога: Lester Freamon",
                    "",
                ),
            )

        assertEquals(
            listOf(CatalogPerson("Adam Scott"), CatalogPerson("Clarke Peters", listOf("Lester Freamon"))),
            parsed,
        )
    }

    @Test
    fun parsesCatalogEntries() {
        val text =
            """
            КАТАЛОГ
            ФАЙЛ: a.jpg
            Размер: 3840 × 2160 пикселей.
            Исходная подпись: Jungkook, Pink hair
            ————————
            ФАЙЛ: b.jpg
            Источник: https://example.org/x
            """.trimIndent()

        val entries = Catalog.parseEntries(text)

        assertEquals(listOf("a.jpg", "b.jpg"), entries.map { it.file })
        assertEquals("Jungkook, Pink hair", entries[0].fields["Исходная подпись"])
        assertEquals("https://example.org/x", entries[1].fields["Источник"])
    }

    @Test
    fun parsesQuotedCsv() {
        val rows = Catalog.parseCsv("\"File\",\"People\"\r\n\"a.jpg\",\"Downey, Jr. \"\"RDJ\"\"\"\r\n")

        assertEquals(listOf(mapOf("File" to "a.jpg", "People" to "Downey, Jr. \"RDJ\"")), rows)
    }

    @Test
    fun matchesNameVariantsAndRoles() {
        assertEquals(setOf("Jung Kook"), Catalog.namedPeople(entry("Jungkook, Love Yourself: Answer, IDOL"), people))
        assertEquals(setOf("Rosé"), Catalog.namedPeople(entry("Rose Park, Blonde hair"), people))
        assertEquals(
            setOf("Clarke Peters"),
            Catalog.namedPeople(entry("Bunk Moreland, Lester Freamon, Baltimore rowhouses"), people),
        )
        assertEquals(setOf("j-hope", "V", "Jin"), Catalog.namedPeople(entry("BTS, J-Hope, V, Jin, Seaside"), people))
    }

    @Test
    fun ignoresSubstringsAndBackgroundNotes() {
        val e = entry("Love Yourself, Vintage, Lisbon", background = "Участники: Jin, V, Lisa")

        assertEquals(emptySet(), Catalog.namedPeople(e, people))
    }

    @Test
    fun autoLabelsConfirmOnlyModelAndCaptionAgreement() {
        val box =
            app.photofinder.core.ml
                .BoundingBox(0f, 0f, 1f, 1f)

        fun face(
            person: String?,
            confidence: Confidence,
        ) = EventFace(box, Assignment(person, confidence, emptyList()))
        val photos =
            listOf(
                EventPhoto(
                    "a.jpg",
                    listOf(face("p01", Confidence.SURE), face("p02", Confidence.CHECK), face(null, Confidence.NONE)),
                    extra = emptyList(),
                    reviewed = false,
                    hints = listOf("p01", "p03"),
                ),
                // No caption: a reliable match alone is not confirmed.
                EventPhoto("b.jpg", listOf(face("p04", Confidence.SURE)), emptyList(), reviewed = false),
                EventPhoto("c.jpg", listOf(face(null, Confidence.NONE)), emptyList(), reviewed = false),
            )

        val auto = autoLabels(photos)

        assertEquals(mapOf("a.jpg" to setOf("p01")), auto.confirmed)
        assertEquals(mapOf("a.jpg" to setOf("p02", "p03"), "b.jpg" to setOf("p04")), auto.unverified)
    }

    @Test
    fun captionHintsAdjustConfidence() {
        val proposed =
            listOf(
                Assignment("p01", Confidence.CHECK, emptyList()),
                Assignment("p02", Confidence.SURE, emptyList()),
                Assignment(null, Confidence.NONE, emptyList()),
            )

        assertEquals(proposed, applyCaptionHints(proposed, emptySet()))
        assertEquals(
            listOf(Confidence.SURE, Confidence.CHECK, Confidence.NONE),
            applyCaptionHints(proposed, setOf("p01")).map { it.confidence },
        )
    }
}
