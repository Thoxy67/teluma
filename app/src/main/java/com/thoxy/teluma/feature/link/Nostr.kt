package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.util.WebSocket
import java.util.Base64

/**
 * The device link's way across the Internet: its messages, sealed with the group key, as ephemeral Nostr events
 * (NIP-01, kind 21000) tagged ["d", group tag], through public relays (the same scheme as Akari's watch parties). The
 * relays see a tag, sizes and times, never what is said. Each install signs with a key of its own, kept: the
 * signature proves who of the group sent an event, the seal that it is someone of the group.
 *
 * The messages are small (a status, a "take over"): video never goes this way.
 */
internal class Nostr(
    private val relays: List<String>,
    private val tag: String,
    private val key: ByteArray,
    private val secret: ByteArray,
    /** a message of another device of the group, opened (on a socket thread) */
    private val receive: (String) -> Unit,
    /**
     * how far back the relays' recent events are asked for when subscribing (s): the linked devices take the last
     * statuses; a watch party none (what an earlier host said would be followed as if it were now)
     */
    private val history: Long = 30,
    /** a relay has just connected and listens to the group's tag (on a socket thread); true: none was before it */
    private val opened: (Boolean) -> Unit = {},
) {
    /**
     * when this connection was made: events older than that and [history] are not news. It is the sender's clock
     * that dates an event: [history] is also how far behind ours that clock may be and still be heard.
     */
    private val since = System.currentTimeMillis() / 1000 - history
    /** when a relay last said it took an event of ours (0: never): what reached the group */
    @Volatile var accepted = 0L; private set
    /** seals, signs and hands the messages to the sockets, in order, off the thread that sends (the main one) */
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "nostr-send").apply { isDaemon = true } }
    private val pubkey = LinkCrypto.hex(Schnorr.publicKey(secret))
    private val links = relays.map { Line(it) }
    @Volatile private var closed = false
    /** event ids already handled */
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 512
    }

    /** relays connected right now */
    val connected get() = links.count { it.open }

    fun start() = links.forEach { it.connect() }

    /** Closes the relays once what was sent before is on its way (a goodbye). */
    fun close() {
        closed = true
        try { sender.execute { links.forEach { it.close() } }; sender.shutdown() } catch (_: Throwable) { links.forEach { it.close() } }
    }

    fun send(message: String) {
        if (closed) return
        try { sender.execute { try { sendNow(message) } catch (_: Throwable) {} } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun sendNow(message: String) {
        val content = Base64.getEncoder().encodeToString(LinkCrypto.seal(key, message))
        val createdAt = System.currentTimeMillis() / 1000
        val tags = listOf(listOf("d", tag))
        val id = eventId(pubkey, createdAt, KIND.toLong(), tags, content)
        val sig = LinkCrypto.hex(Schnorr.sign(secret, LinkCrypto.unhex(id), LinkCrypto.randomBytes(32)))
        val event = linkedMapOf("id" to id, "pubkey" to pubkey, "created_at" to createdAt, "kind" to KIND.toLong(), "tags" to tags, "content" to content, "sig" to sig)
        val frame = Json.write(listOf("EVENT", event)).toString()
        synchronized(seen) { seen[id] = true }
        links.forEach { it.write(frame) }
    }

    private fun onEvent(e: Map<*, *>) {
        val id = e["id"] as? String ?: return
        if (synchronized(seen) { seen.put(id, true) } != null) return
        val pk = e["pubkey"] as? String ?: return
        if (pk == pubkey) return
        val createdAt = (e["created_at"] as? Number)?.toLong() ?: return
        val kind = (e["kind"] as? Number)?.toLong() ?: return
        val tags = e["tags"] as? List<*> ?: return
        val content = e["content"] as? String ?: return
        val sig = e["sig"] as? String ?: return
        if (kind != KIND.toLong() || tags.none { (it as? List<*>)?.let { t -> t.size >= 2 && t[0] == "d" && t[1] == tag } == true }) return
        // older events are what a relay kept, not news. The devices' clocks are not compared any further here: what
        // is stale is told from what each sender said last ([Link.receive])
        if (createdAt < since) return
        if (eventId(pk, createdAt, kind, tags, content) != id) return
        // the seal first (cheap, and all that tells a device of the group from anyone who learnt the tag), then the signature
        val text = runCatching { LinkCrypto.unseal(key, Base64.getDecoder().decode(content)) }.getOrNull() ?: return
        val ok = runCatching { Schnorr.verify(LinkCrypto.unhex(pk), LinkCrypto.unhex(id), LinkCrypto.unhex(sig)) }.getOrDefault(false)
        if (!ok) return
        receive(text)
    }

    /** One relay: connects, subscribes to the group's tag, comes back after a drop (5 s, then up to a minute). */
    private inner class Line(private val url: String) : WebSocket.Listener {
        @Volatile var open = false
        @Volatile private var ws: WebSocket? = null
        private var delay = 5_000L
        private val sub = "t" + LinkCrypto.hex(LinkCrypto.randomBytes(6))

        fun connect() { if (!closed) WebSocket(url, this).also { ws = it }.connect() }

        fun write(frame: String) { if (open) ws?.send(frame) }

        fun close() { ws?.close() }

        override fun opened(ws: WebSocket) {
            val first = synchronized(links) { open = true; links.count { it.open } == 1 }
            delay = 5_000L
            ws.send(Json.write(listOf("REQ", sub, linkedMapOf("kinds" to listOf(KIND.toLong()), "#d" to listOf(tag), "since" to since))).toString())
            opened(first)
        }

        override fun message(ws: WebSocket, text: String) {
            val a = runCatching { Json.parse(text) }.getOrNull() as? List<*> ?: return
            if (a.size >= 3 && a[0] == "EVENT" && a[1] == sub) (a[2] as? Map<*, *>)?.let { runCatching { onEvent(it) } }
            // ["OK", id, true, ...]: the relay took an event of ours
            else if (a.size >= 3 && a[0] == "OK" && a[2] == true) accepted = System.currentTimeMillis()
        }

        override fun closed(ws: WebSocket) {
            open = false
            if (closed || this.ws !== ws) return
            val d = delay; delay = (delay * 2).coerceAtMost(60_000L)
            App.main.postDelayed({ if (!closed && this.ws === ws) connect() }, d)
        }
    }

    companion object {
        const val KIND = 21000
        val PUBLIC = listOf("wss://relay.primal.net", "wss://nos.lol", "wss://relay.nostr.net")

        fun eventId(pubkey: String, createdAt: Long, kind: Long, tags: List<*>, content: String): String =
            LinkCrypto.hex(LinkCrypto.sha256(Json.write(listOf(0L, pubkey, createdAt, kind, tags, content)).toString().toByteArray(Charsets.UTF_8)))
    }
}
