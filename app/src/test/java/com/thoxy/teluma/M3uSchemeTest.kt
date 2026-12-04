package com.thoxy.teluma

import com.thoxy.teluma.data.M3u
import org.junit.Assert.assertEquals
import org.junit.Test

/** The hand-written scheme test of the M3U reader says what the regex it replaces said. */
class M3uSchemeTest {
    private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    @Test fun sameAsTheRegex() {
        val inputs = listOf(
            "", ":", "a", "a:", "A:", "z:", "Z:", "1a:", "+a:", ".a:", "-a:", "http://h/x", "HTTPS://h", "rtsp://h", "rtmp://h:1935/x",
            "udp://@239.0.0.1:1234", "file:///sdcard/a.ts", "content://x", "c:\\videos\\a.ts", "C:/x", "svn+ssh://h", "a.b-c+d:x",
            "a_b:x", "a b:x", "ab", "ab/c:d", "/path:x", "//h/x", "./a:b", "a1:", "a1", "é:x", "aé:x", "a\u0000:", "a\n:", " http://h",
            "http ://h", "h:ttp", "mailto:x", "a::", "a-:", "a.:", "a+:", "Ab9+.-:", "abc", "abc#:", "abc?:", "abc%3A", "ab\u0131:",
            "\u212Aab:", "ａ:", "a１:", "x:y:z", "tvg-id=\"a\":", "#EXTINF:-1,Name", "http", "https:", "\uD835\uDC00:",
        )
        for (s in inputs) assertEquals("'$s'", scheme.containsMatchIn(s), M3u.hasScheme(s))
    }
}
