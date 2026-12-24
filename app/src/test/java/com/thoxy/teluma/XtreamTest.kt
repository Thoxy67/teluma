package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.SyncGuard
import com.thoxy.teluma.data.Xtream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.util.TimeZone

class XtreamTest {
    // 2026-12-01 19:00:00 UTC (20:00 in Amsterdam, 14:00 in New York, 19:00 in London)
    private val start = 1_796_151_600_000L
    private val ams = TimeZone.getTimeZone("Europe/Amsterdam")

    @Test fun timeshiftInThePanelZone() {
        val x = Xtream("http://h:8080", "u", "p", ams)
        assertEquals("http://h:8080/timeshift/u/p/60/2026-12-01:20-00/7.ts", x.timeshiftUrl("7", start, 60))
        // the device's zone does not matter
        val saved = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            assertEquals("http://h:8080/timeshift/u/p/60/2026-12-01:20-00/7.ts", x.timeshiftUrl("7", start, 60))
        } finally { TimeZone.setDefault(saved) }
        assertEquals("2026-07-01:21-00", Xtream.timeshiftTime(1_782_932_400_000L, ams)) // summer: UTC+2
    }

    @Test fun catchupOfAnXtreamChannel() {
        val c = Channel(1, 1, "TF1", null, "G", "http://h/live/u/p/7.ts", "", "xc", 3, null, "7", "k", null)
        val p = Program(start, start + 3_570_000L, "News") // 59 min 30 s: asks for 60 minutes, the end is not cut
        assertEquals("http://h:8080/timeshift/u/p/60/2026-12-01:20-00/7.ts", Catchup.url(c, p, start + 7_200_000L, 0, Xtream("http://h:8080", "u", "p", ams)))
        // an M3U list of a panel: the address says the account, the zone comes from the last login
        val m = Channel(1, 1, "TF1", null, "G", "http://h:8080/u/p/7", "", "xc", 3, null, null, "k", null)
        assertEquals("http://h:8080/timeshift/u/p/60/2026-12-01:14-00/7.ts", Catchup.url(m, p, start + 7_200_000L, 0, null, TimeZone.getTimeZone("America/New_York")))
    }

    @Test fun serverZone() {
        // the name, when the clock agrees
        assertEquals("Europe/Amsterdam", Xtream.serverZone("Europe/Amsterdam", "2026-12-01 20:00:00", start / 1000))
        assertEquals("Europe/Amsterdam", Xtream.serverZone("Europe/Amsterdam", null, null))
        // a name Java does not know: the clock's offset
        assertEquals("GMT+01:00", Xtream.serverZone("Mars/Base", "2026-12-01 20:00:00", start / 1000))
        // a name that lies (the clock is UTC): the clock wins
        assertEquals("GMT+00:00", Xtream.serverZone("Europe/Amsterdam", "2026-12-01 19:00:00", start / 1000))
        assertEquals("GMT-05:30", Xtream.serverZone("", "2026-12-01 13:30:05", start / 1000))
        assertNull(Xtream.serverZone(null, "garbage", start / 1000))
        assertNull(Xtream.serverZone(null, null, null))
        assertEquals(ams.rawOffset, TimeZone.getTimeZone(Xtream.serverZone(null, "2026-12-01 20:00:00", start / 1000)).rawOffset)
    }

    @Test fun accountInPathsIsEncoded() {
        val x = Xtream("http://h", "us er", "a#b/c%d?e+f")
        assertEquals("http://h/live/us%20er/a%23b%2Fc%25d%3Fe%2Bf/5.ts", x.liveUrl("5"))
        assertEquals("http://h/movie/us%20er/a%23b%2Fc%25d%3Fe%2Bf/9.mkv", x.movieUrl("9", "mkv"))
        assertEquals("http://h/series/us%20er/a%23b%2Fc%25d%3Fe%2Bf/3.mp4", x.episodeUrl("3", null))
        assertTrue(x.timeshiftUrl("5", start, 30).startsWith("http://h/timeshift/us%20er/a%23b%2Fc%25d%3Fe%2Bf/30/"))
        // plain accounts are unchanged
        assertEquals("http://h/live/john/s3cret/5.ts", Xtream("http://h", "john", "s3cret").liveUrl("5"))
    }

    @Test fun outputFormats() {
        assertEquals("m3u8", Xtream("http://h", "u", "p", format = "m3u8").liveUrl("5").substringAfterLast('.'))
        assertEquals("ts", Xtream.pickFormat("ts", listOf("m3u8", "ts", "rtmp")))
        assertEquals("m3u8", Xtream.pickFormat("ts", listOf("m3u8")))
        assertEquals("m3u8", Xtream.pickFormat("m3u8", listOf("m3u8", "ts")))
        assertEquals("ts", Xtream.pickFormat("m3u8", listOf("ts")))
        assertEquals("m3u8", Xtream.pickFormat(null, listOf("hls")))
        assertEquals("ts", Xtream.pickFormat(null, emptyList()))
        assertEquals("m3u8", Xtream.pickFormat("m3u8", emptyList()))
        assertEquals("ts", Xtream.pickFormat("ts", listOf("rtmp")))
    }

    @Test fun archiveFlag() {
        for (v in listOf("1", "true", "1.0", " 1 ")) assertTrue(v, Xtream.flag(v))
        for (v in listOf("0", "false", null, "", "2")) assertFalse(v.toString(), Xtream.flag(v))
    }

    private fun peek(body: String, strict: Boolean = true): Boolean = Xtream.expectArray(BufferedInputStream(body.byteInputStream()), strict)

    private fun refused(body: String, kind: Int, strict: Boolean = true) {
        try { peek(body, strict); fail("accepted: $body") } catch (e: Xtream.BadAnswer) { assertEquals(body, kind, e.kind) }
    }

    @Test fun listAnswersAreChecked() {
        assertTrue(peek("[]")); assertTrue(peek("  \n[{\"stream_id\":1}]")); assertTrue(peek("\uFEFF[{}]"))
        // what used to be read as "no channels" and wiped the list
        refused("<html><body>502 Bad Gateway</body></html>", Xtream.BadAnswer.HTML)
        refused("<!DOCTYPE html><html>Just a moment...</html>", Xtream.BadAnswer.HTML)
        refused("{\"user_info\":{\"auth\":0}}", Xtream.BadAnswer.AUTH)
        refused("{\"user_info\":{\"auth\":\"0\"}}", Xtream.BadAnswer.AUTH, strict = false)
        refused("", Xtream.BadAnswer.EMPTY)
        refused("{}", Xtream.BadAnswer.OTHER)
        refused("null", Xtream.BadAnswer.OTHER)
        // categories: a panel without any may answer {} or null; a web page is still an error
        assertFalse(peek("{}", strict = false)); assertFalse(peek("null", strict = false)); assertFalse(peek("", strict = false))
        refused("<html>maintenance</html>", Xtream.BadAnswer.HTML, strict = false)
        // the stream is given back from its start
        val s = BufferedInputStream("[1,2]".byteInputStream())
        Xtream.expectArray(s, true)
        assertEquals("[1,2]", s.readBytes().toString(Charsets.UTF_8))
    }

    @Test fun aPhpNoticeBeforeTheJsonIsPassedOver() {
        val notice = "<br />\n<b>Notice</b>:  Undefined index: x in <b>/www/player_api.php</b> on line <b>12</b><br />\n"
        val s = BufferedInputStream((notice + "[{\"stream_id\":1}]").byteInputStream())
        assertTrue(Xtream.expectArray(s, true))
        assertEquals("[{\"stream_id\":1}]", s.readBytes().toString(Charsets.UTF_8))
        assertTrue(peek("Warning: Undefined array key \"a\" in /x.php on line 3\n[]"))
        refused(notice + "{\"user_info\":{\"auth\":0}}", Xtream.BadAnswer.AUTH)
        assertEquals(0, Xtream.jsonStart("{\"a\":1}"))
        // a web page with a script in it stays one
        refused("<html><script>var a=[{\"b\":1}]</script></html>", Xtream.BadAnswer.HTML)
        assertTrue(com.thoxy.teluma.data.XtreamDetect.isLogin(notice + "{\"user_info\":{\"auth\":1}}"))
    }

    @Test fun categoryIdsAreWrittenOneWay() {
        for (v in listOf("7", "07", " 7 ", "7.0")) assertEquals("7", Xtream.catId(v))
        assertEquals("0", Xtream.catId("0")); assertNull(Xtream.catId(" ")); assertEquals("a7", Xtream.catId("a7"))
        val cats = mapOf("7" to "Films", "9" to "Sport")
        fun of(vararg f: Pair<String, String?>) = Xtream.categoryOf(HashMap<String, String?>().also { m -> for ((k, v) in f) Xtream.putField(m, k, v) }, cats)
        assertEquals("Films", of("category_id" to "07"))
        assertEquals("Films", of("category_ids" to "[7,9]"))
        assertEquals("Sport", of("category_id" to "3", "category_ids" to "[\"4\", \"09\"]"))
        assertNull(of("category_id" to "3"))
    }

    @Test fun aStreamIsInEveryCategoryThePanelLists() {
        val cats = mapOf("7" to "Films", "9" to "Sport", "10" to "Sport")
        fun m(vararg f: Pair<String, String?>) = HashMap<String, String?>().also { m -> for ((k, v) in f) Xtream.putField(m, k, v) }
        assertEquals(listOf("Films", "Sport"), Xtream.categoriesOf(m("category_id" to "7", "category_ids" to "[9,7]"), cats))
        // two categories of one name are one, an unknown one is none
        assertEquals(listOf("Sport"), Xtream.categoriesOf(m("category_id" to "9", "category_ids" to "[9,10,55]"), cats))
        assertEquals(listOf("Films"), Xtream.categoriesOf(m("category_id" to "7"), cats))
        assertEquals(emptyList<String>(), Xtream.categoriesOf(m("category_id" to "55"), cats))
        val c = Xtream.liveRow(m("stream_id" to "1", "name" to "One", "category_id" to "9", "category_ids" to "[9,7]"), cats, 1, HashSet())!!
        assertEquals("Sport", c.group); assertEquals(listOf("Films"), c.also)
    }

    @Test fun theOlderArchiveAddressComesSecond() {
        val c = Channel(1, 1, "TF1", null, "G", "http://h/live/u/p/7.ts", "", "xc", 3, null, "7", "k", null)
        val l = Catchup.urls(c, Program(start, start + 3_600_000L, "News"), start + 7_200_000L, 0, Xtream("http://h", "u", "p", ams))
        assertEquals("http://h/streaming/timeshift.php?username=u&password=p&stream=7&start=2026-12-01:20-00&duration=60", l[1])
    }

    @Test fun theZoneOfAnM3uAccount() {
        val login = "{\"user_info\":{\"auth\":1},\"server_info\":{\"timezone\":\"Europe/Amsterdam\",\"time_now\":\"2026-12-01 20:00:00\",\"timestamp_now\":${start / 1000}}}"
        assertEquals("Europe/Amsterdam", com.thoxy.teluma.data.XtreamDetect.zoneOf(login))
        assertNull(com.thoxy.teluma.data.XtreamDetect.zoneOf("{\"user_info\":{\"auth\":1}}"))
    }

    @Test fun emptyUpdateKeepsTheList() {
        assertFalse(SyncGuard.mayReplace(0, 1200))
        assertTrue(SyncGuard.mayReplace(0, 0))
        assertTrue(SyncGuard.mayReplace(5, 1200))
    }
}
