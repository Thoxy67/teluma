package com.thoxy.teluma.player

import java.text.Normalizer

/**
 * A subtitle page of a teletext stream. [number]: magazine and page as shown on a TV set, in hexadecimal digits (0x888);
 * [ANY]: the stream does not say which one it is, the page sent as a subtitle is taken.
 */
class TeletextPage(val number: Int, val language: String?, /** for the hard of hearing */ val sdh: Boolean) {
    companion object {
        const val ANY = 0

        /**
         * The subtitle pages named by the descriptors of a stream of the programme table: the teletext descriptor (0x56)
         * or the VBI teletext one (0x46), entries of type 2 (subtitles) and 5 (for the hard of hearing). EN 300 468, 6.2.43. Many broadcasters (the German ones
         * most of all) name their index page only: one track of [ANY] page then.
         */
        fun of(descriptors: ByteArray): List<TeletextPage> {
            val out = ArrayList<TeletextPage>()
            var index: TeletextPage? = null
            var i = 0
            while (i + 2 <= descriptors.size) {
                val tag = descriptors[i].toInt() and 0xFF
                val end = i + 2 + (descriptors[i + 1].toInt() and 0xFF)
                if (end > descriptors.size) break
                if (tag == 0x56 || tag == 0x46) for (e in i + 2..end - 5 step 5) {
                    val kind = descriptors[e + 3].toInt() and 0xFF
                    val lang = String(descriptors, e, 3, Charsets.ISO_8859_1).trim().takeIf { l -> l.length == 3 && l.all { it.isLetter() } }?.lowercase()
                    if (kind shr 3 == 1 && index == null) index = TeletextPage(ANY, lang, false)
                    if (kind shr 3 != 2 && kind shr 3 != 5) continue
                    val number = ((kind and 7).let { if (it == 0) 8 else it } shl 8) or (descriptors[e + 4].toInt() and 0xFF)
                    if (out.none { it.number == number && it.language == lang }) out += TeletextPage(number, lang, kind shr 3 == 5)
                }
                i = end
            }
            return out.ifEmpty { listOfNotNull(index) }
        }
    }
}

/** One row of a page as it is shown: runs of text of one colour (0xRRGGBB). [row] 1..24. */
data class TeletextLine(val row: Int, val runs: List<Run>) {
    data class Run(val text: String, val color: Int)
    val text get() = runs.joinToString("") { it.text }
    companion object { const val WHITE = 0xFFFFFF }
}

/**
 * The teletext of a transport stream (EN 300 472), read for the subtitle [pages] alone: every other page costs a look
 * at two bytes of its lines. [show] gets what a page (its place in [pages]) shows from a moment on; empty: nothing more.
 */
class TeletextStream(pages: List<TeletextPage>, private val show: (page: Int, timeUs: Long, lines: List<TeletextLine>) -> Unit) {
    private val all = pages.mapIndexed { i, p -> TeletextDecoder(p) { t, l -> show(i, t, l) } }
    private val line = ByteArray(LINE)
    private var lastUs = NONE

    /** the stream goes on from elsewhere */
    fun reset() { lastUs = NONE; for (d in all) d.reset() }

    /** The payload of a PES packet, [from] until [to] of [b], shown at [timeUs]: a byte that says what follows, then its data units. */
    fun payload(b: ByteArray, from: Int, to: Int, timeUs: Long) {
        if (from >= to || (b[from].toInt() and 0xFF).let { it !in 0x10..0x1F && it !in 0x99..0x9B }) return
        var i = from + 1
        while (i + 2 <= to) {
            val id = b[i].toInt() and 0xFF
            val n = b[i + 1].toInt() and 0xFF
            // a teletext line (0x02) or a subtitle one (0x03): where it was in the picture, the framing code, the line
            if ((id == 0x02 || id == 0x03) && n >= LINE + 2 && i + 2 + n <= to) {
                // sent with the first bit of a byte as its highest one
                for (k in 0 until LINE) line[k] = REVERSED[b[i + 4 + k].toInt() and 0xFF]
                line(line, timeUs)
            }
            i += 2 + n
        }
        // a stream that carries every picture's lines: what is missing of a page comes with the next packets
        val steady = lastUs != NONE && timeUs - lastUs in 0..STEADY_US
        lastUs = timeUs
        for (d in all) d.packetEnd(timeUs, steady)
    }

