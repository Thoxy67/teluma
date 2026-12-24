package com.thoxy.teluma.feature

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Makes one file of the segments of an HLS channel, when copying them one after the other does not: a channel whose
 * sound is a playlist of its own, and fragmented MP4. The segments of the two playlists come in the order of time, the
 * sound's first; what comes before the file can take it is kept (at most [MAX_HELD]).
 */
internal abstract class Mux(protected val out: OutputStream) {
    /** the initialization section of a track (fragmented MP4) */
    open fun init(sound: Boolean, b: ByteArray) {}
    /** a segment starts, in the part [disc] of the timeline (EXT-X-DISCONTINUITY) */
    abstract fun begin(sound: Boolean, disc: Long)
    abstract fun write(sound: Boolean, b: ByteArray, off: Int, len: Int)
    /** the segment, of [ms], is over, whole or not */
    abstract fun end(sound: Boolean, ms: Long)

    companion object { const val MAX_HELD = 16 shl 20 }
}

/**
 * The sound's transport stream put into the video's: its packets under free PIDs, and declared by the video's
 * programme table (PMT), written again with the sound's entries. Both share one clock, as HLS wants.
 */
internal class TsMux(out: OutputStream) : Mux(out) {
    private class Source {
        val pkt = ByteArray(SIZE)
        var n = 0
        var pmtPid = -1
        val pat = Section()
        val pmt = Section()
    }

    /** gathers the table sections of one PID */
    private class Section {
        private val b = ByteArrayOutputStream()
        /** the section once [p] completes it */
        fun add(p: ByteArray): ByteArray? {
            val afc = (p[3].toInt() shr 4) and 3
            if (afc and 1 == 0) return null
            var at = 4 + if (afc and 2 != 0) 1 + u8(p, 4) else 0
            if (at >= SIZE) return null
            if (p[1].toInt() and 0x40 != 0) { at += 1 + u8(p, at); b.reset(); if (at >= SIZE) return null } else if (b.size() == 0) return null
            b.write(p, at, SIZE - at)
            val a = b.toByteArray()
            if (a.size < 3) return null
            val len = 3 + ((a[1].toInt() and 0x0F) shl 8) + u8(a, 2)
            if (a.size < len) return null
            b.reset()
            return a.copyOf(len)
        }
    }

    private val video = Source()
    private val audio = Source()
    /** the sound's streams: PID there -> its entry of the PMT, with the PID it gets here */
    private var tracks: Map<Int, ByteArray> = emptyMap()
    /** a PMT that declares the sound was written: its packets have a meaning from then on */
    private var declared = false
    private val held = ByteArrayOutputStream()
    private var counter = 0

    override fun begin(sound: Boolean, disc: Long) { (if (sound) audio else video).n = 0 }
    override fun end(sound: Boolean, ms: Long) {}

    override fun write(sound: Boolean, b: ByteArray, off: Int, len: Int) {
        val s = if (sound) audio else video
        var o = off
        val end = off + len
        while (o < end) {
            // out of step: up to the next packet
            if (s.n == 0 && b[o] != SYNC) { o++; continue }
            val k = minOf(SIZE - s.n, end - o)
            System.arraycopy(b, o, s.pkt, s.n, k)
            s.n += k; o += k
            if (s.n == SIZE) { s.n = 0; if (sound) audioPacket(s.pkt) else videoPacket(s.pkt) }
        }
    }

    private fun pid(p: ByteArray) = ((p[1].toInt() and 0x1F) shl 8) or u8(p, 2)

    private fun table(s: Source, p: ByteArray, pid: Int): ByteArray? {
        if (pid == 0) s.pat.add(p)?.let { t ->
            var i = 8
            while (i + 4 <= t.size - 4) { if (u8(t, i) or u8(t, i + 1) != 0) { s.pmtPid = ((t[i + 2].toInt() and 0x1F) shl 8) or u8(t, i + 3); break }; i += 4 }
        }
        return if (pid == s.pmtPid) s.pmt.add(p) else null
    }

