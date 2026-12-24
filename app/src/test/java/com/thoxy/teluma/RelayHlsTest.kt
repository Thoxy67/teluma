package com.thoxy.teluma

import com.thoxy.teluma.feature.link.RelaySession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** A relayed HLS channel keeps its variant playlist however many segments come after it (LINK-04). */
class RelayHlsTest {
    @Test fun aVariantPlaylistSurvivesManySegments() {
        val r = RelaySession("tok", "ch", "http://h/master.m3u8", emptyMap())
        val master = r.rewrite("http://h/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow/index.m3u8\n")
        val id = Regex("/u/(\\d+)\\.m3u8").find(master)!!.groupValues[1].toInt()
        val segs = (1..5000).joinToString("\n") { "#EXTINF:6,\nseg$it.ts" }
        r.rewrite("http://h/low/index.m3u8", "#EXTM3U\n$segs\n")
        assertEquals("http://h/low/index.m3u8", r.uriOf(id))
        // the newest segments are still known
        assertNotNull(r.uriOf(id + 5000))
    }
}

/** A relayed stream that fails is asked again while its device serves it (RELAY-PERF-01). */
class PlaybackRelayRetryTest {
    @Test fun retriesThenGivesUp() {
        val p = com.thoxy.teluma.player.Playback
        assertEquals(listOf(300L, 1_000L, 2_000L, 4_000L, null), (1..5).map { p.relayRetry(true, true, it) })
        assertEquals(null, p.relayRetry(false, true, 1))
        assertEquals(null, p.relayRetry(true, false, 1))
    }
}

/** A relayed stream starts with a margin, raised after stalls, never above what the player loads (RELAY-PERF-04). */
class RelayMarginTest {
    @Test fun marginGrowsAndStaysReachable() {
        var e = com.thoxy.teluma.player.RELAY_START_EXTRA_MS
        val seen = ArrayList<Long>()
        repeat(6) { seen += e; e = com.thoxy.teluma.player.relayRaise(e, 3_000) }
        assertEquals(listOf(1_500L, 3_000L, 4_500L, 5_000L, 5_000L, 5_000L), seen)
        // start 1.5 s + 1.5 s extra = 3 s wanted; never above the min buffer the player loads
        assertEquals(3_000_000L, com.thoxy.teluma.player.relayWantUs(1_500, 1_500_000, 15_000))
        assertEquals(4_500_000L, com.thoxy.teluma.player.relayWantUs(1_500, 8_000_000, 5_000))
    }
}
