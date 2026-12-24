package com.thoxy.teluma.ui

import android.view.KeyEvent
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.dp

/** One row of a reorder list: [key] is what the order is saved as. */
class ReorderRow(val key: String, val label: String, val icon: Int = 0, val value: String? = null)

/**
 * Reorder list in a side panel (Appearance > Player > Menu > Reorder buttons, Manage groups > Reorder groups).
 * As on the reference panel (observed): icon and label rows 48 dp high, the usual focus pill; a selected row loses its
 * pill for a 1.5 dp grey frame (#606265) and Up / Down carry it; Back first drops the selection, then closes.
 * The other keys are those of the guide's reorder mode (its hint, R.string.g_reorder_hint): OK selects or unselects,
 * Left / Right send the selected rows to the top / bottom. [done] gets the new order when the panel closes, only when
 * something moved.
 * On a touch screen a long press picks a row up and it follows the finger until it is let go.
 * Settings > Playlists > Reorder playlists differs on the reference: the first row is picked up as the list opens
 * ([pickFirst]), rows are [rowDp] high, the frame is lighter ([frame]) and each drop applies the order ([live]).
 */
fun MainActivity.reorderPanel(title: String, rows: List<ReorderRow>, pickFirst: Boolean = false, rowDp: Float = 48f,
                              frame: Int = 0xFF606265.toInt(), live: Boolean = false, done: (List<String>) -> Unit) {
    var work = ArrayList(rows)
    val sel = LinkedHashSet<String>()
    if (pickFirst) rows.firstOrNull()?.let { sel += it.key }
    var moved = false
    /** a drop applies the order at once on the live lists */
    fun dropped() { if (live && moved) { moved = false; done(work.map { it.key }) } }
    fun items() = work.map { MenuItem(it.label, it.value, icon = it.icon, keepOpen = true, oneLine = true) }
    lateinit var panel: SidePanel
    panel = SidePanel(this, title, items(), builder = { items() })
    val list = panel.pane
    list.heightOf = { com.thoxy.teluma.util.dpf(rowDp).toInt() }
    list.outlineOf = { i, _ -> if (work.getOrNull(i)?.key in sel) frame else 0 }
    fun apply(focusKey: String?) {
        moved = true
        panel.rebuild()
        list.setFocus(work.indexOfFirst { it.key == focusKey }.coerceAtLeast(0))
    }
    list.keyFilter = filter@{ e ->
        val focused = work.getOrNull(list.focus) ?: return@filter false
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) { if (!sel.remove(focused.key)) sel += focused.key else dropped(); list.invalidate() }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (sel.isEmpty()) return@filter false
                val dir = if (e.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                val idx = work.indices.filter { work[it].key in sel }
                if (dir < 0 && idx.first() > 0 || dir > 0 && idx.last() < work.size - 1) {
                    for (i in if (dir < 0) idx else idx.reversed()) { val c = work[i]; work[i] = work[i + dir]; work[i + dir] = c }
                    apply(focused.key)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (sel.isEmpty()) return@filter false
                if (e.repeatCount == 0) {
                    val picked = work.filter { it.key in sel }; val rest = work.filter { it.key !in sel }
                    work = ArrayList(if (Rtl.key(e.keyCode) == KeyEvent.KEYCODE_DPAD_LEFT) picked + rest else rest + picked)
                    apply(focused.key)
                }
                true
            }
            else -> false
        }
    }
    // touch: a long press picks a row up, it follows the finger, lifting it drops it there
    var dragging: String? = null
    if (!isTv) list.onLongClick = { i -> work.getOrNull(i)?.let { r -> dragging = r.key; sel.clear(); sel += r.key; list.parent?.requestDisallowInterceptTouchEvent(true); list.invalidate() } }
    list.touchFilter = touch@{ e ->
        val key = dragging ?: return@touch false
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_MOVE -> {
                val to = list.rowAt(e.y); val from = work.indexOfFirst { it.key == key }
                if (to >= 0 && from >= 0 && to != from) { val r = work.removeAt(from); work.add(to, r); apply(key) }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { dragging = null; sel.clear(); dropped(); list.invalidate() }
        }
        true
    }
    panel.onBack = { if (sel.isEmpty()) false else { sel.clear(); dropped(); list.invalidate(); true } }
    panel.onClose = { if (moved) done(work.map { it.key }) }
    panel.show()
}
