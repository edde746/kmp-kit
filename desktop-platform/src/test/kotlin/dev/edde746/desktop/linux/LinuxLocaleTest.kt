package dev.edde746.desktop.linux

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class LinuxLocaleTest {
    private val jvm = Locale.forLanguageTag("de-DE")

    @Test
    fun theLanguageListComesFirstAndInOrder() {
        assertEquals(listOf("en-US", "es"), LinuxLocale.preferredLanguages(mapOf("LANG" to "de_DE.UTF-8", "LANGUAGE" to "en_US.UTF-8:es"), jvm))
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LANG" to "de_DE.UTF-8", "LANGUAGE" to ""), jvm))
    }

    @Test
    fun aModifierThatNamesAScriptIsKept() {
        val languages = LinuxLocale.preferredLanguages(mapOf("LANG" to "sr_RS@latin", "LANGUAGE" to "sr@latin:sr_RS.UTF-8@latin:uz_UZ@cyrillic:de_DE@euro"), jvm)
        assertEquals(listOf("sr-Latn", "sr-Latn-RS", "uz-Cyrl-UZ", "de-DE"), languages)
    }

    @Test
    fun aCOrPosixMessagesLocaleIgnoresTheList() {
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LANG" to "de_DE.UTF-8", "LC_MESSAGES" to "C.UTF-8", "LANGUAGE" to "en_US"), jvm))
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LC_ALL" to "POSIX", "LANG" to "en_US.UTF-8", "LANGUAGE" to "en_US"), jvm))
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LANGUAGE" to "en_US"), jvm))
    }
}