    private fun line(d: ByteArray, timeUs: Long) {
        val a = Hamming.h84(d[0]); val c = Hamming.h84(d[1])
        if (a < 0 || c < 0) return
        val magazine = (a and 7).let { if (it == 0) 8 else it }
        val packet = (a shr 3) or (c shl 1)
        if (packet != 0) { for (p in all) if (p.magazine == magazine) p.row(packet, d, timeUs); return }
        val units = Hamming.h84(d[2]); val tens = Hamming.h84(d[3])
        if (units < 0 || tens < 0) return
        val s2 = Hamming.h84(d[5]); val s4 = Hamming.h84(d[7]); val c7 = Hamming.h84(d[8]); val c11 = Hamming.h84(d[9])
        // magazines sent one after the other: any header ends the page being received; side by side: one of its own magazine
        val serial = c11 >= 0 && c11 and 1 != 0
        for (p in all) {
            if (serial || p.magazine == magazine) p.close()
            // (0xFF only fills the time between two pages)
            if (p.any && s4 >= 0 && s4 and 8 != 0 && units < 10 && tens < 10) p.follow(magazine, tens shl 4 or units, timeUs)
            if (p.magazine == magazine && p.page == (tens shl 4 or units)) {
                if (s2 < 0 || s4 < 0 || c7 < 0 || c11 < 0) continue
                p.open(erase = s2 and 8 != 0, hidden = c7 and 8 != 0, national = c11 shr 1, timeUs)
            }
        }
    }

    companion object {
        const val LINE = 42
        private const val NONE = Long.MIN_VALUE
        private const val STEADY_US = 200_000L
        internal val REVERSED = ByteArray(256) { (Integer.reverse(it) ushr 24).toByte() }
    }
}

/** One page: its rows as they come (EN 300 706), and what they show each time it changed. */
internal class TeletextDecoder(p: TeletextPage, private val show: (timeUs: Long, lines: List<TeletextLine>) -> Unit) {
    val any = p.number == TeletextPage.ANY
    var magazine = if (any) -1 else p.number shr 8; private set
    var page = if (any) -1 else p.number and 0xFF; private set
    private var followedUs = 0L
    /** the group of character sets of the page's language, when the stream names none */
    private val home = Charsets8.regionOf(p.language)

    private val cells = ByteArray(ROWS * COLS)
    private val present = BooleanArray(ROWS)
    /** accents and special characters sent apart (packet 26), as received */
    private val extra = IntArray(16 * 13)
    private var extras = 0
    private var freshExtras = false
    private var national = 0
    private var ofPage = -1
    private var ofMagazine = -1
    private var hidden = false

    private var receiving = false
    /** something came since the page was last looked at */
    private var changed = false
    private var headerUs = 0L
    /** packets of the stream since the last row */
    private var quiet = 0
    private var shown: List<TeletextLine> = emptyList()
    private var shownUs = 0L

    fun reset() { receiving = false; changed = false; clear(); shown = emptyList(); ofMagazine = -1 }

    private fun clear() { present.fill(false); extras = 0; ofPage = -1 }

    /** A page is sent as a subtitle: it is the one shown, unless another one was, not long ago. */
    fun follow(magazine: Int, page: Int, timeUs: Long) {
        if (magazine != this.magazine || page != this.page) {
            if (this.page >= 0 && timeUs - followedUs in 0..LOST_US) return
            this.magazine = magazine; this.page = page
            receiving = false; clear()
        }
        followedUs = timeUs
    }

    /** The page starts again: [erase] what it had goes, else the rows that follow replace those of before. */
    fun open(erase: Boolean, hidden: Boolean, national: Int, timeUs: Long) {
        if (erase) clear()
        this.hidden = hidden; this.national = national
        receiving = true; changed = true; freshExtras = true; headerUs = timeUs; quiet = 0
    }

    /** Nothing more comes of the page until its next header. */
    fun close() { if (receiving && changed) look(); receiving = false }