    private fun videoPacket(p: ByteArray) {
        val pid = pid(p)
        val t = table(video, p, pid)
        if (pid != video.pmtPid) { out.write(p, 0, SIZE); return }
        if (t != null && t.size >= 16) programme(t)
    }

    private fun audioPacket(p: ByteArray) {
        val pid = pid(p)
        table(audio, p, pid)?.let { t -> tracks = streams(t) }
        val to = tracks[pid] ?: return
        p[1] = ((p[1].toInt() and 0xE0) or (to[1].toInt() and 0x1F)).toByte(); p[2] = to[2]
        if (declared) out.write(p, 0, SIZE) else if (held.size() < MAX_HELD) held.write(p, 0, SIZE)
    }

    private fun streams(t: ByteArray): Map<Int, ByteArray> {
        val m = LinkedHashMap<Int, ByteArray>()
        if (t.size < 16) return m
        val end = t.size - 4
        var i = 12 + (((t[10].toInt() and 0x0F) shl 8) or u8(t, 11))
        while (i + 5 <= end) {
            val n = 5 + (((t[i + 3].toInt() and 0x0F) shl 8) or u8(t, i + 4))
            if (i + n > end) break
            if (u8(t, i) in SOUND) {
                val e = t.copyOfRange(i, i + n)
                val from = ((e[1].toInt() and 0x1F) shl 8) or u8(e, 2)
                var to = FIRST_PID + m.size
                if (to == video.pmtPid) to += 0x40
                e[1] = ((e[1].toInt() and 0xE0) or (to shr 8)).toByte(); e[2] = to.toByte()
                m[from] = e
            }
            i += n
        }
        return m
    }

    /** the video's PMT [t] with the sound's streams, in packets of its PID */
    private fun programme(t: ByteArray) {
        val b = ByteArrayOutputStream()
        b.write(t, 0, t.size - 4)
        for (e in tracks.values) b.write(e)
        val s = b.toByteArray()
        val len = s.size + 4 - 3
        s[1] = ((s[1].toInt() and 0xF0) or (len shr 8)).toByte(); s[2] = len.toByte()
        // another version than the same table without the sound
        if (tracks.isNotEmpty()) s[5] = ((s[5].toInt() and 0xC1) or ((((s[5].toInt() shr 1) + 1) and 0x1F) shl 1)).toByte()
        val crc = crc(s)
        val all = byteArrayOf(0) + s + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
        var o = 0
        while (o < all.size) {
            val p = ByteArray(SIZE) { -1 }
            p[0] = SYNC
            p[1] = ((if (o == 0) 0x40 else 0) or (video.pmtPid shr 8)).toByte(); p[2] = video.pmtPid.toByte()
            p[3] = (0x10 or (counter++ and 0x0F)).toByte()
            val n = minOf(SIZE - 4, all.size - o)
            System.arraycopy(all, o, p, 4, n)
            o += n
            out.write(p, 0, SIZE)
        }
        if (tracks.isNotEmpty()) { declared = true; if (held.size() > 0) { out.write(held.toByteArray()); held.reset() } }
    }

    companion object {
        const val SIZE = 188
        const val SYNC = 0x47.toByte()
        private const val FIRST_PID = 0x1E00
        /** MPEG audio, AAC (ADTS, LATM), AC-3, E-AC-3, and private data (AC-3 as DVB declares it) */
        private val SOUND = setOf(0x03, 0x04, 0x06, 0x0F, 0x11, 0x81, 0x84, 0x87)

        private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

        /** the CRC of the tables (MPEG-2: most significant bit first) */
        fun crc(b: ByteArray, len: Int = b.size): Int {
            var c = -1
            for (i in 0 until len) {
                c = c xor (b[i].toInt() shl 24)
                repeat(8) { c = if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            }
            return c
        }
    }
}

/**
 * Fragmented MP4 (CMAF) as one file: the initialization section once, then the fragments, whose times start at 0 (a
 * live channel counts from an arbitrary moment: a player would wait hours for the first picture) and go on over a
 * discontinuity. The sound of a separate playlist becomes one more track. The indexes of single segments are left out:
 * they would give the file the length of one segment.
 */
internal class Mp4Mux(out: OutputStream, startMs: Long = 0) : Mux(out) {
    class Box(val type: String, val at: Int, val size: Int, val head: Int) { val body get() = at + head; val end get() = at + size }

