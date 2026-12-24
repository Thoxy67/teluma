package com.thoxy.teluma.util.smb

import com.thoxy.teluma.util.remote.RemoteEntry

/** SMB2/3 constants and the encoding of the messages this client sends and reads (MS-SMB2). */
object Smb2 {
    const val NEGOTIATE = 0; const val SESSION_SETUP = 1; const val LOGOFF = 2; const val TREE_CONNECT = 3; const val TREE_DISCONNECT = 4
    const val CREATE = 5; const val CLOSE = 6; const val READ = 8; const val WRITE = 9; const val QUERY_DIRECTORY = 0x0e; const val SET_INFO = 0x11

    const val FLAG_RESPONSE = 0x1; const val FLAG_ASYNC = 0x2; const val FLAG_SIGNED = 0x8

    const val D202 = 0x0202; const val D210 = 0x0210; const val D300 = 0x0300; const val D302 = 0x0302; const val D311 = 0x0311
    val DIALECTS = intArrayOf(D202, D210, D300, D302, D311)

    const val STATUS_SUCCESS = 0
    const val STATUS_PENDING = 0x00000103
    const val STATUS_NO_MORE_FILES = 0x80000006.toInt()
    const val STATUS_MORE_PROCESSING = 0xC0000016.toInt()
    const val STATUS_END_OF_FILE = 0xC0000011.toInt()
    const val STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034.toInt()
    const val STATUS_OBJECT_NAME_COLLISION = 0xC0000035.toInt()
    const val STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003A.toInt()
    const val STATUS_LOGON_FAILURE = 0xC000006D.toInt()
    const val STATUS_ACCESS_DENIED = 0xC0000022.toInt()
    const val STATUS_BAD_NETWORK_NAME = 0xC00000CC.toInt()
    const val STATUS_NETWORK_SESSION_EXPIRED = 0xC000035C.toInt()
    const val STATUS_USER_SESSION_DELETED = 0xC0000203.toInt()

    const val SESSION_GUEST = 0x1; const val SESSION_NULL = 0x2; const val SESSION_ENCRYPT = 0x4
    const val SHARE_ENCRYPT = 0x8000

    const val CAP_LARGE_MTU = 0x4; const val CAP_ENCRYPTION = 0x40

    const val CIPHER_CCM = 1; const val CIPHER_GCM = 2

    // access, dispositions and options of CREATE
    const val ACCESS_READ = 0x00120089; const val ACCESS_RW = 0x0012019F; const val ACCESS_LIST = 0x00100081
    const val ACCESS_ATTR = 0x00100080; const val ACCESS_DELETE = 0x00110080
    const val OPEN = 1; const val CREATE_NEW = 2; const val OPEN_IF = 3; const val OVERWRITE_IF = 5
    const val OPT_DIRECTORY = 0x1; const val OPT_NON_DIRECTORY = 0x40; const val OPT_DELETE_ON_CLOSE = 0x1000
    const val ATTR_DIRECTORY = 0x10; const val ATTR_HIDDEN = 0x2

    const val HEADER = 64

    /** an SMB2 header with room for [body] (the body fixed part and buffer), little-endian */
    internal fun header(cmd: Int, mid: Long, sessionId: Long, treeId: Int, charge: Int, creditRequest: Int): Le {
        val b = Le()
        b.bytes(byteArrayOf(0xfe.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte()))
        b.i16(64); b.i16(charge); b.i32(0); b.i16(cmd); b.i16(creditRequest); b.i32(0); b.i32(0)
        b.i64(mid); b.i32(0xfeff); b.i32(treeId); b.i64(sessionId); b.zeros(16)
        return b
    }

    /** a received message (header fields read out) */
    class Msg(val raw: ByteArray) {
        val status get() = le32(raw, 8)
        val cmd get() = le16(raw, 12)
        val credits get() = le16(raw, 14)
        val flags get() = le32(raw, 16)
        val mid get() = le64(raw, 24)
        val treeId get() = le32(raw, 36)
        val sessionId get() = le64(raw, 40)
        fun u16(o: Int) = le16(raw, HEADER + o)
        fun u32(o: Int) = le32(raw, HEADER + o)
        fun u64(o: Int) = le64(raw, HEADER + o)
        /** bytes at an offset counted from the start of the header */
        fun slice(off: Int, len: Int): ByteArray = if (len <= 0) ByteArray(0) else raw.copyOfRange(off, minOf(raw.size, off + len))
    }

    /** the signature of [msg] (its signature field zeroed): HMAC-SHA256 truncated for 2.x, AES-CMAC for 3.x */
    fun signature(dialect: Int, key: ByteArray, msg: ByteArray): ByteArray =
        if (dialect >= D300) SmbCrypto.cmac(key, msg) else SmbCrypto.hmacSha256(key, msg).copyOf(16)

    fun utf16(s: String) = s.toByteArray(Charsets.UTF_16LE)

    /** SMB path of [path] ("a/b" -> "a\b") */
    fun smbPath(path: String) = path.trim('/').replace('/', '\\')

    /** 100 ns ticks since 1601 -> ms since 1970 */
    fun toMillis(ft: Long) = if (ft == 0L) 0L else ft / 10000 - 11644473600000L

    /**
     * The entries of a FileDirectoryInformation (class 1) buffer: name, folder flag, size, last write time.
     * "." and ".." are left out.
     */
    fun parseDirectory(buf: ByteArray, off: Int, len: Int): List<RemoteEntry> {
        val out = ArrayList<RemoteEntry>()
        var p = off
        // the numbers are the server's: nothing outside the answer is read, and it only goes forward
        val end = minOf(off.toLong() + len, buf.size.toLong()).toInt()
        while (p + 64 <= end) {
            val next = le32(buf, p)
            val nameLen = le32(buf, p + 60)
            if (nameLen < 0 || nameLen > end - p - 64) break
            val name = String(buf, p + 64, nameLen, Charsets.UTF_16LE)
            val attrs = le32(buf, p + 56)
            if (name != "." && name != "..")
                out += RemoteEntry(name, attrs and ATTR_DIRECTORY != 0, le64(buf, p + 40), toMillis(le64(buf, p + 24)))
            if (next < 64 || next > end - p) break
            p += next
        }
        return out
    }

    fun statusName(s: Int): String = when (s) {
        STATUS_LOGON_FAILURE -> "logon failure"
        STATUS_ACCESS_DENIED -> "access denied"
        STATUS_BAD_NETWORK_NAME -> "no such share"
        STATUS_OBJECT_NAME_NOT_FOUND, STATUS_OBJECT_PATH_NOT_FOUND -> "not found"
        STATUS_OBJECT_NAME_COLLISION -> "already exists"
        else -> "0x%08X".format(s)
    }
}

/** An error status of the server ([status], an NTSTATUS) */
class SmbException(val status: Int, what: String) : java.io.IOException("$what: ${Smb2.statusName(status)}")
