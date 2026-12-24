package com.thoxy.teluma.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Builds the archive address of a past programme for each catch-up flavour found in playlists. */
object Catchup {
    /**
     * [offsetSec] shifts the start (Playlist > Replay > start offset); [xtream] is the account of an Xtream Codes
     * playlist. Null when the channel has no catch-up or lacks what its type needs.
     */
    fun url(c: Channel, p: Program, now: Long, offsetSec: Int, xtream: Xtream?, zone: TimeZone = xtream?.zone ?: TimeZone.getDefault()): String? =
        urls(c, p, now, offsetSec, xtream, zone).firstOrNull()

    /**
     * Every plausible archive address of [p], best first: the player tries the next one when one fails (a type
     * guessed from the days alone, a Flussonic server of another version, a link whose last part is the stream).
     * Empty when the channel has no catch-up or lacks what its type needs.
     */
    fun urls(c: Channel, p: Program, now: Long, offsetSec: Int, xtream: Xtream?, zone: TimeZone = xtream?.zone ?: TimeZone.getDefault()): List<String> {
        if (!c.hasCatchup) return emptyList()
        val start = p.start + offsetSec * 1000L
        val end = minOf(p.stop, now)
        val dur = ((end - start) / 1000).coerceAtLeast(60)
        // whole minutes, rounded up: a 59 min 30 s programme asks for 60, its end is not cut
        val minutes = ((p.stop - start + 59_999) / 60_000).toInt().coerceAtLeast(1)
        if (c.catchup == "xc" && xtream != null && c.sid != null) return listOf(xtream.timeshiftUrl(c.sid, start, minutes), xtream.timeshiftPhpUrl(c.sid, start, minutes))
        // the portal's archive goes by programme: the link is made when it is played (Stalker.resolve)
        if (c.catchup == "stalker") return listOfNotNull(c.sid?.let { Stalker.link("archive", "ch" to it, "start" to "${start / 1000}") })
        val src = c.catchupSrc
        // the source as a whole address, or added to the live one when it is only a path / query
        fun source() = src?.let { if ("://" in it) template(it, start, end, now) else join(c.url, template(it, start, end, now)) }
        val shift = join(c.url, "utc=${start / 1000}&lutc=${now / 1000}")
        val out = when (c.catchup) {
            // Xtream Codes archive of an M3U channel: the account is in its address
            "xc" -> listOfNotNull(xcFromUrl(c.url, start, minutes, zone), source())
            "flussonic", "flussonic-hls", "flussonic-ts", "fs" ->
                listOfNotNull(source()) + flussonicAll(c.url, c.catchup == "flussonic-ts", start / 1000, dur, (now - start) / 1000)
            // the source is added to the live address
            "append" -> listOfNotNull(src?.let { join(c.url, template(it, start, end, now)) })
            // the source is the whole archive address ("vod": the same, played as a recording)
            "default", "vod" -> listOfNotNull(src?.let { template(it, start, end, now) })
            // days of archive but no type: the address tells (Xtream form, Flussonic names), then utc / lutc
            "auto" -> listOfNotNull(source(), if (looksXtream(c.url)) xcFromUrl(c.url, start, minutes, zone) else null) +
                (if (looksFlussonic(c.url) && !edemRe.containsMatchIn(c.url)) flussonicAll(c.url, false, start / 1000, dur, (now - start) / 1000) else emptyList()) + shift
            // shift / timeshift / unknown: utc and lutc on the live address, after the provider's own source
            else -> listOfNotNull(source()) + shift
        }
        return out.distinct()
    }

    private val queryRe = Regex("^[A-Za-z_][\\w.-]*=")

    /** [add] put after the live address [url]: a query joins the one there is ("?" and "&" as they must be), a path is added as it is. */
    internal fun join(url: String, add: String): String {
        val query = add.startsWith("?") || add.startsWith("&") || queryRe.containsMatchIn(add)
        if (!query) return url + add
        val q = add.trimStart('?', '&')
        return if (q.isEmpty()) url else url + (if ('?' !in url) "?" else if (url.endsWith("?") || url.endsWith("&")) "" else "&") + q
    }

    /** EDEM / iLook links (/iptv/TOKEN/ID/index.m3u8): Flussonic names, but only utc / lutc give the past (else live TV) */
    private val edemRe = Regex("^https?://[^/]+/iptv/[^/]+/\\d+/index\\.m3u8", RegexOption.IGNORE_CASE)

