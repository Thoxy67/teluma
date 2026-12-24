package com.thoxy.teluma.util

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/*
 * Streaming Zstandard decoder (Android ships none, and this app adds no library), written from the format's
 * specification, RFC 8878 (https://www.rfc-editor.org/rfc/rfc8878), whose structure it follows section by section:
 * frames (with or without a content size, single segment or not), skippable frames, any number of frames one after
 * the other, raw / RLE / compressed blocks, Huffman-coded literals (one or four streams, tree reuse), FSE-coded
 * sequences (predefined, RLE, described and repeated tables), repeat offsets, and the XXH64 content checksum.
 *
 * Memory stays bounded by the window of the frame (and by its content size when that is smaller: the history
 * grows as it fills), whatever the size of what comes out: one block (128 KiB at most) and its literals besides.
 * Frames that need a dictionary are refused with a clear error, as are windows above [MAX_WINDOW].
 */
class ZstdInputStream(private val src: InputStream) : InputStream() {
    private val one = ByteArray(1)
    private val head = ByteArray(18)
    private var failure: IOException? = null
    private var done = false

    // the frame being decoded
    private var inFrame = false
    private var lastBlock = false
    private var window = 0L
    private var contentSize = -1L
    private var checksum = false
    private var produced = 0L
    private var hash: Xxh64? = null
    private val rep = IntArray(3)

    // history: a ring of a power of two at least as large as the window, grown while the frame fills it
    private var hist = ByteArray(0)
    private var mask = 0
    private var histMax = 0
    private var wp = 0L
    private var rp = 0L
    /** where the block being decoded starts in the history, for the bounds of its matches */
    private var blockStart = 0L

