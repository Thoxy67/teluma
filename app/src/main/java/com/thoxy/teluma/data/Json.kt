package com.thoxy.teluma.data

import java.io.Reader
import java.io.StringReader

/**
 * Small JSON reader in plain Kotlin (objects as Map, arrays as List, numbers as Long or Double), tolerant of what
 * portals send. [stream] is offered every array element with the path of its array: return true to consume it,
 * the element is then not kept in the tree (a list of 20 000 channels never sits in memory as a whole).
 */
class Json private constructor(private val r: Reader, private val stream: ((path: List<String>, item: Any?) -> Boolean)?) {
    /**
     * Characters taken from [r] a block at a time: one read() per character costs a lock and a decoder call each (a
     * Stalker answer comes through a bare InputStreamReader), over tens of MB. Nothing reads [r] after [parse].
     */
    private val buf = CharArray(8192)
    private var pos = 0
    private var lim = 0
    private var c = read()
    private val path = ArrayList<String>()
    private val sb = StringBuilder()

    private fun read(): Int {
        if (pos == lim) {
            var n: Int
            do { n = r.read(buf, 0, buf.size) } while (n == 0)
            if (n < 0) return -1
            pos = 0; lim = n
        }
        return buf[pos++].code
    }

    private fun next() { c = read() }
    private fun ws() { while (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code || c == 0xFEFF) next() }
    private fun fail(what: String): Nothing = throw IllegalArgumentException("JSON: $what")

    /** how deep the arrays and objects go so far: past [MAX_DEPTH] the text is refused (no stack overflow on "[[[[...") */
    private var depth = 0

    private fun value(): Any? {
        ws()
        return when (c) {
            '{'.code, '['.code -> {
                if (++depth > MAX_DEPTH) fail("too deep")
                try { if (c == '{'.code) obj() else arr() } finally { depth-- }
            }
            '"'.code -> str()
            -1 -> fail("unexpected end")
            else -> literal()
        }
    }

    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        next(); ws()
        if (c == '}'.code) { next(); return m }
        while (true) {
            ws()
            if (c != '"'.code) fail("name expected")
            val k = str()
            ws()
            if (c != ':'.code) fail("':' expected")
            next()
            path.add(k)
            m[k] = value()
            path.removeAt(path.size - 1)
            ws()
            if (c == ','.code) { next(); continue }
            if (c == '}'.code) { next(); return m }
            fail("',' or '}' expected")
        }
    }

    private fun arr(): List<Any?> {
        val l = ArrayList<Any?>()
        next(); ws()
        if (c == ']'.code) { next(); return l }
        while (true) {
            val v = value()
            if (stream?.invoke(path, v) != true) l.add(v)
            ws()
            if (c == ','.code) { next(); continue }
            if (c == ']'.code) { next(); return l }
            fail("',' or ']' expected")
        }
    }

    private fun str(): String {
        sb.setLength(0)
        next()
        while (true) {
            when (c) {
                -1 -> fail("unterminated string")
                '"'.code -> { next(); return sb.toString() }
                '\\'.code -> {
                    next()
                    when (c) {
                        'n'.code -> sb.append('\n'); 't'.code -> sb.append('\t'); 'r'.code -> sb.append('\r')
                        'b'.code -> sb.append('\b'); 'f'.code -> sb.append('\u000C')
                        'u'.code -> {
                            var u = 0
                            repeat(4) { next(); u = u * 16 + Character.digit(c, 16).also { d -> if (d < 0) fail("bad \\u") } }
                            sb.append(u.toChar())
                        }
                        -1 -> fail("unterminated string")
                        else -> sb.append(c.toChar())
                    }
                    next()
                }
                else -> { sb.append(c.toChar()); next() }
            }
        }
    }

    private fun literal(): Any? {
        sb.setLength(0)
        while (c != -1 && c != ','.code && c != '}'.code && c != ']'.code && c > ' '.code) { sb.append(c.toChar()); next() }
        return when (val t = sb.toString()) {
            "null" -> null
            "true" -> true
            "false" -> false
            "" -> fail("value expected")
            // an integer too big for a Long stays its digits (as a Double, two ids would print the same)
            else -> t.toLongOrNull() ?: (if (t.all { it.isDigit() || it == '-' }) t.takeIf { it.trimStart('-').isNotEmpty() } else null) ?: t.toDoubleOrNull() ?: fail("bad value '$t'")
        }
    }

    companion object {
        const val MAX_DEPTH = 64

        fun parse(r: Reader, stream: ((path: List<String>, item: Any?) -> Boolean)? = null): Any? = Json(r, stream).value()
        fun parse(s: String): Any? = parse(StringReader(s))

        /** Writes maps, lists, strings, numbers and booleans back as JSON. */
        fun write(v: Any?, sb: StringBuilder = StringBuilder()): StringBuilder {
            when (v) {
                null -> sb.append("null")
                is Map<*, *> -> {
                    sb.append('{')
                    var first = true
                    for ((k, x) in v) { if (!first) sb.append(','); first = false; write(k.toString(), sb).append(':'); write(x, sb) }
                    sb.append('}')
                }
                is Iterable<*> -> {
                    sb.append('[')
                    var first = true
                    for (x in v) { if (!first) sb.append(','); first = false; write(x, sb) }
                    sb.append(']')
                }
                is Number, is Boolean -> sb.append(v.toString())
                else -> {
                    sb.append('"')
                    for (ch in v.toString()) when {
                        ch == '"' || ch == '\\' -> sb.append('\\').append(ch)
                        ch == '\n' -> sb.append("\\n")
                        ch < ' ' -> sb.append(String.format("\\u%04x", ch.code))
                        else -> sb.append(ch)
                    }
                    sb.append('"')
                }
            }
            return sb
        }

        /** Text of a scalar ("12", 12 and 12.0 all give "12"), null for null, objects and arrays. */
        fun text(v: Any?): String? = when (v) {
            is String -> v
            is Long, is Boolean -> v.toString()
            is Double -> if (v == Math.floor(v) && !v.isInfinite() && kotlin.math.abs(v) < 9.0e15) v.toLong().toString() else v.toString()
            else -> null
        }
    }
}

@Suppress("UNCHECKED_CAST")
internal fun Any?.obj(): Map<String, Any?>? = this as? Map<String, Any?>
internal fun Any?.list(): List<Any?>? = this as? List<Any?>
/** Non-blank text of a field. */
internal fun Map<String, Any?>.s(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { k -> Json.text(this[k])?.trim()?.takeIf { it.isNotEmpty() && it != "null" } }
internal fun Map<String, Any?>.flag(key: String): Boolean = s(key).let { it == "1" || it == "true" }
