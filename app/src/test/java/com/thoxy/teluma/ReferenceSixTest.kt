package com.thoxy.teluma

import com.thoxy.teluma.data.Adult
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.NameClean
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.AutoBackup
import com.thoxy.teluma.feature.Incognito
import com.thoxy.teluma.feature.Measured
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Trailer
import com.thoxy.teluma.feature.Trakt
import com.thoxy.teluma.feature.TsClock
import com.thoxy.teluma.player.RateMeter
import com.thoxy.teluma.player.SdhFilter
import com.thoxy.teluma.player.SoundFx
import com.thoxy.teluma.player.VodRef
import com.thoxy.teluma.ui.IdleStop
import com.thoxy.teluma.ui.Keymap
import com.thoxy.teluma.ui.SearchQuery
import com.thoxy.teluma.ui.SleepTimer
import com.thoxy.teluma.util.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules behind what came with the reference's 6.0 and other players (REF-1 to REF-22 of docs/audit.md). */
class ReferenceSixTest {
    private val min = 60_000L
    private val day = 86_400_000L

    @Test fun theSleepTimerWaitsForTheProgrammeOnScreen() {
        val (m, over) = SleepTimer.live(null, "1/a", 1000, 10)
        assertEquals("1/a" to 1000L, m); assertFalse(over)
        // the guide moved on to the next programme: the first one's end counts
        assertTrue(SleepTimer.live(m, "1/a", 5000, 1000).second)
        assertFalse(SleepTimer.live(m, "1/a", 1000, 999).second)
        // another channel: its own programme, from now on
        assertEquals(("1/b" to 9000L) to false, SleepTimer.live(m, "1/b", 9000, 2000))
        // no guide: nothing to wait for yet
        assertEquals(null to false, SleepTimer.live(null, "1/a", null, 10))
    }

    @Test fun theIdleQuestionComesAMinuteBefore() {
        assertFalse(IdleStop.due(100 * min, 0))
        assertFalse(IdleStop.due(28 * min, 30)); assertTrue(IdleStop.due(29 * min, 30))
    }

    @Test fun incognitoEndsByItself() {
        assertEquals(0, Incognito.parse(null, 5)); assertEquals(-1, Incognito.parse("always", 5))
        assertEquals(9, Incognito.parse("9", 5)); assertEquals(0, Incognito.parse("9", 9)); assertEquals(0, Incognito.parse("?", 1))
    }

    @Test fun theBitrateOfTheLastSeconds() {
        val m = RateMeter()
        assertEquals(0, m.bits(50_000))
        for (t in 0 until 20_000 step 100) m.add(125_000 / 10 * 8, 100_000L + t)
        assertEquals(8_000_000.0, m.bits(120_000).toDouble(), 100_000.0)
        assertEquals(0, m.bits(200_000))
    }

    @Test fun volumeUnderTheStreams() {
        assertEquals(1f, SoundFx.factor(6), 0f); assertEquals(0.5f, SoundFx.factor(-6), 0.01f)
    }

    private fun said(t: String): String { val b = StringBuilder(t); for (r in SdhFilter.cuts(t).asReversed()) b.delete(r.first, r.last + 1); return b.toString().trim() }

    @Test fun whatIsNotSaidLeavesTheSubtitles() {
        assertEquals("Come in.", said("[door opens] Come in."))
        assertEquals("Come in.", said("JOHN: Come in."))
        assertEquals("- Hello", said("- MRS. SMITH: Hello"))
        assertEquals("", said("♪ la la la ♪")); assertEquals("", said("# la la la #"))
        for (s in listOf("Note: it is late", "Room #5 and #6", "At 10:30, then", "I said NO: never")) assertEquals(s, said(s))
    }

