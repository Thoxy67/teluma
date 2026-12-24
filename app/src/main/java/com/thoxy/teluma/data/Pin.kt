package com.thoxy.teluma.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The parental PIN as it is stored: "pbkdf2:<rounds>:<salt>:<hash>", never the digits (they would be read in a backup).
 * Four digits can still be tried one by one by who has the file: this hides the code, it does not protect a secret.
 */
object Pin {
    private const val PREFIX = "pbkdf2:"
    private const val ROUNDS = 10_000

    /** [v] ready to be stored: the digits hashed; what is hashed already, or empty (no PIN), as it is */
    fun stored(v: String): String {
        if (v.isEmpty() || v.startsWith(PREFIX)) return v
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val b = Base64.getEncoder()
        return PREFIX + ROUNDS + ":" + b.encodeToString(salt) + ":" + b.encodeToString(hash(v, salt, ROUNDS))
    }

    /** Whether [typed] is the PIN kept as [stored] (one still in clear, from before, is compared as it is). */
    fun matches(stored: String, typed: String): Boolean {
        if (stored.isEmpty()) return false
        if (!stored.startsWith(PREFIX)) return stored == typed
        val (rounds, salt, kept) = stored.removePrefix(PREFIX).split(':').takeIf { it.size == 3 } ?: return false
        return try {
            val d = Base64.getDecoder()
            MessageDigest.isEqual(hash(typed, d.decode(salt), rounds.toInt()), d.decode(kept))
        } catch (_: IllegalArgumentException) { false }
    }

    private fun hash(pin: String, salt: ByteArray, rounds: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(pin.toCharArray(), salt, rounds, 256)).encoded
}
