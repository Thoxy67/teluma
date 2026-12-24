package com.thoxy.teluma.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BridgeTest {
    private var counter = 0

    @Before fun setUp() {
        Bridge.commands.clear(); Bridge.providers.clear(); Bridge.defaults.clear()
        Bridge.onMain = { it() }
        counter = 0
        Bridge.command("echo", "gives its args back", Bridge.arg("x", "string", "anything", required = true)) { r -> r.args }
        Bridge.command("boom", "fails") { throw Bridge.Fail("broken", "it broke", "do not call it") }
        Bridge.command("npe", "crashes") { throw NullPointerException("x") }
        Bridge.command("reveal", "tells whether secrets may be shown") { r -> r.reveal }
        Bridge.provide("a", "a counter", default = true) { linkedMapOf("n" to counter, "fixed" to "same", "nested" to mapOf("x" to counter * 2)) }
        Bridge.provide("b", "off the main thread", main = false) { listOf(1, 2) }
        Bridge.command("state", "") { r -> Bridge.state(r.list("fields"), r.long("since"), r) }
    }

    private fun call(json: String, trusted: Boolean = true) = Json.parse(Bridge.handle(json, trusted)) as Map<*, *>

    @Test fun commandWithArgsInlineOrNested() {
        assertEquals("1", ((call("""{"cmd":"echo","x":"1"}""")["r"]) as Map<*, *>)["x"])
        assertEquals("2", ((call("""{"cmd":"echo","args":{"x":"2"}}""")["r"]) as Map<*, *>)["x"])
    }

    @Test fun missingRequiredArg() {
        val e = call("""{"cmd":"echo"}""")["error"] as Map<*, *>
        assertEquals("bad_args", e["code"])
        assertTrue((e["message"] as String).contains("'x'"))
    }

    @Test fun unknownCommandSuggestsTheNearest() {
        val e = call("""{"cmd":"ecoh"}""")["error"] as Map<*, *>
        assertEquals("unknown_cmd", e["code"])
        assertTrue((e["hint"] as String).contains("echo"))
    }

    @Test fun structuredFailuresAndCrashes() {
        val e = call("""{"cmd":"boom"}""")["error"] as Map<*, *>
        assertEquals("broken", e["code"]); assertEquals("do not call it", e["hint"])
        assertEquals("error", (call("""{"cmd":"npe"}""")["error"] as Map<*, *>)["code"])
        assertEquals("bad_json", (call("""{"cmd":""")["error"] as Map<*, *>)["code"])
    }

    @Test fun batchArrayKeepsOrderAndGoesOnAfterFailure() {
        val r = call("""[{"cmd":"echo","x":"a"},{"cmd":"boom"},{"cmd":"echo","x":"b"}]""")["r"] as List<*>
        assertEquals(3, r.size)
        assertEquals(true, (r[0] as Map<*, *>)["ok"]); assertEquals(false, (r[1] as Map<*, *>)["ok"]); assertEquals(true, (r[2] as Map<*, *>)["ok"])
        assertEquals(2, Bridge.batch(listOf(mapOf("cmd" to "echo", "x" to 1), mapOf("cmd" to "boom"), mapOf("cmd" to "echo", "x" to 2)), true, stop = true).size)
    }

    @Test fun jsonRpc() {
        val r = call("""{"jsonrpc":"2.0","id":7,"method":"echo","params":{"x":"z"}}""")
        assertEquals(7L, r["id"]); assertEquals("z", (r["result"] as Map<*, *>)["x"])
        val e = call("""{"jsonrpc":"2.0","id":8,"method":"boom"}""")["error"] as Map<*, *>
        assertEquals("broken", (e["data"] as Map<*, *>)["code"])
    }

    @Test fun revealOnlyOnTheTrustedPath() {
        assertEquals(true, call("""{"cmd":"reveal","reveal":true}""", trusted = true)["r"])
        assertEquals(false, call("""{"cmd":"reveal","reveal":true}""", trusted = false)["r"])
        assertEquals(false, call("""{"cmd":"reveal"}""", trusted = true)["r"])
    }

    @Test fun stateFieldsDefaultsAndPaths() {
        val s = (call("""{"cmd":"state"}""")["r"] as Map<*, *>)["state"] as Map<*, *>
        assertEquals(setOf("a"), s.keys)
        val p = (call("""{"cmd":"state","fields":"a.nested.x,b"}""")["r"] as Map<*, *>)["state"] as Map<*, *>
        assertEquals(0L, p["a.nested.x"]); assertEquals(listOf(1L, 2L), p["b"])
        assertEquals("unknown_field", (call("""{"cmd":"state","fields":"zz"}""")["error"] as Map<*, *>)["code"])
    }

    @Test fun stateSinceGivesOnlyWhatChanged() {
        val c1 = ((call("""{"cmd":"state"}""")["r"]) as Map<*, *>)["cursor"] as Long
        counter = 5
        val d = call("""{"cmd":"state","since":$c1}""")["r"] as Map<*, *>
        val ch = d["changed"] as Map<*, *>
        assertEquals(mapOf("a.n" to 5L, "a.nested.x" to 10L), ch)
        val c2 = d["cursor"] as Long
        val none = call("""{"cmd":"state","since":$c2}""")["r"] as Map<*, *>
        assertNull(none["changed"])
        // a cursor too old (or unknown) gives everything, said so
        assertEquals(true, (call("""{"cmd":"state","since":99999}""")["r"] as Map<*, *>)["full"])
    }

    @Test fun diffListsGonePaths() {
        val d = Bridge.diff(mapOf("a" to mapOf("x" to 1, "y" to 2)), mapOf("a" to mapOf("x" to 3)))
        assertEquals(3L, d["a.x"]); assertEquals(listOf("a.y"), d["gone"])
    }

    @Test fun expressions() {
        val st = mapOf("playing" to mapOf("state" to "READY", "pos" to 2500, "title" to "France 2 HD"), "sync" to mapOf("busy" to false))
        val get = { p: String -> Bridge.pick(st, p) }
        assertTrue(Bridge.eval("playing.state == READY", get))
        assertTrue(Bridge.eval("playing.state == ready && playing.pos > 2000", get))
        assertFalse(Bridge.eval("playing.pos >= 3000", get))
        assertTrue(Bridge.eval("playing.pos >= 3000 || sync.busy == false", get))
        assertTrue(Bridge.eval("playing.title ~ france", get))
        assertTrue(Bridge.eval("playing.title !~ tf1", get))
        assertTrue(Bridge.eval("exists playing.title", get))
        assertTrue(Bridge.eval("!exists playing.err", get))
        assertTrue(Bridge.eval("playing.state != ERROR", get))
        assertEquals(listOf("playing", "sync"), Bridge.fieldsOf("playing.state == READY && !exists sync.err"))
    }

    @Test fun waitForPollsUntilTrueOrTimesOut() {
        Thread { Thread.sleep(80); counter = 3 }.start()
        val ok = Bridge.waitFor("a.n == 3", 2000, Bridge.Req("wait", emptyMap(), true), 10)
        assertEquals(true, ok["ok"])
        try { Bridge.waitFor("a.n == 9", 60, Bridge.Req("wait", emptyMap(), true), 10); throw AssertionError("no timeout") }
        catch (f: Bridge.Fail) { assertEquals("wait_timeout", f.code); assertTrue(f.message!!.contains("\"a.n\":3")) }
    }

    @Test fun helpListsCommandsAndFields() {
        val h = call("""{"cmd":"x"}""")
        assertEquals(false, h["ok"])
        val all = Bridge.help(null) as Map<*, *>
        assertTrue((all["commands"] as Map<*, *>).containsKey("echo"))
        assertTrue(((all["fields"] as Map<*, *>)["a"] as String).endsWith("(default)"))
        assertEquals("echo", (Bridge.help("echo") as Map<*, *>)["cmd"])
    }
}
