package com.thoxy.teluma.bridge

import android.os.SystemClock
import com.thoxy.teluma.App
import android.view.MotionEvent
import android.view.View

/**
 * Touch gestures for the phone and tablet layouts (act: tap, swipe, fling, drag, press): the motion events go into
 * the input queue of the window under the finger (Window.injectInputEvent, as keys do in [Ui.press]), timed like a
 * finger's, so scrolling, flings with their speed, long presses and drags behave as on the glass.
 *
 * A point is a selector (an element's centre), "x,y" in screen pixels, or "0.5,0.8" (both ≤ 1: a fraction of the
 * screen).
 */
object Gestures {
    private fun screen(): Pair<Int, Int> = Ui.main {
        val d = App.app.resources.displayMetrics
        val root = Ui.roots().firstOrNull()
        (root?.width?.takeIf { it > 0 } ?: d.widthPixels) to (root?.height?.takeIf { it > 0 } ?: d.heightPixels)
    }

    fun point(sel: String): Pair<Float, Float> {
        val m = Regex("^\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*$").find(sel)
        if (m != null) {
            val x = m.groupValues[1].toFloat(); val y = m.groupValues[2].toFloat()
            if (x <= 1f && y <= 1f) { val (w, h) = screen(); return x * w to y * h }
            return x to y
        }
        return Ui.main { val n = Ui.find(sel); val b = Ui.bounds(n.view); (b[0] + b[2] / 2f) to (b[1] + b[3] / 2f) }
    }

    /** where a gesture from [from] goes: [to], or [dir] (up/down/left/right) by [dist] (px, or a fraction of the screen; default 0.4) */
    fun target(from: Pair<Float, Float>, to: String?, dir: String?, dist: Double?): Pair<Float, Float> {
        if (to != null) return point(to)
        val (w, h) = screen()
        val d = dist ?: 0.4
        val dx = if (d <= 1.0) d * w else d; val dy = if (d <= 1.0) d * h else d
        return when (dir?.lowercase()) {
            "up" -> from.first to (from.second - dy).toFloat()
            "down" -> from.first to (from.second + dy).toFloat()
            "left" -> (from.first - dx).toFloat() to from.second
            "right" -> (from.first + dx).toFloat() to from.second
            else -> throw Bridge.Fail("bad_args", "a swipe needs 'to' or 'dir' (up down left right)")
        }
    }

    /** the window under the point: the top one whose root covers it */
    private fun windowAt(x: Float, y: Float): View = Ui.main {
        val loc = IntArray(2)
        Ui.roots().lastOrNull { r -> r.getLocationOnScreen(loc); x >= loc[0] && y >= loc[1] && x < loc[0] + r.width && y < loc[1] + r.height }
            ?: Ui.act?.window?.decorView ?: throw Bridge.Fail("no_activity", "the app has no window", "teluma launch")
    }

    private fun send(root: View, down: Long, action: Int, x: Float, y: Float) {
        Ui.main {
            val loc = IntArray(2); root.getLocationOnScreen(loc)
            val ev = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - loc[0], y - loc[1], 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
            val a = Ui.act
            val w = if (a != null && root === a.window.decorView) a.window else Ui.fieldOf(root, "mWindow") as? android.view.Window
            if (w != null) w.injectInputEvent(ev) else root.dispatchTouchEvent(ev)
            // not recycled: the system of some devices (Xiaomi) keeps the last event of a window and recycles it itself
        }
    }

    /**
     * A finger down at [from], held [holdMs], moved to [to] over [moveMs] (steps of a frame), held [endHoldMs], lifted.
     * [from] == [to] with no move: a tap or a long press.
     */
    fun stroke(from: Pair<Float, Float>, to: Pair<Float, Float>, holdMs: Long, moveMs: Long, endHoldMs: Long = 0): Map<String, Any?> {
        val root = windowAt(from.first, from.second)
        val down = SystemClock.uptimeMillis()
        send(root, down, MotionEvent.ACTION_DOWN, from.first, from.second)
        if (holdMs > 0) Thread.sleep(holdMs)
        if (moveMs > 0 || from != to) {
            val steps = (moveMs / 16).coerceAtLeast(2)
            for (i in 1..steps) {
                val f = i.toFloat() / steps
                send(root, down, MotionEvent.ACTION_MOVE, from.first + (to.first - from.first) * f, from.second + (to.second - from.second) * f)
                Thread.sleep((moveMs / steps).coerceAtLeast(1))
            }
        }
        if (endHoldMs > 0) Thread.sleep(endHoldMs)
        send(root, down, MotionEvent.ACTION_UP, to.first, to.second)
        return linkedMapOf("from" to listOf(from.first.toInt(), from.second.toInt()), "to" to listOf(to.first.toInt(), to.second.toInt()), "ms" to SystemClock.uptimeMillis() - down)
    }

    /** the gesture steps of an `act` (see its help) */
    fun run(r: Bridge.Req): Map<String, Any?>? {
        val dist = r.args["dist"]?.toString()?.toDoubleOrNull()
        r.str("tap")?.let { val p = point(it); return stroke(p, p, 40, 0) }
        r.str("press")?.let { val p = point(it); return stroke(p, p, r.long("ms") ?: 800, 0) }
        r.str("swipe")?.let { val p = point(it); return stroke(p, target(p, r.str("to"), r.str("dir"), dist), 0, r.long("ms") ?: 300, 60) }
        r.str("fling")?.let { val p = point(it); return stroke(p, target(p, r.str("to"), r.str("dir"), dist), 0, r.long("ms") ?: 80) }
        r.str("drag")?.let { val p = point(it); return stroke(p, target(p, r.str("to"), r.str("dir"), dist), r.long("hold") ?: 600, r.long("ms") ?: 700, 200) }
        return null
    }

    fun register() {}
}
