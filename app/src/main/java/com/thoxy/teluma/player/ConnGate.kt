package com.thoxy.teluma.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.thoxy.teluma.util.netLog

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
class ConnGate(@Volatile var waitMs: Long = 1_500) {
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
        abortLater(f)
    }

    /** what each connection open through this gate is, and its generation (to cut one that does not close) */
    private val sources = HashMap<Abortable, Int>()
    /** those of a stream without end (live TV): nothing of it is worth waiting for once it was left */
    private val endless = HashSet<Abortable>()

    /** a connection that can be cut from another thread ([GatedDataSource]) */
    interface Abortable { fun abort() }

    fun track(s: Abortable, gen: Int, live: Boolean = false) { synchronized(lock) { sources[s] = gen; if (live) endless += s else endless -= s } }
    fun untrack(s: Abortable) { synchronized(lock) { sources.remove(s); endless.remove(s) } }

    /** the stream of generation [gen] was left: what still reads it stops by itself, without waiting to be cut */
    fun left(gen: Int): Boolean = synchronized(lock) { abortStalled && gen < floor && gen !in free }

    /**
     * The connections of generations below [f] are left: those still open after [ABORT_GRACE_MS] (a stalled provider
     * keeps a blocked read for up to the read timeout, 20 s) are cut, so that the account's place is free when the
     * next stream opens. Those of live TV after [LIVE_GRACE_MS] already: a reader that has bytes stops by itself
     * ([left]), so one still there is blocked, waiting for the provider's next bytes, and the next channel with it.
     * Generations that may overlap ([free]) are left alone.
     */
    private fun abortLater(f: Int) {
        if (!abortStalled) return
        val left = sources.filter { it.value < f && it.value !in free }.keys.toList()
        if (left.isEmpty()) return
        Thread({
            fun cut(which: () -> List<Abortable>) {
                for (s in synchronized(lock) { which() }) { ZapTrace.mark("gate cut a connection still open"); try { s.abort() } catch (_: Throwable) {} }
            }
            try {
                Thread.sleep(LIVE_GRACE_MS)
                cut { left.filter { it in endless } }
                Thread.sleep(ABORT_GRACE_MS - LIVE_GRACE_MS)
            } catch (_: InterruptedException) { return@Thread }
            cut { left.filter { it in sources } }
        }, "gate-abort").apply { isDaemon = true }.start()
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

    fun closed(host: String, gen: Int): Unit = synchronized(lock) {
        val m = open[host] ?: return
        val n = (m[gen] ?: return) - 1
        if (n <= 0) m.remove(gen) else m[gen] = n
        if (m.isEmpty()) open.remove(host)
        if (gen < floor) less(host)
        lock.notifyAll()
    }

    /** connections of a stream before the current one are still open, to any server */
    fun olderOpen(): Boolean = synchronized(lock) { open.values.any { m -> m.keys.any { it < generation } } }

    /** Connections still open to [host] (tests). */
    fun openTo(host: String): Int = synchronized(lock) { open[host]?.values?.sum() ?: 0 }

    companion object {
        /** cut the connections of a stream left that do not close by themselves ([abortLater]); a hidden setting can turn it off */
        @Volatile var abortStalled = true
        const val ABORT_GRACE_MS = 300L
        const val LIVE_GRACE_MS = 20L
        /** how long a new stream waits for the old one's connections when the account allows one or two ([waitMs]) */
        const val SCARCE_WAIT_MS = 5_000L
        /** one lock for every gate: a connection closed by one wakes what waits in another */
        private val lock = Object()
        /** host -> connections being closed, whoever opened them */
        private val closing = HashMap<String, Int>()
        /** host -> until when a connection nobody can watch close (mpv's) is given to do so */
        private val lingering = HashMap<String, Long>()

        /** a connection that never closes holds nothing back for longer than this after it was left */
        private const val CLOSING_MS = 5_000L

        private val closingUntil = HashMap<String, Long>()

        // never below zero: a connection said closed twice (two threads of an engine) must not hide the next one
        private fun less(host: String) { val n = (closing[host] ?: 0) - 1; if (n <= 0) { closing.remove(host); closingUntil.remove(host) } else closing[host] = n }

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

        /**
         * Waits, at most [waitMs], until no connection is being closed to any server (a stream let go for another device:
         * the place is said free once its connection really is); returns the time waited (ms).
         */
        fun quiet(waitMs: Long = CLOSING_MS, clock: () -> Long = System::currentTimeMillis): Long = synchronized(lock) {
            val t0 = clock()
            var left = waitMs
            while ((closing.keys.any { busy(it, clock()) } || lingering.values.any { clock() < it }) && left > 0) {
                lock.wait(minOf(left, 100))
                left = waitMs - (clock() - t0)
            }
            clock() - t0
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

/** Tells a file whose bytes stop before the length its server announced; twice at the same place, that is all there is. */
class ShortEnd {
    private var last = -1L
    @Synchronized fun cut(at: Long, until: Long): Boolean {
        if (until - at < SLACK || last >= 0 && kotlin.math.abs(at - last) < SLACK) return false
        last = at
        return true
    }
    private companion object { /** a few bytes missing at the end change nothing to the film */ const val SLACK = 65_536L }
}

/** the end of a connection whose stream was left ([ConnGate]) */
class GateCut : java.io.InterruptedIOException("cut by the gate")

/** [upstream] behind a [ConnGate]: the generation is the one of the stream the data source was made for. */
@OptIn(UnstableApi::class)
class GatedDataSource(private val upstream: DataSource, private val gate: ConnGate, private val gen: Int,
                      private val endless: (DataSpec) -> Boolean = { false }, private val answered: ((String, Map<String, List<String>>) -> Unit)? = null,
                      private val whole: ((DataSpec) -> ShortEnd?)? = null) : DataSource, ConnGate.Abortable {
    /**
     * [endless]: the length the server gives for that request means nothing (a live stream); [answered]: address and
     * headers of each answer; [whole]: the request is for a file that must come to its last byte, and what watches it
     */
    class Factory(private val upstream: DataSource.Factory, private val gate: ConnGate, private val endless: (DataSpec) -> Boolean = { false },
                  private val answered: ((String, Map<String, List<String>>) -> Unit)? = null, private val whole: ((DataSpec) -> ShortEnd?)? = null) : DataSource.Factory {
        override fun createDataSource(): DataSource = GatedDataSource(upstream.createDataSource(), gate, gate.generation, endless, answered, whole)
    }

    /** cut by the gate ([abort]): its stream was left, it opens nothing any more */
    @Volatile private var cut = false
    /** the connection of a stream without end ([endless]) */
    @Volatile private var live = false

    private var host: String? = null
    /** this connection in the debug build's request log ([netLog]) */
    private var logged: Any? = null
    /** a film's file: where the next byte is, and where the server said the last one is (-1: it did not) */
    private var at = 0L
    private var until = -1L
    private var short: ShortEnd? = null

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        if (cut) throw GateCut()
        val scheme = dataSpec.uri.scheme?.lowercase()
        val h = dataSpec.uri.host?.takeIf { scheme == "http" || scheme == "https" }
        if (h != null) { val w = gate.opening(h, gen); host = h; if (w > 0) ZapTrace.mark("gate waited $w ms gen=$gen ${dataSpec.uri.lastPathSegment}") }
        val t = android.os.SystemClock.elapsedRealtime()
        if (h != null) { live = endless(dataSpec); gate.track(this, gen, live); logged = netLog.begin(dataSpec.uri.toString(), "exo g$gen") }
        return try {
            val length = upstream.open(dataSpec)
            // cut while it was opening: the gate counts it closed already, so it must not stay open
            if (cut) { try { upstream.close() } catch (_: Exception) {}; throw GateCut() }
            ZapTrace.mark("http open ${android.os.SystemClock.elapsedRealtime() - t} ms gen=$gen ${dataSpec.uri.lastPathSegment}")
            netLog.answered(logged, 200, (upstream.uri ?: dataSpec.uri).toString(), -1)
            if (h != null) answered?.invoke((upstream.uri ?: dataSpec.uri).toString(), upstream.responseHeaders)
            short = if (h != null && length > 0) whole?.invoke(dataSpec) else null
            at = dataSpec.position; until = at + length
            if (h != null && live) androidx.media3.common.C.LENGTH_UNSET.toLong() else length
        } catch (e: Exception) {
            (e as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.let { netLog.answered(logged, it.responseCode, dataSpec.uri.toString(), -1) }
            netLog.end(logged, e); logged = null
            release(); throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        // the channel was left: this thread closes the connection itself, before the next bytes
        if (live && gate.left(gen)) throw GateCut()
        val n = upstream.read(buffer, offset, length)
        if (n > 0) { at += n; netLog.read(logged, n) }
        // fewer bytes than the server announced: a connection cut, not the end of the film. The loader asks for the rest
        else if (n < 0 && short?.cut(at, until) == true) throw java.io.IOException("the server closed at $at of $until")
        return n
    }
    override fun getUri() = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        try { upstream.close() } finally { if (host != null) ZapTrace.mark("http close gen=$gen"); release() }
    }

    /** cut from another thread (the stream was left and this connection did not close): the read in progress fails */
    override fun abort() {
        cut = true
        try { upstream.close() } catch (_: Throwable) {}
        netLog.end(logged, GateCut())
        release()
    }

    @Synchronized private fun release() { gate.untrack(this); host?.let { gate.closed(it, gen) }; host = null; netLog.end(logged); logged = null }
}
