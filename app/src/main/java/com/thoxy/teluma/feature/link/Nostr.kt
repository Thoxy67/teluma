package com.thoxy.teluma.feature.link

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.util.WebSocket
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The device link's way across the Internet: its messages, sealed with the group key, as Nostr events (NIP-01)
 * through public relays: ephemeral events (kind 21000) tagged ["d", group tag] for what is said, and one addressable
 * event per device (kind 30078, ["d", its own tag], ["t", group tag], NIP-40 expiry) for its status: the streams it
 * holds stay on the relays for a newcomer to read, even when that device cannot answer at the moment. The relays see a
 * tag, sizes and times, never what is said. Each start signs with a key of its own: the signature proves who sent an
 * event, the seal that it is someone of the group.
 *
 * What the relays are worth is measured, never assumed:
 * - a relay is healthy when it gives back what this device sends (its own events, or an "OK") within [ECHO_MS]; one
 *   that takes the socket and says nothing (it happens), or refuses ("OK false", rate-limited...), is not;
 * - the way is [up] when a majority of the relays are healthy, and an event is delivered ([send]'s answer) when a
 *   majority took it: any two majorities share a relay, so two devices that both count themselves heard hear each
 *   other.
 * Events are not filtered by their date here (the devices' clocks are not compared): what is fresh is decided by
 * [Link] from what each sender says ([LinkInbox]).
 */
internal class Nostr(
    private val relays: List<String>,
    private val tag: String,
    private val key: ByteArray,
    private val secret: ByteArray,
    /**
     * a message of another device of the group, opened (on a socket thread), the key that signed it, and whether it is
     * an ephemeral event a relay kept and hands again at the subscription (before its EOSE: perhaps long stale)
     */
    private val receive: (String, String, Boolean) -> Unit,
    /** how far back (s) the relays' kept events are asked for when subscribing: what is stale is the receiver's call */
    private val history: Long = 3600,
    /** a relay has just connected and listens to the group's tag (on a socket thread); true: none was before it */
    private val opened: (Boolean) -> Unit = {},
) {
    /** seals, signs and hands the messages to the sockets, in order, off the thread that sends (the main one) */
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nostr-send").apply { isDaemon = true } }
    private val pubkeyBytes = Schnorr.publicKey(secret)
    val pubkey: String = LinkCrypto.hex(pubkeyBytes)
    private val links = relays.map { Line(it) }
    @Volatile private var closed = false
    /** event ids already handled */
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 1024
    }
    /** this device's events on their way: which relays took them */
    private class Sent(val at: Long, /** a status for the relays to keep ([keep]) */ val kept: Boolean, val done: (Boolean) -> Unit) { val took = HashSet<Int>(); var over = false }
    private val sent = LinkedHashMap<String, Sent>()

    /** a majority of the relays */
    val quorum get() = links.size / 2 + 1
    /** relays connected right now */
    val connected get() = links.count { it.open }
    /** relays that give back what is sent */
    val healthy get() = links.count { it.healthy }
    /** a majority of the relays work: what is sent reaches whoever listens to a majority too */
    val up get() = healthy >= quorum
    /** when an event of this device was last taken by a majority of the relays (monotonic; 0: never) */
    @Volatile var quorumAt = 0L; private set

    fun start() = links.forEach { it.connect() }

    /** Closes the relays once what was sent before is on its way (a goodbye). */
    fun close() {
        closed = true
        try { worker.execute { links.forEach { it.close() } }; worker.shutdown() } catch (_: Throwable) { links.forEach { it.close() } }
    }

    /** The network changed (Wi-Fi to mobile data): sockets of the old one are dead without knowing it yet. */
    fun reconnect() { if (!closed) links.forEach { it.restart() } }

    /** Sends [sealed] (a message sealed with the group key); [done] true once a majority of the relays took it. */
    fun send(sealed: ByteArray, done: (Boolean) -> Unit = {}) = post(KIND, listOf(listOf("d", tag)), sealed, done)

    /**
     * This device's status kept on the relays (replacing the one before), until [ttlS] seconds: a device that comes
     * reads it at once ([KEPT]), whether or not this one answers. A help only: a relay that refuses to keep events (many
     * do, or limit them) still carries the live ones, so what becomes of these says nothing of its health.
     */
    fun keep(device: String, sealed: ByteArray, ttlS: Long) {
        val d = LinkCrypto.hex(LinkCrypto.sha256((tag + "|" + device).toByteArray(Charsets.UTF_8))).take(32)
        post(KEPT, listOf(listOf("d", d), listOf("t", tag), listOf("expiration", (LinkClock.wall() / 1000 + ttlS).toString())), sealed) {}
    }

    private fun post(kind: Int, tags: List<List<String>>, sealed: ByteArray, done: (Boolean) -> Unit) {
        if (closed) return done(false)
        try {
            worker.execute {
                try { sendNow(kind, tags, sealed, done) } catch (_: Throwable) { done(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { done(false) }
    }

    private fun sendNow(kind: Int, tags: List<List<String>>, sealed: ByteArray, done: (Boolean) -> Unit) {
        val content = Base64.getEncoder().encodeToString(sealed)
        val createdAt = LinkClock.wall() / 1000
        val id = eventId(pubkey, createdAt, kind.toLong(), tags, content)
        val sig = LinkCrypto.hex(Schnorr.sign(secret, LinkCrypto.unhex(id), LinkCrypto.randomBytes(32)))
        val event = linkedMapOf("id" to id, "pubkey" to pubkey, "created_at" to createdAt, "kind" to kind.toLong(), "tags" to tags, "content" to content, "sig" to sig)
        val frame = Json.write(listOf("EVENT", event)).toString()
        synchronized(seen) { seen[id] = true }
        val kept = kind == KEPT
        val s = Sent(LinkClock.now(), kept, done)
        synchronized(sent) {
            sent[id] = s
            while (sent.size > 64) sent.remove(sent.keys.first())?.let { if (!it.over) { it.over = true; worker.execute { it.done(false) } } }
        }
        val wrote = links.count { it.write(frame, kept) }
        if (wrote < quorum) { finish(id, false); return }
        // not taken by a majority in time: not delivered (what reached some relays may still be heard)
        worker.schedule({ finish(id, false) }, ECHO_MS, TimeUnit.MILLISECONDS)
    }

    private fun finish(id: String, ok: Boolean) {
        val s = synchronized(sent) { sent[id]?.takeIf { !it.over }?.also { it.over = true } } ?: return
        if (ok && !s.kept) quorumAt = LinkClock.now()
        try { s.done(ok) } catch (_: Throwable) {}
    }

    /** relay [i] took or gave back this device's event [id] */
    private fun took(i: Int, id: String) {
        val enough = synchronized(sent) { val s = sent[id] ?: return; s.took += i; !s.over && s.took.size >= quorum }
        if (enough) finish(id, true)
    }

    private fun onEvent(i: Int, e: Map<*, *>, beforeEose: Boolean) {
        val id = e["id"] as? String ?: return
        val pk = e["pubkey"] as? String ?: return
        // this device's own event, given back: the relay works
        if (pk == pubkey) { links[i].answered(); took(i, id); return }
        if (synchronized(seen) { seen.put(id, true) } != null) return
        val createdAt = (e["created_at"] as? Number)?.toLong() ?: return
        val kind = (e["kind"] as? Number)?.toLong() ?: return
        val tags = e["tags"] as? List<*> ?: return
        val content = e["content"] as? String ?: return
        val sig = e["sig"] as? String ?: return
        val mark = if (kind == KIND.toLong()) "d" else if (kind == KEPT.toLong()) "t" else return
        if (tags.none { (it as? List<*>)?.let { t -> t.size >= 2 && t[0] == mark && t[1] == tag } == true }) return
        if (eventId(pk, createdAt, kind, tags, content) != id) return
        // the seal first (cheap, and all that tells a device of the group from anyone who learnt the tag), then the signature
        val text = runCatching { LinkCrypto.unseal(key, Base64.getDecoder().decode(content)) }.getOrNull() ?: return
        val ok = runCatching { Schnorr.verify(LinkCrypto.unhex(pk), LinkCrypto.unhex(id), LinkCrypto.unhex(sig)) }.getOrDefault(false)
        if (!ok) return
        receive(text, pk, beforeEose && kind == KIND.toLong())
    }

    /** One relay: connects, subscribes to the group's tag, comes back after a drop (5 s, then up to a minute). */
    private inner class Line(private val url: String) : WebSocket.Listener {
        @Volatile var open = false
        @Volatile private var ws: WebSocket? = null
        private var delay = 5_000L
        private val sub = "t" + LinkCrypto.hex(LinkCrypto.randomBytes(6))
        /** the relay said it has handed every kept event (EOSE): what comes now is live */
        @Volatile private var live = false
        private val index get() = links.indexOf(this)
        /** monotonic: last event of ours written, last answer (an echo or an OK), last refusal */
        @Volatile private var wroteAt = 0L
        @Volatile private var answeredAt = 0L
        @Volatile private var refusedAt = 0L
        /** when it last refused to keep a status: none is given to it for [KEEP_AGAIN_MS] */
        @Volatile private var keepRefusedAt = 0L

        /** open, and it answers what it is given (an event written [ECHO_MS] ago with no answer: mute), and refused nothing lately */
        val healthy get() = open && answeredAt != 0L && (answeredAt >= wroteAt || LinkClock.since(wroteAt) < ECHO_MS) && LinkClock.since(refusedAt) > REFUSED_MS

        fun connect() { if (!closed) WebSocket(url, this).also { ws = it }.connect() }

        fun write(frame: String, kept: Boolean): Boolean {
            if (!open || kept && LinkClock.since(keepRefusedAt) < KEEP_AGAIN_MS) return false
            val ok = ws?.send(frame) == true
            if (ok && !kept && answeredAt >= wroteAt) wroteAt = LinkClock.now()
            return ok
        }

        fun answered() { answeredAt = LinkClock.now() }

        fun close() { ws?.close() }

        /** drops this socket and connects again at once */
        fun restart() { val w = ws; ws = null; open = false; delay = 5_000L; w?.close(); connect() }

        override fun opened(ws: WebSocket) {
            if (this.ws !== ws) return
            answeredAt = 0L; wroteAt = 0L; live = false
            val first = synchronized(links) { open = true; links.count { it.open } == 1 }
            delay = 5_000L
            val since = LinkClock.wall() / 1000 - history
            ws.send(Json.write(listOf("REQ", sub,
                linkedMapOf("kinds" to listOf(KIND.toLong()), "#d" to listOf(tag), "since" to since),
                linkedMapOf("kinds" to listOf(KEPT.toLong()), "#t" to listOf(tag)))).toString())
            opened(first)
        }

        override fun message(ws: WebSocket, text: String) {
            val a = runCatching { Json.parse(text) }.getOrNull() as? List<*> ?: return
            val i = index
            when (a.getOrNull(0)) {
                "EVENT" -> if (a.size >= 3 && a[1] == sub) (a[2] as? Map<*, *>)?.let { runCatching { onEvent(i, it, !live) } }
                "EOSE" -> if (a.getOrNull(1) == sub) live = true
                // ["OK", id, true|false, "prefix: why"]: the relay took an event of ours, or refused it (rate-limited,
                // blocked, pow...: no use until it changes its mind)
                "OK" -> if (a.size >= 3) {
                    val id = a[1] as? String ?: return
                    if (a[2] == true) { answered(); took(i, id) }
                    else if (synchronized(sent) { sent[id]?.kept } == true) keepRefusedAt = LinkClock.now()
                    else refusedAt = LinkClock.now()
                }
                // the relay ended the subscription, or wants a sign-in this client does not do: as good as mute
                "CLOSED", "AUTH" -> refusedAt = LinkClock.now()
            }
        }

        override fun closed(ws: WebSocket) {
            if (this.ws !== ws) return
            open = false
            if (closed) return
            val d = delay; delay = (delay * 2).coerceAtMost(60_000L)
            try { worker.schedule({ if (!closed && this.ws === ws) connect() }, d, TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
        }
    }

    companion object {
        const val KIND = 21000
        /** the addressable kind of a device's kept status */
        const val KEPT = 30078
        /** a relay that has not given back what it was sent after this long is mute */
        const val ECHO_MS = 8_000L
        /** a relay that refused something is left out for this long */
        const val REFUSED_MS = 60_000L
        /** a relay that refused to keep a status is asked again after this long */
        const val KEEP_AGAIN_MS = 600_000L

        /**
         * The relays, from five different operators (2026-12: each one accepted and delivered kind 21000 events and kept
         * kind 30078 ones). relay.primal.net, in the first list, took the sockets and never answered: left out. Old and
         * new versions must still share a majority: change at most two of them in a release.
         */
        val PUBLIC = listOf("wss://nos.lol", "wss://relay.nostr.net", "wss://relay.snort.social", "wss://purplerelay.com", "wss://nostr.mom")

        /** Settings > Linked devices > Relays: the user's list (one wss:// address a line), else [PUBLIC] */
        fun list(custom: String): List<String> =
            custom.split('\n', ',', ' ').map { it.trim() }.filter { it.startsWith("wss://") && it.length in 8..200 }.distinct().take(12).ifEmpty { PUBLIC }

        fun eventId(pubkey: String, createdAt: Long, kind: Long, tags: List<*>, content: String): String =
            LinkCrypto.hex(LinkCrypto.sha256(Json.write(listOf(0L, pubkey, createdAt, kind, tags, content)).toString().toByteArray(Charsets.UTF_8)))
    }
}
