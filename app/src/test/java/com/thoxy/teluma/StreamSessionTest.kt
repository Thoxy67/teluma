package com.thoxy.teluma

import com.thoxy.teluma.player.StreamSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** PLAY-31: the cookies a server sets on the playlist go with the segments, and the login of an address is sent. */
class StreamSessionTest {
    private val own = mapOf("Referer" to "http://r/")

    @Test fun cookiesOfThePlaylistGoWithItsSegments() {
        val s = StreamSession()
        assertSame(own, s.headers("http://cdn.example/live/1.ts", own))
        s.answered("http://cdn.example/live/index.m3u8?t=1", mapOf("Set-Cookie" to listOf("tok=abc; Path=/")))
        assertEquals("tok=abc", s.headers("http://cdn.example/live/1.ts", own)["Cookie"])
        assertEquals("http://r/", s.headers("http://cdn.example/live/1.ts", own)["Referer"])
        // another server, another stream: nothing
        assertNull(s.headers("http://other.example/live/1.ts", own)["Cookie"])
        assertNull(StreamSession().headers("http://cdn.example/live/1.ts", own)["Cookie"])
    }

    @Test fun thePlaylistsOwnCookieStays() {
        val s = StreamSession()
        s.answered("http://cdn.example/a.m3u8", mapOf("set-cookie" to listOf("tok=abc; Path=/")))
        assertEquals("mine=1; tok=abc", s.headers("http://cdn.example/1.ts", mapOf("cookie" to "mine=1;"))["cookie"])
    }

    @Test fun loginWrittenInTheAddress() {
        assertEquals("Basic dTpwQHNz", StreamSession.basic("http://u:p%40ss@h/x.ts"))
        assertNull(StreamSession.basic("http://h/x.ts"))
        assertNull(StreamSession.basic("not an address"))
        // the playlist's own header wins
        assertEquals("Bearer t", StreamSession().headers("http://u:p@h/x", mapOf("authorization" to "Bearer t"))["authorization"])
    }
}
