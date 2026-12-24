package com.thoxy.teluma.bridge

import com.thoxy.teluma.App
import com.thoxy.teluma.bridge.Bridge.arg

/**
 * Every stored option, from the inventory built out of the code (assets/bridge/options.json, made by
 * tools/teluma-mcp/gen_options.py): key, store, type, default, scope, the Settings section and label when the UI shows
 * it, allowed values. Read with the current value; set with the type and the allowed values checked, then applied live
 * as a change in Settings is ([Manage.applyLive]).
 */
object Options {
    class Opt(val key: String, val store: String, val type: String, val scope: String, val default: Any?, val label: String?, val section: String?,
              val values: List<Any?>?, val range: List<Long>?, val prop: String?)

    val all: List<Opt> by lazy {
        val text = App.app.assets.open("bridge/options.json").bufferedReader().readText()
        @Suppress("UNCHECKED_CAST")
        ((Json.parse(text) as Map<String, Any?>)["options"] as List<Map<String, Any?>>).map { m ->
            Opt(m["key"] as String, m["store"] as String, m["type"] as? String ?: "string", m["scope"] as? String ?: "global", m["default"],
                m["label"] as? String, m["section"] as? String, m["values"] as? List<Any?>, (m["range"] as? List<*>)?.map { (it as Number).toLong() }, m["prop"] as? String)
        }
    }

    private fun store(s: String) = App.app.getSharedPreferences(s, 0)

    /** the stored keys an option stands for: itself, or one per playlist / item ("hours_<playlist>" -> hours_3, hours_7) */
    private fun concrete(o: Opt): List<String> {
        if (!o.key.contains('<')) return listOf(o.key)
        val pre = o.key.substringBefore('<')
        val suf = o.key.substringAfter('>')
        return store(o.store).all.keys.filter { it.startsWith(pre) && it.endsWith(suf) && it.length > pre.length + suf.length }.sorted()
    }

    fun find(key: String): Opt? = all.firstOrNull { it.key == key || it.prop == key }
        ?: all.firstOrNull { o -> o.key.contains('<') && key.startsWith(o.key.substringBefore('<')) && key.endsWith(o.key.substringAfter('>')) && (o.scope != "playlist" || key.removePrefix(o.key.substringBefore('<')).removeSuffix(o.key.substringAfter('>')).toLongOrNull() != null) }

    fun value(o: Opt, k: String, reveal: Boolean): Any? = store(o.store).all[k].let { v -> Mask.pref(k, if (v is Set<*>) v.toList() else v, reveal) }

    /** {key: value} of every option that is set (the config's options part) */
    fun values(reveal: Boolean): Map<String, Any?> {
        val out = java.util.TreeMap<String, Any?>()
        for (o in all) for (k in concrete(o)) store(o.store).all[k]?.let { out[if (o.store == "teluma") k else "${o.store}/$k"] = Mask.pref(k, if (it is Set<*>) it.toList() else it, reveal) }
        return out
    }

    /** checks a value against the option: its type, its listed values, its range */
    fun check(o: Opt, v: Any?): Any? {
        if (v == null) return null
        val x: Any = when (o.type) {
            "bool" -> when (v) { is Boolean -> v; "true", "on", "1", 1L -> true; "false", "off", "0", 0L -> false; else -> throw Bridge.Fail("bad_value", "${o.key} is a bool, not '$v'") }
            "int", "long" -> (v as? Number)?.toLong() ?: v.toString().toLongOrNull() ?: throw Bridge.Fail("bad_value", "${o.key} is a number, not '$v'")
            "float" -> (v as? Number)?.toDouble() ?: v.toString().toDoubleOrNull() ?: throw Bridge.Fail("bad_value", "${o.key} is a number, not '$v'")
            else -> if (v is List<*>) v else v.toString()
        }
        o.values?.let { vals -> if (vals.none { it == x || it.toString() == x.toString() }) throw Bridge.Fail("bad_value", "${o.key}: '$v' is not one of $vals") }
        o.range?.let { (lo, hi) -> val n = (x as? Number)?.toLong(); if (n != null && (n < lo || n > hi)) throw Bridge.Fail("bad_value", "${o.key}: $n outside $lo..$hi") }
        return x
    }

