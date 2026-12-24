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
        // straight from the device for sure (its own endpoint's link), it is fresh at once, whatever its clock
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

    /** LINK-5: the local network proves nothing by itself, but for a device of 1.2, which has no other way to be proven. */
    @Test fun aMessageOfTheLocalNetworkMustBeProvenToo() {
        assertTrue(LinkInbox.lanProves(1, pinned = false))
        // its key is known: it has been updated since, an old message of it is a copy
        assertTrue(!LinkInbox.lanProves(1, pinned = true))
        assertTrue(!LinkInbox.lanProves(2, pinned = false))
        assertTrue(!LinkInbox.lanProves(null, pinned = false))
    }

    /** LINK-4: timers that did not run for long: the device was in standby. */
    @Test fun aLongGapBetweenTicksIsStandby() {
        assertTrue(!Link.slept(0, 5_000_000))
        assertTrue(!Link.slept(1_000, 1_000 + Link.TICK_MS))
        // a busy moment of a small box
        assertTrue(!Link.slept(1_000, 1_000 + 3 * Link.TICK_MS))
        assertTrue(Link.slept(1_000, 1_000 + 60_000))
    }

    /** LINK-12: a refused connection says a device is gone only if it was really at that address last. */
    @Test fun anAddressLeftBehindIsNotADeviceGone() {
        val lan = "192.168.1.20:47834"
        val t = 1_000_000L
        assertTrue(!Link.elsewhere("tv", lan, t, t, emptyList()))
        // the slower copy of its last status
        assertTrue(!Link.elsewhere("tv", lan, t, t + 2_000, emptyList()))
        // heard since through the Internet
        assertTrue(Link.elsewhere("tv", lan, t, t + 30_000, emptyList()))
        // announced here: at the same address, at another one; another device at its address
        assertTrue(!Link.elsewhere("tv", lan, t, t, listOf("tv" to lan, "tab" to "192.168.1.21:47834")))
        assertTrue(Link.elsewhere("tv", lan, t, t, listOf("tv" to "192.168.1.33:47834")))
        assertTrue(Link.elsewhere("tv", lan, t, t, listOf("tab" to "192.168.1.20:47834")))
    }

    /** LINK-9: the same announce every 15 s is no news. */
    @Test fun onlyWhatChangesIsNews() {
        fun n(addr: String = "1:1", group: String? = "g", name: String = "TV", at: Long = 100_000) = com.thoxy.teluma.feature.link.LinkLan.Nearby("tv", name, addr, group, at)
        val lan = com.thoxy.teluma.feature.link.LinkLan
        assertTrue(lan.isNews(null, n()))
        assertTrue(!lan.isNews(n(), n(at = 115_000)))
        assertTrue(lan.isNews(n(), n(addr = "1:2")) && lan.isNews(n(), n(group = null)) && lan.isNews(n(), n(name = "Box")))
        // silent for more than a minute: it is back
        assertTrue(lan.isNews(n(), n(at = 161_000)))
    }
}
