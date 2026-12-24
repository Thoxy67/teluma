package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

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
            virtualViewId != HOST_VIEW_ID -> act(virtualViewId, action)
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
        n.setBoundsInParent(rect)
        host.getLocationOnScreen(loc)
        rect.offset(loc[0], loc[1])
        n.setBoundsInScreen(rect)
        n.isVisibleToUser = shows && host.isShown
        n.isEnabled = true
        n.text = items.label(id)
        val click = items.canClick(id)
        n.className = if (click) "android.widget.Button" else "android.widget.TextView"
        items.checked(id)?.let { n.isCheckable = true; n.isChecked = it; n.className = "android.widget.CompoundButton" }
        if (click) {
            n.isFocusable = true; n.isFocused = host.isFocused && id == items.current
            n.isClickable = true; n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }
        if (click && items.canLongClick(id)) { n.isLongClickable = true; n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK) }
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
                if (!items.box(id, box) || !items.canClick(id) || long && !items.canLongClick(id)) return false
                if (!long) send(id, AccessibilityEvent.TYPE_VIEW_CLICKED)
                items.click(id, long)
            }
            else -> return false
        }
        return true
    }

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
        for (id in ids) { items.box(id, box); s = ((s * 31 + id) * 31 + items.label(id).hashCode()) * 31 + box.hashCode() }
        if (s != state) {
            state = s
            // the item being read went off the screen
            if (read != NONE && read !in ids) { val gone = read; read = NONE; send(gone, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) }
            val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
            e.packageName = host.context.packageName
            e.setSource(host)
            host.parent?.requestSendAccessibilityEvent(host, e)
        }
        // the D-pad moved: the screen reader follows it
        val on = if (host.isFocused) items.current else NONE
        if (on != told) { told = on; if (on in ids) send(on, AccessibilityEvent.TYPE_VIEW_FOCUSED) }
    }

    private fun send(id: Int, type: Int) {
        if (!am.isEnabled) return
        val parent = host.parent ?: return
        val e = AccessibilityEvent.obtain(type)
        e.packageName = host.context.packageName
        e.className = "android.widget.Button"
        e.isEnabled = true
        if (items.box(id, box)) e.text.add(items.label(id))
        e.setSource(host, id)
        parent.requestSendAccessibilityEvent(host, e)
    }

    private companion object { const val NONE = -1 }
}
