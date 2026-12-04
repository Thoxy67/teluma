package com.thoxy.teluma.data

import java.text.Normalizer

/**
 * How the reference's search matches (TV layout), case and accents aside: the query's words follow each other in the
 * name, the last one possibly cut short ("emis" finds "émission", "tv b" finds "Histoire TV Backup" but not "BFM TV"),
 * or each of them is a whole word of the name, in any order ("one bbc" finds "BBC One"; "one bb" and "rte" find nothing).
 */
object SearchMatch {
    private val MARKS = Regex("\\p{Mn}+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    /**
     * lower-case words without accents. A name all in ASCII (most of them) is cut in one pass: there the general way
     * only lower-cases A-Z (nothing to decompose, no marks, no ligature) and splits on whatever is not a-z or 0-9,
     * so the words are the runs of ASCII letters and digits. A search reads 20,000 names this way per query.
     */
    fun words(s: String): List<String> {
        val out = ArrayList<String>()
        val n = s.length
        var i = 0
        while (i < n) {
            val c = s[i]
            if (c.code >= 0x80) return wordsGeneral(s)
            if (!asciiWordChar(c)) { i++; continue }
            val st = i
            var upper = false
            while (i < n) {
                val d = s[i]
                if (d.code >= 0x80) return wordsGeneral(s)
                if (!asciiWordChar(d)) break
                if (d in 'A'..'Z') upper = true
                i++
            }
            out += if (!upper) s.substring(st, i) else CharArray(i - st) { k -> s[st + k].let { if (it in 'A'..'Z') it + 32 else it } }.concatToString()
        }
        return out
    }

    private fun asciiWordChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** [words] for any text: lower case, ligatures œ æ spelled out, accents dropped, cut on what is neither letter nor digit */
    internal fun wordsGeneral(s: String): List<String> =
        NON_WORD.split(MARKS.replace(Normalizer.normalize(s.lowercase().replace("œ", "oe").replace("æ", "ae"), Normalizer.Form.NFD), "")).filter { it.isNotEmpty() }

    fun matches(name: String?, terms: List<String>): Boolean {
        if (name == null || terms.isEmpty()) return false
        val w = words(name)
        val n = terms.size
        for (i in 0..w.size - n) {
            if ((0 until n - 1).all { w[i + it] == terms[it] } && w[i + n - 1].startsWith(terms[n - 1])) return true
        }
        return terms.all { it in w }
    }

    /**
     * A LIKE pattern every match contains, to narrow the rows read from the database: the longest word of the query,
     * each letter that may carry an accent (or a ligature) left to '_'.
     */
    fun like(terms: List<String>): String {
        val t = terms.maxByOrNull { it.length } ?: return "%"
        return "%" + t.map { if (it in "aeiouycn") '_' else it }.joinToString("") + "%"
    }
}
