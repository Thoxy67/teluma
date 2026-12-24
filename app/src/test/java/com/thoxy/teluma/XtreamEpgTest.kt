package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Xmltv
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.data.XtreamEpg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** D7: the panel's own guide (get_simple_data_table / get_short_epg) for the channels XMLTV left empty. */
class XtreamEpgTest {
    private fun b(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    @Test fun listingsParsed() {
        val body = """{"epg_listings":[
            {"id":"1","title":"${b("Le Journal")}","description":"${b("Les titres — été")}","start":"2026-12-01 20:00:00","end":"2026-12-01 20:30:00","start_timestamp":"1796155200","stop_timestamp":"1796157000"},
            {"id":"2","title":"News","start_timestamp":1796157000,"stop_timestamp":1796160600},
            {"id":"3","title":"${b("Bad")}","start_timestamp":"1796160600","stop_timestamp":"1796160600"},
            {"id":"4","start_timestamp":"1796160600","stop_timestamp":"1796164200"}]}"""
        val l = Xtream.parseEpg(body)!!
        assertEquals(2, l.size)
        assertEquals("Le Journal" to "Les titres — été", l[0].title to l[0].desc)
        assertEquals(1_796_155_200_000L to 1_796_157_000_000L, l[0].start to l[0].stop)
        // not base64: kept as written
        assertEquals("News", l[1].title)
        assertEquals(0, Xtream.parseEpg("""{"epg_listings":[]}""")!!.size)
        assertNull(Xtream.parseEpg("<html>"))
        assertNull(Xtream.parseEpg("""{"user_info":{}}"""))
    }

    private class Rows : Xmltv.Sink {
        val rows = ArrayList<Pair<String, String>>()
        override fun channel(ch: String, name: String, src: String) {}
        override fun logo(ch: String, url: String) {}
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) { rows += ch to title }
    }

    private fun chan(id: Long, epg: String, sid: String?) = Channel(id, id.toInt(), "C$id", null, "G", "http://h/$id.ts", epg, null, 0, null, sid, "k$id", null)

    @Test fun onlyChannelsWithoutGuide() {
        val served = chan(1, "tf1.fr", "1"); val unknownId = chan(2, "m6.fr", "2"); val noId = chan(3, "", "3"); val noSid = chan(4, "", null)
        val st = Xmltv.State(listOf(served, unknownId, noId, noSid))
        st.filled += "tf1.fr"
        val asked = ArrayList<Pair<String, Boolean>>()
        val w = Rows()
        val n = XtreamEpg.fill({ sid, full ->
            asked += sid to full
            // this panel has no full table: get_short_epg only
            if (full) null else listOf(Xtream.Prog(1_000_000, 2_000_000, "P$sid", "d"), Xtream.Prog(1_000_000, 2_000_000, "dup", null))
        }, listOf(served, unknownId, noId, noSid), st, w, 0, Long.MAX_VALUE, keepDesc = true)
        assertEquals(2, n)
        // the full table is asked once, then what is on and next for every channel
        assertEquals(listOf("2" to true, "2" to false, "3" to false), asked)
        assertEquals(listOf("m6.fr" to "P2", "x:3" to "P3"), w.rows)
        // the channel without a guide id gets the panel's key, kept for the next updates
        assertEquals(mapOf("k3" to "x:3"), st.updates)
    }

    @Test fun panelWithoutGuideIsNotAskedForEveryChannel() {
        val chans = (1L..100L).map { chan(it, "", "$it") }
        // the panel is asked from several threads at once
        val asked = AtomicInteger()
        val n = XtreamEpg.fill({ _, _ -> asked.incrementAndGet(); emptyList() }, chans, Xmltv.State(chans), Rows(), 0, Long.MAX_VALUE, true)
        assertEquals(0, n)
        assertEquals(XtreamEpg.GIVE_UP_AFTER, asked.get())
    }

    /** The loop as it was before requests went in parallel (one channel after the other): what fill must still give. */
    private fun sequential(src: XtreamEpg.Source, chans: List<Channel>, xs: Xmltv.State, w: Xmltv.Sink): Int {
        val todo = ArrayList<Pair<String, String>>()
        val used = HashSet<String>()
        for (c in chans) {
            val sid = c.sid ?: continue
            if (c.epg.isNotEmpty() && c.epg in xs.filled) continue
            var key = c.epg
            if (key.isEmpty() || !used.add(key)) { key = "x:$sid"; used += key }
            if (key != c.epg) { c.epg = key; xs.updates[c.key] = key }
            todo += sid to key
            if (todo.size >= XtreamEpg.MAX_CHANNELS) break
        }
        var full = true; var count = 0; var asked = 0
        for ((sid, key) in todo) {
            if (asked >= XtreamEpg.GIVE_UP_AFTER && count == 0) break
            asked++
            var list = try { src.epg(sid, full) } catch (_: java.io.IOException) { null }
            if (list == null && full) { full = false; list = try { src.epg(sid, false) } catch (_: java.io.IOException) { null } }
            if (list.isNullOrEmpty()) continue
            val seen = HashSet<Long>()
            for (p in list) { if (!seen.add(p.start)) continue; w.add(key, p.start, p.stop, p.title.trim(), p.desc); count++ }
            xs.filled += key
        }
        return count
    }

