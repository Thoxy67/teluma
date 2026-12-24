package com.thoxy.teluma.data

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Streaming M3U / M3U Plus (extended IPTV) parser: live channels, movies and series episodes, one entry at a time
 * (memory does not grow with the list, apart from a few bytes per name to tell duplicates apart).
 *
 * Reads the #EXTM3U header (EPG addresses, catch-up and tvg-shift defaults), #EXTINF attributes in any quoting and
 * case, #EXTGRP, #EXTIMG, #EXTVLCOPT, #EXTHTTP, #KODIPROP (headers, DRM, manifest type), url|Header=value suffixes,
 * relative addresses, bare address lists, UTF-8 / Windows-1252 / UTF-16 text, and HLS playlists given as a list.
 */
object M3u {
    class Result {
        /** EPG addresses of the header (url-tvg, x-tvg-url, tvg-url), separated by commas */
        var epgUrl = ""
        var channels = 0
        var vods = 0
        /** keys of the channels the playlist puts behind the parental lock (parent-code, censored) */
        val locked = ArrayList<String>()
        /** the address was an HLS stream, not a list: it became a single channel */
        var hls = false
        /** the text was not UTF-8 and was read as Windows-1252 */
        var latin1 = false
        /** the text ends with an #EXTINF still waiting for its address: a list cut short (a server that stopped half-way) */
        var cut = false
        /**
         * Some channels gave a number (tvg-chno...), others not: the numbers given stand among running positions and
         * would move those channels to the top of the playlist order; the list is then numbered in file order.
         */
        var chnoPartial = false
    }

    /** One playlist entry, ready to be stored. */
    class Entry(
        val kind: Int,              // LIVE, Vod.MOVIE or Vod.EPISODE
        val num: Int,
        val name: String,
        val logo: String?,
        val group: String,
        /** address to play; for movies and episodes with headers, url|Header=value (they travel with it) */
        val url: String,
        val tvgId: String?,
        val tvgName: String?,
        val catchup: String?,
        val catchupDays: Int,
        val catchupSrc: String?,
        val key: String,
        val opts: StreamOpts?,
        val locked: Boolean,
        val radio: Boolean,
        val language: String?,
        val country: String?,
        /** #EXTINF duration in seconds (-1 / 0 = live or unknown) */
        val duration: Double,
        val series: String?,
        val season: Int,
        val episode: Int,
        val year: String?,
        val ext: String,
    ) {
        companion object { const val LIVE = -1 }
    }

    fun interface Sink { fun add(e: Entry) }

    /** archive days of a channel whose playlist gives a catch-up type and no number of days */
    const val DEFAULT_CATCHUP_DAYS = 7

    /**
     * The text is no playlist: a web page (an error or login page served with 200), a JSON answer. Thrown before
     * anything is written, so the channels of the last update stay.
     */
    class NotPlaylist(what: String) : java.io.IOException("not a playlist: $what")

    private val episodeRe = Regex("^(.*?)[\\s._-]*\\b[Ss](\\d{1,2})[\\s._-]*[EeXx](\\d{1,3})(?!\\d)")
    private val yearRe = Regex("[(\\[]((?:19|20)\\d{2})[)\\]]")
    private val vodExt = setOf("mp4", "mkv", "avi", "mov", "wmv", "m4v", "webm", "flv", "mpg", "mpeg", "divx", "3gp", "ogv")
    private val mediaExt = vodExt + setOf("ts", "m3u8", "m3u", "mpd", "mp3", "aac", "flac", "ism", "isml", "php")
    /** Xtream Codes M3U Plus: /movie/user/pass/id.ext and /series/user/pass/id.ext */
    private val xtreamVod = Regex("/(movie|movies|series)/[^/]+/[^/]+/[^/?#]+$", RegexOption.IGNORE_CASE)
    private val attrAhead = Regex("^\\s*[A-Za-z][\\w-]*\\s*=\\s*[\"']")

