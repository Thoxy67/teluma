package com.thoxy.teluma

import com.thoxy.teluma.feature.link.TsIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RELAY-PERF-05 / -03: a relay viewer starts on a PAT before a keyframe, and a reconnect starts a new grid. */
class RelayIndexTest {
    /** a synthetic TS: a PAT every 10 packets, a keyframe (random access) every 100, after a few bytes of junk */
    private fun ts(packets: Int, junk: Int = 7): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        repeat(junk) { out.write(0x11) }
        for (i in 0 until packets) {
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47
            if (i % 10 == 0) { p[1] = 0x40; p[2] = 0x00; p[3] = 0x10 }          // PAT, payload start
            else { p[1] = 0x01; p[2] = 0x00; p[3] = if (i % 100 == 5) 0x30 else 0x10 } // video, adaptation field on keyframes
            if (i % 100 == 5) { p[4] = 7; p[5] = 0x40 }
            out.write(p)
        }
        return out.toByteArray()
    }

    @Test fun aViewerStartsOnTheLastPatBeforeAKeyframe() {
        val b = ts(1000)
        val ix = TsIndex()
        // fed in odd pieces, as the provider's reads come
        var w = 0L
        while (w < b.size) { w = minOf(b.size.toLong(), w + 3333); ix.scan({ b[it.toInt()] }, w) }
        val want = b.size - 188L * 250
        val p = ix.start(0, want, 0)
        assertNotNull(p)
        assertTrue(p!! <= want)
        assertEquals(0x47, b[p.toInt()].toInt())
        assertEquals(0x40, b[p.toInt() + 1].toInt())                // a PAT with payload start
        assertEquals(0L, (p - 7) % 1880)                            // the PAT just before keyframe packet 5 of each hundred
        // nothing far enough back: the oldest place kept
        assertEquals(7L, ix.start(0, 0, 0))
    }

    @Test fun aReconnectStartsAgainOnTheNewStream() {
        val a = ts(300)
        val ix = TsIndex()
        ix.scan({ a[it.toInt()] }, a.size - 50L)                    // the connection breaks mid-packet
        val torn = a.size - 50L
        assertEquals(50, ix.rest(torn))                             // the 50 bytes the torn packet lacks
        val epoch = torn + 50
        ix.restart(epoch)
        assertNull(ix.start(0, Long.MAX_VALUE, epoch))              // nothing of the old stream is offered past the epoch
        val all = a.copyOf(epoch.toInt()) + ts(300, junk = 0)
        ix.scan({ all[it.toInt()] }, all.size.toLong())
        val p = ix.start(0, Long.MAX_VALUE, epoch)!!
        assertTrue(p >= epoch)
        assertEquals(0x40, all[p.toInt() + 1].toInt())
    }
}
