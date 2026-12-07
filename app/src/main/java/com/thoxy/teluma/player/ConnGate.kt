package com.thoxy.teluma.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * One connection at a time to a server across a channel change. When the player moves to another stream, the old
 * one's connection is closed on its loader thread, a moment later: a panel that allows a single connection sees the
 * new request while the old one is still open and refuses it ("max connections", 458 / 509 / 403). The connections of
 * each stream carry its generation ([next], once per stream); one that opens waits, at most [waitMs], for the
 * connections of older generations to the same host to close. Connections of one stream (an HLS playlist beside a
 * segment) never wait for each other.
 *
 * The same holds across what this device runs: the first connection of a stream also waits for the connections being
 * closed to that server by another player (a change of engine, a multiview screen let go) or by a relay of the linked
 * devices ([retire], [leaving] / [left], [linger]); [settle] is that wait for what opens outside a player (a relay).
 */
class ConnGate(private val waitMs: Long = 1_500) {
    @Volatile var generation = 0; private set
    /** generations below this one are over: their connections still open are being closed */
    private var floor = 0
    /** host -> generation -> connections open */
    private val open = HashMap<String, HashMap<Int, Int>>()

    /** generations whose connections open at once (the account takes one more stream) */
    private val free = HashSet<Int>()
    /** generations that opened a connection already */
    private val begun = HashSet<Int>()

    /**
     * A new stream starts: what opens from now on waits for the connections opened before, unless [wait] is false (an
     * account that allows more connections than are in use: no need to wait for the old one to close).
     */
    fun next(wait: Boolean = true): Int = synchronized(lock) {
        free.removeAll { it < generation }
        begun.removeAll { it < generation }
        ++generation
        over(generation)
        if (!wait) free += generation
        generation
    }

    /** The stream stopped, or its player is let go: its connections are being closed. */
    fun retire() = synchronized(lock) { over(generation + 1) }

    /** the connections of the generations below [f] count as closing */
    private fun over(f: Int) {
        if (f <= floor) return
        for ((host, m) in open) for ((gen, n) in m) if (gen >= floor && gen < f) more(host, n)
        floor = f
    }

    private fun older(host: String, gen: Int) = open[host]?.keys?.any { it < gen } == true

    /** Before a connection of generation [gen] to [host] opens; returns the time waited (ms). */
    fun opening(host: String, gen: Int, clock: () -> Long = System::currentTimeMillis): Long {
        synchronized(lock) {
            val t0 = clock()
            var left = waitMs
            // the stream's first connection: what another player or a relay is closing to this server counts too
            val first = begun.add(gen)
            while (gen !in free && gen >= floor && (older(host, gen) || first && busy(host, clock())) && left > 0) {
                lock.wait(left)
                left = waitMs - (clock() - t0)
            }
            val m = open.getOrPut(host) { HashMap() }
            m[gen] = (m[gen] ?: 0) + 1
            // opened for a stream already left: closing from its first byte
            if (gen < floor) more(host, 1)
            return clock() - t0
        }
    }

    fun closed(host: String, gen: Int) = synchronized(lock) {
        val m = open[host] ?: return
        val n = (m[gen] ?: return) - 1
        if (n <= 0) m.remove(gen) else m[gen] = n
        if (m.isEmpty()) open.remove(host)
        if (gen < floor) less(host)
        lock.notifyAll()
    }

    /** Connections still open to [host] (tests). */
    fun openTo(host: String): Int = synchronized(lock) { open[host]?.values?.sum() ?: 0 }

    companion object {
        /** one lock for every gate: a connection closed by one wakes what waits in another */
        private val lock = Object()
        /** host -> connections being closed, whoever opened them */
        private val closing = HashMap<String, Int>()
        /** host -> until when a connection nobody can watch close (mpv's) is given to do so */
        private val lingering = HashMap<String, Long>()

        /** a connection that never closes holds nothing back for longer than this after it was left */
        private const val CLOSING_MS = 5_000L

        private val closingUntil = HashMap<String, Long>()

        private fun less(host: String) { val n = (closing[host] ?: 0) - 1; if (n == 0) { closing.remove(host); closingUntil.remove(host) } else closing[host] = n }

        private fun busy(host: String, now: Long): Boolean {
            if ((closing[host] ?: 0) > 0 && now < (closingUntil[host] ?: 0L)) return true
            val until = lingering[host] ?: return false
            if (now < until) return true
            lingering.remove(host); return false
        }

        /** A connection to [host] opened outside a player (a relay's) is being closed; [left] once it is. */
        fun leaving(host: String) = synchronized(lock) { more(host, 1) }

        private fun more(host: String, n: Int) {
            closing[host] = (closing[host] ?: 0) + n
            closingUntil[host] = System.currentTimeMillis() + CLOSING_MS
        }

        fun left(host: String) = synchronized(lock) { less(host); lock.notifyAll() }

        /** A connection to [host] is being closed by something that does not say when it is done: [ms] are given to it. */
        fun linger(host: String, ms: Long = 400, clock: () -> Long = System::currentTimeMillis) = synchronized(lock) {
            lingering[host] = maxOf(lingering[host] ?: 0L, clock() + ms)
        }

        /** Waits, at most [waitMs], for the connections being closed to [host]; returns the time waited (ms). */
        fun settle(host: String, waitMs: Long = 1_500, clock: () -> Long = System::currentTimeMillis): Long = synchronized(lock) {
            val t0 = clock()
            var left = waitMs
            while (busy(host, clock()) && left > 0) {
                lock.wait(minOf(left, 100))
                left = waitMs - (clock() - t0)
            }
            clock() - t0
        }
    }
}

/** [upstream] behind a [ConnGate]: the generation is the one of the stream the data source was made for. */
@OptIn(UnstableApi::class)
class GatedDataSource(private val upstream: DataSource, private val gate: ConnGate, private val gen: Int) : DataSource {
    class Factory(private val upstream: DataSource.Factory, private val gate: ConnGate) : DataSource.Factory {
        override fun createDataSource(): DataSource = GatedDataSource(upstream.createDataSource(), gate, gate.generation)
    }

    private var host: String? = null

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme?.lowercase()
        val h = dataSpec.uri.host?.takeIf { scheme == "http" || scheme == "https" }
        if (h != null) { val w = gate.opening(h, gen); host = h; if (w > 0) ZapTrace.mark("gate waited $w ms gen=$gen ${dataSpec.uri.lastPathSegment}") }
        val t = android.os.SystemClock.elapsedRealtime()
        return try { upstream.open(dataSpec).also { ZapTrace.mark("http open ${android.os.SystemClock.elapsedRealtime() - t} ms gen=$gen ${dataSpec.uri.lastPathSegment}") } } catch (e: Exception) { release(); throw e }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)
    override fun getUri() = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        try { upstream.close() } finally { if (host != null) ZapTrace.mark("http close gen=$gen"); release() }
    }

    private fun release() { host?.let { gate.closed(it, gen) }; host = null }
}
