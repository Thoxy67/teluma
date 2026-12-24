package com.thoxy.teluma.data

import java.text.Normalizer

/**
 * Channel names without the provider's decorations (Teluma addition, Appearance > TV guide > Clean channel names):
 * country / language prefixes ("FR|", "|FR|", "[FR]", "FR:", "UK - ") and quality suffixes ("FHD", "HD", "4K", "HEVC",
 * "ᴴᴰ"...). Display only: the stored name, the channel key and the guide matching keep the playlist's name.
 * "+1" (the channel one hour later) is a channel of its own and stays.
 */
object NameClean {
    /** separators around a prefix or suffix code */
    private const val SEP = "|│┃▎▏:•●◉★►▶»"

    /** country codes accepted before " - " (a hyphen alone is too common in real names to take any code) */
    internal val COUNTRIES = ("AF AL AM AR AT AU AZ BA BE BG BR BY CA CH CL CN CO CY CZ DE DK DZ EE EG ES FI FR GB GE GR HR HU " +
        "ID IE IL IN IQ IR IS IT JO JP KR KW KZ LB LT LU LV LY MA MD ME MK MT MX MY NL NO NZ PE PH PK PL PS PT QA RO RS RU SA " +
        "SE SG SI SK SN SY TH TN TR TW UA UK US UY VN YE ZA EN EXYU ARB LAT AFR").split(' ').toHashSet()

    /** quality and format words, compared in upper case */
    private val TAGS = ("FHD UHD HD SD HQ LQ 4K 8K HEVC H265 H.265 H264 H.264 X265 HDR HDR10 HLG 1080P 1080I 720P 576P 2160P 4320P " +
        "25FPS 50FPS 60FPS ULTRAHD FULLHD FULL-HD ULTRA-HD UHD/4K HD/SD").split(' ').toHashSet()
    /** "Ultra HD", "Full HD" at the end */
    private val TWO_WORDS = Regex("\\s+(?:ultra|full)\\s+hd\\s*$", RegexOption.IGNORE_CASE)

    // "FR|", "|FR|", "[FR]", "(FR)", "FR:", "FR :", "FR▎", "VIP|", "FHD|" (upper-case code of 2-5 letters or digits, at least one letter)
    private val PREFIX = Regex("^[\\s$SEP\\[(]*([A-Z0-9][A-Z0-9-]{1,4})\\s*(?:[$SEP]+|[\\])]\\s*[$SEP]*)\\s*")
    // "FR - TF1": known country codes only
    private val PREFIX_DASH = Regex("^\\s*([A-Z]{2,4})\\s+[-–—]\\s+")
    // "(FHD)", "[HEVC]", "|FR|", "(FR)", "- 4K", "| HD" at the end
    private val SUFFIX_WRAPPED = Regex("\\s*[$SEP\\[(-]+\\s*([^\\s$SEP\\[\\]()]{1,10})\\s*[$SEP\\])]*\\s*$")
    private val LAST_WORD = Regex("\\s+(\\S+)\\s*$")
    /** superscript and modifier letters ("ᴴᴰ", "ᶠᴴᴰ", "⁴ᴷ", "ᴿᴬᵂ") */
    private val SUPERSCRIPT = Regex("[\\u02B0-\\u02FF\\u1D2C-\\u1D6A\\u1D9B-\\u1DBF\\u2070-\\u209F\\u00B2\\u00B3\\u00B9\\u2122]+\\s*$")
    private val EDGES = Regex("^[\\s$SEP\\-–—]+|[\\s$SEP\\-–—]+$")

    private fun isTag(w: String) = w.uppercase() in TAGS
    /** a prefix code: letters only ("FR", "VIP", "EXYU"), or a quality word ("4K|"); "TF1:" or "M6|" are names */
    private fun isCode(w: String) = isTag(w) || w.length in 2..5 && w.all { it in 'A'..'Z' }

    /** names cleaned so far: every load of the lists cleans every channel's name again (up to ~15 regex passes each) */
    private val memo = HashMap<String, String>()

    fun clean(name: String): String {
        synchronized(memo) { memo[name]?.let { return it } }
        val n = cleanNow(name)
        synchronized(memo) { if (memo.size >= 100_000) memo.clear(); memo[name] = n }
        return n
    }

    private fun cleanNow(name: String): String {
        var n = name.trim()
        // prefixes, as many as there are ("|FR| |FHD| TF1"), a name never left empty
        for (round in 0 until 4) {
            val m = PREFIX.find(n) ?: PREFIX_DASH.find(n)?.takeIf { it.groupValues[1] in COUNTRIES } ?: break
            val code = m.groupValues[1]
            val rest = n.substring(m.range.last + 1)
            // "TF1: ...", "M6| ..." (digits: names, not codes) and "24:" stay
            if (!isCode(code) || rest.isBlank()) break
            n = rest.trim()
        }
        for (round in 0 until 4) {
            val before = n
            TWO_WORDS.find(n)?.let { m -> if (m.range.first > 0) n = n.substring(0, m.range.first) }
            SUPERSCRIPT.find(n)?.let { m -> if (m.range.first > 0) n = n.substring(0, m.range.first).trimEnd() }
            val w = SUFFIX_WRAPPED.find(n)
            if (w != null && w.range.first > 0 && (isTag(w.groupValues[1]) || w.groupValues[1].uppercase() in COUNTRIES && w.value.any { it in "|[(" + SEP })) {
                n = n.substring(0, w.range.first).trimEnd()
            } else {
                val l = LAST_WORD.find(n)
                if (l != null && l.range.first > 0 && isTag(l.groupValues[1])) n = n.substring(0, l.range.first).trimEnd()
            }
            n = n.replace(EDGES, "")
            if (n == before) break
        }
        return n.ifEmpty { name.trim() }
    }

    /**
     * Key to find the same channel under another name: cleaned, accents dropped, lower case, letters and digits only
     * ("FR| TF1 FHD" and "TF1 HD" give "tf1"; "Canal+" gives "canalplus" so that it is not "Canal").
     */
    fun matchKey(name: String): String {
        val c = Normalizer.normalize(clean(name).replace("+", "plus").replace("&", "and"), Normalizer.Form.NFD)
        val sb = StringBuilder(c.length)
        for (ch in c) if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt() && ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        return sb.toString()
    }
}
