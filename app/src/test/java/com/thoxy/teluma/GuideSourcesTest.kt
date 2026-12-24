package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.SyncGuard
import com.thoxy.teluma.data.Xmltv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream

/** How the sources of one guide update stand beside each other (EPG-11, EPG-13, EPG-23). */
class GuideSourcesTest {
    private class Rows : Xmltv.Sink {
        val progs = ArrayList<Pair<String, String>>()
        override fun channel(ch: String, name: String, src: String) {}
        override fun logo(ch: String, url: String) {}
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) { progs += ch to title }
        override fun mark() = progs.size.toLong()
        override fun rollbackTo(mark: Long) { while (progs.size > mark) progs.removeAt(progs.size - 1) }
    }

    private fun chan(id: Long, name: String, epg: String = "") =
        Channel(id, id.toInt(), name, null, "G", "http://h/$id.ts", epg, null, 0, null, null, "k$id", null)

    private fun prog(ch: String, title: String) =
        """<programme channel="$ch" start="20261201193000" stop="20261201203000"><title>$title</title></programme>"""

    private fun read(st: Xmltv.State, w: Rows, input: InputStream, lang: String = "") =
        Xmltv.source(st, w) { Xmltv.parse(input, st, w, 0, Long.MAX_VALUE, 0, "src", keepDesc = true, parser = StaxPull(), lang = lang) }

    /** the bytes of [head], then a long comment, then a reset connection */
    private fun breaking(head: String): InputStream {
        val body = (head + "<!--" + "x".repeat(400_000)).toByteArray()
        return object : InputStream() {
            var i = 0
            override fun read(): Int = if (i < body.size) body[i++].toInt() and 0xff else throw IOException("reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (i >= body.size) throw IOException("reset")
                val n = minOf(len, body.size - i); System.arraycopy(body, i, b, off, n); i += n; return n
            }
        }
    }

    @Test fun aSourceFailingHalfWayLeavesNothing() {
        val c = chan(1, "TF1")
        val st = Xmltv.State(listOf(c))
        val w = Rows()
        val failed = runCatching {
            read(st, w, breaking("""<tv><channel id="a.tf1"><display-name>TF1</display-name></channel>${prog("a.tf1", "A1")}"""))
        }
        assertTrue(failed.isFailure)
        // its programme and its name match are taken back
        assertTrue(w.progs.isEmpty())
        assertEquals("", c.epg)
        assertTrue(st.updates.isEmpty())
        read(st, w, """<tv><channel id="b.x"><display-name>Other</display-name></channel>${prog("b.x", "B1")}</tv>""".byteInputStream())
        assertTrue(w.progs.isEmpty())
        assertTrue(st.updates.isEmpty())
    }

    @Test fun exactIdInALaterSourceBeatsANameMatch() {
        val c = chan(1, "TF1 HD", "tf1.fr")
        val st = Xmltv.State(listOf(c))
        val w = Rows()
        read(st, w, """<tv><channel id="tf1.b"><display-name>TF1</display-name></channel>${prog("tf1.b", "B")}</tv>""".byteInputStream())
        assertEquals("tf1.b", c.epg)
        read(st, w, """<tv><channel id="tf1.fr"><display-name>TF 1 (France)</display-name></channel>${prog("tf1.fr", "A")}</tv>""".byteInputStream())
        assertEquals("tf1.fr", c.epg)
        assertTrue(st.updates.isEmpty())
        assertTrue("tf1.fr" to "A" in w.progs)
    }

    @Test fun titleInTheDeviceLanguage() {
        val xml = """<tv><programme channel="a" start="20261201193000" stop="20261201203000">
            <title lang="nl">Het Journaal</title><title lang="fr">Le Journal</title></programme></tv>"""
        for ((lang, want) in listOf("fr" to "Le Journal", "de" to "Het Journaal", "" to "Het Journaal")) {
            val w = Rows()
            read(Xmltv.State(listOf(chan(1, "A", "a"))), w, xml.byteInputStream(), lang)
            assertEquals(lang, listOf("a" to want), w.progs)
        }
    }

    @Test fun aClockBehindThisVersionReadsNoGuide() {
        // 2026-12-01 19:30 UTC, and the same moment ten years back (a box that has not set its clock yet)
        val at = 1_796_153_400_000L
        assertTrue(SyncGuard.clockPlausible(at))
        assertFalse(SyncGuard.clockPlausible(at - 3653L * 86_400_000L))
        assertTrue(SyncGuard.clockPlausible(System.currentTimeMillis()))
    }
}
