package com.thoxy.teluma.feature.link

/**
 * One way the group's messages travel: the local network ([LanTransport]), a direct QUIC link to each device
 * ([IrohTransport]), Nostr relays ([NostrTransport]). [Link] knows nothing of sockets: it seals a message
 * once and hands the same bytes to each way, and every way hands what it receives back through [Inbound]. The slot
 * rules, the watch party and the remote keep working whatever ways there are.
 *
 * Identity: a device is its group device id ([Link.Peer.id]), opaque to the ways. What each way needs to reach it (an
 * "ip:port" on this network, a Nostr key, an endpoint id) is [Link.Peer.addrs], keyed by [name], and is only ever
 * learnt from a message the group key opened (a device's status carries its addresses, see [Link.receive]; fields a
 * version does not know are ignored, so a new way is one more optional field).
 *
 * Two shapes:
 * - a room ([room] true): one send reaches every device listening (relays); [broadcast] is used;
 * - links to devices one by one ([room] false): [direct] to each device it [reaches], each delivery acknowledged.
 *   Such a way need not broadcast at all ([broadcast] may do nothing).
 */
interface LinkTransport {
    /** what it is called in the log, and the key of its address in [Link.Peer.addrs] */
    val name: String
    /** one send reaches the whole group */
    val room: Boolean
    /**
     * The way works now: for relays a majority of them echo what is sent; for the local network, its server listens.
     * Being up says nothing of a given device: see [reaches].
     */
    val up: Boolean

    fun start()
    fun close()

    /** this way carries a message to [peer] now (a device of this network, a link open to it...): its health for that device */
    fun reaches(peer: Link.Peer): Boolean

    /** this way knows how to try [peer] even when it does not [reaches] it now ([direct] would dial it) */
    fun knows(peer: Link.Peer): Boolean = false

    /** [peer] is not reached: the way tries to reach it again, at its own pace (a dial, backing off) */
    fun nudge(peer: Link.Peer) {}

    /** To every device of the group the way reaches; [done] (any thread) true once the way took it (relays: a majority said OK). */
    fun broadcast(sealed: ByteArray, kind: Kind = Kind.RELIABLE, done: (Boolean) -> Unit = {})

    /** To [peer] alone; [done] (any thread) true once it was delivered to that device (or to the room it listens to). */
    fun direct(peer: Link.Peer, sealed: ByteArray, kind: Kind = Kind.RELIABLE, done: (Boolean) -> Unit)

    /**
     * What a message needs: [RELIABLE] (a status, an order: must arrive, may take a moment) or [QUICK] (a remote's key
     * press: soon or never, a way may send it as a datagram and drop it rather than deliver it late).
     */
    enum class Kind { RELIABLE, QUICK }

    /**
     * Where a message comes from: the way; for the local network the sender's address (what proves it is fresh, and
     * near); the key the way authenticated the sender by, if any (a Nostr event's signer, a link's endpoint id).
     * [direct]: straight from the device, not a copy a store may hand again later.
     */
    class From(val way: String, val lan: String? = null, val key: String? = null, val direct: Boolean = lan != null,
               /** a copy a store handed again when this device subscribed (perhaps long stale): never counted on its own */
               val stored: Boolean = false)

    /** What the ways hand to the link: a message of the group, opened, and where it came from. Any thread. */
    fun interface Inbound { fun receive(text: String, from: From) }
}

/**
 * The ways to try for a message to [peer] alone, in order: those that reach it now (in the order of [ways]: this
 * network, a link, then the rooms); when no room is up, a way that knows how to try it (iroh dials it).
 */
internal fun pick(ways: List<LinkTransport>, peer: Link.Peer): List<LinkTransport> {
    val near = ways.filter { !it.room && it.reaches(peer) }
    val rooms = ways.filter { it.room }
    val dial = if (rooms.none { it.up }) ways.filter { !it.room && !it.reaches(peer) && it.knows(peer) } else emptyList()
    return near + dial + rooms
}
