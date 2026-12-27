package com.thoxy.teluma

import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.MediaSegment
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.feature.IntroMark
import com.thoxy.teluma.feature.IntroMarks
import com.thoxy.teluma.feature.KeyStore
import com.thoxy.teluma.feature.NewEpisodes
import com.thoxy.teluma.feature.NextUp
import com.thoxy.teluma.feature.Skips
import com.thoxy.teluma.feature.StillWatching
import com.thoxy.teluma.feature.seriesId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Skip intro, next episode, new episodes and "Still watching?" (Teluma additions). */
class VodComfortTest {

    private class MapStore : KeyStore {
        val m = HashMap<String, String>()
        override fun get(k: String) = m[k]
        override fun put(k: String, v: String?) { if (v == null) m.remove(k) else m[k] = v }
    }

    private fun json(name: String): Map<String, Any?> =
        @Suppress("UNCHECKED_CAST") (Json.parse(javaClass.getResourceAsStream("/vod/$name")!!.reader().readText()) as Map<String, Any?>)

    // ---- intro

    @Test fun introMarkedOnceOfferedOnEveryEpisode() {
        val store = MapStore()
        val marks = IntroMarks(store)
        val dark = seriesId(3, "v:501")
        assertNull(marks.of(dark))
        // "Intro starts here" at 0:42, "Intro ends here" at 1:12
        val half = marks.markStart(dark, 42_000)
        assertFalse("only the start: nothing offered yet", half.complete)
        assertFalse(half.offers(50_000))
        val m = marks.markEnd(dark, 72_000)
        assertEquals(IntroMark(42_000, 72_000), m)
        // read again (another episode of the series, another session): the same mark
        val again = IntroMarks(store).of(dark)!!
        assertEquals(m, again)
        assertFalse(again.offers(41_999))
        assertTrue(again.offers(42_000))
        assertTrue(again.offers(70_000))
        assertFalse("its last second: not worth a skip", again.offers(71_500))
        assertFalse(again.offers(80_000))
        // another series knows nothing of it
        assertNull(marks.of(seriesId(3, "v:502")))
        assertNull(marks.of(seriesId(4, "v:501")))
        marks.clear(dark)
        assertNull(marks.of(dark))
    }

    @Test fun introEndAloneStartsAtTheBeginning() {
        val marks = IntroMarks(MapStore())
        val m = marks.markEnd("s", 65_000)
        assertEquals(IntroMark(0, 65_000), m)
        assertTrue(m.offers(0))
        // a start marked after it moves the start, the end stays
        assertEquals(IntroMark(10_000, 65_000), marks.markStart("s", 10_000))
        // a start marked past the end drops the end
        val late = marks.markStart("s", 70_000)
        assertEquals(-1L, late.endMs)
        assertFalse(late.complete)
        // an end marked before the start: from the beginning of the file
        assertEquals(IntroMark(0, 30_000), marks.markEnd("s", 30_000))
    }

    @Test fun introBounds() {
        assertFalse("a slip of the key", IntroMark(10_000, 11_000).complete)
        assertFalse("a whole chapter", IntroMark(0, 20 * 60_000L).complete)
        assertNull(IntroMark.decode("garbage"))
        assertNull(IntroMark.decode(null))
    }

    private fun seg(t: Int, a: Long, b: Long) = MediaSegment(t, a, b)

    @Test fun jellyfinMediaSegments() {
        // ticks of 100 ns; unknown types left out; sorted
        assertEquals(listOf(seg(MediaSegment.RECAP, 0, 45_000), seg(MediaSegment.INTRO, 61_200, 151_250), seg(MediaSegment.COMMERCIAL, 900_000, 930_000),
            seg(MediaSegment.CREDITS, 2_500_000, 2_600_000), seg(MediaSegment.PREVIEW, 2_600_000, 2_650_000)), Jellyfin.parseMediaSegments(json("jellyfin_segments.json")))
        assertTrue(Jellyfin.parseMediaSegments(mapOf("Items" to emptyList<Any>())).isEmpty())
        assertTrue(Jellyfin.parseMediaSegments(null).isEmpty())
    }

