package com.thoxy.teluma

import com.thoxy.teluma.data.SearchMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reference's search, as observed: each word of the query begins a word of the name, accents and case ignored. */
class SearchMatchTest {
    private fun m(name: String, q: String) = SearchMatch.matches(name, SearchMatch.words(q))

    @Test fun wordStarts() {
        assertTrue(m("La Film de test 1", "te"))
        assertFalse(m("Arte", "te"))
        assertFalse(m("Arte", "rte"))
        assertFalse(m("Histoire TV", "isto"))
        assertTrue(m("Arte — émission n°89 & co: Épisode 89", "emis"))
        assertTrue(m("Arte — émission n°89 & co: Épisode 89", "co"))
        assertTrue(m("BBC One", "one bbc"))
        assertTrue(m("Histoire TV Backup 108", "tv b"))
        assertFalse(m("BFM TV", "tv b"))
        assertFalse(m("BFM TV", "b tv"))
        assertTrue(m("BFM TV", "tv bfm"))
        assertTrue(m("Histoire TV Backup 108", "backup tv"))
        assertFalse(m("BBC One", "one b"))
        assertFalse(m("BBC One", "one bb"))
        assertTrue(m("BBC One FHD 116", "fhd one"))
        assertTrue(m("Arte 4K 127", "4k"))
        assertFalse(m("BBC One", "bbc two"))
    }

    /** the one-pass cut of ASCII names gives the words of the general way, and other names still go the general way */
    @Test fun asciiFastPathSameAsGeneral() {
        val names = listOf(
            "", " ", "---", "a", "A", "BBC One", "BBC One FHD 116", "  leading and trailing  ", "TF1+1", "M6 (HD)", "C8|FR|",
            "FR: TF1 HD", "UK - Sky Sports Main Event 4K", "a_b", "a__b", "x.y.z", "ABC123def", "123", "12 34", "!@#\$%^&*()",
            "tab\there", "new\nline", "\u0000ctrl\u001F", "~tilde`", "Mixed-CASE_name.With/Slashes\\", "zZ09", "[US] ESPN 2",
            "Arte — émission n°89", "Œuvre", "æther", "Ç", "İstanbul", "Straße", "ﬁlm", "日本 TV", "TV Five", "x²", "ª",
            "Ｆｕｌｌｗｉｄｔｈ", "café", "😀 Emoji", "ABC\u0080", "\u007F del",
        )
        for (n in names) assertEquals("'$n'", SearchMatch.wordsGeneral(n), SearchMatch.words(n))
        // every ASCII character, alone and between words
        for (c in 0 until 0x80) {
            val ch = c.toChar()
            for (s in listOf("$ch", "ab${ch}CD", "${ch}x$ch", "Q$ch$ch")) assertEquals("char $c", SearchMatch.wordsGeneral(s), SearchMatch.words(s))
        }
    }

    @Test fun likePattern() {
        assertEquals("%_m_s%", SearchMatch.like(SearchMatch.words("émis")))
        assertEquals("%b__k_p%", SearchMatch.like(SearchMatch.words("tv backup")))
    }
}
