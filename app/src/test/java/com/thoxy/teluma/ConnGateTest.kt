package com.thoxy.teluma

import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.Retry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** B7: the new channel's connection waits for the old one to close; H2: which film errors are tried again. */
class ConnGateTest {
    @Test fun newStreamWaitsForTheOldConnection() {
        val gate = ConnGate(waitMs = 3_000)
        val old = gate.next()
        gate.opening("panel", old)
        val zap = gate.next()
        val opened = CountDownLatch(1)
        var waited = -1L
        val t = Thread { waited = gate.opening("panel", zap); opened.countDown() }
        t.start()
        // still open: the new request is held back
        assertEquals(false, opened.await(200, TimeUnit.MILLISECONDS))
        gate.closed("panel", old)
        assertTrue(opened.await(2, TimeUnit.SECONDS))
        assertTrue(waited in 150..2_500)
        assertEquals(1, gate.openTo("panel"))
    }

    @Test fun sameStreamAndOtherHostsDoNotWait() {
        val gate = ConnGate(waitMs = 5_000)
        val g = gate.next()
        gate.opening("panel", g)
        // an HLS playlist beside its segment, or another server: at once
        assertTrue(gate.opening("panel", g) < 100)
        val g2 = gate.next()
        assertTrue(gate.opening("cdn", g2) < 100)
        gate.closed("panel", g); gate.closed("panel", g); gate.closed("cdn", g2)
        assertEquals(0, gate.openTo("panel"))
    }

    @Test fun anAccountWithRoomDoesNotWait() {
        val gate = ConnGate(waitMs = 1_000)
        val old = gate.next()
        gate.opening("panel", old)
        // two connections allowed, one in use: the new stream opens beside the old one closing
        assertTrue(gate.opening("panel", gate.next(wait = false)) < 100)
        // the next channel of an account with a single connection waits again, for both older ones
        assertTrue(gate.opening("panel", gate.next()) >= 900)
    }

    @Test fun aConnectionThatNeverClosesOnlyDelays() {
        val gate = ConnGate(waitMs = 300)
        gate.opening("panel", gate.next())
        val waited = gate.opening("panel", gate.next())
        assertTrue(waited in 250..2_000)
    }

    @Test fun filmRetries() {
        // network error, timeout, 5xx: three tries, further apart
        assertEquals(2_000L, Retry.vodDelayMs(false, 0, 1))
        assertEquals(5_000L, Retry.vodDelayMs(false, 503, 2))
        assertEquals(10_000L, Retry.vodDelayMs(false, 408, 3))
        assertNull(Retry.vodDelayMs(false, 0, 4))
        // what another try would not change
        assertNull(Retry.vodDelayMs(true, 0, 1))
        assertNull(Retry.vodDelayMs(false, 404, 1))
        assertNull(Retry.vodDelayMs(false, 403, 1))
        // an account at its connection limit: given time
        assertEquals(5_000L, Retry.vodDelayMs(false, 458, 1))
        // a catch-up asked again at another minute is still the same item; films go by address
        assertEquals(Retry.itemKey(Playing.CATCHUP, "a", "k", 1L), Retry.itemKey(Playing.CATCHUP, "b", "k", 1L))
        assertNotEquals(Retry.itemKey(Playing.VOD, "a", null, null), Retry.itemKey(Playing.VOD, "b", null, null))
    }
}
