package consumer.kmp

import consumer.kmp.strings.T
import kotlin.test.Test
import kotlin.test.assertEquals

class StringsTest {
    @Test
    fun pluralsFollowEachLanguagesRulesAndFallBackToTheBase() {
        T.locale = "en"
        assertEquals(listOf("1 file", "2 files"), listOf(T.files(1), T.files(2)))
        T.locale = "pl-PL"
        assertEquals(listOf("1 plik", "22 pliki", "5 plików", "12 plików"), listOf(T.files(1), T.files(22), T.files(5), T.files(12)))
        assertEquals("Konsument", T.title)
        assertEquals("Copy", T.copy)
        assertEquals(services(), services())
    }
}
