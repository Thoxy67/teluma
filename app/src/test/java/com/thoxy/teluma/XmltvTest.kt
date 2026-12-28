package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Xmltv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XmltvTest {
    // 2026-12-01 19:30:00 UTC
    private val at = 1_796_153_400_000L

    @Test fun offsetForms() {
        // the same instant however the offset is written
        for (s in listOf("20261201203000 +0100", "20261201203000 +01:00", "20261201203000+0100", "20261201203000 +01",
                "20261201193000 Z", "20261201193000", "20261201193000 +0000", "20261201193000 UTC", "20261201203000 GMT+01:00",
                "20261201143000 -0500", "20261201143000 -05:00", "20261201193000.000 +0000", "20261201223000 +03:00"))
            assertEquals(s, at, Xmltv.time(s))
        // half and quarter hour zones
        assertEquals(at, Xmltv.time("20261202010000 +05:30"))
        assertEquals(at, Xmltv.time("20261202011500 +0545"))
        assertEquals(0L, Xmltv.time("2026120"))
    }

    private class Rows : Xmltv.Sink {
        val progs = ArrayList<Triple<String, Long, Long>>()
        val titles = ArrayList<String>()
        override fun channel(ch: String, name: String, src: String) {}
        override fun logo(ch: String, url: String) {}
        val eps = ArrayList<Int>()
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) { progs += Triple(ch, start, stop); titles += title; eps += ep }
    }

    private fun chan(id: Long, name: String, epg: String = "", tvgName: String? = null) =
        Channel(id, id.toInt(), name, null, "G", "http://h/$id.ts", epg, null, 0, null, null, "k$id", null, tvgName)

    private fun parse(xml: String, vararg chans: Channel, from: Long = 0, to: Long = Long.MAX_VALUE): Pair<Rows, Xmltv.Stats> {
        val rows = Rows()
        val st = Xmltv.State(chans.toList())
        val stats = Xmltv.parse(xml.byteInputStream(), st, rows, from, to, 0, "src", keepDesc = true, parser = StaxPull())
        return rows to stats
    }

    @Test fun colonOffsetInAGuide() {
        val (r, _) = parse("""<tv><channel id="a"><display-name>A</display-name></channel>
            <programme channel="a" start="20261201203000 +01:00" stop="20261201213000 +01:00"><title>News</title></programme></tv>""",
            chan(1, "A", "a"))
        assertEquals(listOf(Triple("a", at, at + 3_600_000L)), r.progs)
    }

    @Test fun programmesWithoutStop() {
        val h = 3_600_000L
        val (r, _) = parse("""<tv>
            <programme channel="a" start="20261201193000 +0000"><title>One</title></programme>
            <programme channel="b" start="20261201193000 +0000"><title>Other channel</title></programme>
            <programme channel="a" start="20261201203000 +0000"><title>Two</title></programme>
            <programme channel="a" start="20261201211500 +0000" stop="20261201220000 +0000"><title>Three</title></programme>
            <programme channel="a" start="20261201220000 +0000"><title>Last</title></programme></tv>""",
            chan(1, "A", "a"), chan(2, "B", "b"))
        val a = r.progs.filter { it.first == "a" }.sortedBy { it.second }
        // each ends where the next of its channel starts, the last one an hour later
        assertEquals(listOf(at to at + h, at + h to at + h + 45 * 60_000L, at + h + 45 * 60_000L to at + 2 * h + 30 * 60_000L,
            at + 2 * h + 30 * 60_000L to at + 3 * h + 30 * 60_000L), a.map { it.second to it.third })
        assertEquals(listOf(Triple("b", at, at + h)), r.progs.filter { it.first == "b" })
    }

    @Test fun openProgrammeOutsideTheWindowIsDropped() {
        val (r, _) = parse("""<tv><programme channel="a" start="20261201193000 +0000"><title>Old</title></programme>
            <programme channel="a" start="20261201203000 +0000"><title>Next</title></programme></tv>""",
            chan(1, "A", "a"), from = at + 3 * 3_600_000L)
        assertTrue(r.progs.isEmpty())
    }

    @Test fun tvgNameMatchesBeforeTheName() {
        // the shown name is decorated, the tvg-name is the guide's display name
        val c = chan(1, "FR | TF1 FHD ◉", tvgName = "TF1 Séries Films")
        val other = chan(2, "Arte")
        val (r, _) = parse("""<tv><channel id="tf1sf.fr"><display-name>TF1 Series Films</display-name></channel>
            <channel id="arte.fr"><display-name>ARTE</display-name></channel>
            <programme channel="tf1sf.fr" start="20261201193000" stop="20261201203000"><title>Film</title></programme>
            <programme channel="arte.fr" start="20261201193000" stop="20261201203000"><title>Doc</title></programme></tv>""", c, other)
        assertEquals("tf1sf.fr", c.epg)
        assertEquals("arte.fr", other.epg)
        assertEquals(setOf("tf1sf.fr", "arte.fr"), r.progs.map { it.first }.toSet())
    }

    @Test fun channelDeclaredAfterTheProgrammes() {
        val c = chan(1, "Late One")
        val (r, _) = parse("""<tv><channel id="x"><display-name>X</display-name></channel>
            <programme channel="x" start="20261201193000" stop="20261201203000"><title>X1</title></programme>
            <channel id="late.1"><display-name>Late One</display-name></channel>
            <programme channel="late.1" start="20261201193000" stop="20261201203000"><title>L1</title></programme></tv>""", c)
        assertEquals("late.1", c.epg)
        assertEquals(listOf("L1"), r.titles)
    }

    @Test fun emptyOrForeignBodyIsNoGuide() {
        val (_, s) = parse("<tv></tv>", chan(1, "A", "a"))
        assertFalse(Xmltv.usable(s))
        val (_, ok) = parse("""<tv><programme channel="z" start="20261201193000" stop="20261201203000"><title>t</title></programme></tv>""", chan(1, "A", "a"))
        // programmes for none of our channels: still a guide (it replaces the old one)
        assertTrue(Xmltv.usable(ok))
    }

    @Test fun accentsAreIgnoredInNames() {
        assertEquals(Xmltv.norm("TF1 Series Films"), Xmltv.norm("TF1 Séries Films"))
        assertEquals(Xmltv.norm("Canal+ Décalé"), Xmltv.norm("CANAL+ DECALE"))
    }

    @Test fun decorationsAreLeftOutOfNames() {
        for (n in listOf("UK - BBC One", "|UK| BBC One", "[UK] BBC One", "(UK) BBC One", "UK: BBC One", "UK| BBC One", "BBC One ᴴᴰ", "BBC One Full HD",
                "BBC One Ultra HD", "BBC One H.265", "BBC One 1080i", "BBC One HDR10", "BBC One 8K", "BBC One 50 FPS", "BBC One [Geo-blocked]", "BBC One (720p) [Not 24/7]"))
            assertEquals(n, "bbcone", Xmltv.norm(n))
        // no code, no quality: names
        assertEquals("abc", Xmltv.norm("ABC"))
        assertEquals("kidsmovies", Xmltv.norm("Kids - Movies"))
        assertEquals("sat1", Xmltv.norm("SAT.1"))
    }

    private fun guide(vararg ids: Pair<String, String>) = "<tv>" + ids.joinToString("") { (id, name) -> "<channel id=\"$id\"><display-name>$name</display-name></channel>" } +
        ids.joinToString("") { (id, _) -> "<programme channel=\"$id\" start=\"20261201193000\" stop=\"20261201203000\"><title>T</title></programme>" } + "</tv>"

    @Test fun feedsOfAChannelShareItsGuide() {
        val a = chan(1, "Arte", "arte.de@sd"); val b = chan(2, "Other name", "bfm.fr")
        parse(guide("ARTE.de" to "ARTE Deutsch", "BFM.fr@HD" to "BFM"), a, b)
        assertEquals("arte.de", a.epg); assertEquals("bfm.fr@hd", b.epg)
    }

    @Test fun aChannelWithoutProgrammesTakesItsTwins() {
        val hd = chan(1, "|FR| Alpha HD", "alpha.fr"); val uhd = chan(2, "|FR| Alpha 4K", "alpha4k.fr"); val es = chan(3, "|ES| Alpha 4K", "alpha4k.es"); val two = chan(4, "|FR| Alpha 2 HD", "alpha2.fr")
        val xml = "<tv>" + listOf("alpha.fr", "alpha4k.fr", "alpha4k.es", "alpha2.fr").joinToString("") { "<channel id=\"$it\"><display-name>$it</display-name></channel>" } +
            "<programme channel=\"alpha.fr\" start=\"20261201193000\" stop=\"20261201203000\"><title>T</title></programme></tv>"
        parse(xml, hd, uhd, es, two)
        assertEquals("alpha.fr", uhd.epg); assertEquals("alpha4k.es", es.epg); assertEquals("alpha2.fr", two.epg)
    }

    @Test fun aNameOfAnotherCountryIsAnotherChannel() {
        val pk = chan(1, "|PK| Channel Five"); val be = chan(2, "|BE| Une Chaine"); val none = chan(3, "Channel Five"); val ar = chan(4, "|AR| Channel Five HD")
        parse(guide("channelfive.uk" to "Channel Five", "unechaine.fr" to "Une Chaine"), pk, be, none, ar)
        assertEquals("", pk.epg)
        // neighbours that watch the same channels, and channels of no known country, still get it
        assertEquals("unechaine.fr", be.epg); assertEquals("channelfive.uk", none.epg); assertEquals("channelfive.uk", ar.epg)
    }

    @Test fun aNameOfSeveralCountriesGoesToItsOwn() {
        val uk = chan(1, "UK| Discovery"); val de = chan(2, "Discovery HD", "discohd.de"); val none = chan(3, "Discovery")
        parse(guide("discovery.pl" to "Discovery", "discovery.uk" to "Discovery", "discovery.de" to "Discovery", "tf1.fr" to "TF1", "zdf.de" to "ZDF"), uk, de, none)
        assertEquals("discovery.uk", uk.epg)
        assertEquals("discovery.de", de.epg)
        // nothing said: the country the guide is mostly about
        assertEquals("discovery.de", none.epg)
    }

    @Test fun programmeReferencesAreNoEpisodes() {
        assertEquals(0, Xmltv.episodeOther("crid", "crid://bds.tv/e12345"))
        assertEquals(0, Xmltv.episodeOther("dd_progid", "EP01234567.0042"))
        assertEquals(Xmltv.packEp(1, 5), Xmltv.episodeOther("sxxexx", "S01E05"))
        assertEquals(Xmltv.packEp(1, 5), Xmltv.episodeOther(null, "S01E05"))
        assertEquals(Xmltv.packEp(0, 44), Xmltv.episodeOther("onscreen", "Ep. 44"))
    }

    @Test fun episodeNumbers() {
        assertEquals(Xmltv.packEp(1, 5), Xmltv.episodeNs("0.4."))
        assertEquals(Xmltv.packEp(3, 10), Xmltv.episodeNs(" 2/5 . 9/12 . 0/1 "))
        assertEquals(Xmltv.packEp(0, 5), Xmltv.episodeNs(".4."))
        assertEquals(Xmltv.packEp(2, 0), Xmltv.episodeNs("1.."))
        assertEquals(0, Xmltv.episodeNs("..0/2"))
        assertEquals(Xmltv.packEp(1, 5), Xmltv.episodeOnscreen("S01E05"))
        assertEquals(Xmltv.packEp(1, 5), Xmltv.episodeOnscreen("S1 E5"))
        assertEquals(Xmltv.packEp(12, 3), Xmltv.episodeOnscreen("Season 12 Episode 3"))
        assertEquals(Xmltv.packEp(2, 7), Xmltv.episodeOnscreen("2x07"))
        assertEquals(Xmltv.packEp(0, 44), Xmltv.episodeOnscreen("Ep. 44"))
        assertEquals(0, Xmltv.episodeOnscreen("Pilot"))
        assertEquals(1, Xmltv.season(Xmltv.packEp(1, 5))); assertEquals(5, Xmltv.episode(Xmltv.packEp(1, 5)))
        val fmt = { s: Int, e: Int -> "S$s E$e" }
        assertEquals("S1 E5", com.thoxy.teluma.data.Epg.episodeLabel(Xmltv.packEp(1, 5), fmt))
        assertEquals("E5", com.thoxy.teluma.data.Epg.episodeLabel(Xmltv.packEp(0, 5), fmt))
        assertEquals(null, com.thoxy.teluma.data.Epg.episodeLabel(0, fmt))
        assertEquals("S1 E5 · Plot", com.thoxy.teluma.data.Epg.withEpisode("S1 E5", "Plot"))
        assertEquals("S1 E5", com.thoxy.teluma.data.Epg.withEpisode("S1 E5", null))
        assertEquals("Plot", com.thoxy.teluma.data.Epg.withEpisode(null, "Plot"))
    }

    @Test fun episodeNumInAGuide() {
        val (r, _) = parse("""<tv>
            <programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>Show</title>
              <episode-num system="onscreen">S09E09</episode-num><episode-num system="xmltv_ns">0.4.</episode-num></programme>
            <programme channel="a" start="20261201203000 +0000" stop="20261201213000 +0000"><title>Other</title>
              <episode-num system="onscreen">S2 E3</episode-num></programme>
            <programme channel="a" start="20261201213000 +0000" stop="20261201223000 +0000"><title>News</title></programme></tv>""",
            chan(1, "A", "a"))
        // xmltv_ns first, onscreen when it is the only one
        assertEquals(listOf(Xmltv.packEp(1, 5), Xmltv.packEp(2, 3), 0), r.eps)
    }

    @Test fun duplicateProgrammesOnce() {
        val (r, _) = parse("""<tv>
            <programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>News</title></programme>
            <programme channel="a" start="20261201203000 +0000" stop="20261201213000 +0000"><title>Film</title></programme>
            <programme channel="a" start="20261201193020 +0000" stop="20261201203000 +0000"><title>News.</title></programme>
            <programme channel="a" start="20261201203000 +0000" stop="20261201213000 +0000"><title>film</title></programme>
            <programme channel="b" start="20261201193000 +0000" stop="20261201203000 +0000"><title>News</title></programme>
            <programme channel="a" start="20261201193000 +0000" stop="20261201203000 +0000"><title>Weather</title></programme></tv>""",
            chan(1, "A", "a"), chan(2, "B", "b"))
        // the repeats of channel a are gone; another channel or another title at that time stays
        assertEquals(listOf("News", "Film", "News", "Weather"), r.titles)
    }
}
