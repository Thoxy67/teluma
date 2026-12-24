package com.thoxy.teluma

import com.thoxy.teluma.feature.link.IrohNode
import com.thoxy.teluma.feature.link.IrohTransport
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkClock
import com.thoxy.teluma.feature.link.LinkTransport
import com.thoxy.teluma.feature.link.LinkTransport.Kind
import com.thoxy.teluma.feature.link.iroh.Iroh
import com.thoxy.teluma.feature.link.pick
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The iroh way's pure parts: what a status teaches, which way a message takes, datagrams, the start (docs/iroh.md). */
class IrohTransportTest {
    private var clock = 1_000_000L
    @Before fun setUp() { LinkClock.mono = { clock } }
    @After fun tearDown() { LinkClock.mono = { android.os.SystemClock.elapsedRealtime() } }

    private val A = "a".repeat(64)
    private val B = "b0".repeat(32)

    /** a fake endpoint: what the transport asked of it, in order */
    private class Node : IrohNode {
        val calls = ArrayList<String>()
        var accept = true
        override val id = "f".repeat(64)
        override val addr = "f".repeat(64) + " relay:https://r.example/"
        override fun send(peer: String, data: ByteArray, reliable: Boolean, token: Long): Boolean {
            calls += "send ${peer.take(4)} ${if (reliable) "stream" else "datagram"} ${data.size} #$token"; return accept
        }
        override fun connect(addr: String): Boolean { calls += "connect ${addr.take(4)}"; return true }
        /** the addresses it was told are of the group (kept apart from [calls]: nothing is dialed) */
        val known = ArrayList<String>()
        override fun know(addr: String): Boolean { known += addr; return true }
        override fun disconnect(peer: String): Boolean { calls += "disconnect ${peer.take(4)}"; return true }
        override fun joinRoom(secret: ByteArray): ByteArray? { calls += "room"; return ByteArray(32) }
        override fun leave(topic: ByteArray): Boolean { calls += "leave"; return true }
        override fun networkChange(): Boolean { calls += "netchange"; return true }
        override fun close() { calls += "close" }
    }

    private fun transport(node: Node, ups: MutableList<String?> = ArrayList()) =
        IrohTransport(node = { node }, roomKey = ByteArray(32), onMessage = { _, _ -> }, onUp = { _, ep -> ups += ep }, onNeighbor = { })

    // ---- what a status teaches

    @Test fun anEndpointIsLearntFromWellFormedFieldsOnly() {
        assertEquals(A to "$A relay:https://r/ 1.2.3.4:5", IrohTransport.parse(mapOf("ik" to A, "ia" to "$A relay:https://r/ 1.2.3.4:5")))
        assertEquals(A to null, IrohTransport.parse(mapOf("ik" to A)))
        // a version without iroh says neither: nothing learnt
        assertNull(IrohTransport.parse(mapOf("nk" to A)))
        assertNull(IrohTransport.parse(mapOf("ik" to A.uppercase())))
        assertNull(IrohTransport.parse(mapOf("ik" to A.take(63))))
        assertNull(IrohTransport.parse(mapOf("ik" to 42L)))
        // an address that is not that endpoint's, on two lines, or too long: the id alone
        assertEquals(A to null, IrohTransport.parse(mapOf("ik" to A, "ia" to "$B 1.2.3.4:5")))
        assertEquals(A to null, IrohTransport.parse(mapOf("ik" to A, "ia" to "$A\n1.2.3.4:5")))
        assertEquals(A to null, IrohTransport.parse(mapOf("ik" to A, "ia" to A + " x".repeat(400))))
    }

    @Test fun aLinkSpeaksForADeviceOnlyWhenItIsThatDevicesEndpoint() {
        // its status names the link's endpoint, or an earlier one did
        assertTrue(IrohTransport.bound(A, A, null))
        assertTrue(IrohTransport.bound(A, null, A))
        // anyone can open a link and hand over an old sealed message read on a relay
        assertFalse(IrohTransport.bound(B, A, A))
        assertFalse(IrohTransport.bound(B, null, null))
        assertFalse(IrohTransport.bound(null, A, A))
    }

