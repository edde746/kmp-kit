package com.edde746.strings

import kotlin.test.Test
import kotlin.test.assertEquals

/** A key a translation lacks, or leaves empty, shows in the base language at run time; the check lists them per locale. */
class TranslationCoverageTest {
    private fun source(tag: String, json: String) = StringsSource("i18n/$tag.i18n.json", "$tag.i18n.json", json.encodeToByteArray())

    private val en = source(
        "en",
        """{"title": "Title", "player": {"play": "Play", "menu": {"audio": "Audio"}}, "items": {"one": "${'$'}{n} item", "other": "${'$'}{n} items"}}""",
    )

    @Test
    fun listsEveryBaseStringATranslationLacksOrLeavesEmpty() {
        val catalog = CatalogReader.read(
            listOf(
                en,
                source("de", """{"title": "Titel", "player": {"play": "", "menu": {"audio": "Ton"}}, "items": {"one": "${'$'}{n} Element", "other": "${'$'}{n} Elemente"}}"""),
                source("fr", """{"player": {"play": "Lire"}, "items": {"one": "", "other": ""}}"""),
                source("ja", """{"title": "タイトル", "player": {"play": "再生", "menu": {"audio": "音声"}}, "items": {"other": "${'$'}{n}件"}}"""),
            ),
            base = "en",
        )
        assertEquals(mapOf("de" to listOf("player.play"), "fr" to listOf("title", "player.menu.audio", "items")), untranslated(catalog))
    }
}