    private class Init(val b: ByteArray) {
        val moov = boxes(b, 0, b.size).firstOrNull { it.type == "moov" } ?: throw IOException("mp4: no moov")
        val children = boxes(b, moov.body, moov.end)
        val traks = children.filter { it.type == "trak" }
        /** track id -> units of time a second */
        val scale = traks.associate { t ->
            val mdia = boxes(b, t.body, t.end).firstOrNull { it.type == "mdia" } ?: throw IOException("mp4: no mdia")
            val mdhd = boxes(b, mdia.body, mdia.end).firstOrNull { it.type == "mdhd" } ?: throw IOException("mp4: no mdhd")
            id(t) to u32(b, mdhd.body + if (b[mdhd.body].toInt() == 1) 20 else 12).coerceAtLeast(1)
        }
        fun idAt(trak: Box): Int {
            val h = boxes(b, trak.body, trak.end).firstOrNull { it.type == "tkhd" } ?: throw IOException("mp4: no tkhd")
            return h.body + if (b[h.body].toInt() == 1) 20 else 12
        }
        fun id(trak: Box) = u32(b, idAt(trak))
        val trex = children.filter { it.type == "mvex" }.flatMap { m -> boxes(b, m.body, m.end) }.filter { it.type == "trex" }
    }

    /** where a part of the timeline starts: [t] in units of 1/[scale] s is [atMs] in the file */
    private class Base(val t: Long, val scale: Long, val atMs: Long) {
        fun of(s: Long) = t / scale * s + t % scale * s / scale - atMs * s / 1000
    }

    private class Fragment(val disc: Long, val moof: ByteArray, val rest: ByteArray)

    private var video: Init? = null
    private var audio: Init? = null
    private var written: ByteArray? = null
    /** the sound's track ids in the file */
    private var ids: Map<Long, Long> = emptyMap()
    private val bases = HashMap<Long, Base>()
    private var elapsed = startMs
    private val held = ArrayList<Fragment>()
    private var heldBytes = 0L

    override fun init(sound: Boolean, b: ByteArray) {
        if (sound) audio = Init(b) else video = Init(b)
        // the sound alone waits for the picture's
        if (video != null) header()
    }

    private fun header() {
        val v = video ?: return
        val a = audio
        val o = ByteArrayOutputStream()
        for (x in boxes(v.b, 0, v.b.size)) if (x.type == "ftyp") o.write(v.b, x.at, x.size)
        val moov = ByteArrayOutputStream()
        for (x in v.children) if (x.type != "mvex") moov.write(v.b, x.at, x.size)
        val mvex = ByteArrayOutputStream()
        for (x in v.trex) mvex.write(v.b, x.at, x.size)
        val map = LinkedHashMap<Long, Long>()
        if (a != null) {
            var next = (v.scale.keys.maxOrNull() ?: 0L) + 1
            for (t in a.traks) {
                val id = a.id(t)
                map[id] = next
                val c = a.b.copyOfRange(t.at, t.end)
                put32(c, a.idAt(t) - t.at, next)
                moov.write(c)
                val x = a.trex.firstOrNull { u32(a.b, it.body + 4) == id }
                val e = if (x != null) a.b.copyOfRange(x.at, x.end) else ByteArray(32).also { put32(it, 0, 32); "trex".toByteArray().copyInto(it, 4); put32(it, 16, 1) }
                put32(e, 12, next)
                mvex.write(e)
                next++
            }
        }
        box(moov, "mvex", mvex.toByteArray())
        box(o, "moov", moov.toByteArray())
        ids = map
        val all = o.toByteArray()
        if (all.contentEquals(written)) return
        written = all
        out.write(all)
    }

