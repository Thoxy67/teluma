package com.thoxy.teluma

import com.thoxy.teluma.player.QuickStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The short preload of a channel change, and the provider that does not keep up with it. */
class QuickStartTest {
    private fun ms(url: String, live: Boolean = true, set: Int = 1_500, on: Boolean = true) = QuickStart.startMs(url, live, set, on)

    @Test fun onlyLiveChannelsStartEarly() {
        QuickStart.forget()
        assertEquals(500, ms("http://p.tv:80/live/a/b/1.ts"))
        assertEquals(1_500, ms("http://p.tv/movie/a/b/1.mkv", live = false))
        assertEquals(1_500, ms("http://p.tv/live/1.ts", on = false))
        assertEquals(1_500, ms("/storage/shift/1.ts"))
        // the settings already ask for less
        assertEquals(250, ms("http://p.tv/live/1.ts", set = 250))
    }

    @Test fun aServerThatStallsSoonGetsTheWholePreload() {
        QuickStart.forget()
        assertFalse(QuickStart.stalled("http://p.tv/live/1.ts", QuickStart.SOON_MS))
        assertEquals(500, ms("http://p.tv/live/2.ts"))
        assertTrue(QuickStart.stalled("http://u:p@P.tv/live/1.ts", 3_000))
        assertEquals(1_500, ms("http://p.tv/live/2.ts"))
        assertEquals(500, ms("http://other.tv/live/2.ts"))
        QuickStart.forget()
        assertEquals(500, ms("http://p.tv/live/2.ts"))
    }
}
