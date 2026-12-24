package com.thoxy.teluma.bridge

import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.thoxy.teluma.bridge.Bridge.arg
import com.thoxy.teluma.ui.ListPane
import com.thoxy.teluma.ui.MainActivity

/**
 * Checks that return findings: focus reachability with the D-pad (from the focus graph the views give, or by walking
 * with real keys), unlabelled controls, cut texts, jank of the screen, threads that grow, memory, and the checks
 * features add ([check]: the connection gate's invariant comes from LinkBridge).
 */
object Audit {
    class Finding(val check: String, val sev: String, val msg: String, val id: String? = null)

    val checks = linkedMapOf<String, Pair<String, (Bridge.Req) -> List<Finding>>>()
    fun check(name: String, help: String, f: (Bridge.Req) -> List<Finding>) { checks[name] = help to f }

    private var threadBase: Map<String, Int>? = null

    private val dirs = listOf(View.FOCUS_UP to "up", View.FOCUS_DOWN to "down", View.FOCUS_LEFT to "left", View.FOCUS_RIGHT to "right")

    /** The focus graph of the top window: from each focusable view, where each arrow goes (View.focusSearch). */
    fun focusGraph(): Map<String, Any?> {
        val root = Ui.roots().lastOrNull { it.hasWindowFocus() } ?: Ui.roots().last()
        val nodes = ArrayList<View>()
        fun collect(v: View) {
            if (v.visibility != View.VISIBLE || v.width == 0 || v.height == 0) return
            if (v.isFocusable && v.isEnabled) nodes += v
            if (v is android.view.ViewGroup && v.descendantFocusability != android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(root)
        val start = root.findFocus() ?: nodes.firstOrNull()
        val edges = nodes.associateWith { v -> dirs.mapNotNull { (d, n) -> v.focusSearch(d)?.takeIf { it !== v && it in nodes }?.let { n to it } } }
        val seen = LinkedHashSet<View>()
        val q = ArrayDeque<View>(); start?.let { q += it; seen += it }
        while (q.isNotEmpty()) { val v = q.removeFirst(); for ((_, t) in edges[v].orEmpty()) if (seen.add(t)) q += t }
        val ids = nodes.associateWith { Ui.idOf(it) ?: "?" }
        return linkedMapOf("start" to start?.let { ids[it] }, "nodes" to nodes.size, "reached" to seen.size,
            "unreachable" to nodes.filter { it !in seen }.map { linkedMapOf("id" to ids[it], "t" to Ui.label(it), "b" to Ui.bounds(it)) },
            "deadEnds" to nodes.filter { edges[it].isNullOrEmpty() && nodes.size > 1 }.map { ids[it] },
            "edges" to nodes.associate { v -> ids[v] to edges[v].orEmpty().associate { (d, t) -> d to ids[t] } })
    }

    fun register() {
        check("focus", "focusable elements of the top window that no chain of arrows reaches from the focus, and elements no arrow leaves (static: from the views' focus search; screens that move the focus themselves may differ: walk=N presses real keys)") { r ->
            val out = ArrayList<Finding>()
            if (r.bool("force") != true && Ui.main { Ui.roots().last().isInTouchMode && MainActivity.current?.isTv != true })
                return@check listOf(Finding("focus", "info", "touch interface in touch mode: D-pad reachability does not apply (force=true to run it anyway)"))
            val g = Ui.main { focusGraph() }
            @Suppress("UNCHECKED_CAST") for (u in g["unreachable"] as List<Map<String, Any?>>) out += Finding("focus", "warn", "not reachable with the arrows from the focus: ${u["t"] ?: "(no label)"}", u["id"] as String?)
            @Suppress("UNCHECKED_CAST") for (d in g["deadEnds"] as List<String?>) out += Finding("focus", "info", "no arrow leaves it (a trap unless Back or the screen handles it)", d)
            r.int("walk")?.let { n ->
                val seen = LinkedHashSet<String>()
                val order = listOf("right", "down", "left", "up")
                var dir = 0; var stuck = 0
                repeat(n) {
                    val before = Ui.main { Ui.roots().lastOrNull { it.hasWindowFocus() }?.findFocus()?.let { f -> (Ui.idOf(f) ?: "?") + ((f as? ListPane)?.let { "#${it.focus}" } ?: "") } }
                    before?.let { seen += it }
                    Ui.press(Ui.keyCode(order[dir])); Ui.settle(800, 60)
                    val after = Ui.main { Ui.roots().lastOrNull { it.hasWindowFocus() }?.findFocus()?.let { f -> (Ui.idOf(f) ?: "?") + ((f as? ListPane)?.let { "#${it.focus}" } ?: "") } }
                    if (after == before) { dir = (dir + 1) % 4; stuck++ } else stuck = 0
                    if (stuck >= 4) { out += Finding("focus", "warn", "the walk is stuck at $after: no arrow moves the focus", after); return@repeat }
                }
                out += Finding("focus", "info", "walk of $n keys visited ${seen.size} positions: ${seen.take(40)}")
            }
            out
        }
        check("labels", "controls that can take a click or the focus but say nothing (no text, no description): what a screen reader and the agent cannot name") { _ ->
            Ui.main {
                val out = ArrayList<Finding>()
                Ui.walk { id, v, _ ->
                    if (v.width == 0 || v.height == 0) return@walk false
                    if ((v.isClickable || v.isFocusable) && v !is ListPane && v !is EditText && Ui.label(v) == null && (v is ImageView || v !is android.view.ViewGroup || v.isClickable))
                        out += Finding("labels", "warn", "${v.javaClass.simpleName} ${Ui.bounds(v)} has no label", id)
                    true
                }
                out
            }
        }
        check("overflow", "texts cut by an ellipsis or by their box (a translation too long, a value that does not fit)") { _ ->
            Ui.main {
                val out = ArrayList<Finding>()
                Ui.walk { id, v, _ ->
                    if (v is TextView && v.isShown && v.width > 0) {
                        val l = v.layout
                        if (Ui.ellipsized(v)) out += Finding("overflow", "info", "cut with …: '${v.text.toString().take(60)}'", id)
                        else if (l != null && l.height > v.height - v.compoundPaddingTop - v.compoundPaddingBottom + 2 && v.maxLines != 1) out += Finding("overflow", "warn", "taller than its box (${l.height} > ${v.height}): '${v.text.toString().take(60)}'", id)
                    }
                    true
                }
                out
            }
        }
        check("jank", "frames longer than the display's frame time on the current screen since the last reset (reset=true)") { r ->
            val top = Ui.main { MainActivity.current?.top?.javaClass?.simpleName } ?: "?"
            val f = Perf.frames[top]
            val out = ArrayList<Finding>()
            if (f != null) synchronized(f) {
                if (f.n > 0 && f.slow * 100 / f.n >= 5) out += Finding("jank", "warn", "$top: ${f.slow}/${f.n} frames over twice the frame time, worst ${"%.0f".format(f.worstMs)} ms")
                else out += Finding("jank", "info", "$top: ${f.jank}/${f.n} janky, ${f.slow} slow, worst ${"%.0f".format(f.worstMs)} ms")
            } else out += Finding("jank", "info", "no frames counted on $top yet (hardware rendering only)")
            if (r.bool("reset") == true) Perf.frames.clear()
            out
        }
        check("threads", "thread groups that grew since the first audit (or reset=true): leaks of executors, readers, sockets") { r ->
            val now = Thread.getAllStackTraces().keys.groupingBy { it.name.replace(Regex("\\d+"), "#") }.eachCount()
            val base = threadBase.takeIf { r.bool("reset") != true } ?: now.also { threadBase = it }
            now.mapNotNull { (k, n) -> val b = base[k] ?: 0; if (n > b + 1) Finding("threads", "warn", "$k: $b -> $n threads") else null } +
                Finding("threads", "info", "${now.values.sum()} threads in ${now.size} groups")
        }
        check("memory", "heap near its limit, native memory, process memory") { _ ->
            val m = Perf.memory()
            val used = (m["heapKb"] as Long); val max = (m["heapMaxKb"] as Long)
            listOf(Finding("memory", if (used * 100 / max > 80) "warn" else "info", "heap ${used / 1024}/${max / 1024} MB, native ${(m["nativeKb"] as Long) / 1024} MB, PSS ${(m["pssKb"] as Int) / 1024} MB"))
        }

        Bridge.command("audit", "runs checks and returns findings (sev warn|info, element id): " + checks.keys.joinToString(", ") + "; all when none is given",
            arg("checks", "list", "which"), arg("walk", "int", "focus: press N real arrow keys"), arg("reset", "bool", "jank/threads: new baseline"), arg("warnOnly", "bool", "only warnings")) { r ->
            val which = r.list("checks") ?: checks.keys.toList()
            val out = LinkedHashMap<String, Any?>()
            for (c in which) {
                val ch = checks[c] ?: throw Bridge.Fail("bad_args", "no check '$c'", "checks: " + checks.keys.joinToString(","))
                val fs = try { ch.second(r) } catch (t: Throwable) { listOf(Finding(c, "error", t.toString())) }
                out[c] = fs.filter { r.bool("warnOnly") != true || it.sev != "info" }.map { linkedMapOf("sev" to it.sev, "msg" to it.msg, "id" to it.id) }
            }
            linkedMapOf("warnings" to out.values.sumOf { (it as List<*>).count { f -> (f as Map<*, *>)["sev"] != "info" } }, "checks" to out)
        }
        Bridge.command("audit.focus_graph", "the focus graph of the top window: for each focusable element, where each arrow goes") { _ -> Ui.main { focusGraph() } }
        Bridge.command("perf", "frames per screen (jank), memory, threads; reset=true starts counting again", arg("reset", "bool", "")) { r ->
            Perf.summary().also { if (r.bool("reset") == true) Perf.frames.clear() }
        }
        Bridge.command("device", "model, API, ABIs, display modes, HDR, network, battery; codecs=filter lists the decoders", arg("codecs", "string", "e.g. avc, hevc, ac3 ('' = all)")) { r ->
            if (r.has("codecs")) Perf.codecs(r.str("codecs")?.ifEmpty { null }) else Perf.device()
        }
    }
}
