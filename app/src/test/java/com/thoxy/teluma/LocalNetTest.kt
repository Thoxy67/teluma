package com.thoxy.teluma

import com.thoxy.teluma.util.LocalNet
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetTest {
    @Test fun localAddresses() {
        for (a in listOf("http://192.168.1.20:8080/get.php?username=u", "http://10.0.2.2:8799/demo.m3u", "https://172.16.4.1/x", "http://172.31.255.9",
                "http://169.254.3.4/", "http://nas:8096", "nas.local", "http://jellyfin.lan/", "http://box.home.arpa:80/c/", "http://[fe80::1]:8096/",
                "http://[fd12:3456::1]/", "http://user:pass@192.168.0.2/list.m3u"))
            assertTrue(a, LocalNet.isLocal(a))
    }

    @Test fun otherAddresses() {
        for (a in listOf("https://example.com/list.m3u", "http://8.8.8.8/", "http://172.32.0.1/", "http://192.169.1.1/", "http://localhost:8080/",
                "http://127.0.0.1:8765/", "content://com.android.providers/document/1", "", "http://[2001:db8::1]/", "http://provider.tv:8080/get.php",
                "http://11.0.0.1/", "https://local.example.org/"))
            assertFalse(a, LocalNet.isLocal(a))
    }
}