    // what compressed blocks carry over
    private var block = ByteArray(0)
    private val literals = ByteArray(BLOCK_MAX)
    private var huf: HufTable? = null
    private var llTable: Fse? = null
    private var ofTable: Fse? = null
    private var mlTable: Fse? = null

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        failure?.let { throw it }
        try {
            while (rp == wp) {
                if (done) return -1
                step()
            }
            var n = minOf(len.toLong(), wp - rp).toInt()
            val p = (rp and mask.toLong()).toInt()
            n = minOf(n, hist.size - p)
            System.arraycopy(hist, p, b, off, n)
            rp += n
            return n
        } catch (e: IOException) {
            failure = e; throw e
        } catch (e: RuntimeException) {
            // a damaged stream may send an index out of its tables: that is a bad stream, not a bug of the caller
            val io = IOException("zstd: corrupt data (${e.javaClass.simpleName})", e)
            failure = io; throw io
        }
    }

    override fun available(): Int = (wp - rp).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    override fun close() = src.close()

    /** Decodes one block, or reads one frame header or end. */
    private fun step() {
        if (!inFrame) { if (!frameHeader()) done = true; return }
        if (lastBlock) { frameEnd(); return }
        val h = readLE(3)
        lastBlock = h and 1 != 0
        val type = (h shr 1) and 3
        val size = h ushr 3
        val start = wp
        blockStart = start
        when (type) {
            0 -> { // raw
                if (size > blockLimit()) throw IOException("zstd: block too large")
                ensureRoom(size)
                var left = size
                while (left > 0) {
                    val p = (wp and mask.toLong()).toInt()
                    val n = minOf(left, hist.size - p)
                    readFully(hist, p, n)
                    wp += n; left -= n
                }
            }
            1 -> { // RLE: one byte, [size] times
                if (size > blockLimit()) throw IOException("zstd: block too large")
                ensureRoom(size)
                val v = byte().toByte()
                for (i in 0 until size) put(v)
            }
            2 -> {
                if (size > blockLimit()) throw IOException("zstd: block too large")
                if (block.size < size) block = ByteArray(maxOf(size, minOf(BLOCK_MAX, block.size * 2)))
                readFully(block, 0, size)
                ensureRoom(blockLimit())
                compressed(block, size)
            }
            else -> throw IOException("zstd: reserved block type")
        }
        val n = wp - start
        if (n > blockLimit()) throw IOException("zstd: block content too large")
        produced += n
        if (contentSize >= 0 && produced > contentSize) throw IOException("zstd: more data than the frame announced")
        hash?.let { hashRange(it, start, wp) }
    }

    private fun blockLimit() = minOf(window, BLOCK_MAX.toLong()).toInt()

    /** Next frame: false at the clean end of the input. Skippable frames are passed over. */
    private fun frameHeader(): Boolean {
        while (true) {
            val n = readSome(head, 0, 4)
            if (n == 0) return false
            if (n < 4) throw EOFException("zstd: truncated frame header")
            val magic = le(head, 0, 4)
            if (magic and 0xFFFFFFF0L == 0x184D2A50L) { skipInput(readLE(4).toLong() and 0xFFFFFFFFL); continue }
            if (magic != 0xFD2FB528L) throw IOException("zstd: not a Zstandard frame")
            break
        }
        val fhd = byte()
        val fcsFlag = fhd ushr 6
        val single = fhd and 0x20 != 0
        if (fhd and 0x08 != 0) throw IOException("zstd: reserved bit set in frame header")
        checksum = fhd and 0x04 != 0
        val didSize = intArrayOf(0, 1, 2, 4)[fhd and 3]
        var win = 0L
        if (!single) {
            val wd = byte()
            val log = 10 + (wd ushr 3)
            val base = 1L shl log
            win = base + (base / 8) * (wd and 7)
        }
        if (didSize > 0 && readLE(didSize) != 0) throw IOException("zstd: frames that need a dictionary are not supported")
        val fcsSize = when (fcsFlag) { 0 -> if (single) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
        contentSize = when (fcsSize) {
            0 -> -1L
            1 -> byte().toLong()
            2 -> readLE(2).toLong() + 256
            4 -> readLE(4).toLong() and 0xFFFFFFFFL
            else -> { readFully(head, 0, 8); le(head, 0, 8).also { if (it < 0) throw IOException("zstd: content size too large") } }
        }
        if (single) win = contentSize
        if (win > MAX_WINDOW) throw IOException("zstd: window of ${win shr 20} MiB, more than the ${MAX_WINDOW shr 20} MiB supported")
        window = maxOf(win, 1)
        val need = if (contentSize >= 0) minOf(window, contentSize) else window
        var target = 1024
        while (target < need) target = target shl 1
        histMax = target
        if (hist.size > histMax || hist.isEmpty()) { hist = room(minOf(histMax, 1 shl 20)) { ByteArray(it) } }
        mask = hist.size - 1
        wp = 0; rp = 0; produced = 0
        rep[0] = 1; rep[1] = 4; rep[2] = 8
        huf = null; llTable = null; ofTable = null; mlTable = null
        hash = if (checksum) Xxh64() else null
        inFrame = true; lastBlock = false
        return true
    }

    private fun frameEnd() {
        if (contentSize >= 0 && produced != contentSize) throw IOException("zstd: frame content size mismatch")
        hash?.let {
            val want = readLE(4).toLong() and 0xFFFFFFFFL
            if (it.digest() and 0xFFFFFFFFL != want) throw IOException("zstd: checksum mismatch")
        }
        inFrame = false
    }

    private inline fun room(size: Int, make: (Int) -> ByteArray): ByteArray =
        try { make(size) } catch (_: OutOfMemoryError) { throw IOException("zstd: not enough memory for the window of this file") }

    /** Makes room for [n] more bytes: grows the history while the frame has not wrapped it yet. */
    private fun ensureRoom(n: Int) {
        if (wp + n <= hist.size || hist.size >= histMax) return
        var cap = hist.size
        while (cap < wp + n && cap < histMax) cap = cap shl 1
        hist = room(cap) { hist.copyOf(it) }
        mask = cap - 1
    }

    private fun put(v: Byte) { hist[(wp and mask.toLong()).toInt()] = v; wp++ }

    private fun hashRange(h: Xxh64, from: Long, to: Long) {
        var p = from
        while (p < to) {
            val i = (p and mask.toLong()).toInt()
            val n = minOf(to - p, (hist.size - i).toLong()).toInt()
            h.update(hist, i, n); p += n
        }
    }

    // ---- compressed blocks (RFC 8878 3.1.1.3)

    private fun compressed(b: ByteArray, size: Int) {
        var pos = 0
        // literals section
        val b0 = b[0].toInt() and 0xFF
        val litType = b0 and 3
        val sf = (b0 shr 2) and 3
        val nLit: Int
        when (litType) {
            0, 1 -> {
                val hs: Int
                when (sf) {
                    0, 2 -> { nLit = b0 shr 3; hs = 1 }
                    1 -> { nLit = (b0 shr 4) + (u8(b, 1) shl 4); hs = 2 }
                    else -> { nLit = (b0 shr 4) + (u8(b, 1) shl 4) + (u8(b, 2) shl 12); hs = 3 }
                }
                pos = hs
                if (nLit > BLOCK_MAX) throw IOException("zstd: too many literals")
                if (litType == 0) { check(pos + nLit <= size); System.arraycopy(b, pos, literals, 0, nLit); pos += nLit }
                else { check(pos < size); java.util.Arrays.fill(literals, 0, nLit, b[pos]); pos += 1 }
            }
            else -> {
                val streams4 = sf != 0
                val hs = when (sf) { 0, 1 -> 3; 2 -> 4; else -> 5 }
                val bits = when (sf) { 0, 1 -> 10; 2 -> 14; else -> 18 }
                var h = 0L
                for (i in 0 until hs) h = h or (u8(b, i).toLong() shl (8 * i))
                nLit = ((h shr 4) and ((1L shl bits) - 1)).toInt()
                val cSize = ((h shr (4 + bits)) and ((1L shl bits) - 1)).toInt()
                pos = hs
                if (nLit > BLOCK_MAX || pos + cSize > size) throw IOException("zstd: bad literals header")
                var p = pos
                val end = pos + cSize
                if (litType == 2) { val t = HufTable(); p = t.read(b, p, end); huf = t }
                val t = huf ?: throw IOException("zstd: literals reuse a Huffman tree that was never sent")
                if (!streams4) t.decode(b, p, end, literals, 0, nLit)
                else {
                    if (p + 6 > end) throw IOException("zstd: bad literals jump table")
                    val s1 = u16(b, p); val s2 = u16(b, p + 2); val s3 = u16(b, p + 4)
                    p += 6
                    val s4 = end - p - s1 - s2 - s3
                    if (s4 < 1) throw IOException("zstd: bad literals jump table")
                    val q = (nLit + 3) / 4
                    if (q * 3 > nLit) throw IOException("zstd: too few literals for four streams")
                    t.decode(b, p, p + s1, literals, 0, q); p += s1
                    t.decode(b, p, p + s2, literals, q, q); p += s2
                    t.decode(b, p, p + s3, literals, 2 * q, q); p += s3
                    t.decode(b, p, end, literals, 3 * q, nLit - 3 * q)
                }
                pos = end
            }
        }
        // sequences section
        if (pos >= size) throw IOException("zstd: block without its sequences section")
        var nSeq = u8(b, pos++)
        if (nSeq >= 128) {
            if (nSeq < 255) { check(pos < size); nSeq = ((nSeq - 128) shl 8) + u8(b, pos++) }
            else { check(pos + 2 <= size); nSeq = u16(b, pos) + 0x7F00; pos += 2 }
        }
        if (nSeq == 0) { if (pos != size) throw IOException("zstd: data after an empty sequences section"); copyLiterals(0, nLit); return }
        check(pos < size)
        val modes = u8(b, pos++)
        if (modes and 3 != 0) throw IOException("zstd: reserved bits set in sequences modes")
        val ll = table(modes shr 6, b, pos, size, LL_DEFAULT, 35, 9, llTable).also { llTable = it.first; pos = it.second }.first
        val of = table((modes shr 4) and 3, b, pos, size, OF_DEFAULT, 31, 8, ofTable).also { ofTable = it.first; pos = it.second }.first
        val ml = table((modes shr 2) and 3, b, pos, size, ML_DEFAULT, 52, 9, mlTable).also { mlTable = it.first; pos = it.second }.first

        val br = BackBits(b, pos, size)
        var sLL = br.read(ll.log); var sOF = br.read(of.log); var sML = br.read(ml.log)
        var lit = 0
        for (s in 0 until nSeq) {
            val ofCode = of.symbol[sOF]
            val llCode = ll.symbol[sLL]
            val mlCode = ml.symbol[sML]
            if (ofCode > 31) throw IOException("zstd: offset code too large")
            val ofValue = (1L shl ofCode) + br.readLong(ofCode)
            val mlValue = ML_BASE[mlCode] + br.read(ML_BITS[mlCode])
            val llValue = LL_BASE[llCode] + br.read(LL_BITS[llCode])
            val offset: Long
            if (ofValue > 3) {
                offset = ofValue - 3
                rep[2] = rep[1]; rep[1] = rep[0]; rep[0] = offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                var idx = (ofValue - 1).toInt()
                if (llValue == 0) idx++
                if (idx == 0) offset = rep[0].toLong()
                else {
                    offset = if (idx < 3) rep[idx].toLong() else rep[0].toLong() - 1
                    if (idx > 1) rep[2] = rep[1]
                    rep[1] = rep[0]; rep[0] = offset.toInt()
                }
            }
            if (s < nSeq - 1) {
                sLL = ll.base[sLL] + br.read(ll.bits[sLL])
                sML = ml.base[sML] + br.read(ml.bits[sML])
                sOF = of.base[sOF] + br.read(of.bits[sOF])
            }
            if (lit + llValue > nLit) throw IOException("zstd: sequence uses more literals than the block has")
            copyLiterals(lit, llValue); lit += llValue
            val have = produced + (wp - blockStart)
            if (offset <= 0 || offset > have || offset > window) throw IOException("zstd: match offset out of the window")
            if (wp - blockStart + mlValue > blockLimit()) throw IOException("zstd: block content too large")
            var from = wp - offset
            for (i in 0 until mlValue) { hist[(wp and mask.toLong()).toInt()] = hist[(from and mask.toLong()).toInt()]; wp++; from++ }
        }
        if (!br.exact()) throw IOException("zstd: sequences bitstream not consumed exactly")
        copyLiterals(lit, nLit - lit)
    }

    private fun copyLiterals(from: Int, n: Int) {
        var f = from; var left = n
        while (left > 0) {
            val p = (wp and mask.toLong()).toInt()
            val k = minOf(left, hist.size - p)
            System.arraycopy(literals, f, hist, p, k)
            wp += k; f += k; left -= k
        }
    }

    /** The table of one of the three sequence codes for [mode]: (table, position after its description). */
    private fun table(mode: Int, b: ByteArray, pos: Int, size: Int, def: Fse, maxSym: Int, maxLog: Int, prev: Fse?): Pair<Fse, Int> =
        when (mode) {
            0 -> def to pos
            1 -> { check(pos < size); Fse.rle(u8(b, pos).also { if (it > maxSym) throw IOException("zstd: bad RLE code") }) to pos + 1 }
            2 -> { val norm = ShortArray(maxSym + 1); val r = Fse.readCounts(b, pos, size, norm, maxSym, maxLog); Fse.build(norm, r.first, r.second) to r.third }
            else -> (prev ?: throw IOException("zstd: sequences reuse a table that was never sent")) to pos
        }

    private fun check(ok: Boolean) { if (!ok) throw IOException("zstd: block too short") }

    // ---- input

    private fun byte(): Int { val c = src.read(); if (c < 0) throw EOFException("zstd: truncated stream"); return c }

    private fun readLE(n: Int): Int { var v = 0; for (i in 0 until n) v = v or (byte() shl (8 * i)); return v }

    private fun readFully(b: ByteArray, off: Int, len: Int) { if (readSome(b, off, len) < len) throw EOFException("zstd: truncated stream") }

    private fun readSome(b: ByteArray, off: Int, len: Int): Int {
        var n = 0
        while (n < len) { val r = src.read(b, off + n, len - n); if (r < 0) break; n += r }
        return n
    }

    private fun skipInput(n: Long) {
        var left = n
        val t = ByteArray(4096)
        while (left > 0) { val r = src.read(t, 0, minOf(left, t.size.toLong()).toInt()); if (r < 0) throw EOFException("zstd: truncated skippable frame"); left -= r }
    }

    companion object {
        const val BLOCK_MAX = 128 * 1024
        /** windows the decoder accepts: 8 MiB is what HTTP asks for (RFC 9659), the tools go up to 128 MiB with --long */
        const val MAX_WINDOW = 32L shl 20

        private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
        private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
        private fun le(b: ByteArray, off: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = v or ((b[off + i].toLong() and 0xFF) shl (8 * i)); return v }

        private val LL_BASE = IntArray(36) { if (it < 16) it else intArrayOf(16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536)[it - 16] }
        private val LL_BITS = IntArray(36) { if (it < 16) 0 else intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)[it - 16] }
        private val ML_BASE = IntArray(53) { if (it < 32) it + 3 else intArrayOf(35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539)[it - 32] }
        private val ML_BITS = IntArray(53) { if (it < 32) 0 else intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)[it - 32] }

        private val LL_DEFAULT = Fse.build(shortArrayOf(4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1), 36, 6)
        private val ML_DEFAULT = Fse.build(shortArrayOf(1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1), 53, 6)
        private val OF_DEFAULT = Fse.build(shortArrayOf(1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1), 29, 5)
    }

    /** Backward bitstream (RFC 8878 4.1): read from the end, its last byte holding a 1 bit above the first bits. */
    private class BackBits(private val b: ByteArray, private val start: Int, end: Int) {
        /** bits not read yet; negative once the reads went past the start (they then give zeros) */
        private var left: Long

        init {
            if (end <= start) throw IOException("zstd: empty bitstream")
            val last = b[end - 1].toInt() and 0xFF
            if (last == 0) throw IOException("zstd: bitstream without its end mark")
            left = (end - 1 - start) * 8L + (31 - Integer.numberOfLeadingZeros(last))
        }

        fun read(n: Int): Int = readLong(n).toInt()

        fun readLong(n: Int): Long {
            if (n == 0) return 0
            left -= n
            if (left >= 0) return bits(left, n)
            val have = n + left
            return if (have > 0) bits(0, have.toInt()) shl (-left).toInt() else 0
        }

        private fun bits(at: Long, n: Int): Long {
            val i = start + (at ushr 3).toInt()
            val sh = (at and 7).toInt()
            var v = 0L
            val bytes = (sh + n + 7) ushr 3
            for (k in 0 until bytes) v = v or ((b[i + k].toLong() and 0xFF) shl (8 * k))
            return (v ushr sh) and ((1L shl n) - 1)
        }

        /** every bit was read, none past the start */
        fun exact() = left == 0L
        fun overflow() = left < 0
        fun remaining() = left
    }

    /** FSE decoding table (RFC 8878 4.1.1). */
    private class Fse(val log: Int, val symbol: IntArray, val bits: IntArray, val base: IntArray) {
        companion object {
            fun rle(s: Int) = Fse(0, intArrayOf(s), intArrayOf(0), intArrayOf(0))

            /** Reads normalised counts at [pos]: (number of symbols, accuracy log, position after them). */
            fun readCounts(b: ByteArray, pos: Int, end: Int, norm: ShortArray, maxSym: Int, maxLog: Int): Triple<Int, Int, Int> {
                var bitPos = pos * 8L
                fun peek(n: Int): Int {
                    var v = 0L
                    val i = (bitPos ushr 3).toInt(); val sh = (bitPos and 7).toInt()
                    for (k in 0 until ((sh + n + 7) ushr 3)) if (i + k < end) v = v or ((b[i + k].toLong() and 0xFF) shl (8 * k))
                    return ((v ushr sh) and ((1L shl n) - 1)).toInt()
                }
                if (pos >= end) throw IOException("zstd: missing FSE table")
                val log = peek(4) + 5; bitPos += 4
                if (log > maxLog) throw IOException("zstd: FSE accuracy too high")
                var remaining = 1 shl log
                var s = 0
                while (remaining > 0 && s <= maxSym) {
                    val nb = 32 - Integer.numberOfLeadingZeros(remaining + 1)
                    var v = peek(nb)
                    val lowMask = (1 shl (nb - 1)) - 1
                    val threshold = (1 shl nb) - 1 - (remaining + 1)
                    if (v and lowMask < threshold) { v = v and lowMask; bitPos += nb - 1 }
                    else { if (v > lowMask) v -= threshold; bitPos += nb }
                    val p = v - 1
                    remaining -= if (p < 0) -p else p
                    norm[s++] = p.toShort()
                    if (p == 0) {
                        var r = peek(2); bitPos += 2
                        while (true) {
                            for (k in 0 until r) { if (s > maxSym) throw IOException("zstd: FSE table too long"); norm[s++] = 0 }
                            if (r == 3) { r = peek(2); bitPos += 2 } else break
                        }
                    }
                    if (bitPos > end * 8L) throw IOException("zstd: FSE table past its block")
                }
                if (remaining != 0) throw IOException("zstd: bad FSE table")
                return Triple(s, log, ((bitPos + 7) ushr 3).toInt())
            }

            fun build(norm: ShortArray, n: Int, log: Int): Fse {
                val size = 1 shl log
                val symbol = IntArray(size); val bits = IntArray(size); val base = IntArray(size)
                val next = IntArray(n)
                var high = size
                for (s in 0 until n) if (norm[s].toInt() == -1) { symbol[--high] = s; next[s] = 1 }
                val step = (size shr 1) + (size shr 3) + 3
                var pos = 0
                for (s in 0 until n) {
                    val c = norm[s].toInt()
                    if (c <= 0) continue
                    next[s] = c
                    for (i in 0 until c) {
                        symbol[pos] = s
                        do pos = (pos + step) and (size - 1) while (pos >= high)
                    }
                }
                if (pos != 0) throw IOException("zstd: bad FSE distribution")
                for (i in 0 until size) {
                    val d = next[symbol[i]]++
                    val nb = log - (31 - Integer.numberOfLeadingZeros(d))
                    bits[i] = nb
                    base[i] = (d shl nb) - size
                }
                return Fse(log, symbol, bits, base)
            }
        }
    }

    /** Huffman table of the literals (RFC 8878 4.2). */
    private class HufTable {
        var maxBits = 0
        lateinit var sym: ByteArray
        lateinit var len: ByteArray

        /** Reads the tree description at [pos]; returns the position after it. */
        fun read(b: ByteArray, pos: Int, end: Int): Int {
            if (pos >= end) throw IOException("zstd: missing Huffman tree")
            val h = b[pos].toInt() and 0xFF
            val w = IntArray(256)
            var n: Int
            var p = pos + 1
            if (h < 128) {
                // weights compressed with FSE, two interleaved states
                if (p + h > end) throw IOException("zstd: Huffman tree past its block")
                val norm = ShortArray(256)
                val r = Fse.readCounts(b, p, p + h, norm, 255, 6)
                val t = Fse.build(norm, r.first, r.second)
                val br = BackBits(b, r.third, p + h)
                var s1 = br.read(t.log); var s2 = br.read(t.log)
                n = 0
                while (true) {
                    if (n > 254) throw IOException("zstd: too many Huffman weights")
                    w[n++] = t.symbol[s1]; s1 = t.base[s1] + br.read(t.bits[s1])
                    if (br.overflow()) { w[n++] = t.symbol[s2]; break }
                    if (n > 254) throw IOException("zstd: too many Huffman weights")
                    w[n++] = t.symbol[s2]; s2 = t.base[s2] + br.read(t.bits[s2])
                    if (br.overflow()) { w[n++] = t.symbol[s1]; break }
                }
                p += h
            } else {
                n = h - 127
                val bytes = (n + 1) / 2
                if (p + bytes > end) throw IOException("zstd: Huffman tree past its block")
                for (i in 0 until n) { val v = b[p + i / 2].toInt() and 0xFF; w[i] = if (i % 2 == 0) v shr 4 else v and 15 }
                p += bytes
            }
            var total = 0
            for (i in 0 until n) { if (w[i] > 11) throw IOException("zstd: Huffman weight too large"); if (w[i] > 0) total += 1 shl (w[i] - 1) }
            if (total == 0) throw IOException("zstd: empty Huffman tree")
            maxBits = 32 - Integer.numberOfLeadingZeros(total)
            val rest = (1 shl maxBits) - total
            if (rest and (rest - 1) != 0 || maxBits > 11) throw IOException("zstd: bad Huffman weights")
            w[n++] = 31 - Integer.numberOfLeadingZeros(rest) + 1
            // codes of each length side by side, the longest first (RFC 8878 4.2.1.3)
            val size = 1 shl maxBits
            sym = ByteArray(size); len = ByteArray(size)
            val count = IntArray(maxBits + 2)
            val nb = IntArray(n) { if (w[it] > 0) maxBits + 1 - w[it] else 0 }
            for (i in 0 until n) count[nb[i]]++
            val at = IntArray(maxBits + 2)
            var idx = 0
            for (bitsN in maxBits downTo 1) { at[bitsN] = idx; idx += count[bitsN] shl (maxBits - bitsN) }
            if (idx != size) throw IOException("zstd: bad Huffman tree")
            for (s in 0 until n) {
                val k = nb[s]; if (k == 0) continue
                val c = at[k]; val l = 1 shl (maxBits - k)
                java.util.Arrays.fill(sym, c, c + l, s.toByte()); java.util.Arrays.fill(len, c, c + l, k.toByte())
                at[k] += l
            }
            return p
        }

        fun decode(b: ByteArray, from: Int, to: Int, out: ByteArray, off: Int, n: Int) {
            if (to <= from) throw IOException("zstd: empty literals stream")
            val br = BackBits(b, from, to)
            val m = (1 shl maxBits) - 1
            var state = br.read(maxBits)
            for (i in 0 until n) {
                out[off + i] = sym[state]
                val k = len[state].toInt()
                state = ((state shl k) or br.read(k)) and m
            }
            if (br.remaining() != -maxBits.toLong()) throw IOException("zstd: literals stream not consumed exactly")
        }
    }
}

