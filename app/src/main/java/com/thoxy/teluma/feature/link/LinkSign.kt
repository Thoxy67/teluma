package com.thoxy.teluma.feature.link

import java.util.Base64

/**
 * This device's own signing key (LINK-09): every message it sends the group is signed with it inside the sealed
 * envelope, and the others check it against the key they pinned when they approved this device ([LinkRights]). The
 * group's code alone (which every device of the group holds) no longer makes a message of another device.
 *
 * ECDSA over P-256 (`SHA256withECDSA`): in Android's own providers on every version (Ed25519 only from API 33), native,
 * well under a millisecond a signature, against the Kotlin secp256k1 of the relays' keys that takes two scalar
 * multiplications a check. Kept as `link_dk` (the private key PKCS#8 and the public point, base64), made once, kept
 * across groups: it is the device's, like its id.
 */
internal class DeviceKey private constructor(private val private: java.security.PrivateKey, val public: ByteArray) {
    /** the public point as it goes on the wire (`dk`): base64 of the uncompressed point */
    val said: String = Base64.getEncoder().encodeToString(public)

    fun sign(data: ByteArray): ByteArray = java.security.Signature.getInstance(ALG).run { initSign(private); update(data); sign() }

    /** `pkcs8:public`, both base64 */
    fun write(): String = Base64.getEncoder().encodeToString(private.encoded) + ":" + said

    companion object {
        const val ALG = "SHA256withECDSA"

        fun create(): DeviceKey {
            val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            return DeviceKey(pair.private, JoinKeys.encode((pair.public as java.security.interfaces.ECPublicKey).w))
        }

        /** a key [write] wrote, null when it cannot be read */
        fun read(text: String): DeviceKey? = runCatching {
            val (a, b) = text.split(':').takeIf { it.size == 2 } ?: return null
            val priv = java.security.KeyFactory.getInstance("EC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(Base64.getDecoder().decode(a)))
            val pub = Base64.getDecoder().decode(b)
            JoinKeys.decode(pub)
            DeviceKey(priv, pub)
        }.getOrNull()
    }
}

/**
 * The signature of a message, inside the sealed text: the frame's JSON `T` becomes `T` without its last `}`, then
 * `,"sg":"<base64>"}` (any JSON reader, an older device's too, reads it as one more field). The signature covers `T`
 * exactly as sent: no canonical form to agree on, the receiver cuts the field back off ([split]) and reads `T` alone.
 */
internal object LinkSig {
    /** what a message is filled up to, by steps */
    const val STEP = 1024

    /**
     * [frame] made longer (one more field, which nobody reads) up to a whole number of [STEP] bytes: from its size, the
     * server cannot tell a remote's key from a pause or from what is watched.
     */
    fun filled(frame: String): String {
        val n = frame.toByteArray(Charsets.UTF_8).size + 7
        return frame.dropLast(1) + ",\"z\":\"" + "0".repeat((STEP - n % STEP) % STEP) + "\"}"
    }

    private const val FIELD = ",\"sg\":\""
    private val PREFIX = "teluma-link-sig1\n".toByteArray(Charsets.UTF_8)

    private fun data(frame: String) = PREFIX + frame.toByteArray(Charsets.UTF_8)

    /** [frame] signed with [key] */
    fun sign(frame: String, key: DeviceKey): String {
        require(frame.endsWith("}"))
        return frame.dropLast(1) + FIELD + Base64.getEncoder().encodeToString(key.sign(data(frame))) + "\"}"
    }

    /** The frame as signed, and its signature (null: none, the text as it came). */
    fun split(text: String): Pair<String, ByteArray?> {
        if (!text.endsWith("\"}")) return text to null
        val i = text.lastIndexOf(FIELD)
        if (i <= 0) return text to null
        val b64 = text.substring(i + FIELD.length, text.length - 2)
        if (b64.isEmpty() || b64.length > 200 || !b64.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }) return text to null
        val sig = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return text to null
        return text.substring(0, i) + "}" to sig
    }

    /** [sig] is [data] signed by the key [said] (a record of the group's: its priorities) */
    fun verifyData(said: String, data: ByteArray, sig: ByteArray): Boolean = runCatching {
        val pub = JoinKeys.decode(Base64.getDecoder().decode(said))
        java.security.Signature.getInstance(DeviceKey.ALG).run { initVerify(pub); update(data); verify(sig) }
    }.getOrDefault(false)

    /** [sig] is [frame] signed by the key [said] (`dk`, base64 of the point) */
    fun verify(said: String, frame: String, sig: ByteArray): Boolean = runCatching {
        val pub = JoinKeys.decode(Base64.getDecoder().decode(said))
        java.security.Signature.getInstance(DeviceKey.ALG).run { initVerify(pub); update(data(frame)); verify(sig) }
    }.getOrDefault(false)
}
