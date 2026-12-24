package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.M3u
import com.thoxy.teluma.data.Prefs
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.SyncGuard
import com.thoxy.teluma.data.SyncQueue
import com.thoxy.teluma.data.Xmltv
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.util.Time
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.TimeZone

/** Updates that outlive their playlist, stale rows written back, queued updates, guards, the guide's matches (Batch 4). */
class DataIntegrityTest {
    @Test fun aSyncOnlyCommitsToThePlaylistItStartedWith() {
        val t = Triple(0, "http://a/list.m3u", "")
        assertTrue(SyncGuard.sameTarget(t, Triple(0, "http://a/list.m3u", "")))
        assertFalse(SyncGuard.sameTarget(t, null))
        assertFalse(SyncGuard.sameTarget(t, Triple(0, "http://b/list.m3u", "")))
        assertFalse(SyncGuard.sameTarget(t, Triple(1, "http://a/list.m3u", "")))
    }

    @Test fun idsAreNeverReused() {
        assertEquals(6L, SyncGuard.nextId(5, 3))
        assertEquals(4L, SyncGuard.nextId(0, 3))
        assertEquals(9L, SyncGuard.nextId(8, 8))
    }

    @Test fun forgetMatchesExactId() {
        assertTrue(Prefs.belongsTo("ua_2", 2))
        assertFalse(Prefs.belongsTo("ua_12", 2))
        assertTrue(Prefs.belongsTo("fmt_2_m:TF1", 2))
        assertFalse(Prefs.belongsTo("fmt_12_m:TF1", 2))
        assertTrue(Prefs.belongsTo("ap_fmt_2_m:TF1", 2)); assertFalse(Prefs.belongsTo("ap_fmt_12_m:TF1", 2))
        assertTrue(Prefs.belongsTo("ap_history_2", 2)); assertFalse(Prefs.belongsTo("ap_history_12", 2))
        assertFalse(Prefs.belongsTo("cg_1a2b_2", 2))
        assertTrue(Prefs.belongsTo("known_groups0_2", 2))
    }

    @Test fun syncNeverWritesUserColumns() {
        assertTrue((Db.SYNC_COLUMNS intersect Db.USER_COLUMNS).isEmpty())
        assertTrue((Db.GUIDE_COLUMNS intersect Db.USER_COLUMNS).isEmpty())
        assertFalse("epg" in Db.SYNC_COLUMNS || "name" in Db.SYNC_COLUMNS || "epg" in Db.GUIDE_COLUMNS)
    }