    @Test fun introSkipperPluginFormats() {
        // current releases: /Episode/{id}/Timestamps, seconds, Valid false = not found
        assertEquals(listOf(seg(MediaSegment.INTRO, 12_480, 91_200), seg(MediaSegment.CREDITS, 2_510_000, 2_580_500), seg(MediaSegment.PREVIEW, 2_580_500, 2_600_000)),
            Jellyfin.parsePluginSegments(json("introskipper_timestamps.json")))
        // /Episode/{id}/IntroSkipperSegments: IntroStart / IntroEnd
        assertEquals(listOf(seg(MediaSegment.INTRO, 30_000, 95_500)), Jellyfin.parsePluginSegments(json("introskipper_segments.json")))
        // older releases: /Episode/{id}/IntroTimestamps(/v1), one object
        assertEquals(listOf(seg(MediaSegment.INTRO, 5_100, 66_300)), Jellyfin.parseIntroTimestamps(json("introskipper_introtimestamps.json")))
        assertTrue(Jellyfin.parseIntroTimestamps(json("introskipper_introtimestamps_none.json")).isEmpty())
    }

    /** A Jellyfin server in memory answering by path. */
    private class Srv(val routes: Map<String, String>) : Jellyfin.Transport {
        val asked = ArrayList<String>()
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Jellyfin.Reply {
            val path = url.removePrefix("http://jf:8096").substringBefore('?')
            asked += path
            assertTrue("the token goes in the header", headers["Authorization"].orEmpty().contains("Token=\"tok\""))
            return routes[path]?.let { Jellyfin.Reply(200, it) } ?: Jellyfin.Reply(404, "")
        }
    }

    private fun text(name: String) = javaClass.getResourceAsStream("/vod/$name")!!.reader().readText()
    private fun jf(srv: Srv) = Jellyfin("http://jf:8096", Jellyfin.Account("u1", "tok", "alice", "dev"), "Box", srv)

    @Test fun segmentSourcesProbedInOrderThenRemembered() {
        // a 10.9 server with an older Intro Skipper: no MediaSegments, the plugin's IntroTimestamps/v1
        val v1 = text("introskipper_introtimestamps.json")
        val srv = Srv(mapOf("/Episode/ep1/IntroTimestamps/v1" to v1, "/Episode/ep2/IntroTimestamps/v1" to v1))
        val c = jf(srv)
        val (src, l) = c.segments("ep1")
        assertEquals(Jellyfin.SEG_PLUGIN_INTRO_V1, src)
        assertEquals(listOf(seg(MediaSegment.INTRO, 5_100, 66_300)), l)
        assertEquals(listOf("/MediaSegments/ep1", "/Episode/ep1/Timestamps", "/Episode/ep1/IntroSkipperSegments", "/Episode/ep1/IntroTimestamps/v1"), srv.asked)
        // the next episode asks the source that worked first, and only it
        srv.asked.clear()
        assertEquals(Jellyfin.SEG_PLUGIN_INTRO_V1, c.segments("ep2", src).first)
        assertEquals(listOf("/Episode/ep2/IntroTimestamps/v1"), srv.asked)
        // a 10.10 server where the plugin feeds MediaSegments: asked first, nothing else
        val srv2 = Srv(mapOf("/MediaSegments/ep1" to text("jellyfin_segments.json"), "/Episode/ep1/Timestamps" to text("introskipper_timestamps.json")))
        assertEquals(Jellyfin.SEG_MEDIA, jf(srv2).segments("ep1").first)
        assertEquals(1, srv2.asked.size)
        // a current plugin on a server without MediaSegments: its Timestamps
        val srv4 = Srv(mapOf("/Episode/ep1/Timestamps" to text("introskipper_timestamps.json")))
        assertEquals(Jellyfin.SEG_PLUGIN_TIMESTAMPS, jf(srv4).segments("ep1").first)
        // nothing anywhere: every source once, none remembered
        val srv3 = Srv(emptyMap())
        val (none, empty) = jf(srv3).segments("x")
        assertEquals(Jellyfin.SEG_NONE, none)
        assertTrue(empty.isEmpty())
        assertEquals(Jellyfin.SEG_SOURCES.size, srv3.asked.size)
    }

