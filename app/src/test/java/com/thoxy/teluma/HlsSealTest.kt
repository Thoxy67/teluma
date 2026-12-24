package com.thoxy.teluma

import com.thoxy.teluma.player.HlsSeal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsSealTest {
    private fun s(t: String) = String(HlsSeal.seal(t.toByteArray()))

    @Test fun archiveWithoutEndGetsIt() {
        val media = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXTINF:6,\nb.ts"
        assertEquals("$media\n#EXT-X-ENDLIST\n", s(media))
        assertEquals("$media\n#EXT-X-ENDLIST\n", s("$media\n").let { it.replace("b.ts\n#", "b.ts\n#") })
    }

    @Test fun othersAreLeftAlone() {
        val ended = "#EXTM3U\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n"
        assertEquals(ended, s(ended))
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n"
        assertEquals(master, s(master))
        assertEquals("not a playlist", s("not a playlist"))
        assertEquals("#EXTM3U\n#EXT-X-VERSION:3\n", s("#EXTM3U\n#EXT-X-VERSION:3\n"))
    }

    @Test fun bigOrForeignBodiesPassThrough() {
        // a 9 MiB playlist-looking body: handed back whole, no "Resetting to invalid mark"
        val big = ("#EXTM3U\n" + "#EXTINF:6,\na.ts\n".repeat(9 * 1024 * 1024 / 14)).toByteArray()
        assertTrue(big.size > HlsSeal.MAX_BYTES)
        assertTrue(big.contentEquals(HlsSeal.wrap(java.io.ByteArrayInputStream(big)).readBytes()))
        // a transport stream (0x47 sync bytes): handed back after 16 bytes read, byte for byte
        val ts = ByteArray(9 * 1024 * 1024) { if (it % 188 == 0) 0x47 else (it and 0x7F).toByte() }
        var read = 0L
        val counting = object : java.io.FilterInputStream(java.io.ByteArrayInputStream(ts)) {
            override fun read(): Int = super.read().also { if (it >= 0) read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) read += it }
        }
        val out = HlsSeal.wrap(counting)
        assertTrue(read <= 16)
        assertTrue(ts.contentEquals(out.readBytes()))
        // a small archive playlist is still sealed, BOM and all
        val media = "\uFEFF#EXTM3U\n#EXTINF:6,\na.ts\n"
        assertEquals(media + "#EXT-X-ENDLIST\n", String(HlsSeal.wrap(java.io.ByteArrayInputStream(media.toByteArray())).readBytes()))
        assertEquals("", String(HlsSeal.wrap(java.io.ByteArrayInputStream(ByteArray(0))).readBytes()))
    }
}