    @Test fun updatesWaitTheirTurn() {
        val q = SyncQueue<List<String>> { a, b -> a + b }
        assertTrue(q.offer("2/g", listOf("guide")))
        // asked while one runs: kept, not refused, and the same request twice is one
        assertFalse(q.offer("1/p", listOf("a")))
        assertFalse(q.offer("1/p", listOf("b")))
        assertEquals(1, q.queued)
        assertEquals("1/p" to listOf("a", "b"), q.done())
        assertTrue(q.busy)
        assertNull(q.done())
        assertFalse(q.busy)
        // two threads offering at once: one starts
        val started = java.util.concurrent.atomic.AtomicInteger()
        val q2 = SyncQueue<Int> { a, _ -> a }
        val ts = (1..8).map { i -> Thread { if (q2.offer("$i", i)) started.incrementAndGet() } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(1, started.get())
    }

    @Test fun aDueGuideIsNotHiddenByADuePlaylist() {
        val now = 1_800_000_000_000L
        val old = now - 25 * 3_600_000L
        assertEquals(true to true, SyncGuard.plan(now, old, old, 24, 24, false, false, false, true))
        assertEquals(true to false, SyncGuard.plan(now, old, now, 24, 24, false, false, false, true))
        assertEquals(false to true, SyncGuard.plan(now, now, old, 24, 24, false, false, false, true))
        // no source: never a guide
        assertEquals(true to false, SyncGuard.plan(now, old, old, 24, 24, false, false, true, false))
        // a date in the future (a clock that was wrong): due, not "for years"
        assertEquals(true to true, SyncGuard.plan(now, now + 10 * 365 * 86_400_000L, now + 10 * 365 * 86_400_000L, 24, 24, false, false, false, true))
    }

    @Test fun aClearedGuideIsDownloadedAgain() {
        val k = { has: Boolean -> SyncGuard.epgValidatorKey(1, "http://e/x.xml", 1, 7, 0, true, 300, 42, has) }
        assertNotEquals(k(true), k(false))
        // the days left out last time are needed now: no conditional request
        val now = 1_000_000_000_000L; val day = 86_400_000L
        assertTrue(SyncGuard.mayAskConditionally(now, 2 * day, 0))
        assertTrue(SyncGuard.mayAskConditionally(now, 2 * day, now + 2 * day))
        assertFalse(SyncGuard.mayAskConditionally(now + 3 * day, 2 * day, now + 2 * day))
    }

    @Test fun collapseIsRefused() {
        assertFalse(SyncGuard.mayReplace(1500, 40000, -1))
        assertTrue(SyncGuard.mayReplace(39000, 40000, -1))
        assertTrue(SyncGuard.mayReplace(5, 0, -1))
        assertTrue(SyncGuard.mayReplace(3, 10, -1))
        // the same short list twice in a row: the provider's list did shrink
        assertTrue(SyncGuard.mayReplace(1500, 40000, 1480))
        assertFalse(SyncGuard.mayReplace(0, 10, -1))
    }

    @Test fun categoriesLostAreNoticed() {
        assertTrue(Xtream.groupsLost(true, 12000, 40))
        assertFalse(Xtream.groupsLost(true, 0, 1))
        assertFalse(Xtream.groupsLost(false, 12000, 40))
        assertFalse(Xtream.groupsLost(true, 12000, 1))
    }

    private class Sink : M3u.Sink {
        val all = ArrayList<M3u.Entry>()
        override fun add(e: M3u.Entry) { all += e }
    }

    @Test fun listCutInTheMiddleIsFlagged() {
        val cut = "#EXTM3U\n#EXTINF:-1,A\nhttp://h/a\n#EXTINF:-1,B"
        assertTrue(M3u.parse(ByteArrayInputStream(cut.toByteArray()), Sink(), "http://h/get.php").cut)
        assertFalse(M3u.parse(ByteArrayInputStream((cut + "\nhttp://h/b\n").toByteArray()), Sink(), "http://h/get.php").cut)
    }

    @Test fun directivesOfADroppedEntryDoNotLeak() {
        val s = Sink()
        M3u.parse(ByteArrayInputStream("#EXTM3U\n#EXTINF:-1,A\n#EXTVLCOPT:http-user-agent=UA1\n#EXTINF:-1,B\nhttp://b/1\n".toByteArray()), s, "http://h/get.php")
        assertEquals(1, s.all.size)
        assertNull(s.all[0].opts?.userAgent)
    }

    // ---- the guide

    private class Rows : Xmltv.Sink {
        val progs = ArrayList<Triple<String, Long, Long>>()
        val titles = ArrayList<String>()
        override fun channel(ch: String, name: String, src: String) {}
        override fun logo(ch: String, url: String) {}
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) { progs += Triple(ch, start, stop); titles += title }
    }

    private fun chan(id: Long, name: String, epg: String = "", key: String = "k$id") =
        Channel(id, id.toInt(), name, null, "G", "http://h/$id.ts", epg, null, 0, null, null, key, null, null)

    private val at = 1_796_153_400_000L   // 2026-12-01 19:30 UTC

    private fun parse(xml: String, st: Xmltv.State, from: Long = 0, to: Long = Long.MAX_VALUE): Pair<Rows, Xmltv.Stats> {
        val rows = Rows()
        return rows to Xmltv.parse(xml.byteInputStream(), st, rows, from, to, 0, "src", keepDesc = true, parser = StaxPull())
    }

    @Test fun nameMatchIsKeyedByChannelKey() {
        val st = Xmltv.State(listOf(chan(1, "TF1", key = "m:TF1"), chan(2, "M6", key = "m:M6")))
        parse("""<tv><channel id="tf1.fr"><display-name>TF1</display-name></channel>
            <programme channel="tf1.fr" start="20261201193000 +0000" stop="20261201203000 +0000"><title>News</title></programme></tv>""", st)
        assertEquals(mapOf("m:TF1" to "tf1.fr"), st.updates)
    }

