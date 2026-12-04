package com.thoxy.teluma.util

import android.annotation.SuppressLint
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLS as Wireless debugging wants it (Android 11+): TLS 1.3 only, the client showing a self-signed certificate of
 * its ADB RSA key (that key is what the device trusts once paired), the device's own certificate taken as it is
 * (adb does not check it either: pairing proves the code, the connection proves the paired key).
 */
object AdbTls {
    // ---- a minimal DER writer, enough for one self-signed X.509 certificate

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = body.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun oid(vararg arcs: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (a in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var v = a
            do { groups.add((v and 0x7f).toInt()); v = v shr 7 } while (v > 0)
            for (i in groups.indices.reversed()) out.write(groups[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }
    private fun time(d: Date) = tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d).toByteArray())
    private fun name(cn: String) = seq(tlv(0x31, seq(oid(2, 5, 4, 3), tlv(0x0c, cn.toByteArray()))))

    /** A self-signed X.509 v3 certificate (SHA256withRSA) for [pub], signed with [priv]. */
    fun certificate(priv: PrivateKey, pub: RSAPublicKey, cn: String = "teluma"): X509Certificate {
        val alg = seq(oid(1, 2, 840, 113549, 1, 1, 11), byteArrayOf(0x05, 0x00))
        val now = System.currentTimeMillis()
        val tbs = seq(
            tlv(0xa0, int(BigInteger.valueOf(2))), // v3
            int(BigInteger(63, SecureRandom()).add(BigInteger.ONE)),
            alg,
            name(cn),
            // UTCTime holds years up to 2049
            seq(time(Date(now - 86_400_000L)), time(Date(minOf(now + 20 * 365 * 86_400_000L, 2524607999000L)))),
            name(cn),
            pub.encoded, // SubjectPublicKeyInfo, already DER
        )
        val sig = Signature.getInstance("SHA256withRSA").run { initSign(priv); update(tbs); sign() }
        val der = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }

    private class Keys(private val priv: PrivateKey, private val cert: X509Certificate) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = priv
    }

    private const val ALIAS = "adb"

    /** the device's certificate is self-signed and unknown: pairing (SPAKE2) and the paired key are what is checked */
    @SuppressLint("CustomX509TrustManager")
    private object AnyCert : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    @Volatile private var cached: Pair<RSAPublicKey, X509Certificate>? = null

    /** TLS 1.3 client over [sock] (already connected), shaking hands at once; closing it closes [sock]. */
    // the callers check the Android version themselves; @RequiresApi is androidx.annotation's, which this app does not carry
    @android.annotation.SuppressLint("UseRequiresApi")
    @android.annotation.TargetApi(29)
    fun wrap(sock: Socket, priv: PrivateKey, pub: RSAPublicKey): SSLSocket {
        val cert = cached?.takeIf { it.first == pub }?.second ?: certificate(priv, pub).also { cached = pub to it }
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(arrayOf(Keys(priv, cert)), arrayOf(AnyCert), null)
        val s = ctx.socketFactory.createSocket(sock, sock.inetAddress.hostAddress, sock.port, true) as SSLSocket
        s.useClientMode = true
        s.enabledProtocols = arrayOf("TLSv1.3")
        s.startHandshake()
        return s
    }

    /**
     * RFC 5705 keying material of the session: the public call from Android 12; on Android 11, Conscrypt's own method
     * of the socket (best effort: the system may refuse the reflection).
     */
    fun exportKeyingMaterial(s: SSLSocket, label: String, length: Int): ByteArray =
        (if (android.os.Build.VERSION.SDK_INT >= 31) android.net.ssl.SSLSockets.exportKeyingMaterial(s, label, null, length)
        else runCatching {
            s.javaClass.getMethod("exportKeyingMaterial", String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType)
                .invoke(s, label, null, length) as? ByteArray
        }.getOrNull()) ?: throw java.io.IOException("no TLS keying material on this Android version")
}
