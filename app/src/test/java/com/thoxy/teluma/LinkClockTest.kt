package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkClock
import com.thoxy.teluma.feature.link.LinkInbox
import com.thoxy.teluma.feature.link.LinkInbox.Verdict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What is fresh among the group's messages, whatever the devices' clocks say (GATE-01). */
class LinkClockTest {
    private var mono = 1_000_000L
    private var wall = 1_800_000_000_000L
    private val keepMono = LinkClock.mono
    private val keepWall = LinkClock.wall

    @Before fun clocks() { LinkClock.mono = { mono }; LinkClock.wall = { wall } }
    @After fun restore() { LinkClock.mono = keepMono; LinkClock.wall = keepWall }

    @Test fun statusFromADeviceFortyFiveSecondsBehindIsCounted() {
        val inbox = LinkInbox()
        // its clock is 45 s behind ours: once proven (it echoes our nonce), its messages are fresh
        val nonce = inbox.issue()
        assertEquals(Verdict.FRESH, inbox.judge("b", "s1", 1, wall - 45_000, direct = false, echo = nonce))
        mono += 10_000; wall += 10_000
        assertEquals(Verdict.FRESH, inbox.judge("b", "s1", 2, wall - 45_000, direct = false, echo = null))
        // a message it really wrote 40 s ago (its clock) is stale
        assertEquals(Verdict.STALE, inbox.judge("b", "s1", 3, wall - 45_000 - 40_000, direct = false, echo = null))
        // over the local network it is fresh at once, whatever its clock
        assertEquals(Verdict.FRESH, inbox.judge("c", "s9", 1, wall - 11 * 365 * 86_400_000L, direct = true, echo = null))
    }

    @Test fun anUnprovenStatusIsOnlyUnproven() {
        val inbox = LinkInbox()
        // a relay's kept copy, or a device not yet proven: neither fresh nor dropped
        assertEquals(Verdict.UNPROVEN, inbox.judge("b", "s1", 1, wall, direct = false, echo = null))
        // an echo of a nonce that is not ours, or too old, proves nothing
        assertEquals(Verdict.UNPROVEN, inbox.judge("b", "s1", 2, wall, direct = false, echo = "deadbeef"))
        val old = inbox.issue()
        mono += Link.MAX_AGE_MS + 1
        assertEquals(Verdict.UNPROVEN, inbox.judge("b", "s1", 3, wall, direct = false, echo = old))
        // the same message twice (two ways): handled once
        assertEquals(Verdict.DUP, inbox.judge("b", "s1", 3, wall, direct = false, echo = old))
    }

    @Test fun aClockJumpForwardDoesNotStaleThePeers() {
        val inbox = LinkInbox()
        val nonce = inbox.issue()
        assertEquals(Verdict.FRESH, inbox.judge("b", "s1", 1, wall, direct = false, echo = nonce))
        // NTP sets this device's date a year forward; one second passed
        wall += 365 * 86_400_000L; mono += 1_000
        // its messages now look a year old: stale (counted, never followed), not lost, until a new echo proves them again
        assertEquals(Verdict.STALE, inbox.judge("b", "s1", 2, wall - 365 * 86_400_000L, direct = false, echo = null))
        val again = inbox.issue()
        assertEquals(Verdict.FRESH, inbox.judge("b", "s1", 3, wall - 365 * 86_400_000L, direct = false, echo = again))
        assertEquals(Verdict.FRESH, inbox.judge("b", "s1", 4, wall - 365 * 86_400_000L, direct = false, echo = null))
        // the nonce was said a moment ago on the monotonic clock: what tells "heard lately"
        assertNotNull(inbox.issuedAt(again))
        assertNull(inbox.issuedAt(null))
    }

    @Test fun intervalsRunOnTheMonotonicClock() {
        // a peer heard now stays online when the date jumps a year
        val peer = Link.Peer("b")
        peer.seen = LinkClock.now()
        wall += 365 * 86_400_000L; mono += 1_000
        assertTrue(peer.online && peer.holding)
        mono += Link.HOLD_MS
        assertTrue(!peer.holding)
        // never heard: never online, even right after boot
        mono = 5
        assertTrue(!Link.Peer("c").online)
    }
}
