package com.thoxy.teluma.data

import java.text.Normalizer

/**
 * A film's name as panels write it, taken apart: "FR - Inception (2010) 4K VOSTFR" is "inception", 2010, [FR, 4K, VOSTFR].
 * What [FilmMatch] and [NameClean] do with regular expressions for a few names, in one walk of the text: it runs on
 * every title of a list of 100,000 when the list is stored (vod.fk).
 */
object FilmName {
    class Parts(/** letters and digits of the title, lower case, no accents */ val key: String, /** 0: the name does not say */ val year: Int,
                /** quality and language words, as shown ("4K", "VOSTFR", "FR") */ val tags: List<String>, /** other words in brackets at the end ("Director's Cut") */ val edition: String?)

    private const val BARS = "|│┃┆▎▏•●◉★►▶»➾"

    /** quality words -> the one shown; "" is taken off without being shown */
    internal val QUALITY = mapOf("4K" to "4K", "UHD" to "4K", "2160P" to "4K", "ULTRAHD" to "4K", "8K" to "8K", "FHD" to "1080p", "1080P" to "1080p", "1080I" to "1080p", "FULLHD" to "1080p",
        "HD" to "HD", "720P" to "HD", "SD" to "SD", "480P" to "SD", "576P" to "SD", "HDR" to "HDR", "HDR10" to "HDR", "HDR10+" to "HDR", "DV" to "Dolby Vision",
        "HEVC" to "HEVC", "H265" to "HEVC", "H.265" to "HEVC", "X265" to "HEVC", "H264" to "", "H.264" to "", "X264" to "", "WEB-DL" to "", "WEBDL" to "", "WEBRIP" to "", "WEB" to "",
        "BLURAY" to "", "BLU-RAY" to "", "BRRIP" to "", "BDRIP" to "", "DVDRIP" to "", "HDRIP" to "", "HDTV" to "", "REMUX" to "Remux", "HQ" to "", "LQ" to "", "60FPS" to "60 fps",
        "CAM" to "CAM", "HDCAM" to "CAM", "TS" to "TS", "HDTS" to "TS", "IMAX" to "IMAX", "3D" to "3D", "ATMOS" to "Atmos")
    internal val LANGUAGE = mapOf("VF" to "VF", "VFF" to "VFF", "VFQ" to "VFQ", "VFI" to "VFI", "VF2" to "VF2", "TRUEFRENCH" to "VFF", "FRENCH" to "VF", "VO" to "VO", "VOST" to "VOST", "VOSTFR" to "VOSTFR",
        "SUBFRENCH" to "VOSTFR", "VOSTA" to "VOSTA", "VOSTEN" to "VOSTEN", "MULTI" to "MULTI", "MULTI-SUB" to "MULTI-SUB", "MULTISUB" to "MULTI-SUB", "DUAL" to "DUAL", "DUBBED" to "DUB", "DUB" to "DUB", "SUBBED" to "SUB", "SUB" to "SUB")
    /** words of real titles too: only in capitals, or in brackets */
    private val CAPITALS = hashSetOf("SD", "DV", "WEB", "CAM", "TS", "3D", "IMAX", "ATMOS", "VO", "FRENCH", "DUAL", "DUBBED", "DUB", "SUBBED", "SUB", "MULTI", "REMUX", "HQ", "LQ")

    private fun tag(w: String): String? = w.uppercase().let { QUALITY[it] ?: LANGUAGE[it] }
    /** [w] is a tag where it stands bare in the name */
    private fun bareTag(w: String): String? = tag(w)?.takeIf { w.uppercase() !in CAPITALS || w == w.uppercase() }
    private fun country(w: String) = w.length in 2..5 && w in NameClean.COUNTRIES
    private fun space(c: Char) = c == ' ' || c == '\u00a0' || c == '\t'
    private fun loose(c: Char) = space(c) || c == '-' || c == '–' || c == '—' || c == '_' || c in BARS

