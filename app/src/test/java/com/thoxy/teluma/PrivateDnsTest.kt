package com.thoxy.teluma

import com.thoxy.teluma.feature.PrivateDns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrivateDnsTest {
    @Test fun acceptsHostNames() {
        assertEquals("dns.adguard-dns.com", PrivateDns.cleanHost("dns.adguard-dns.com"))
        assertEquals("abc123.dns.nextdns.io", PrivateDns.cleanHost("  abc123.dns.nextdns.io  "))
        assertEquals("one.one.one.one", PrivateDns.cleanHost("one.one.one.one."))
    }

    @Test fun refusesWhatIsNoHostName() {
        for (bad in listOf("", "dns", "https://dns.google", "dns.google/path", "dns.google:853", "-bad.example.com",
            "dns google.com", "dns.google;reboot", "a..b", "\$(id).example.com")) assertNull(bad, PrivateDns.cleanHost(bad))
    }
}