    @Test fun chaptersAsALastResort() {
        @Suppress("UNCHECKED_CAST")
        val chapters = json("jellyfin_chapters.json")["Chapters"] as List<Any?>
        assertEquals(90_000L to 180_000L, Jellyfin.introChapter(chapters))
        assertNull(Jellyfin.introChapter(listOf(mapOf("Name" to "Intro End", "StartPositionTicks" to 10L), mapOf("Name" to "B", "StartPositionTicks" to 900000000L))))
        assertNull("an intro chapter last: no end", Jellyfin.introChapter(listOf(mapOf("Name" to "Intro", "StartPositionTicks" to 0L))))
        assertNull(Jellyfin.introChapter(null))
    }

    @Test fun whatTheButtonOffers() {
        val server = listOf(seg(MediaSegment.RECAP, 0, 45_000), seg(MediaSegment.INTRO, 61_200, 151_250), seg(MediaSegment.CREDITS, 2_500_000, 2_600_000))
        val user = IntroMark(10_000, 50_000)
        assertEquals(MediaSegment.RECAP, Skips.at(20_000, server, user)!!.type)
        assertNull("between segments", Skips.at(55_000, server, user))
        assertEquals(MediaSegment.INTRO, Skips.at(100_000, server, user)!!.type)
        assertEquals(MediaSegment.CREDITS, Skips.at(2_550_000, server, user)!!.type)
        // the server's intro wins over the viewer's mark; without a server intro the mark is used
        assertNull(Skips.at(30_000, listOf(seg(MediaSegment.INTRO, 61_200, 151_250)), user))
        assertEquals(seg(MediaSegment.INTRO, 10_000, 50_000), Skips.at(30_000, listOf(seg(MediaSegment.CREDITS, 2_500_000, 2_600_000)), user))
        assertEquals(seg(MediaSegment.INTRO, 10_000, 50_000), Skips.at(30_000, emptyList(), user))
        assertNull(Skips.at(30_000, emptyList(), IntroMark(10_000, -1)))
        // the credits are skipped by themselves by a setting of their own
        assertTrue(Skips.auto(seg(MediaSegment.INTRO, 0, 5_000), others = true, credits = false))
        assertTrue(Skips.auto(seg(MediaSegment.COMMERCIAL, 0, 5_000), others = true, credits = false))
        assertFalse(Skips.auto(seg(MediaSegment.CREDITS, 0, 5_000), others = true, credits = false))
        assertTrue(Skips.auto(seg(MediaSegment.CREDITS, 0, 5_000), others = false, credits = true))
        assertFalse(Skips.auto(seg(MediaSegment.INTRO, 0, 5_000), others = false, credits = true))
        // a scene after the ending is kept; without one the episode ends, and the next follows
        val ending = seg(MediaSegment.CREDITS, 1_300_000, 1_390_000)
        assertFalse(Skips.last(ending, 1_420_000)); assertEquals(1_390_000L, Skips.target(ending, 1_420_000))
        assertTrue(Skips.last(ending, 1_394_000)); assertEquals(1_393_500L, Skips.target(ending, 1_394_000))
        assertTrue("length unknown", Skips.last(ending, 0)); assertEquals(1_390_000L, Skips.target(ending, 0))
        assertEquals(5_000L, Skips.target(seg(MediaSegment.INTRO, 0, 5_000), 6_000))
        assertFalse("too short to offer", seg(MediaSegment.INTRO, 0, 1_500).offers(100))
    }

    // ---- next episode

    private fun ep(s: Int, n: Int) = Episode("$s$n", s, n, "S$s E$n", "http://x/series/u/p/$s$n.mp4", null, null, 2700)
    private val eps = listOf(ep(1, 1), ep(1, 2), ep(1, 3), ep(2, 1))
    private fun prog(e: Episode, pos: Long, dur: Long = 2_700_000) = Progress(e.key, pos, dur, e.title, null, e.url)

