package com.thoxy.teluma.data

import java.util.Base64

/**
 * How a stream is opened, as the playlist says: HTTP headers (attributes, #EXTVLCOPT, #EXTHTTP, url|Header=value),
 * DRM and manifest type (#KODIPROP inputstream.adaptive.*), and the playlist's EPG shift of the channel (tvg-shift).
 *
 * Kept in the "ua" column of the channel: a plain user agent when that is all there is (what older versions stored),
 * otherwise the JSON of [encode].
 */
class StreamOpts(
    /** request headers, canonical names (User-Agent, Referer, Origin, Cookie...) */
    val headers: Map<String, String> = emptyMap(),
    val drm: Drm? = null,
    /** inputstream.adaptive.manifest_type: mpd, hls, ism (lowercase), null = from the address */
    val manifest: String? = null,
    /** tvg-shift of the channel in minutes */
    val shiftMin: Int = 0,
) {
    val userAgent: String? get() = header(UA)

    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value

    /** The headers but the user agent (the players take that one on its own). */
    val extraHeaders: Map<String, String> get() = headers.filterKeys { !it.equals(UA, true) }

    val isEmpty get() = headers.isEmpty() && drm == null && manifest == null && shiftMin == 0

    /** DASH manifest (by its type or its address). */
    fun isDash(url: String) = manifest == "mpd" || url.substringBefore('?').endsWith(".mpd", true)

    /** null when empty; the user agent alone when nothing else is set; JSON otherwise. */
    fun encode(): String? {
        if (isEmpty) return null
        if (drm == null && manifest == null && shiftMin == 0 && headers.size == 1 && userAgent != null && !userAgent!!.startsWith("{")) return userAgent
        val m = LinkedHashMap<String, Any?>()
        if (headers.isNotEmpty()) m["h"] = headers
        drm?.let { d ->
            m["drm"] = LinkedHashMap<String, Any?>().apply {
                put("s", d.scheme)
                d.licenseUrl?.let { put("l", it) }
                if (d.keys.isNotEmpty()) put("k", d.keys)
                if (d.headers.isNotEmpty()) put("h", d.headers)
            }
        }
        manifest?.let { m["mt"] = it }
        if (shiftMin != 0) m["shift"] = shiftMin.toLong()
        return Json.write(m).toString()
    }

    /** Same options with other headers on top (the ones of [extra] win). */
    fun plus(extra: Map<String, String>): StreamOpts {
        if (extra.isEmpty()) return this
        val h = LinkedHashMap(headers)
        for ((k, v) in extra) putHeader(h, k, v)
        return StreamOpts(h, drm, manifest, shiftMin)
    }

    companion object {
        const val UA = "User-Agent"

        /** Reads what [encode] wrote (or a plain user agent); null for nothing or for what cannot be read. */
        fun decode(s: String?): StreamOpts? {
            if (s.isNullOrBlank()) return null
            if (!s.startsWith("{")) return StreamOpts(mapOf(UA to s))
            val m = try { Json.parse(s).obj() } catch (_: Exception) { null } ?: return null
            val d = m["drm"].obj()?.let { d ->
                Drm(d.s("s") ?: return@let null, d.s("l"), strings(d["k"]), strings(d["h"]))
            }
            return StreamOpts(strings(m["h"]), d, m.s("mt"), Json.text(m["shift"])?.toIntOrNull() ?: 0)
        }

        private fun strings(v: Any?): Map<String, String> {
            val o = v.obj() ?: return emptyMap()
            val out = LinkedHashMap<String, String>()
            for ((k, x) in o) Json.text(x)?.let { out[k] = it }
            return out
        }

        /** Canonical spelling of the usual header names, as players and servers expect them. */
        fun canon(name: String): String = when (val n = name.trim().lowercase()) {
            "user-agent", "useragent", "http-user-agent" -> UA
            "referer", "referrer", "http-referrer", "http-referer" -> "Referer"
            "origin", "http-origin" -> "Origin"
            "cookie", "cookies", "http-cookie" -> "Cookie"
            "authorization" -> "Authorization"
            "content-type" -> "Content-Type"
            "accept" -> "Accept"
            else -> if (n.startsWith("http-")) name.trim().substring(5) else name.trim()
        }

        /** Sets a header, replacing one of the same name in any case. */
        fun putHeader(h: MutableMap<String, String>, name: String, value: String) {
            val k = canon(name)
            if (k.isEmpty()) return
            h.keys.firstOrNull { it.equals(k, true) }?.let { h.remove(it) }
            h[k] = value
        }
    }
}

/**
 * DRM of a stream. [keys]: ClearKey keys, key id -> key, both in hex (32 digits). [licenseUrl]: license server
 * (Widevine, PlayReady, or ClearKey served by a server) with the [headers] its requests need.
 */
class Drm(val scheme: String, val licenseUrl: String?, val keys: Map<String, String>, val headers: Map<String, String>) {
    /** The license ExoPlayer's local ClearKey callback answers with (W3C ClearKey JSON, base64url ids and keys). */
    fun clearKeyJson(): String {
        val ks = keys.map { (kid, k) -> mapOf("kty" to "oct", "kid" to b64url(hex(kid)), "k" to b64url(hex(k))) }
        return Json.write(mapOf("keys" to ks, "type" to "temporary")).toString()
    }

