package com.thoxy.teluma.feature.link

import com.thoxy.teluma.feature.link.iroh.Iroh

/**
 * iroh as a way of the group (docs/iroh.md): a QUIC link to each device, by its endpoint id, through n0's relays until
 * a direct path is found. A per-device way ([room] false): [direct] writes the sealed message on the link's stream
 * ([LinkTransport.Kind.RELIABLE]) or, for a remote's key press ([LinkTransport.Kind.QUICK]), as one datagram (the
 * stream above [DATAGRAM_MAX]). What comes back is the same sealed group message as on the other ways: the endpoint id
 * only says which link it came by, never who wrote it ([Link.receive] decides, see [bound]).
 *
 * - An endpoint id is learnt only from a device's sealed status (`ik`, and `ia` its address as text): [learn]. Those
 *   of the group are kept ([Link]) and dialed as soon as the endpoint is up ([plan]): a launch does not wait for any
 *   lookup (n0 DNS, the Mainline DHT and mDNS run together inside iroh).
 * - The group's room (gossip, members found on the Mainline DHT, ~10 s) is only for finding devices whose id is not
 *   known yet (a device that has just joined, or one lost after its id changed): it never stands between a launch
 *   and a stream ([room] runs in the background, its members come as [onNeighbor]).
 * - [up]: the home relay is connected, or a link is up (a LAN without Internet). [reaches]: a link to that device is up.
 *   A send that fails ([Iroh.Event.Sent] false) is a delivery failure like any other way's.
 *
 * Main thread: every call and every event ([node]'s executor is the main thread's).
 */