    private val streamIdRe = Regex("^https?://[^/]+/(?:live/)?[^/]+/[^/]+/\\d+(?:\\.(?:ts|m3u8))?(?:\\?.*)?$", RegexOption.IGNORE_CASE)

    /** An address of three parts is an Xtream one only when the last is a stream number (http://h/a/b/news.m3u8 is not). */
    fun looksXtream(u: String): Boolean = streamIdRe.containsMatchIn(u)

    /** The live address ends as a Flussonic output does (index.m3u8, mono.m3u8, video.m3u8, mpegts). */
    fun looksFlussonic(u: String): Boolean {
        val file = u.substringBefore('?').trimEnd('/').substringAfterLast('/').lowercase()
        return file == "mpegts" || file == "index.m3u8" || file == "mono.m3u8" || file == "video.m3u8"
    }

    private val fsRe = Regex("^(https?://[^/]+)/(?:(.*)/)?([^/?]*?)(mpegts|\\.m3u8)(\\?.*)?$", RegexOption.IGNORE_CASE)

    /**
     * Flussonic archive: .../index.m3u8 -> .../index-START-DURATION.m3u8 (mono, video, tracks... alike),
     * .../mpegts -> .../timeshift_abs-START.ts; [ts] (flussonic-ts) asks MPEG-TS of an HLS address. Query kept.
     * An address of another shape: its last part is taken as an output name when there is a folder before it,
     * else as the stream (http://h/ch1 -> http://h/ch1/timeshift_abs-START.ts).
     */
    fun flussonic(u: String, ts: Boolean, startSec: Long, dur: Long): String = flussonicAll(u, ts, startSec, dur, 0).first()

    /** [flussonic] first, then the names other Flussonic versions use (archive-, index-, timeshift_rel-...). */
    fun flussonicAll(u: String, ts: Boolean, startSec: Long, dur: Long, agoSec: Long): List<String> {
        val span = "$startSec-$dur"
        val m = fsRe.find(u)
        if (m == null) {
            val q = u.indexOf('?').let { if (it < 0) "" else u.substring(it) }
            val path = u.substringBefore('?').trimEnd('/')
            val dir = path.substringBeforeLast('/')
            // the last part as an output of the stream before it, or as the stream itself
            val bases = listOfNotNull(dir.takeIf { '/' in it.substringAfter("://") }, path)
            return bases.flatMap { b -> listOf("$b/timeshift_abs-$startSec.ts", "$b/archive-$span.ts", "$b/archive-$span.m3u8", "$b/index-$span.m3u8") }
                .map { it + q }.distinct()
        }
        val (host, path, file, kind) = m.destructured
        val dir = if (path.isEmpty()) host else "$host/$path"
        val q = m.groupValues[5]
        val list = when {
            kind.equals("mpegts", true) -> listOf("$dir/timeshift_abs-$startSec.ts", "$dir/archive-$span.ts", "$dir/archive-$span.m3u8")
            ts -> listOf(if (file.isEmpty() || file == "index") "$dir/timeshift_abs-$startSec.ts" else "$dir/timeshift_abs_$file-$startSec.ts",
                "$dir/archive-$span.ts", "$dir/$file-$span.m3u8")
            else -> listOf("$dir/$file-$span.m3u8", "$dir/archive-$span.m3u8", "$dir/index-$span.m3u8",
                "$dir/${if (file.isEmpty() || file == "index") "" else "$file-"}timeshift_rel-$agoSec.m3u8")
        }
        return list.map { it + q }.distinct()
    }

    private val xcRe = Regex("^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/([^/.?]+)(\\.[a-z0-9]+)?(\\?.*)?$", RegexOption.IGNORE_CASE)

    /**
     * http://host/[live/]user/pass/id[.ts] -> http://host/timeshift/user/pass/MINUTES/Y-m-d:H-M/id.ts, the time in
     * the panel's [zone] (Xtream reads it as its own local time).
     */
    fun xcFromUrl(u: String, start: Long, minutes: Int, zone: TimeZone = TimeZone.getDefault()): String? {
        val m = xcRe.find(u) ?: return null
        val (host, user, pass, id) = m.destructured
        val ext = m.groupValues[5].ifEmpty { ".ts" }.let { if (it.equals(".m3u8", true)) it else ".ts" }
        return "$host/timeshift/$user/$pass/$minutes/${Xtream.timeshiftTime(start, zone)}/$id$ext"
    }

