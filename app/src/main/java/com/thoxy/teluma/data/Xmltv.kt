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
        /** channel key -> guide channel matched in this update (by name, or the panel's / portal's own key) */
        val updates = HashMap<String, String>()
        val filled = HashSet<String>()      // keys already fed by a previous source
        /** the playlist's own guide id -> its channels: an exact id beats a name match made by an earlier source */
        internal val own = HashMap<String, MutableList<Channel>>()
        init { for (c in channels) if (c.epg.isNotEmpty()) { wanted.getOrPut(c.epg) { ArrayList() }.add(c); own.getOrPut(c.epg) { ArrayList() }.add(c) } }

        /** what the current source changed (channel, its id before, its match before), to take back if it fails */
        private var journal: ArrayList<Triple<Channel, String, String?>>? = null
        private var filledBefore: Set<String>? = null

        internal fun setEpg(c: Channel, id: String, match: String?) {
            journal?.add(Triple(c, c.epg, updates[c.key]))
            c.epg = id
            if (match == null) updates.remove(c.key) else updates[c.key] = match
            wanted.getOrPut(id) { ArrayList() }.let { if (c !in it) it.add(c) }
        }

        /** a source starts: what it changes can be taken back by [undo] */
        fun begin() { journal = ArrayList(); filledBefore = HashSet(filled) }

        /** the current source failed: its matches are forgotten, as if it had not been read */
        fun undo() {
            val j = journal ?: return
            for ((c, epg, match) in j.asReversed()) {
                wanted[c.epg]?.let { l -> if (c.epg != epg && own[c.epg]?.contains(c) != true) l.remove(c) }
                c.epg = epg
                if (match == null) updates.remove(c.key) else updates[c.key] = match
            }
            filledBefore?.let { filled.clear(); filled.addAll(it) }
            journal = null; filledBefore = null
        }
    }

    /** Where a guide goes (the database's [Db.EpgWriter]; tests count). */
    interface Sink {
        /** a channel of source [src] (its first display name) */
        fun channel(ch: String, name: String, src: String)
        /** EPG logo of channel [ch] */
        fun logo(ch: String, url: String)
        /** [ep]: season and episode ([packEp]), 0 when the guide gives none */
        fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String? = null, ep: Int = 0)
        /** where the rows of a source begin: [rollbackTo] takes them back when the source fails half-way */
        fun mark(): Long = 0
        fun rollbackTo(mark: Long) {}
    }

    /**
     * Reads one source with [read]; when it throws (a download reset half-way, a guide judged unusable), the rows it
     * wrote and the matches it made are taken back: a failed source leaves nothing, and the channels it had started
     * to fill keep their old guide (the update's keepMissing) instead of the part read.
     */
    fun <T> source(st: State, w: Sink, read: () -> T): T {
        val m = w.mark()
        st.begin()
        try { return read() } catch (t: Throwable) {
            try { w.rollbackTo(m) } catch (e: Throwable) { t.addSuppressed(e) }
            st.undo()
            throw t
        }
    }

    /**
     * What one source held: its channels and programmes, and the programmes kept for this playlist; [inWindow] the
     * programmes (of any channel) inside the window asked for; [badTime] those whose start could not be read;
     * [complete] the document ended with its </tv> (a file cut short by the server parses without error);
     * [cutAhead] programmes after the window were left out (the file holds more days than kept).
     */
    data class Stats(val channels: Int, val programmes: Int, val kept: Int, val inWindow: Int = programmes, val badTime: Int = 0,
                     val complete: Boolean = true, val cutAhead: Boolean = false)

    /** A source that read without error yet holds no programme at all (an empty body, an HTML page): no guide. */
    class Empty : java.io.IOException("the guide holds no programme")

    /**
     * Whether what a source gave may replace the guide: at least one programme (kept for us or not) inside the window
     * asked for, and dates that could be read. A guide whose every programme lies outside the window (this device's
     * clock wrong by years, a file of other days) or whose dates are unreadable would replace the guide with nothing.
     */
    fun usable(s: Stats) = s.programmes > 0 && s.inWindow > 0 && s.badTime < s.programmes

    /** how long a programme without a stop time lasts when no later one on its channel tells */
    const val OPEN_END_MS = 3_600_000L
    /** a programme without a stop ends at the next one of its channel, unless that is further than this (a hole in the guide) */
    const val OPEN_MAX_MS = 8 * 3_600_000L

    /** A kept programme whose stop the guide did not give: it ends when the next one of its channel starts. */
    private class Open(val ch: String, val start: Long, val title: String, val desc: String?, val cat: String?, val ep: Int)

    /**
     * [srcName]: how Assign EPG names the source of its channels; [keepDesc]: descriptions are stored;
     * [parser]: the pull parser to read with (Android's own, unless a test gives one); [lang]: the language whose
     * title and description are taken when a programme gives several (`lang` attributes), else the first.
     */
    fun parse(input: InputStream, st: State, w: Sink, from: Long, to: Long, offsetMs: Long, srcName: String = "",
              keepDesc: Boolean = com.thoxy.teluma.App.prefs.epgDescriptions, parser: XmlPullParser? = null,
              lang: String = java.util.Locale.getDefault().language.lowercase()): Stats {
        val p = parser ?: Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // real-world guides carry undeclared entities (&nbsp;) and stray markup: keep going instead of losing the whole source
        try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
        // the HTML entities guides are full of (&eacute; &nbsp;) are no XML: name them, or the letters are lost.
        // Replacement texts are only accepted with DOCTYPE processing off (an XMLTV DOCTYPE declares nothing we need).
        try { p.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) } catch (_: Exception) {}
        val tail = Tail(input)
        p.setInput(tail, null)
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
        var inWindow = 0
        var badTime = 0
        var cutAhead = false
        var complete = false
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
            if (ev == XmlPullParser.END_TAG && p.name == "tv") complete = true
            if (ev == XmlPullParser.START_TAG) {
                when (p.name) {
                    "channel" -> {
                        val id = p.getAttributeValue(null, "id")?.lowercase()?.trim()
                        val names = ArrayList<String>()
                        var icon: String? = null
                        readChildren(p, "channel") { tag ->
                            when (tag) {
                                "display-name" -> names += text(p)
                                "icon" -> { if (icon == null) icon = p.getAttributeValue(null, "src")?.trim()?.ifEmpty { null }; skip(p) }
                                else -> skip(p)
                            }
                        }
                        if (id != null) {
                            xmlChannels[id] = names; icon?.let { icons[id] = it }
                            // a channel declared after the first programme: matched by name now (its earlier programmes are gone)
                            if (resolved) {
                                val l = late ?: unmatched(st, xmlChannels).also { late = it }
                                for (n in names + id.substringBeforeLast('.')) norm(n).takeIf { it.isNotEmpty() }?.let { n1 -> l[n1]?.let { of -> of.filter { c -> near(countryOf(c), countryOf(id)) }.also { of.removeAll(it.toSet()) } } }?.forEach { c -> if (c.epg != id && c.epg !in xmlChannels) assign(st, c, id) }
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
                        if (start == 0L) badTime++
                        else if (start > to) cutAhead = true
                        else if (stop == 0L || stop >= from) inWindow++
                        // the programme before it on this channel had no stop: it ends here
                        // (not over a hole of the guide: a programme then lasts [OPEN_END_MS], not until days later)
                        if (ch != null && start != 0L && open.isNotEmpty()) open[ch]?.let { o ->
                            if (start > o.start) { open.remove(ch); write(o.ch, o.start, if (start - o.start > OPEN_MAX_MS) o.start + OPEN_END_MS else start, o.title, o.desc, o.cat, o.ep) }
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
                            // in the device's language (Belgian, Swiss guides list nl then fr): taken over the first once
                            var titleHere = false; var subHere = false; var descHere = false
                            readChildren(p, "programme") { tag ->
                                when (tag) {
                                    "episode-num" -> {
                                        val sys = p.getAttributeValue(null, "system")?.trim()?.lowercase()
                                        val v = text(p)
                                        if (sys == "xmltv_ns") { if (epNs == 0) epNs = episodeNs(v) } else if (epShown == 0) epShown = episodeOther(sys, v)
                                    }
                                    "title" -> { val l = inLang(p, lang); if (title == null || (l && !titleHere)) { title = text(p); titleHere = l } else skip(p) }
                                    "sub-title" -> { val l = inLang(p, lang); if (sub == null || (l && !subHere)) { sub = text(p); subHere = l } else skip(p) }
                                    "desc" -> { val l = inLang(p, lang); if (desc == null || (l && !descHere)) { desc = text(p); descHere = l } else skip(p) }
                                    "category" -> text(p).trim().takeIf { it.isNotEmpty() }?.let { (cats ?: ArrayList<String>(2).also { l -> cats = l }).add(it) }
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
        // a channel an earlier source matched by name gets the guide of its own id when this one has programmes for it
        for (id in thisSource) st.own[id]?.forEach { c -> if (c.epg != id && c.key in st.updates) st.setEpg(c, id, null) }
        st.filled += thisSource
        twins(st)
        return Stats(xmlChannels.size, programmes, kept, inWindow, badTime, complete && tail.hasEnd(), cutAhead)
    }

    /**
     * Keeps the last bytes read: a lenient parser may close by itself what a file cut short leaves open, so that the
     * document is complete only when its </tv> was really there.
     */
    private class Tail(input: InputStream) : java.io.FilterInputStream(input) {
        private val kept = ByteArray(64 * 1024)
        private var total = 0L

        override fun read(): Int = super.read().also { if (it >= 0) kept[(total++ % kept.size).toInt()] = it.toByte() }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n <= 0) return n
            val take = minOf(n, kept.size)
            total += n - take
            val at = (total % kept.size).toInt()
            val first = minOf(take, kept.size - at)
            System.arraycopy(b, off + n - take, kept, at, first)
            System.arraycopy(b, off + n - take + first, kept, 0, take - first)
            total += take
            return n
        }

        fun hasEnd(): Boolean {
            val sb = StringBuilder()
            // zero bytes left out: a guide in UTF-16
            for (i in maxOf(0L, total - kept.size) until total) kept[(i % kept.size).toInt()].let { if (it != 0.toByte()) sb.append((it.toInt() and 0xFF).toChar()) }
            return "</tv" in sb
        }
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

    /**
     * An episode-num of another system than xmltv_ns: read when it is meant to be shown, or is nothing but a season and an
     * episode. The rest are references to a programme ("crid://.../e12345", "EP01234567.0042"), no numbers.
     */
    internal fun episodeOther(system: String?, v: String): Int =
        if (system.isNullOrEmpty() || system == "onscreen" || system == "common" || onscreenSE.matchEntire(v.trim()) != null) episodeOnscreen(v) else 0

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
        st.setEpg(c, id, id)
    }

    /** whether the element at [p] is in language [lang] (its `lang` attribute: "fr", "fr-BE") */
    private fun inLang(p: XmlPullParser, lang: String): Boolean {
        if (lang.isEmpty()) return false
        val l = p.getAttributeValue(null, "lang")?.trim()?.lowercase() ?: return false
        return l == lang || l.startsWith("$lang-") || l.startsWith("${lang}_")
    }

    /**
     * Channels whose tvg-id is missing or unknown to this source: their tvg-name, else their name, against the
     * display names of the guide (and its ids without the country suffix), the order IPTV players match in.
     * When these rules or [norm] change, raise SyncGuard.MATCH_RULES: the matches kept are those of the old ones.
     */
    private fun resolve(st: State, xml: Map<String, List<String>>) {
        val byName = HashMap<String, String>()
        // the names several channels of the guide have ("Discovery" of ten countries): all of them
        val shared = HashMap<String, MutableList<String>>()
        fun name(n: String, id: String) {
            val first = byName.putIfAbsent(n, id) ?: return
            if (first != id) shared.getOrPut(n) { arrayListOf(first) }.let { if (id !in it) it.add(id) }
        }
        // a name that is nothing once cleaned ("HD", "▬▬▬", an empty display-name) matches nothing
        for ((id, names) in xml) for (n in names) norm(n).takeIf { it.isNotEmpty() }?.let { name(it, id) }
        val shown = HashSet(byName.keys)
        for ((id, _) in xml) norm(id.substringBeforeLast('.')).takeIf { it.isNotEmpty() && it !in shown }?.let { name(it, id) }
        // the country most of the guide is about: it settles a shared name when the channel says none
        val main by lazy(LazyThreadSafetyMode.NONE) { xml.keys.groupingBy { countryOf(it) }.eachCount().filterKeys { it.isNotEmpty() }.maxByOrNull { it.value }?.key }
        fun byName(c: Channel, n: String): String? {
            val own = countryOf(c)
            val l = (shared[n] ?: listOf(byName[n] ?: return null)).filter { near(own, countryOf(it)) }
            return l.firstOrNull { own.isNotEmpty() && countryOf(it) == own } ?: l.firstOrNull { countryOf(it) == main } ?: l.firstOrNull()
        }
        // iptv-org names a feed of a channel after its id ("ARTE.de@SD"); one side may leave it out
        val feeds = HashMap<String, String>()
        for (id in xml.keys) if ('@' in id) feeds.putIfAbsent(id.substringBefore('@'), id)
        for (c in st.all) {
            if (!unmatchedHere(st, c, xml)) continue
            val base = c.epg.substringBefore('@')
            val id = (if (base.isEmpty()) null else if (base in xml) base else feeds[base])
                ?: c.tvgName?.let { byName(c, norm(it)) } ?: norm(c.name).takeIf { it.isNotEmpty() }?.let { byName(c, it) } ?: continue
            assign(st, c, id)
        }
    }

    /**
     * Countries that share channels, programme for programme. Elsewhere one name is two channels ("RTL" of France and of
     * Hungary, "Channel 5" of the UK and of Pakistan) or one brand with other programmes ("Discovery"): no guide then.
     */
    private val SHARING = listOf("fr be ch lu mc ca", "us ca", "uk ie", "de at ch lu", "nl be", "it ch", "rs hr ba me mk si", "cz sk", "ro md", "dk no se fi", "gr cy",
        "ae qa sa eg lb dz ma tn jo kw iq sy ly ye ps").map { it.split(' ').toHashSet() }
    /** codes that name a language or a part of the world, not one country ("AR" is Arabic, "AF" Africa, in playlists) */
    private val WIDE = hashSetOf("", "ar", "arb", "af", "afr", "lat", "en")
    /** whether a channel of country [a] may have the guide of one of [b] by its name alone; one that is not known may */
    private fun near(a: String, b: String) = a == b || a in WIDE || b in WIDE || SHARING.any { a in it && b in it }

    private fun country(code: String): String = if (code == "usa") "us" else if (code.uppercase() !in NameClean.COUNTRIES) "" else if (code == "gb") "uk" else code
    /** the country at the end of a guide id ("bbcone.uk", "arte.de@sd"), "" when there is none */
    private fun countryOf(id: String): String = country(id.substringBefore('@').substringAfterLast('.', ""))
    /** the country a channel says: before its name ("UK| BBC One"), else in its own guide id */
    private fun countryOf(c: Channel): String {
        var found = ""
        for (n in listOfNotNull(c.name, c.tvgName)) unprefixed(n.lowercase()) { if (found.isEmpty()) found = country(it) }
        return found.ifEmpty { countryOf(c.epg) }
    }

    /**
     * A channel left without a programme takes the guide of the others of its list called the same ("TF1 4K", given an id
     * that nothing is sent for, that of "TF1 HD"), when most of them agree. Its own id wins as soon as it has some.
     */
    private fun twins(st: State) {
        val fed = HashMap<String, HashMap<String, Int>>(); val left = ArrayList<Pair<Channel, String>>()
        for (c in st.all) {
            val n = norm(c.name)
            if (n.length < 2 || NameClean.isTitle(c.name)) continue
            val k = countryOf(c) + "|" + n
            if (c.epg.isEmpty() || c.epg !in st.filled) left += c to k
            else fed.getOrPut(k) { HashMap(2) }.let { it[c.epg] = (it[c.epg] ?: 0) + 1 }
        }
        for ((c, k) in left) {
            val ids = fed[k] ?: continue
            val best = ids.maxByOrNull { it.value } ?: continue
            if (best.value * 2 > ids.values.sum()) assign(st, c, best.key)
        }
    }

    /** the channels still without a guide in this source ([xml] its channels so far), by normalised tvg-name and name */
    private fun unmatched(st: State, xml: Map<String, *>): HashMap<String, MutableList<Channel>> {
        val m = HashMap<String, MutableList<Channel>>()
        for (c in st.all) {
            if (!unmatchedHere(st, c, xml)) continue
            c.tvgName?.let { norm(it) }?.takeIf { it.isNotEmpty() }?.let { m.getOrPut(it) { ArrayList() }.add(c) }
            norm(c.name).takeIf { it.isNotEmpty() }?.let { m.getOrPut(it) { ArrayList() }.add(c) }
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

    private val qualityRe = Regex("\\b(full\\s?hd|ultra\\s?hd|fhd|uhd|qhd|hd|sd|4k|8k|hevc|avc|[hx][ .]?26[45]|hdr(?:10)?|hlg|1080[pi]?|720p?|(?:480|540|576|1440|2160|4320)[pi]|(?:24|25|30|50|60)\\s?fps|backup|bkp|low(?=\\s*$)|dolby digital)\\b(?:\\++(?!\\w))?")
    /** "UK: ", "FR| ", "|UK| ", "[UK] ", "(FR) " */
    private val prefixRe = Regex("^\\s*(?:[|\\[(]\\s*([a-z]{2,4})\\s*[|\\])]+|([a-z]{2,3})\\s*[|:│┃▎]+)\\s*")
    /** "UK - ": known country codes only, a hyphen is too common in names */
    private val prefixDashRe = Regex("^\\s*([a-z]{2,4})\\s+[-–—]\\s+")
    /** superscript letters: always a decoration ("ᴴᴰ", "ᶠᴴᴰ", "ᴿᴬᵂ") */
    private val superscriptRe = Regex("[\\u02B0-\\u02FF\\u1D2C-\\u1D6A\\u1D9B-\\u1DBF\\u2070-\\u209F\\u2122]+")

    private val marks = Regex("\\p{Mn}+")

    /** [t] (lower case) without its country or quality prefixes, a name never left empty; [found] gets each code */
    private inline fun unprefixed(t: String, found: (String) -> Unit = {}): String {
        var n = t
        for (round in 0 until 3) {
            val m = prefixRe.find(n) ?: prefixDashRe.find(n)?.takeIf { it.groupValues[1].uppercase() in NameClean.COUNTRIES } ?: break
            val rest = n.substring(m.range.last + 1)
            if (rest.isBlank()) break
            found(m.groupValues[1].ifEmpty { m.groupValues.getOrElse(2) { "" } })
            n = rest
        }
        return n
    }

    fun norm(s: String): String {
        var t = s.lowercase()
        // "TF1 Séries Films" is "TF1 Series Films"
        if (t.any { it.code > 0x7F }) t = marks.replace(java.text.Normalizer.normalize(superscriptRe.replace(t, " "), java.text.Normalizer.Form.NFD), "")
        t = unprefixed(t)
        if ('[' in t || '(' in t) t = NameClean.NOTES.replace(t, "")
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

    /**
     * The text of the element just started, markup inside it read as its text ("Part 1<br/>Part 2"): nextText()
     * throws on a child element, and one such programme failed the whole source.
     */
    private fun text(p: XmlPullParser): String {
        if (p.eventType != XmlPullParser.START_TAG) return ""
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.TEXT -> sb.append(p.text)
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return sb.toString()
            }
        }
        return sb.toString()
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
    fun time(s0: String?): Long {
        // spaces around, and the ISO form some home-made guides write (2026-12-01T20:30:00+01:00): the same digits
        var s = s0?.trim() ?: return 0
        if (s.length >= 16 && s[4] == '-' && s[7] == '-' && (s[10] == 'T' || s[10] == ' ') && s[13] == ':') {
            val sec = if (s.length >= 19 && s[16] == ':') s.substring(17, 19) else "00"
            var rest = s.substring(if (s.length >= 19 && s[16] == ':') 19 else 16)
            rest = rest.trimStart { it == '.' || it in '0'..'9' }.let { if (it.startsWith("Z")) "+0000" + it.substring(1) else it }
            s = s.substring(0, 4) + s.substring(5, 7) + s.substring(8, 10) + s.substring(11, 13) + s.substring(14, 16) + sec + " " + rest.trim()
        }
        if (s.length < 12) return 0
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
