package com.thoxy.teluma.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JSON, masking, the token, the HTTP reading, the log lines and the zap traces. */
class GuardTest {
    @Test fun jsonRoundTrip() {
        val s = """{"a":[1,2.5,"x\n\"y\"",true,null,{"b":-3}],"u":"été"}"""
        val v = Json.parse(s) as Map<*, *>
        assertEquals(listOf(1L, 2.5, "x\n\"y\"", true, null, mapOf("b" to -3L)), v["a"])
        assertEquals("été", v["u"])
        assertEquals(v, Json.parse(Json.write(v)))
    }

    @Test fun jsonWriterLeavesOutNullsAndEmptyObjects() {
        assertEquals("""{"a":1,"l":[null]}""", Json.write(linkedMapOf("a" to 1, "n" to null, "e" to emptyMap<String, Any>(), "l" to listOf(null))))
        assertEquals("1.5", Json.write(1.5)); assertEquals("2", Json.write(2.0)); assertEquals("null", Json.write(Double.NaN))
    }

    @Test(expected = Json.Bad::class) fun jsonRejectsTrailingData() { Json.parse("{} x") }
    @Test(expected = Json.Bad::class) fun jsonRejectsUnterminated() { Json.parse("[1,") }

    @Test fun masksSecretsInAddresses() {
        assertEquals("http://***@host/x", Mask.url("http://user:pw@host/x"))
        assertEquals("http://h/get.php?username=***&password=***&type=m3u", Mask.url("http://h/get.php?username=bob&password=s3cr3t&type=m3u"))
        assertEquals("http://h:80/live/***/***/123.ts", Mask.url("http://h:80/live/bob/s3cr3t/123.ts"))
        assertEquals("http://h/c/?mac=***", Mask.url("http://h/c/?mac=00:1A:79:00:00:01"))
        assertEquals("http://user:pw@host/x", Mask.url("http://user:pw@host/x", reveal = true))
        assertNull(Mask.url(null))
        assertEquals("https://example.com/list.m3u", Mask.url("https://example.com/list.m3u"))
    }

    @Test fun masksSecretPrefsOnly() {
        assertEquals("***(4)", Mask.pref("pin", "1234", false))
        assertEquals("***(12)", Mask.pref("link_code", "ABCDEFGHJKLM", false))
        assertEquals("***(5)", Mask.pref("ap_jf_token", "abcde", false))
        assertEquals("1234", Mask.pref("pin", "1234", true))
        assertEquals(true, Mask.pref("pin_settings", true, false))
        assertEquals("ts", Mask.pref("xt_format", "ts", false))
        assertEquals(30, Mask.pref("buffer", 30, false))
        assertFalse(Mask.isSecretKey("pin_settings"))
        assertTrue(Mask.isSecretKey("stalker_pass"))
    }

    /** The network mode (SEC-12): whatever a command answers, and whatever it calls it. */
    @Test fun nothingSecretGoesOverTheNetwork() {
        val had = Bridge.secrets
        try {
            Bridge.secrets = { listOf("s3cr3tpw", "bob77", "p&w=d1", "abc", "") }
            Bridge.command("test.leak", "") { _ -> linkedMapOf("x" to "login bob77 / s3cr3tpw", "url" to "see http://h/live/u1/p1/3.ts now", "rows" to listOf(listOf("p%26w%3Dd1", 3)),
                "password" to "other", "n" to 5, "ok" to "abcdef") }
            Bridge.command("files", "") { _ -> "everything" }
            val req = """{"cmd":"test.leak","args":{"reveal":true}}"""
            val net = Bridge.handle(req, trusted = false)
            for (s in listOf("bob77", "s3cr3tpw", "/u1/", "p1", "p%26w%3Dd1", "other")) assertFalse("$s in $net", s in net)
            // (a secret of three letters would hide half the words)
            assertTrue(net, "\"abcdef\"" in net && "\"n\":5" in net)
            assertTrue("bob77" in Bridge.handle(req, trusted = true))
            // the same in a batch and in JSON-RPC, and in what an error says
            assertFalse("bob77" in Bridge.handle("[$req]", trusted = false))
            assertFalse("bob77" in Bridge.handle("""{"jsonrpc":"2.0","id":1,"method":"test.leak","params":{}}""", trusted = false))
            Bridge.command("test.fail", "") { _ -> throw Bridge.Fail("x", "no answer for bob77") }
            assertFalse("bob77" in Bridge.handle("""{"cmd":"test.fail"}""", trusted = false))
            // what reads the storage as it is stays with adb
            assertTrue("adb_only" in Bridge.handle("""{"cmd":"files"}""", trusted = false))
            assertTrue("everything" in Bridge.handle("""{"cmd":"files"}""", trusted = true))
        } finally { Bridge.secrets = had; Bridge.commands.remove("test.leak"); Bridge.commands.remove("test.fail"); Bridge.commands.remove("files") }
    }

