package com.thoxy.teluma.feature.link.iroh

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executor

/**
 * iroh (n0's QUIC peer-to-peer stack) through Teluma's own native library, libteluma_iroh.so (native/iroh, plain JNI):
 * an endpoint named by an Ed25519 key, direct links to other endpoints (a reliable stream of messages and best-effort
 * datagrams, through a relay until a direct path is found), gossip topics, and rooms found from a secret on the
 * Mainline DHT. A thin mirror of the native calls, with no link logic of Teluma's: see docs/iroh.md.
 *
 * The library is only in the APK when the build includes it (Gradle property `teluma.iroh`): check [available].
 *
 * Threads: every call returns at once (the native side queues), except [closeBlocking]. Events arrive on the
 * library's thread and are handed to the [Executor] given to [start] (the main thread's, a single thread...); none
 * comes after [close]. Peers and topics are lowercase hex strings (64 characters).
 */
class Iroh private constructor(private val executor: Executor, private val listener: (Event) -> Unit) {

    /** What the endpoint tells. */
    sealed class Event {
        /** bound: [addr] is its address as text (`<id> relay:<url> <ip:port>...`), what [connect] takes */
        data class Ready(val id: String, val addr: String) : Event()
        class Message(val peer: String, val data: ByteArray, val reliable: Boolean) : Event()
        data class PeerUp(val peer: String, val outgoing: Boolean) : Event()
        data class PeerDown(val peer: String, val reason: String) : Event()
        /** the path of the link to [peer]: [direct] (an IP path) or through a relay, with its round trip */
        data class Path(val peer: String, val direct: Boolean, val rttMs: Long, val addr: String) : Event()
        /** the home relay: connected or not (none at all when relays are off) */
        data class Relay(val connected: Boolean, val url: String) : Event()
        data class SendFailed(val peer: String, val reason: String) : Event()
        /** a gossip message ([from] is the neighbour that passed it on, not its author: authenticate the content) */
        class Topic(val topic: String, val from: String, val data: ByteArray) : Event()
        data class Neighbor(val topic: String, val peer: String, val up: Boolean) : Event()
        /** the endpoint's address changed (new home relay, new IP addresses) */
        data class Addr(val addr: String) : Event()
        data class Error(val what: String) : Event()
        /** what became of the message sent with [token] ([send]): written on a live link, or not (the link could not be dialed...) */
        data class Sent(val peer: String, val token: Long, val ok: Boolean) : Event()
    }

    /**
     * How the endpoint finds and reaches others. Relays: n0's public ones, or [relayUrls] when given, or none
     * ([relays] false: direct paths only). Address lookups: n0's DNS / pkarr server, the Mainline DHT (only the
     * home relay is published there unless [dhtIp]), mDNS on the local network.
     */
    data class Options(
        val relays: Boolean = true,
        val relayUrls: List<String> = emptyList(),
        val n0Dns: Boolean = true,
        val dht: Boolean = true,
        val dhtIp: Boolean = false,
        val mdns: Boolean = true,
    ) {
        internal val flags get() = (if (relays) 1 else 0) or (if (n0Dns) 2 else 0) or (if (dht) 4 else 0) or
            (if (mdns) 8 else 0) or (if (dhtIp) 16 else 0)
    }

    @Volatile private var handle = 0L
    @Volatile private var closed = false
    lateinit var id: String; private set

    /** this endpoint's address now, null until it is bound */
    val addr: String? get() = withHandle { IrohJni.addr(it) }

    /**
     * Sends to [peer], dialing it if needed; in order per peer. Not [reliable]: one datagram (may be lost, and must fit
     * a packet, ~1.1 kB). [token] not 0: [Event.Sent] tells what became of it.
     */
    fun send(peer: String, data: ByteArray, reliable: Boolean = true, token: Long = 0) = live { IrohJni.send(it, peer, data, reliable, token) }
    /** Opens a link now: [addr] is an id, or an address from [Event.Ready] / [Event.Addr] (then no lookup is needed). */
    fun connect(addr: String) = live { IrohJni.connect(it, addr) }
    /** Remembers a peer's address learnt another way (the LAN, a QR code, a message), without dialing. */
    fun addAddr(addr: String) = live { IrohJni.addAddr(it, addr) }
    fun disconnect(peer: String) = live { IrohJni.disconnect(it, peer) }
    /** The link to [peer] as JSON (`paths` with `relay`, `selected`, `rtt`; packets `sent` and `lost`), null without one. */
    fun peerInfo(peer: String): String? = withHandle { IrohJni.peerInfo(it, peer) }
    val peers: List<String> get() = withHandle { IrohJni.peers(it).lines().filter(String::isNotEmpty) } ?: emptyList()
    /** Joins gossip [topic] (32 bytes), starting from [bootstrap] (ids; none: wait to be joined). */
    fun joinTopic(topic: ByteArray, bootstrap: List<String> = emptyList()) = live { IrohJni.joinTopic(it, topic, bootstrap.joinToString(" ")) }
    /** Joins the room of [secret] (see [roomSecret]); returns its topic, for [broadcast] and [Event.Topic]. */
    fun joinRoom(secret: ByteArray): ByteArray? = withHandle { IrohJni.joinRoom(it, secret) }
    fun broadcast(topic: ByteArray, data: ByteArray) = live { IrohJni.broadcast(it, topic, data) }
    fun leave(topic: ByteArray) = live { IrohJni.leave(it, topic) }
    /** The network changed (from a ConnectivityManager callback): the paths are probed again at once. */
    fun networkChange() = live { IrohJni.networkChange(it) }