    /** Packet [n] (1..31) of the page's magazine. */
    fun row(n: Int, d: ByteArray, timeUs: Long) {
        // the character sets of the whole magazine
        if (n == 29) { region(d)?.let { ofMagazine = it }; return }
        if (!receiving) return
        when (n) {
            in 1 until ROWS -> {
                for (i in 0 until COLS) {
                    val b = d[2 + i].toInt() and 0xFF
                    // odd parity: a damaged character is a blank
                    cells[n * COLS + i] = if (Integer.bitCount(b) and 1 == 1) (b and 0x7F).toByte() else 0x20
                }
                present[n] = true
            }
            26 -> {
                if (Hamming.h84(d[2]) < 0) return
                if (freshExtras) { extras = 0; freshExtras = false }
                var i = 3
                while (i + 3 <= TeletextStream.LINE && extras < extra.size) { extra[extras++] = Hamming.h2418(d, i); i += 3 }
            }
            28 -> { region(d)?.let { ofPage = it } ?: return }
            else -> return
        }
        // (rows after the page was shown as it was: from now on)
        if (!changed) { changed = true; headerUs = timeUs }
        quiet = 0
    }

    /** the group of character sets packets 28/0 and 29/0 name; null: another kind of packet */
    private fun region(d: ByteArray): Int? {
        if (Hamming.h84(d[2]) != 0) return null
        val t = Hamming.h2418(d, 3)
        // (page function 0: an ordinary page)
        return if (t < 0 || t and 0x0F != 0) null else t shr 10 and 0x0F
    }

    /**
     * A packet of the stream is over. In a stream of subtitles alone the page is complete, and nothing may come for a
     * while; in a [steady] one its rows may be spread over a few packets: it is shown once they stop coming.
     */
    fun packetEnd(timeUs: Long, steady: Boolean) {
        if (!receiving || !changed) return
        if (!steady || ++quiet > QUIET) look()
    }

    private fun look() {
        changed = false
        val now = if (hidden) emptyList() else lines()
        // sent again and again while it is on screen: said again now and then only (for a track chosen meanwhile)
        if (now == shown && (now.isEmpty() || headerUs - shownUs in 0..AGAIN_US)) return
        shown = now; shownUs = headerUs
        show(headerUs, now)
    }

    /** the characters of [extra], by place (row * 40 + column) */
    private fun placed(): Map<Int, String> {
        if (extras == 0) return emptyMap()
        val out = HashMap<Int, String>()
        var row = -1
        for (i in 0 until extras) {
            val t = extra[i]
            if (t < 0) continue
            val address = t and 0x3F; val mode = t shr 6 and 0x1F; val data = t shr 11
            if (address >= 40) {
                if (mode == 0x1F) break
                // the row the following columns are of (full row colour, or the active position)
                if (mode == 0x04 || mode == 0x01) row = if (address == 40) 24 else address - 40
                continue
            }
            if (row !in 1 until ROWS) continue
            val c = when (mode) {
                0x0F -> Charsets8.G2.getOrNull(data - 0x20)?.takeIf { it != '\u0000' }?.toString()
                0x10 -> if (data == 0x2A) "@" else if (data > 0x20) data.toChar().toString() else null
                in 0x11..0x1F -> if (data <= 0x20 || data >= 0x7F) null else Charsets8.G2[mode + 0x10].let { if (it == '\u0000') data.toChar().toString() else Normalizer.normalize("${data.toChar()}$it", Normalizer.Form.NFC) }
                else -> null
            } ?: continue
            out[row * COLS + address] = c
        }
        return out
    }

    /** What the page shows: the boxes of a subtitle page, else (a page without any) its whole rows. */
    private fun lines(): List<TeletextLine> {
        val set = Charsets8.of(if (ofPage >= 0) ofPage else if (ofMagazine >= 0) ofMagazine else home, national)
        val extra = placed()
        val boxed = (1 until ROWS).any { r -> present[r] && (0 until COLS).any { cells[r * COLS + it].toInt() == BOX } }
        val out = ArrayList<TeletextLine>()
        var under = false
        for (r in 1 until ROWS) {
            // the lower half of the row of double height above
            if (under) { under = false; continue }
            if (!present[r]) continue
            var box = !boxed
            var color = WHITE; var picture = false; var concealed = false
            val runs = ArrayList<TeletextLine.Run>()
            val text = StringBuilder()
            var of = color
            fun put(c: String) {
                if (color != of && c != " ") { if (text.isNotEmpty()) runs += TeletextLine.Run(text.toString(), of); text.clear(); of = color }
                text.append(c)
            }
            for (i in 0 until COLS) {
                val c = cells[r * COLS + i].toInt()
                if (c < 0x20) {
                    when (c) {
                        in 0x00..0x07 -> { color = COLORS[c]; picture = false; concealed = false }
                        in 0x10..0x17 -> { color = COLORS[c - 0x10]; picture = true; concealed = false }
                        0x0A -> box = !boxed
                        BOX -> box = true
                        0x0D, 0x0F -> under = true
                        0x18 -> concealed = true
                    }
                    put(" ")
                } else {
                    val s = extra[r * COLS + i]
                    put(if (!box || concealed) " " else s ?: if (picture && c and 0x20 != 0) " " else set[c - 0x20].toString())
                }
            }
            if (text.isNotEmpty()) runs += TeletextLine.Run(text.toString(), of)
            tidy(runs)?.let { out += TeletextLine(r, it) }
        }
        return out
    }

