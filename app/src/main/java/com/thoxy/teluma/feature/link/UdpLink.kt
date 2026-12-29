package com.thoxy.teluma.feature.link

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.ArrayDeque
import java.util.TreeMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Two devices joined straight over the Internet by UDP, with nothing in between ([Direct] introduces them): a path
 * found through their routers, then byte streams over it, complete and in order.
 *
 * - every datagram is AES-256-GCM under a key of this link and of its direction, its number the nonce: what does not
 *   open is dropped, a number seen before too.
 * - the path: both sides send probes to every address the other may have, and to the ones its probes come from, which
 *   opens their routers' way in. The first address that answers the dialer's probe is the path; the other side answers
 *   where the dialer speaks from.
 * - the streams, in the manner of QUIC: a lost packet's frames leave again in a new packet, acknowledgements name
 *   ranges, a CUBIC window with pacing keeps to what the line takes (a packet lost while the line answers as fast as ever
 *   was lost by the radio, not for want of room: that alone slows nothing, up to one in ten), and each stream has a window of its own.
 *
 * No Android here: the tests run two of them through a line that loses, delays and swaps packets.
 */
internal class UdpLink(
    private val socket: DatagramSocket,
    sendKey: ByteArray, recvKey: ByteArray,
    /** this side asked for the link: it picks the path and opens the streams */
    private val dialer: Boolean,
    candidates: List<InetSocketAddress>,
    /** a stream the other side opened, on a thread of its own */
    private val onStream: (Stream) -> Unit = {},
    private val onClosed: () -> Unit = {},
    /** nothing heard for this long: the other side is gone */
    private val silentMs: Long = 20_000,
) {
    private val lock = Object()
    @Volatile var closed = false; private set
    /** the other side is reached */
    @Volatile var path: InetSocketAddress? = null; private set

    private val sealKey = SecretKeySpec(sendKey, "AES")
    private val openKey = SecretKeySpec(recvKey, "AES")
    private val sealer = Cipher.getInstance("AES/GCM/NoPadding")
    private val opener = Cipher.getInstance("AES/GCM/NoPadding")

    private val targets = LinkedHashSet(candidates.take(MAX_TARGETS))
    private val probes = HashMap<Int, InetSocketAddress>()
    private var probeAt = 0L
    private val born = now()
    private var heardAt = born
    private var saidAt = born

    private fun now() = System.nanoTime() / 1_000

    fun start() {
        socket.soTimeout = 1_000
        try { socket.receiveBufferSize = 2 shl 20; socket.sendBufferSize = 1 shl 20 } catch (_: Throwable) {}
        thread("udp-in") { receiving() }
        thread("udp-out") { sending() }
    }

    private fun thread(name: String, run: () -> Unit) = Thread({ try { run() } catch (_: Throwable) {} finally { if (name != "udp-stream") close() } }, name).apply { isDaemon = true }.start()

    /** waits until the other side is reached, or [ms] passed */
    fun await(ms: Long): Boolean = synchronized(lock) {
        val end = now() + ms * 1000
        while (path == null && !closed) { val left = (end - now()) / 1000; if (left <= 0) break; lock.wait(left) }
        path != null && !closed
    }

    /** a new stream to the other side */
    fun open(): Stream = synchronized(lock) {
        if (closed) throw IOException("closed")
        Stream(nextStream++).also { streams[it.id] = it }
    }

    val busy get() = synchronized(lock) { streams.isNotEmpty() }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            streams.values.forEach { it.broken = true }
            lock.notifyAll()
        }
        thread("udp-stream") {
            path?.let { to -> repeat(3) { runCatching { transmit(byteArrayOf(CLOSE), to) } } }
            socket.close()
            onClosed()
        }
    }

    // ---- packets

    private var nextNumber = 1L

    private fun transmit(plain: ByteArray, to: InetSocketAddress, len: Int = plain.size): Long {
        val out: ByteArray; val number: Long
        synchronized(sealer) {
            number = nextNumber++
            val head = ByteArray(HEAD); head[0] = MARK; long(head, 1, number)
            sealer.init(Cipher.ENCRYPT_MODE, sealKey, GCMParameterSpec(128, nonce(number)))
            sealer.updateAAD(head)
            out = ByteArray(HEAD + len + 16); System.arraycopy(head, 0, out, 0, HEAD)
            sealer.doFinal(plain, 0, len, out, HEAD)
        }
        try { socket.send(DatagramPacket(out, out.size, to)) } catch (e: IOException) { if (socket.isClosed) throw e }
        return number
    }

    private fun nonce(n: Long) = ByteArray(12).also { long(it, 4, n) }

    private fun receiving() {
        val buf = ByteArray(2048)
        while (!closed) {
            val p = DatagramPacket(buf, buf.size)
            try { socket.receive(p) } catch (_: java.net.SocketTimeoutException) { continue } catch (e: IOException) { if (closed || socket.isClosed) return; continue }
            if (p.length < HEAD + 17 || buf[0] != MARK) continue
            val number = long(buf, 1)
            val plain = try {
                opener.init(Cipher.DECRYPT_MODE, openKey, GCMParameterSpec(128, nonce(number)))
                opener.updateAAD(buf, 0, HEAD)
                opener.doFinal(buf, HEAD, p.length - HEAD)
            } catch (_: java.security.GeneralSecurityException) { continue }
            on(number, plain, p.socketAddress as InetSocketAddress)
        }
    }

    // ---- what was received, to acknowledge

    /** the numbers received, in ranges (first to last), the newest last */
    private val got = ArrayList<LongArray>()
    private var gotFloor = 0L
    private var ackOwed = 0
    /** a packet came out of turn: said at once, the other side may have to send one again */
    private var ackHurry = false
    private var ackSince = 0L
    private var newestAt = 0L

    /** false: seen before */
    private fun mark(n: Long): Boolean {
        if (n <= gotFloor) return false
        var i = got.size - 1
        while (i >= 0 && got[i][0] > n) i--
        if (i >= 0 && n <= got[i][1]) return false
        val joinsLeft = i >= 0 && got[i][1] == n - 1
        val joinsRight = i + 1 < got.size && got[i + 1][0] == n + 1
        when {
            joinsLeft && joinsRight -> { got[i][1] = got[i + 1][1]; got.removeAt(i + 1) }
            joinsLeft -> got[i][1] = n
            joinsRight -> got[i + 1][0] = n
            else -> got.add(i + 1, longArrayOf(n, n))
        }
        while (got.size > 64) gotFloor = got.removeAt(0)[1]
        return true
    }

    private fun on(number: Long, b: ByteArray, from: InetSocketAddress) {
        val opened = ArrayList<Stream>()
        var reply = 0; var bye = false
        synchronized(lock) {
            if (closed || !mark(number)) return
            val t = now()
            heardAt = t
            val newest = got.last()[1] == number
            if (newest) { newestAt = t; if (got.last()[0] == number && got.size > 1) ackHurry = true } else ackHurry = true
            var eliciting = false; var probing = false
            val r = In(b)
            while (r.at < b.size) when (r.u8()) {
                PROBE.toInt() -> { reply = r.i32(); probing = true; if (path == null && targets.size < MAX_TARGETS * 2) targets += from }
                ANSWER.toInt() -> { probing = true; val to = probes[r.i32()]; if (dialer && path == null && to != null) { path = from; ping = true; lock.notifyAll() } }
                ACK.toInt() -> onAck(r, t)
                DATA.toInt() -> {
                    eliciting = true
                    val id = r.i32(); val off = r.i64(); val fin = r.u8() == 1; val len = r.u16()
                    var s = streams[id]
                    if (s == null && !dialer && id > lastPeerStream) {
                        // (streams opened just before it whose first packet is still on its way)
                        for (k in lastPeerStream + 1..id) { if (streams.size >= MAX_STREAMS) break; s = Stream(k); streams[k] = s; opened += s }
                        lastPeerStream = id; s = streams[id]
                    }
                    if (s != null) s.received(off, b, r.at, len, fin)
                    r.at += len
                }
                WINDOW.toInt() -> { eliciting = true; val s = streams[r.i32()]; val m = r.i64(); if (s != null && m > s.peerMax) { s.peerMax = m; lock.notifyAll() } }
                RESET.toInt() -> { eliciting = true; streams.remove(r.i32())?.let { it.broken = true; lock.notifyAll() } }
                PING.toInt() -> eliciting = true
                CLOSE.toInt() -> bye = true
                else -> break
            }
            // the dialer speaks from there now (its router may give it another port at any time)
            if (!dialer && !probing && !bye && newest && path != from) { path = from; lock.notifyAll() }
            if (eliciting) { if (ackOwed++ == 0) ackSince = t; if (ackOwed >= 2 || ackHurry) lock.notifyAll() }
        }
        if (reply != 0) runCatching { transmit(ByteArray(5).also { it[0] = ANSWER; int(it, 1, reply) }, from) }
        for (s in opened) thread("udp-stream") { try { onStream(s) } finally { s.close() } }
        if (bye) close()
    }

    // ---- what was sent, until it is acknowledged

    internal abstract class Frame
    internal class Data(val s: Stream, val off: Long, val b: ByteArray, val fin: Boolean) : Frame()
    internal class Window(val s: Stream) : Frame()
    internal class Reset(val id: Int) : Frame()
    private class Sent(val at: Long, val size: Int, val frames: List<Frame>)

    private val sent = java.util.LinkedHashMap<Long, Sent>()
    private val again = ArrayDeque<Frame>()
    private var inFlight = 0
    private var ping = false

    private var window = 14.0 * FULL
    private var threshold = Double.MAX_VALUE
    private var wMax = 0.0
    private var epoch = 0L
    private var recovery = 0L
    /** packets lost and arrived since the window last went down */
    private var lost = 0; private var arrived = 0
    private var srtt = 0L; private var rttVar = 0L; private var minRtt = Long.MAX_VALUE
    private var timeouts = 0
    private var budget = 0.0; private var budgetAt = born

    private fun onAck(r: In, t: Long) {
        val largest = r.i64(); val delay = r.u16() * 1000L; val n = r.u8()
        var acked = 0
        sent[largest]?.let { p ->
            val rtt = (t - p.at).coerceAtLeast(1)
            minRtt = minOf(minRtt, rtt)
            val x = if (rtt - delay >= minRtt) rtt - delay else rtt
            if (srtt == 0L) { srtt = x; rttVar = x / 2 } else { rttVar = (3 * rttVar + kotlin.math.abs(srtt - x)) / 4; srtt = (7 * srtt + x) / 8 }
            // a queue builds up on the way: no use doubling any further
            if (window < threshold && window > 64 * FULL && x > minRtt + maxOf(8_000L, minRtt / 4)) threshold = window
        }
        val full = inFlight * 2 > window
        val held = sent.size
        repeat(n) {
            val a = r.i64(); val z = a + r.i32()
            if (z - a < sent.size) for (k in a..z) sent.remove(k)?.let { acked += it.size; done(it) }
            else { val it = sent.entries.iterator(); while (it.hasNext()) { val e = it.next(); if (e.key in a..z) { acked += e.value.size; done(e.value); it.remove() } } }
        }
        if (acked > 0) {
            inFlight -= acked; timeouts = 0; arrived += held - sent.size
            if (full) grow(acked, t)
        }
        // lost: a later one arrived, and it is past the time the slowest take (packets swap on the way)
        val late = srtt + maxOf(minRtt / 4, 2 * rttVar, 2_000L)
        val it = sent.entries.iterator()
        var lostNewest = 0L
        while (it.hasNext()) {
            val (k, p) = it.next()
            if (k >= largest) break
            if (t - p.at < late) break
            it.remove(); inFlight -= p.size; lostNewest = k; lost++; again.addAll(p.frames)
        }
        if (lostNewest > recovery) {
            recovery = nextNumber
            if (srtt > minRtt + maxOf(10_000L, minRtt / 4) || lost * 10 > lost + arrived) {
                epoch = t; wMax = window
                window = (window * 0.7).coerceAtLeast(4.0 * FULL); threshold = window
            }
            lost = 0; arrived = 0
        }
        lock.notifyAll()
    }

    private fun grow(acked: Int, t: Long) {
        if (window < threshold) window += acked
        else {
            if (epoch == 0L) { epoch = t; wMax = window }
            val s = (t - epoch + srtt) / 1e6; val m = wMax / FULL
            val k = Math.cbrt(m * 0.3 / 0.4)
            val goal = (0.4 * (s - k) * (s - k) * (s - k) + m) * FULL
            val share = acked / window
            window += if (goal > window) minOf((goal - window) * share, acked / 2.0) else 0.05 * FULL * share
        }
        window = window.coerceAtMost(8.0 * (1 shl 20))
    }

    private fun done(p: Sent) { for (f in p.frames) if (f is Data) f.s.taken(f) }

    // ---- sending

    private fun sending() {
        val out = Out(FULL)
        while (!closed) {
            var to: InetSocketAddress? = null
            var plan: List<Pair<ByteArray, InetSocketAddress>>? = null
            val frames = ArrayList<Frame>()
            var track = false
            synchronized(lock) {
                val t = now()
                val p = path
                if (p == null) {
                    if (t - born > FIND_US) return
                    if (t - probeAt >= PROBE_US) {
                        probeAt = t
                        if (probes.size > 4096) probes.clear()
                        plan = targets.map { a -> val k = LinkCrypto.random.nextInt() or 1; probes[k] = a; ByteArray(5).also { it[0] = PROBE; int(it, 1, k) } to a }
                    } else lock.wait(((probeAt + PROBE_US - t) / 1000).coerceAtLeast(1))
                    return@synchronized
                }
                // (something is read or sent: a dead path is noticed sooner, so that another is looked for)
                val inUse = streams.isNotEmpty()
                if (t - heardAt > (if (inUse) minOf(silentMs, SILENT_USED_MS) else silentMs) * 1000) return
                val keep = if (inUse) KEEP_US / 3 else KEEP_US
                out.at = 0
                val ackNow = ackOwed > 0 && (ackOwed >= 2 || ackHurry || t - ackSince >= ACK_US)
                // nothing came back for too long: what waits longest goes again, whatever the window says
                val oldest = sent.values.firstOrNull()
                val patience = ((if (srtt == 0L) 300_000L else srtt + maxOf(4 * rttVar, 10_000L) + ACK_US) shl timeouts.coerceAtMost(5)).coerceAtMost(3_000_000)
                val overdue = oldest != null && t - maxOf(oldest.at, lastPush) >= patience
                if (overdue) {
                    timeouts++; lastPush = t
                    val e = sent.entries.first(); sent.remove(e.key); inFlight -= e.value.size
                    e.value.frames.reversed().forEach { again.addFirst(it) }
                    if (e.value.frames.isEmpty()) ping = true
                    if (timeouts == 3) { threshold = maxOf(window / 2, 4.0 * FULL); window = 4.0 * FULL; recovery = nextNumber }
                }
                if (t - saidAt > keep) ping = true
                val rate = if (srtt == 0L) Double.MAX_VALUE else window / srtt * (if (window < threshold) 2.0 else 1.25)
                val cap = maxOf(16.0 * FULL, if (rate == Double.MAX_VALUE) 0.0 else rate * 4_000)
                budget = if (rate == Double.MAX_VALUE) cap else minOf(cap, budget + rate * (t - budgetAt)); budgetAt = t
                val room = overdue || inFlight + FULL <= window && budget >= FULL
                if (ackOwed > 0 && (ackNow || room && wants())) writeAck(out, t)
                if (room) fill(out, frames)
                if (ping) { out.u8(PING.toInt()); ping = false; track = true }
                if (frames.isNotEmpty()) track = true
                if (out.at > 0) { to = p; saidAt = t; if (track) { budget -= out.at } }
                else {
                    var wait = minOf(keep - (t - saidAt), 500_000L)
                    if (ackOwed > 0) wait = minOf(wait, ACK_US - (t - ackSince))
                    if (oldest != null) wait = minOf(wait, maxOf(oldest.at, lastPush) + patience - t)
                    if (inFlight + FULL <= window && wants()) wait = minOf(wait, ((FULL - budget) / rate).toLong())
                    lock.wait((wait / 1000).coerceIn(1, 500))
                }
            }
            plan?.forEach { (b, a) -> runCatching { transmit(b, a) } }
            to?.let { a ->
                // (recorded before it leaves would need its number first: the reader takes the same lock)
                synchronized(lock) {
                    val size = out.at + HEAD + 16
                    val k = transmit(out.b, a, out.at)
                    if (track) { sent[k] = Sent(now(), size, frames); inFlight += size }
                }
            }
        }
    }
    private var lastPush = 0L

    private fun wants() = again.isNotEmpty() || streams.values.any { it.wants() }

    private fun writeAck(o: Out, t: Long) {
        o.u8(ACK.toInt()); o.i64(got.last()[1]); o.u16(((t - newestAt) / 1000).coerceIn(0, 65535).toInt())
        val n = minOf(got.size, 12); o.u8(n)
        for (i in got.size - 1 downTo got.size - n) { o.i64(got[i][0]); o.i32((got[i][1] - got[i][0]).toInt()) }
        ackOwed = 0; ackHurry = false
    }

    private var turn = 0
    private fun fill(o: Out, frames: MutableList<Frame>) {
        while (again.isNotEmpty()) {
            val f = again.peekFirst()!!
            if (f is Data && (streams[f.s.id] !== f.s)) { again.pollFirst(); continue }
            if (f is Data && f.b.size + DATA_HEAD > o.left) { if (frames.isEmpty() && o.at > 0 && f.b.size + DATA_HEAD > FULL_PLAIN - o.at) { split(f); continue }; return }
            again.pollFirst()
            write(o, f); frames += f
        }
        val l = streams.values.toList()
        for (i in l.indices) {
            val s = l[(i + turn) % l.size]
            if (s.tellWindow && o.left >= 13) { val f = Window(s); write(o, f); frames += f }
            while (o.left > DATA_HEAD + 32 && s.wantsData()) { val f = s.next(o.left - DATA_HEAD); write(o, f); frames += f }
            if (o.left < DATA_HEAD + 32) break
        }
        turn++
    }

    /** a frame made for an empty packet, that now shares one with an acknowledgement */
    private fun split(f: Data) {
        again.pollFirst()
        val h = f.b.size / 2
        again.addFirst(Data(f.s, f.off + h, f.b.copyOfRange(h, f.b.size), f.fin))
        again.addFirst(Data(f.s, f.off, f.b.copyOf(h), false))
    }

    private fun write(o: Out, f: Frame) = when (f) {
        is Data -> { o.u8(DATA.toInt()); o.i32(f.s.id); o.i64(f.off); o.u8(if (f.fin) 1 else 0); o.u16(f.b.size); o.raw(f.b) }
        is Window -> { f.s.tellWindow = false; o.u8(WINDOW.toInt()); o.i32(f.s.id); o.i64(f.s.readTo + STREAM_WINDOW) }
        is Reset -> { o.u8(RESET.toInt()); o.i32(f.id) }
        else -> {}
    }

    // ---- streams

    private val streams = java.util.LinkedHashMap<Int, Stream>()
    private var nextStream = 1
    private var lastPeerStream = 0

    /** Bytes both ways, in order. Closed by either side (a reset) or once each side ended its own ([finish]). */
    inner class Stream(val id: Int) {
        internal var broken = false
        // out
        private val queue = ArrayDeque<ByteArray>(); private var queued = 0; private var head = 0
        private var sentTo = 0L; private var unacked = 0
        private var finAsked = false; private var finSent = false; private var finTaken = false
        internal var peerMax = STREAM_WINDOW
        // in
        private val early = TreeMap<Long, ByteArray>()
        private val ready = ArrayDeque<ByteArray>(); private var readyAt = 0
        private var gotTo = 0L; internal var readTo = 0L; private var toldTo = 0L
        private var end = -1L
        internal var tellWindow = false

        internal fun wantsData() = (queued > 0 && sentTo < peerMax) || finAsked && !finSent && queued == 0
        internal fun wants() = tellWindow || wantsData()

        internal fun next(max: Int): Frame {
            val n = minOf(max.toLong(), queued.toLong(), peerMax - sentTo).toInt()
            val b = ByteArray(n); var at = 0
            while (at < n) {
                val q = queue.peekFirst()!!; val k = minOf(n - at, q.size - head)
                System.arraycopy(q, head, b, at, k); at += k; head += k
                if (head == q.size) { queue.pollFirst(); head = 0 }
            }
            queued -= n
            val fin = finAsked && queued == 0
            if (fin) finSent = true
            return Data(this, sentTo, b, fin).also { sentTo += n; unacked += n; if (n > 0) lock.notifyAll() }
        }

        private fun mayEnd() { if (finTaken && unacked == 0 && end >= 0 && readTo >= end) streams.remove(id) }
        private fun takenAll(f: Data) { unacked -= f.b.size; if (f.fin) finTaken = true; lock.notifyAll(); mayEnd() }
        internal fun taken(f: Any) = takenAll(f as Data)

        internal fun received(off: Long, b: ByteArray, at: Int, len: Int, fin: Boolean) {
            if (off + len > readTo + STREAM_WINDOW * 2) return
            if (fin) end = off + len
            if (off + len > gotTo) {
                val have = early[off]
                if (have == null || have.size < len) early[off] = b.copyOfRange(at, at + len)
                while (true) {
                    val e = early.firstEntry() ?: break
                    if (e.key > gotTo) break
                    early.pollFirstEntry()
                    val skip = (gotTo - e.key).toInt()
                    if (skip < e.value.size) { ready.addLast(if (skip == 0) e.value else e.value.copyOfRange(skip, e.value.size)); gotTo += e.value.size - skip }
                }
            }
            lock.notifyAll()
        }

        val input: InputStream = object : InputStream() {
            private val one = ByteArray(1)
            override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            override fun available(): Int = synchronized(lock) { (gotTo - readTo).toInt() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
                if (len == 0) return 0
                while (ready.isEmpty()) {
                    if (end >= 0 && gotTo >= end) { mayEnd(); return -1 }
                    if (broken || closed) throw IOException("link lost")
                    lock.wait(1_000)
                }
                val q = ready.peekFirst()!!; val n = minOf(len, q.size - readyAt)
                System.arraycopy(q, readyAt, b, off, n); readyAt += n; readTo += n
                if (readyAt == q.size) { ready.pollFirst(); readyAt = 0 }
                if (readTo - toldTo > STREAM_WINDOW / 4) { toldTo = readTo; tellWindow = true; lock.notifyAll() }
                n
            }
            override fun close() = this@Stream.close()
        }

        val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var at = off; val stop = off + len
                synchronized(lock) {
                    while (at < stop) {
                        // what is written waits here once the line does not follow: the writer goes at its pace
                        while (queued + unacked >= OUT_BUFFER && !broken && !closed) lock.wait(1_000)
                        if (broken || closed || finAsked) throw IOException("link lost")
                        val n = minOf(stop - at, 64 * 1024)
                        queue.addLast(b.copyOfRange(at, at + n)); queued += n; at += n
                        lock.notifyAll()
                    }
                }
            }
            override fun close() = finish()
        }

        /** nothing more is written; what was arrives */
        fun finish() = synchronized(lock) { if (!finAsked) { finAsked = true; lock.notifyAll() } }

        /** the stream is over: at once when the other side still sends, else once it has everything */
        fun close(): Unit = synchronized(lock) {
            if (streams[id] !== this) return
            if (end >= 0 && gotTo >= end || !dialer && !broken) { finish(); readTo = maxOf(readTo, end); mayEnd(); if (!dialer) end = maxOf(end, 0) }
            else { broken = true; streams.remove(id); again.addLast(Reset(id)); lock.notifyAll() }
        }
    }

    private class In(val b: ByteArray) { var at = 0
        fun u8() = b[at++].toInt() and 0xFF
        fun u16() = (u8() shl 8) or u8()
        fun i32() = (u16() shl 16) or u16()
        fun i64(): Long = long(b, at).also { at += 8 }
    }
    private class Out(size: Int) { val b = ByteArray(size); var at = 0
        val left get() = FULL_PLAIN - at
        fun u8(v: Int) { b[at++] = v.toByte() }
        fun u16(v: Int) { u8(v ushr 8); u8(v) }
        fun i32(v: Int) { u16(v ushr 16); u16(v) }
        fun i64(v: Long) { long(b, at, v); at += 8 }
        fun raw(x: ByteArray) { System.arraycopy(x, 0, b, at, x.size); at += x.size }
    }

    internal companion object {
        private const val MARK: Byte = 0x54
        private const val HEAD = 9
        /** a datagram that passes everywhere, the headers of IPv6 with it */
        private const val FULL = 1200
        private const val FULL_PLAIN = FULL - HEAD - 16
        private const val DATA_HEAD = 16
        private const val PROBE: Byte = 1; private const val ANSWER: Byte = 2; private const val ACK: Byte = 3; private const val DATA: Byte = 4
        private const val WINDOW: Byte = 5; private const val RESET: Byte = 6; private const val PING: Byte = 7; private const val CLOSE: Byte = 8
        private const val MAX_TARGETS = 12
        private const val MAX_STREAMS = 32
        const val STREAM_WINDOW = 4L shl 20
        private const val OUT_BUFFER = 2 shl 20
        private const val PROBE_US = 100_000L
        private const val FIND_US = 12_000_000L
        private const val ACK_US = 20_000L
        private const val KEEP_US = 8_000_000L
        private const val SILENT_USED_MS = 10_000L

        fun long(b: ByteArray, at: Int, v: Long) { for (i in 0 until 8) b[at + i] = (v ushr (56 - 8 * i)).toByte() }
        fun long(b: ByteArray, at: Int): Long { var v = 0L; for (i in 0 until 8) v = (v shl 8) or (b[at + i].toLong() and 0xFF); return v }
        private fun int(b: ByteArray, at: Int, v: Int) { for (i in 0 until 4) b[at + i] = (v ushr (24 - 8 * i)).toByte() }
    }
}
