package consumer.kmp

import com.example.strings.T
import kotlin.test.Test
import kotlin.test.assertEquals

/** The README's strings example, as it reads. */
class StringsTest {
    @Test
    fun theReadmeExample() {
        T.locale = "pl-PL"
        assertEquals("Odtwórz", T.player.play)
        assertEquals("1:00 z 2:00", T.player.position("1:00", "2:00"))
        assertEquals("5 plików", T.files(5))
        assertEquals("22 pliki", T.files(22))
        // Missing from pl: the base's.
        assertEquals("Copy", T.copy)
        T.locale = "en"
        assertEquals(listOf("1 file", "2 files"), listOf(T.files(1), T.files(2)))
        assertEquals("trakt2 files", services())
    }
}