    /**
     * One placeholder: `${(b)pattern}` / `${(e)…}` / `${(n)…}` (the reference, OTT Navigator: a Java date pattern of the
     * start, end or now, local time), or `{name}` / `{name:arg}` with or without `$` (Kodi IPTV Simple and the
     * playlists that follow it).
     */
    private val placeholder = Regex("\\$?\\{(?:\\(([benBEN])\\)([^}]*)|([A-Za-z][A-Za-z-]*)(?::([^}]*))?)\\}")

    /**
     * Fills a catchup-source template, in one pass (a value put in is never read again as a placeholder).
     *  - UTC epoch seconds: start {utc} {start} ${start} {timestamp-start}; end {utcend} {end} ${end}; now {lutc} {now}
     *    ${now} {timestamp} ${timestamp}. With a format ({utc:Y-m-d H:M:S}, {end:HMS}, {lutc:…}) the time is written
     *    with the Y m d H M S letters, in UTC.
     *  - {duration} and {offset} (now - start) in seconds, {duration:60} / {offset:60} divided.
     *  - {Y} {m} {d} {H} {M} {S}: the start, UTC.
     *  - local time ([zone], the device's): {local:YmdHMS} / {localstart:…} the start, {localend:…}, {localnow:…}
     *    (Y m d H M S letters, "YmdHMS" when none is given), and `${(b)yyyyMMddHHmmss}` / `${(e)…}` / `${(n)…}`
     *    with a Java date pattern.
     * Unknown names are left as they are.
     */
    fun template(t: String, start: Long, end: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): String {
        if ('{' !in t) return t
        val s = start / 1000; val e = end / 1000; val n = now / 1000
        return placeholder.replace(t) { m ->
            val local = m.groupValues[1]
            if (local.isNotEmpty()) {
                val at = when (local.lowercase()) { "b" -> start; "e" -> end; else -> now }
                return@replace try { SimpleDateFormat(m.groupValues[2], Locale.US).apply { timeZone = zone }.format(Date(at)) } catch (_: Exception) { m.value }
            }
            val name = m.groupValues[3]
            val arg = m.groupValues[4]
            val hasArg = m.value.contains(':')
            fun utc(ms: Long, sec: Long) = if (hasArg && arg.isNotEmpty()) date(arg, ms, UTC) else sec.toString()
            when (name) {
                "utc", "start", "timestamp-start" -> utc(start, s)
                "utcend", "end" -> utc(end, e)
                "lutc", "now", "timestamp" -> utc(now, n)
                "duration", "offset" -> {
                    val v = if (name == "duration") e - s else n - s
                    if (!hasArg) "$v" else arg.trim().toLongOrNull()?.takeIf { it > 0 }?.let { "${v / it}" } ?: m.value
                }
                "Y", "m", "d", "H", "M", "S" -> if (hasArg) m.value else date(name, start, UTC)
                "local", "localstart" -> date(arg.ifEmpty { "YmdHMS" }, start, zone)
                "localend" -> date(arg.ifEmpty { "YmdHMS" }, end, zone)
                "localnow" -> date(arg.ifEmpty { "YmdHMS" }, now, zone)
                else -> m.value
            }
        }
    }

    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /** [spec] in playlist notation (Y m d H M S, anything else as is), in [zone]. */
    private fun date(spec: String, ms: Long, zone: TimeZone): String {
        // one pass: converting letter by letter with replace() turned the month (m -> MM) into minutes (M -> mm)
        val sb = StringBuilder()
        for (ch in spec) when (ch) {
            'Y' -> sb.append("yyyy"); 'm' -> sb.append("MM"); 'd' -> sb.append("dd")
            'H' -> sb.append("HH"); 'M' -> sb.append("mm"); 'S' -> sb.append("ss")
            '\'' -> sb.append("''")
            else -> if (ch.isLetter()) sb.append('\'').append(ch).append('\'') else sb.append(ch)
        }
        return SimpleDateFormat(sb.toString(), Locale.US).apply { timeZone = zone }.format(Date(ms))
    }
}
