package com.thoxy.teluma.feature.link

/** The local network as a way of the group: a POST to each device's server, acknowledged (see [LinkLan.post]). */
internal object LanTransport : LinkTransport {
    override val name = "lan"
    override val room = false
    override val up get() = LinkLan.port > 0
    override fun start() {}
    override fun close() {}
    override fun reaches(peer: Link.Peer) = peer.onLan
    /** nothing to everyone at once: each device of this network gets its own copy ([direct]), acknowledged */
    override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = done(false)
    override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) {
        val a = peer.lan ?: return done(false)
        LinkLan.post(a, sealed, done)
    }
}

/**
 * Nostr relays as a way of the group: a room, every device listens to the same tag. [up] is a majority of healthy
 * relays ([Nostr.up]); a message for one device goes to the room like the others (the seal says to whom).
 */
internal class NostrTransport(val nostr: Nostr) : LinkTransport {
    override val name = "nostr"
    override val room = true
    override val up get() = nostr.up
    override fun start() = nostr.start()
    override fun close() = nostr.close()
    override fun reaches(peer: Link.Peer) = nostr.up
    override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = nostr.send(sealed, done)
    override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = nostr.send(sealed, done)
}