internal class IrohTransport(
    private val node: () -> IrohNode?,
    /** the addresses the node has dialed already (started early, off the main thread) */
    private val dialed: Set<String> = emptySet(),
    /** the group's room secret ([roomSecret]) */
    private val roomKey: ByteArray,
    /** a message from the endpoint [String], as the node gives it ([Link]'s opens the seal before this thread sees it) */
    private val onMessage: (ByteArray, String) -> Unit,
    /**
     * a link has come up (its endpoint), or the relay (null): everyone's status is asked for ([Link.wayUp]), and straight
     * from that endpoint; true: the way was down before
     */
    private val onUp: (Boolean, String?) -> Unit,
    /** a member of the group's room, its endpoint id (said by nobody we can trust yet: greeted with a sealed status) */
    private val onNeighbor: (String) -> Unit,
    /** this endpoint's address changed (said in the next status) */
    private val onAddr: () -> Unit = {},
) : LinkTransport {
    override val name = NAME
    override val room = false

    private var n: IrohNode? = null
    @Volatile private var relay = false
    /** endpoint ids with a link up, and whether its path is direct */
    private val linked = HashMap<String, Boolean>()
    /** device id → address text ("<id> relay:<url> <ip:port>..." or the bare id) */
    private val hints = HashMap<String, String>()
    private val pending = HashMap<Long, (Boolean) -> Unit>()
    private var token = 0L
    /** when each endpoint was last dialed, and the wait before the next try ([nudge]) */
    private val dialAt = HashMap<String, Long>()
    private val dialGap = HashMap<String, Long>()
    private var topic: ByteArray? = null
    /** when something last came from each endpoint (monotonic) */
    private val heard = HashMap<String, Long>()
    @Volatile private var closed = false

    /** this endpoint's id, null before [start] */
    val id: String? get() = n?.id
    /** this endpoint's address as text, for the status (`ia`) */
    val addr: String? get() = n?.addr
    override val up get() = relay || linked.isNotEmpty()
    /** links up, for the settings and the log */
    val links: Int get() = linked.size
    val inRoom get() = topic != null

    override fun start() {
        if (n != null || closed) return
        val node = node() ?: return
        n = node
        // the devices already known are dialed at once, each with the address it said last
        for (a in plan(hints)) if (a !in dialed) node.connect(a)
    }

    override fun close() {
        closed = true
        val node = n; n = null
        topic = null; linked.clear(); relay = false
        failAll()
        node?.close()
    }

    private fun failAll() {
        val l = synchronized(pending) { pending.values.toList().also { pending.clear() } }
        l.forEach { it(false) }
    }

    /**
     * A link is up to [peer] and something came over it lately ([QUIET_MS]: a device says its status every 15 s). QUIC
     * notices a dead link only after ~30 s of silence: until then writes on it "succeed", and would count as delivered.
     */
    override fun reaches(peer: Link.Peer) = peer.addrs[NAME]?.let { linked.containsKey(it) && live(it) } == true

    private fun live(ep: String) = LinkClock.since(heard[ep] ?: 0L) < QUIET_MS

    /** the endpoint id of [peer] is known: a message to it may dial it */
    override fun knows(peer: Link.Peer) = peer.addrs[NAME] != null

    /** the link to [peer] is down: dialed now, then again after 15 s, 30 s... up to 5 min between tries (reset when it comes up) */
    override fun nudge(peer: Link.Peer) {
        val ep = peer.addrs[NAME] ?: return
        val node = n ?: return
        if (linked.containsKey(ep)) return
        val wait = dialGap[ep] ?: 0L
        if (LinkClock.since(dialAt[ep] ?: 0L) < wait) return
        dialAt[ep] = LinkClock.now(); dialGap[ep] = if (wait == 0L) DIAL_MIN_MS else (wait * 2).coerceAtMost(DIAL_MAX_MS)
        node.connect(hints[peer.id] ?: ep)
    }

    /** nothing to everyone: each device gets its own copy ([direct]) */
    override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = done(false)

    override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) {
        val ep = peer.addrs[NAME] ?: return done(false)
        // taken by a link that has gone quiet: not a delivery
        send(ep, sealed, kind) { ok -> done(ok && live(ep)) }
    }

    /** to an endpoint whose device is not known yet (a member of the room) */
    fun sendTo(ep: String, sealed: ByteArray, done: (Boolean) -> Unit = {}) = send(ep, sealed, LinkTransport.Kind.RELIABLE, done)

    private fun send(ep: String, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) {
        val node = n ?: return done(false)
        val t = synchronized(pending) { (++token).also { pending[it] = done } }
        if (!node.send(ep, sealed, reliable(kind, sealed.size), t)) synchronized(pending) { pending.remove(t) }?.invoke(false)
    }

    /**
     * [peer]'s endpoint, as its sealed status said it ([parse]): kept for the next start, and dialed now when no link
     * is up (a device first heard through another way).
     */
    fun learn(peer: Link.Peer, ep: String, text: String?) {
        val was = peer.addrs[NAME]
        peer.addrs[NAME] = ep
        hints[peer.id] = text ?: hints[peer.id]?.takeIf { it.startsWith(ep) } ?: ep
        // one of the group for the endpoint too: its links are not counted among the strangers'
        if (was != ep) { dialAt.remove(ep); dialGap.remove(ep); n?.know(hints[peer.id] ?: ep) }
        nudge(peer)
    }

    /** the devices whose endpoints are known (device id → address text), kept by [Link] between starts */
    fun known(): Map<String, String> = HashMap(hints)
    fun seed(stored: Map<String, String>) { hints.putAll(stored) }
    fun forget(device: String) { hints.remove(device) }

    /** Joins or leaves the group's room (in the background: members come as [onNeighbor]). */
    fun room(on: Boolean) {
        val node = n ?: return
        if (on && topic == null) { topic = node.joinRoom(roomKey); LinkLog.i { "iroh room joined" } }
        else if (!on) topic?.let { node.leave(it); topic = null; LinkLog.i { "iroh room left" } }
    }

    /**
     * Some time after a network change ([since]): a link that has said nothing since (asked for a status, it did not
     * answer) is taken as dead, its paths gone with the old network (after an outage iroh may keep a stale path until
     * QUIC gives up, ~30 s): closed and dialed again at once, as at a start.
     */
    fun recheck(since: Long) {
        val node = n ?: return
        for (ep in linked.keys.toList()) {
            if ((heard[ep] ?: 0L) >= since) continue
            LinkLog.i { "iroh ${ep.take(8)}: said nothing lately, dialed again" }
            linked.remove(ep)
            node.disconnect(ep)
            node.connect(hints.values.firstOrNull { it.startsWith(ep) } ?: ep)
        }
    }

    /** The network changed: the paths are probed again at once. */
    fun networkChange() {
        n?.networkChange()
        dialAt.clear(); dialGap.clear()
    }

    /** An event of the endpoint (main thread). */
    fun onEvent(e: Iroh.Event) {
        if (closed) return
        when (e) {
            is Iroh.Event.Message -> { heard[e.peer] = LinkClock.now(); onMessage(e.data, e.peer) }
            is Iroh.Event.Sent -> synchronized(pending) { pending.remove(e.token) }?.invoke(e.ok)
            is Iroh.Event.PeerUp -> {
                val first = !up
                linked[e.peer] = false
                heard[e.peer] = LinkClock.now()
                dialGap.remove(e.peer)
                LinkLog.i { "iroh up ${e.peer.take(8)} out=${e.outgoing}" }
                onUp(first, e.peer)
            }
            is Iroh.Event.PeerDown -> { linked.remove(e.peer); LinkLog.i { "iroh down ${e.peer.take(8)}: ${e.reason}" } }
            is Iroh.Event.Path -> {
                if (linked.containsKey(e.peer)) linked[e.peer] = e.direct
                LinkLog.i { "iroh path ${e.peer.take(8)} ${if (e.direct) "direct" else "relay"} ${e.rttMs} ms ${e.addr}" }
            }
            is Iroh.Event.Relay -> {
                val first = !up
                relay = e.connected
                LinkLog.i { "iroh relay ${e.connected}" }
                if (e.connected) onUp(first, null)
            }
            is Iroh.Event.Neighbor -> if (e.up) onNeighbor(e.peer)
            is Iroh.Event.Ready, is Iroh.Event.Addr -> onAddr()
            is Iroh.Event.SendFailed -> LinkLog.i { "iroh to ${e.peer.take(8)}: ${e.reason}" }
            is Iroh.Event.Error -> LinkLog.i { "iroh: ${e.what}" }
            is Iroh.Event.Topic -> {}
        }
    }

    /** the path to [peer] is direct (not through a relay), null without a link */
    fun direct(peer: Link.Peer): Boolean? = peer.addrs[NAME]?.let { linked[it] }

    companion object {
        const val NAME = "iroh"
        /** a QUICK message larger than this goes on the stream: a datagram must fit one packet (~1.1 kB after QUIC's own) */
        const val DATAGRAM_MAX = 1_000
        const val DIAL_MIN_MS = 15_000L
        /** a link that brought nothing for this long does not count ([reaches]), and is dialed again ([recheck]) */
        const val QUIET_MS = 25_000L
        const val DIAL_MAX_MS = 300_000L
        /** an address text said in a status, at most */
        const val ADDR_MAX = 600

        /** a datagram only for a QUICK message that fits one */
        fun reliable(kind: LinkTransport.Kind, size: Int) = kind == LinkTransport.Kind.RELIABLE || size > DATAGRAM_MAX

        /**
         * The endpoint a status says (`ik`: 64 lowercase hex) and its address text (`ia`: starts with that id, one line,
         * bounded), or null. Anything else is ignored (a version that does not know them sends neither).
         */
        fun parse(m: Map<*, *>): Pair<String, String?>? {
            val ik = (m["ik"] as? String)?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return null
            val ia = (m["ia"] as? String)?.takeIf { it.length <= ADDR_MAX && it.startsWith(ik) && it.none { c -> c == '\n' || c == '\r' } }
            return ik to ia
        }

        /**
         * A message that came over the link of endpoint [key] is straight from its device (fresh, like one of this
         * network) only when that endpoint is the device's: its status says so ([ik]), or one did before ([known]).
         * Anyone can open a link and hand over an old sealed message read on a relay: that one is judged as a relay's.
         */
        fun bound(key: String?, ik: Any?, known: String?) = key != null && (ik == key || known == key)

        /** What a start dials at once: every device of the group whose endpoint is known, with the address it said last. */
        fun plan(stored: Map<String, String>): List<String> = stored.values.filter { it.isNotEmpty() }.distinct()

        /**
         * Whether the group's room is wanted: always without Nostr (nothing else finds a device away from home, nor
         * this one for a device that has just joined); with Nostr, only when its relays fail too, after [ROOM_WAIT_MS]
         * up, while a device of the group is missing (none linked, or one known by its endpoint not linked).
         */
        fun roomWanted(nostr: Boolean, nostrUp: Boolean, upForMs: Long, links: Int, missing: Int) =
            !nostr || !nostrUp && upForMs >= ROOM_WAIT_MS && (links == 0 || missing > 0)
        const val ROOM_WAIT_MS = 30_000L
        /** a room no longer wanted is left after this long (Nostr's relays may flap) */
        const val ROOM_KEEP_MS = 300_000L

        /** the room's secret: from the group key (itself from the code's scrypt seed), never from the code alone */
        fun roomSecret(groupKey: ByteArray): ByteArray = LinkCrypto.labelled("iroh-room", groupKey)

        /** this device's endpoint secret (32 bytes, kept: the endpoint id is its public key) */
        fun secret(stored: String, save: (String) -> Unit): ByteArray =
            stored.takeIf { it.length == 64 }?.let { runCatching { LinkCrypto.unhex(it) }.getOrNull() }
                ?: LinkCrypto.randomBytes(32).also { save(LinkCrypto.hex(it)) }

        /** the kept endpoints as stored ("device address" a line) */
        fun readKnown(text: String): Map<String, String> = text.lines().mapNotNull { l ->
            val d = l.substringBefore(' '); val a = l.substringAfter(' ', "")
            if (d.isNotEmpty() && parse(mapOf("ik" to a.substringBefore(' '), "ia" to a)) != null) d to a else null
        }.toMap()

        fun writeKnown(m: Map<String, String>) = m.entries.joinToString("\n") { "${it.key} ${it.value}" }
    }
}

