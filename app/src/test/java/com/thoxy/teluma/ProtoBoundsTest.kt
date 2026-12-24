package com.thoxy.teluma

import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.data.StalkerSync
import com.thoxy.teluma.util.Http
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.Reader
import java.net.ConnectException
import java.net.SocketTimeoutException

/** PROTO-11: an update that cannot reach or hears nothing from its server ends in bounded time. */
class ProtoBoundsTest {

    private class Dead(val e: () -> IOException, val retries: Boolean = false) : Stalker.Transport {
        var n = 0
        override fun get(url: String, headers: Map<String, String>): Reader { n++; throw e() }
        override fun retries() = retries
    }

    @Test fun deadHostIsNotTriedFourTimes() {
        val t = Dead({ ConnectException("Connection refused") })
        val st = Stalker("http://p/c/", "00:1a:79:aa:bb:cc", Stalker.Options(), t, "UTC")
        try { st.login(); fail() } catch (_: ConnectException) {}
        assertEquals(1, st.requests)
        // a connect timeout is the same: the server is not there
        val c = Dead({ SocketTimeoutException("connect timed out") })
        try { Stalker("http://p/c/", "00:1a:79:aa:bb:cc", Stalker.Options(), c, "UTC").login(); fail() } catch (_: IOException) {}
        assertEquals(1, c.n)
        // a path that answers 404: the next one is tried, as before
        val missing = Dead({ IOException("HTTP 404") })
        try { Stalker("http://p/c/", "00:1a:79:aa:bb:cc", Stalker.Options(), missing, "UTC").login(); fail() } catch (_: IOException) {}
        assertEquals(4, missing.n)
    }

    @Test fun aReadTimeoutIsRetriedAtOneLayerOnly() {
        // the transport retries on its own (an update): Stalker sends each path once
        val t = Dead({ SocketTimeoutException("Read timed out") }, retries = true)
        try { Stalker("http://p/stalker_portal/c/", "00:1a:79:aa:bb:cc", Stalker.Options(), t, "UTC").login(); fail() } catch (_: IOException) {}
        assertEquals(2, t.n)
        // it does not: once more per path, as before
        val u = Dead({ SocketTimeoutException("Read timed out") })
        try { Stalker("http://p/stalker_portal/c/", "00:1a:79:aa:bb:cc", Stalker.Options(), u, "UTC").login(); fail() } catch (_: IOException) {}
        assertEquals(4, u.n)
    }

    @Test fun tooManyRequestsIsNotAskedAgainAtOnce() {
        // Retry-After honoured up to 30 s; longer: not retried; none: the longest step, never the first second
        assertEquals(12_000L, Http.retryDelay(Http.Status(429, "u", 12), 0))
        assertNull(Http.retryDelay(Http.Status(429, "u", 120), 0))
        assertEquals(6_000L, Http.retryDelay(Http.Status(429, "u"), 0))
        // the other answers keep their back-off
        assertEquals(1_000L, Http.retryDelay(Http.Status(503, "u"), 0))
        assertEquals(3_000L, Http.retryDelay(ConnectException(), 1))
        assertEquals(6_000L, Http.retryDelay(ConnectException(), 5))
    }

    @Test fun theVideoClubHasABudget() {
        assertTrue(StalkerSync.vodMore(0, 0))
        assertFalse(StalkerSync.vodMore(StalkerSync.VOD_REQUESTS, 0))
        assertFalse(StalkerSync.vodMore(10, StalkerSync.VOD_MS))
    }
}