    @Test fun learningKeepsTheAddressAndDialsAPeerNotLinked() {
        val node = Node(); val t = transport(node); t.start()
        val p = Link.Peer("d1")
        t.learn(p, A, "$A relay:https://r/")
        assertEquals(A, p.addrs["iroh"])
        assertEquals(mapOf("d1" to "$A relay:https://r/"), t.known())
        assertEquals(listOf("connect aaaa"), node.calls)
        // not again before its time (15 s, then longer)
        t.learn(p, A, null); assertEquals(1, node.calls.size)
        // the endpoint is told once that this one is of the group (LINK-8: strangers are held to less)
        assertEquals(listOf("$A relay:https://r/"), node.known)
        clock += 15_000; t.nudge(p); assertEquals(2, node.calls.size)
        clock += 15_000; t.nudge(p); assertEquals(2, node.calls.size)
        clock += 15_000; t.nudge(p); assertEquals(3, node.calls.size)
        // linked: nothing to dial
        t.onEvent(Iroh.Event.PeerUp(A, true))
        assertTrue(t.reaches(p))
        clock += 600_000; t.nudge(p); assertEquals(3, node.calls.size)
    }

    @Test fun keptEndpointsRoundTrip() {
        val m = mapOf("d1" to "$A relay:https://r/ 1.2.3.4:5", "d2" to B)
        assertEquals(m, IrohTransport.readKnown(IrohTransport.writeKnown(m)))
        assertEquals(emptyMap<String, String>(), IrohTransport.readKnown("garbage\nd3 nothex"))
    }

    @Test fun theDeviceSecretIsKept() {
        var saved = ""
        val s = IrohTransport.secret("") { saved = it }
        assertEquals(32, s.size)
        assertTrue(IrohTransport.secret(saved) { error("not saved again") }.contentEquals(s))
        // the room's secret comes from the group key, not from the code
        assertEquals(32, IrohTransport.roomSecret(ByteArray(32)).size)
        assertFalse(IrohTransport.roomSecret(ByteArray(32)).contentEquals(IrohTransport.roomSecret(ByteArray(32) { 1 })))
    }

    // ---- the way a message takes

    private class Way(override val name: String, override val room: Boolean, override var up: Boolean, val reach: Set<String>, val know: Set<String> = emptySet()) : LinkTransport {
        override fun start() {}
        override fun close() {}
        override fun reaches(peer: Link.Peer) = peer.id in reach
        override fun knows(peer: Link.Peer) = peer.id in know
        override fun broadcast(sealed: ByteArray, kind: Kind, done: (Boolean) -> Unit) = done(false)
        override fun direct(peer: Link.Peer, sealed: ByteArray, kind: Kind, done: (Boolean) -> Unit) = done(false)
    }

    @Test fun theWayIsTheNearestThatReachesThenTheRooms() {
        val p = Link.Peer("d1")
        val lan = Way("lan", false, true, setOf("d1"))
        val iroh = Way("iroh", false, true, setOf("d1"), setOf("d1"))
        val nostr = Way("nostr", true, true, emptySet())
        assertEquals(listOf("lan", "iroh", "nostr"), pick(listOf(lan, iroh, nostr), p).map { it.name })
        // away from home: its link, then the relays
        val away = Way("lan", false, true, emptySet())
        assertEquals(listOf("iroh", "nostr"), pick(listOf(away, iroh, nostr), p).map { it.name })
        // no link up: the relays, the link is not dialed for it while they work
        val down = Way("iroh", false, true, emptySet(), setOf("d1"))
        assertEquals(listOf("nostr"), pick(listOf(away, down, nostr), p).map { it.name })
        // the relays down (or off): a way that knows the device tries it (iroh dials)
        nostr.up = false
        assertEquals(listOf("iroh", "nostr"), pick(listOf(away, down, nostr), p).map { it.name })
        assertEquals(listOf("iroh"), pick(listOf(away, down), p).map { it.name })
        // a device on 1.2 (no endpoint): only the relays
        assertEquals(listOf("nostr"), pick(listOf(away, Way("iroh", false, true, emptySet()), nostr), p).map { it.name })
    }