    /** Both ways over the same panel: same count, same rows in the same order, same keys given to the channels. */
    private fun same(n: Int, panel: (String, Boolean) -> List<Xtream.Prog>?) {
        val a = (1L..n.toLong()).map { chan(it, if (it % 7 == 0L) "dup.id" else "", "$it") }
        val b = (1L..n.toLong()).map { chan(it, if (it % 7 == 0L) "dup.id" else "", "$it") }
        val sa = Xmltv.State(a); val sb = Xmltv.State(b)
        val wa = Rows(); val wb = Rows()
        val asked = ConcurrentHashMap.newKeySet<Pair<String, Boolean>>()
        val na = XtreamEpg.fill({ sid, full -> asked += sid to full; panel(sid, full) }, a, sa, wa, 0, Long.MAX_VALUE, true)
        val nb = sequential({ sid, full -> panel(sid, full) }, b, sb, wb)
        assertEquals(nb, na)
        assertEquals(wb.rows, wa.rows)
        assertEquals(sb.updates, sa.updates)
        assertEquals(sb.filled, sa.filled)
        assertTrue(asked.size <= XtreamEpg.MAX_CHANNELS + 4)
    }

    private fun progs(sid: String, n: Int) = (0 until n).map { Xtream.Prog(1_000_000L * it, 1_000_000L * (it + 1), "P$sid-$it", null) }

    @Test fun parallelGivesWhatOneByOneGave() {
        // a panel with the full table
        same(60) { sid, full -> if (full) progs(sid, 3) else progs(sid, 1) }
        // without it: short guides for every channel, the full table asked once
        same(60) { sid, full -> if (full) null else progs(sid, 2) }
        // the full table failing from the 6th channel on (within a group of requests): the rest asked short
        same(60) { sid, full -> if (full && sid.toInt() >= 6) throw java.io.IOException("down") else progs(sid, if (full) 3 else 1) }
        // nothing for the first 19, then programmes: no give-up
        same(60) { sid, _ -> if (sid.toInt() < 20) emptyList() else progs(sid, 2) }
        // nothing for the first 20: given up after them
        same(60) { sid, _ -> if (sid.toInt() <= 20) emptyList() else progs(sid, 2) }
        // more channels than are asked
        same(200) { sid, _ -> progs(sid, 1) }
    }

    @Test fun fullTableAskedOnceWhenThePanelHasNone() {
        val chans = (1L..30L).map { chan(it, "", "$it") }
        val asked = ConcurrentHashMap.newKeySet<Pair<String, Boolean>>()
        XtreamEpg.fill({ sid, full -> asked += sid to full; if (full) null else progs(sid, 1) }, chans, Xmltv.State(chans), Rows(), 0, Long.MAX_VALUE, true)
        assertEquals(setOf("1" to true), asked.filter { it.second }.toSet())
        assertEquals(30, asked.count { !it.second })
    }

    @Test fun timeoutsStopTheFill() {
        val chans = (1L..100L).map { chan(it, "", "$it") }
        // a panel that hangs from the start: one channel asked, not the short guide on top, not the next ones
        val asked = AtomicInteger()
        val n = XtreamEpg.fill({ _, _ -> asked.incrementAndGet(); throw java.net.SocketTimeoutException("Read timed out") }, chans, Xmltv.State(chans), Rows(), 0, Long.MAX_VALUE, true)
        assertEquals(0, n); assertEquals(1, asked.get())
        // a panel that starts hanging after two channels: what came is written, the fill stops with the chunk that timed out
        val asked2 = AtomicInteger()
        val w = Rows()
        val m = XtreamEpg.fill({ sid, _ ->
            asked2.incrementAndGet()
            if (sid.toInt() <= 2) progs(sid, 1) else throw java.net.SocketTimeoutException("Read timed out")
        }, chans, Xmltv.State(chans), w, 0, Long.MAX_VALUE, true)
        assertEquals(2, m)
        assertTrue(asked2.get() <= XtreamEpg.PARALLEL + 1)
    }
}
