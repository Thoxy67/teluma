package com.thoxy.teluma.bridge

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.ui.ListPane
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.MenuItem
import com.thoxy.teluma.ui.SidePanel

/**
 * The interface as an agent needs it: the windows' views as a semantic tree (ids, roles, texts, focus), the rows of the
 * lists drawn in one view (ListPane: their text is caught from their drawing), actions on them (click, focus, keys,
 * text) and the wait for the interface to settle. Everything that reads views runs on the main thread ([main]).
 */
object Ui {
    val act: MainActivity? get() = MainActivity.current

    fun <T> main(f: () -> T): T { @Suppress("UNCHECKED_CAST") return Bridge.onMain { f() } as T }

    // ---- the windows (the activity's, dialogs, popups): every root view of the process

    private val wmViews: java.lang.reflect.Field? by lazy {
        try { Class.forName("android.view.WindowManagerGlobal").getDeclaredField("mViews").apply { isAccessible = true } } catch (_: Throwable) { null }
    }
    private val wmInstance: Any? by lazy { try { Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null) } catch (_: Throwable) { null } }

    /** the root views on screen, the activity's first, the top window last */
    fun roots(): List<View> {
        val all = try { @Suppress("UNCHECKED_CAST") (wmViews?.get(wmInstance) as? List<View>)?.toList() } catch (_: Throwable) { null }
        val shown = all?.filter { it.isAttachedToWindow && it.visibility == View.VISIBLE && it.width > 0 }
        return shown?.ifEmpty { null } ?: listOfNotNull(act?.window?.decorView)
    }

    // ---- what the app keeps private, read in place (debug builds are not minified)

    private fun field(o: Any, name: String): Any? {
        var c: Class<*>? = o.javaClass
        while (c != null) { try { return c.getDeclaredField(name).apply { isAccessible = true }.get(o) } catch (_: NoSuchFieldException) { c = c.superclass } }
        return null
    }
    fun stack(a: MainActivity): List<Any> = (field(a, "stack") as? List<*>)?.filterNotNull() ?: emptyList()
    fun panels(a: MainActivity): List<SidePanel> = (field(a, "panels") as? List<*>)?.filterIsInstance<SidePanel>() ?: emptyList()
    fun panelList(p: SidePanel): ListPane? = field(p, "list") as? ListPane
    fun panelItems(p: SidePanel): List<MenuItem> = (field(p, "items") as? List<*>)?.filterIsInstance<MenuItem>() ?: emptyList()
    fun panelTitle(p: SidePanel): String? = firstText(p.root)
    fun fieldOf(o: Any, name: String) = field(o, name)

    private fun firstText(v: View): String? {
        if (v is TextView && v.isShown && v.text.isNotBlank()) return v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) firstText(v.getChildAt(i))?.let { return it }
        return null
    }

    // ---- the text of a view that draws it itself

    /** A canvas without pixels that keeps the texts drawn on it, with where they were drawn. */
    class TextGrab : Canvas() {
        class Piece(val x: Float, val y: Float, val s: String)
        val pieces = ArrayList<Piece>()
        private fun add(s: CharSequence, x: Float, y: Float) { val t = s.toString().replace("\u200F", "").trim(); if (t.isNotEmpty()) pieces += Piece(x, y, t) }
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) = add(text, x, y)
        override fun drawText(text: String, start: Int, end: Int, x: Float, y: Float, paint: Paint) = add(text.substring(start, end), x, y)
        override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) = add(String(text, index, count), x, y)
        override fun drawText(text: CharSequence, start: Int, end: Int, x: Float, y: Float, paint: Paint) = add(text.subSequence(start, end), x, y)
        override fun drawTextRun(text: CharArray, index: Int, count: Int, contextIndex: Int, contextCount: Int, x: Float, y: Float, isRtl: Boolean, paint: Paint) = add(String(text, index, count), x, y)
        override fun drawTextRun(text: CharSequence, start: Int, end: Int, contextStart: Int, contextEnd: Int, x: Float, y: Float, isRtl: Boolean, paint: Paint) = add(text.subSequence(start, end), x, y)
        override fun drawTextOnPath(text: String, path: android.graphics.Path, hOffset: Float, vOffset: Float, paint: Paint) = add(text, hOffset, vOffset)
        /** the texts in reading order, joined */
        fun text(): String = pieces.sortedWith(compareBy({ Math.round(it.y / 8f) }, { it.x })).joinToString(" | ") { it.s }.let { it.take(160) }
    }

    /** the texts a custom view draws (the EPG grid, a clock...) */
    fun drawnText(v: View): String? = try { TextGrab().also { v.draw(it) }.text().ifEmpty { null } } catch (_: Throwable) { null }

    /** the text of row [i] of a list drawn in one view */
    fun rowText(p: ListPane, i: Int): String = try {
        val g = TextGrab()
        val h = (p.heightOf?.invoke(i) ?: p.rowH).toFloat()
        p.binder(g, i, RectF(0f, 0f, p.width.toFloat().coerceAtLeast(1f), h), i == p.focus && p.hasFocus())
        g.text()
    } catch (_: Throwable) { "" }

    // ---- the semantic tree

    class Node(val id: String, val view: View, val row: Int = -1)

    /** the views of every window, with their ids ("w<window>.<child>.<child>..."; a list row adds "#<row>") */
    fun walk(visit: (id: String, v: View, depth: Int) -> Boolean) {
        roots().forEachIndexed { w, r -> walkOne(r, "w$w", 0, visit) }
    }

    private fun walkOne(v: View, id: String, d: Int, visit: (String, View, Int) -> Boolean) {
        if (v.visibility != View.VISIBLE) return
        if (!visit(id, v, d)) return
        if (v is ViewGroup) for (i in 0 until v.childCount) walkOne(v.getChildAt(i), "$id.$i", d + 1, visit)
    }

    fun role(v: View): String = when {
        v is EditText -> "input"
        v is CompoundButton -> "switch"
        v is ListPane -> "list"
        v is android.view.SurfaceView || v is android.view.TextureView -> "video"
        v is android.widget.ScrollView || v is android.widget.HorizontalScrollView -> "scroll"
        v is TextView -> if (v.isClickable) "button" else "text"
        v is ImageView -> if (v.isClickable || v.isFocusable) "button" else "image"
        v is ViewGroup -> if (v.isClickable || v.isFocusable) "item" else "group"
        else -> if (v.isClickable || v.isFocusable) "button" else "canvas"
    }

    /** the label of a view: its text, its description, else the texts inside it (a row of a list, a card) */
    fun label(v: View): String? {
        (v as? EditText)?.let { e -> return (e.text?.toString()?.takeIf { it.isNotEmpty() } ?: e.hint?.toString())?.take(120) }
        (v as? TextView)?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(120) }
        v.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { return it.take(120) }
        if (v is ViewGroup) {
            val parts = ArrayList<String>()
            fun inner(x: View) {
                if (parts.size >= 4 || x.visibility != View.VISIBLE) return
                when {
                    x is TextView -> x.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
                    x.contentDescription != null -> parts += x.contentDescription.toString()
                    x is ViewGroup -> for (i in 0 until x.childCount) inner(x.getChildAt(i))
                }
            }
            for (i in 0 until v.childCount) inner(v.getChildAt(i))
            return parts.joinToString(" | ").take(120).ifEmpty { null }
        }
        if (v !is ImageView && v.javaClass != View::class.java && v !is android.view.SurfaceView) return drawnText(v)
        return null
    }

    private val loc = IntArray(2)
    fun bounds(v: View): List<Int> { com.thoxy.teluma.util.Rtl.onScreen(v, loc); return listOf(loc[0], loc[1], v.width, v.height) }

    fun actionable(v: View) = v.isClickable || v.isFocusable || v.isLongClickable || v is ListPane

    /** SidePanel rows: what the menu item says beyond its text (switch, checked choice, disabled, header) */
    private fun menuOf(): Map<ListPane, List<MenuItem>> {
        val a = act ?: return emptyMap()
        return panels(a).mapNotNull { p -> panelList(p)?.let { it to panelItems(p) } }.toMap()
    }

    /**
     * The tree. [full]: every visible view that says something, nested; else the flat list of what can be acted on
     * plus the focused view (the short mode). List rows: [rows] around the focused one.
     */
    fun tree(full: Boolean, rows: Int, window: Int?, grep: String?): Map<String, Any?> {
        val menus = menuOf()
        val focused = roots().lastOrNull { it.hasWindowFocus() }?.findFocus() ?: act?.currentFocus
        val out = ArrayList<Any?>()
        val stackOf = ArrayList<MutableList<Any?>>()
        val re = grep?.let { Regex(it, RegexOption.IGNORE_CASE) }
        roots().forEachIndexed { w, r ->
            if (window != null && w != window) return@forEachIndexed
            if (full) {
                out += nodeFull(r, "w$w", menus, focused, rows, re)
            } else walkOne(r, "w$w", 0) { id, v, _ ->
                if (v.width == 0 || v.height == 0) return@walkOne false
                val f = v === focused
                if (actionable(v) || f) {
                    val n = node(id, v, f, menus, rows, re)
                    if (n != null) out += n
                }
                v !is ListPane
            }
        }
        stackOf.clear()
        return linkedMapOf("windows" to roots().size, "focus" to focused?.let { idOf(it) }, "n" to out.size, "nodes" to out)
    }

    fun idOf(target: View): String? {
        var found: String? = null
        walk { id, v, _ -> if (v === target) found = id; found == null }
        return found
    }

    private fun node(id: String, v: View, focused: Boolean, menus: Map<ListPane, List<MenuItem>>, rows: Int, re: Regex?): Map<String, Any?>? {
        val t = label(v)
        val m = linkedMapOf<String, Any?>("id" to id, "r" to role(v), "t" to t)
        if (focused) m["f"] = 1
        if (v.isSelected) m["sel"] = 1
        if (!v.isEnabled) m["off"] = 1
        if (v is CompoundButton) m["on"] = v.isChecked
        if (v is EditText) { m["v"] = v.text?.toString(); v.hint?.let { m["hint"] = it.toString() }; v.error?.let { m["err"] = it.toString() } }
        if (v is TextView && ellipsized(v)) m["cut"] = 1
        m["b"] = bounds(v)
        if (v is ListPane) {
            m["n"] = v.count; m["at"] = v.focus
            val items = menus[v]
            val from = (v.focus - rows).coerceAtLeast(0); val to = (v.focus + rows + 1).coerceAtMost(v.count)
            m["rows"] = (from until to).map { i -> row(v, i, items?.getOrNull(i)) }
        }
        if (re != null && !re.containsMatchIn(Json.write(m))) return null
        return m
    }

    fun row(p: ListPane, i: Int, mi: MenuItem?): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>("i" to i)
        if (mi != null) {
            m["t"] = mi.label; m["v"] = mi.value
            mi.switch?.let { m["on"] = it }
            mi.checked?.let { m["chk"] = it }
            if (!mi.enabled) m["off"] = 1
            if (mi.header) m["hdr"] = 1
            if (mi.info) m["info"] = 1
        } else m["t"] = rowText(p, i)
        if (i == p.focus) m["f"] = 1
        if (i == p.checked) m["cur"] = 1
        return m
    }

    private fun nodeFull(v: View, id: String, menus: Map<ListPane, List<MenuItem>>, focused: View?, rows: Int, re: Regex?): Map<String, Any?>? {
        if (v.visibility != View.VISIBLE || v.width == 0 || v.height == 0) return null
        val kids = if (v is ViewGroup && v !is ListPane) (0 until v.childCount).mapNotNull { nodeFull(v.getChildAt(it), "$id.$it", menus, focused, rows, re) } else emptyList()
        val own = if (v !is ViewGroup || actionable(v) || v === focused) node(id, v, v === focused, menus, rows, null) else null
        if (own == null && kids.isEmpty()) return null
        if (own == null && kids.size == 1) return kids[0]
        val m = own?.toMutableMap() ?: linkedMapOf<String, Any?>("id" to id, "r" to role(v))
        if (own == null) m["cls"] = v.javaClass.simpleName.ifEmpty { v.javaClass.name.substringAfterLast('.') }
        if (kids.isNotEmpty()) m["c"] = kids
        if (re != null && own != null && kids.isEmpty() && !re.containsMatchIn(Json.write(m))) return null
        return m
    }

    fun ellipsized(v: TextView): Boolean {
        val l = v.layout ?: return false
        for (i in 0 until l.lineCount) if (l.getEllipsisCount(i) > 0) return true
        return false
    }

    // ---- finding what to act on

    /**
     * A view, or a row of a list, by its id ("w0.1.2", "w0.1.2#5"), or by its text: "text" (contains,
     * case-insensitive; an exact match wins), the focused one with "@focus". Throws a structured failure otherwise.
     */
    fun find(sel: String): Node {
        if (sel == "@focus") {
            val f = roots().lastOrNull { it.hasWindowFocus() }?.findFocus() ?: throw Bridge.Fail("not_found", "nothing has the focus")
            return Node(idOf(f) ?: "?", f, (f as? ListPane)?.focus ?: -1)
        }
        if (Regex("^w\\d+(\\.\\d+)*(#\\d+)?$").matches(sel)) {
            val path = sel.substringBefore('#'); val row = sel.substringAfter('#', "").toIntOrNull() ?: -1
            var hit: View? = null
            walk { id, v, _ -> if (id == path) hit = v; hit == null && path.startsWith(id) }
            val v = hit ?: throw Bridge.Fail("not_found", "no view $path", "ids change when the screen changes: tree again")
            return Node(path, v, row)
        }
        val want = sel.removePrefix("text:")
        val menus = menuOf()
        val cands = ArrayList<Triple<Node, String, Int>>() // node, text, score (0 exact, 1 contains)
        walk { id, v, _ ->
            if (v.width == 0 || v.height == 0) return@walk false
            if (v is ListPane) {
                val items = menus[v]
                for (i in 0 until v.count.coerceAtMost(2000)) {
                    val t = items?.getOrNull(i)?.label ?: rowText(v, i)
                    score(t, want)?.let { cands += Triple(Node("$id#$i", v, i), t, it) }
                }
                return@walk false
            }
            if (actionable(v) || v is TextView) label(v)?.let { t -> score(t, want)?.let { cands += Triple(Node(id, v), t, it) } }
            true
        }
        if (cands.isEmpty()) throw Bridge.Fail("not_found", "nothing reads '$want'", "tree lists what is on screen")
        val best = cands.minOf { it.third }
        val top = cands.filter { it.third == best }
        // the last window (a dialog over the activity), the actionable one before a plain text
        return top.sortedWith(compareBy({ -(it.first.id.substring(1).substringBefore('.').toIntOrNull() ?: 0) }, { if (actionable(it.first.view)) 0 else 1 })).first().first
    }

    private fun score(t: String, want: String): Int? = when {
        t.equals(want, true) -> 0
        t.split(" | ").any { it.equals(want, true) } -> 1
        t.contains(want, true) -> 2
        else -> null
    }

    /** the view that takes a click for [v]: itself or its nearest clickable parent */
    private fun clickable(v: View): View? {
        var x: View? = v
        while (x != null) { if (x.isClickable && x.isEnabled) return x; x = x.parent as? View }
        return null
    }

    fun click(n: Node, long: Boolean = false) {
        val v = n.view
        if (v is ListPane && n.row >= 0) {
            v.requestFocus(); v.setFocus(n.row)
            val cb = if (long) v.onLongClick else v.onClick
            (cb ?: throw Bridge.Fail("not_clickable", "this list does nothing on ${if (long) "long " else ""}click")).invoke(n.row)
            return
        }
        val c = clickable(v) ?: run {
            if (v.isFocusable) { v.requestFocus(); return injectLater(KeyEvent.KEYCODE_DPAD_CENTER) }
            throw Bridge.Fail("not_clickable", "${n.id} takes no click", "focus it and send key ok")
        }
        if (long) c.performLongClick() else c.performClick()
    }

    /** a focusable view without a click listener: the key goes in after the focus moved (off the main thread) */
    @Volatile var pendingKey: Int? = null
    private fun injectLater(code: Int) { pendingKey = code }

    fun focus(n: Node) {
        val v = n.view
        if (!v.isFocusable && v !is ListPane) throw Bridge.Fail("not_focusable", "${n.id} cannot take the focus")
        if (v.isInTouchMode) v.requestFocusFromTouch() else v.requestFocus()
        if (v is ListPane && n.row >= 0) v.setFocus(n.row)
    }

    // ---- keys, through the system's input path (focus moves, long presses, the panels' handling: all as a remote)

    val KEYS = mapOf(
        "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "ok" to KeyEvent.KEYCODE_DPAD_CENTER, "center" to KeyEvent.KEYCODE_DPAD_CENTER, "enter" to KeyEvent.KEYCODE_ENTER, "back" to KeyEvent.KEYCODE_BACK,
        "menu" to KeyEvent.KEYCODE_MENU, "info" to KeyEvent.KEYCODE_INFO, "guide" to KeyEvent.KEYCODE_GUIDE, "search" to KeyEvent.KEYCODE_SEARCH,
        "play_pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "play" to KeyEvent.KEYCODE_MEDIA_PLAY, "pause" to KeyEvent.KEYCODE_MEDIA_PAUSE,
        "stop" to KeyEvent.KEYCODE_MEDIA_STOP, "ff" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "rew" to KeyEvent.KEYCODE_MEDIA_REWIND,
        "next" to KeyEvent.KEYCODE_MEDIA_NEXT, "prev" to KeyEvent.KEYCODE_MEDIA_PREVIOUS, "ch_up" to KeyEvent.KEYCODE_CHANNEL_UP,
        "ch_down" to KeyEvent.KEYCODE_CHANNEL_DOWN, "page_up" to KeyEvent.KEYCODE_PAGE_UP, "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
        "del" to KeyEvent.KEYCODE_DEL, "tab" to KeyEvent.KEYCODE_TAB, "escape" to KeyEvent.KEYCODE_ESCAPE, "settings" to KeyEvent.KEYCODE_SETTINGS,
        "red" to KeyEvent.KEYCODE_PROG_RED, "green" to KeyEvent.KEYCODE_PROG_GREEN, "yellow" to KeyEvent.KEYCODE_PROG_YELLOW, "blue" to KeyEvent.KEYCODE_PROG_BLUE,
        "captions" to KeyEvent.KEYCODE_CAPTIONS, "audio" to KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK, "home" to KeyEvent.KEYCODE_MOVE_HOME, "end" to KeyEvent.KEYCODE_MOVE_END,
    ) + (0..9).associate { "$it" to KeyEvent.KEYCODE_0 + it }

    fun keyCode(k: String): Int = KEYS[k.lowercase()] ?: k.removePrefix("KEYCODE_").let { KeyEvent.keyCodeFromString("KEYCODE_" + it.uppercase()) }
        .takeIf { it != KeyEvent.KEYCODE_UNKNOWN } ?: k.toIntOrNull() ?: throw Bridge.Fail("bad_key", "unknown key '$k'", "keys: " + KEYS.keys.joinToString(","))

    val inst by lazy { android.app.Instrumentation() }

    /**
     * Hands a key to the window that has the input focus, into its own input queue (Window.injectInputEvent): the
     * same stages as a remote's key (focus moves, the screen's and panels' handling, long presses) without the system's
     * injection, which an app may not do on recent Android even into its own window.
     */
    private fun deliver(ev: KeyEvent) = main {
        val a = act ?: throw Bridge.Fail("no_activity", "the app has no window", "teluma launch")
        val root = roots().lastOrNull { it.hasWindowFocus() }
            ?: if (a.hasWindowFocus()) a.window.decorView else throw Bridge.Fail("not_front", "no window of the app has the input focus", "teluma launch (or a system dialog is in front)")
        val w = if (root === a.window.decorView) a.window else fieldOf(root, "mWindow") as? android.view.Window
        if (w != null) w.injectInputEvent(ev)
        else try { inst.sendKeySync(ev) } catch (_: SecurityException) { throw Bridge.Fail("not_front", "cannot reach that window") }
    }

    /** One press, down and up (and the repeats of a held key, [long], for [ms] or just over a long press); the caller waits for the interface to settle. */
    fun press(code: Int, long: Boolean = false, ms: Long = 0) {
        val down = SystemClock.uptimeMillis()
        deliver(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0))
        if (long) {
            val timeout = android.view.ViewConfiguration.getLongPressTimeout().toLong()
            var n = 1
            while (SystemClock.uptimeMillis() - down < maxOf(ms, timeout + 100)) {
                Thread.sleep(50)
                val now = SystemClock.uptimeMillis()
                deliver(KeyEvent(down, now, KeyEvent.ACTION_DOWN, code, n++, 0, -1, 0, if (now - down >= timeout) KeyEvent.FLAG_LONG_PRESS else 0))
            }
        }
        deliver(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
        idle(1000)
    }

    fun typeText(s: String) {
        val e = main { roots().lastOrNull { it.hasWindowFocus() }?.findFocus() as? EditText }
        if (e != null) main { e.setText(s); e.setSelection(s.length) }
        else android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(s.toCharArray())?.forEach { deliver(it) }
            ?: throw Bridge.Fail("bad_args", "these characters cannot be typed as keys")
    }

    // ---- waiting for the interface to settle

    /**
     * What was queued on the main thread before has run, and a frame was drawn after it. (Not the queue's idle
     * handlers: while anything animates, a pending traversal keeps them from ever running.)
     */
    fun idle(timeoutMs: Long = 2000): Boolean {
        val l = java.util.concurrent.CountDownLatch(1)
        App.main.post {
            android.view.Choreographer.getInstance().postFrameCallback { App.main.post { l.countDown() } }
        }
        return l.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** what moves while the interface is still changing: screens, panels, windows, the focus and where it is */
    fun signature(): String = main {
        val a = act
        val f = roots().lastOrNull { it.hasWindowFocus() }?.findFocus()
        val b = f?.let { bounds(it) }
        "${a?.top?.javaClass?.name}|${a?.let { panels(it).size }}|${roots().size}|${f?.javaClass?.name}@${System.identityHashCode(f)}|$b|${(f as? ListPane)?.focus}|${(f as? ListPane)?.scrolled}"
    }

    /** Waits until nothing moved for [quietMs] (animations of panels, focus moves); gives the time it took. */
    fun settle(maxMs: Long = 2000, quietMs: Long = 120): Long {
        val t0 = SystemClock.uptimeMillis()
        var last = signature(); var since = t0
        while (true) {
            idle(maxMs)
            val now = SystemClock.uptimeMillis()
            val s = signature()
            if (s != last) { last = s; since = now }
            if (now - since >= quietMs || now - t0 >= maxMs) return now - t0
            Thread.sleep(16)
        }
    }

    // ---- screenshot

    /** The window on top, with the dialogs over the activity, scaled to [width] px wide. */
    fun shot(width: Int, video: Boolean): Bitmap {
        val a = act ?: throw Bridge.Fail("no_activity", "the app has no window", "teluma launch")
        val dm = a.resources.displayMetrics
        val full = main { a.window.decorView.let { Bitmap.createBitmap(it.width.coerceAtLeast(1), it.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888) } }
        val l = java.util.concurrent.CountDownLatch(1)
        var ok = false
        main {
            try {
                android.view.PixelCopy.request(a.window, full, { r -> ok = r == android.view.PixelCopy.SUCCESS; l.countDown() }, App.main)
            } catch (_: Throwable) { l.countDown() }
        }
        l.await(3, java.util.concurrent.TimeUnit.SECONDS)
        val c = Canvas(full)
        if (!ok) main { a.window.decorView.draw(c) }
        if (video) main { findSurface(a.window.decorView) }?.let { sv ->
            val vb = Bitmap.createBitmap(sv.width.coerceAtLeast(1), sv.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val l2 = java.util.concurrent.CountDownLatch(1)
            var ok2 = false
            main { try { android.view.PixelCopy.request(sv, vb, { r -> ok2 = r == android.view.PixelCopy.SUCCESS; l2.countDown() }, App.main) } catch (_: Throwable) { l2.countDown() } }
            l2.await(3, java.util.concurrent.TimeUnit.SECONDS)
            if (ok2) { val b = main { bounds(sv) }; c.drawBitmap(vb, b[0].toFloat(), b[1].toFloat(), null) }
        }
        // dialogs and popups: drawn over it where they are
        main {
            for (r in roots()) if (r !== a.window.decorView) {
                val b = bounds(r)
                c.save(); c.translate(b[0].toFloat(), b[1].toFloat())
                c.drawColor(0x66000000)
                r.draw(c); c.restore()
            }
        }
        val w = width.coerceIn(64, maxOf(64, dm.widthPixels))
        return if (w >= full.width) full else Bitmap.createScaledBitmap(full, w, (full.height.toLong() * w / full.width).toInt(), true)
    }

    private fun findSurface(v: View): android.view.SurfaceView? {
        if (v is android.view.SurfaceView && v.isShown && v.width > 0) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findSurface(v.getChildAt(i))?.let { return it }
        return null
    }
}
