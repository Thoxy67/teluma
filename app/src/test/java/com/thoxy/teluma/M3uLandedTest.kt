package com.thoxy.teluma

import com.thoxy.teluma.data.M3u
import org.junit.Assert.assertEquals
import org.junit.Test

/** LIST-11: relative addresses follow the list's redirect; a list that is itself one HLS stream keeps the address typed */
class M3uLandedTest {
    @Test fun relativeAddressesAreReadAgainstWhereTheListCameFrom() {
        val all = ArrayList<M3u.Entry>()
        val text = "#EXTM3U url-tvg=\"guide.xml\"\n#EXTINF:-1 tvg-logo=\"logo/1.png\",One\nlive/1.ts\n"
        val r = M3u.parse(text.byteInputStream(), { all += it }, "http://short.example/l", "L", landed = "http://cdn.example/lists/u1/list.m3u")
        assertEquals("http://cdn.example/lists/u1/live/1.ts", all.single().url)
        assertEquals("http://cdn.example/lists/u1/logo/1.png", all.single().logo)
        assertEquals("http://cdn.example/lists/u1/guide.xml", r.epgUrl)
    }
}
