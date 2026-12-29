package com.thoxy.teluma

import com.thoxy.teluma.feature.link.LinkClock
import com.thoxy.teluma.feature.link.LinkCrypto
import com.thoxy.teluma.feature.link.Mqtt
import com.thoxy.teluma.util.MqttAddress
import com.thoxy.teluma.util.MqttWire
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The device link's MQTT client against a small server of its own. */
class MqttTest {
    /** Just enough of an MQTT 5 server; [mute]: it takes messages and says nothing. */
    private class Broker : AutoCloseable {
        val server = ServerSocket(0)
        @Volatile var mute = false; @Volatile var refuse = 0
        val users = CopyOnWriteArrayList<String?>(); val raw = CopyOnWriteArrayList<ByteArray>()
        val kept = ConcurrentHashMap<String, ByteArray>()
        private val clients = CopyOnWriteArrayList<Socket>()
        val address get() = MqttAddress.parse("mqtt://127.0.0.1:${server.localPort}")!!
        init { Thread { while (true) { val s = try { server.accept() } catch (_: Exception) { break }; Thread { runCatching { serve(s) }; clients -= s }.apply { isDaemon = true }.start() } }.apply { isDaemon = true }.start() }

        private fun send(s: Socket, b: ByteArray) = synchronized(s) { s.getOutputStream().write(b); s.getOutputStream().flush() }
        private fun serve(s: Socket) {
            val r = MqttWire.Reader(); val b = ByteArray(7); val i = s.getInputStream()
            while (true) {
                val n = i.read(b); if (n < 0) return
                for (p in r.feed(b.copyOf(n))) when (p.type) {
                    1 -> { users += user(p.body); send(s, byteArrayOf(0x20, 3, 0, refuse.toByte(), 0)) }
                    8 -> { send(s, byteArrayOf(0x90.toByte(), 4, p.body[0], p.body[1], 0, 0)); clients += s; for ((t, d) in kept) send(s, MqttWire.publish(t, d, 0, true, 0)) }
                    3 -> {
                        val m = MqttWire.message(p)!!; raw += m.data
                        if (mute) continue
                        if (m.retained) { if (m.data.isEmpty()) kept.remove(m.topic) else kept[m.topic] = m.data }
                        if (m.qos == 1) send(s, MqttWire.puback(m.id))
                        for (c in clients) if (c !== s) runCatching { send(c, MqttWire.publish(m.topic, m.data, 0, false, 0)) }
                    }
                    12 -> if (!mute) send(s, byteArrayOf(0xD0.toByte(), 0))
                    14 -> return
                }
            }
        }
        /** the user name of a CONNECT (name, level, flags, keep alive, no properties, client id, user) */
        private fun user(b: ByteArray): String? {
            if (b[7].toInt() and 0x80 == 0) return null
            val at = 13 + ((b[11].toInt() and 0xFF) shl 8 or (b[12].toInt() and 0xFF)); val n = (b[at].toInt() and 0xFF) shl 8 or (b[at + 1].toInt() and 0xFF)
            return String(b, at + 2, n)
        }
        fun drop() = clients.forEach { it.close() }
        override fun close() { server.close(); drop() }
    }

