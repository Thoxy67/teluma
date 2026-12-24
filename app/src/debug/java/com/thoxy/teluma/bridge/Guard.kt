package com.thoxy.teluma.bridge

import java.io.InputStream

/** What never leaves the device in clear: passwords, tokens, logins in addresses (unless revealed on the adb path). */
object Mask {
    private val secretKey = Regex("(pass|pwd|secret|token|auth|cookie|session|private|apikey|api_key|link_code|party_code|^pin$|_key$|^key$)", RegexOption.IGNORE_CASE)
    private val secretParam = Regex("(?i)([?&;](?:password|pass|pwd|token|auth|key|api_key|apikey|username|user|login|mac|sn|serial)=)([^&#]*)")

    fun isSecretKey(k: String) = secretKey.containsMatchIn(k)

    /** "***" and the length: enough to see a value is set, nothing of it */
    fun hide(v: String?): String? = when { v == null -> null; v.isEmpty() -> ""; else -> "***(${v.length})" }

    /** a pref's value as it may be shown */
    fun pref(k: String, v: Any?, reveal: Boolean): Any? = if (!reveal && v is String && isSecretKey(k)) hide(v) else v

    private val address = Regex("[a-zA-Z][\\w+.-]*://[^\\s\"'<>]+")

    /** [secrets] worth looking for in a text, longest first (one may be part of another), as an address spells them too */
    private fun literals(secrets: Collection<String>): List<String> = secrets.filter { it.length >= 4 }
        .flatMap { listOf(it, java.net.URLEncoder.encode(it, "UTF-8")) }.distinct().sortedByDescending { it.length }

    /** A whole answer without its secrets: the values of secret names, the addresses in any text, and each of [secrets] wherever it is. */
    fun all(v: Any?, secrets: Collection<String>): Any? = clean(v, literals(secrets))

    private fun clean(v: Any?, secrets: List<String>): Any? = when (v) {
        is Map<*, *> -> v.entries.associateTo(LinkedHashMap<Any?, Any?>()) { (k, x) ->
            val name = k.toString()
            text(name, secrets) to (if (x is String && isSecretKey(name) && !x.startsWith("***")) hide(x) else clean(x, secrets))
        }
        is Iterable<*> -> v.map { clean(it, secrets) }
        is Array<*> -> v.map { clean(it, secrets) }
        is String -> text(v, secrets)
        else -> v
    }

    private fun text(s: String, secrets: List<String>): String {
        var t = if ("://" in s) address.replace(s) { m -> url(m.value).orEmpty() } else s
        for (x in secrets) if (x in t) t = t.replace(x, "***")
        return t
    }

    /**
     * An address without its secrets: user:pass@ and credential query parameters hidden, and the
     * /live|movie|series/<user>/<pass>/ path of Xtream streams.
     */
    fun url(u: String?, reveal: Boolean = false): String? {
        if (u == null || reveal) return u
        var s = u.replace(Regex("^([a-zA-Z][\\w+.-]*://)([^/@]*)@")) { m -> m.groupValues[1] + "***@" }
        s = secretParam.replace(s) { m -> m.groupValues[1] + "***" }
        s = s.replace(Regex("(/(?:live|movie|series|timeshift)/)([^/]+)/([^/]+)/")) { m -> m.groupValues[1] + "***/***/" }
        return s
    }
}

/** The network mode's token: random, compared in constant time, given as a Bearer header or ?token=. */
object Auth {
    private val rnd = java.security.SecureRandom()
    fun newToken(): String = ByteArray(18).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun equal(a: String?, b: String?): Boolean {
        if (a == null || b == null || a.isEmpty()) return false
        val x = a.toByteArray(); val y = b.toByteArray()
        var d = x.size xor y.size
        for (i in 0 until maxOf(x.size, y.size)) d = d or ((x.getOrElse(i) { 0 }.toInt()) xor (y.getOrElse(i) { 0 }.toInt()))
        return d == 0
    }

    /** the token a request carries, if any */
    fun tokenOf(r: HttpReq): String? = r.headers["authorization"]?.removePrefix("Bearer ")?.trim() ?: r.headers["x-teluma-token"] ?: r.query["token"]

    /** May [r] be served: [expected] null means no token is asked (the adb path, already checked by its uid). */
    fun allowed(r: HttpReq, expected: String?): Boolean = expected == null || equal(tokenOf(r), expected)
}

/** One HTTP/1.1 request, as the bridge reads it (a body by Content-Length only, as its clients send). */
class HttpReq(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: String) {
    companion object {
        const val MAX_BODY = 32 shl 20

        /** null at the end of the stream (a kept-alive connection closed) */
        fun read(inp: InputStream): HttpReq? {
            val line = line(inp) ?: return null
            if (line.isEmpty()) return read(inp)
            val parts = line.split(' ')
            if (parts.size < 2) throw IllegalArgumentException("bad request line")
            val h = HashMap<String, String>()
            while (true) {
                val l = line(inp) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':'); if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val n = h["content-length"]?.toIntOrNull() ?: 0
            if (n < 0 || n > MAX_BODY) throw IllegalArgumentException("body too large")
            val b = ByteArray(n); var got = 0
            while (got < n) { val k = inp.read(b, got, n - got); if (k < 0) break; got += k }
            val target = parts[1]
            val q = LinkedHashMap<String, String>()
            target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
                q[dec(it.substringBefore('='))] = dec(it.substringAfter('=', ""))
            }
            return HttpReq(parts[0].uppercase(), target.substringBefore('?'), q, h, String(b, 0, got, Charsets.UTF_8))
        }

        private fun dec(s: String) = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (_: Throwable) { s }

        private fun line(inp: InputStream): String? {
            val b = java.io.ByteArrayOutputStream()
            while (true) {
                val c = inp.read()
                if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
                if (c == '\n'.code) break
                if (c != '\r'.code) b.write(c)
                if (b.size() > 16384) throw IllegalArgumentException("line too long")
            }
            return b.toString("ISO-8859-1")
        }
    }

    val keepAlive get() = headers["connection"]?.equals("close", true) != true
}
