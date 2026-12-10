package com.edde746.desktop.linux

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
    fun aCOrPosixMessagesLocaleIgnoresTheList() {
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LANG" to "de_DE.UTF-8", "LC_MESSAGES" to "C.UTF-8", "LANGUAGE" to "en_US"), jvm))
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LC_ALL" to "POSIX", "LANG" to "en_US.UTF-8", "LANGUAGE" to "en_US"), jvm))
        assertEquals(listOf("de-DE"), LinuxLocale.preferredLanguages(mapOf("LANGUAGE" to "en_US"), jvm))
    }
}
