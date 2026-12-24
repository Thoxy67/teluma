package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.R
import java.lang.ref.WeakReference

/** What a view that draws its own rows, cells or cards tells [DrawnNodes] about them. */
interface DrawnItems {
    /** the items on screen, in the order they are read; an id is 0 or more and stays the item's while it shows */
    fun ids(): List<Int>
    /** the box of [id] in the view's pixels; false when it does not show */
    fun box(id: Int, out: RectF): Boolean
    fun label(id: Int): String
    /** the item the D-pad is on, -1 for none */
    val current: Int
    /** false: a heading or a note, read only */
    fun canClick(id: Int) = true
    fun canLongClick(id: Int) = false
    /** OK or a tap on [id], a long one with [long] */
    fun click(id: Int, long: Boolean)
    /** an on/off state (switch, choice in use), null for none */
    fun checked(id: Int): Boolean? = null
    /** about a screen of items on (1) or back (-1); false when there is no more */
    fun scroll(dir: Int): Boolean = false
    /** what holds of [id] besides its words (on now, favourite, recorded): told again if it changes while it is read */
    fun state(id: Int): String? = null
    /** the one in use among its neighbours (the group shown, the channel playing) */
    fun selected(id: Int) = false
    /** false: greyed, it does nothing for now */
    fun enabled(id: Int) = true
    /** the title of the items after it: a screen reader can go from one to the next */
    fun heading(id: Int) = false
    /** a seek bar or a wheel: where it is, 0 to 1, NaN when it has no ends ([state] says it in words); null for the others */
    fun range(id: Int): Float? = null
    /** one step further (1) or back (-1) on a [range]; false when it cannot */
    fun adjust(id: Int, dir: Int): Boolean = false
    /** what else can be done with [id], with its words: what the D-pad finds on a long OK or beside the item */
    fun actions(id: Int): List<Pair<String, () -> Unit>> = emptyList()
    /** what a long press does, a string */
    val longLabel: Int get() = R.string.ctl_more
    /** the D-pad moves in these items; null: when the view has the focus */
    val hasKeys: Boolean? get() = null
}

/**
 * The items of a view that draws them all itself, as the separate elements a screen reader (TalkBack) needs: each has its
 * words, its place and its actions, read under the finger or as the D-pad moves. One line in the view creates it, one at
 * the end of its onDraw ([drawn]) says that something may have changed. Costs nothing while no such service runs.
 */
@Suppress("DEPRECATION") // the constructors that replace obtain() need Android 11
class DrawnNodes(private val host: View, private val items: DrawnItems) : View.AccessibilityDelegate() {
    private val am = host.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    /** the item the screen reader is on, the one under the finger, the one of the D-pad last told */
    private var read = NONE
    private var hovered = NONE
    private var told = NONE
    private var state = 0
    private val box = RectF()
    private val rect = Rect()
    private val loc = IntArray(2)

    init {
        host.setAccessibilityDelegate(this)
        host.setOnHoverListener { _, e -> hover(e) }
    }

    // ---- what is on screen

