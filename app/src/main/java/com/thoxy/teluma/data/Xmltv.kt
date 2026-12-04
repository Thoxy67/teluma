package com.thoxy.teluma.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

/**
 * Streaming XMLTV parser. Keeps only programmes of channels we have, inside the time window,
 * and matches channels without a tvg-id by display name.
 */
object Xmltv {

    class State(channels: List<Channel>) {
        /** epg key -> channels using it */
        val wanted = HashMap<String, MutableList<Channel>>()
        /** normalized name -> channels without a usable epg id */
        val byName = HashMap<String, MutableList<Channel>>()
        val all = channels
        val updates = HashMap<Long, String>()
        val filled = HashSet<String>()      // keys already fed by a previous source
        init { for (c in channels) if (c.epg.isNotEmpty()) wanted.getOrPut(c.epg) { ArrayList() }.add(c) }
    }

    /** Where a guide goes (the database's [Db.EpgWriter]; tests count). */
    interface Sink {
        /** a channel of source [src] (its first display name) */
        fun channel(ch: String, name: String, src: String)
        /** EPG logo of channel [ch] */
        fun logo(ch: String, url: String)
        /** [ep]: season and episode ([packEp]), 0 when the guide gives none */
        fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String? = null, ep: Int = 0)
    }

    /** What one source held: its channels and programmes, and the programmes kept for this playlist. */
    data class Stats(val channels: Int, val programmes: Int, val kept: Int)

    /** A source that read without error yet holds no programme at all (an empty body, an HTML page): no guide. */
    class Empty : java.io.IOException("the guide holds no programme")

    /** Whether what a source gave may replace the guide: at least one programme (kept for us or not). */
    fun usable(s: Stats) = s.programmes > 0

    /** how long a programme without a stop time lasts when no later one on its channel tells */
    const val OPEN_END_MS = 3_600_000L

    /** A kept programme whose stop the guide did not give: it ends when the next one of its channel starts. */
    private class Open(val ch: String, val start: Long, val title: String, val desc: String?, val cat: String?, val ep: Int)

    /**
     * [srcName]: how Assign EPG names the source of its channels; [keepDesc]: descriptions are stored;
     * [parser]: the pull parser to read with (Android's own, unless a test gives one).
     */
    fun parse(input: InputStream, st: State, w: Sink, from: Long, to: Long, offsetMs: Long, srcName: String = "",
              keepDesc: Boolean = com.thoxy.teluma.App.prefs.epgDescriptions, parser: XmlPullParser? = null): Stats {
        val p = parser ?: Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // real-world guides carry undeclared entities (&nbsp;) and stray markup: keep going instead of losing the whole source
        try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
        // the HTML entities guides are full of (&eacute; &nbsp;) are no XML: name them, or the letters are lost.
        // Replacement texts are only accepted with DOCTYPE processing off (an XMLTV DOCTYPE declares nothing we need).
        try { p.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) } catch (_: Exception) {}
        p.setInput(input, null)
        try { for (i in ENTITIES.indices step 2) p.defineEntityReplacementText(ENTITIES[i], ENTITIES[i + 1]) } catch (_: Exception) {}
        val xmlChannels = HashMap<String, MutableList<String>>() // id -> display names
        val icons = HashMap<String, String>() // id -> <icon src>
        var resolved = false
        // channels no name matched yet, by normalised tvg-name and name: for <channel>s that come after programmes
        var late: HashMap<String, MutableList<Channel>>? = null
        val thisSource = HashSet<String>()
        // the same few category lists come back on every programme: their stored form is worked out once
        val catMemo = HashMap<String, String?>()
        val open = HashMap<String, Open>()
        var programmes = 0
        var kept = 0
        // programmes written, by channel, start minute and title: a guide listing one twice (merged grabs) gives it once
        val seen = LongSet()
        fun write(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) {
            if (stop <= start || stop < from || start > to) return
            if (duplicate(seen, ch, start, title)) return
            w.add(ch, start + offsetMs, stop + offsetMs, title, desc, cat, ep)
            thisSource += ch
            kept++
        }
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.name) {
                    "channel" -> {
                        val id = p.getAttributeValue(null, "id")?.lowercase()?.trim()
                        val names = ArrayList<String>()
                        var icon: String? = null
                        readChildren(p, "channel") { tag ->
                            when (tag) {
                                "display-name" -> names += p.nextText()
                                "icon" -> { if (icon == null) icon = p.getAttributeValue(null, "src")?.trim()?.ifEmpty { null }; skip(p) }
                                else -> skip(p)
                            }
                        }
                        if (id != null) {
                            xmlChannels[id] = names; icon?.let { icons[id] = it }
                            // a channel declared after the first programme: matched by name now (its earlier programmes are gone)
                            if (resolved) {
                                val l = late ?: unmatched(st, xmlChannels).also { late = it }
                                for (n in names + id.substringBeforeLast('.')) l.remove(norm(n))?.forEach { c -> if (c.epg != id && c.epg !in xmlChannels) assign(st, c, id) }
                            }
                        }
                    }
                    "programme" -> {
                        if (!resolved) { resolve(st, xmlChannels); resolved = true }
                        programmes++
                        val ch = p.getAttributeValue(null, "channel")?.lowercase()?.trim()
                        val start = time(p.getAttributeValue(null, "start"))
                        val stopAttr = p.getAttributeValue(null, "stop")
                        val stop = if (stopAttr.isNullOrBlank()) 0L else time(stopAttr)
                        // the programme before it on this channel had no stop: it ends here
                        if (ch != null && start != 0L && open.isNotEmpty()) open[ch]?.let { o ->
                            if (start > o.start) { open.remove(ch); write(o.ch, o.start, start, o.title, o.desc, o.cat, o.ep) }
                        }
                        val noStop = stop == 0L && start != 0L
                        // without a stop it may still end inside the window: read it, its end comes with the next one
                        if (ch == null || ch !in st.wanted || ch in st.filled || start == 0L || (!noStop && (stop <= start || stop < from)) || start > to) {
                            skip(p)
                        } else {
                            var title: String? = null
                            var desc: String? = null
                            var sub: String? = null
                            var cats: ArrayList<String>? = null
                            var epNs = 0
                            var epShown = 0
                            readChildren(p, "programme") { tag ->
                                when (tag) {
                                    "episode-num" -> {
                                        val sys = p.getAttributeValue(null, "system")?.trim()?.lowercase()
                                        val v = p.nextText()
                                        if (sys == "xmltv_ns") { if (epNs == 0) epNs = episodeNs(v) } else if (epShown == 0) epShown = episodeOnscreen(v)
                                    }
                                    "title" -> if (title == null) title = p.nextText() else skip(p)
                                    "sub-title" -> if (sub == null) sub = p.nextText() else skip(p)
                                    "desc" -> if (desc == null) desc = p.nextText() else skip(p)
                                    "category" -> p.nextText().trim().takeIf { it.isNotEmpty() }?.let { (cats ?: ArrayList<String>(2).also { l -> cats = l }).add(it) }
                                    else -> skip(p)
                                }
                            }
                            // the reference shows "title: sub-title" wherever it shows a title
                            val name = (title?.trim() ?: "").let { t -> sub?.trim()?.takeIf { it.isNotEmpty() }?.let { if (t.isEmpty()) it else "$t: $it" } ?: t }
                            val d = if (keepDesc) desc?.trim()?.ifEmpty { null } else null
                            val cat = cats?.let { l -> categories(l, catMemo) }
                            val ep = if (epNs != 0) epNs else epShown
                            if (noStop) {
                                // two programmes without stop in a row: the first ends where the second starts (done above)
                                open.put(ch, Open(ch, start, name, d, cat, ep))?.let { o -> write(o.ch, o.start, o.start + OPEN_END_MS, o.title, o.desc, o.cat, o.ep) }
                            } else write(ch, start, stop, name, d, cat, ep)
                        }
                    }
                }
            }
            ev = p.next()
        }
        // the last programme of a channel without a stop: it lasts an hour
        for (o in open.values) write(o.ch, o.start, o.start + OPEN_END_MS, o.title, o.desc, o.cat, o.ep)
        if (!resolved) resolve(st, xmlChannels)
        for ((id, names) in xmlChannels) w.channel(id, names.firstOrNull()?.trim()?.ifEmpty { null } ?: id, srcName)
        // logos of the channels we have (Appearance > Logos); a source listed first keeps its logo
        for ((id, src) in icons) if (id in st.wanted) w.logo(id, src)
        st.filled += thisSource
        return Stats(xmlChannels.size, programmes, kept)
    }

    /**
     * Whether a programme of [ch] with this [title] starting within a minute of [start] was written already (and, if
     * not, notes it). Titles are compared on their letters and digits only ("News." is "news").
     */
    private fun duplicate(seen: LongSet, ch: String, start: Long, title: String): Boolean {
        var t = 0
        for (c in title) if (c.isLetterOrDigit()) t = 31 * t + c.lowercaseChar().code
        val base = (ch.hashCode().toLong() * 1_000_003L + t) * 1_000_003L
        val min = Math.floorDiv(start, 60_000L)
        if ((base + min) in seen || (base + min - 1) in seen || (base + min + 1) in seen) return true
        seen.add(base + min)
        return false
    }

    /**
     * A set of longs kept in one array (open addressing, linear probing), for [duplicate]: a HashSet<Long> of a
     * million programmes held a boxed Long and a node for each, some 50 MB and a busy garbage collector.
     * 0 marks a free slot; the value 0 itself is kept aside.
     */
    internal class LongSet(capacity: Int = 1 shl 16) {
        private var keys = LongArray(Integer.highestOneBit(maxOf(capacity, 2) - 1) shl 1)
        private var size = 0
        private var hasZero = false

        val count get() = size + if (hasZero) 1 else 0

        private fun slot(v: Long, mask: Int): Int {
            val h = v * -7046029254386353131L
            return (h xor (h ushr 32)).toInt() and mask
        }

        operator fun contains(v: Long): Boolean {
            if (v == 0L) return hasZero
            val k = keys; val mask = k.size - 1
            var i = slot(v, mask)
            while (true) {
                val x = k[i]
                if (x == 0L) return false
                if (x == v) return true
                i = (i + 1) and mask
            }
        }

        /** true when [v] was not in the set yet */
        fun add(v: Long): Boolean {
            if (v == 0L) { val had = hasZero; hasZero = true; return !had }
            if ((size + 1) * 5L > keys.size * 3L) grow()
            if (put(keys, v)) { size++; return true }
            return false
        }

        private fun put(k: LongArray, v: Long): Boolean {
            val mask = k.size - 1
            var i = slot(v, mask)
            while (true) {
                val x = k[i]
                if (x == 0L) { k[i] = v; return true }
                if (x == v) return false
                i = (i + 1) and mask
            }
        }

        // at 60 % full: twice as many slots
        private fun grow() {
            val n = LongArray(keys.size * 2)
            for (x in keys) if (x != 0L) put(n, x)
            keys = n
        }
    }

    /** Season and episode in one number (season × 100000 + episode, each 0 when unknown); 0 for none. */
    fun packEp(season: Int, episode: Int): Int =
        if (season !in 0..20_000 || episode !in 0..99_999) 0 else season * 100_000 + episode
    fun season(ep: Int) = ep / 100_000
    fun episode(ep: Int) = ep % 100_000

    /** xmltv_ns "season.episode.part", counted from 0 and each "n/total" or empty: "0.4." is S1 E5, ".4." is E5. */
    fun episodeNs(v: String): Int {
        val parts = v.split('.')
        fun n(i: Int) = parts.getOrNull(i)?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it >= 0 }?.plus(1) ?: 0
        return packEp(n(0), n(1))
    }

    private val onscreenSE = Regex("(?i)\\bS(?:eason|aison)?\\s*(\\d{1,4})\\s*[,.:-]?\\s*E(?:p(?:isode|\\.)?)?\\s*(\\d{1,5})\\b")
    private val onscreenX = Regex("\\b(\\d{1,3})x(\\d{1,4})\\b")
    private val onscreenE = Regex("(?i)\\bE(?:p(?:isode|\\.)?)?\\s*(\\d{1,5})\\b")

    /** onscreen as guides write it: "S01E05", "S1 E5", "Season 1 Episode 5", "1x05", "E5", "Ep. 5". */
    fun episodeOnscreen(v: String): Int {
        onscreenSE.find(v)?.let { return packEp(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        onscreenX.find(v)?.let { return packEp(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        onscreenE.find(v)?.let { return packEp(0, it.groupValues[1].toInt()) }
        return 0
    }

    /** [SportDetect.storedCategories] of [cats], each distinct list worked out once per guide (at most 4096 kept). */
    private fun categories(cats: List<String>, memo: HashMap<String, String?>): String? {
        val k = if (cats.size == 1) cats[0] else cats.joinToString("\u0001")
        if (memo.containsKey(k)) return memo[k]
        val v = SportDetect.storedCategories(cats)
        if (memo.size < 4096) memo[k] = v
        return v
    }

    /** a channel without its programmes so far: has no usable id in this source and no earlier one fed it */
    private fun unmatchedHere(st: State, c: Channel, xml: Map<String, *>?) =
        !(c.epg.isNotEmpty() && ((xml != null && c.epg in xml) || c.epg in st.filled))

    private fun assign(st: State, c: Channel, id: String) {
        if (c.epg == id) return
        c.epg = id
        st.updates[c.id] = id
        st.wanted.getOrPut(id) { ArrayList() }.add(c)
    }

    /**
     * Channels whose tvg-id is missing or unknown to this source: their tvg-name, else their name, against the
     * display names of the guide (and its ids without the country suffix), the order IPTV players match in.
     */
    private fun resolve(st: State, xml: Map<String, List<String>>) {
        val byName = HashMap<String, String>()
        for ((id, names) in xml) for (n in names) byName.putIfAbsent(norm(n), id)
        for ((id, _) in xml) byName.putIfAbsent(norm(id.substringBeforeLast('.')), id)
        for (c in st.all) {
            if (!unmatchedHere(st, c, xml)) continue
            val id = c.tvgName?.let { byName[norm(it)] } ?: byName[norm(c.name)] ?: continue
            assign(st, c, id)
        }
    }

    /** the channels still without a guide in this source ([xml] its channels so far), by normalised tvg-name and name */
    private fun unmatched(st: State, xml: Map<String, *>): HashMap<String, MutableList<Channel>> {
        val m = HashMap<String, MutableList<Channel>>()
        for (c in st.all) {
            if (!unmatchedHere(st, c, xml)) continue
            c.tvgName?.let { m.getOrPut(norm(it)) { ArrayList() }.add(c) }
            m.getOrPut(norm(c.name)) { ArrayList() }.add(c)
        }
        return m
    }

    /** name, text pairs of the HTML entities met in guides */
    private val ENTITIES = arrayOf(
        "nbsp", " ", "eacute", "é", "egrave", "è", "ecirc", "ê", "euml", "ë", "agrave", "à", "acirc", "â", "auml", "ä", "aacute", "á",
        "ccedil", "ç", "icirc", "î", "iuml", "ï", "iacute", "í", "ocirc", "ô", "ouml", "ö", "oacute", "ó", "ugrave", "ù", "ucirc", "û",
        "uuml", "ü", "uacute", "ú", "ntilde", "ñ", "szlig", "ß", "oelig", "œ", "Eacute", "É", "Egrave", "È", "Ecirc", "Ê", "Agrave", "À",
        "Ccedil", "Ç", "Ouml", "Ö", "Uuml", "Ü", "Auml", "Ä", "OElig", "Œ", "laquo", "«", "raquo", "»", "lsquo", "‘", "rsquo", "’",
        "ldquo", "“", "rdquo", "”", "hellip", "…", "ndash", "–", "mdash", "—", "euro", "€", "deg", "°", "copy", "©", "reg", "®", "middot", "·",
    )

    private val qualityRe = Regex("\\b(fhd|uhd|hd|sd|4k|hevc|h265|1080p?|720p?|50fps|backup)\\b")
    private val prefixRe = Regex("^[a-z]{2,3}\\s*[:|]\\s*")

    private val marks = Regex("\\p{Mn}+")

    fun norm(s: String): String {
        var t = s.lowercase()
        // "TF1 Séries Films" is "TF1 Series Films"
        if (t.any { it.code > 0x7F }) t = marks.replace(java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD), "")
        t = prefixRe.replace(t, "")
        t = qualityRe.replace(t, "")
        val sb = StringBuilder(t.length)
        for (ch in t) if (ch.isLetterOrDigit() || ch == '+') sb.append(ch)
        return sb.toString()
    }

    private inline fun readChildren(p: XmlPullParser, tag: String, f: (String) -> Unit) {
        while (true) {
            val e = p.next()
            if (e == XmlPullParser.END_DOCUMENT) return
            if (e == XmlPullParser.END_TAG && p.name == tag) return
            if (e == XmlPullParser.START_TAG) f(p.name)
        }
    }

    private fun skip(p: XmlPullParser) {
        if (p.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    /**
     * "20261201203000 +0100" -> epoch ms (UTC). The offset may be written +0100, +01:00, +01, Z, UTC / GMT (with or
     * without an offset after it), or left out (UTC, as XMLTV says). No SimpleDateFormat: this runs a million times.
     */
    fun time(s: String?): Long {
        if (s == null || s.length < 12) return 0
        fun d(i: Int, n: Int): Int { if (i + n > s.length) return -1; var v = 0; for (k in i until i + n) { val c = s[k]; if (c !in '0'..'9') return -1; v = v * 10 + (c - '0') }; return v }
        val y = d(0, 4); val mo = d(4, 2); val da = d(6, 2); val h = d(8, 2); val mi = d(10, 2)
        val se = if (s.length >= 14) d(12, 2).coerceAtLeast(0) else 0
        if (y < 0 || mo < 1 || da < 1 || h < 0 || mi < 0) return 0
        var ms = (daysFromCivil(y, mo, da) * 86400L + h * 3600L + mi * 60L + se) * 1000L
        // the offset: after the digits (and a fraction of a second some grabbers write) and the spaces
        var i = 12
        while (i < s.length && (s[i] in '0'..'9' || s[i] == '.')) i++
        while (i < s.length && s[i] == ' ') i++
        if (i < s.length && (s.regionMatches(i, "UTC", 0, 3, true) || s.regionMatches(i, "GMT", 0, 3, true))) { i += 3; while (i < s.length && s[i] == ' ') i++ }
        if (i < s.length && (s[i] == '+' || s[i] == '-')) {
            val sign = if (s[i] == '+') 1 else -1
            var j = i + 1
            var digits = 0
            while (j + digits < s.length && s[j + digits] in '0'..'9') digits++
            var oh = -1; var om = 0
            when {
                digits >= 4 -> { oh = d(j, 2); om = d(j + 2, 2) }
                digits == 2 || digits == 1 -> {
                    oh = d(j, digits); j += digits
                    if (j < s.length && s[j] == ':') om = d(j + 1, 2).let { if (it < 0) 0 else it }
                }
                digits == 3 -> { oh = d(j, 1); om = d(j + 1, 2) }
            }
            if (oh in 0..14 && om in 0..59) ms -= sign * (oh * 60 + om) * 60_000L
        }
        return ms
    }

    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468
    }
}