    /** without the blanks around the row, and long gaps between its boxes made short; null: nothing is left */
    private fun tidy(runs: List<TeletextLine.Run>): List<TeletextLine.Run>? {
        val out = ArrayList<TeletextLine.Run>()
        var gap = 3
        for (run in runs) {
            val b = StringBuilder()
            for (c in run.text) if (c != ' ') { gap = 0; b.append(c) } else if (gap++ < 3) b.append(c)
            if (b.isNotEmpty()) out += TeletextLine.Run(b.toString(), run.color)
        }
        while (out.isNotEmpty()) {
            val l = out.removeAt(out.size - 1)
            val t = l.text.trimEnd(' ')
            if (t.isNotEmpty()) { out += l.copy(text = t); break }
        }
        return out.ifEmpty { null }
    }

    private companion object {
        const val ROWS = 25
        const val COLS = 40
        const val BOX = 0x0B
        /** packets without a row of the page after which it is taken as complete (one per picture: 0.1 s) */
        const val QUIET = 3
        const val AGAIN_US = 5_000_000L
        /** a page not sent for this long is over */
        const val LOST_US = 60_000_000L
        const val WHITE = TeletextLine.WHITE
        /** black text needs a background, which is not drawn: white */
        val COLORS = intArrayOf(WHITE, 0xFF0000, 0x00FF00, 0xFFFF00, 0x0000FF, 0xFF00FF, 0x00FFFF, WHITE)
    }
}

/** The error correction of teletext (EN 300 706, 8). */
internal object Hamming {
    private val table = IntArray(256) { -1 }.also { t ->
        for (v in 0..15) { val e = code84(v); t[e] = v; for (b in 0..7) t[e xor (1 shl b)] = v }
    }

    /** the byte that carries the four bits [v] */
    fun code84(v: Int): Int {
        val d1 = v and 1; val d2 = v shr 1 and 1; val d3 = v shr 2 and 1; val d4 = v shr 3 and 1
        val p1 = 1 xor d1 xor d3 xor d4; val p2 = 1 xor d1 xor d2 xor d4; val p3 = 1 xor d1 xor d2 xor d3
        val p4 = 1 xor p1 xor d1 xor p2 xor d2 xor p3 xor d3 xor d4
        return p1 or (d1 shl 1) or (p2 shl 2) or (d2 shl 3) or (p3 shl 4) or (d3 shl 5) or (p4 shl 6) or (d4 shl 7)
    }

    /** four bits, one damaged bit put right; -1: more are */
    fun h84(b: Byte): Int = table[b.toInt() and 0xFF]

    /** the 18 bits carried by the three bytes at [at], one damaged bit put right; -1: more are */
    fun h2418(d: ByteArray, at: Int): Int {
        var w = (d[at].toInt() and 0xFF) or (d[at + 1].toInt() and 0xFF shl 8) or (d[at + 2].toInt() and 0xFF shl 16)
        var where = 31
        for (i in 1..23) if (w shr (i - 1) and 1 == 1) where = where xor i
        if (where != 0) {
            // the parity of the whole is right and the rest is not: two bits
            if (Integer.bitCount(w) and 1 == 1 || where > 23) return -1
            w = w xor (1 shl (where - 1))
        }
        return (w shr 2 and 1) or (w shr 4 and 7 shl 1) or (w shr 8 and 0x7F shl 4) or (w shr 16 and 0x7F shl 11)
    }
}

/** The character sets of teletext (EN 300 706, 15), 0x20 to 0x7F each. */
internal object Charsets8 {
    /** the places of the Latin set that change with the language */
    private val PLACES = intArrayOf(0x23, 0x24, 0x40, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x7B, 0x7C, 0x7D, 0x7E)
    private fun latin(national: String) = String(CharArray(96) { i -> PLACES.indexOf(i + 0x20).let { p -> if (p >= 0) national[p] else if (i == 95) '■' else (i + 0x20).toChar() } })

