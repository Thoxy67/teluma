package com.thoxy.teluma.util.sftp

import java.io.IOException
import java.math.BigInteger

/** An SSH protocol violation or a message that cannot be parsed. */
class SshProtocolException(msg: String) : IOException(msg)

/** Writes the SSH wire types (RFC 4251 section 5) into a growing buffer. */
internal class Wr(capacity: Int = 256) {
    var buf = ByteArray(capacity)
        private set
    var size = 0
        private set

    private fun room(n: Int) {
        if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
    }
    fun byte(v: Int): Wr { room(1); buf[size++] = v.toByte(); return this }
    fun bool(v: Boolean): Wr = byte(if (v) 1 else 0)
    fun int(v: Int): Wr {
        room(4)
        buf[size] = (v ushr 24).toByte(); buf[size + 1] = (v ushr 16).toByte()
        buf[size + 2] = (v ushr 8).toByte(); buf[size + 3] = v.toByte()
        size += 4
        return this
    }
    fun long(v: Long): Wr = int((v ushr 32).toInt()).int(v.toInt())
    fun raw(b: ByteArray, off: Int = 0, len: Int = b.size - off): Wr {
        room(len); System.arraycopy(b, off, buf, size, len); size += len; return this
    }
    /** a length-prefixed byte string */
    fun bytes(b: ByteArray, off: Int = 0, len: Int = b.size - off): Wr = int(len).raw(b, off, len)
    fun str(s: String): Wr = bytes(s.toByteArray(Charsets.UTF_8))
    fun mpint(v: BigInteger): Wr = bytes(if (v.signum() == 0) ByteArray(0) else v.toByteArray())
    /** an mpint from an unsigned big-endian magnitude (the curve25519 shared secret) */
    fun mpintUnsigned(mag: ByteArray): Wr = mpint(BigInteger(1, mag))
    fun putInt(at: Int, v: Int) {
        buf[at] = (v ushr 24).toByte(); buf[at + 1] = (v ushr 16).toByte()
        buf[at + 2] = (v ushr 8).toByte(); buf[at + 3] = v.toByte()
    }
    fun toBytes(): ByteArray = buf.copyOf(size)
}

/** Reads the SSH wire types from [b] between [pos] and [end]; throws [SshProtocolException] past the end. */
internal class Rd(val b: ByteArray, var pos: Int = 0, val end: Int = b.size) {
    val left get() = end - pos
    private fun need(n: Int) { if (n < 0 || n > end - pos) throw SshProtocolException("truncated message") }
    fun byte(): Int { need(1); return b[pos++].toInt() and 0xff }
    fun bool(): Boolean = byte() != 0
    fun int(): Int {
        need(4)
        val v = ((b[pos].toInt() and 0xff) shl 24) or ((b[pos + 1].toInt() and 0xff) shl 16) or
            ((b[pos + 2].toInt() and 0xff) shl 8) or (b[pos + 3].toInt() and 0xff)
        pos += 4
        return v
    }
    fun uint(): Long = int().toLong() and 0xffffffffL
    fun long(): Long = (uint() shl 32) or uint()
    fun raw(n: Int): ByteArray { need(n); val r = b.copyOfRange(pos, pos + n); pos += n; return r }
    fun bytes(): ByteArray = raw(int())
    /** a byte string left in place: its offset in [b]; the length is [lastLen] */
    fun skipBytes(): Int { val n = int(); need(n); val at = pos; pos += n; lastLen = n; return at }
    var lastLen = 0
        private set
    fun str(): String = String(bytes(), Charsets.UTF_8)
    fun mpint(): BigInteger { val m = bytes(); return if (m.isEmpty()) BigInteger.ZERO else BigInteger(m) }
    fun nameList(): List<String> = str().split(',').filter { it.isNotEmpty() }
}

internal fun be32(b: ByteArray, at: Int): Int =
    ((b[at].toInt() and 0xff) shl 24) or ((b[at + 1].toInt() and 0xff) shl 16) or
        ((b[at + 2].toInt() and 0xff) shl 8) or (b[at + 3].toInt() and 0xff)

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
internal fun String.unhex(): ByteArray {
    val s = filter { !it.isWhitespace() }
    return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
