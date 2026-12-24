package com.thoxy.teluma.player

import java.net.CookieManager
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Base64

/**
 * What the server of one stream expects back with each request, beside the playlist's own headers: the cookies it set
 * (a token given with the playlist and checked on the segments), and the login written in the address
 * (http://user:pass@host/...), which Android's HTTP leaves out. One per stream: nothing goes from a channel to the next.
 */
internal class StreamSession {
    private val jar = CookieManager()

    /** the answer of [url] (its address after the redirects): its cookies are kept */
    fun answered(url: String, headers: Map<String, List<String>>) {
        if (headers.keys.none { it.equals("Set-Cookie", true) || it.equals("Set-Cookie2", true) }) return
        try { jar.put(uri(url) ?: return, headers) } catch (_: Exception) {}
    }

    /** the headers of a request to [url]: [own] (the playlist's) with the cookies and the login that belong to it */
    fun headers(url: String, own: Map<String, String>): Map<String, String> {
        val cookies = try { uri(url)?.let { jar.get(it, emptyMap()) }?.get("Cookie")?.joinToString("; ").orEmpty() } catch (_: Exception) { "" }
        val login = if (own.keys.any { it.equals("Authorization", true) }) null else basic(url)
        if (cookies.isEmpty() && login == null) return own
        val m = LinkedHashMap(own)
        if (cookies.isNotEmpty()) {
            val k = own.keys.firstOrNull { it.equals("Cookie", true) }
            m[k ?: "Cookie"] = if (k == null) cookies else own.getValue(k).trimEnd(' ', ';') + "; " + cookies
        }
        if (login != null) m["Authorization"] = login
        return m
    }

    companion object {
        /** addresses of playlists hold characters a [URI] refuses (spaces, pipes): the parts that matter, quoted */
        private fun uri(url: String): URI? = try {
            val u = URL(url)
            URI(u.protocol, null, u.host, u.port, u.path.ifEmpty { "/" }, null, null)
        } catch (_: Exception) { null }

        /** "Basic ..." for the login of http://user:pass@host/..., null without one */
        fun basic(url: String): String? {
            val info = try { URL(url).userInfo } catch (_: Exception) { null }?.takeIf { it.isNotEmpty() } ?: return null
            val plain = try { URLDecoder.decode(info.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { info }
            return "Basic " + Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
        }
    }
}
