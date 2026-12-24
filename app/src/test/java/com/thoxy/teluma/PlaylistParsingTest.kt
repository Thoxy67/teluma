package com.thoxy.teluma

import com.thoxy.teluma.data.M3u
import com.thoxy.teluma.data.Xtream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream

/** Lists as providers send them (LIST-11, LIST-12, LIST-15, LIST-16, LIST-18). */
class PlaylistParsingTest {
    private fun parse(text: String, base: String? = null): Pair<List<M3u.Entry>, M3u.Result> {
        val all = ArrayList<M3u.Entry>()
        val r = M3u.parse(text.byteInputStream(), { all += it }, base)
        return all to r
    }

    @Test fun headerGuideAddressIsResolved() {
        val (e, r) = parse("#EXTM3U url-tvg=\"guide.xml.gz,https://other/epg.xml\"\n#EXTINF:-1,A\na.m3u8\n", "https://cdn.example/tv/list.m3u")
        assertEquals("https://cdn.example/tv/guide.xml.gz,https://other/epg.xml", r.epgUrl)
        assertEquals("https://cdn.example/tv/a.m3u8", e.single().url)
    }

    /** [head], then [filler] bytes for ever; fails the test once more than [limit] bytes were read */
    private fun endless(head: String, filler: Char, limit: Int) = object : InputStream() {
        val h = head.toByteArray(); var n = 0L
        override fun read(): Int {
            if (++n > limit) fail("read $n bytes")
            return if (n <= h.size) h[(n - 1).toInt()].toInt() and 0xff else filler.code
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            for (i in 0 until len) b[off + i] = read().toByte()
            return len
        }
    }

    @Test fun hugeFirstLineIsRefusedEarly() {
        try {
            M3u.parse(endless("[", 'x', 1 shl 20), { fail("an entry") })
            fail("taken as a list")
        } catch (_: M3u.NotPlaylist) {}
    }

    @Test fun aLongLineIsCutNotKeptWhole() {
        val head = "#EXTM3U\n#EXTINF:-1,A\nhttp://h/a.ts\n#EXTINF:-1 tvg-logo=\"data:image/png;base64,"
        val big = head + "x".repeat(3 shl 20) + "\",B\nhttp://h/b.ts\n"
        val (e, _) = parse(big)
        // the rest of the line past the limit is passed over; the entry still gets its address
        assertEquals(listOf("http://h/a.ts", "http://h/b.ts"), e.map { it.url })
        assertTrue(e.last().name.length <= M3u.Lines.MAX_LINE)
    }

    @Test fun duplicateNameKeysDoNotCollideWithNames() {
        val (e, _) = parse("#EXTM3U\n#EXTINF:-1,A#2\nhttp://h/1\n#EXTINF:-1,A\nhttp://h/2\n#EXTINF:-1,A\nhttp://h/3\n#EXTINF:-1,A\nhttp://h/4\n")
        assertEquals(4, e.map { it.key }.toSet().size)
        // keys of lists without such names stay as they were
        assertEquals(listOf("m:A#2", "m:A"), e.take(2).map { it.key })
    }

    @Test fun partialChnoKeepsFileOrder() {
        val (_, some) = parse("#EXTM3U\n#EXTINF:-1,A\nhttp://h/1\n#EXTINF:-1 tvg-chno=\"5\",B\nhttp://h/2\n#EXTINF:-1,C\nhttp://h/3\n")
        assertTrue(some.chnoPartial)
        val (_, all) = parse("#EXTM3U\n#EXTINF:-1 tvg-chno=\"9\",A\nhttp://h/1\n#EXTINF:-1 tvg-chno=\"5\",B\nhttp://h/2\n")
        assertFalse(all.chnoPartial)
        val (_, none) = parse("#EXTM3U\n#EXTINF:-1,A\nhttp://h/1\n")
        assertFalse(none.chnoPartial)
    }

    @Test fun seriesInfoNullFields() {
        val json = """{"info":{},"episodes":{"1":[{"id":"9001","episode_num":1,"title":null,"container_extension":null,"info":{"plot":null,"movie_image":null}},
            {"id":null,"title":"ghost"}]}}"""
        val url = { id: String, ext: String? -> "http://h/series/u/p/$id.${ext?.ifBlank { null } ?: "mp4"}" }
        val s = Xtream.episodes(json, url)
        val ep = s.getValue(1).single()
        assertEquals("Episode 1", ep.title)
        assertTrue(ep.url.endsWith("9001.mp4"))
        assertEquals(null, ep.plot); assertEquals(null, ep.img)
        // one flat array of episodes that name their season
        val flat = Xtream.episodes("""{"episodes":[{"id":"1","season":2,"episode_num":"3","title":"T"}]}""", url)
        assertEquals("T", flat.getValue(2).single().title)
        assertEquals(3, flat.getValue(2).single().num)
    }

    @Test fun blankCategoryIdKeepsTheList() {
        for (listFirst in listOf(true, false)) {
            val m = HashMap<String, String?>()
            if (listFirst) { Xtream.putField(m, "category_id", "5", fromList = true); Xtream.putField(m, "category_id", "") }
            else { Xtream.putField(m, "category_id", ""); Xtream.putField(m, "category_id", "5", fromList = true) }
            assertEquals("5", m["category_id"])
        }
        val m = HashMap<String, String?>()
        Xtream.putField(m, "category_id", "3"); Xtream.putField(m, "category_id", "5", fromList = true)
        assertEquals("3", m["category_id"])
    }
}
