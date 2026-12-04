package com.thoxy.teluma

import com.thoxy.teluma.data.XtreamDetect
import com.thoxy.teluma.data.XtreamDetect.Account
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XtreamDetectTest {
    private fun p(u: String) = XtreamDetect.parse(u)

    @Test fun getPhpLinks() {
        assertEquals(Account("http://host.tv:8080", "U", "P", "ts"), p("http://host.tv:8080/get.php?username=U&password=P&type=m3u_plus&output=ts"))
        // any parameter order, no output, https without a port
        assertEquals(Account("https://host.tv", "U", "P", null), p("https://host.tv/get.php?type=m3u&password=P&username=U"))
        assertEquals("m3u8", p("http://h/get.php?username=U&password=P&output=m3u8")!!.output)
        assertEquals("m3u8", p("http://h/get.php?username=U&password=P&output=hls")!!.output)
        assertNull(p("http://h/get.php?username=U&password=P&output=rtmp")!!.output)
        // a path before get.php stays part of the server, the case of get.php does not matter
        assertEquals(Account("http://h:25461/iptv/panel", "U", "P", "ts"), p("http://h:25461/iptv/panel/GET.PHP?username=U&password=P&output=ts"))
        // URL-encoded characters are decoded
        assertEquals(Account("http://h", "a b@c", "p&w=d", null), p("http://h/get.php?username=a%20b%40c&password=p%26w%3Dd"))
        assertEquals("a b", p("http://h/get.php?username=a+b&password=x")!!.user)
        // trailing spaces from the on-screen keyboard
        assertEquals("U", p("  http://h/get.php?username=U&password=P  ")!!.user)
    }

    @Test fun pathLinks() {
        assertEquals(Account("http://h:8000", "U", "P", null), p("http://h:8000/playlist/U/P/m3u_plus"))
        assertEquals(Account("http://h:8000", "U", "P", "ts"), p("http://h:8000/playlist/U/P/m3u?output=ts"))
        assertEquals(Account("https://h/pre", "U", "P", null), p("https://h/pre/playlist/U/P"))
        assertEquals(Account("http://h:8080", "U", "P", null), p("http://h:8080/U/P"))
        assertEquals(Account("http://h:8080", "u s", "P", null), p("http://h:8080/u%20s/P/"))
    }

    @Test fun notXtream() {
        assertNull(p("http://h/playlist.m3u"))
        assertNull(p("http://h/lists/tv.m3u8"))
        assertNull(p("http://h/get.php?type=m3u"))          // a get.php without an account
        assertNull(p("http://h/get.php?password=P"))
        assertNull(p("http://h/a/b?token=1"))
        assertNull(p("ftp://h/get.php?username=U&password=P"))
        assertNull(p("content://downloads/x.m3u"))
        assertNull(p("not a url"))
        assertNull(p("http://h/"))
    }

    @Test fun loginReplies() {
        assertTrue(XtreamDetect.isLogin("""{"user_info":{"username":"U","auth":1,"status":"Active"},"server_info":{}}"""))
        assertTrue(XtreamDetect.isLogin("""{"user_info":{"auth":"1"}}"""))
        assertFalse(XtreamDetect.isLogin("""{"user_info":{"auth":0}}"""))
        assertFalse(XtreamDetect.isLogin("""{"user_info":{}}"""))
        assertFalse(XtreamDetect.isLogin("#EXTM3U\n#EXTINF:-1,Channel\nhttp://x/1.ts"))
        assertFalse(XtreamDetect.isLogin("[]"))
        assertFalse(XtreamDetect.isLogin(""))
    }
}