    @Test fun textFilesOfAnyEncoding() {
        for (cs in listOf(Charsets.UTF_8, charset("windows-1252"))) assertEquals("déjà vu", Text.decode("déjà vu".toByteArray(cs)))
        assertEquals("é", Text.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "é".toByteArray()))
        assertEquals("é", Text.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "é".toByteArray(Charsets.UTF_16LE)))
        assertEquals("", Text.decode(ByteArray(0)))
    }

    @Test fun adultGroups() {
        for (g in listOf("XXX", "FR| ADULTES", "For Adults", "Adult 18+", "18+ | VOD")) assertTrue(g, Adult.isAdult(g))
        for (g in listOf("Adult Swim", "Sussex", "Top 180", "Kids 8+", "Essex News")) assertFalse(g, Adult.isAdult(g))
    }

    @Test fun groupPrefixes() {
        for (t in listOf("##### SPORT #####", "▀▄ FR ▀▄▀▄ CINEMA ▄▀▄▀", "•●★---|FR| INFO |FR|--★●•", "▬▬▬▬▬▬")) assertTrue(t, NameClean.isTitle(t))
        for (t in listOf("● TF1 HD ●", "|FR| TF1", "Canal+", "-- M6 --", "*** RAI", "BBC One")) assertFalse(t, NameClean.isTitle(t))
        for (n in listOf("|FR| Alpha+ FHD (DOUBLE AUDIO)", "|FR| Alpha+ 4K HDR UHD (Résolution Exclus)", "|FR| Alpha+ LOW", "|FR| Alpha+ HD BKP", "|FR| Alpha+ FHD++ (Trés haute résolution)", "|FR| Alpha+ FHD DOLBY DIGITAL", "Alpha+ HD (50 FPS)")) {
            assertEquals(n, "alphaplus", NameClean.matchKey(n)); assertEquals(n, "alpha+", com.thoxy.teluma.data.Xmltv.norm(n))
        }
        for (n in listOf("Alpha (East)", "Alpha (NL)")) assertFalse(n, NameClean.matchKey(n) == "alpha" && com.thoxy.teluma.data.Xmltv.norm(n) == "alpha")
        assertEquals("USA | OTT", NameClean.group("USA | OTT")); assertEquals("ASIA | 4K", NameClean.group("ASIA | 4K"))
        assertEquals("Sports", NameClean.group("FR| Sports")); assertEquals("Movies", NameClean.group("[UK] Movies"))
        assertEquals("News", NameClean.group("News")); assertEquals("FR|", NameClean.group("FR|"))
    }

    @Test fun automaticBackups() {
        assertFalse(AutoBackup.due(0, 0, 100 * day)); assertTrue(AutoBackup.due(0, 1, 100 * day))
        assertFalse(AutoBackup.due(99 * day + 1, 1, 100 * day)); assertTrue(AutoBackup.due(200 * day, 7, 100 * day))
        val l = listOf("Teluma_auto_20261201_100000.json", "Teluma_auto_20261203_100000.json", "Teluma_auto_20261202_100000.json", "mine.json", "Teluma_backup_20261101_100000_v1.json")
        assertEquals(listOf(l[0]), AutoBackup.old(l, 2))
    }

    @Test fun keysAddedByPressingThem() {
        assertEquals(mapOf(190 to Keymap.Act.NEXT_GROUP, 7 to Keymap.Act.STATS), Keymap.parseAdded("190:NEXT_GROUP,7:STATS,x:STATS,9:GONE"))
        assertTrue(Keymap.parseAdded(null).isEmpty())
    }

    @Test fun measuredQuality() {
        assertEquals(listOf(4, 3, 2, 2, 1, 0), listOf(7680 to 4320, 3840 to 2160, 1920 to 1080, 1920 to 800, 1280 to 720, 720 to 576).map { (w, h) -> Measured.rank(w, h) })
    }

    @Test fun programmesFoundBySection() {
        val l = listOf(Program(0, 50, "old"), Program(60, 90, "last"), Program(95, 120, "now"), Program(200, 300, "later"), Program(120, 200, "next"))
        assertEquals(listOf("now", "next", "later", "last", "old"), l.sortedWith(SearchQuery.order(100)).map { it.title })
    }

    @Test fun lastAddedFirst() {
        fun v(n: String, at: Long) = Vod(0, 0, n, null, "g", null, null, null, null, null, null, 0, 0).also { it.added = at }
        assertEquals(listOf("b", "c", "a"), Vod.lastAdded(listOf(v("a", 1), v("b", 9), v("c", 5))).map { it.name })
        assertEquals(listOf("b", "a"), Vod.lastAdded(listOf(v("a", 0), v("b", 0))).map { it.name })
    }

    @Test fun oldRecordingsGoButNotThoseToCome() {
        fun r(id: Long, state: Int, stop: Long) = Db.Recording(id, 1, "c", "C", "T", stop - 1000, stop, "u", "/f", state, 10)
        val l = listOf(r(1, Db.Recording.DONE, 0), r(2, Db.Recording.DONE, 9 * day), r(3, Db.Recording.FAILED, 0), r(4, Db.Recording.SCHEDULED, 0), r(5, Db.Recording.RUNNING, 0))
        assertEquals(listOf(1L, 3L), Recorder.expired(l, 3, 10 * day).map { it.id })
        assertTrue(Recorder.expired(l, 0, 10 * day).isEmpty())
    }

    /** taken from the archive days after its broadcast: its days count from then */
    @Test fun aRecordingFromTheArchiveIsAsOldAsItself() {
        fun r(made: Long, archive: Boolean = true) = listOf(Db.Recording(1, 1, "c", "C", "T", 0, day, "u", "/f", Db.Recording.DONE, 10, archive = archive, made = made))
        assertTrue(Recorder.expired(r(9 * day), 3, 10 * day).isEmpty())
        assertEquals(1, Recorder.expired(r(6 * day), 3, 10 * day).size)
        // from a version that did not note it: kept
        assertTrue(Recorder.expired(r(0), 3, 10 * day).isEmpty())
        // planned long before it aired: from its end
        assertTrue(Recorder.expired(listOf(Db.Recording(1, 1, "c", "C", "T", 8 * day, 9 * day, "u", "/f", Db.Recording.DONE, 10, made = day)), 3, 10 * day).isEmpty())
    }

    @Test fun youngAdultIsNoAdultGroup() {
        for (g in listOf("Young Adult", "FR| YOUNG ADULT", "Young-Adults")) assertFalse(g, Adult.isAdult(g))
        for (g in listOf("Young Adults 18+", "New Adult", "XXX Young Adult")) assertTrue(g, Adult.isAdult(g))
    }

    @Test fun aNameOfOpenBracketsIsReadAtOnce() {
        // (what is read is counted, not timed: a busy machine changes nothing) four times the name, about four times the work
        class Counted(val s: String, val n: LongArray = LongArray(1)) : CharSequence by s { override fun get(index: Int): Char { n[0]++; return s[index] } }
        fun work(times: Int) = Counted("( audio ".repeat(times)).let { com.thoxy.teluma.data.NameClean.NOTES.replace(it, ""); it.n[0] }
        val few = work(200); val many = work(800)
        assertTrue("$few, then $many", few > 0 && many < few * 6)
        assertEquals("Canal", com.thoxy.teluma.data.NameClean.clean("Canal (DOUBLE AUDIO)"))
    }

    @Test fun trailersOnYouTube() {
        val w = "https://www.youtube.com/watch?v=0xbBLJ1WGwQ"
        for (s in listOf("0xbBLJ1WGwQ", " https://youtu.be/0xbBLJ1WGwQ?t=3", "http://www.youtube.com/watch?a=1&v=0xbBLJ1WGwQ", "https://www.youtube.com/embed/0xbBLJ1WGwQ")) assertEquals(w, Trailer.given(s))
        assertEquals("https://vimeo.com/1", Trailer.given("https://vimeo.com/1"))
        for (s in listOf(null, "", "0", "null", "intent://x")) assertEquals(null, Trailer.given(s))
        val q = "https://www.youtube.com/results?search_query="
        assertEquals(q + "Heat+1995+bande+annonce", Trailer.search("Heat (1995)", "1995", "bande annonce"))
        assertEquals(q + "Heat+1995+trailer", Trailer.search("Heat (1995)", null, "trailer"))
        assertEquals(q + "Dark+trailer", Trailer.search("Dark", "0000", "trailer"))
    }

    @Test fun whatTraktIsTold() {
        val ep = VodRef("s", "Dark (2017)", "2017", 1, 2, "tt5753856", null)
        val s = Trakt.scrobble(ep, 33.333)
        assertEquals(mapOf("title" to "Dark", "year" to 2017, "ids" to mapOf("imdb" to "tt5753856")), s["show"])
        assertEquals(mapOf("season" to 1, "number" to 2), s["episode"]); assertEquals(33.33, s["progress"])
        val h = Trakt.history(listOf(ep, VodRef("s", "Dark (2017)", "2017", 1, 3, "tt5753856", null), VodRef(null, "Heat", null)))
        assertEquals(listOf(mapOf("title" to "Heat")), h["movies"])
        @Suppress("UNCHECKED_CAST") val shows = h["shows"] as List<Map<String, Any?>>
        assertEquals(1, shows.size)
        assertEquals(listOf(mapOf("number" to 1, "episodes" to listOf(mapOf("number" to 2), mapOf("number" to 3)))), shows[0]["seasons"])
    }

    companion object {
        /** a packet with a clock reference of [ms] */
        fun pcr(ms: Long, pid: Int = 256) = ByteArray(188).also { b ->
            val t = ms * 90 and ((1L shl 33) - 1)
            b[0] = 0x47; b[1] = (pid shr 8).toByte(); b[2] = pid.toByte(); b[3] = 0x20; b[4] = 183.toByte(); b[5] = 0x10
            b[6] = (t shr 25).toByte(); b[7] = (t shr 17).toByte(); b[8] = (t shr 9).toByte(); b[9] = (t shr 1).toByte(); b[10] = (t shl 7).toByte()
        }
    }

    @Test fun theClockOfAStream() {
        val c = TsClock()
        val all = (0..100).map { pcr(1000L + it * 100) }.reduce { a, b -> a + b }
        // in pieces that cut the packets anywhere, after some bytes of a packet begun before
        val s = ByteArray(30) + all
        var i = 0; var n = 1
        while (i < s.size) { val k = minOf(n, s.size - i); c.feed(s, i, k); i += k; n = n * 7 % 501 + 1 }
        assertEquals(10_000L, c.ms)
        // connected again: the jump is not counted
        c.cut(); c.feed(pcr(900_000), 0, 188); c.feed(pcr(900_500), 0, 188)
        assertEquals(10_500L, c.ms)
        // another programme's clock is not read; a jump in the same one neither
        c.feed(pcr(1, 300), 0, 188); c.feed(pcr(5_000_000), 0, 188); c.feed(pcr(5_000_100), 0, 188)
        assertEquals(10_600L, c.ms)
    }

    @Test fun theClockThatStartsAgain() {
        val c = TsClock(); val wrap = (1L shl 33) / 90
        c.feed(pcr(wrap - 200), 0, 188); c.feed(pcr(wrap + 301), 0, 188)
        assertEquals(500.0, c.ms.toDouble(), 2.0)
    }
}
