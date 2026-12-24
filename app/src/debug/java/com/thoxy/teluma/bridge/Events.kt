package com.thoxy.teluma.bridge

/**
 * The app's own logs and the bridge's structured events, in one ring: read since a cursor, filtered by tag / level /
 * text, waited for (long poll). The logs come from logcat limited to this process (an app may read its own), so the
 * zap trace (TelumaZap), the linked devices (TelumaLink) and the sync lines (Teluma) arrive without any hook.
 */
object Events {
    class E(val seq: Long, val t: Long, val tag: String, val lvl: Char, val msg: String, val data: Map<String, Any?>? = null)

    private const val CAP = 5000
    private val ring = ArrayDeque<E>()
    private var seq = 0L
    private val lock = Object()

    val cursor get() = synchronized(lock) { seq }

    fun add(tag: String, lvl: Char, msg: String, data: Map<String, Any?>? = null, t: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ring.addLast(E(++seq, t, tag, lvl, msg, data))
            if (ring.size > CAP) ring.removeFirst()
            lock.notifyAll()
        }
    }

    /** a structured event of the bridge (tag "ev.<kind>") */
    fun event(kind: String, data: Map<String, Any?>) = add("ev.$kind", 'I', kind, data)

    private const val LEVELS = "VDIWEF"

    class Filter(val tags: List<String>?, val minLevel: Char?, val grep: String?) {
        private val re = grep?.let { Regex(it, RegexOption.IGNORE_CASE) }
        fun ok(e: E): Boolean =
            (tags.isNullOrEmpty() || tags.any { t -> if (t.endsWith("*")) e.tag.startsWith(t.dropLast(1)) else e.tag == t }) &&
                (minLevel == null || LEVELS.indexOf(e.lvl) >= LEVELS.indexOf(minLevel.uppercaseChar())) &&
                (re == null || re.containsMatchIn(e.msg) || re.containsMatchIn(e.tag))
    }

    /** events after [since] matching [f], at most [n] (the latest); waits up to [waitMs] for a first one */
    fun since(since: Long, f: Filter, n: Int, waitMs: Long): Pair<Long, List<E>> {
        val end = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            while (true) {
                val out = ring.filter { it.seq > since && f.ok(it) }
                if (out.isNotEmpty() || System.currentTimeMillis() >= end) return seq to out.takeLast(n)
                lock.wait((end - System.currentTimeMillis()).coerceAtLeast(1))
            }
        }
    }

    fun json(e: E, t0: Long?): Map<String, Any?> = linkedMapOf(
        "n" to e.seq, "t" to if (t0 != null) e.t - t0 else e.t, "tag" to e.tag, "l" to e.lvl.toString().takeIf { e.lvl != 'I' },
        "m" to e.msg.takeIf { e.data == null || it != e.tag.removePrefix("ev.") }, "d" to e.data,
    )

    /** `logcat -v epoch` line: "  1733670000.123  1234  1250 I TelumaZap: + 120 ms  first frame" */
    private val LINE = Regex("^\\s*(\\d+)\\.(\\d+)\\s+\\d+\\s+\\d+\\s+([VDIWEF])\\s+(.*?)\\s*: (.*)$")

    fun parseLine(l: String): E? {
        val m = LINE.find(l) ?: return null
        val (sec, frac, lv, tag, msg) = m.destructured
        return E(0, sec.toLong() * 1000 + frac.padEnd(3, '0').take(3).toLong(), tag, lv[0], msg)
    }

    @Volatile private var reader: Thread? = null

    /** Reads this process's logcat into the ring (a daemon thread; restarts if logcat ends). */
    fun startLogcat(pid: Int) {
        if (reader != null) return
        reader = Thread({
            while (true) {
                try {
                    val p = ProcessBuilder("logcat", "--pid=$pid", "-v", "epoch", "-T", "1").redirectErrorStream(true).start()
                    p.inputStream.bufferedReader().forEachLine { l ->
                        val e = parseLine(l) ?: return@forEachLine
                        if (e.tag != "TelumaBridgeQuiet") add(e.tag, e.lvl, e.msg, t = e.t)
                    }
                } catch (_: Throwable) {}
                try { Thread.sleep(2000) } catch (_: InterruptedException) { return@Thread }
            }
        }, "bridge-logcat").apply { isDaemon = true; start() }
    }

    // ---- traces: a scenario's events, with the zaps laid out

    @Volatile var traceFrom: Long? = null; private set
    @Volatile var traceTags: List<String>? = null; private set

    fun traceStart(tags: List<String>?) { traceFrom = cursor; traceTags = tags }

    fun traceStop(): Map<String, Any?> {
        val from = traceFrom ?: throw Bridge.Fail("no_trace", "no trace running", "trace.start first")
        traceFrom = null
        val (_, ev) = since(from, Filter(traceTags ?: listOf("TelumaZap", "TelumaLink", "Teluma", "ev.*"), null, null), CAP, 0)
        val t0 = ev.firstOrNull()?.t
        return linkedMapOf("events" to ev.size, "zaps" to zaps(ev), "log" to ev.map { json(it, t0) })
    }

    /** The zap traces among [ev]: {what, marks: {event: ms}} per channel change. */
    fun zaps(ev: List<E>): List<Map<String, Any?>> {
        val out = ArrayList<MutableMap<String, Any?>>()
        for (e in ev) {
            if (e.tag != "TelumaZap") continue
            if (e.msg.startsWith("---- zap ")) { out += linkedMapOf("what" to e.msg.removePrefix("---- zap "), "marks" to LinkedHashMap<String, Long>()); continue }
            val m = Regex("^\\+\\s*(\\d+) ms\\s+(.*)$").find(e.msg) ?: continue
            @Suppress("UNCHECKED_CAST") val marks = out.lastOrNull()?.get("marks") as? LinkedHashMap<String, Long> ?: continue
            marks.putIfAbsent(m.groupValues[2], m.groupValues[1].toLong())
        }
        return out
    }
}