    /**
     * What the regex ^[A-Za-z][A-Za-z0-9+.-]*: finds (an address that starts with its scheme), by hand: it runs for every
     * line and every logo of lists of 200,000 entries, where a Matcher each adds up.
     */
    internal fun hasScheme(s: String): Boolean {
        if (s.isEmpty() || !(s[0] in 'a'..'z' || s[0] in 'A'..'Z')) return false
        for (i in 1 until s.length) {
            val c = s[i]
            if (c == ':') return true
            if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '.' || c == '-')) return false
        }
        return false
    }

    // Cheap tests in front of the regexes, each a condition without which the regex cannot match (\d taken as any
    // Unicode digit, as Android's regexes read it): most entries are then spared the Matcher.

    /** [episodeRe] needs S or s right before a digit */
    private fun mayBeEpisode(s: String): Boolean {
        for (i in 0 until s.length - 1) if ((s[i] == 'S' || s[i] == 's') && Character.isDigit(s.codePointAt(i + 1))) return true
        return false
    }

    /** [yearRe] needs ( or [ right before 19 or 20, and five more characters at least */
    private fun mayHaveYear(s: String): Boolean {
        for (i in 0 until s.length - 5) if ((s[i] == '(' || s[i] == '[') && (s[i + 1] == '1' || s[i + 1] == '2')) return true
        return false
    }

    /** [attrAhead] needs an '=' in the text it looks at: line[from, to) */
    private fun hasEquals(line: String, from: Int, to: Int): Boolean {
        for (i in from until to) if (line[i] == '=') return true
        return false
    }

    fun parse(input: InputStream, w: Sink, base: String? = null, name: String? = null,
              /** where the list was served from after redirects: relative addresses are read against it (LIST-11) */
              landed: String? = null): Result {
        val rel = landed ?: base
        val res = Result()
        // an HTML page (error, login, Cloudflare...) or a JSON answer of a panel, served instead of the list: refused at
        // its first byte, before a one-line JSON answer of 50 MB is read whole. So is a video or audio stream, that never
        // ends: control bytes (MPEG-TS, MP4, MKV, FLV, MP3 with ID3), or the FF an audio frame starts with
        val lines = Lines(input) { b, head ->
            if (b == '<'.code || b == '{'.code || b == '['.code) throw NotPlaylist(head)
            if (b == 0xFF || head.any { it < ' ' && it != '\t' }) throw NotPlaylist("binary data")
        }
        // header defaults
        var hShift: String? = null
        var hCatchup: String? = null
        var hCatchupSrc: String? = null
        var hDays: String? = null
        val epg = LinkedHashSet<String>()
        // what was read since the last address
        var attrs: Map<String, String> = emptyMap()
        var title = ""
        var duration = -1.0
        var grp: String? = null
        var img: String? = null
        var headers: LinkedHashMap<String, String>? = null
        var kodi: HashMap<String, String>? = null
        var num = 0
        var numbered = 0
        val seen = LongIntMap()
        // keys given so far: a name that ends in "#2" itself must not take the key of the second channel of a name
        val keys = LongIntMap()
        var anyEntry = false
        var hlsTags = false
        var first = true
        // an #EXTINF was read and waits for its address: a file name next to the playlist is accepted as one
        var afterInfo = false
        // a list on the device: its bare relative lines are files next to it
        val localBase = base != null && (base.startsWith("/") || base.startsWith("file:", true))

        while (true) {
            val line = (lines.next() ?: break).trim()
            if (line.isEmpty()) continue
            if (first) {
                first = false
                // an HTML page (error, login, Cloudflare...) or a JSON answer of a panel, served instead of the list
                if (line[0] == '<' || line[0] == '{' || line[0] == '[') throw NotPlaylist(line.take(40))
            }
            if (line[0] == '#') {
                when {
                    line.startsWith("#EXTM3U", true) -> {
                        val a = attributes(line, 7)
                        // a guide address relative to the list ("guide.xml.gz") is next to it, as the entries are
                        for (k in arrayOf("url-tvg", "x-tvg-url", "tvg-url")) a[k]?.split(',', ' ', ';')?.forEach { u -> u.trim().takeIf { it.isNotEmpty() }?.let { epg += resolve(it, rel) } }
                        a["tvg-shift"]?.let { hShift = it }
                        (a["catchup"] ?: a["catchup-type"])?.let { hCatchup = it }
                        a["catchup-source"]?.let { hCatchupSrc = it }
                        (a["catchup-days"] ?: a["timeshift"])?.let { hDays = it }
                        // refresh, m3uautoload, cache, deinterlace... mean nothing here
                    }
                    line.startsWith("#EXTINF", true) -> {
                        // the #EXTINF before got no address: what was said for it (group, image, headers) is not this one's
                        if (afterInfo) { grp = null; img = null; headers = null; kodi = null }
                        val x = extinf(line)
                        attrs = x.attrs; title = x.title; duration = x.duration
                        afterInfo = true
                    }
                    line.startsWith("#EXTGRP:", true) -> grp = line.substring(8).trim()
                    line.startsWith("#EXTIMG:", true) -> img = line.substring(8).trim()
                    line.startsWith("#EXTVLCOPT:", true) -> {
                        val o = line.substring(11).trim()
                        val eq = o.indexOf('=')
                        if (eq > 0) {
                            val k = o.substring(0, eq).trim().lowercase()
                            val v = o.substring(eq + 1).trim().removeSurrounding("\"")
                            // network-caching and the other VLC options are about VLC
                            if (k == "http-user-agent" || k == "http-referrer" || k == "http-referer" || k == "http-origin" || k == "http-cookie")
                                StreamOpts.putHeader(headers ?: LinkedHashMap<String, String>().also { headers = it }, k, v)
                        }
                    }
                    line.startsWith("#EXTHTTP:", true) -> {
                        val m = try { Json.parse(line.substring(9).trim()).obj() } catch (_: Exception) { null }
                        if (m != null) for ((k, v) in m) Json.text(v)?.let { StreamOpts.putHeader(headers ?: LinkedHashMap<String, String>().also { h -> headers = h }, k, it) }
                    }
                    line.startsWith("#KODIPROP:", true) -> {
                        val o = line.substring(10).trim()
                        val eq = o.indexOf('=')
                        if (eq > 0) (kodi ?: HashMap<String, String>().also { kodi = it })[o.substring(0, eq).trim().lowercase()] = o.substring(eq + 1).trim()
                    }
                    line.startsWith("#EXT-X-", true) -> {
                        // a stream (HLS master or media playlist) given as a channel list
                        if (!anyEntry && (line.startsWith("#EXT-X-STREAM-INF", true) || line.startsWith("#EXT-X-TARGETDURATION", true) ||
                                line.startsWith("#EXT-X-MEDIA-SEQUENCE", true) || line.startsWith("#EXT-X-I-FRAME-STREAM-INF", true) ||
                                line.startsWith("#EXT-X-PLAYLIST-TYPE", true))) { hlsTags = true; break }
                    }
                }
                continue
            }
            if (!looksLikeUrl(line, afterInfo || localBase)) continue
            anyEntry = true
            lines.entry()
            afterInfo = false
            val (rawUrl, pipe) = splitHeaders(line)
            val url = resolve(rawUrl, rel)

            // request headers: attributes, then directives, then the address suffix (the most specific wins)
            val h = LinkedHashMap<String, String>()
            (attrs["http-user-agent"] ?: attrs["user-agent"])?.takeIf { it.isNotBlank() }?.let { StreamOpts.putHeader(h, StreamOpts.UA, it) }
            (attrs["http-referrer"] ?: attrs["http-referer"] ?: attrs["referrer"] ?: attrs["referer"])?.takeIf { it.isNotBlank() }?.let { StreamOpts.putHeader(h, "Referer", it) }
            headers?.forEach { (k, v) -> StreamOpts.putHeader(h, k, v) }
            var drm: Drm? = null
            var manifest: String? = null
            kodi?.let { k ->
                for (key in arrayOf("inputstream.adaptive.common_headers", "inputstream.adaptive.manifest_headers", "inputstream.adaptive.stream_headers"))
                    k[key]?.let { s -> Drm.headerList(s).forEach { (n, v) -> StreamOpts.putHeader(h, n, v) } }
                drm = k["inputstream.adaptive.drm"]?.let { Drm.config(it) }
                    ?: k["inputstream.adaptive.drm_legacy"]?.let { Drm.legacy(it) }
                    ?: Drm.of(k["inputstream.adaptive.license_type"], k["inputstream.adaptive.license_key"])
                manifest = k["inputstream.adaptive.manifest_type"]?.trim()?.lowercase()?.ifEmpty { null }
            }
            for ((k, v) in pipe) StreamOpts.putHeader(h, k, v)

            val tvgName = attrs["tvg-name"]?.trim()?.ifEmpty { null }
            val display = title.ifEmpty { tvgName ?: nameFromUrl(url) }
            val group = attrs["group-title"]?.trim()?.ifEmpty { null } ?: grp?.ifEmpty { null } ?: "—"
            val logo = (attrs["tvg-logo"]?.ifBlank { null } ?: attrs["logo"]?.ifBlank { null } ?: img?.ifBlank { null })?.trim()?.let { resolve(it, rel) }
            val radio = attrs["radio"].let { it.equals("true", true) || it == "1" }
            val lower = url.lowercase().substringBefore('?').substringBefore('#')
            val ext = lower.substringAfterLast('/').substringAfterLast('.', "")
            val type = (attrs["tvg-type"] ?: attrs["type"])?.trim()?.lowercase()
            // the two regexes cost a third of the parse: each only runs where it can match (a live entry never needs them)
            val xt = if ("/movie" in lower || "/series" in lower) xtreamVod.find(lower)?.groupValues?.get(1) else null
            val seriesType = type == "series" || type == "serie" || type == "tvshow" || type == "episode"
            val episodeMatch = if ((xt != null || seriesType || ext in vodExt) && mayBeEpisode(display)) episodeRe.find(display) else null
            val kind = when {
                radio || type == "live" || type == "radio" || type == "stream" -> Entry.LIVE
                seriesType -> Vod.EPISODE
                type == "movie" || type == "movies" || type == "vod" -> Vod.MOVIE
                xt == "series" -> Vod.EPISODE
                xt != null -> Vod.MOVIE
                "/live/" in lower -> Entry.LIVE
                ext in vodExt -> if (episodeMatch != null) Vod.EPISODE else Vod.MOVIE
                else -> Entry.LIVE
            }
            val lang = attrs["tvg-language"]?.ifBlank { null }
            val country = attrs["tvg-country"]?.ifBlank { null }
            val shiftMin = (attrs["tvg-shift"]?.ifBlank { null } ?: hShift)?.let { shiftMinutes(it) } ?: 0

            if (kind == Entry.LIVE) {
                num++
                val given = number(attrs["tvg-chno"]) ?: number(attrs["channel-number"]) ?: number(attrs["tvg-num"])
                if (given != null) numbered++
                val chno = given ?: num
                val ownType = attrs["catchup"] ?: attrs["catchup-type"]
                var cu = normCatchup(ownType ?: hCatchup)
                val ownDays = attrs["catchup-days"] ?: attrs["timeshift"] ?: attrs["tvg-rec"]
                var days = number(ownDays ?: hDays) ?: 0
                // days without a type: a source is the provider's address, else the live address tells (Catchup "auto")
                if (cu == null && days > 0) cu = if (attrs["catchup-source"].isNullOrBlank() && hCatchupSrc.isNullOrBlank()) "auto" else "shift"
                // catchup-days="0" on the channel itself turns off the archive the header gives every channel
                if (ownDays != null && number(ownDays) == 0 && ownType == null) cu = null
                // a type without a number of days: the archive of a week, as IPTV players take it
                if (cu != null && days <= 0) days = DEFAULT_CATCHUP_DAYS
                val src = attrs["catchup-source"]?.ifBlank { null } ?: hCatchupSrc?.ifBlank { null }
                // same name twice (backup streams) must not merge their favorite state
                var key = "m:$display"
                val n = seen.inc(hash(display))
                if (n > 1) key += "#$n"
                var more = n
                while (keys.inc(hash(key)) > 1) key = "m:$display#${++more}"
                val parental = attrs["parent-code"]?.trim()?.let { it.isNotEmpty() && it != "0" } == true ||
                    attrs["censored"]?.trim().let { it == "1" || it.equals("true", true) }
                if (parental) res.locked += key
                val opts = StreamOpts(h, drm, manifest, shiftMin).takeIf { !it.isEmpty }
                w.add(Entry(Entry.LIVE, chno, display, logo, group, url, attrs["tvg-id"]?.trim()?.ifEmpty { null }, tvgName,
                    cu, if (cu != null) days else 0, src, key, opts, parental, radio, lang, country, duration,
                    null, 0, 0, null, ext))
                res.channels++
            } else {
                // headers travel with the address: everything that plays a film or an episode gets them
                val playUrl = withHeaders(url, h)
                val year = attrs["year"]?.ifBlank { null } ?: attrs["tvg-year"]?.ifBlank { null } ?: (if (mayHaveYear(display)) yearRe.find(display)?.groupValues?.get(1) else null)
                if (kind == Vod.EPISODE) {
                    val series = episodeMatch?.groupValues?.get(1)?.trim()?.trimEnd('-', '_', '.', ':', '|')?.trim()?.ifBlank { null } ?: display
                    w.add(Entry(Vod.EPISODE, 0, display, logo, group, playUrl, null, tvgName, null, 0, null, "", null, false, false, lang, country,
                        duration, series, episodeMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0, episodeMatch?.groupValues?.get(3)?.toIntOrNull() ?: 0, year, ext))
                } else {
                    w.add(Entry(Vod.MOVIE, 0, display, logo, group, playUrl, null, tvgName, null, 0, null, "", null, false, false, lang, country,
                        duration, null, 0, 0, year, ext))
                }
                res.vods++
            }
            attrs = emptyMap(); title = ""; duration = -1.0; grp = null; img = null; headers = null; kodi = null
        }
        if (hlsTags && base != null) {
            res.hls = true
            val n = name?.ifBlank { null } ?: nameFromUrl(base)
            w.add(Entry(Entry.LIVE, 1, n, null, "—", base, null, null, null, 0, null, "m:$n", null, false, false, null, null, -1.0, null, 0, 0, null, "m3u8"))
            res.channels = 1
        }
        res.epgUrl = epg.joinToString(",")
        res.latin1 = lines.latin
        res.cut = afterInfo && !res.hls
        res.chnoPartial = !res.hls && numbered in 1 until res.channels
        return res
    }

    class Extinf(val duration: Double, val attrs: Map<String, String>, val title: String)

    /** Duration, attributes and display name of an #EXTINF line. */
    fun extinf(line: String): Extinf {
        val colon = line.indexOf(':')
        if (colon < 0) return Extinf(-1.0, emptyMap(), "")
        var i = colon + 1
        val n = line.length
        while (i < n && line[i].isWhitespace()) i++
        val ds = i
        while (i < n && !line[i].isWhitespace() && line[i] != ',') i++
        val duration = line.substring(ds, i).toDoubleOrNull() ?: -1.0
        val out = HashMap<String, String>()
        val title = readAttributes(line, i, out, true)
        return Extinf(duration, out, title)
    }

    /** key="value" pairs of an #EXTINF / #EXTM3U line ([from]: where they may start). */
    fun attributes(line: String, from: Int = -1): HashMap<String, String> {
        val out = HashMap<String, String>()
        if (from >= 0) readAttributes(line, from, out, false)
        else if (line.startsWith("#EXTINF", true)) return HashMap(extinf(line).attrs)
        else readAttributes(line, if (line.startsWith("#EXTM3U", true)) 7 else 0, out, false)
        return out
    }

    /** The display name of an #EXTINF line. */
    fun titleOf(line: String): String = extinf(line).title

    /**
     * Reads attributes from [start] into [out] (keys lowercased; a duplicate with a value replaces the earlier one,
     * an empty duplicate does not). Quotes " or ', unquoted values, spaces around '='. With [extinf], a comma outside
     * quotes ends them and the rest is the name (unless more attributes follow it); returns that name.
     */
    private fun readAttributes(line: String, start: Int, out: HashMap<String, String>, extinf: Boolean): String {
        var i = start
        val n = line.length
        while (i < n) {
            val c = line[i]
            if (c.isWhitespace()) { i++; continue }
            if (c == ',') {
                if (!extinf) { i++; continue }
                // some writers put the attributes after the comma, or split them with one
                if (hasEquals(line, i + 1, minOf(n, i + 80)) && attrAhead.containsMatchIn(line.substring(i + 1, minOf(n, i + 80)))) { i++; continue }
                return line.substring(i + 1).trim()
            }
            val ks = i
            while (i < n && line[i] != '=' && !line[i].isWhitespace() && line[i] != ',' && line[i] != '"' && line[i] != '\'') i++
            val key = line.substring(ks, i)
            var j = i
            while (j < n && line[j].isWhitespace()) j++
            if (j >= n || line[j] != '=' || key.isEmpty()) {
                // a word that is not an attribute (a name without its comma...): skipped
                if (i == ks) i++
                continue
            }
            j++
            while (j < n && line[j].isWhitespace()) j++
            val value: String
            if (j < n && (line[j] == '"' || line[j] == '\'')) {
                val q = line[j]
                val end = line.indexOf(q, j + 1)
                if (end < 0) {
                    // unclosed quote: up to the next comma
                    val comma = line.indexOf(',', j + 1).let { if (it < 0) n else it }
                    value = line.substring(j + 1, comma); i = comma
                } else { value = line.substring(j + 1, end); i = end + 1 }
            } else {
                var e = j
                while (e < n && !line[e].isWhitespace() && line[e] != ',') e++
                value = line.substring(j, e); i = e
            }
            val k = key.lowercase()
            val v = value.trim()
            if (v.isNotEmpty() || k !in out) out[k] = v
        }
        return ""
    }

    /** "http://host/a.ts|User-Agent=VLC&Referer=x" -> address and user agent (null when none). */
    fun splitUrl(line: String): Pair<String, String?> {
        val (u, h) = splitHeaders(line)
        return u to h.entries.firstOrNull { it.key == StreamOpts.UA }?.value?.ifBlank { null }
    }

    /**
     * Kodi style "url|User-Agent=...&Referer=...&Cookie=..." (values URL-encoded or not, options also separated by
     * '|'): the address and its headers. Anything that is not Name=value after the bar keeps the line as it is.
     */
    fun splitHeaders(line: String): Pair<String, Map<String, String>> {
        val bar = line.indexOf('|')
        if (bar <= 0) return line to emptyMap()
        val opts = line.substring(bar + 1)
        val h = LinkedHashMap<String, String>()
        for (opt in opts.split('&', '|')) {
            if (opt.isBlank()) continue
            val eq = opt.indexOf('=')
            if (eq <= 0) continue
            val v = unescape(opt.substring(eq + 1).trim())
            if (v.isNotEmpty()) StreamOpts.putHeader(h, opt.substring(0, eq).trim(), v)
        }
        // a bar that is part of the address
        if (h.isEmpty()) return (if (opts.isBlank()) line.substring(0, bar).trim() else line) to emptyMap()
        return line.substring(0, bar).trim() to h
    }

    /** The address with its headers in the Kodi form, values URL-encoded (what [splitHeaders] reads back). */
    fun withHeaders(url: String, h: Map<String, String>): String {
        if (h.isEmpty()) return url
        return url + "|" + h.entries.joinToString("&") { (k, v) -> k + "=" + java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20") }
    }

    /** %XX decoding that leaves '+' alone (user agents and cookies keep theirs); the text as it is when not valid. */
    fun unescape(v: String): String {
        if ('%' !in v) return v
        return try {
            val out = java.io.ByteArrayOutputStream(v.length)
            var i = 0
            while (i < v.length) {
                val c = v[i]
                if (c == '%') {
                    if (i + 2 >= v.length) return v
                    val hi = Character.digit(v[i + 1], 16); val lo = Character.digit(v[i + 2], 16)
                    if (hi < 0 || lo < 0) return v
                    out.write((hi shl 4) or lo); i += 3
                } else { out.write(c.toString().toByteArray(Charsets.UTF_8)); i++ }
            }
            out.toString("UTF-8")
        } catch (_: Exception) { v }
    }

    /** An address relative to the playlist's (http(s), file:// or a file path) made absolute; others as they are. */
    fun resolve(u: String, base: String?): String {
        if (base == null || u.isEmpty() || hasScheme(u) && !u.startsWith("//")) return u
        if (base.startsWith("http://", true) || base.startsWith("https://", true) || base.startsWith("file:", true)) {
            return try { java.net.URI(base.replace(" ", "%20").replace("|", "%7C")).resolve(u.replace(" ", "%20")).toString() } catch (_: Exception) {
                if (u.startsWith("/")) base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/') + u
                else base.substringBefore('?').substringBeforeLast('/') + "/" + u
            }
        }
        if (base.startsWith("/") && !u.startsWith("/")) return java.io.File(java.io.File(base).parentFile, u).path
        return u
    }

    /**
     * A line that can be an address: a scheme, a path, or (when [relative] ones are expected: after an #EXTINF, or
     * in a list on the device) a file name next to the playlist. Markup ("</body>", "<br/>") never is, nor is a
     * sentence of an error page ("Forbidden.", "404.html") that comes without its #EXTINF.
     */
    internal fun looksLikeUrl(s: String, relative: Boolean): Boolean {
        if (s.isEmpty() || s[0] == '<' || s.none { !it.isWhitespace() }) return false
        if (hasScheme(s)) return s.none { it.isWhitespace() } || "://" in s.substringBefore(' ')
        if (s.startsWith("//") || s.startsWith("/") && s.none { it.isWhitespace() || it == '>' }) return true
        return relative && s.none { it == '<' || it == '>' } && (s.startsWith("/") || s.none { it.isWhitespace() } && ('.' in s || '/' in s))
    }

    /** Name of an entry that has none: the file name of the address without its extension, else the host. */
    fun nameFromUrl(url: String): String {
        val path = url.substringBefore('|').substringBefore('?').substringBefore('#').trimEnd('/')
        var seg = unescape(path.substringAfterLast('/'))
        val dot = seg.lastIndexOf('.')
        if (dot > 0 && seg.substring(dot + 1).lowercase() in mediaExt) seg = seg.substring(0, dot)
        if (seg.isBlank() || "://" in path && path.substringAfter("://").indexOf('/') < 0) seg = path.substringAfter("://").substringBefore('/').substringBefore(':')
        return seg.removePrefix("@").ifBlank { url }
    }

    /** tvg-shift in hours ("+1", "-2.5", "1,5") -> minutes. */
    fun shiftMinutes(s: String): Int? = s.trim().replace(',', '.').removePrefix("+").toDoubleOrNull()?.let { Math.round(it * 60).toInt() }

    private fun number(s: String?): Int? {
        val t = s?.trim() ?: return null
        return t.toIntOrNull() ?: t.toDoubleOrNull()?.toInt()
    }

    /** Catch-up type as Catchup knows it; null for none. */
    fun normCatchup(s: String?): String? = when (val t = s?.trim()?.lowercase()) {
        null, "", "0", "none", "disabled", "false" -> null
        "timeshift" -> "shift"
        // "catchup=1": an archive, of no stated form
        "1", "true", "auto" -> "auto"
        "flussonic-hls", "flussonic-ts", "flussonic", "fs", "xc", "default", "append", "shift", "vod" -> t
        else -> t
    }

    private fun hash(s: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (ch in s) { h = h xor ch.code.toLong(); h *= 0x100000001b3L }
        return h
    }

    /** Open addressing long -> count map (the names seen so far, a few bytes each). */
    private class LongIntMap {
        private var keys = LongArray(1024)
        private var vals = IntArray(1024)
        private var size = 0

        fun inc(k0: Long): Int {
            val k = if (k0 == 0L) 1L else k0
            if (size * 2 >= keys.size) grow()
            val m = keys.size - 1
            var i = (k xor (k ushr 29)).toInt() and m
            while (true) {
                if (keys[i] == 0L) { keys[i] = k; vals[i] = 1; size++; return 1 }
                if (keys[i] == k) return ++vals[i]
                i = (i + 1) and m
            }
        }

        private fun grow() {
            val ok = keys; val ov = vals
            keys = LongArray(ok.size * 2); vals = IntArray(ok.size * 2)
            val m = keys.size - 1
            for (j in ok.indices) {
                val k = ok[j]; if (k == 0L) continue
                var i = (k xor (k ushr 29)).toInt() and m
                while (keys[i] != 0L) i = (i + 1) and m
                keys[i] = k; vals[i] = ov[j]
            }
        }
    }

    /**
     * Lines of a byte stream, ended by LF, CRLF or CR. UTF-8 (a byte order mark is dropped); a line that is not valid
     * UTF-8 is read as Windows-1252 (Latin-1 lists), that line alone. UTF-16 with its byte order mark too.
     */
    class Lines(private val input: InputStream, private val first: ((Int, String) -> Unit)? = null) {
        companion object {
            /** the longest line kept: an #EXTINF with an inline logo of a few hundred KB still fits */
            const val MAX_LINE = 1 shl 20
            /** read without a single entry (bytes, or time while bytes keep coming): a stream, not a list */
            const val MAX_IDLE_BYTES = 32L shl 20
            const val MAX_IDLE_MS = 180_000L
        }
        private var idle = 0L
        private var since = System.nanoTime()
        /** an entry was read: what comes is a list */
        fun entry() { idle = 0; since = System.nanoTime() }
        private val buf = ByteArray(256 * 1024)
        private var pos = 0
        private var lim = 0
        private var line = ByteArray(1024)
        private var len = 0
        private var skipLf = false
        private var started = false
        /** the first byte that is not blank was shown to [first] */
        private var peeked = false
        private var utf16: BufferedReader? = null
        var latin = false; private set
        private val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        private val cp1252: Charset = try { Charset.forName("windows-1252") } catch (_: Exception) { Charsets.ISO_8859_1 }

        private fun fill(): Boolean {
            if (pos < lim) return true
            val r = input.read(buf)
            pos = 0; lim = if (r > 0) r else 0
            idle += lim
            if (first != null && lim > 0 && (idle > MAX_IDLE_BYTES || (System.nanoTime() - since) / 1_000_000 > MAX_IDLE_MS)) throw NotPlaylist("no entry")
            return lim > 0
        }

        fun next(): String? {
            if (!started) {
                started = true
                if (fill()) {
                    // byte order marks
                    if (lim - pos >= 3 && buf[pos] == 0xEF.toByte() && buf[pos + 1] == 0xBB.toByte() && buf[pos + 2] == 0xBF.toByte()) pos += 3
                    else if (lim - pos >= 2 && (buf[pos] == 0xFF.toByte() && buf[pos + 1] == 0xFE.toByte() || buf[pos] == 0xFE.toByte() && buf[pos + 1] == 0xFF.toByte())) {
                        val rest = java.io.SequenceInputStream(java.io.ByteArrayInputStream(buf, pos, lim - pos), input)
                        utf16 = BufferedReader(InputStreamReader(rest, Charsets.UTF_16), 64 * 1024)
                    }
                }
            }
            utf16?.let { return it.readLine()?.removePrefix("\uFEFF") }
            len = 0
            var any = false
            while (true) {
                if (!fill()) return if (any) text() else null
                if (skipLf) { skipLf = false; if (buf[pos] == '\n'.code.toByte()) { pos++; continue } }
                var i = pos
                while (i < lim) { val b = buf[i]; if (b == 10.toByte() || b == 13.toByte()) break; i++ }
                if (!peeked && first != null) for (k in pos until i) {
                    val b = buf[k].toInt() and 0xff
                    if (b == ' '.code || b == '\t'.code) continue
                    peeked = true
                    first.invoke(b, String(buf, k, minOf(40, i - k), Charsets.ISO_8859_1))
                    break
                }
                append(pos, i - pos); any = true
                if (i < lim) {
                    skipLf = buf[i] == 13.toByte()
                    pos = i + 1
                    return text()
                }
                pos = lim
            }
        }

        /** Adds to the line up to [MAX_LINE] bytes; the rest of a longer line is passed over (no entry is that long). */
        private fun append(from: Int, n0: Int) {
            val n = minOf(n0, MAX_LINE - len)
            if (n <= 0) return
            if (len + n > line.size) line = line.copyOf(minOf(MAX_LINE, maxOf(line.size * 2, len + n)))
            System.arraycopy(buf, from, line, len, n)
            len += n
        }

        private fun text(): String {
            var ascii = true
            for (k in 0 until len) if (line[k] < 0) { ascii = false; break }
            if (ascii) return String(line, 0, len, Charsets.ISO_8859_1)
            // decided line by line: one broken line (lists glued together) must not turn every later name into mojibake
            try { return utf8.decode(ByteBuffer.wrap(line, 0, len)).toString() } catch (_: CharacterCodingException) { latin = true }
            return String(line, 0, len, cp1252)
        }
    }
}