    @Test fun token() {
        val t = Auth.newToken()
        assertEquals(36, t.length); assertNotEquals(t, Auth.newToken())
        assertTrue(Auth.equal(t, t)); assertFalse(Auth.equal(t, "0".repeat(36)))
        assertFalse(Auth.equal("", "")); assertFalse(Auth.equal(null, t)); assertFalse(Auth.equal(t, t + "x"))
        fun req(h: Map<String, String> = emptyMap(), q: Map<String, String> = emptyMap()) = HttpReq("POST", "/rpc", q, h, "")
        assertTrue(Auth.allowed(req(mapOf("authorization" to "Bearer $t")), t))
        assertTrue(Auth.allowed(req(q = mapOf("token" to t)), t))
        assertTrue(Auth.allowed(req(mapOf("x-teluma-token" to t)), t))
        assertFalse(Auth.allowed(req(), t))
        assertFalse(Auth.allowed(req(mapOf("authorization" to "Bearer nope")), t))
        // the adb path asks for none
        assertTrue(Auth.allowed(req(), null))
    }

    @Test fun readsHttpRequestsKeptAlive() {
        val body = """{"cmd":"state"}"""
        val raw = "POST /rpc?x=1&y=a%20b HTTP/1.1\r\nHost: x\r\nContent-Length: ${body.length}\r\nAuthorization: Bearer T\r\n\r\n$body" +
            "GET /rpc/state HTTP/1.1\r\nConnection: close\r\n\r\n"
        val inp = raw.byteInputStream()
        val a = HttpReq.read(inp)!!
        assertEquals("POST", a.method); assertEquals("/rpc", a.path); assertEquals("a b", a.query["y"]); assertEquals(body, a.body)
        assertEquals("Bearer T", a.headers["authorization"]); assertTrue(a.keepAlive)
        val b = HttpReq.read(inp)!!
        assertEquals("/rpc/state", b.path); assertFalse(b.keepAlive)
        assertNull(HttpReq.read(inp))
    }

    @Test(expected = IllegalArgumentException::class) fun refusesHugeBodies() {
        HttpReq.read("POST /rpc HTTP/1.1\r\nContent-Length: 999999999\r\n\r\n".byteInputStream())
    }

    @Test fun logLinesAndZaps() {
        val e = Events.parseLine("1733670000.123  1234  1250 I TelumaZap: +  120 ms  first frame")!!
        assertEquals(1733670000123L, e.t); assertEquals("TelumaZap", e.tag); assertEquals('I', e.lvl); assertEquals("+  120 ms  first frame", e.msg)
        assertNull(Events.parseLine("--------- beginning of main"))
        val ev = listOf(Events.E(1, 0, "TelumaZap", 'I', "---- zap France 2"), Events.E(2, 0, "TelumaZap", 'I', "+   35 ms  connected"),
            Events.E(3, 0, "TelumaZap", 'I', "+  410 ms  first frame"), Events.E(4, 0, "Other", 'I', "+ 1 ms  x"), Events.E(5, 0, "TelumaZap", 'I', "---- zap TF1"))
        val z = Events.zaps(ev)
        assertEquals(2, z.size); assertEquals("France 2", z[0]["what"]); assertEquals(mapOf("connected" to 35L, "first frame" to 410L), z[0]["marks"])
    }

    @Test fun eventRingFiltersAndWaits() {
        val c = Events.cursor
        Events.add("TelumaZap", 'I', "zap a"); Events.add("Teluma", 'W', "warn b"); Events.add("ev.play", 'I', "play", mapOf("state" to "READY"))
        assertEquals(3, Events.since(c, Events.Filter(null, null, null), 10, 0).second.size)
        assertEquals(listOf("warn b"), Events.since(c, Events.Filter(null, 'W', null), 10, 0).second.map { it.msg })
        assertEquals(listOf("ev.play"), Events.since(c, Events.Filter(listOf("ev.*"), null, null), 10, 0).second.map { it.tag })
        assertEquals(listOf("zap a"), Events.since(c, Events.Filter(null, null, "^zap"), 10, 0).second.map { it.msg })
        val c2 = Events.cursor
        Thread { Thread.sleep(50); Events.add("Teluma", 'I', "late") }.start()
        val t0 = System.currentTimeMillis()
        assertEquals(listOf("late"), Events.since(c2, Events.Filter(null, null, null), 10, 2000).second.map { it.msg })
        assertTrue(System.currentTimeMillis() - t0 < 1500)
    }
}