    private val ENGLISH = latin("£$@←½→↑#—¼‖¾÷")
    private val GERMAN = latin("#$§ÄÖÜ^_°äöüß")
    private val SWEDISH = latin("#¤ÉÄÖÅÜ_éäöåü")
    private val ITALIAN = latin("£\$é°ç→↑#ùàòèì")
    private val FRENCH = latin("éïàëêùî#èâôûç")
    private val SPANISH = latin("ç$¡áéíóú¿üñèà")
    private val CZECH = latin("#ůčťžýířéáěúš")
    private val POLISH = latin("#ńąƵŚŁćóężśłź")
    private val TURKISH = latin("₺ğİŞÖÇÜĞışöçü")
    private val SERBIAN = latin("#ËČĆŽĐŠëčćžđš")
    private val ROMANIAN = latin("#¤ȚÂȘĂÎıțâșăî")
    private val ESTONIAN = latin("#õŠÄÖŽÜÕšäöžü")
    private val LETTISH = latin("#\$ŠėęŽčūšąųžį")

    private const val SIGNS = " !\"#$%&'()*+,-./0123456789:;<=>?"
    private val CYRILLIC_1 = SIGNS + "ЧАБЦДЕФГХИЈКЛМНОПЌРСТУВЃЉЊЗЋЖЂШЏчабцдефгхијклмнопќрстувѓљњзћжђш■"
    private val CYRILLIC_2 = SIGNS.replace('&', 'ы') + "ЮАБЦДЕФГХИЙКЛМНОПЯРСТУЖВЬЪЗШЭЩЧЫюабцдефгхийклмнопярстужвьъзшэщч■"
    private val CYRILLIC_3 = SIGNS.replace('&', 'ї') + "ЮАБЦДЕФГХИЙКЛМНОПЯРСТУЖВЬІЗШЄЩЧЇюабцдефгхийклмнопярстужвьізшєщч■"
    private val GREEK = SIGNS.replace('<', '«').replace('>', '»') + String(CharArray(64) { if (it == 0x12) '΄' else if (it == 63) '■' else (0x390 + it).toChar() })

    /** by the header's national option (its three bits as the standard writes them) for each group of regions; null: none there */
    private val REGIONS: Map<Int, Array<String?>> = mapOf(
        0 to arrayOf(ENGLISH, GERMAN, SWEDISH, ITALIAN, FRENCH, SPANISH, CZECH, null),
        1 to arrayOf(POLISH, GERMAN, SWEDISH, ITALIAN, FRENCH, null, CZECH, null),
        2 to arrayOf(ENGLISH, GERMAN, SWEDISH, ITALIAN, FRENCH, SPANISH, TURKISH, null),
        3 to arrayOf(null, null, null, null, null, SERBIAN, null, ROMANIAN),
        4 to arrayOf(CYRILLIC_1, GERMAN, ESTONIAN, LETTISH, CYRILLIC_2, CYRILLIC_3, CZECH, null),
        6 to arrayOf(null, null, null, null, null, null, TURKISH, GREEK),
    )

    /** [national]: the header's bits as received (the standard writes them the other way round) */
    fun of(region: Int, national: Int): String {
        val n = (national and 1 shl 2) or (national and 2) or (national shr 2 and 1)
        return REGIONS[region]?.get(n) ?: REGIONS.getValue(0)[n] ?: ENGLISH
    }

    /** a TV set is told its country by hand; here the language of the page says it */
    fun regionOf(language: String?): Int = when (Languages.normalize(language)) {
        "pl" -> 1
        "tr" -> 2
        "hr", "sr", "sl", "bs", "ro" -> 3
        "et", "lv", "lt", "ru", "bg", "uk", "mk", "be" -> 4
        "el" -> 6
        else -> 0
    }

    /** the second set: signs, accents to put over a letter (0x40..0x4F, the combining ones), special letters */
    const val G2 = " ¡¢£$¥#§¤‘“«←↑→↓°±²³×µ¶·÷’”»¼½¾¿" +
        " \u0300\u0301\u0302\u0303\u0304\u0306\u0307\u0308\u0000\u030A\u0327_\u030B\u0328\u030C" +
        "―¹®©™♪€‰α\u0000\u0000\u0000⅛⅜⅝⅞" +
        "ΩÆĐªĦ\u0000ĲĿŁØŒºÞŦŊŉĸæđðħıĳŀłøœßþŧŋ "
}
