package com.thoxy.teluma.bridge

/**
 * The control and audit bridge (debug builds only, docs/bridge.md): a registry of state providers and commands that
 * features fill ([provide], [command]), and the dispatch of a JSON request to them. Nothing here touches Android: the
 * transports (BridgeServer, BridgeEntry) and the main-thread runner ([onMain]) are given from outside, so the unit
 * tests drive it as it is.
 */
object Bridge {
    /** A structured failure: [code] for scripts, [hint] says what to do about it. */
    class Fail(val code: String, message: String, val hint: String? = null) : RuntimeException(message)

    class Arg(val name: String, val type: String, val help: String, val required: Boolean = false)

    class Command(val name: String, val help: String, val args: List<Arg>, val run: (Req) -> Any?)

    class Provider(val name: String, val help: String, val main: Boolean, val get: (Req) -> Any?)

    /** One call: [trusted] is the adb path (shell uid, content call, broadcast), the only one that may [reveal]. */
    class Req(val cmd: String, val args: Map<String, Any?>, val trusted: Boolean) {
        fun has(k: String) = args[k] != null
        fun str(k: String): String? = args[k]?.let { if (it is String) it else Json.write(it) }
        fun need(k: String): String = str(k) ?: throw Fail("bad_args", "'$cmd' needs '$k'", "bridge help $cmd")
        fun long(k: String): Long? = when (val v = args[k]) { is Number -> v.toLong(); is String -> v.toLongOrNull() ?: v.toDoubleOrNull()?.toLong(); else -> null }
        fun int(k: String): Int? = long(k)?.toInt()
        fun bool(k: String): Boolean? = when (val v = args[k]) { is Boolean -> v; is Number -> v.toInt() != 0; is String -> v == "true" || v == "1" || v == "on" || v == "yes"; else -> null }
        fun list(k: String): List<String>? = when (val v = args[k]) {
            null -> null; is List<*> -> v.map { it.toString() }; is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }; else -> listOf(v.toString())
        }
        @Suppress("UNCHECKED_CAST") fun map(k: String): Map<String, Any?>? = args[k] as? Map<String, Any?>
        /** passwords in clear: asked for, and on the adb path */
        val reveal get() = trusted && bool("reveal") == true
    }

    val commands = java.util.TreeMap<String, Command>()
    val providers = LinkedHashMap<String, Provider>()
    /** the providers [state] gives when no field is asked for */
    val defaults = ArrayList<String>()

    /** Runs [f] on the app's main thread and gives its result (the tests run it in place). */
    @Volatile var onMain: (() -> Any?) -> Any? = { it() }
    /** after an action: waits for the interface to settle and gives what changed ([Ui.settle] on the device) */
    @Volatile var afterAction: ((before: Map<String, Any?>) -> Any?)? = null

    fun command(name: String, help: String, vararg args: Arg, run: (Req) -> Any?) { commands[name] = Command(name, help, args.toList(), run) }

    /** A part of the state, read by [get]; [main]: on the main thread. [default]: in a bare `state`. */
    fun provide(name: String, help: String, main: Boolean = true, default: Boolean = false, get: (Req) -> Any?) {
        providers[name] = Provider(name, help, main, get)
        if (default && name !in defaults) defaults += name
    }

    fun arg(name: String, type: String, help: String, required: Boolean = false) = Arg(name, type, help, required)

    // ---- dispatch

    /** A request's text: one command object, an array of them (a batch), or JSON-RPC 2.0. Returns the answer's text. */
    fun handle(text: String, trusted: Boolean): String {
        val t0 = System.nanoTime()
        val parsed = try { Json.parse(text) } catch (e: Json.Bad) { return Json.write(fail(Fail("bad_json", e.message ?: "bad JSON", "send {\"cmd\":\"help\"}"), t0)) }
        return Json.write(handleValue(parsed, trusted, t0))
    }

    /**
     * The commands that read anything as it is stored (SQL can spell a password in hexadecimal, a file can be the
     * preferences themselves): no masking of their answers would be sure, so they are left to the adb path.
     */
    val RAW = setOf("db.query", "files", "inspect", "invoke")

    /** the device's secrets as they are now ([Manage] gives them) */
    @Volatile var secrets: () -> Collection<String> = { emptyList() }

    /** What the network mode answers holds no secret, whatever the command and the names it gives things. */
    fun handleValue(v: Any?, trusted: Boolean, t0: Long = System.nanoTime()): Any? =
        answer(v, trusted, t0).let { if (trusted) it else Mask.all(it, secrets()) }

    private fun answer(v: Any?, trusted: Boolean, t0: Long): Any? = when (v) {
        is List<*> -> mapOf("ok" to true, "r" to batch(v, trusted, stop = false), "ms" to ms(t0))
        is Map<*, *> -> if (v["jsonrpc"] != null) rpc(v, trusted) else one(v, trusted, t0)
        else -> fail(Fail("bad_request", "expected an object or an array", "{\"cmd\":\"state\"}"), t0)
    }

    private fun rpc(v: Map<*, *>, trusted: Boolean): Map<String, Any?> {
        val id = v["id"]
        @Suppress("UNCHECKED_CAST") val params = (v["params"] as? Map<String, Any?>) ?: emptyMap()
        return try {
            linkedMapOf("jsonrpc" to "2.0", "id" to id, "result" to call(Req(v["method"]?.toString() ?: "", params, trusted)))
        } catch (f: Throwable) {
            val e = asFail(f)
            linkedMapOf("jsonrpc" to "2.0", "id" to id, "error" to linkedMapOf("code" to -32000, "message" to e.message, "data" to linkedMapOf("code" to e.code, "hint" to e.hint)))
        }
    }

    private fun one(v: Map<*, *>, trusted: Boolean, t0: Long): Map<String, Any?> = try {
        val r = call(req(v, trusted))
        linkedMapOf("ok" to true, "r" to r, "ms" to ms(t0))
    } catch (f: Throwable) { fail(asFail(f), t0) }

    /** {"cmd": "x", "args": {...}} or {"cmd": "x", ...args inline} */
    @Suppress("UNCHECKED_CAST")
    fun req(v: Map<*, *>, trusted: Boolean): Req {
        val cmd = v["cmd"]?.toString() ?: throw Fail("bad_request", "no 'cmd'", "{\"cmd\":\"help\"}")
        val args = (v["args"] as? Map<String, Any?>) ?: v.filterKeys { it != "cmd" }.mapKeys { it.key.toString() }
        return Req(cmd, args, trusted)
    }

    /** The commands of a batch in order; [stop]: the first failure ends it. */
    fun batch(list: List<*>, trusted: Boolean, stop: Boolean): List<Any?> {
        val out = ArrayList<Any?>()
        for (x in list) {
            val t0 = System.nanoTime()
            val r = if (x is Map<*, *>) one(x, trusted, t0) else fail(Fail("bad_request", "batch items are objects"), t0)
            out += r
            if (stop && r["ok"] != true) break
        }
        return out
    }

    fun call(r: Req): Any? {
        val c = commands[r.cmd] ?: throw Fail("unknown_cmd", "no command '${r.cmd}'", nearest(r.cmd)?.let { "did you mean '$it'? (help lists all)" } ?: "help lists the commands")
        if (!r.trusted && r.cmd in RAW) throw Fail("adb_only", "'${r.cmd}' reads what is stored as it is: only over adb", "adb forward, or state / pref.get")
        for (a in c.args) if (a.required && !r.has(a.name)) throw Fail("bad_args", "'${c.name}' needs '${a.name}' (${a.type}): ${a.help}", "help ${c.name}")
        return c.run(r)
    }

    private fun nearest(cmd: String): String? = commands.keys.minByOrNull { lev(it, cmd) }?.takeIf { lev(it, cmd) <= 3 }
        ?: commands.keys.firstOrNull { it.startsWith(cmd) || cmd.startsWith(it) }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return d[b.length]
    }

    fun asFail(t: Throwable): Fail = when (t) {
        is Fail -> t
        is Json.Bad -> Fail("bad_json", t.message ?: "bad JSON")
        is IllegalArgumentException -> Fail("bad_args", t.message ?: t.toString())
        is java.util.concurrent.TimeoutException -> Fail("timeout", t.message ?: "timed out", "the app's main thread may be busy: try again, or logs")
        else -> Fail("error", t.toString(), t.stackTrace.take(3).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" })
    }

    private fun fail(f: Fail, t0: Long) = linkedMapOf("ok" to false, "error" to linkedMapOf("code" to f.code, "message" to f.message, "hint" to f.hint), "ms" to ms(t0))
    fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    // ---- state: field selection, and what changed since a cursor

    private val snaps = object : LinkedHashMap<Long, Map<String, String>>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, Map<String, String>>?) = size > 64
    }
    private var seq = 0L

    /** The providers [names] (null: the defaults; "all": every one), dotted paths keep only that part of one. */
    fun snapshot(names: List<String>?, r: Req): Map<String, Any?> {
        val want = when {
            names.isNullOrEmpty() -> defaults
            names == listOf("all") -> providers.keys.toList()
            else -> names
        }
        val out = LinkedHashMap<String, Any?>()
        val byTop = want.groupBy { it.substringBefore('.') }
        val onMainList = byTop.keys.filter { providers[it]?.main == true }
        val mainVals = if (onMainList.isEmpty()) emptyMap() else {
            @Suppress("UNCHECKED_CAST")
            onMain { onMainList.associateWith { k -> safe { providers[k]!!.get(r) } } } as Map<String, Any?>
        }
        for ((top, paths) in byTop) {
            val p = providers[top] ?: throw Fail("unknown_field", "no state field '$top'", "fields: " + providers.keys.joinToString(","))
            val v = if (p.main) mainVals[top] else safe { p.get(r) }
            if (paths.any { it == top }) out[top] = v
            else for (path in paths) out[path] = pick(v, path.substringAfter('.'))
        }
        return out
    }

    private fun safe(f: () -> Any?): Any? = try { f() } catch (t: Throwable) { mapOf("error" to t.toString()) }

    fun pick(v: Any?, path: String): Any? {
        var cur = v
        for (k in path.split('.')) cur = when (cur) { is Map<*, *> -> cur[k]; is List<*> -> k.toIntOrNull()?.let { cur.getOrNull(it) }; else -> null }
        return cur
    }

    /** "a.b" -> leaf, lists kept whole (their JSON) */
    fun flatten(v: Any?, prefix: String = "", out: MutableMap<String, String> = LinkedHashMap()): Map<String, String> {
        if (v is Map<*, *> && v.isNotEmpty()) for ((k, x) in v) { if (x != null) flatten(x, if (prefix.isEmpty()) k.toString() else "$prefix.$k", out) }
        else if (prefix.isNotEmpty()) out[prefix] = Json.write(v)
        return out
    }

    /** A state answer: whole, or (with [since]) only the paths that changed since that cursor. */
    fun state(names: List<String>?, since: Long?, r: Req): Map<String, Any?> {
        val s = snapshot(names, r)
        val flat = flatten(s)
        val cur: Long
        val old: Map<String, String>?
        synchronized(snaps) { cur = ++seq; old = since?.let { snaps[it] }; snaps[cur] = flat }
        if (since == null || old == null) return linkedMapOf("cursor" to cur, "full" to (since != null).takeIf { it }, "state" to s)
        val changed = LinkedHashMap<String, Any?>()
        for ((k, v) in flat) if (old[k] != v) changed[k] = Json.parse(v)
        val gone = old.keys.filter { it !in flat }
        return linkedMapOf("cursor" to cur, "changed" to changed, "gone" to gone.takeIf { it.isNotEmpty() })
    }

    /** What changed from [a] to [b] (flattened), as the answer of an action shows it. */
    fun diff(a: Map<String, Any?>, b: Map<String, Any?>): Map<String, Any?> {
        val fa = flatten(a); val fb = flatten(b)
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in fb) if (fa[k] != v) out[k] = Json.parse(v)
        val gone = fa.keys.filter { it !in fb }
        if (gone.isNotEmpty()) out["gone"] = gone
        return out
    }

    // ---- wait_for: small expressions over state paths

    /**
     * `playing.state == READY && playing.pos > 2000`: paths, operators == != > >= < <= ~ (contains, case-insensitive)
     * !~, `exists path`, `!exists path`, joined by && and ||(no parentheses; && binds tighter).
     */
    fun eval(expr: String, get: (String) -> Any?): Boolean =
        expr.split("||").any { alt -> alt.split("&&").all { term(it.trim(), get) } }

    /** the top-level state fields an expression reads */
    fun fieldsOf(expr: String): List<String> = expr.split("||", "&&").mapNotNull { t ->
        val s = t.trim().removePrefix("!").removePrefix("exists ").trim()
        Regex("^([A-Za-z_][\\w]*)").find(s)?.groupValues?.get(1)
    }.distinct()

    private val ops = listOf("==", "!=", ">=", "<=", "!~", ">", "<", "~")

    private fun term(t: String, get: (String) -> Any?): Boolean {
        if (t.startsWith("!exists ")) return get(t.removePrefix("!exists ").trim()) == null
        if (t.startsWith("exists ")) return get(t.removePrefix("exists ").trim()) != null
        val op = ops.firstOrNull { t.contains(it) } ?: return truthy(get(t))
        val l = t.substringBefore(op).trim(); val rv = t.substringAfter(op).trim().removeSurrounding("\"").removeSurrounding("'")
        val v = get(l)
        val vs = when (v) { null -> "null"; is String -> v; else -> Json.write(v) }
        val a = (v as? Number)?.toDouble() ?: vs.toDoubleOrNull(); val b = rv.toDoubleOrNull()
        return when (op) {
            "==" -> if (a != null && b != null) a == b else vs.equals(rv, ignoreCase = true)
            "!=" -> if (a != null && b != null) a != b else !vs.equals(rv, ignoreCase = true)
            "~" -> vs.contains(rv, ignoreCase = true)
            "!~" -> !vs.contains(rv, ignoreCase = true)
            else -> if (a == null || b == null) false else when (op) { ">" -> a > b; ">=" -> a >= b; "<" -> a < b; else -> a <= b }
        }
    }

    private fun truthy(v: Any?) = when (v) { null -> false; is Boolean -> v; is Number -> v.toDouble() != 0.0; is String -> v.isNotEmpty() && v != "false"; is Collection<*> -> v.isNotEmpty(); else -> true }

    /** Polls the state until [expr] holds (true) or [timeoutMs] passes (false); [r] gets the last state read. */
    fun waitFor(expr: String, timeoutMs: Long, r: Req, pollMs: Long = 50): Map<String, Any?> {
        val t0 = System.currentTimeMillis()
        val fields = fieldsOf(expr).filter { it in providers }
        if (fields.isEmpty()) throw Fail("bad_args", "no state field in '$expr'", "fields: " + providers.keys.joinToString(","))
        var last: Map<String, Any?>
        var polls = 0
        while (true) {
            last = snapshot(fields, r); polls++
            if (eval(expr) { path -> pick(last, path) }) return linkedMapOf("ok" to true, "ms" to System.currentTimeMillis() - t0, "polls" to polls)
            if (System.currentTimeMillis() - t0 >= timeoutMs) break
            Thread.sleep(pollMs)
        }
        val seen = fieldsPaths(expr).associateWith { pick(last, it) }
        throw Fail("wait_timeout", "'$expr' still false after ${timeoutMs} ms; now: ${Json.write(seen)}", "raise timeout, or check logs / state")
    }

    private fun fieldsPaths(expr: String) = expr.split("||", "&&").mapNotNull { t ->
        val s = t.trim().removePrefix("!exists ").removePrefix("exists ")
        (ops.firstOrNull { s.contains(it) }?.let { s.substringBefore(it) } ?: s).trim().takeIf { it.isNotEmpty() }
    }.distinct()

    // ---- self-description

    fun help(name: String?): Any? {
        if (name != null) {
            commands[name]?.let { c -> return linkedMapOf("cmd" to c.name, "help" to c.help, "args" to c.args.map { argJson(it) }) }
            providers[name]?.let { p -> return linkedMapOf("field" to p.name, "help" to p.help) }
            throw Fail("unknown_cmd", "no command or field '$name'")
        }
        return linkedMapOf(
            "request" to "POST /rpc {\"cmd\":NAME,\"args\":{...}} | [batch...] | JSON-RPC 2.0 {method,params,id}",
            "commands" to commands.values.associate { c -> c.name to (c.help + if (c.args.isEmpty()) "" else "  args: " + c.args.joinToString(" ") { a -> (if (a.required) "" else "[") + a.name + ":" + a.type + (if (a.required) "" else "]") }) },
            "fields" to providers.values.associate { it.name to it.help + if (it.name in defaults) " (default)" else "" },
        )
    }

    private fun argJson(a: Arg) = linkedMapOf("name" to a.name, "type" to a.type, "help" to a.help, "required" to a.required.takeIf { it })
}
