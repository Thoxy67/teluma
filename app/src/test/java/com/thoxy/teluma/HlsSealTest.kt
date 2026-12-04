package com.thoxy.teluma

import com.thoxy.teluma.player.HlsSeal
import org.junit.Assert.assertEquals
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
}
