package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Party
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A watch party's guest follows the host's position, not the host's clock (LINK-07). */
class PartyClockTest {
    @Test fun aGuestWithAClockFortySecondsAheadTargetsTheSamePosition() {
        val host = 1_000_000L
        val guest = host + 40_000
        val c = Party.Clock()
        // a ping: sent at guest 0, answered at host +100 ms, back at guest +200 ms
        c.pong(guest, host + 100, guest + 200)
        assertEquals(-40_000L, c.value)
        // the host was at 10 min, playing, at its own time `host`; 2 s later on the guest
        val t = Party.target(600_000, host, true, guest + 2_000, c.value)
        assertEquals(602_000L, t)
        // paused: where it is, whatever the time
        assertEquals(600_000L, Party.target(600_000, host, false, guest + 9_000, c.value))
    }

    @Test fun withoutAnAnswerTheSmallestDelayIsTaken() {
        val c = Party.Clock()
        // states written at host time `at` arrive at guest time `at - 40 s + delay`
        c.state(1_000_000, 1_000_000 - 40_000 + 900)
        c.state(1_005_000, 1_005_000 - 40_000 + 150)
        assertEquals(40_000L - 150, c.value)
        // a ping answer then wins
        c.pong(0, 40_100, 200)
        assertEquals(40_000L, c.value)
        // a slower round trip does not replace a faster one
        c.pong(0, 99_999, 5_000)
        assertTrue(c.value == 40_000L)
    }
}