    /** the segment of one track being read, box by box */
    private inner class Source(val sound: Boolean) {
        private val head = ByteArray(16)
        private var hn = 0
        private var left = 0L
        private var to: OutputStream? = null
        private var moof: ByteArrayOutputStream? = null
        private var rest: ByteArrayOutputStream? = null
        private var fragment: ByteArray? = null
        private var type = ""
        private var disc = 0L

        fun begin(d: Long) { hn = 0; left = 0; to = null; moof = null; rest = null; fragment = null; disc = d }

        fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            val end = off + len
            while (o < end) {
                if (left > 0) {
                    val k = minOf(left, (end - o).toLong()).toInt()
                    to?.write(b, o, k)
                    o += k; left -= k
                    if (left == 0L) boxEnd()
                    continue
                }
                head[hn++] = b[o++]
                if (hn < 8) continue
                val short = u32(head, 0)
                if (short == 1L && hn < 16) continue
                val size = if (short == 1L) u64(head, 8) else short
                val h = hn
                hn = 0
                if (size != 0L && size < h) throw IOException("mp4: bad box")
                type = String(head, 4, 4, Charsets.ISO_8859_1)
                boxStart(size, h)
                left = if (size == 0L) Long.MAX_VALUE else size - h
                if (left == 0L) boxEnd()
            }
        }

        private fun boxStart(size: Long, h: Int) {
            to = null
            if (type == "moof") {
                if (size > MAX_HELD) throw IOException("mp4: moof too large")
                fragment = null; rest = null
                moof = ByteArrayOutputStream().also { it.write(head, 0, h); to = it }
            } else if (fragment != null) {
                // what follows the moof stays right behind it: the offsets of its samples count from there
                if (sound) (rest ?: ByteArrayOutputStream().also { rest = it }).let {
                    if (size == 0L || size + it.size() > MAX_HELD) throw IOException("mp4: fragment too large")
                    it.write(head, 0, h); to = it
                } else { out.write(head, 0, h); to = out }
            }
        }

        private fun boxEnd() {
            if (type == "moof") {
                val m = moof?.toByteArray() ?: return
                moof = null
                if (sound) { fragment = m; return }
                anchor(m, disc)
                for (f in held.filter { it.disc == disc }) { held.remove(f); heldBytes -= f.rest.size; put(f) }
                fragment = m.takeIf { patch(m, false, disc) }?.also { out.write(it) }
            } else if (type == "mdat") {
                val m = fragment
                val r = rest
                fragment = null; rest = null
                if (sound && m != null && r != null) {
                    val f = Fragment(disc, m, r.toByteArray())
                    if (disc in bases) put(f) else if (heldBytes < MAX_HELD) { held += f; heldBytes += f.rest.size }
                }
            }
        }

        /** the segment is over; a box of the picture cut short is filled, so that what follows is still read right */
        fun end() {
            if (!sound && to === out && left in 1..MAX_PAD) {
                val z = ByteArray(64 * 1024)
                while (left > 0) { val k = minOf(left, z.size.toLong()).toInt(); out.write(z, 0, k); left -= k }
            }
            begin(disc)
        }
    }

    private val v = Source(false)
    private val a = Source(true)

    override fun begin(sound: Boolean, disc: Long) = (if (sound) a else v).begin(disc)
    override fun write(sound: Boolean, b: ByteArray, off: Int, len: Int) = (if (sound) a else v).write(b, off, len)
    override fun end(sound: Boolean, ms: Long) { if (sound) a.end() else { v.end(); elapsed += ms } }