    @Test fun programmesAllOutsideTheWindowAreNoGuide() {
        val xml = """<tv><programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>X</title></programme></tv>"""
        val tenYears = 10 * 365 * 86_400_000L
        val (_, s) = parse(xml, Xmltv.State(listOf(chan(1, "A", "a"))), from = at - tenYears - 86_400_000L, to = at - tenYears)
        assertEquals(0, s.inWindow)
        assertFalse(Xmltv.usable(s))
        assertTrue(s.cutAhead)
        val (_, ok) = parse(xml, Xmltv.State(listOf(chan(1, "A", "a"))))
        assertTrue(Xmltv.usable(ok) && ok.complete && !ok.cutAhead)
    }

    @Test fun aDocumentWithoutItsEndIsToldApart() {
        val (_, s) = parse("""<x><programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>X</title></programme></x>""",
            Xmltv.State(listOf(chan(1, "A", "a"))))
        assertFalse(s.complete)
    }

    @Test fun markupInsideTextIsRead() {
        val (r, s) = parse("""<tv><programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>Foo <i>bar</i></title><desc>Part 1<br/>Part 2</desc></programme></tv>""",
            Xmltv.State(listOf(chan(1, "A", "a"))))
        assertEquals(1, s.kept)
        assertEquals("Foo bar", r.titles[0])
    }

    @Test fun emptyNamesNeverMatch() {
        val c = chan(1, "▬▬▬")
        val st = Xmltv.State(listOf(c))
        parse("""<tv><channel id="x.y"><display-name></display-name></channel><channel id="hd"><display-name>HD</display-name></channel>
            <programme channel="x.y" start="20261201193000 +0000" stop="20261201203000 +0000"><title>X</title></programme></tv>""", st)
        assertEquals("", c.epg)
        assertTrue(st.updates.isEmpty())
    }

    @Test fun isoAndSpacedDates() {
        assertEquals(at, Xmltv.time(" 20261201203000 +0100"))
        assertEquals(at, Xmltv.time("2026-12-01T20:30:00+01:00"))
        assertEquals(at, Xmltv.time("2026-12-01T19:30:00Z"))
    }

    @Test fun openProgrammeIsNotStretchedOverAHole() {
        val (r, _) = parse("""<tv><programme channel="a" start="20261201193000 +0000"><title>News</title></programme>
            <programme channel="a" start="20261203053000 +0000"><title>Morning</title></programme></tv>""", Xmltv.State(listOf(chan(1, "A", "a"))))
        assertEquals(at + Xmltv.OPEN_END_MS, r.progs[0].third)
    }

    @Test fun overlapsAreClipped() {
        val h = 3_600_000L; val t = 20 * h
        val a = listOf(Program(t, t + 2 * h, "A"), Program(t + h, t + h + h / 2, "B"), Program(t + 2 * h, t + 3 * h, "C"))
        val tidy = Epg.tidy(a)
        assertEquals(listOf(t to t + h, t + h to t + h + h / 2, t + 2 * h to t + 3 * h), tidy.map { it.start to it.stop })
        // the same start twice: once, and walking forward reaches the last
        val b = Epg.tidy(listOf(Program(t, t + h, "X"), Program(t + h, t + 2 * h, "News"), Program(t + h, t + 2 * h, "Weather"), Program(t + 2 * h, t + 3 * h, "Film")))
        assertEquals(listOf("X", "News", "Film"), b.map { it.title })
    }

    @Test fun dayNamesAcrossTheClockChange() {
        val keep = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"))
            val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").apply { timeZone = TimeZone.getTimeZone("Europe/Paris") }
            val now = f.parse("2027-03-28 10:00")!!.time
            assertEquals(1L, Time.dayOffset(f.parse("2027-03-29 08:00")!!.time, now))
            assertEquals(2L, Time.dayOffset(f.parse("2027-03-30 08:00")!!.time, now))
            assertEquals(-1L, Time.dayOffset(f.parse("2027-03-28 12:00")!!.time, f.parse("2027-03-29 10:00")!!.time))
        } finally { TimeZone.setDefault(keep) }
    }
}
