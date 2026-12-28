package com.thoxy.teluma.player

import android.content.Context
import com.thoxy.teluma.App
import com.thoxy.teluma.feature.Journal
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * The certificate authorities this device trusts (the system's, and those the user added), as the one PEM file mpv
 * wants (tls-ca-file): its TLS (mbedTLS inside ffmpeg) knows nothing of Android's store. Written into the app's files,
 * and again when the store changed or the file is old.
 */
object CaBundle {
    private const val MAX_AGE_MS = 7 * 86_400_000L
    /** the store is looked at again after this long, for an authority added or removed meanwhile */
    private const val CHECK_MS = 10 * 60_000L

    @Volatile private var path: String? = null
    private var checkedAt = 0L
    /** the user added authorities of their own: mpv takes them, ExoPlayer (Android's rule for apps) does not */
    @Volatile var ofUser = false; private set

    /** Settings > Playback: mpv plays a stream whatever its certificate says */
    var acceptAny: Boolean
        get() = App.prefs.b("mpv_any_cert", false)
        set(v) = App.prefs.setB("mpv_any_cert", v)

    /** Sets [ofUser] without mpv: ExoPlayer may meet such an authority first. Not on the main thread. */
    fun look() { try { ofUser = KeyStore.getInstance("AndroidCAStore").apply { load(null) }.aliases().toList().any { it.startsWith("user:") } } catch (_: Exception) {} }

    /** The file, made first when needed (up to a few hundred ms: never on the main thread); null when it cannot be made. */
    @Synchronized fun file(ctx: Context): String? {
        val now = android.os.SystemClock.elapsedRealtime()
        path?.let { if (now - checkedAt < CHECK_MS) return it }
        val f = File(ctx.filesDir, "ca.pem")
        try {
            val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val names = store.aliases().toList().sorted()
            ofUser = names.any { it.startsWith("user:") }
            val mark = mark(names)
            val age = System.currentTimeMillis() - f.lastModified()
            if (!f.isFile || age !in 0..MAX_AGE_MS || f.bufferedReader().use { it.readLine() } != mark) {
                val tmp = File(ctx.filesDir, "ca.pem.tmp")
                var n = 0
                tmp.bufferedWriter().use { w ->
                    w.write(mark); w.write("\n")
                    for (a in names) {
                        val c = try { store.getCertificate(a) as? X509Certificate } catch (_: Exception) { null } ?: continue
                        if (!readable(c)) continue
                        w.write(pem(c.encoded)); n++
                    }
                }
                if (n == 0) throw IllegalStateException("no authority in the store")
                if (!tmp.renameTo(f)) throw java.io.IOException("not written")
            }
            checkedAt = now; path = f.path
        } catch (e: Exception) {
            Journal.add("player", "certificate authorities: $e")
            // the file of before still serves
            if (path == null && f.length() > 100) path = f.path
        }
        return path
    }

    /** first line of the file (text outside the certificates is skipped by its readers): which authorities it was made of */
    internal fun mark(names: List<String>): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(names.joinToString("\n").toByteArray())
        return "# 1 ${names.size} " + d.joinToString("") { "%02x".format(it) }
    }

    internal fun pem(der: ByteArray): String =
        "-----BEGIN CERTIFICATE-----\n" + java.util.Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(der) + "\n-----END CERTIFICATE-----\n"

    /** RSA with MD5 to SHA-512, ECDSA with SHA-1 to SHA-512 */
    private val SIGNED = Regex("1\\.2\\.840\\.113549\\.1\\.1\\.(4|5|11|12|13|14)|1\\.2\\.840\\.10045\\.4\\.(1|3\\.[1-4])")
    /** critical extensions mbedTLS reads: basic constraints, key usage, extended key usage, other names, Netscape's type */
    private val KNOWN = setOf("2.5.29.19", "2.5.29.15", "2.5.29.37", "2.5.29.17", "2.16.840.1.113730.1.1")

    /**
     * mbedTLS can read [c]. ffmpeg refuses the whole file for one certificate it cannot parse, and every stream with it:
     * those with a key, a signature or a critical extension it does not know are left out.
     */
    internal fun readable(c: X509Certificate): Boolean =
        c.publicKey.algorithm.uppercase().let { it == "RSA" || it == "EC" || it == "ECDSA" } && SIGNED.matches(c.sigAlgOID) && c.criticalExtensionOIDs.orEmpty().all { it in KNOWN }

    /** ffmpeg says that a certificate was refused (or that there was nothing to check it with) */
    internal fun refused(log: String): Boolean = REFUSED.containsMatchIn(log)
    private val REFUSED = Regex("Certificate verification failed|mbedtls_ssl_get_verify_result reported|crt_parse_file for CA cert returned|handshake returned -0x(2700|7680)\\b", RegexOption.IGNORE_CASE)
}
