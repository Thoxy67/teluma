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
 * A direct link to a device away from home ([Direct]), once there is one: this device's orders to it (a remote's keys) go
 * there first, faster than through the server, which then sees nothing of them. The answers come by the server.
 */
internal object DirectTransport : LinkTransport {
    override val name = "direct"
    override val room = false
    override val both = false
    override val up = true
    override fun start() {}
    override fun close() {}
    override fun reaches(peer: Link.Peer) = !peer.onLan && Direct.baseOf(peer.id) != null
    override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = done(false)
    override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) {
        LinkLan.post(Direct.baseOf(peer.id) ?: return done(false), sealed, done)
    }
}

/** The group's MQTT server as a way: a room, for the devices that use the same one ([listens]). */
internal class MqttTransport(val mqtt: Mqtt, private val device: String, private val listens: (String) -> Boolean) : LinkTransport {
    override val name = NAME
    override val room = true
    override val up get() = mqtt.up
    override val tookAt get() = mqtt.tookAt
    override fun covers(id: String) = listens(id)
    override fun start() = mqtt.start()
    override fun close() = mqtt.close()
    override fun reaches(peer: Link.Peer) = mqtt.up
    override fun status(sealed: ByteArray) = mqtt.keep(device, sealed)
    override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = mqtt.send(sealed, kind == LinkTransport.Kind.QUICK, done)
    override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = mqtt.send(sealed, kind == LinkTransport.Kind.QUICK, done)

    companion object { const val NAME = "mqtt" }
}

/**
 * Which server each device of the group listens to. The account's limit holds between two devices only if each hears
 * the other: a device on another server, or of a version from before the servers, is not covered by this one's, and the
 * group then counts as not reachable (nothing opens without the user's word) unless it is on this network.
 */
internal class Servers(text: String, private val save: (String) -> Unit) {
    /** the server each device said it uses ([Mqtt.nameOf]) */
    private val said = java.util.concurrent.ConcurrentHashMap<String, String>().apply {
        text.split(',').forEach { e -> if (':' in e) put(e.substringBefore(':'), e.substringAfter(':')) }
    }
    private fun write() = save(said.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" })

    /** a status of [id]: the server it uses (null: none, or a version from before) */
    fun learn(id: String, server: String?) {
        val v = server.orEmpty().filter { it.isLetterOrDigit() }.take(12)
        if (if (v.isEmpty()) said.remove(id) != null else said.put(id, v) != v) write()
    }
    fun forget(id: String) { if (said.remove(id) != null) write() }
    fun clear() { if (said.isNotEmpty()) { said.clear(); write() } }
    fun of(id: String): String? = said[id]
    /** [id] listens to the server named [mine] (null: this device uses none) */
    fun same(id: String, mine: String?) = mine != null && said[id] == mine
}