/** What [IrohTransport] needs of an endpoint: [Iroh] ([native]); a fake in the tests. */
internal interface IrohNode {
    val id: String
    val addr: String?
    fun send(peer: String, data: ByteArray, reliable: Boolean, token: Long): Boolean
    fun connect(addr: String): Boolean
    /** [addr] is of a device of the group (not dialed): it is not held to what strangers may use */
    fun know(addr: String): Boolean = false
    fun disconnect(peer: String): Boolean
    fun joinRoom(secret: ByteArray): ByteArray?
    fun leave(topic: ByteArray): Boolean
    fun networkChange(): Boolean
    fun close()

    companion object {
        fun native(i: Iroh) = object : IrohNode {
            override val id get() = i.id
            override val addr get() = i.addr
            override fun send(peer: String, data: ByteArray, reliable: Boolean, token: Long) = i.send(peer, data, reliable, token)
            override fun connect(addr: String) = i.connect(addr)
            override fun know(addr: String) = i.addAddr(addr)
            override fun disconnect(peer: String) = i.disconnect(peer)
            override fun joinRoom(secret: ByteArray) = i.joinRoom(secret)
            override fun leave(topic: ByteArray) = i.leave(topic)
            override fun networkChange() = i.networkChange()
            override fun close() = i.close()
        }
    }
}
