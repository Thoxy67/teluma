package com.thoxy.teluma.data

import android.content.Context
import android.content.SharedPreferences
import com.thoxy.teluma.App
import java.util.Base64

/**
 * What proves who this device is: the linked devices' group code and keys, the key the TV's debugging trusts. Kept in a
 * preference file of its own ("teluma_secret"), encrypted with a key of the Android Keystore, apart from the settings
 * and outside every backup ([com.thoxy.teluma.feature.Backup]).
 */
object Secrets {
    private const val FILE = "teluma_secret"

    private val store by lazy {
        SecretStore(PrefsKv(App.app.getSharedPreferences(FILE, Context.MODE_PRIVATE)),
            PrefsKv(App.app.getSharedPreferences("teluma", Context.MODE_PRIVATE)), RescueFile(java.io.File(App.app.noBackupFilesDir, "group"))) { KeystoreBox.make() }
    }

    /** the secret [k] ("": none) */
    fun text(k: String): String = store.text(k)
    fun setText(k: String, v: String) = store.setText(k, v)

    /** there is a secret [k], without opening it (the Keystore takes a moment on a small box) */
    fun has(k: String): Boolean = store.has(k)

    private class PrefsKv(private val p: SharedPreferences) : SecretStore.Kv {
        override fun get(k: String): String? = p.getString(k, null)
        // commit: a secret is on disk before its older copy goes
        @android.annotation.SuppressLint("ApplySharedPref")
        override fun put(k: String, v: String?): Boolean = p.edit().apply { if (v == null) remove(k) else putString(k, v) }.commit()
    }

    /** the one value [SecretStore.RESCUED] names, in a file no backup takes */
    private class RescueFile(private val f: java.io.File) : SecretStore.Kv {
        override fun get(k: String): String? = runCatching { f.takeIf { it.exists() }?.readText() }.getOrNull()
        override fun put(k: String, v: String?): Boolean = runCatching { if (v == null) !f.exists() || f.delete() else { f.writeText(v); true } }.getOrDefault(false)
    }

    /** AES-GCM with a key that never leaves the Keystore. */
    private class KeystoreBox(private val key: javax.crypto.SecretKey) : SecretStore.Box {
        override fun seal(v: ByteArray): ByteArray = javax.crypto.Cipher.getInstance(ALG).run { init(javax.crypto.Cipher.ENCRYPT_MODE, key); byteArrayOf(iv.size.toByte()) + iv + doFinal(v) }
        override fun open(v: ByteArray): ByteArray = javax.crypto.Cipher.getInstance(ALG).run {
            val n = v[0].toInt()
            init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, v, 1, n))
            doFinal(v, 1 + n, v.size - 1 - n)
        }

        companion object {
            private const val ALG = "AES/GCM/NoPadding"
            private const val ALIAS = "teluma_secrets"

            fun make(): SecretStore.Box {
                val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                (ks.getKey(ALIAS, null) as? javax.crypto.SecretKey)?.let { return KeystoreBox(it) }
                val spec = android.security.keystore.KeyGenParameterSpec.Builder(ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
                return KeystoreBox(javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey())
            }
        }
    }
}

/**
 * The rules of [Secrets], without Android (SecretsTest).
 *
 * - A secret still among the settings ([old], versions before 1.3) moves here the first time it is read: written, read
 *   back and opened, and only then removed there.
 * - A Keystore that does not work (some boxes ship a broken one) leaves the secret as it is, unencrypted, in this file.
 * - A Keystore that worked and no longer opens what it sealed (a firmware update may lose its keys): the group's code
 *   has a second copy ([RESCUED], [rescue]). A device that forgot its group would open streams nobody counts: past the
 *   provider's limit. The keys have none: they are made again.
 */
internal class SecretStore(private val file: Kv, private val old: Kv, private val rescue: Kv, private val makeBox: () -> Box) {
    interface Kv {
        fun get(k: String): String?
        /** null removes; false when it is not on disk */
        fun put(k: String, v: String?): Boolean
    }
    interface Box { fun seal(v: ByteArray): ByteArray; fun open(v: ByteArray): ByteArray }

    private val cache = HashMap<String, String>()
    private var box: Box? = null

    /** the Keystore's key; tried again each time it failed (it may not answer yet right after the boot) */
    private fun box(): Box? = box ?: runCatching { makeBox() }.getOrNull()?.also { box = it }

    @Synchronized fun text(k: String): String = cache[k] ?: load(k).also { cache[k] = it }

    @Synchronized fun has(k: String): Boolean = cache[k]?.isNotEmpty() ?: (!file.get(k).isNullOrEmpty() || !old.get(k).isNullOrBlank())

    @Synchronized fun setText(k: String, v: String) {
        cache[k] = v
        if (v.isBlank()) { file.put(k, null); if (k == RESCUED) rescue.put(k, null); old.put(k, null) }
        else if (write(k, v)) old.put(k, null)
        // nowhere else to keep it: as before
        else old.put(k, v)
    }

    private fun load(k: String): String {
        val kept = file.get(k)
        if (kept.isNullOrEmpty()) {
            val v = old.get(k)?.ifBlank { null } ?: return ""
            if (write(k, v)) old.put(k, null)
            return v
        }
        if (kept.startsWith(PLAIN)) return kept.substring(PLAIN.length)
        open(kept)?.let { return it }
        // (a value written while its file could not be)
        val v = (if (k == RESCUED) rescue.get(k) else null)?.ifBlank { null } ?: old.get(k)?.ifBlank { null } ?: return ""
        write(k, v)
        return v
    }

    /** What the Keystore sealed, asked for a few times: its service may be busy or restarting. */
    private fun open(kept: String): String? {
        val data = runCatching { Base64.getDecoder().decode(kept.substring(SEALED.length)) }.getOrNull() ?: return null
        repeat(TRIES) { i ->
            if (i > 0) { box = null; Thread.sleep(50) }
            runCatching { box()?.open(data)?.let { return String(it, Charsets.UTF_8) } }
        }
        return null
    }

    /** [v] on disk, in a form that was read back; false: it is not */
    private fun write(k: String, v: String): Boolean {
        val sealed = runCatching {
            val b = box() ?: return@runCatching null
            val s = b.seal(v.toByteArray(Charsets.UTF_8))
            if (String(b.open(s), Charsets.UTF_8) == v) SEALED + Base64.getEncoder().encodeToString(s) else null
        }.getOrNull()
        // the second copy first: once the sealed one is alone, it must be there
        if (k == RESCUED) rescue.put(k, if (sealed == null) null else v)
        val text = if (sealed != null && (k != RESCUED || rescue.get(k) == v)) sealed else PLAIN + v
        return file.put(k, text) && file.get(k) == text
    }

    companion object {
        const val RESCUED = "link_code"
        private const val SEALED = "1:"
        private const val PLAIN = "0:"
        private const val TRIES = 3
    }
}