/** XXH64 (https://github.com/Cyan4973/xxHash, BSD 2-clause), seed 0, fed piece by piece: the checksum of zstd frames. */
internal class Xxh64 {
    private val v = longArrayOf(P1 + P2, P2, 0, -P1)
    private val buf = ByteArray(32)
    private var bufLen = 0
    private var total = 0L

    fun update(b: ByteArray, off: Int, len: Int) {
        var p = off; val end = off + len
        total += len
        if (bufLen > 0) {
            val k = minOf(32 - bufLen, len)
            System.arraycopy(b, p, buf, bufLen, k); bufLen += k; p += k
            if (bufLen < 32) return
            stripe(buf, 0); bufLen = 0
        }
        while (p + 32 <= end) { stripe(b, p); p += 32 }
        if (p < end) { System.arraycopy(b, p, buf, 0, end - p); bufLen = end - p }
    }

    private fun stripe(b: ByteArray, p: Int) { for (i in 0..3) v[i] = round(v[i], le64(b, p + 8 * i)) }

    fun digest(): Long {
        var h: Long
        if (total >= 32) {
            h = java.lang.Long.rotateLeft(v[0], 1) + java.lang.Long.rotateLeft(v[1], 7) + java.lang.Long.rotateLeft(v[2], 12) + java.lang.Long.rotateLeft(v[3], 18)
            for (i in 0..3) h = merge(h, v[i])
        } else h = P5
        h += total
        var p = 0
        while (p + 8 <= bufLen) { h = h xor round(0, le64(buf, p)); h = java.lang.Long.rotateLeft(h, 27) * P1 + P4; p += 8 }
        if (p + 4 <= bufLen) { h = h xor ((le32(buf, p) and 0xFFFFFFFFL) * P1); h = java.lang.Long.rotateLeft(h, 23) * P2 + P3; p += 4 }
        while (p < bufLen) { h = h xor ((buf[p].toLong() and 0xFF) * P5); h = java.lang.Long.rotateLeft(h, 11) * P1; p++ }
        h = h xor (h ushr 33); h *= P2; h = h xor (h ushr 29); h *= P3; h = h xor (h ushr 32)
        return h
    }

    private companion object {
        const val P1 = -7046029288634856825L // 0x9E3779B185EBCA87
        const val P2 = -4417276706812531889L // 0xC2B2AE3D27D4EB4F
        const val P3 = 1609587929392839161L  // 0x165667B19E3779F9
        const val P4 = -8796714831421723037L // 0x85EBCA77C2B2AE63
        const val P5 = 2870177450012600261L  // 0x27D4EB2F165667C5

        fun round(acc: Long, input: Long): Long = java.lang.Long.rotateLeft(acc + input * P2, 31) * P1
        fun merge(h: Long, v: Long): Long = (h xor round(0, v)) * P1 + P4
        fun le64(b: ByteArray, p: Int): Long { var x = 0L; for (i in 0..7) x = x or ((b[p + i].toLong() and 0xFF) shl (8 * i)); return x }
        fun le32(b: ByteArray, p: Int): Long { var x = 0L; for (i in 0..3) x = x or ((b[p + i].toLong() and 0xFF) shl (8 * i)); return x }
    }
}