    @Test fun aKeyPressIsADatagramUnlessItIsTooBig() {
        assertFalse(IrohTransport.reliable(Kind.QUICK, 200))
        assertFalse(IrohTransport.reliable(Kind.QUICK, IrohTransport.DATAGRAM_MAX))
        assertTrue(IrohTransport.reliable(Kind.QUICK, IrohTransport.DATAGRAM_MAX + 1))
        assertTrue(IrohTransport.reliable(Kind.RELIABLE, 10))

        val node = Node(); val t = transport(node); t.start()
        val p = Link.Peer("d1").apply { addrs["iroh"] = A }
        t.onEvent(Iroh.Event.PeerUp(A, true))
        val done = ArrayList<Boolean>()
        t.direct(p, ByteArray(300), Kind.QUICK) { done += it }
        t.direct(p, ByteArray(1500), Kind.QUICK) { done += it }
        t.direct(p, ByteArray(300), Kind.RELIABLE) { done += it }
        assertEquals(listOf("send aaaa datagram 300 #1", "send aaaa stream 1500 #2", "send aaaa stream 300 #3"), node.calls)
        // each send's fate, by its token: a failure is a delivery failure
        t.onEvent(Iroh.Event.Sent(A, 2, true)); t.onEvent(Iroh.Event.Sent(A, 1, false))
        assertEquals(listOf(true, false), done)
        // closed: what waits fails
        t.close(); assertEquals(listOf(true, false, false), done)
    }

    @Test fun aSendTheEndpointRefusesFailsAtOnce() {
        val node = Node().apply { accept = false }; val t = transport(node); t.start()
        var got: Boolean? = null
        t.direct(Link.Peer("d1").apply { addrs["iroh"] = A }, ByteArray(10), Kind.RELIABLE) { got = it }
        assertEquals(false, got)
        // a device whose endpoint is not known: not this way's
        t.direct(Link.Peer("d2"), ByteArray(10), Kind.RELIABLE) { got = !it }
        assertEquals(true, got)
    }

    // ---- the start

    @Test fun aStartDialsTheKnownDevicesAndDoesNotWaitForTheRoom() {
        val node = Node(); val ups = ArrayList<String?>()
        val t = transport(node, ups)
        t.seed(mapOf("tv" to "$A relay:https://r/ 192.168.1.43:4444", "tab" to B))
        assertEquals(setOf("$A relay:https://r/ 192.168.1.43:4444", B), IrohTransport.plan(t.known()).toSet())
        t.start()
        // every known device is dialed at once, with its last address; the room is not joined by the start
        assertEquals(setOf("connect aaaa", "connect b0b0"), node.calls.toSet())
        assertFalse(t.inRoom); assertFalse(t.up)
        val tv = Link.Peer("tv").apply { addrs["iroh"] = A }
        assertFalse(t.reaches(tv))
        // the first link up is the way up (everyone's status is asked for, straight from that device too)
        t.onEvent(Iroh.Event.PeerUp(A, true))
        assertTrue(t.up); assertTrue(t.reaches(tv)); assertEquals(listOf<String?>(A), ups)
        t.onEvent(Iroh.Event.Relay(true, "https://r/")); assertEquals(listOf(A, null), ups)
        t.onEvent(Iroh.Event.PeerDown(A, "closed")); assertFalse(t.reaches(tv)); assertTrue(t.up)
        // the room, when wanted, joins in the background
        t.room(true); t.room(true)
        assertEquals(1, node.calls.count { it == "room" }); assertTrue(t.inRoom)
        t.room(false); assertFalse(t.inRoom)
    }

