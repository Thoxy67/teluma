package com.thoxy.teluma

import com.thoxy.teluma.player.MpvOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvOptionsTest {
    @Test fun reconnectOnNetworkAndServerErrorsOnly() {
        val o = MpvOptions.RECONNECT.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("1", o["reconnect"]); assertEquals("1", o["reconnect_streamed"])
        assertEquals("1", o["reconnect_on_network_error"])
        // a 403 / 404 of a one-use link must reach the player, which asks for a new address
        assertEquals("5xx", o["reconnect_on_http_error"])
        assertFalse("4xx" in MpvOptions.RECONNECT)
    }

    @Test fun aScarceAccountIsNotAskedAgainByFfmpeg() {
        val o = MpvOptions.RECONNECT_SCARCE.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
        // a stream cut goes on; a server that refuses or does not answer is left to the player's own pace
        assertEquals("1", o["reconnect"])
        assertFalse("reconnect_on_network_error" in o); assertFalse("reconnect_on_http_error" in o)
    }

    @Test fun headersSplitAsMpvTakesThem() {
        val h = MpvOptions.headers(linkedMapOf("referer" to "http://r/", "User-Agent" to "UA/1", "Cookie" to "a=1, b=2", "X-Bad" to "x\r\ny: z", "Origin" to "http://o"))
        assertEquals("http://r/", h.referrer)
        assertEquals("UA/1", h.userAgent)
        // commas stay inside one item, a value with a line break is not sent
        assertEquals(listOf("Cookie: a=1, b=2", "Origin: http://o"), h.fields)
        val none = MpvOptions.headers(emptyMap())
        assertEquals("", none.referrer); assertTrue(none.fields.isEmpty()); assertEquals(null, none.userAgent)
    }

    @Test fun passthroughOnlyOfWhatTheOutputTakes() {
        // a TV with Dolby Digital (Plus) only: DTS and TrueHD are decoded by mpv instead of sent as they are
        assertEquals("ac3,eac3", MpvOptions.spdif(true) { it == "ac3" || it == "eac3" })
        assertEquals("ac3,eac3,dts,dts-hd,truehd", MpvOptions.spdif(true) { true })
        assertEquals("", MpvOptions.spdif(true) { false })
        // passthrough off: everything is decoded, whatever the output takes
        assertEquals("", MpvOptions.spdif(false) { true })
    }

    @Test fun containersExoPlayerCannotReadGoToMpv() {
        val can = com.thoxy.teluma.player.Engine.Companion::exoCanOpen
        for (u in listOf("http://h/movie/u/p/1.wmv", "http://h/a/b.RMVB?token=1", "/storage/emulated/0/Movies/x.asf", "file:///sdcard/a.ogv#t=3", "https://h/x.wma"))
            assertFalse(u, can(u))
        for (u in listOf("http://h/live/u/p/1.ts", "http://h/movie/u/p/1.mkv", "http://h/x.mp4?f=a.wmv", "http://h/play.php?file=a.wmv", "https://h/a.m3u8", "/sdcard/a.avi",
            "http://host.rm", "http://host.rm/", "http://host.rm/live/1", "udp://239.0.0.1:1234", "http://h/wmv/1"))
            assertTrue(u, can(u))
        // the schemes only ffmpeg opens, as before
        for (u in listOf("rtsp://h/1", "rtmp://h/app/s", "rtp://239.0.0.1:1234", "mms://h/a")) assertFalse(u, can(u))
    }
}
