package com.thoxy.teluma.util

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/**
 * What only the system may change (Private DNS), done the way `adb` does: a connection to this device's own
 * network debugging port (127.0.0.1:5555). The first time, the device asks "Allow debugging?" for this app's key.
 * Minimal ADB protocol, no library.
 *
 * Ported from TV Launcher (same author), MIT License, Copyright (c) 2026 Thoxy.
 */
object Adb {
    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val CLSE = 0x45534c43
    private const val WRTE = 0x45545257
    /** Wireless debugging (Android 11+): the device answers CNXN with STLS, the session goes on inside TLS 1.3 */
    private const val STLS = 0x534c5453
    private const val STLS_VERSION = 0x01000000
    private val SHA1_PREFIX = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

    class NotEnabled : IOException("adb off")

    // reasons, turned into the user's language by PrivateDns
    const val NOT_ACCEPTED = "not accepted"
    const val REFUSED = "refused"
    const val NO_ANSWER = "no answer"
    const val CANCELLED = "cancelled"
    /** TLS port: the device does not know this app's key (never paired, or "Forget" / revoked since) */
    const val NOT_PAIRED = "not paired"

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)

    /** what the connection keeps between runs: the key pair, the port that answered, whether the key was accepted */
    interface Keys {
        var adbKey: String
        var adbPort: Int
        var adbTrusted: Boolean
    }

    /** this app's ADB key pair, made once and kept in [p] (the same for network debugging and Wireless debugging) */
    fun keyPair(p: Keys): Pair<PrivateKey, RSAPublicKey> {
        val kf = KeyFactory.getInstance("RSA")
        val saved = p.adbKey.split(' ')
        if (saved.size == 2) runCatching {
            return kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(saved[0], Base64.DEFAULT))) to
                kf.generatePublic(X509EncodedKeySpec(Base64.decode(saved[1], Base64.DEFAULT))) as RSAPublicKey
        }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        p.adbKey = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP) + " " +
            Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)
        return kp.private to kp.public as RSAPublicKey
    }

    /** The public key in Android's own format (what ~/.android/adbkey.pub holds). */
    fun publicKey(pub: RSAPublicKey): ByteArray {
        val n = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(64)
        b.putInt(r32.subtract(n.mod(r32).modInverse(r32)).toInt())
        val words = { v: BigInteger -> for (i in 0 until 64) b.putInt(v.shiftRight(32 * i).mod(r32).toInt()) }
        words(n)
        words(BigInteger.ONE.shiftLeft(4096).mod(n))
        b.putInt(pub.publicExponent.toInt())
        return (java.util.Base64.getEncoder().encodeToString(b.array()) + " teluma@tv\u0000").toByteArray()
    }

    private fun send(out: java.io.OutputStream, cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(cmd.inv())
        out.write(h.array())
        out.write(data)
        out.flush()
    }

    private fun read(inp: DataInputStream): Msg {
        val h = ByteArray(24)
        inp.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        if (len < 0 || len > 1024 * 1024) throw IOException("bad ADB packet")
        val data = ByteArray(len)
        inp.readFully(data)
        return Msg(cmd, a0, a1, data)
    }

    /** The connection in use: a new attempt closes it, so Android can show its prompt again. */
    @Volatile private var current: Socket? = null

    fun cancel() { runCatching { current?.close() } }

    /**
     * Runs [service] ("shell:...", "reboot:") and returns its output. [onPrompt] is called (on this thread)
     * when the TV shows "Allow debugging?"; then up to 60 s are left to accept it.
     */
    fun run(p: Keys, service: String, onPrompt: () -> Unit = {}): String =
        session(p, onPrompt, allowPrompt = true) { inp, out, _ -> exchange(inp, out, service, null) }

    /** Like [run], never showing "Allow debugging?" (background jobs: fails if the key is not accepted yet). */
    fun runQuiet(p: Keys, service: String): String =
        session(p, {}, allowPrompt = false) { inp, out, _ -> exchange(inp, out, service, null) }

    /**
     * Like [run], over Wireless debugging's TLS port [port] (Android 11+) on this device ([hosts]: loopback first, then
     * its own addresses). The key must have been paired ([AdbPairing]); else fails with [NOT_PAIRED].
     */
    fun runTls(p: Keys, hosts: List<String>, port: Int, service: String): String =
        session(p, {}, allowPrompt = false, connect = {
            hosts.firstNotNullOfOrNull { open(it, port, 2000) } ?: throw IOException(REFUSED)
        }) { inp, out, _ -> exchange(inp, out, service, null) }

    private fun <T> session(p: Keys, onPrompt: () -> Unit, allowPrompt: Boolean, connect: () -> Socket = { connect(p) },
                            block: (DataInputStream, java.io.OutputStream, Int) -> T): T {
        val (priv, pub) = keyPair(p)
        // one session at a time: a new attempt from the user replaces a pending prompt (so Android shows it
        // again); background jobs (update, Home button) wait their turn instead of cutting anything off
        if (allowPrompt) cancel()
        if (!lock.tryLock(90, java.util.concurrent.TimeUnit.SECONDS)) throw IOException(NO_ANSWER)
        var s: Socket? = null
        try {
            val sock = connect()
            s = sock
            current = sock
            sock.soTimeout = 10_000
            sock.tcpNoDelay = true
            var out = sock.getOutputStream()
            var inp = DataInputStream(sock.getInputStream().buffered())
            var tls = false
            send(out, CNXN, 0x01000001, 256 * 1024, "host::\u0000".toByteArray())
            var signed = false
            var max = 4096
            while (true) {
                val m = try { read(inp) } catch (e: SocketTimeoutException) {
                    throw IOException(if (tls) NOT_PAIRED else if (signed) NOT_ACCEPTED else NO_ANSWER)
                } catch (e: IOException) {
                    // over TLS, a key the device does not know ends the handshake or the session at once
                    throw IOException(if (sock.isClosed && !tls) CANCELLED else if (tls) NOT_PAIRED else REFUSED)
                }
                when (m.cmd) {
                    CNXN -> { max = m.a1.coerceIn(4096, 256 * 1024); break }
                    STLS -> {
                        if (tls || android.os.Build.VERSION.SDK_INT < 29) throw IOException(REFUSED)
                        send(out, STLS, STLS_VERSION, 0)
                        val t = try { AdbTls.wrap(sock, priv, pub) } catch (e: IOException) { throw IOException(NOT_PAIRED) }
                        tls = true
                        out = t.outputStream
                        inp = DataInputStream(t.inputStream.buffered())
                    }
                    AUTH -> if (m.a0 == 1) {
                        if (!signed) {
                            val c = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, priv) }
                            send(out, AUTH, 2, 0, c.doFinal(SHA1_PREFIX + m.data))
                            signed = true
                        } else {
                            // a background job never asks: the TV no longer knows this key (authorizations revoked)
                            if (!allowPrompt) { p.adbTrusted = false; throw IOException(NOT_ACCEPTED) }
                            send(out, AUTH, 3, 0, publicKey(pub))
                            sock.soTimeout = 60_000
                            onPrompt()
                        }
                    }
                    else -> Unit
                }
            }
            p.adbTrusted = true
            sock.soTimeout = 60_000
            return block(inp, out, max)
        } finally {
            runCatching { s?.close() }
            if (current === s) current = null
            lock.unlock()
        }
    }

    private val lock = java.util.concurrent.locks.ReentrantLock()

    /** The ports this TV says its network debugging listens on (system properties any app may read). */
    private fun systemPorts(): List<Int> = listOf("service.adb.tcp.port", "persist.adb.tcp.port").mapNotNull { prop ->
        runCatching {
            val pr = Runtime.getRuntime().exec(arrayOf("getprop", prop))
            pr.inputStream.bufferedReader().use { it.readText() }.trim().toIntOrNull().also { pr.destroy() }
        }.getOrNull()?.takeIf { it in 1..65535 }
    }

    private fun open(port: Int): Socket? = open("127.0.0.1", port, 1500)

    /** Whether [port] on this device is Wireless debugging's: it answers CNXN with STLS (a quick probe, no TLS). */
    fun isTlsPort(port: Int): Boolean = open("127.0.0.1", port, 300)?.use { s ->
        runCatching {
            s.soTimeout = 800
            send(s.getOutputStream(), CNXN, 0x01000001, 256 * 1024, "host::\u0000".toByteArray())
            read(DataInputStream(s.getInputStream())).cmd == STLS
        }.getOrDefault(false)
    } ?: false

    private fun open(host: String, port: Int, ms: Int): Socket? {
        val s = Socket()
        return try { s.connect(InetSocketAddress(host, port), ms); s } catch (e: IOException) { runCatching { s.close() }; null }
    }

    /**
     * A connection to the debugging port: the one in the settings, else the one the TV reports or 5555
     * (then remembered). When nothing answers and Android lets this app change system settings, debugging
     * is switched back on and tried once more.
     */
    private fun connect(p: Keys): Socket {
        fun any(): Socket? {
            open(p.adbPort)?.let { return it }
            for (port in (systemPorts() + 5555).distinct().filter { it != p.adbPort }) open(port)?.let { p.adbPort = port; return it }
            return null
        }
        any()?.let { return it }
        if (!com.thoxy.teluma.feature.PrivateDns.wakeDebugging()) throw NotEnabled()
        Thread.sleep(1500)
        return any() ?: throw NotEnabled()
    }

    /** Opens [service], sends [upload] (one WRTE per OKAY), collects the output until the stream closes. */
    private fun exchange(inp: DataInputStream, out: java.io.OutputStream, service: String, upload: java.io.File?, max: Int = 4096): String {
        send(out, OPEN, 1, 0, (service + "\u0000").toByteArray())
        val text = ByteArrayOutputStream()
        var remote = 0
        val src = upload?.inputStream()
        val buf = ByteArray(max)
        try {
            while (true) {
                val m = try { read(inp) } catch (e: IOException) { break } // reboot drops the connection
                when (m.cmd) {
                    OKAY -> {
                        remote = m.a0
                        if (src != null) {
                            val n = src.read(buf)
                            if (n > 0) send(out, WRTE, 1, remote, buf.copyOf(n))
                        }
                    }
                    WRTE -> { text.write(m.data); send(out, OKAY, 1, m.a0) }
                    CLSE -> { runCatching { send(out, CLSE, 1, m.a0) }; break }
                    else -> Unit
                }
            }
        } finally {
            src?.close()
        }
        return text.toString("UTF-8").trim()
    }
}