    @Test fun afterANetworkChangeALinkThatSaysNothingIsDialedAgain() {
        val node = Node(); val t = transport(node)
        t.seed(mapOf("tv" to "$A relay:https://r/", "tab" to B)); t.start(); node.calls.clear()
        t.onEvent(Iroh.Event.PeerUp(A, true)); t.onEvent(Iroh.Event.PeerUp(B, true))
        clock += 100
        val changed = clock
        clock += 1_500
        // the TV answered the status asked for after the change; the tablet did not
        t.onEvent(Iroh.Event.Message(A, ByteArray(1), true))
        clock += 2_500
        t.recheck(changed)
        assertEquals(listOf("disconnect b0b0", "connect b0b0"), node.calls)
        assertTrue(t.reaches(Link.Peer("tv").apply { addrs["iroh"] = A }))
        assertFalse(t.reaches(Link.Peer("tab").apply { addrs["iroh"] = B }))
    }

    @Test fun aQuietLinkNeitherReachesNorDelivers() {
        val node = Node(); val t = transport(node); t.start()
        val tv = Link.Peer("tv").apply { addrs["iroh"] = A }
        t.onEvent(Iroh.Event.PeerUp(A, true))
        assertTrue(t.reaches(tv))
        clock += 20_000; t.onEvent(Iroh.Event.Message(A, ByteArray(1), true))
        clock += 20_000; assertTrue(t.reaches(tv))
        // nothing for 25 s: QUIC may still think it up, writes on it still "go"
        clock += 6_000; assertFalse(t.reaches(tv))
        var got: Boolean? = null
        t.direct(tv, ByteArray(10), Kind.RELIABLE) { got = it }
        t.onEvent(Iroh.Event.Sent(A, 1, true))
        assertEquals(false, got)
        // the tick dials it again
        node.calls.clear(); t.recheck(clock - IrohTransport.QUIET_MS)
        assertEquals(listOf("disconnect aaaa", "connect aaaa"), node.calls)
    }

    @Test fun theRoomIsForPairingAndLostDevicesOnly() {
        // without Nostr, nothing else finds a device away from home: always
        assertTrue(IrohTransport.roomWanted(nostr = false, nostrUp = false, upForMs = 0, links = 3, missing = 0))
        // with Nostr up, never (its relays find the devices, and their statuses say the endpoints)
        assertFalse(IrohTransport.roomWanted(true, true, 3_600_000, 0, 2))
        // Nostr down: after a while, while a device is missing
        assertFalse(IrohTransport.roomWanted(true, false, 5_000, 0, 1))
        assertTrue(IrohTransport.roomWanted(true, false, IrohTransport.ROOM_WAIT_MS, 0, 0))
        assertTrue(IrohTransport.roomWanted(true, false, IrohTransport.ROOM_WAIT_MS, 2, 1))
        assertFalse(IrohTransport.roomWanted(true, false, IrohTransport.ROOM_WAIT_MS, 2, 0))
    }
}

/** A remote's typed text (`text {s}`, as 1.2 named it) does not hide the sender's session (it then could never be proven). */
class LinkEnvelopeTest {
    @Test fun aBodyWithItsOwnSKeepsTheSession() {
        val text = Link.envelope(mapOf("t" to "text", "to" to "tv", "s" to "hello"), "me", "sess1", 7, 1000)
        assertEquals("hello", text["s"])
        assertEquals("sess1", Link.sessionOf(text))
        val st = Link.envelope(mapOf("t" to "st"), "me", "sess1", 8, 1000)
        assertFalse(st.containsKey("ss"))
        assertEquals("sess1", Link.sessionOf(st))
        // a 1.2 device's message: its session where it always was
        assertEquals("old", Link.sessionOf(mapOf("v" to 1L, "s" to "old")))
    }

    @Test fun aDeviceWhoseServerIsElsewhereHasLeftThisNetwork() {
        assertFalse(Link.movedAway("192.168.1.20:4000", "192.168.1.20:4000"))
        // another port on the same address: still here (its server came back)
        assertFalse(Link.movedAway("192.168.1.20:4000", "192.168.1.20:4100"))
        assertTrue(Link.movedAway("192.168.1.20:4000", "172.17.78.119:4000"))
        assertTrue(Link.movedAway("192.168.1.20:4000", null))
        assertFalse(Link.movedAway(null, "172.17.78.119:4000"))
    }
}
