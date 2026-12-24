package com.thoxy.teluma.bridge

/**
 * The bridge's JSON, by hand (org.json is a stub in unit tests): parsed into Map / List / String / Long / Double /
 * Boolean / null; written compactly, nulls and empty maps left out of objects (token-cheap answers).
 */
object Json {
    class Bad(msg: String) : IllegalArgumentException(msg)

    fun parse(s: String): Any? {
        val p = P(s); p.ws()
        val v = p.value(); p.ws()
        if (p.i != s.length) throw Bad("trailing data at ${p.i}")
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            if (i >= s.length) throw Bad("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> word("true", true); 'f' -> word("false", false); 'n' -> word("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw Bad("unexpected '$c' at $i")
            }
        }
        fun word(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) throw Bad("bad literal at $i"); i += w.length; return v }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>(); i++; ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws(); if (i >= s.length || s[i] != '"') throw Bad("key expected at $i")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') throw Bad("':' expected at $i")
                i++; ws(); m[k] = value(); ws()
                if (i >= s.length) throw Bad("unexpected end")
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return m }
                throw Bad("',' or '}' expected at $i")
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>(); i++; ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws(); l += value(); ws()
                if (i >= s.length) throw Bad("unexpected end")
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; return l }
                throw Bad("',' or ']' expected at $i")
            }
        }
        fun str(): String {
            val b = StringBuilder(); i++
            while (true) {
                if (i >= s.length) throw Bad("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> {
                        if (i >= s.length) throw Bad("unterminated string")
                        when (val e = s[i++]) {
                            'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                            'u' -> { if (i + 4 > s.length) throw Bad("bad escape"); b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> b.append(e)
                        }
                    }
                    else -> b.append(c)
                }
            }
        }
        fun num(): Any {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw Bad("bad number '$t'")
        }
    }

    fun write(v: Any?): String = StringBuilder().also { put(it, v) }.toString()

    fun put(b: StringBuilder, v: Any?) {
        when (v) {
            null -> b.append("null")
            is String -> quote(b, v)
            is Boolean, is Int, is Long, is Short, is Byte -> b.append(v.toString())
            is Float -> num(b, v.toDouble())
            is Double -> num(b, v)
            is Number -> b.append(v.toString())
            is Map<*, *> -> {
                b.append('{'); var first = true
                for ((k, x) in v) {
                    if (x == null || (x is Map<*, *> && x.isEmpty())) continue
                    if (!first) b.append(','); first = false
                    quote(b, k.toString()); b.append(':'); put(b, x)
                }
                b.append('}')
            }
            is Iterable<*> -> { b.append('['); var first = true; for (x in v) { if (!first) b.append(','); first = false; put(b, x) }; b.append(']') }
            is Array<*> -> put(b, v.asList())
            is IntArray -> put(b, v.asList())
            is LongArray -> put(b, v.asList())
            is CharSequence -> quote(b, v.toString())
            is Enum<*> -> quote(b, v.name)
            else -> quote(b, v.toString())
        }
    }

    private fun num(b: StringBuilder, d: Double) {
        if (d.isNaN() || d.isInfinite()) { b.append("null"); return }
        if (d == Math.floor(d) && Math.abs(d) < 1e15) b.append(d.toLong()) else b.append(((d * 1000).let { Math.round(it) } / 1000.0).toString())
    }

    private fun quote(b: StringBuilder, s: String) {
        b.append('"')
        for (c in s) when {
            c == '"' -> b.append("\\\""); c == '\\' -> b.append("\\\\")
            c == '\n' -> b.append("\\n"); c == '\r' -> b.append("\\r"); c == '\t' -> b.append("\\t")
            c < ' ' -> b.append("\\u%04x".format(c.code))
            else -> b.append(c)
        }
        b.append('"')
    }
}