    companion object {
        const val WIDEVINE = "widevine"
        const val CLEARKEY = "clearkey"
        const val PLAYREADY = "playready"

        /** "com.widevine.alpha", "widevine", "org.w3.clearkey", "clearkey", "com.microsoft.playready"... -> scheme; null for unknown. */
        fun scheme(type: String?): String? {
            val t = type?.trim()?.lowercase() ?: return null
            return when {
                "widevine" in t || t == "wv" -> WIDEVINE
                "clearkey" in t || t == "ck" -> CLEARKEY
                "playready" in t -> PLAYREADY
                else -> null
            }
        }

        /**
         * license_type + license_key of inputstream.adaptive. ClearKey: "kid:key" (hex, several separated by commas),
         * JSON ({"kid":"key"} or W3C {"keys":[{"kid","k"}]}, hex or base64) or a license URL. Others:
         * "url|Header=v&Header=v|body|response" (only the address and its headers are used).
         */
        fun of(type: String?, key: String?): Drm? {
            val k = key?.trim().orEmpty()
            val scheme = scheme(type) ?: when {
                k.isEmpty() -> return null
                k.startsWith("{") || clearKeys(k).isNotEmpty() -> CLEARKEY
                else -> return null
            }
            if (scheme == CLEARKEY && k.isNotEmpty() && !k.contains("://")) {
                val keys = if (k.startsWith("{")) jsonKeys(k) else clearKeys(k)
                return Drm(scheme, null, keys, emptyMap())
            }
            val parts = k.split('|')
            val url = parts[0].trim().ifEmpty { null }
            val h = LinkedHashMap<String, String>()
            parts.getOrNull(1)?.let { headerList(it).forEach { (n, v) -> StreamOpts.putHeader(h, n, v) } }
            return Drm(scheme, url, emptyMap(), h)
        }

        /** inputstream.adaptive.drm_legacy: "type|key|headers" (key: kid:key pairs or a license URL). */
        fun legacy(v: String): Drm? {
            val parts = v.split('|')
            val d = of(parts[0], parts.getOrNull(1)) ?: return null
            val more = parts.getOrNull(2)?.let { headerList(it) }.orEmpty()
            if (more.isEmpty()) return d
            val h = LinkedHashMap(d.headers)
            for ((n, x) in more) StreamOpts.putHeader(h, n, x)
            return Drm(d.scheme, d.licenseUrl, d.keys, h)
        }

        /**
         * inputstream.adaptive.drm (JSON): {"org.w3.clearkey": {"license": {"keyids": {"kid": "key"}}}} or
         * {"com.widevine.alpha": {"license": {"server_url": "...", "req_headers": "a=b&c=d"}}}.
         */
        fun config(v: String): Drm? {
            val m = try { Json.parse(v).obj() } catch (_: Exception) { null } ?: return null
            for ((type, cfg) in m) {
                val scheme = scheme(type) ?: continue
                val lic = cfg.obj()?.get("license").obj()
                val ids = lic?.get("keyids").obj()
                if (scheme == CLEARKEY && ids != null) return Drm(scheme, null, normKeys(ids.mapValues { Json.text(it.value) ?: "" }), emptyMap())
                val h = LinkedHashMap<String, String>()
                lic?.s("req_headers")?.let { headerList(it).forEach { (n, x) -> StreamOpts.putHeader(h, n, x) } }
                return Drm(scheme, lic?.s("server_url"), emptyMap(), h)
            }
            return null
        }

        private val hexKey = Regex("^[0-9a-fA-F]{32}$")

        private fun clearKeys(s: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (pair in s.split(',', ';', ' ')) {
                val p = pair.trim().split(':')
                if (p.size != 2) continue
                val kid = norm(p[0]) ?: continue
                val key = norm(p[1]) ?: continue
                out[kid] = key
            }
            return out
        }

        private fun jsonKeys(s: String): Map<String, String> {
            val m = try { Json.parse(s).obj() } catch (_: Exception) { null } ?: return emptyMap()
            val list = m["keys"].list()
            if (list != null) {
                val out = LinkedHashMap<String, String>()
                for (x in list) { val o = x.obj() ?: continue; val kid = norm(o.s("kid")) ?: continue; out[kid] = norm(o.s("k")) ?: continue }
                return out
            }
            return normKeys(m.mapValues { Json.text(it.value) ?: "" })
        }

        private fun normKeys(m: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in m) { val kid = norm(k) ?: continue; out[kid] = norm(v) ?: continue }
            return out
        }

        /** A 16-byte id or key, hex (with or without dashes) or base64 / base64url -> lowercase hex; null otherwise. */
        fun norm(s: String?): String? {
            val t = s?.trim() ?: return null
            val h = t.replace("-", "")
            if (hexKey.matches(h)) return h.lowercase()
            val b = try { Base64.getDecoder().decode(t.replace('_', '/').replace('-', '+').let { it + "=".repeat((4 - it.length % 4) % 4) }) } catch (_: Exception) { return null }
            if (b.size != 16) return null
            return b.joinToString("") { "%02x".format(it) }
        }

        /** "A=1&B=2" (values URL-encoded or not) -> pairs. */
        fun headerList(s: String): List<Pair<String, String>> = s.split('&').mapNotNull { opt ->
            val eq = opt.indexOf('=')
            if (eq <= 0) null else opt.substring(0, eq).trim() to M3u.unescape(opt.substring(eq + 1).trim())
        }

        private fun hex(s: String) = ByteArray(s.length / 2) { ((Character.digit(s[it * 2], 16) shl 4) or Character.digit(s[it * 2 + 1], 16)).toByte() }
        private fun b64url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }
}
