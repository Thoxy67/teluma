package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.util.Lang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Every translation (res/values-xx/strings.xml, generated from i18n/xx.json by tools/i18n.py) against the English
 * strings: no key missing or unknown, the same placeholders, arrays of the same length, and every text formats. The
 * generated resources must match the i18n/ files value for value: an edit made in res/ instead of the JSON fails here.
 */
class TranslationsTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val i18n = File(res, "../../../../i18n").canonicalFile

    /** name -> texts (a string: one; an array: its items; plurals: quantity=text) */
    private fun read(dir: File): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, Map<String, String>>()
        dir.listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }?.sortedBy { it.name }?.forEach { f ->
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
            val nodes = doc.documentElement.childNodes
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                if (e.getAttribute("translatable") == "false") continue
                val name = e.getAttribute("name")
                assertTrue("${dir.name}/${f.name}: $name defined twice", name !in out)
                out[name] = when (e.tagName) {
                    "string" -> mapOf("" to unescape(e.textContent))
                    "string-array" -> items(e, "item").withIndex().associate { "${it.index}" to unescape(it.value.textContent) }
                    "plurals" -> items(e, "item").associate { it.getAttribute("quantity") to unescape(it.textContent) }
                    else -> continue
                }
            }
        }
        return out
    }

    private fun items(e: Element, tag: String): List<Element> {
        val l = e.getElementsByTagName(tag)
        return (0 until l.length).map { l.item(it) as Element }
    }

    /** aapt collapses these, not a no-break space */
    private val WS = " \t\n\r"

    /** what aapt makes of a resource text: escapes, quotes, collapsed white space */
    private fun unescape(s: String): String {
        val b = StringBuilder(); var quoted = false; var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val n = s[i + 1]
                    if (n == 'u' && i + 6 <= s.length) { b.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue }
                    b.append(when (n) { 'n' -> '\n'; 't' -> '\t'; else -> n }); i += 2; continue
                }
                c == '"' -> quoted = !quoted
                !quoted && c in WS -> { if (b.isEmpty() || b.last() != ' ') b.append(' '); while (i + 1 < s.length && s[i + 1] in WS) i++ }
                else -> b.append(c)
            }
            i++
        }
        return if (s.trimStart().startsWith('"')) b.toString() else b.toString().trim(' ')
    }

    private val fmt = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([sdfxXceEgGbhoS])|%%|%n""")

    /** argument index -> conversion ("s", "d"...) */
    private fun args(s: String): Map<Int, Char> {
        val out = HashMap<Int, Char>(); var seq = 0
        for (m in fmt.findAll(s)) {
            if (m.value == "%%" || m.value == "%n") continue
            val idx = m.groupValues[1].takeIf { it.isNotEmpty() }?.toInt() ?: ++seq
            out[idx] = m.groupValues[2].last()
        }
        return out
    }

    private fun dummy(c: Char): Any = when (c) { 'd', 'x', 'X', 'o' -> 7; 'f', 'e', 'E', 'g', 'G' -> 1.5; 'c' -> 'x'; 'b' -> true; else -> "x" }

    private val locales by lazy {
        res.listFiles { f -> f.isDirectory && f.name.startsWith("values-") && f.listFiles()!!.any { it.name.startsWith("strings") } }!!
            .sortedBy { it.name }
    }

    @Test fun placeholdersAndKeys() {
        val en = read(File(res, "values"))
        val errors = ArrayList<String>()
        val missing = LinkedHashMap<String, List<String>>()
        for (dir in locales) {
            val loc = read(dir)
            val l = dir.name.removePrefix("values-")
            missing[l] = en.keys.filter { it !in loc }
            for ((name, texts) in loc) {
                val e = en[name]
                if (e == null) { errors += "$l: $name is not an English string"; continue }
                val plural = texts.keys.any { it in setOf("zero", "one", "two", "few", "many", "other") } && "" !in texts
                if (!plural && texts.keys != e.keys) errors += "$l: $name has ${texts.size} items, English ${e.size}"
                for ((q, t) in texts) {
                    val ref = if (plural) e["other"] ?: e.values.first() else e[q] ?: continue
                    val want = args(ref); val got = args(t)
                    // a plural form may name its number in words ("one season") and drop the %d
                    if (plural && got.isEmpty() && q != "other") continue
                    if (want != got) errors += "$l: $name${if (q.isEmpty()) "" else "[$q]"} placeholders $got, English $want: $t"
                    else if (want.isNotEmpty()) {
                        val a = (1..(want.keys.maxOrNull() ?: 0)).map { dummy(want[it] ?: 's') }.toTypedArray()
                        try { String.format(Locale.ROOT, t, *a) } catch (x: Exception) { errors += "$l: $name does not format: ${x.message}: $t" }
                    }
                }
            }
        }
        missing.filterValues { it.isNotEmpty() }.forEach { (l, k) -> println("$l: ${k.size} missing (English shown): ${k.joinToString()}") }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
        assertEquals("missing translations (python3 -I tools/i18n.py missing <locale>)", emptyMap<String, List<String>>(), missing.filterValues { it.isNotEmpty() })
    }

    @Test fun pickerMatchesResources() {
        val folders = locales.map { it.name.removePrefix("values-") }.toSet()
        val config = Regex("""android:name="([^"]+)"""").findAll(File(res, "xml/locales_config.xml").readText()).map { it.groupValues[1] }.toList()
        assertEquals(Lang.ALL.map { it.first }.sorted(), config.sorted())
        for (tag in config) {
            if (tag == "en") continue
            val l = Locale.forLanguageTag(tag)
            val lang = if (l.language == "he") "iw" else l.language
            val folder = when {
                l.script.isNotEmpty() -> "b+$lang+${l.script}"
                l.country.isNotEmpty() && "$lang-r${l.country}" in folders -> "$lang-r${l.country}"
                else -> lang
            }
            assertTrue("$tag has no values-$folder", folder in folders)
        }
        assertEquals("one folder per language of the picker but English", config.size - 1, folders.size)
    }

    @Suppress("UNCHECKED_CAST")
    private fun json(f: File) = f.reader(Charsets.UTF_8).use { Json.parse(it) } as Map<String, Any?>

    /** a language file as read() gives the resources: name -> texts, "_meta" left out */
    @Suppress("UNCHECKED_CAST")
    private fun texts(lang: Map<String, Any?>): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, Map<String, String>>()
        for ((sec, keys) in lang) {
            if (sec.startsWith("_")) continue
            for ((k, v) in keys as Map<String, Any?>) out[k] = when (v) {
                is String -> mapOf("" to v)
                is List<*> -> v.withIndex().associate { "${it.index}" to it.value as String }
                else -> (v as Map<String, String>)
            }
        }
        return out
    }

    @Test fun resourcesMatchI18n() {
        val files = i18n.listFiles { f -> f.name.endsWith(".json") && !f.name.startsWith("_") }!!.sortedBy { it.name }
        val folders = files.map { it.name.removeSuffix(".json") }.map { if (it == "en") "values" else "values-$it" }
        val withStrings = res.listFiles { f -> f.isDirectory && f.listFiles()!!.any { it.name.startsWith("strings") } }!!.map { it.name }
        assertEquals("a res folder with strings for each i18n/*.json, and only those", folders.sorted(), withStrings.sorted())
        for ((f, folder) in files.zip(folders)) {
            val dir = File(res, folder)
            assertEquals("$folder: one strings.xml (tools/i18n.py gen)", listOf("strings.xml"),
                dir.listFiles { x -> x.name.startsWith("strings") }!!.map { it.name })
            val lang = json(f)
            val want = texts(lang); val got = read(dir)
            val diff = (want.keys + got.keys).filter { want[it] != got[it] }
            assertTrue("$folder/strings.xml differs from i18n/${f.name} (edit the JSON, then python3 -I tools/i18n.py gen): " +
                diff.take(10).joinToString { "$it: ${got[it]} != ${want[it]}" }, diff.isEmpty())
            // the picker names each language as its file does
            @Suppress("UNCHECKED_CAST") val meta = lang["_meta"] as Map<String, String>
            assertEquals("${f.name}: _meta.name != Lang.ALL", meta["name"], Lang.ALL.firstOrNull { it.first == meta["tag"] }?.second)
        }
    }
}
