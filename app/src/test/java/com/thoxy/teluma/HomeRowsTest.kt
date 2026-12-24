package com.thoxy.teluma

import com.thoxy.teluma.feature.HomeRows
import com.thoxy.teluma.feature.HomeRows.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeRowsTest {
    @Test fun channelLinksRoundTrip() {
        for (key in listOf("x:1234", "m:http://h/live/u/p/1.ts", "TF1 HD|FR", "a&b=c?d#e", "é ü 中")) {
            assertEquals(Target.Live(7, key), HomeRows.parse(HomeRows.channelLink(7, key)))
        }
    }

    @Test fun vodLinksRoundTrip() {
        assertEquals(Target.Vod("v:42", 7), HomeRows.parse(HomeRows.vodLink("v:42", 7)))
        // a card placed before the playlist was in the link
        assertEquals(Target.Vod("v:42"), HomeRows.parse(HomeRows.vodLink("v:42")))
        assertEquals(Target.Vod("e:http://h/series/u/p/9.mkv"), HomeRows.parse(HomeRows.vodLink("e:http://h/series/u/p/9.mkv")))
    }

    @Test fun otherLinksIgnored() {
        assertNull(HomeRows.parse(null))
        assertNull(HomeRows.parse("teluma://home"))
        assertNull(HomeRows.parse("teluma://channel?k=x"))          // no playlist
        assertNull(HomeRows.parse("teluma://channel?p=1&k="))       // no key
        assertNull(HomeRows.parse("teluma://other?p=1&k=x"))
        assertNull(HomeRows.parse("http://channel?p=1&k=x"))
        assertNull(HomeRows.parse("not a uri at all %%"))
    }
}