    private val provider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? =
            if (virtualViewId == HOST_VIEW_ID) hostNode() else node(virtualViewId)

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean = when {
            virtualViewId != HOST_VIEW_ID -> try { act(virtualViewId, action) } finally { drawn() }
            action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> items.scroll(1)
            action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> items.scroll(-1)
            else -> host.performAccessibilityAction(action, arguments)
        }
    }

    override fun getAccessibilityNodeProvider(host: View): AccessibilityNodeProvider = provider

    private fun hostNode(): AccessibilityNodeInfo {
        val n = AccessibilityNodeInfo.obtain(host)
        host.onInitializeAccessibilityNodeInfo(n)
        // the view is only the frame of its items: nothing to stop on or to press itself
        n.isClickable = false; n.isLongClickable = false; n.isFocusable = false
        n.isScrollable = true
        n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        for (id in items.ids()) n.addChild(host, id)
        return n
    }

    private fun node(id: Int): AccessibilityNodeInfo? {
        if (!items.box(id, box)) return null
        val n = AccessibilityNodeInfo.obtain(host, id)
        n.packageName = host.context.packageName
        n.setParent(host)
        box.roundOut(rect)
        // what sticks out of the view does not show
        val shows = rect.intersect(0, 0, host.width, host.height)
        // the boxes are counted from the start of the view, which a right-to-left interface mirrors (util/Rtl.kt)
        if ((host as? DrawnView)?.mirrored == true) Rtl.rect(rect, host.width)
        n.setBoundsInParent(rect)
        Rtl.onScreen(host, loc)
        rect.offset(loc[0], loc[1])
        n.setBoundsInScreen(rect)
        n.isVisibleToUser = shows && host.isShown
        val on = items.enabled(id)
        n.isEnabled = on
        val state = items.state(id)
        if (Build.VERSION.SDK_INT >= 30) { n.text = items.label(id); n.stateDescription = state } else n.text = spoken(items.label(id), state)
        n.isSelected = items.selected(id)
        if (Build.VERSION.SDK_INT >= 28) n.isHeading = items.heading(id)
        val click = items.canClick(id)
        n.className = if (click) "android.widget.Button" else "android.widget.TextView"
        items.checked(id)?.let { n.isCheckable = true; n.isChecked = it; n.className = "android.widget.CompoundButton" }
        items.range(id)?.let {
            n.className = "android.widget.SeekBar"
            if (!it.isNaN()) n.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, it * 100)
            if (on) {
                n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
        }
        if (click) {
            n.isFocusable = true; n.isFocused = keys() && id == items.current
            if (on) { n.isClickable = true; n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) }
        }
        if (click && on && items.canLongClick(id)) {
            n.isLongClickable = true
            n.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, host.context.getString(items.longLabel)))
        }
        if (on) items.actions(id).forEachIndexed { i, a -> n.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_MORE + i, a.first)) }
        n.isAccessibilityFocused = id == read
        n.addAction(if (id == read) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        return n
    }

    private fun act(id: Int, action: Int): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (read == id || !items.box(id, box)) return false
                val before = read
                read = id
                last = WeakReference(this)
                if (before != NONE) send(before, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                host.invalidate()
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (read != id) return false
                read = NONE
                host.invalidate()
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
            }
            AccessibilityNodeInfo.ACTION_CLICK, AccessibilityNodeInfo.ACTION_LONG_CLICK -> {
                val long = action == AccessibilityNodeInfo.ACTION_LONG_CLICK
                if (!items.box(id, box) || !items.canClick(id) || !items.enabled(id) || long && !items.canLongClick(id)) return false
                if (!long) send(id, AccessibilityEvent.TYPE_VIEW_CLICKED)
                items.click(id, long)
            }
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                if (items.range(id) == null || !items.enabled(id)) return false
                if (!items.adjust(id, if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) 1 else -1)) return false
                changed(id)
            }
            else -> {
                if (action < ACTION_MORE || !items.enabled(id)) return false
                (items.actions(id).getOrNull(action - ACTION_MORE) ?: return false).second()
            }
        }
        return true
    }

    // ---- told aloud, once it stays the same for a moment

    private var toTell = NONE
    private val tell = Runnable {
        val id = toTell
        toTell = NONE
        if (id != NONE && host.isShown && items.box(id, box)) sayState(id)
    }

    /** [id] has another state, by a key or an action: its new one is said (once for a key held down). */
    fun changed(id: Int) {
        if (!am.isEnabled) return
        toTell = id
        host.removeCallbacks(tell); host.postDelayed(tell, 400)
    }

    private fun sayState(id: Int) {
        val words = items.state(id)
        val e = AccessibilityEvent.obtain(if (words != null && Build.VERSION.SDK_INT < 30) AccessibilityEvent.TYPE_ANNOUNCEMENT else AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        if (Build.VERSION.SDK_INT >= 30) e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION
        e.packageName = host.context.packageName
        words?.let { e.text.add(it) }
        e.setSource(host, id)
        host.parent?.requestSendAccessibilityEvent(host, e)
    }

    // ---- where the reading is, to come back to it

    /** The way back to the item being read, null when it is none of these. */
    internal fun place(): (() -> Unit)? {
        val id = read
        if (id == NONE || !host.isShown) return null
        return {
            if (host.isShown && items.box(id, box)) { read = NONE; act(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) }
        }
    }

    internal fun within(root: View) = generateSequence(host as View?) { it.parent as? View }.any { it === root }

    private fun keys() = items.hasKeys ?: host.isFocused

    // ---- the finger, while touch exploration is on

    private fun hover(e: MotionEvent): Boolean {
        if (!am.isEnabled || !am.isTouchExplorationEnabled) return false
        val id = when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> items.ids().firstOrNull { items.box(it, box) && box.contains(e.x, e.y) } ?: NONE
            MotionEvent.ACTION_HOVER_EXIT -> NONE
            else -> return false
        }
        val before = hovered
        if (id != before) {
            hovered = id
            if (id != NONE) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (before != NONE) send(before, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        }
        return id != NONE || before != NONE
    }

    // ---- what changed

    private var waiting = false
    private val look = Runnable { waiting = false; compare() }

    /** From the view's onDraw: what it shows, or its focus, may have changed. Told a moment later, once for many frames. */
    fun drawn() {
        if (waiting || !am.isEnabled) return
        waiting = true
        host.postDelayed(look, 120)
    }

    private fun compare() {
        if (!am.isEnabled || !host.isAttachedToWindow) return
        val ids = items.ids()
        var s = 1
        for (id in ids) {
            items.box(id, box)
            s = ((s * 31 + id) * 31 + items.label(id).hashCode()) * 31 + box.hashCode()
            // where a seek bar is moves all the time: read when it is asked for
            if (items.range(id) == null) s = s * 31 + stateOf(id)
        }
        if (s != state) {
            state = s
            // the item being read went off the screen: the reading goes on from the one of the D-pad, told again below
            if (read != NONE && read !in ids) { val gone = read; read = NONE; told = NONE; send(gone, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) }
            val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
            e.packageName = host.context.packageName
            e.setSource(host)
            host.parent?.requestSendAccessibilityEvent(host, e)
        }
        // the D-pad moved: the screen reader follows it
        val on = if (keys()) items.current else NONE
        if (on != told) { told = on; if (on in ids) send(on, AccessibilityEvent.TYPE_VIEW_FOCUSED) }
        // the item being read is paused, recorded, a favourite... since: said, as for a switch of Android's own
        val at = if (read != NONE) read else on
        val st = if (at in ids && items.range(at) == null) stateOf(at) else 0
        if (at == stateAt && st != stateWas) changed(at)
        stateAt = at; stateWas = st
    }

    /** the state last seen of the item being read, and which item */
    private var stateAt = NONE
    private var stateWas = 0
    private fun stateOf(id: Int) = (items.state(id).hashCode() * 31 + items.checked(id).hashCode()) * 31 + items.enabled(id).hashCode()

    private fun send(id: Int, type: Int) {
        if (!am.isEnabled) return
        val parent = host.parent ?: return
        val e = AccessibilityEvent.obtain(type)
        e.packageName = host.context.packageName
        e.className = "android.widget.Button"
        e.isEnabled = true
        if (items.box(id, box)) e.text.add(spoken(items.label(id), items.state(id)))
        e.setSource(host, id)
        parent.requestSendAccessibilityEvent(host, e)
    }

    companion object {
        private const val NONE = -1
        /** the first of the [DrawnItems.actions]: past the numbers Android keeps for its own */
        private const val ACTION_MORE = 0x7E000000
        /** the view last read */
        private var last: WeakReference<DrawnNodes>? = null

        /**
         * Where a screen reader is in [root], before something is laid over it: called later, it goes back there. With the
         * D-pad the focus does it; under the finger the reading would start again at the top of the screen. Null without
         * a screen reader, or when it is elsewhere.
         */
        @android.annotation.SuppressLint("AccessibilityFocus") // given back where the reader itself was, never taken
        fun place(root: View): (() -> Unit)? {
            val am = root.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            if (!am.isEnabled || !am.isTouchExplorationEnabled) return null
            val back = last?.get()?.takeIf { it.within(root) }?.place() ?: read(root)?.let { v ->
                { if (v.isShown && !v.isAccessibilityFocused) v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
            } ?: return null
            // once the screen reader has seen what was over it go, unless something else came over it meanwhile
            return {
                root.postDelayed({
                    if (generateSequence(root as View?) { it.parent as? View }.none { it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }) back()
                }, 300)
            }
        }

        private fun read(v: View): View? = when {
            v.visibility != View.VISIBLE -> null
            v.isAccessibilityFocused -> v
            v is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { read(v.getChildAt(it)) }
            else -> null
        }

        /** Says [text], which no item of the screen reader's own shows: a channel that comes, an error. */
        fun announce(view: View, text: String) {
            val am = view.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            if (!am.isEnabled || text.isBlank() || !view.isAttachedToWindow) return
            val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT)
            e.packageName = view.context.packageName
            e.className = view.javaClass.name
            e.text.add(text)
            e.setSource(view)
            view.parent?.requestSendAccessibilityEvent(view, e)
        }
    }
}