    /** Closes the endpoint on a thread of its own (peers are told); no event comes after this call. */
    fun close() {
        val h = takeHandle() ?: return
        com.thoxy.teluma.feature.link.linkThread("iroh-close") { IrohJni.close(h) }.start()
    }

    /** The same, waiting until it is done (a few seconds at most): never on the main thread. */
    fun closeBlocking() {
        val h = takeHandle() ?: return
        IrohJni.close(h)
    }

    private fun takeHandle(): Long? = synchronized(this) {
        closed = true
        handle.also { handle = 0L }.takeIf { it != 0L }
    }

    // the native calls only queue, so holding the lock through them costs nothing; it keeps a call from using the handle
    // while close frees it
    private inline fun <T> withHandle(f: (Long) -> T): T? = synchronized(this) { handle.takeIf { it != 0L }?.let(f) }
    private inline fun live(f: (Long) -> Boolean): Boolean = withHandle(f) == true

    /** From the native events thread. */
    @Suppress("unused")
    private fun onNative(kind: Int, peer: String?, data: ByteArray?, a: Long, b: Long, text: String?) {
        if (closed) return
        val p = peer.orEmpty()
        val t = text.orEmpty()
        val e = when (kind) {
            0 -> Event.Ready(p, t)
            1 -> Event.Message(p, data ?: ByteArray(0), a != 0L)
            2 -> Event.PeerUp(p, a != 0L)
            3 -> Event.PeerDown(p, t)
            4 -> Event.Path(p, b != 0L, a, t)
            5 -> Event.Relay(a != 0L, t)
            6 -> Event.SendFailed(p, t)
            7 -> Event.Topic(t, p, data ?: ByteArray(0))
            8 -> Event.Neighbor(t, p, a != 0L)
            9 -> Event.Addr(t)
            10 -> Event.Error(t)
            11 -> Event.Sent(p, a, b != 0L)
            else -> return
        }
        executor.execute { if (!closed) listener(e) }
    }

    companion object {
        /** the native library is in this APK and loaded */
        val available: Boolean by lazy {
            try { System.loadLibrary("teluma_iroh"); true } catch (_: UnsatisfiedLinkError) { false }
        }
        @Volatile private var initialised = false

        /**
         * Once per process, before [start]: iroh reads the DNS servers through the application's ConnectivityManager.
         * [logFilter]: iroh's own logs in logcat (tag TelumaIroh), e.g. "warn" or "iroh=debug,info"; the first call's
         * filter stays.
         */
        @Synchronized fun init(context: Context, logFilter: String = "warn"): Boolean {
            if (!available) return false
            if (!initialised) { IrohJni.init(context.applicationContext, logFilter); initialised = true }
            return true
        }

        /** Starts an endpoint with this 32-byte secret (its id is the public key: keep the secret to keep the id). */
        fun start(context: Context, secret: ByteArray, options: Options, executor: Executor, listener: (Event) -> Unit): Iroh {
            require(secret.size == 32) { "a 32-byte secret" }
            check(init(context)) { "libteluma_iroh is not in this build" }
            val iroh = Iroh(executor, listener)
            iroh.id = IrohJni.idOf(secret)
            iroh.handle = IrohJni.start(secret, options.flags, options.relayUrls.joinToString(" "), iroh)
            return iroh
        }

        fun newSecret() = ByteArray(32).also { SecureRandom().nextBytes(it) }

        /**
         * A room secret from a code, for trials. The real wiring should pass a key derived from the group's scrypt seed
         * (as Link derives its others), so that the DHT records cannot be found from the code without that work.
         */
        fun roomSecret(code: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("teluma-iroh-room-v1:${code.uppercase().filter { it.isLetterOrDigit() }}".toByteArray())

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}

/** The native calls of libteluma_iroh.so (native/iroh/src/jni.rs). */
internal object IrohJni {
    @JvmStatic external fun init(context: Context, logFilter: String)
    @JvmStatic external fun idOf(secret: ByteArray): String
    @JvmStatic external fun start(secret: ByteArray, flags: Int, relays: String, listener: Iroh): Long
    @JvmStatic external fun addr(h: Long): String?
    @JvmStatic external fun send(h: Long, peer: String, data: ByteArray, reliable: Boolean, token: Long): Boolean
    @JvmStatic external fun connect(h: Long, addr: String): Boolean
    @JvmStatic external fun addAddr(h: Long, addr: String): Boolean
    @JvmStatic external fun disconnect(h: Long, peer: String): Boolean
    @JvmStatic external fun peerInfo(h: Long, peer: String): String?
    @JvmStatic external fun peers(h: Long): String
    @JvmStatic external fun joinTopic(h: Long, topic: ByteArray, bootstrap: String): Boolean
    @JvmStatic external fun joinRoom(h: Long, secret: ByteArray): ByteArray?
    @JvmStatic external fun broadcast(h: Long, topic: ByteArray, data: ByteArray): Boolean
    @JvmStatic external fun leave(h: Long, topic: ByteArray): Boolean
    @JvmStatic external fun networkChange(h: Long): Boolean
    @JvmStatic external fun close(h: Long)
}
