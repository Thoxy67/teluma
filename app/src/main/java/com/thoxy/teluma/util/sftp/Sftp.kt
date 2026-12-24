package com.thoxy.teluma.util.sftp

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The algorithms offered, in order of preference. The defaults are what this client implements; tests narrow them
 * to force one algorithm.
 */
data class SshAlgos(
    val kex: List<String> = listOf("curve25519-sha256", "curve25519-sha256@libssh.org", "ecdh-sha2-nistp256", "diffie-hellman-group14-sha256"),
    val hostKeys: List<String> = listOf("ssh-ed25519", "ecdsa-sha2-nistp256", "rsa-sha2-512", "rsa-sha2-256"),
    val ciphers: List<String> = listOf("aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "aes128-ctr", "aes256-ctr"),
    val macs: List<String> = listOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512-etm@openssh.com", "hmac-sha2-512"),
)

/**
 * An SFTP server and login. [privateKey] is a 32-byte Ed25519 seed ([SshKeys.generate]); when set it is tried before
 * [password]. [path] is the base folder every [SftpFs] path is relative to: absolute, or relative to the login's home
 * folder ("" = the home folder).
 *
 * [hostKey] is the trusted host key fingerprint ("SHA256:..." as OpenSSH prints it). Trust on first use: connect with
 * null, catch the [HostKeyException], show its fingerprint, and when the user accepts it, store it here and connect
 * again. A different key later throws [HostKeyException] with `changed = true`.
 */
data class SftpConfig(
    val host: String,
    val port: Int = 22,
    val user: String,
    val password: String = "",
    val privateKey: ByteArray? = null,
    val path: String = "",
    val hostKey: String? = null,
    val algos: SshAlgos = SshAlgos(),
    /** client-side re-key after this many bytes in either direction */
    val rekeyBytes: Long = 1L shl 30,
    val subsystem: String = "sftp",
) {
    override fun toString() = "SftpConfig($user@$host:$port/$path)" // never the password or the key
}

/** The server's host key is not the trusted one: unknown ([changed] false, first connection) or different ([changed] true). */
class HostKeyException(val fingerprint: String, val keyType: String, val changed: Boolean) :
    IOException(if (changed) "the host key of the server changed ($keyType $fingerprint)" else "unknown host key ($keyType $fingerprint)")

/** The server refused the login. */
class SftpAuthException(msg: String) : IOException(msg)

/** An SFTP error status ([code] as in draft-ietf-secsh-filexfer-02: 3 permission denied, 4 failure, ...). */
class SftpException(val code: Int, msg: String) : IOException(msg)

/** Ed25519 user keys: generated in the app, the public half goes into the server's ~/.ssh/authorized_keys. */
object SshKeys {
    /** a new private key: a 32-byte Ed25519 seed */
    fun generate(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    /** the 32-byte public key of [seed] */
    fun publicKey(seed: ByteArray): ByteArray = Ed25519.publicKey(seed)

    /** the authorized_keys line of [seed]: "ssh-ed25519 AAAA... comment" */
    fun publicKeyOpenSsh(seed: ByteArray, comment: String = "teluma"): String =
        "ssh-ed25519 " + Base64.getEncoder().encodeToString(ed25519Blob(publicKey(seed))) + (if (comment.isEmpty()) "" else " $comment")

    /** the OpenSSH fingerprint of [seed]'s public key ("SHA256:...") */
    fun fingerprint(seed: ByteArray): String = HostKeys.fingerprint(ed25519Blob(publicKey(seed)))

    internal fun ed25519Blob(pub: ByteArray): ByteArray = Wr(51).str("ssh-ed25519").bytes(pub).toBytes()
}

/** File attributes of SFTP v3; -1 / 0 when the server left them out. [mtime] in seconds. */
internal class SftpAttrs(val size: Long, val perm: Int, val mtime: Long) {
    val isDir get() = perm and 0xF000 == 0x4000
    val isLink get() = perm and 0xF000 == 0xA000

    companion object {
        fun parse(r: Rd): SftpAttrs {
            val flags = r.int()
            val size = if (flags and 1 != 0) r.long() else -1L
            if (flags and 2 != 0) { r.int(); r.int() }
            val perm = if (flags and 4 != 0) r.int() else 0
            var mtime = 0L
            if (flags and 8 != 0) { r.uint(); mtime = r.uint() }
            if (flags and Int.MIN_VALUE != 0) repeat(r.int()) { r.skipBytes(); r.skipBytes() }
            return SftpAttrs(size, perm, mtime)
        }
    }
}

/** One SFTP response: its [type] and the rest of the message after the request id (after the type for VERSION). */
internal class SftpResp(val type: Int, val r: Rd)

/** Cuts the SFTP byte stream of the channel into messages (uint32 length, then the message). */
internal class SftpFramer(private val onMessage: (ByteArray) -> Unit) {
    private var buf = ByteArray(1 shl 17)
    private var start = 0
    private var end = 0

    fun feed(b: ByteArray, off: Int, len: Int) {
        if (end + len > buf.size) {
            System.arraycopy(buf, start, buf, 0, end - start); end -= start; start = 0
            if (end + len > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, end + len))
        }
        System.arraycopy(b, off, buf, end, len); end += len
        while (end - start >= 4) {
            val n = be32(buf, start)
            if (n < 1 || n > MAX_MESSAGE) throw SshProtocolException("bad SFTP message length $n")
            if (end - start < 4 + n) break
            onMessage(buf.copyOfRange(start + 4, start + 4 + n))
            start += 4 + n
        }
        if (start == end) { start = 0; end = 0 }
    }

    companion object { const val MAX_MESSAGE = 1 shl 20 }
}

/**
 * The SFTP v3 protocol (draft-ietf-secsh-filexfer-02) over one [SshConnection]. Requests carry ids, so any number of
 * threads may have requests in flight; whole messages are sent under one lock.
 */
internal class SftpSession private constructor(private val conn: SshConnection) {
    private val pending = ConcurrentHashMap<Int, CompletableFuture<SftpResp>>()
    private val ids = AtomicInteger()
    private val sendLock = Any()
    private val version = CompletableFuture<SftpResp>()
    var extensions: Map<String, String> = emptyMap()
        private set
    /** the absolute base folder */
    lateinit var base: String
        private set
    val alive get() = !conn.closed
    val negotiated get() = conn.negotiated
    val kexCount get() = conn.kexCount
    val strictKex get() = conn.strict

    private val framer = SftpFramer { m ->
        val type = m[0].toInt() and 0xff
        if (type == FXP_VERSION) version.complete(SftpResp(type, Rd(m, 1)))
        else if (m.size >= 5) pending.remove(be32(m, 1))?.complete(SftpResp(type, Rd(m, 5)))
    }

    private fun init(path: String) {
        conn.onData = { b, off, n -> framer.feed(b, off, n) }
        conn.onClose = { e ->
            version.completeExceptionally(e)
            for (id in pending.keys.toList()) pending.remove(id)?.completeExceptionally(e)
        }
        synchronized(sendLock) { val w = Wr(9).int(5).byte(FXP_INIT).int(3); conn.channelWrite(w.buf, 0, w.size) }
        val v = await(version)
        val ver = v.r.int()
        if (ver < 3) throw SshProtocolException("SFTP version $ver not supported")
        val ext = HashMap<String, String>()
        while (v.r.left > 0) ext[v.r.str()] = v.r.str()
        extensions = ext
        base = realpath(path.ifEmpty { "." })
    }

    fun close() = conn.close()
    fun killSocket() = conn.killSocket()

    /** the full path of [rel] under [base] */
    fun abs(rel: String): String {
        val r = rel.trim('/')
        return when { r.isEmpty() -> base; base.endsWith("/") -> base + r; else -> "$base/$r" }
    }

    fun request(type: Int, body: Wr.() -> Unit): CompletableFuture<SftpResp> {
        val id = ids.incrementAndGet()
        val w = Wr(64).int(0).byte(type).int(id)
        w.body()
        w.putInt(0, w.size - 4)
        val f = CompletableFuture<SftpResp>()
        pending[id] = f
        try {
            synchronized(sendLock) { conn.channelWrite(w.buf, 0, w.size) }
        } catch (e: IOException) {
            pending.remove(id); throw e
        }
        return f
    }

    fun await(f: CompletableFuture<SftpResp>): SftpResp = try {
        f.get(SshConnection.READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
        val c = e.cause
        throw if (c is IOException) c else IOException(c)
    } catch (e: TimeoutException) {
        val t = SocketTimeoutException("SFTP server timed out")
        conn.close(t)
        throw t
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException()
    }

    fun call(type: Int, body: Wr.() -> Unit): SftpResp = await(request(type, body))

    /** throws for a STATUS other than OK, or another type than [want] */
    fun expect(resp: SftpResp, want: Int, path: String): SftpResp {
        if (resp.type == want) return resp
        if (resp.type == FXP_STATUS) {
            val code = resp.r.int()
            if (code == FX_OK && want == FXP_STATUS) return resp
            throw statusError(code, if (resp.r.left >= 4) resp.r.str() else "", path)
        }
        throw SshProtocolException("unexpected SFTP response ${resp.type}")
    }

    fun realpath(p: String): String {
        val r = expect(call(FXP_REALPATH) { str(p) }, FXP_NAME, p).r
        if (r.int() < 1) throw SshProtocolException("empty REALPATH answer")
        return r.str()
    }

    /** null when [p] does not exist */
    fun stat(p: String, follow: Boolean = true): SftpAttrs? {
        val resp = call(if (follow) FXP_STAT else FXP_LSTAT) { str(p) }
        if (resp.type == FXP_STATUS) {
            val r = resp.r
            val code = r.int()
            if (code == FX_NO_SUCH_FILE) return null
            throw statusError(code, if (r.left >= 4) r.str() else "", p)
        }
        return SftpAttrs.parse(expect(resp, FXP_ATTRS, p).r)
    }

    fun open(p: String, flags: Int): ByteArray =
        expect(call(FXP_OPEN) { str(p).int(flags).int(0) }, FXP_HANDLE, p).r.bytes()

    fun closeHandle(h: ByteArray, wait: Boolean = true) {
        val f = request(FXP_CLOSE) { bytes(h) }
        if (wait) expect(await(f), FXP_STATUS, "")
    }

    fun readRequest(h: ByteArray, offset: Long, len: Int) = request(FXP_READ) { bytes(h).long(offset).int(len) }

    /** bytes of a READ answer; null at the end of the file */
    fun readData(resp: SftpResp, path: String): ByteArray? {
        if (resp.type == FXP_STATUS) {
            val code = resp.r.int()
            if (code == FX_EOF) return null
            throw statusError(code, if (resp.r.left >= 4) resp.r.str() else "", path)
        }
        return expect(resp, FXP_DATA, path).r.bytes()
    }

    fun list(p: String): List<SftpName> {
        val h = expect(call(FXP_OPENDIR) { str(p) }, FXP_HANDLE, p).r.bytes()
        val out = ArrayList<SftpName>()
        try {
            var rounds = 0
            while (true) {
                if (++rounds > 20_000 || out.size > 200_000) throw IOException("$p: too many files")
                val resp = call(FXP_READDIR) { bytes(h) }
                if (resp.type == FXP_STATUS) {
                    val code = resp.r.int()
                    if (code == FX_EOF) break
                    throw statusError(code, if (resp.r.left >= 4) resp.r.str() else "", p)
                }
                out += parseNames(expect(resp, FXP_NAME, p).r)
            }
        } finally {
            try { closeHandle(h, false) } catch (_: IOException) {}
        }
        return out
    }

    fun simple(type: Int, p: String, body: Wr.() -> Unit) { expect(call(type, body), FXP_STATUS, p) }

    companion object {
        fun open(cfg: SftpConfig): SftpSession {
            val c = SshConnection.open(cfg)
            val s = SftpSession(c)
            try { s.init(cfg.path) } catch (e: IOException) { c.close(e); throw e } catch (e: RuntimeException) { c.close(); throw IOException("SFTP setup failed: ${e.message}", e) }
            return s
        }

        fun statusError(code: Int, msg: String, path: String): IOException = when (code) {
            FX_NO_SUCH_FILE -> FileNotFoundException(if (path.isEmpty()) msg else path)
            else -> SftpException(code, "${if (path.isEmpty()) "" else "$path: "}${msg.ifEmpty { "SFTP error $code" }}")
        }

        fun parseNames(r: Rd): List<SftpName> {
            val n = r.int()
            // a name takes 12 bytes at least (two lengths and the flags): a larger count is a lie
            if (n < 0 || n > r.left / 12) throw SshProtocolException("bad SFTP name count $n")
            return List(n) { SftpName(r.str(), r.str(), SftpAttrs.parse(r)) }
        }

        const val FXP_INIT = 1; const val FXP_VERSION = 2; const val FXP_OPEN = 3; const val FXP_CLOSE = 4
        const val FXP_READ = 5; const val FXP_WRITE = 6; const val FXP_LSTAT = 7; const val FXP_FSTAT = 8
        const val FXP_OPENDIR = 11; const val FXP_READDIR = 12; const val FXP_REMOVE = 13; const val FXP_MKDIR = 14
        const val FXP_RMDIR = 15; const val FXP_REALPATH = 16; const val FXP_STAT = 17; const val FXP_RENAME = 18
        const val FXP_STATUS = 101; const val FXP_HANDLE = 102; const val FXP_DATA = 103; const val FXP_NAME = 104
        const val FXP_ATTRS = 105; const val FXP_EXTENDED = 200

        const val FX_OK = 0; const val FX_EOF = 1; const val FX_NO_SUCH_FILE = 2

        const val FXF_READ = 1; const val FXF_WRITE = 2; const val FXF_APPEND = 4; const val FXF_CREAT = 8
        const val FXF_TRUNC = 0x10
    }
}

internal class SftpName(val name: String, val longName: String, val attrs: SftpAttrs)
