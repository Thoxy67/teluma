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
 */
class ConnGate(private val waitMs: Long = 1_500) {
    private val lock = Object()
    @Volatile var generation = 0; private set
    /** host -> generation -> connections open */
    private val open = HashMap<String, HashMap<Int, Int>>()

    /** generations whose connections open at once (the account takes one more stream) */
    private val free = HashSet<Int>()

    /**
     * A new stream starts: what opens from now on waits for the connections opened before, unless [wait] is false (an
     * account that allows more connections than are in use: no need to wait for the old one to close).
     */
    fun next(wait: Boolean = true): Int = synchronized(lock) {
        free.removeAll { it < generation }
        ++generation
        if (!wait) free += generation
        generation
    }

    private fun older(host: String, gen: Int) = open[host]?.keys?.any { it < gen } == true

    /** Before a connection of generation [gen] to [host] opens; returns the time waited (ms). */
    fun opening(host: String, gen: Int, clock: () -> Long = System::currentTimeMillis): Long {
        synchronized(lock) {
            val t0 = clock()
            var left = waitMs
            while (gen !in free && older(host, gen) && left > 0) {
                lock.wait(left)
                left = waitMs - (clock() - t0)
            }
            val m = open.getOrPut(host) { HashMap() }
            m[gen] = (m[gen] ?: 0) + 1
            return clock() - t0
        }
    }

    fun closed(host: String, gen: Int) = synchronized(lock) {
        val m = open[host] ?: return
        val n = (m[gen] ?: return) - 1
        if (n <= 0) m.remove(gen) else m[gen] = n
        if (m.isEmpty()) open.remove(host)
        lock.notifyAll()
    }

    /** Connections still open to [host] (tests). */
    fun openTo(host: String): Int = synchronized(lock) { open[host]?.values?.sum() ?: 0 }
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