    private val open = ArrayList<AutoCloseable>()
    private val mono = LinkClock.mono
    @Before fun up() { LinkClock.mono = { System.nanoTime() / 1_000_000 } }
    @After fun down() { open.forEach { it.close() }; LinkClock.mono = mono }
    private fun broker() = Broker().also { open += it }
    private val key = ByteArray(32) { 5 }
    private fun client(b: Broker, tag: String = "tag", k: ByteArray = key, got: (String, Boolean) -> Unit = { _, _ -> }): Mqtt {
        val l = CountDownLatch(1)
        val m = Mqtt(b.address, tag, k, got) { l.countDown() }; open += AutoCloseable { m.close() }
        m.start(); if (b.refuse == 0) assertTrue(l.await(5, TimeUnit.SECONDS)); return m
    }
    private fun until(ms: Long = 5_000, what: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (what()) return true; Thread.sleep(10) }; return what() }
    private fun Mqtt.say(t: String): Boolean { var ok = false; val l = CountDownLatch(1); send(LinkCrypto.seal(key, t)) { ok = it; l.countDown() }; assertTrue(l.await(12, TimeUnit.SECONDS)); return ok }

    @Test fun messagesPassSealedAndAreSaidTaken() {
        val b = broker(); val got = CopyOnWriteArrayList<String>()
        client(b) { t, _ -> got += t }; val a = client(b)
        assertTrue(a.up); assertTrue(a.say("bonjour " + "x".repeat(40_000)))
        assertTrue(a.tookAt > 0); assertTrue(until { got.size == 1 }); assertTrue(got[0].startsWith("bonjour x"))
        assertEquals("the group's tag stands for the login", setOf("tag"), b.users.toSet())
        assertTrue("the server reads nothing", b.raw.none { String(it, Charsets.ISO_8859_1).contains("bonjour") })
    }

    @Test fun aStatusIsKeptForWhoComesAndGoesWithItsDevice() {
        val b = broker(); val a = client(b)
        a.keep("dev", LinkCrypto.seal(key, "one")); a.keep("dev", LinkCrypto.seal(key, "two"))
        assertTrue(until { b.raw.size == 2 })
        val got = CopyOnWriteArrayList<Pair<String, Boolean>>(); client(b) { t, note -> got += t to note }
        assertTrue(until { got.size == 1 }); assertEquals("two" to false, got[0])
        // it takes the group elsewhere: only its note is left
        a.leaveNote("dev", LinkCrypto.seal(key, "moved")); assertTrue(until { b.kept.size == 1 && b.raw.size == 4 })
        val late = CopyOnWriteArrayList<Pair<String, Boolean>>(); client(b) { t, note -> late += t to note }
        assertTrue(until { late.size == 1 }); assertEquals("moved" to true, late[0])
        assertFalse("the device's id is not told", b.kept.keys.any { "dev" in it })
    }

    @Test fun anotherGroupsMessagesAreNothing() {
        val b = broker(); val got = CopyOnWriteArrayList<String>()
        client(b, k = ByteArray(32) { 6 }) { t, _ -> got += t }; client(b, tag = "other") { t, _ -> got += t }
        assertTrue(client(b).say("secret")); Thread.sleep(200); assertTrue(got.isEmpty())
    }

    @Test fun aServerThatSaysNothingIsNotUp() {
        val b = broker(); val a = client(b)
        b.mute = true
        assertFalse("not taken", a.say("x")); assertFalse(a.up)
    }

    @Test fun itComesBackWhenTheConnectionBreaks() {
        val b = broker(); val a = client(b)
        b.drop(); assertTrue(until { !a.up }); assertTrue(until(8_000) { a.up }); assertTrue(a.say("again"))
    }

    @Test fun aRefusalIsNoWay() {
        val b = broker(); b.refuse = 0x87; val a = client(b)
        assertTrue(until { b.users.size == 1 }); Thread.sleep(200); assertFalse(a.up); assertFalse(a.say("x"))
    }

    @Test fun addresses() {
        val a = MqttAddress.parse("wss://me:p%40ss@mqtt.example.org/mqtt")!!
        assertEquals("me", a.user); assertEquals("p@ss", a.pass); assertEquals("mqtt.example.org", a.shown); assertFalse("p@ss" in a.place || "me" in a.url)
        assertEquals(a.text, MqttAddress.parse(a.text)!!.text)
        assertEquals(8883, MqttAddress.parse("broker.example.org")!!.port); assertEquals("h.example:1884", MqttAddress.parse("mqtt://h.example:1884")!!.shown)
        for (bad in listOf("", "http://h", "wss://", "mqtts://h/x", "wss://h/a?b=c", "h:99999", "a b")) assertNull(bad, MqttAddress.parse(bad))
        assertEquals(Mqtt.nameOf(a), Mqtt.nameOf(MqttAddress.parse("wss://other@mqtt.example.org/mqtt")!!))
        assertNotEquals(Mqtt.nameOf(a), Mqtt.nameOf(MqttAddress.parse(Mqtt.DEFAULT)!!))
    }
}