    @Test fun nextUpGoesOnAfterAWatchedEpisode() {
        assertEquals("nothing played: the first", eps[0], NextUp.of(eps, emptyList()))
        assertEquals("stopped in the middle: the same one", eps[1], NextUp.of(eps, listOf(prog(eps[1], 1_000_000))))
        // under 3 minutes left counts as watched: the next one, across seasons
        assertEquals(eps[2], NextUp.of(eps, listOf(prog(eps[1], 2_600_000))))
        assertEquals(eps[3], NextUp.of(eps, listOf(prog(eps[2], 2_690_000))))
        // the latest progress decides (the list comes the latest first)
        assertEquals(eps[1], NextUp.of(eps, listOf(prog(eps[1], 600_000), prog(eps[2], 2_699_000))))
        // progress of another series is ignored
        val other = Episode("x", 1, 1, "x", "http://x/other.mp4", null, null, 0)
        assertEquals(eps[0], NextUp.of(eps, listOf(prog(other, 2_699_000))))
        // the last episode watched: offered again until the provider adds one
        assertEquals(eps[3], NextUp.of(eps, listOf(prog(eps[3], 2_699_000))))
        assertNull(NextUp.of(emptyList(), emptyList()))
    }

    @Test fun anEpisodePlayedToItsEndOffersTheNextOne() {
        // what Playback keeps when an episode ends: watched, so "Resume" moves on (it used to keep 0 / 0: the same one)
        val ended = NextUp.ended(eps[1].key, 2_700_000, eps[1].title, null, eps[1].url)
        assertTrue(ended.watched)
        assertFalse(ended.resumable)
        assertEquals(eps[2], NextUp.of(eps, listOf(ended)))
        // a length the engine did not know still counts as watched
        assertTrue(NextUp.ended("k", 0, "", null, "").watched)
    }

    // ---- new episodes

    @Test fun newEpisodesBadge() {
        val store = MapStore()
        val ne = NewEpisodes(store)
        val s = seriesId(1, "v:600")
        val now = 1_000_000_000L
        // never watched: the provider's count alone shows nothing
        ne.known(s, 10, watching = false, now = now)
        assertFalse(ne.hasNew(s))
        // an episode played with 10 listed
        ne.watched(s, 10)
        assertFalse(ne.hasNew(s))
        // the provider lists 12 later: badge
        ne.known(s, 12, watching = true, now = now + 1)
        assertTrue(ne.hasNew(s))
        assertTrue(NewEpisodes(store).hasNew(s))
        // watched again: gone
        ne.watched(s, 12)
        assertFalse(ne.hasNew(s))
        // one removed by the provider: no badge either
        ne.known(s, 11, watching = true, now = now + 2)
        assertFalse(ne.hasNew(s))
    }

    @Test fun seriesWatchedBeforeStartsWithoutBadge() {
        val ne = NewEpisodes(MapStore())
        // in the history from before this was kept: what it has now is the reference
        ne.known("old", 8, watching = true, now = 5)
        assertFalse(ne.hasNew("old"))
        ne.known("old", 9, watching = true, now = 6)
        assertTrue(ne.hasNew("old"))
    }

    @Test fun backgroundCheckAtMostEverySixHours() {
        val ne = NewEpisodes(MapStore())
        val t0 = 10L * NewEpisodes.CHECK_MS
        assertTrue(ne.due("s", t0))
        ne.known("s", 3, watching = true, now = t0)
        assertFalse(ne.due("s", t0 + NewEpisodes.CHECK_MS - 1))
        assertTrue(ne.due("s", t0 + NewEpisodes.CHECK_MS))
    }

    // ---- still watching

    @Test fun stillWatchingAfterThreeAutoplays() {
        val sw = StillWatching()
        // E1 started by hand; E2, E3, E4 come on by themselves
        for (i in 1..3) { assertFalse("autoplay $i", sw.mustAsk(true)); sw.autoplayed() }
        // E4 ends: the question before E5
        assertTrue(sw.mustAsk(true))
        assertFalse("switched off in the settings", sw.mustAsk(false))
        sw.answered()
        assertFalse(sw.mustAsk(true))
        assertEquals(0, sw.autoplays)
    }

    @Test fun aKeyResetsTheCount() {
        val sw = StillWatching()
        sw.autoplayed(); sw.autoplayed()
        sw.userActivity()
        sw.autoplayed(); sw.autoplayed()
        assertFalse(sw.mustAsk(true))
        sw.autoplayed()
        assertTrue(sw.mustAsk(true))
        assertTrue(StillWatching(limit = 1).apply { autoplayed() }.mustAsk(true))
    }
}
