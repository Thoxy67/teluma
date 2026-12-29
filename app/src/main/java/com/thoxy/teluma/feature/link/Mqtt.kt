package com.thoxy.teluma.feature.link

import com.thoxy.teluma.util.BytePipe
import com.thoxy.teluma.util.MqttAddress
import com.thoxy.teluma.util.MqttWire
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The messages of a group through one MQTT 5 server ([Link.server]: Teluma's own, or the user's), sealed with the
 * group's key like on every way: the server sees the group's tag, sizes and times, never the content.
 *
 * - `teluma/<tag>/m`: what is said; `teluma/<tag>/s/<device>`: a device's status when others must find it (the streams
 *   it lists), which the server keeps [KEPT_S] seconds and hands to whoever comes.
 * - `teluma/<tag>/v/<device>`: the note a device leaves when it takes the group to another server.
 * - a message that matters is QoS 1: the server says it took it ([tookAt]). One it does not answer within [ANSWER_MS]
 *   means a dead connection: it is dropped and made again. A remote's key press is QoS 0.
 * - without a login of its own, a server is given the group's tag as the user name: the rules of Teluma's server
 *   (server/mqtt) let that name read and write the topics of its group alone.
 *
 * Everything runs on one thread of its own ([worker]).
 */
internal class Mqtt(
    private val server: MqttAddress,
    private val tag: String,
    private val key: ByteArray,
    /** a message of the group, opened (on this way's thread), and whether it is a note left by a device that went elsewhere ([leaveNote]) */
    private val receive: (String, Boolean) -> Unit,
    /** the server answers and the group's topics are listened to (on this way's thread) */
    private val opened: () -> Unit = {},
) {
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mqtt").apply { isDaemon = true } }
    private val root = "teluma/$tag/"
    @Volatile private var closed = false
    @Volatile private var line: Line? = null
    private var delay = FIRST_MS
    private var again: java.util.concurrent.Future<*>? = null
    /** when the server last refused a message (its rules, a quota): the way does not count for [REFUSED_MS] */
    @Volatile private var refusedAt = 0L

    /** the server listens and answers */
    val up get() = line?.ready == true && LinkClock.since(refusedAt) > REFUSED_MS
    /** when the server last said it took a message of this device (monotonic; 0: never) */
    @Volatile var tookAt = 0L; private set

    private fun run(what: () -> Unit) {
        try { worker.execute { try { what() } catch (t: Throwable) { LinkLog.i { "mqtt: $t" } } } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }
    private fun later(ms: Long, what: () -> Unit) =
        try { worker.schedule({ try { what() } catch (t: Throwable) { LinkLog.i { "mqtt: $t" } } }, ms, TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.RejectedExecutionException) { null }

    fun start() = run { connect() }

    /** Closes the connection once what was sent before is on its way (a goodbye). */
    fun close() { closed = true; run { line?.end(bye = true); worker.shutdown() } }

    /** The network changed: the connection of the old one is dead without knowing it yet. */
    fun reconnect() = run { if (!closed) { delay = FIRST_MS; line?.end(); connect() } }

    private fun connect() {
        again?.cancel(false); again = null
        if (closed || line != null) return
        line = Line().also { it.pipe.open() }
    }

    fun send(sealed: ByteArray, quick: Boolean = false, done: (Boolean) -> Unit = {}) = publish("m", sealed, quick, 0, done)

    /** This device's status: said to who listens and kept, replacing the one before, for who comes. */
    fun keep(device: String, sealed: ByteArray, done: (Boolean) -> Unit = {}) = publish(shelf(device), sealed, false, KEPT_S, done)

    /** This device's last status here, kept [NOTE_S]: it says the server the group moved to, for the devices that come later. */
    fun leaveNote(device: String, sealed: ByteArray) { clear(device); publish(shelf(device).replace("s/", "v/"), sealed, false, NOTE_S) {} }

    /** the status kept of this device goes (it leaves the group) */
    fun clear(device: String) = publish(shelf(device), ByteArray(0), false, 1) {}

    private fun shelf(device: String) = "s/" + LinkCrypto.hex(LinkCrypto.sha256("$tag|$device".toByteArray(Charsets.UTF_8))).take(32)

    private fun publish(topic: String, data: ByteArray, quick: Boolean, keptS: Long, done: (Boolean) -> Unit) {
        if (closed) return done(false)
        run { line?.takeIf { it.ready }?.publish(root + topic, data, quick, keptS, done) ?: done(false) }
    }

    /** one connection to the server; its calls run on [worker] */
    private inner class Line : BytePipe.Listener {
        val pipe = BytePipe.to(server, this)
        private val reader = MqttWire.Reader()
        /** the server listens to this device, and this device to the group */
        @Volatile var ready = false
        private var over = false
        private var nextId = 1
        private val waiting = HashMap<Int, (Boolean) -> Unit>()
        private var pinged = false

        init { later(CONNECT_MS) { if (!ready) end() } }

        override fun opened() { run {
            val login = server.user != null
            pipe.write(MqttWire.connect("teluma-" + LinkCrypto.hex(LinkCrypto.randomBytes(8)), server.user ?: tag, if (login) server.pass else null, KEEP_ALIVE_S))
        } }
        override fun data(b: ByteArray) = run { if (!over) try { reader.feed(b).forEach { on(it) } } catch (t: Throwable) { LinkLog.i { "mqtt: $t" }; end() } }
        override fun closed() = run { end() }

        private fun on(p: MqttWire.Packet) {
            if (over) return
            when (p.type) {
                MqttWire.CONNACK -> {
                    val why = MqttWire.connackReason(p)
                    if (why != 0) { LinkLog.i { "mqtt: refused (0x${why.toString(16)})" }; delay = LAST_MS; end() }
                    else pipe.write(MqttWire.subscribe(1, "$root#"))
                }
                MqttWire.SUBACK -> {
                    val why = MqttWire.subackReason(p)
                    if (why >= 0x80) { LinkLog.i { "mqtt: topics refused (0x${why.toString(16)})" }; delay = LAST_MS; end(); return }
                    ready = true; delay = FIRST_MS
                    LinkLog.i { "mqtt: up" }
                    ping()
                    opened.invoke()
                }
                MqttWire.PUBLISH -> {
                    val m = MqttWire.message(p) ?: return
                    if (m.qos == 1) pipe.write(MqttWire.puback(m.id))
                    if (!m.topic.startsWith(root) || m.data.isEmpty()) return
                    val text = runCatching { LinkCrypto.unseal(key, m.data) }.getOrNull() ?: return
                    receive(text, m.topic.startsWith(root + "v/"))
                }
                MqttWire.PUBACK -> {
                    val (id, why) = MqttWire.ack(p) ?: return
                    val done = waiting.remove(id) ?: return
                    if (why < 0x80) tookAt = LinkClock.now() else { LinkLog.i { "mqtt: message refused (0x${why.toString(16)})" }; refusedAt = LinkClock.now() }
                    done(why < 0x80)
                }
                MqttWire.PINGRESP -> pinged = false
                MqttWire.DISCONNECT -> end()
            }
        }

        fun publish(topic: String, data: ByteArray, quick: Boolean, keptS: Long, done: (Boolean) -> Unit) {
            if (quick) return done(pipe.write(MqttWire.publish(topic, data, 0, false, 0)))
            do { nextId = if (nextId >= 0xFFFF) 2 else nextId + 1 } while (nextId in waiting)
            val id = nextId
            waiting[id] = done
            if (!pipe.write(MqttWire.publish(topic, data, id, keptS > 0, keptS))) { waiting.remove(id); done(false); return }
            later(ANSWER_MS) { if (id in waiting) { LinkLog.i { "mqtt: no answer" }; end() } }
        }

        private fun ping() {
            if (over) return
            pinged = true; pipe.write(MqttWire.PING)
            later(ANSWER_MS) { if (!over && pinged) { LinkLog.i { "mqtt: silent" }; end() } }
            later(PING_MS) { ping() }
        }

        fun end(bye: Boolean = false) {
            if (over) return
            over = true; ready = false
            if (bye) pipe.write(MqttWire.BYE)
            pipe.close()
            if (line === this) line = null
            waiting.values.toList().also { waiting.clear() }.forEach { it(false) }
            if (closed) return
            // (not all at the same moment when the server comes back)
            again?.cancel(false)
            again = later(delay + LinkCrypto.random.nextInt(delay.toInt() / 2)) { connect() }
            delay = (delay * 2).coerceAtMost(LAST_MS)
        }
    }

    companion object {
        /** Teluma's server; server/mqtt holds what it runs, for anyone who wants their own */
        const val DEFAULT = "wss://teluma.thoxy.xyz/mqtt"
        /** how long the server keeps a status */
        const val KEPT_S = 120L
        /** as long as a device of the group is remembered ([Link.KNOWN_DAYS]) */
        const val NOTE_S = 7 * 86_400L
        const val ANSWER_MS = 8_000L
        private const val CONNECT_MS = 25_000L
        private const val PING_MS = 20_000L
        private const val KEEP_ALIVE_S = 45
        private const val REFUSED_MS = 60_000L
        private const val FIRST_MS = 2_000L
        private const val LAST_MS = 60_000L

        /** a server as the devices of a group tell each other they use it */
        fun nameOf(a: MqttAddress): String = LinkCrypto.hex(LinkCrypto.sha256(("teluma-mqtt|" + a.place).toByteArray(Charsets.UTF_8))).take(12)
    }
}
