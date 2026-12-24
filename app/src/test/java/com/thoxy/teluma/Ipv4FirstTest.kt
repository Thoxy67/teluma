package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.util.Http
import com.thoxy.teluma.util.Ipv4First
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException

/** IPv4 first: a name with both kinds of address is reached over IPv4, without the IPv6 timeout. */
class Ipv4FirstTest {
    private val v6 = InetAddress.getByAddress("dual.test", ByteArray(16).also { it[0] = 0x20; it[1] = 0x01; it[2] = 0x0d; it[3] = 0xb8.toByte(); it[15] = 1 })
    private val v4 = InetAddress.getByAddress("dual.test", byteArrayOf(127, 0, 0, 1))

    @After fun down() { Ipv4First.resolver = { InetAddress.getAllByName(it) } }

    @Test fun dualStackHttpGoesToIpv4() {
        Ipv4First.resolver = { if (it == "dual.test") arrayOf(v6, v4) else throw UnknownHostException(it) }
        val t = Ipv4First.target("http://dual.test:8080/get.php?u=a&p=b", 15_000)
        assertEquals("http://127.0.0.1:8080/get.php?u=a&p=b", t.url)
        assertEquals("dual.test:8080", t.host)
        assertEquals("dual.test", Ipv4First.target("http://dual.test/x", 15_000).host)
        // https keeps the name (certificate): only a silent address is left sooner
        val s = Ipv4First.target("https://dual.test/x", 15_000)
        assertEquals("https://dual.test/x" to null, s.url to s.host)
        assertEquals(Ipv4First.HTTPS_CONNECT_MS, s.connectTimeout)
    }

    @Test fun otherCasesUntouched() {
        Ipv4First.resolver = { when (it) { "v4.test" -> arrayOf(v4); "v6.test" -> arrayOf(v6); else -> throw UnknownHostException(it) } }
        for (u in listOf("http://v4.test/a", "http://v6.test/a", "http://nowhere.test/a", "http://10.0.0.2/a", "http://[::1]:80/a", "file:///a")) {
            val t = Ipv4First.target(u, 15_000)
            assertEquals(u, t.url); assertNull(t.host); assertEquals(15_000, t.connectTimeout)
        }
        assertTrue(Ipv4First.isLiteral("192.168.1.2")); assertFalse(Ipv4First.isLiteral("tv1.example.com"))
    }

    @Test fun requestReachesTheIpv4Server() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex -> val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.start()
        try {
            // the name resolves to an unreachable IPv6 address first: the request must not try it
            Ipv4First.resolver = { if (it == "dual.test") arrayOf(v6, v4) else throw UnknownHostException(it) }
            val text = Http.syncing("ua", retries = 0) { Http.text("http://dual.test:${server.address.port}/ok") }
            assertEquals("ok", text)
        } finally { server.stop(0) }
    }

    @Test fun deadIpv4FallsBackToTheName() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex -> val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.start()
        try {
            // the IPv4 address picked (127.0.0.2) has nothing listening; the name itself reaches the server
            val dead = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 2))
            val six = InetAddress.getByAddress("localhost", ByteArray(16).also { it[15] = 1 })
            Ipv4First.resolver = { if (it == "localhost") arrayOf(dead, six) else throw UnknownHostException(it) }
            assertEquals("http://127.0.0.2:${server.address.port}/ok", Ipv4First.target("http://localhost:${server.address.port}/ok", 15_000).url)
            val text = Http.syncing("ua", retries = 0) { Http.text("http://localhost:${server.address.port}/ok") }
            assertEquals("ok", text)
        } finally { server.stop(0) }
    }
}
