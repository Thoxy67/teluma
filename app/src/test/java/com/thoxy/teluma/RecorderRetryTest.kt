package com.thoxy.teluma

import com.thoxy.teluma.feature.Recorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A recording that the provider refuses is not asked again every 2 s for hours (PROTO-12). */
class RecorderRetryTest {
    @Test fun busyBacksOffAndARefusalGivesUp() {
        val d = (1..8).map { Recorder.nextDelay(458, it)!! }
        assertTrue(d.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(60_000L, d.last())
        assertTrue(Recorder.nextDelay(null, 1)!! >= 2_000)
        assertTrue(Recorder.nextDelay(403, 1) != null)
        assertNull(Recorder.nextDelay(403, 3))
        assertNull(Recorder.nextDelay(401, 5))
    }

    /** A server that ends the stream by itself, at once or after a short clip, is not asked again in a loop. */
    @Test fun aStreamThatEndsIsNotOpenedAgainAtOnce() {
        val empty = (1..8).map { Recorder.endDelay(0, it) }
        assertTrue(empty.first() >= 2_000 && empty.last() == 60_000L)
        assertTrue(empty.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(Recorder.endDelay(Recorder.GOOD_BYTES - 1, 3) > Recorder.endDelay(0, 1))
        // a real stream that was cut goes on soon
        assertTrue(Recorder.endDelay(Recorder.GOOD_BYTES, 1) in 1..1_000)
    }
}

/** Credentials stay on their server across redirects (PROTO-13); a playlist's base keeps its name (PROTO-01). */
class RedirectHeadersTest {
    @Test fun authHeadersStayOnTheirHost() {
        val h = mapOf("Authorization" to "Bearer x", "Cookie" to "mac=1", "Referer" to "r")
        assertEquals(h, com.thoxy.teluma.util.Http.keptAcross("http://a.tv/x", "http://a.tv/y", h))
        assertEquals(mapOf("Referer" to "r"), com.thoxy.teluma.util.Http.keptAcross("http://a.tv/x", "http://b.tv/y", h))
        assertEquals(mapOf("Referer" to "r"), com.thoxy.teluma.util.Http.keptAcross("https://a.tv/x", "http://a.tv/y", h))
        // another port is another server, but not the same one going to https
        assertEquals(mapOf("Referer" to "r"), com.thoxy.teluma.util.Http.keptAcross("http://a.tv:80/x", "http://a.tv:8080/y", h))
        assertEquals(h, com.thoxy.teluma.util.Http.keptAcross("http://a.tv/x", "http://a.tv:80/y", h))
        assertEquals(h, com.thoxy.teluma.util.Http.keptAcross("http://a.tv/x", "https://a.tv/y", h))
        assertEquals("http://dual.test/a.m3u8", com.thoxy.teluma.player.addressAfter("http://dual.test/a.m3u8", "http://dual.test/x"))
    }
}

/** Small protocol hardening (PROTO-09..18). */
class ProtocolHardeningTest {
    @Test fun deepJsonIsRefused() {
        val e = runCatching { com.thoxy.teluma.data.Json.parse("[".repeat(100_000)) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
        assertEquals("12345678901234567890", com.thoxy.teluma.data.Json.text(com.thoxy.teluma.data.Json.parse("12345678901234567890")))
        assertEquals("12", com.thoxy.teluma.data.Json.text(com.thoxy.teluma.data.Json.parse("12.0")))
    }

    @Test fun plainBodyCalledGzipIsRead() {
        assertEquals("hello", com.thoxy.teluma.util.Http.decode("hello".byteInputStream(), "gzip").readBytes().toString(Charsets.UTF_8))
        assertEquals(0, com.thoxy.teluma.util.Http.decode(ByteArray(0).inputStream(), "gzip").readBytes().size)
    }

    @Test fun textIsCapped() {
        val big = java.io.ByteArrayInputStream(ByteArray(9 shl 20))
        assertTrue(runCatching { com.thoxy.teluma.util.Http.readCapped(big, 8 shl 20) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun optsTakeThePlaylistsUserAgent() {
        val o = com.thoxy.teluma.player.Playback.optsFor(com.thoxy.teluma.data.StreamOpts(), "X")
        assertEquals("X", o?.userAgent)
        val own = com.thoxy.teluma.data.StreamOpts().plus(mapOf("User-Agent" to "Mine"))
        assertEquals("Mine", com.thoxy.teluma.player.Playback.optsFor(own, "X")?.userAgent)
    }
}