    private fun yearIn(s: String, a: Int, b: Int): Int {
        if (b - a != 4) return 0
        var y = 0
        for (i in a until b) { val d = s[i] - '0'; if (d !in 0..9) return 0; y = y * 10 + d }
        return if (y in 1880..2099) y else 0
    }

    fun key(name: String): String = parse(name).key

    /** [given]: the year the list gives beside the name (0: none): a bare number at the end is the year only when it may be that one */
    fun parse(name: String, given: Int = 0): Parts {
        var s = name
        for (c in name) if (c.code >= 128) { s = Normalizer.normalize(name, Normalizer.Form.NFKD); break }
        // "Film.2010.1080p": dots for spaces
        if (' ' !in s.trim() && s.count { it == '.' || it == '_' } > 1) s = s.replace('.', ' ').replace('_', ' ')
        var a = 0; var b = s.length
        var year = 0; var edition: String? = null
        val tags = ArrayList<String>(2)
        fun add(t: String) { if (t.isNotEmpty() && t !in tags) tags += t }
        fun left(from: Int): Boolean { for (i in from until b) if (s[i].isLetterOrDigit()) return true; return false }

        // ---- before the title: "FR - ", "|FR| ", "[4K] ", "FR-EN | "
        var coded = false
        while (true) {
            while (a < b && loose(s[a])) a++
            if (a >= b) break
            // "|IMAX UHD| Tenet": several tags between bars
            if (a > 0 && s[a - 1] in BARS) {
                var e = a
                while (e < b && e - a <= 14 && s[e] !in BARS) e++
                val words = if (e < b && e - a <= 14 && left(e + 1)) s.substring(a, e).split(' ').filter { it.isNotEmpty() } else emptyList()
                if (words.size > 1 && words.all { tag(it) != null }) { words.forEach { add(tag(it)!!) }; a = e + 1; continue }
            }
            // "(AR) FHD Title", "FHD (AR) Title"
            var q = a
            while (q < b && !space(s[q])) q++
            if (q < b && left(q + 1) && s.substring(a, q).let { it == it.uppercase() && it in QUALITY && it !in CAPITALS }) {
                var n = q
                while (n < b && space(s[n])) n++
                val close = if (n < b && s[n] == '(') s.indexOf(')', n) else -1
                if (coded || close > 0 && country(s.substring(n + 1, close).trim())) { add(QUALITY.getValue(s.substring(a, q))); a = n; continue }
            }
            if (s[a] == '[' || s[a] == '(') {
                val e = s.indexOf(if (s[a] == '[') ']' else ')', a)
                if (e < 0 || e - a > 12 || !left(e + 1)) break
                val w = s.substring(a + 1, e).trim()
                val t = tag(w)
                if (t != null) add(t) else if (country(w) || w == "VIP") add(if (w == "VIP") "" else w) else break
                a = e + 1; coded = true
                continue
            }
            var e = a
            while (e < b && e - a < 10 && (s[e] in 'A'..'Z' || s[e] in '0'..'9' || s[e] == '-' && e + 1 < b && !space(s[e + 1]))) e++
            if (e - a < 2 || e >= b) break
            val w = s.substring(a, e)
            var n = e
            while (n < b && space(s[n])) n++
            if (n >= b || !left(n + 1)) break
            val t = tag(w); val codes = w.split('-')
            val known = t != null || codes.all(::country)
            val prefix = when {
                s[n] in BARS -> known || w.length <= 5 && w.all { it in 'A'..'Z' }
                s[n] == ':' -> known
                s[n] == '-' || s[n] == '–' -> known && n > e && n + 1 < b && space(s[n + 1])
                else -> false
            }
            if (!prefix) break
            if (t != null) add(t) else codes.filter(::country).forEach(::add)
            a = n + 1
        }

        // ---- after it, from the end: "(2010)", "[VOSTFR]", "4K", "- 1080p", "| FR"
        var bracketYear = false
        while (true) {
            while (b > a && (loose(s[b - 1]) || s[b - 1] == '.')) b--
            if (b <= a) break
            val last = s[b - 1]
            if (last == ')' || last == ']') {
                val o = s.lastIndexOf(if (last == ')') '(' else '[', b - 1)
                if (o <= a) break
                val y = s.substring(o + 1, b - 1).trim().let { yearIn(it, 0, it.length) }
                if (y > 0) { if (year == 0) { year = y; bracketYear = true } }
                else {
                    val words = s.substring(o + 1, b - 1).split(' ', ',', '/', '|', '+', '-').filter { it.isNotEmpty() }
                    val whole = tag(s.substring(o + 1, b - 1).trim())
                    if (whole != null) add(whole)
                    else if (words.isNotEmpty() && words.all { tag(it) != null || country(it) }) words.forEach { add(tag(it) ?: it) }
                    else if (words.isNotEmpty() && edition == null) edition = Normalizer.normalize(s.substring(o + 1, b - 1).trim(), Normalizer.Form.NFC)
                }
                b = o
                continue
            }
            var o = b
            while (o > a && !space(s[o - 1]) && s[o - 1] !in BARS && s[o - 1] != ')' && s[o - 1] != ']') o--
            if (o <= a) break
            val w = s.substring(o, b)
            // "FHD2023"
            if (w.length > 6 && year == 0) { val y = yearIn(w, w.length - 4, w.length); val q = if (y > 0) bareTag(w.dropLast(4)) else null; if (q != null) { year = y; add(q); b = o; continue } }
            val t = bareTag(w)
            if (t != null) {
                add(t); b = o
                // "FULL HD", "ULTRA HD"
                if (t == "HD") { while (b > a && space(s[b - 1])) b--
                    for ((x, q) in TWO) if (b - x.length > a && s.regionMatches(b - x.length, x, 0, x.length, true) && space(s[b - x.length - 1])) { b -= x.length; tags.remove("HD"); add(q) } }
                continue
            }
            if (country(w)) {
                var p = o - 1
                while (p > a && space(s[p])) p--
                if (s[p] in BARS || s[p] == '-' && p > a && space(s[p - 1])) { add(w); b = o; continue }
            }
            val y = yearIn(s, o, b)
            // "Blade Runner 2049", "Wonder Woman 1984 (2020)" keep their number
            if (y > 0 && !bracketYear && year == 0 && (y == given || given == 0 && y <= NEAR)) { year = y; b = o; continue }
            break
        }

        val out = StringBuilder(b - a)
        var i = a
        while (i < b) {
            val c = s[i]
            // a year or a tag in brackets inside the name is not part of it either
            if ((c == '(' || c == '[') && i > a) {
                val e = s.indexOf(if (c == '(') ')' else ']', i)
                if (e in i until b) {
                    val w = s.substring(i + 1, e).trim()
                    val y = yearIn(w, 0, w.length); val t = tag(w)
                    if (y > 0) { if (year == 0) year = y; i = e + 1; continue }
                    if (t != null) { add(t); i = e + 1; continue }
                }
            }
            when {
                c in 'a'..'z' || c in '0'..'9' -> out.append(c)
                c in 'A'..'Z' -> out.append(c + 32)
                c == '+' -> out.append("plus")
                c == '&' -> out.append("and")
                c.code < 128 -> {}
                c == 'œ' || c == 'Œ' -> out.append("oe")
                c == 'æ' || c == 'Æ' -> out.append("ae")
                c == 'ß' -> out.append("ss")
                c == 'ø' || c == 'Ø' -> out.append('o')
                c == 'ł' || c == 'Ł' -> out.append('l')
                Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> {}
                c.isLetterOrDigit() -> out.append(c.lowercaseChar())
            }
            i++
        }
        return Parts(out.toString().ifEmpty { name.trim().lowercase() }, if (given > 0) given else year, tags, edition)
    }

    /** a bare number at the end up to this one is taken for a year when nothing says otherwise */
    private const val NEAR = 2035
    private val TWO = listOf("FULL" to "1080p", "ULTRA" to "4K")
}
