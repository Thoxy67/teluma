package com.thoxy.teluma.player

import java.io.ByteArrayOutputStream

/** Addresses of files on the device (recordings, local playlists' entries), as the engines must get them. */
object LocalMedia {
    /**
     * The path of the local file [url] names: a plain absolute path, or a file: URI with one or three slashes and its
     * percent escapes undone (File.toURI() gives file:/a%20b, Uri.fromFile() file:///a%20b). null for anything else,
     * a file://host/ of another host included.
     */
    fun path(url: String): String? {
        if (url.startsWith("/")) return url
        if (!url.regionMatches(0, "file:", 0, 5, ignoreCase = true)) return null
        var p = url.substring(5)
        if (p.startsWith("//")) {
            val rest = p.substring(2)
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            val host = rest.substring(0, slash)
            if (host.isNotEmpty() && !host.equals("localhost", true)) return null
            p = rest.substring(slash)
        }
        if (!p.startsWith("/")) return null
        // a # or ? of the name itself is escaped in a URI: what follows them is not part of the path
        return decode(p.substringBefore('#').substringBefore('?'))
    }

    /** %XX escapes undone as UTF-8 bytes; a malformed one stays as it is ('+' is not a space in a path). */
    fun decode(s: String): String {
        if ('%' !in s) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val h = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (h != null) { out.write(h); i += 3; continue }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return out.toString("UTF-8")
    }

    /**
     * What libmpv is asked to load for [url]. libmpv reads http(s), plain paths and file:// itself, but neither a
     * content:// URI (no ContentResolver in native code) nor File.toURI()'s file:/x, which it takes for a relative
     * name ("/file:/storage/..." cannot be opened: mpv error -13). Local files and documents are opened here with
     * [open] (a path or a content:// URI to a detached file descriptor, null when it cannot) and handed over as
     * fdclose://<fd>, which mpv closes with its stream; other addresses go as they are.
     */
    fun mpvTarget(url: String, open: (String) -> Int?): String {
        val path = path(url)
        if (path == null && !url.startsWith("content://", true)) return url
        val fd = try { open(path ?: url) } catch (_: Exception) { null }
        // not openable here: mpv tries the path itself and tells why it cannot
        return if (fd != null && fd >= 0) "fdclose://$fd" else path ?: url
    }
}
