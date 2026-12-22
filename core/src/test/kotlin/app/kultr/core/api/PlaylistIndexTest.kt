package app.kultr.core.api

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The same cases as Kultr web's (tests/library.test.ts). */
class PlaylistIndexTest {
    private fun find(shown: String, index: Int, current: String) =
        playlistIndex(shown.map(Char::toString), index, current.map(Char::toString))

    @Test
    fun theRightEntry() {
        assertEquals(2, find("abcd", 2, "abcd"))
        assertEquals(4, find("abcd", 2, "xxabcd"), "after the playlist changed elsewhere")
        assertEquals(2, find("abab", 2, "abab"), "the same copy of a song that is in it twice")
        assertEquals(1, find("abab", 0, "babab"))
        assertNull(find("abcd", 2, "abd"), "gone already")
        assertNull(find("aba", 2, "ab"))
        assertNull(find("ab", 7, "ab"))
    }
}
