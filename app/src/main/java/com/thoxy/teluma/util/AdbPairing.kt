package com.thoxy.teluma.util

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * "Pair device with pairing code" (Wireless debugging, Android 11+), the way `adb pair` does it (AOSP
 * adb/pairing_auth and adb/pairing_connection): TLS 1.3 to the pairing port, the 6-digit code followed by 64 bytes
 * exported from the TLS session as SPAKE2 password ([Spake2]), the SPAKE2 key through HKDF-SHA256 into AES-128-GCM,
 * then each side sends its PeerInfo encrypted: this app's ADB public key goes to the device's trusted keys.
 * A wrong code shows as the device closing the connection, or as its PeerInfo failing to decrypt.
 */
object AdbPairing {
    val CLIENT_NAME = "adb pair client\u0000".toByteArray()
    val SERVER_NAME = "adb pair server\u0000".toByteArray()
    const val EXPORT_LABEL = "adb-label\u0000"
    const val EXPORT_SIZE = 64
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray()

    const val VERSION = 1
    const val SPAKE2_MSG = 0
    const val PEER_INFO = 1
    /** PeerInfo: a type byte, then 8191 bytes of data (zero padded) */
    const val PEER_INFO_SIZE = 8192
    const val RSA_PUB_KEY = 0
    private const val MAX_PAYLOAD = PEER_INFO_SIZE * 2

    /** the pairing code was not the one shown (or the dialog was closed meanwhile) */
    class WrongCode : IOException("wrong pairing code")

    /** RFC 5869 HKDF with HMAC-SHA256; an empty [salt] is 32 zero bytes */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal()
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(length)
    }

    /** adb's Aes128Gcm: key = HKDF(SPAKE2 key), nonce = a per-direction message counter (little-endian 64 bits, then zeros) */
    class Aead(keyMaterial: ByteArray) {
        private val key = SecretKeySpec(hkdf(keyMaterial, ByteArray(0), HKDF_INFO, 16), "AES")
        private var encSeq = 0L
        private var decSeq = 0L

        private fun nonce(seq: Long) = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array()

        fun encrypt(plain: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encSeq++)))
            doFinal(plain)
        }

        /** null when it does not decrypt (another key: the codes differed) */
        fun decrypt(sealed: ByteArray): ByteArray? = runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decSeq)))
                doFinal(sealed)
            }
        }.getOrNull()?.also { decSeq++ }
    }

    /** packet header: version, type, payload size (big-endian 32 bits) */
    fun header(type: Int, size: Int): ByteArray =
        ByteBuffer.allocate(6).put(VERSION.toByte()).put(type.toByte()).putInt(size).array()

    fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        out.write(header(type, payload.size) + payload)
        out.flush()
    }

    /** the payload of the next packet, which must be of [type] */
    fun readPacket(inp: InputStream, type: Int): ByteArray {
        val d = DataInputStream(inp)
        val h = ByteArray(6)
        d.readFully(h)
        val b = ByteBuffer.wrap(h)
        val version = b.get().toInt() and 0xff
        val t = b.get().toInt() and 0xff
        val size = b.int
        if (version < 1 || version > VERSION) throw IOException("pairing version $version")
        if (t != type) throw IOException("pairing packet $t, expected $type")
        if (size <= 0 || size > MAX_PAYLOAD) throw IOException("pairing packet of $size bytes")
        return ByteArray(size).also { d.readFully(it) }
    }

    /** PeerInfo carrying [adbKey], the public key as adb writes it ("<base64> name") */
    fun peerInfo(adbKey: ByteArray, type: Int = RSA_PUB_KEY): ByteArray {
        val p = ByteArray(PEER_INFO_SIZE)
        p[0] = type.toByte()
        adbKey.copyInto(p, 1, 0, minOf(adbKey.size, PEER_INFO_SIZE - 2)) // the last byte stays 0
        return p
    }

    /**
     * The pairing exchange over an established TLS session ([password] = code + exported key material): SPAKE2
     * messages, then the PeerInfo of each side. [client] is adb's role (this app); the server role is for tests.
     * Returns the peer's PeerInfo.
     */
    fun exchange(inp: InputStream, out: OutputStream, password: ByteArray, myInfo: ByteArray, client: Boolean = true): ByteArray {
        val spake = if (client) Spake2(true, CLIENT_NAME, SERVER_NAME, password) else Spake2(false, SERVER_NAME, CLIENT_NAME, password)
        writePacket(out, SPAKE2_MSG, spake.message)
        val their = readPacket(inp, SPAKE2_MSG)
        val aead = Aead(try { spake.finish(their) } catch (e: IllegalArgumentException) { throw IOException(e.message) })
        writePacket(out, PEER_INFO, aead.encrypt(myInfo))
        val sealed = try { readPacket(inp, PEER_INFO) } catch (e: EOFException) { throw WrongCode() } catch (e: java.net.SocketException) { throw WrongCode() }
        val info = aead.decrypt(sealed) ?: throw WrongCode()
        if (info.size != PEER_INFO_SIZE) throw IOException("PeerInfo of ${info.size} bytes")
        return info
    }

    /** port refused: the pairing dialog is closed, or its port changed */
    class NoPairing : IOException("no pairing service")

    /**
     * Pairs this app's ADB key ([Adb.Keys]) with the device, through the pairing port [port] shown under "Pair device
     * with pairing code", on [host] (this device: loopback first, then its own address).
     */
    fun pair(p: Adb.Keys, hosts: List<String>, port: Int, code: String) {
        val (priv, pub) = Adb.keyPair(p)
        val plain = hosts.firstNotNullOfOrNull { h ->
            val s = Socket()
            try { s.connect(InetSocketAddress(h, port), 3000); s } catch (e: IOException) { runCatching { s.close() }; null }
        } ?: throw NoPairing()
        plain.use { sock ->
            sock.soTimeout = 15_000
            val tls = AdbTls.wrap(sock, priv, pub)
            tls.use {
                val ekm = AdbTls.exportKeyingMaterial(tls, EXPORT_LABEL, EXPORT_SIZE)
                exchange(tls.inputStream, tls.outputStream, code.trim().toByteArray() + ekm, peerInfo(Adb.publicKey(pub)))
            }
        }
    }
}
