package com.thoxy.teluma.feature

import java.security.MessageDigest

/**
 * Takes out of a text what must not leave the device with a report ([Journal]): addresses, logins, passwords, tokens,
 * network addresses, and the words given ([hidden]: names of playlists and devices, servers...). A host becomes a short
 * mark made with [salt], which stays on the device: the same server is seen to be the same, and nobody can tell which.
 * What it wrote it leaves alone: a line is masked when it is written, and again in the report.
 */
class LogMask(private val salt: String, hidden: Collection<String> = emptyList()) {
    /** longest first: one may be part of another */
    private val words = hidden.map { it.trim() }.filter { it.length >= 3 }.flatMap { listOf(it, encoded(it)) }.distinct().sortedByDescending { it.length }
        // a short one only as a word of its own ("one" is not in "phone")
        .map { Regex(if (it.length < 6) "(?<![\\p{L}\\p{N}])" + Regex.escape(it) + "(?![\\p{L}\\p{N}])" else Regex.escape(it), RegexOption.IGNORE_CASE) }

    private fun encoded(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    private fun mark(kind: String, s: String): String =
        "[" + kind + "-" + MessageDigest.getInstance("SHA-256").digest((salt + s.lowercase()).toByteArray()).take(3).joinToString("") { "%02x".format(it) } + "]"

    fun text(s: String): String = s.lineSequence().joinToString("\n") { line(it) }

    private fun line(l: String): String {
        var t = ADDRESS.replace(l) { address(it.value) }
        for (w in words) t = w.replace(t, "[name]")
        t = MAIL.replace(t, "[mail]")
        t = STREAM.replace(t) { it.groupValues[1] + "[login]/" }
        t = SECRET.replace(t) { if (it.groupValues[2].startsWith("[")) it.value else it.groupValues[1] + "[hidden]" }
        t = MAC.replace(t, "[mac]")
        t = IP4.replace(t) { mark("ip", it.groupValues[1]) }
        t = IP6.replace(t) { mark("ip", it.value) }
        // (long names without a digit are the code's own: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        t = TOKEN.replace(t) { m -> if (m.value.any { it.isDigit() }) "[token]" else m.value }
        // the lines of a stack trace name classes, not servers
        if (!t.trimStart().startsWith("at ")) t = HOST.replace(t) { m -> if (isHost(m.value)) mark("host", m.value) else m.value }
        return t
    }

    /** the kind of address and of file, and which server: nothing else of it is said */
    private fun address(u: String): String {
        val scheme = u.substringBefore("://")
        val rest = u.substringAfter("://")
        if (rest.startsWith("[host-") || rest.startsWith("[none]")) return u
        val end = rest.indexOfAny(charArrayOf('/', '?', '#', '|')).let { if (it < 0) rest.length else it }
        val host = rest.substring(0, end).substringAfterLast('@').let { if (it.startsWith("[")) it.substringBefore(']') else it.substringBefore(':') }
        val path = rest.substring(end).substringBefore('?').substringBefore('|').substringBefore('#')
        val ext = EXT.find(path.substringAfterLast('/'))?.value.orEmpty()
        return scheme + "://" + (if (host.isEmpty()) "[none]" else mark("host", host)) + (if (path.length > 1) "/*$ext" else "")
    }

    private fun isHost(s: String): Boolean {
        val l = s.lowercase().split('.')
        val last = l.last()
        return l.first() !in PACKAGES && last !in FILES && (last.length == 2 || last in DOMAINS)
    }

    private companion object {
        val ADDRESS = Regex("[a-zA-Z][\\w+.-]*://[^\\s\"'<>\\\\]*")
        val EXT = Regex("\\.[A-Za-z0-9]{2,4}$")
        val MAIL = Regex("[^\\s\"'<>=:/@]+@[\\w-]+(\\.[\\w-]+)+")
        /** the path of an Xtream stream, without its server */
        val STREAM = Regex("(/(?:live|movie|series|timeshift)/)[^/\\s\\[]+/[^/\\s]+/", RegexOption.IGNORE_CASE)
        /** name=value, name: value, "name":"value" */
        val SECRET = Regex("(?<![A-Za-z0-9])([\\w-]*(?:passw(?:or)?d|pass|pwd|secret|token|authorization|auth|cookie|session|username|user|login|api[_-]?key|key|link_code|party_code|pin|mac|serial|sn)" +
            "\\\\?\"?\\s*[=:]\\s*\\\\?\"?(?:(?:bearer|basic)\\s+)?)([^\\s\"&,;}\\\\]+)", RegexOption.IGNORE_CASE)
        // (Android reads "[:" as the start of a [:class:]: the colon never comes first)
        val MAC = Regex("(?<![\\w:])[0-9A-Fa-f]{2}(?:[-:][0-9A-Fa-f]{2}){5}(?![\\w:])")
        val IP4 = Regex("(?<![\\w.])(\\d{1,3}(?:\\.\\d{1,3}){3})(?::\\d{1,5})?(?![\\w]|\\.\\d)")
        /** eight groups, or fewer around "::" (12:34:56 is a time) */
        val IP6 = Regex("(?<![\\w:])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?=[0-9A-Fa-f:]*::)[0-9A-Fa-f:]{3,39})(?:%\\w+)?(?![\\w:])")
        val TOKEN = Regex("(?<![\\w+/=-])(?:[A-Za-z0-9_+/=-]{24,}|[0-9a-fA-F]{16,})(?![\\w+/=-])")
        val HOST = Regex("(?<![\\w.@/\\[-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[A-Za-z]{2,10}(?![\\w-]|\\.\\w)")
        /** what a class begins with, where a server does not */
        val PACKAGES = setOf("com", "org", "java", "javax", "kotlin", "kotlinx", "android", "androidx", "dalvik", "libcore")
        /** ends of file names that are countries' too, or common ones */
        val FILES = setOf("kt", "so", "ts", "js", "db", "md", "gz", "mp", "mkv", "json", "xml")
        val DOMAINS = setOf("com", "net", "org", "info", "biz", "xyz", "live", "online", "site", "club", "top", "pro", "app", "dev", "stream", "shop", "store", "space",
            "host", "cloud", "website", "link", "media", "world", "today", "vip", "one", "network", "digital", "zone", "fun", "icu", "local", "lan", "home", "internal",
            "tech", "plus", "watch", "tube", "life", "email", "services", "center", "systems", "company", "group", "mobi", "name", "asia", "ovh", "best", "cyou", "sbs", "lol", "rocks", "video", "movie", "work", "page")
    }
}
