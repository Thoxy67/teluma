package com.thoxy.teluma

import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.feature.link.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The account's limit: what a provider says, what is kept when it says nothing (PROTO-05, GATE-06). */
class ConnectionsTest {
    @Test fun maxConnectionsForms() {
        for (v in listOf("1", 1L, 1.0, "1.0", " 1 ")) assertEquals("$v", 1, Connections.parse(v))
        assertEquals(2, Connections.parse(" 2 "))
        for (v in listOf(null, "", "abc", -1L, "-1", "0", 0L)) assertNull("$v", Connections.parse(v))
        // as it comes out of a login answer
        val ui = (Json.parse("""{"user_info":{"auth":1,"max_connections":"1"}}""") as Map<*, *>)["user_info"] as Map<*, *>
        assertEquals(1, Connections.parse(ui["max_connections"]))
        assertNull(Connections.parse((Json.parse("""{"max_connections":null}""") as Map<*, *>)["max_connections"]))
    }

    @Test fun aKnownLimitIsNeverErasedByNothing() {
        assertEquals(1, Connections.next(1, null))
        assertEquals(3, Connections.next(1, 3))
        assertNull(Connections.next(null, null))
    }

    @Test fun anAccountLineStillSaysIt() {
        assertEquals(2, Connections.said(-1, "Active · ⏱ 2027-01-01 · ⇄ 2"))
        assertEquals(4, Connections.said(4, "Active · ⇄ 2"))
        assertNull(Connections.said(-1, "Active"))
        assertNull(Connections.said(0, "⇄ 0"))
    }

    @Test fun constantsLeaveAMargin() {
        // a silent device is fenced (it lets go) before the others forget its streams (GATE-09)
        assertTrue(Link.HOLD_MS >= Link.FENCE_MS + Link.STATUS_MS + Link.TICK_MS + 15_000)
        assertTrue(Link.ONLINE_MS < Link.HOLD_MS)
        // the fence counts from the last time a device was both reached and heard: a link that keeps saying "sent" after
        // a silent cut (iroh until QUIET_MS) does not push it on. Worst case: the others last heard this device one
        // status period before the cut (they forget its streams HOLD_MS after that); it last heard them at the cut
        val cut = 1_000_000L
        val othersForget = cut - Link.STATUS_MS + Link.HOLD_MS
        val fenceAt = Link.reachedAt(ackedAt = cut + com.thoxy.teluma.feature.link.IrohTransport.QUIET_MS, seen = cut) + Link.FENCE_MS + Link.TICK_MS
        assertTrue("fence at +${fenceAt - cut} ms, forgotten at +${othersForget - cut} ms", othersForget - fenceAt >= 20_000)
        // what the old rule (acks alone) gave: 87 s, a margin under 15 s once the status period is counted
        assertTrue(othersForget - (cut + com.thoxy.teluma.feature.link.IrohTransport.QUIET_MS + Link.FENCE_MS + Link.TICK_MS) < 15_000)
    }

    /** GATE-15: only a server that refuses every try is taken as an app that is gone; silence or an unreachable network is not */
    @Test fun aHolderIsGoneOnlyWhenItsServerRefuses() {
        val refused = java.net.ConnectException("failed to connect to /192.168.1.5 (port 8080): isConnected failed: ECONNREFUSED (Connection refused)")
        assertTrue(Link.goneBy(listOf(refused, refused)))
        assertFalse(Link.goneBy(listOf(refused, null)))
        assertFalse(Link.goneBy(listOf(refused, java.net.SocketTimeoutException("connect timed out"))))
        assertFalse(Link.goneBy(listOf(java.net.ConnectException("ENETUNREACH (Network is unreachable)"))))
        assertFalse(Link.goneBy(listOf(java.net.NoRouteToHostException("EHOSTUNREACH"))))
        assertFalse(Link.goneBy(emptyList()))
        assertTrue(Link.GONE_QUIET_MS < Link.HOLD_MS)
    }

    /** the echo rule fences only on a device that is heard and does not hear us; a silent one proves nothing */
    @Test fun aSilentDeviceDoesNotFenceTheOthers() {
        assertTrue(Link.deafTo(sinceStatus = 10_000, echoes = true, sinceEcho = 70_000))
        assertFalse(Link.deafTo(sinceStatus = 65_000, echoes = true, sinceEcho = 70_000))   // frozen for a minute
        assertFalse(Link.deafTo(sinceStatus = 10_000, echoes = true, sinceEcho = 20_000))
        assertFalse(Link.deafTo(sinceStatus = 10_000, echoes = false, sinceEcho = Long.MAX_VALUE / 2))
    }
}