    fun set(vals: Map<String, Any?>, r: Bridge.Req): Map<String, Any?> {
        val done = LinkedHashMap<String, Any?>()
        for ((key, v) in vals) {
            val (storeName, k) = if ('/' in key) key.substringBefore('/') to key.substringAfter('/') else null to key
            val o = find(k) ?: throw Bridge.Fail("unknown_option", "no option '$k'", "options.list {q:'${k.take(6)}'}")
            val real = if (o.key == k && o.prop == null || o.key == k) o.key else if (o.prop == k) o.key else k
            if (real.contains('<')) throw Bridge.Fail("bad_args", "'$k' is per ${o.scope}: give the real key (e.g. ${o.key.replace(Regex("<\\w+>"), "3")})")
            val x = check(o, v)
            val type = when (o.type) { "bool" -> "b"; "int" -> "i"; "long" -> "l"; "float" -> "f"; "list" -> "s"; else -> "s" }
            Manage.setPref(storeName ?: o.store, real, if (o.type == "list" && x is List<*>) x.joinToString("\n") else x, type)
            done[real] = x
        }
        Manage.applyLive(done.keys)
        return done
    }

    fun register() {
        Bridge.command("options.list", "every option of the app (from the code): key, type, value now, default, Settings section > label, allowed values. Filters: section, q (key or label), scope, set",
            arg("section", "string", "Settings section (e.g. Player, EPG, Groups)"), arg("q", "string", "text in key or label"), arg("scope", "string", "global|playlist|item"),
            arg("set", "bool", "only options with a stored value"), arg("labelled", "bool", "only options the Settings show"), arg("n", "int", "default 400")) { r ->
            val q = r.str("q"); val sec = r.str("section")
            val rows = all.filter { o ->
                (sec == null || o.section?.contains(sec, true) == true) && (q == null || o.key.contains(q, true) || o.label?.contains(q, true) == true || o.prop?.contains(q, true) == true) &&
                    (r.str("scope") == null || o.scope == r.str("scope")) && (r.bool("labelled") != true || o.label != null)
            }.flatMap { o -> concrete(o).ifEmpty { listOf(o.key) }.map { k -> o to k } }
                .filter { (o, k) -> r.bool("set") != true || store(o.store).contains(k) }
            linkedMapOf("n" to rows.size, "cols" to "key,type,value,default,section>label,values|range,store",
                "rows" to rows.take(r.int("n") ?: 400).map { (o, k) ->
                    listOf(k, o.type, if (k.contains('<')) null else value(o, k, r.reveal), o.default, listOfNotNull(o.section, o.label).joinToString(" > ").ifEmpty { null },
                        o.values ?: o.range, o.store.takeIf { it != "teluma" })
                })
        }
        Bridge.command("options.get", "options by key (or Prefs property name): value, default, type, where in Settings", arg("keys", "list", "keys", true), arg("reveal", "bool", "adb only")) { r ->
            r.list("keys")!!.associateWith { k ->
                val o = find(k) ?: throw Bridge.Fail("unknown_option", "no option '$k'", "options.list {q:'$k'}")
                val real = if (o.prop == k) o.key else k
                linkedMapOf("v" to value(o, real, r.reveal), "default" to o.default, "type" to o.type, "where" to listOfNotNull(o.section, o.label).joinToString(" > ").ifEmpty { null },
                    "values" to o.values, "range" to o.range, "set" to store(o.store).contains(real))
            }
        }
        Bridge.command("options.set", "sets options {key: value} (null: back to the default), checked against type and allowed values, applied live as Settings does (lists, engine, layout, language)",
            arg("values", "object", "{key: value}", true)) { r -> set(r.map("values") ?: throw Bridge.Fail("bad_args", "values is an object"), r) }
        Bridge.command("options.sections", "the Settings sections and how many options each holds") { _ -> all.groupingBy { it.section ?: "(not in Settings)" }.eachCount().toSortedMap() }
    }
}
