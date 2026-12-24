package com.thoxy.teluma

import com.thoxy.teluma.data.M3u
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What is not a playlist must not become channels (and so must not replace the channels kept). */
class M3uGuardTest {
    private fun parse(s: String, base: String? = "http://h/get.php"): List<M3u.Entry> {
        val all = ArrayList<M3u.Entry>()
        M3u.parse(s.byteInputStream(), { all += it }, base)
        return all
    }

    private fun notPlaylist(s: String) {
        try { parse(s); fail("parsed as a playlist: ${s.take(30)}") } catch (_: M3u.NotPlaylist) {}
    }

    @Test fun webPagesAndJsonAreRefused() {
        notPlaylist("<!DOCTYPE html>\n<html><head><title>403 Forbidden</title></head>\n<body>Forbidden.</body>\n</html>")
        notPlaylist("<html>\n<body>\n<h1>Account expired</h1>\n404.html\n</body>\n</html>")
        notPlaylist("\uFEFF  <?xml version=\"1.0\"?><error/>")
        notPlaylist("{\"user_info\":{\"auth\":0}}")
        notPlaylist("[]")
    }

    /** a stream that never ends: read past its start, the test (and the update) would hang */
    private fun endless(vararg head: Int) = object : java.io.InputStream() {
        private var n = 0
        override fun read(): Int = (if (n < head.size) head[n] else 'x'.code).also { n++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int { for (i in 0 until len) b[off + i] = read().toByte(); return len }
    }

    private fun refused(s: java.io.InputStream) {
        try { M3u.parse(s, { }, "http://h/x"); fail("read as a playlist") } catch (_: M3u.NotPlaylist) {}
    }

    @Test fun streamsAreRefused() {
        refused(endless(0x47, 0x40, 0x00, 0x10, 0x00))           // MPEG-TS
        refused(endless(0x00, 0x00, 0x00, 0x18, 0x66, 0x74))     // MP4
        refused(endless(0xFF, 0xF1, 0x50, 0x80))                 // AAC
        refused(endless('G'.code, 'o'.code))                     // text without an entry nor an end
    }

    @Test fun markupLinesAreNoAddresses() {
        for (l in listOf("</html>", "</body>", "<br/>", "<p>x</p>")) {
            assertFalse(l, M3u.looksLikeUrl(l, false)); assertFalse(l, M3u.looksLikeUrl(l, true))
        }
        // error-page sentences only count after an #EXTINF, where a file name next to the list is expected
        assertFalse(M3u.looksLikeUrl("Forbidden.", false))
        assertFalse(M3u.looksLikeUrl("404.html", false))
        assertFalse(M3u.looksLikeUrl("Note: the account expired", false))
        assertTrue(M3u.looksLikeUrl("one.ts", true))
        assertTrue(M3u.looksLikeUrl("http://h/a b.ts", false))
        assertTrue(M3u.looksLikeUrl("/abs/three.ts", false))
        assertTrue(M3u.looksLikeUrl("udp://@239.0.0.1:1234", false))
    }

    @Test fun playlistAfterHtmlLinesKeepsOnlyRealEntries() {
        // an #EXTM3U list with stray markup in it (a footer appended by a broken panel)
        val l = parse("#EXTM3U\n#EXTINF:-1,One\nhttp://h/1.ts\n</body>\nForbidden.\n#EXTINF:-1,Two\nhttp://h/2.ts\n</html>\n")
        assertEquals(listOf("One", "Two"), l.map { it.name })
    }

    @Test fun emptyBodyIsAnEmptyList() {
        // nothing to read: no entry (the sync then keeps the old list, see SyncGuard)
        assertEquals(0, parse("").size)
        assertEquals(0, parse("#EXTM3U\n").size)
    }

    @Test fun catchupDays() {
        val l = parse("#EXTM3U catchup=\"default\" catchup-source=\"http://arc/{utc}.ts\"\n" +
            "#EXTINF:-1,All header\nhttp://h/1.ts\n" +
            "#EXTINF:-1 catchup-days=\"0\",Excluded\nhttp://h/2.ts\n" +
            "#EXTINF:-1 catchup-days=\"3\",Three\nhttp://h/3.ts\n" +
            "#EXTINF:-1 catchup=\"shift\" catchup-days=\"0\",Own type zero days\nhttp://h/4.ts\n")
        fun e(n: String) = l.first { it.name == n }
        assertEquals("default" to 7, e("All header").let { it.catchup to it.catchupDays })
        assertEquals(null to 0, e("Excluded").let { it.catchup to it.catchupDays })
        assertEquals("default" to 3, e("Three").let { it.catchup to it.catchupDays })
        assertEquals("shift" to 7, e("Own type zero days").let { it.catchup to it.catchupDays })
        // a header with days but no type: the address decides (auto) on every channel, the channel's 0 still turns it off
        val h = parse("#EXTM3U catchup-days=\"5\"\n#EXTINF:-1,A\nhttp://h/1.ts\n#EXTINF:-1 tvg-rec=\"0\",B\nhttp://h/2.ts\n")
        assertEquals("auto" to 5, h[0].catchup to h[0].catchupDays)
        assertEquals(null to 0, h[1].catchup to h[1].catchupDays)
    }

    @Test fun latinFallbackIsPerLine() {
        // one Windows-1252 line in a UTF-8 list: the lines after it stay UTF-8
        val bytes = "#EXTM3U\n#EXTINF:-1,Caf".toByteArray() + byteArrayOf(0xE9.toByte()) + "\nhttp://h/1.ts\n#EXTINF:-1,Télé Ünï\nhttp://h/2.ts\n".toByteArray(Charsets.UTF_8)
        val all = ArrayList<M3u.Entry>()
        val r = M3u.parse(bytes.inputStream(), { all += it }, "http://h/l.m3u")
        assertEquals(listOf("Café", "Télé Ünï"), all.map { it.name })
        assertTrue(r.latin1)
    }
}
