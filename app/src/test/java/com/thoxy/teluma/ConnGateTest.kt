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
    @Test fun anOlderGenerationIsAbortedWhenTheNextStarts() {
        val gate = ConnGate()
        val cut = java.util.concurrent.CountDownLatch(1)
        val g1 = gate.next()
        gate.opening("h", g1)
        // a connection of the first stream that will never close by itself (a stalled provider)
        val stuck = object : ConnGate.Abortable { override fun abort() { gate.closed("h", g1); gate.untrack(this); cut.countDown() } }
        gate.track(stuck, g1)
        val g2 = gate.next()
        assertTrue("cut", cut.await(ConnGate.ABORT_GRACE_MS + 1_000, java.util.concurrent.TimeUnit.MILLISECONDS))
        // the next stream then opens at once instead of waiting out the bound
        assertTrue(gate.opening("h", g2) < 100)
        // a generation allowed to overlap is never cut
        val g3 = gate.next(wait = false)
        val wrong = java.util.concurrent.atomic.AtomicBoolean(false)
        val keep = object : ConnGate.Abortable { override fun abort() { wrong.set(true) } }
        gate.track(keep, g3)
        gate.next()
        Thread.sleep(ConnGate.ABORT_GRACE_MS + 300)
        assertTrue("an overlap allowed was cut", !wrong.get())
    }

    @Test fun aLiveConnectionIsCutWellBeforeAnother() {
        val gate = ConnGate()
        val g1 = gate.next()
        val at = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val both = CountDownLatch(2)
        fun stuck(host: String) = object : ConnGate.Abortable {
            override fun abort() { at[host] = System.nanoTime() / 1_000_000; gate.closed(host, g1); gate.untrack(this); both.countDown() }
        }
        gate.opening("live", g1); gate.track(stuck("live"), g1, live = true)
        gate.opening("film", g1); gate.track(stuck("film"), g1)
        assertTrue(!gate.left(g1))
        val t0 = System.nanoTime() / 1_000_000
        val g2 = gate.next()
        // what still reads the stream left stops by itself; the new one does not
        assertTrue(gate.left(g1) && !gate.left(g2))
        // never beside the old connection: it is closed first
        assertTrue(gate.opening("live", g2) in 10..200)
        assertTrue(both.await(2, TimeUnit.SECONDS))
        assertTrue("live ${at["live"]!! - t0} ms", at["live"]!! - t0 < ConnGate.ABORT_GRACE_MS / 2)
        assertTrue("film ${at["film"]!! - t0} ms", at["film"]!! - t0 >= ConnGate.ABORT_GRACE_MS - 20)
    }

    @Test fun newStreamWaitsForTheOldConnection() {
        val gate = ConnGate(waitMs = 3_000)
        val old = gate.next()
        gate.opening("panel0", old)
        val zap = gate.next()
        val opened = CountDownLatch(1)
        var waited = -1L
        val t = Thread { waited = gate.opening("panel0", zap); opened.countDown() }
        t.start()
        // still open: the new request is held back
        assertEquals(false, opened.await(200, TimeUnit.MILLISECONDS))
        gate.closed("panel0", old)
        assertTrue(opened.await(2, TimeUnit.SECONDS))
        assertTrue(waited in 150..2_500)
        assertEquals(1, gate.openTo("panel0"))
    }

    @Test fun aConnectionSaidClosedTwiceDoesNotHideTheNext() {
        ConnGate.leaving("twice"); ConnGate.left("twice"); ConnGate.left("twice")
        ConnGate.leaving("twice")
        assertTrue(ConnGate.settle("twice", 200) >= 150)
        ConnGate.left("twice")
        assertTrue(ConnGate.settle("twice", 200) < 100)
    }

    @Test fun sameStreamAndOtherHostsDoNotWait() {
        val gate = ConnGate(waitMs = 5_000)
        val g = gate.next()
        gate.opening("panel1", g)
        // an HLS playlist beside its segment, or another server: at once
        assertTrue(gate.opening("panel1", g) < 100)
        val g2 = gate.next()
        assertTrue(gate.opening("cdn1", g2) < 100)
        gate.closed("panel1", g); gate.closed("panel1", g); gate.closed("cdn1", g2)
        assertEquals(0, gate.openTo("panel1"))
    }

    @Test fun anAccountWithRoomDoesNotWait() {
        val gate = ConnGate(waitMs = 1_000)
        val old = gate.next()
        gate.opening("panel2", old)
        // two connections allowed, one in use: the new stream opens beside the old one closing
        assertTrue(gate.opening("panel2", gate.next(wait = false)) < 100)
        // the next channel of an account with a single connection waits again, for both older ones
        assertTrue(gate.opening("panel2", gate.next()) >= 900)
    }

    @Test fun aConnectionThatNeverClosesOnlyDelays() {
        val gate = ConnGate(waitMs = 300)
        gate.opening("panel3", gate.next())
        val waited = gate.opening("panel3", gate.next())
        assertTrue(waited in 250..2_000)
    }

    @Test fun anotherPlayerOrARelayClosingIsWaitedFor() {
        // a player let go (a change of engine): its connection closes a moment later, the new player's first one waits
        val old = ConnGate(waitMs = 3_000)
        old.opening("srv", old.next())
        old.retire()
        val fresh = ConnGate(waitMs = 3_000)
        val g = fresh.next()
        val opened = CountDownLatch(1)
        Thread { fresh.opening("srv", g); opened.countDown() }.start()
        assertEquals(false, opened.await(200, TimeUnit.MILLISECONDS))
        old.closed("srv", 1)
        assertTrue(opened.await(2, TimeUnit.SECONDS))
        // the stream's next connections (segments) do not wait for anything of another player
        old.opening("srv", old.next()); old.retire()
        assertTrue(fresh.opening("srv", g) < 100)
        old.closed("srv", 2)
        // a relay's connection being closed, then closed
        ConnGate.leaving("relayed")
        val t0 = System.currentTimeMillis()
        Thread { Thread.sleep(200); ConnGate.left("relayed") }.start()
        assertTrue(ConnGate.settle("relayed", 3_000) in 150..2_500)
        assertTrue(System.currentTimeMillis() - t0 < 2_500)
        assertTrue(ConnGate.settle("relayed", 3_000) < 100)
        // what cannot be watched closing (mpv) is given a moment
        ConnGate.linger("mpv", 300)
        assertTrue(ConnGate.settle("mpv", 3_000) in 250..1_500)
        assertTrue(ConnGate.settle("mpv", 3_000) < 100)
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