    private fun put(f: Fragment) { if (written != null && patch(f.moof, true, f.disc)) { out.write(f.moof); out.write(f.rest) } }

    private class Track(val id: Long, val idAt: Int, val at: Int, val wide: Boolean, val t: Long)

    private fun tracks(m: ByteArray): List<Track> {
        val moof = boxes(m, 0, m.size).first()
        return boxes(m, moof.body, moof.end).filter { it.type == "traf" }.mapNotNull { traf ->
            val l = boxes(m, traf.body, traf.end)
            val h = l.firstOrNull { it.type == "tfhd" } ?: return@mapNotNull null
            val d = l.firstOrNull { it.type == "tfdt" }
            val wide = d != null && m[d.body].toInt() == 1
            Track(u32(m, h.body + 4), h.body + 4, d?.let { it.body + 4 } ?: -1, wide, if (d == null) 0 else if (wide) u64(m, d.body + 4) else u32(m, d.body + 4))
        }
    }

    private fun scale(sound: Boolean, id: Long) = (if (sound) audio else video)?.scale?.get(id) ?: 90_000L

    /** the first fragment of the picture in a part of the timeline says where that part starts, and one that goes back starts another */
    private fun anchor(m: ByteArray, disc: Long) {
        val l = tracks(m).filter { it.at >= 0 }
        val first = l.minByOrNull { it.t.toDouble() / scale(false, it.id) } ?: return
        val s = scale(false, first.id)
        val b = bases[disc]
        if (b == null || first.t - b.of(s) < 0) bases[disc] = Base(first.t, s, elapsed)
    }

    /** times and track ids of the fragment [m] as they are in the file; false: it comes before the file starts */
    private fun patch(m: ByteArray, sound: Boolean, disc: Long): Boolean {
        val b = bases[disc]
        val l = tracks(m)
        val times = l.map { t ->
            val s = scale(sound, t.id)
            val n = if (b == null) t.t else t.t - b.of(s)
            if (t.at >= 0 && n < -s / 10) return false
            n.coerceAtLeast(0)
        }
        for ((t, n) in l.zip(times)) {
            if (sound) put32(m, t.idAt, ids[t.id] ?: return false)
            if (t.at >= 0) { if (t.wide) { put32(m, t.at, n ushr 32); put32(m, t.at + 4, n) } else put32(m, t.at, n) }
        }
        return true
    }

    companion object {
        private const val MAX_PAD = 64L shl 20

        fun boxes(b: ByteArray, from: Int, to: Int): List<Box> {
            val l = ArrayList<Box>()
            var p = from
            while (p + 8 <= to) {
                var size = u32(b, p)
                var head = 8
                if (size == 1L) { if (p + 16 > to) throw IOException("mp4: bad box"); size = u64(b, p + 8); head = 16 }
                if (size == 0L) size = (to - p).toLong()
                if (size < head || size > to - p) throw IOException("mp4: bad box")
                l += Box(String(b, p + 4, 4, Charsets.ISO_8859_1), p, size.toInt(), head)
                p += size.toInt()
            }
            return l
        }

        fun box(o: OutputStream, type: String, body: ByteArray) {
            val h = ByteArray(8)
            put32(h, 0, body.size + 8L)
            type.toByteArray(Charsets.ISO_8859_1).copyInto(h, 4)
            o.write(h); o.write(body)
        }

        fun u32(b: ByteArray, i: Int): Long = ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
            ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)
        fun u64(b: ByteArray, i: Int): Long = (u32(b, i) shl 32) or u32(b, i + 4)
        fun put32(b: ByteArray, i: Int, v: Long) {
            b[i] = (v ushr 24).toByte(); b[i + 1] = (v ushr 16).toByte(); b[i + 2] = (v ushr 8).toByte(); b[i + 3] = v.toByte()
        }
    }
}
