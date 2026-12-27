package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/** Base row height of side panels (dp); rows with a value / two lines / section headers derive from the reference layout. */
const val ROW_H = 40
/** touch interface: added to the rows of the panels so that every row is at least 48 dp high */
private const val TOUCH_EXTRA = 8f

/**
 * Right-hand panel of the settings and options, measured on the reference app 6.0 at 1920x1080 (density 2):
 * a floating card 360 dp wide, 16 dp from the edges of the screen, corners 12 dp, #1D2023, with a 20 dp medium title in
 * 64 dp. The rows sit on cards (#2B2E31, corners 8 dp, inset 8 dp), one card for each section; a section title is light
 * blue, 12 dp, between two cards. Rows 40 dp (56 when the label wraps), label 14 dp #F0F0F1, the value at the end of the
 * line in 12 dp grey, or under the label when there is no room beside it; focus = #E1E3E5 with black text, corners 8 dp;
 * switches 36x22 dp; choices with a radio button on the left (20 dp ring, 2 dp stroke, 10 dp dot) in the 40 dp slot.
 */
class SidePanel(private val act: MainActivity, title: String, all: List<MenuItem>, private val wide: Boolean = false, private val initial: Int = -1,
                private val builder: (() -> List<MenuItem>)? = null, private val topView: View? = null,
                /** touch interface: a page of the settings, the whole height of a phone held upright */
                private val page: Boolean = false,
                /**
                 * touch interface: a view of its own in place of the rows (the list of the groups), as a sheet from the
                 * bottom on a phone held upright (dragged down to close), else from the left
                 */
                private val content: View? = null) {
    /** The focus stays inside the panel: Left / Up at an edge must not reach the views of the screen underneath. */
    val root: FrameLayout = object : FrameLayout(act) {
        override fun focusSearch(focused: View?, direction: Int): View? =
            android.view.FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: focused
        // touch interface: closed, it is still sliding out
        override fun dispatchTouchEvent(e: android.view.MotionEvent) = !leaving && super.dispatchTouchEvent(e)
    }
    private var leaving = false
    /** touch interface: the first actions are buttons above the rows ([MenuItem.quick]) */
    private var items: List<MenuItem> = rowsOf(all)
    private fun aboutOf(l: List<MenuItem>) = l.firstOrNull()?.takeIf { a -> !act.isTv && a.info && l.any { it.quick } }
    private fun rowsOf(l: List<MenuItem>) = if (act.isTv) l else aboutOf(l).let { a -> l.filterNot { it.quick || it === a } }
    private val list = ListPane(act)
    /** touch interface: a sheet with a back arrow and taller rows */
    private val mobile = !act.isTv
    private val panel = LinearLayout(act)
    private val rows by lazy { TouchRows(act, list, page, { items }) { mobileW() } }
    private val quick by lazy { QuickActions(act) { pick(it) }.also { q -> q.set(all.filter { it.quick }, aboutOf(all)) } }
    private val headH get() = dp(if (page) 64 else if (dialog) 72 else 60 + if (sheetBottom) 24 else 0)
    /** touch interface: the handle at the top of the sheet of a [content] view from the bottom */
    private var cross: View? = null
    private val grip by lazy {
        object : View(act) {
            private val p = com.thoxy.teluma.util.fill(M.TEXT3)
            override fun onDraw(c: Canvas) { val w = dpf(32f); c.drawRoundRect((width - w) / 2, height / 2f - dpf(2f), (width + w) / 2, height / 2f + dpf(2f), dpf(2f), dpf(2f), p) }
        }.apply {
            // dragged or tapped, the sheet closes; a screen reader finds it as "Back"
            contentDescription = act.getString(R.string.km_k_back)
            setOnClickListener { close() }
        }
    }

    /** screen this panel was opened over (set by the activity) */
    var owner: Screen? = null
    /** back to where a screen reader was before the panel came over it (set by the activity) */
    internal var reading: (() -> Unit)? = null

    companion object {
        val BODY get() = T.FLOAT
        val HEAD get() = T.FLOAT
        const val PILL = 0xFFE1E3E5.toInt()
        const val LABEL = 0xFFF0F0F1.toInt()
        const val VALUE = 0xFFAAABAD.toInt()
        const val DIM = 0xFF76787A.toInt()
        const val INFO = 0xFFADAEAF.toInt()
        val BLUE get() = T.ACCENT
        const val RADIO = 0xFFA7A8A9.toInt()
    }

    private fun isHeader(it: MenuItem) = it.header

    init {
        val panelW = if (act.isPhone) ViewGroup.LayoutParams.MATCH_PARENT else dp(if (wide) 440 else 360)
        root.isClickable = true
        root.setOnClickListener { close() }
        // the shade around the panel is no button to a screen reader: Back and the arrow close it
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val panel = this.panel
        panel.orientation = LinearLayout.VERTICAL; panel.setBackgroundColor(BODY); panel.isClickable = true
        val head = TextView(act).apply {
            text = title; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(20f) * com.thoxy.teluma.util.textScale)
            setTextColor(LABEL); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(HEAD); setPadding(dp(24), 0, dp(24), 0)
        }
        if (mobile) {
            // touch: a page has a back arrow, a sheet its handle, a dialog a cross
            head.background = null
            head.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(if (page) 22f else 20f) * com.thoxy.teluma.util.textScale); head.setTextColor(M.TEXT)
            head.setPaddingRelative(dp(if (page) 8 else 24), 0, dp(16), 0)
            // at the start of the page, also a name in another script
            head.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            val bar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            if (page) bar.addView(act.iconButton(R.drawable.ic_back, act.getString(R.string.km_k_back), M.TEXT) { close() }.apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
            bar.addView(head, LinearLayout.LayoutParams(0, -1, 1f))
            if (!page) bar.addView(act.iconButton(R.drawable.ic_cancel, act.getString(R.string.km_k_back), M.TEXT2) { close() }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8); cross = this })
            if (!page) {
                // the handle and the title drag the sheet down
                val top = SheetTop(act) { dy, end -> drag(dy, end) }.apply { orientation = LinearLayout.VERTICAL }
                top.addView(grip, LinearLayout.LayoutParams(-1, dp(24)))
                top.addView(bar, LinearLayout.LayoutParams(-1, dp(60)))
                list.onPullDown = { dy, end -> drag(dy, end) }
                panel.addView(top, LinearLayout.LayoutParams(-1, -2))
                // the keyboard takes its room from the bottom: the search field and its matches stay above it; where
                // that leaves little room (a phone held sideways) the title goes while the keyboard is up
                root.setOnApplyWindowInsetsListener { v, ins ->
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        val ime = ins.getInsets(android.view.WindowInsets.Type.ime()).bottom
                        // the panel's own room for the navigation bar is of no use over the keyboard
                        val pad = (ime - act.sysBars.bottom).coerceAtLeast(0)
                        v.setPadding(0, 0, 0, pad)
                        top.visibility = if (pad > 0 && screenH() - pad < dp(320)) View.GONE else View.VISIBLE
                    }
                    ins
                }
            } else panel.addView(bar, LinearLayout.LayoutParams(-1, dp(64)))
            panel.addView(quick, LinearLayout.LayoutParams(-1, -2))
        } else panel.addView(head, LinearLayout.LayoutParams(-1, dp(64)))
        topView?.let { panel.addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(14), dp(20), dp(2)) }) }
        val tv = tp(14f, LABEL); val tvF = tp(14f, T.onPill(0xFF000000.toInt()))
        val tvv = tp(12f, VALUE); val tvvF = tp(12f, T.onPill2(0xFF3A3C3E.toInt()))
        val tDis = tp(14f, DIM); val tHead = tp(12f, T.ACCENT_LIGHT).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        val tvvDis = tp(12f, DIM)
        val tInfo = tp(14f, INFO); val tvvInfo = tp(12f, INFO)
        val icons = HashMap<Int, android.graphics.drawable.Drawable?>()
        val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = dpf(2f) }
        val dot = com.thoxy.teluma.util.fill(0)
        val swTrack = com.thoxy.teluma.util.fill(0); val swKnob = com.thoxy.teluma.util.fill(0)
        val wraps = HashMap<String, android.text.StaticLayout>()
        fun wrapped(text: String, p: android.text.TextPaint, w: Int) = wraps.getOrPut(text + w + p.color + p.textSize) {
            android.text.StaticLayout.Builder.obtain(text, 0, text.length, p, w.coerceAtLeast(1)).setMaxLines(3)
                .setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(false).build()
        }
        // text column: row inset 8 dp + text inset 16 dp each side, minus the switch / check / icon slots
        fun textW(it: MenuItem): Float {
            val rowW = (if (mobile) mobileW() else if (act.isPhone) act.resources.displayMetrics.widthPixels else dp(if (wide) 440 else 360)) - dp(16)
            return rowW - dpf(32f) - (if (it.icon != 0) dpf(40f) else 0f) - (if (it.switch != null) dpf(52f) else if (it.checked != null || it.swatch != null) dpf(40f) else 0f)
        }
        /** the value at the end of the line: it fits there with the label, or is short enough for the label to wrap beside it */
        fun beside(it: MenuItem): Boolean {
            val v = it.value ?: return false
            if (it.switch != null || it.checked != null || it.swatch != null) return false
            val vw = tvv.measureText(v); val w = textW(it)
            return vw + dpf(16f) + tv.measureText(it.label) <= w || vw <= w * 0.3f
        }
        fun labelW(it: MenuItem) = if (beside(it)) textW(it) - tvv.measureText(it.value) - dpf(16f) else textW(it)
        val lineH = tv.fontSpacing; val subH = tvv.fontSpacing
        fun labelH(it: MenuItem) = labelW(it).let { w -> if (tv.measureText(it.label) <= w) lineH else wrapped(it.label, tv, w.toInt()).height.toFloat() }
        /** height of the value under the label */
        fun under(it: MenuItem) = if (it.value == null || beside(it)) 0f
            else dpf(2.5f) + (if (it.oneLine || tvv.measureText(it.value) <= textW(it)) subH else wrapped(it.value, tvv, textW(it).toInt()).height.toFloat())
        val tNote = tp(11f, 0xFFB4B6B9.toInt())
        fun isNote(it: MenuItem) = !it.enabled && !it.header && it.value == null && it.switch == null && !it.row && !it.info
        // notes wrap on as many lines as needed (up to 12)
        val notes = HashMap<String, android.text.StaticLayout>()
        fun noteLayout(it: MenuItem) = notes.getOrPut(it.label) {
            android.text.StaticLayout.Builder.obtain(it.label, 0, it.label.length, tNote, textW(it).toInt().coerceAtLeast(1))
                .setMaxLines(12).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
        }
        fun noteHeight(it: MenuItem) = ((noteLayout(it).height + dpf(24f)) / com.thoxy.teluma.util.density).toInt()
        list.rowH = dp(ROW_H)
        list.gap = 0
        list.padH = dp(8); list.padV = 0; list.padBottom = dp(8)
        // like the reference, the focused row stays in the middle of the panel once the list scrolls
        list.centerFocus = true
        list.radius = dpf(T.R_ROW)
        list.focusPillColor = T.pill(PILL)
        list.cardColor = T.GROUP
        list.inCard = { i -> items.getOrNull(i)?.let { !isHeader(it) && !isNote(it) && !it.info } == true }
        list.fadeInto = BODY
        list.pageKeys = false // CH+/- and Page up/down do nothing in the reference panels
        // 80 px one line, 111 two lines; a section title 80 px, 16 px under the card above it
        list.heightOf = { i -> val it = items[i]; when {
            isHeader(it) -> dp(if (it.label.isEmpty()) 8 else if (i == 0) 40 else 48)
            isNote(it) -> dp(noteHeight(it))
            else -> maxOf(dpf(ROW_H.toFloat()), dpf(23.5f) + labelH(it) + under(it)).toInt() + (if (mobile) dpf(TOUCH_EXTRA).toInt() else 0)
        } }
        list.focusable = { i -> items[i].enabled && !items[i].header && !items[i].info }
        list.count = items.size
        list.labelOf = { i -> items.getOrNull(i)?.let { listOfNotNull(it.label, it.value).joinToString(", ") } }
        list.checkedOf = { i -> items.getOrNull(i)?.let { it.switch ?: it.checked } }
        list.headingOf = { i -> items.getOrNull(i)?.let { it.header && it.label.isNotEmpty() } == true }
        list.enabledOf = { i -> items.getOrNull(i)?.let { it.enabled || it.header || it.info || isNote(it) } != false }
        // a screen reader says the title as the panel opens
        if (android.os.Build.VERSION.SDK_INT >= 28) { panel.accessibilityPaneTitle = title; head.isAccessibilityHeading = true }
        list.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val it = items[i]
            var x = r.left + dpf(16f)
            val right = r.right - dpf(16f)
            if (isHeader(it)) {
                c.textAt(it.label, x, r.bottom - dpf(19.5f), tHead, right - x)
            } else if (isNote(it)) {
                // small grey note (e.g. under the EPG sources)
                val l = noteLayout(it)
                c.save(); c.translate(x, r.centerY() - l.height / 2f); l.drawUpright(c); c.restore()
            } else {
                // the tick of a playlist or source in use is blue off the focus, like the reference
                if (it.icon != 0) {
                    c.drawIcon(icons.getOrPut(it.icon) { act.getDrawable(it.icon) }, x + dpf(1f), r.centerY() - dpf(11f), dpf(22f),
                        if (!it.enabled) DIM else if (f) T.onPill(0xFF000000.toInt()) else if (it.icon == R.drawable.ic_check_circle) BLUE else LABEL)
                    x += dpf(40f)
                }
                if (it.swatch != null) {
                    // colour lists: a 20 dp disc of the colour, the current one carries a check cut out in the row colour
                    dot.color = it.swatch
                    c.drawCircle(x + dpf(12f), r.centerY(), dpf(10f), dot)
                    if (it.checked == true) c.drawIcon(icons.getOrPut(R.drawable.ic_check) { act.getDrawable(R.drawable.ic_check) },
                        x + dpf(4f), r.centerY() - dpf(8f), dpf(16f), if (f) (if (T.SEL_ACCENT) T.GROUP blend T.pill(PILL) else PILL) else T.GROUP)
                    x += dpf(40f)
                } else it.checked?.let { on ->
                    // radio button: the current choice has the dot
                    val color = if (f) T.onPill(0xFF000000.toInt()) else if (on) BLUE else RADIO
                    ring.color = color; dot.color = color
                    c.drawCircle(x + dpf(12f), r.centerY(), dpf(9f), ring)
                    if (on) c.drawCircle(x + dpf(12f), r.centerY(), dpf(5f), dot)
                    x += dpf(40f)
                }
                it.switch?.let { on ->
                    // the reference's switch, measured: a 36 x 22 dp track ending with the text column; off, a 12 dp thumb 11 dp
                    // from its start; on, a 16 dp white one 11 dp from its end, on the highlight colour
                    val sy = r.centerY()
                    val light = f && !T.SEL_ACCENT
                    swTrack.color = when {
                        !it.enabled -> T.GROUP blend 0x14FFFFFF
                        on -> BLUE
                        light -> 0xFFB7B8BA.toInt()
                        else -> T.GROUP blend 0x52FFFFFF
                    }
                    c.drawRoundRect(right - dpf(36f), sy - dpf(11f), right, sy + dpf(11f), dpf(11f), dpf(11f), swTrack)
                    swKnob.color = when { !it.enabled -> 0xFF707274.toInt(); on -> 0xFFFFFFFF.toInt(); light -> 0xFF707070.toInt(); else -> 0xFFC0C0C0.toInt() }
                    if (on) c.drawCircle(right - dpf(11f), sy, dpf(8f), swKnob) else c.drawCircle(right - dpf(25f), sy, dpf(6f), swKnob)
                }
                val w = textW(it)
                val p = if (it.info) tInfo else if (!it.enabled) tDis else if (f) tvF else tv
                // value paint: greyed with its row (parental options while the control is off), light grey on information rows
                val pv = if (it.info) tvvInfo else if (!it.enabled && it.row) tvvDis else if (f) tvvF else tvv
                val lw = labelW(it); val lh = labelH(it); val u = under(it)
                val top = r.centerY() - (lh + u) / 2f
                if (tv.measureText(it.label) <= lw) c.textAt(it.label, x, top + lh / 2f, p, lw)
                else { c.save(); c.translate(x, top); wrapped(it.label, p, lw.toInt()).drawUpright(c); c.restore() }
                if (it.value != null) {
                    if (u == 0f) c.textAt(it.value, right - tvv.measureText(it.value), r.centerY(), pv, w)
                    else if (it.oneLine || tvv.measureText(it.value) <= w) c.textAt(it.value, x, top + lh + u - subH / 2f, pv, w)
                    else { c.save(); c.translate(x, top + lh + dpf(2.5f)); wrapped(it.value, pv, w.toInt()).drawUpright(c); c.restore() }
                }
            }
        }
        list.onClick = { i -> pick(items[i]) }
        if (mobile) rows.install()
        panel.addView(content ?: list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (mobile) { root.addView(panel); relayout() }
        else {
            panel.background = android.graphics.drawable.GradientDrawable().apply { setColor(BODY); cornerRadius = dpf(T.R_FLOAT) }
            panel.clipToOutline = true
            root.addView(panel, FrameLayout.LayoutParams(panelW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
        }
        val first = items.indexOfFirst { it.enabled && !it.header && !it.info }.coerceAtLeast(0)
        if (initial >= 0) list.post { list.setFocus(initial, center = true) }
        else items.indexOfFirst { it.checked == true }.takeIf { it >= 0 }?.let { list.post { list.setFocus(it, center = true) } }
            ?: list.post { list.setFocus(first) }
    }

    private fun pick(it: MenuItem) {
        if (!it.enabled || it.info) return
        if (it.checked != null) Haptics.toggle(list, it.checked != true) else Haptics.tap(list)
        if (!it.keepOpen) close()
        it.action?.invoke()
        act.refreshPanels()
    }

    val focusedIndex get() = list.focus
    /** the list itself, for panels with their own keys and drawing (reorder lists) */
    internal val pane: ListPane get() = list
    /** Back on this panel: true = handled, the panel stays open */
    var onBack: (() -> Boolean)? = null
    /** runs once the panel is closed (Back or an action) */
    var onClose: (() -> Unit)? = null

    /** Rebuilds the rows from [builder] (values changed), keeping the focus. */
    fun rebuild() {
        val b = builder ?: return
        val all = b()
        items = rowsOf(all)
        if (mobile) { quick.set(all.filter { it.quick }, aboutOf(all)); rows.mark() }
        list.count = items.size
        list.relayoutRows()
        if (mobile) relayout()
    }

    // ---- touch interface (docs/mobile.md): a sheet from the bottom on phones held upright, from the right on phones held
    // sideways; on tablets a dialog in the middle, and a page of the settings in the right pane of the Settings section

    private val sheetBottom get() = act.isPhone && !act.landscape
    /** tablets: a sheet of choices or actions is a dialog in the middle of the screen */
    private val dialog get() = act.isTablet && !page && content == null
    private fun screenW() = act.root.width.takeIf { it > 0 } ?: act.resources.displayMetrics.widthPixels
    private fun screenH() = act.root.height.takeIf { it > 0 } ?: act.resources.displayMetrics.heightPixels
    /** width of the sheet: the whole width at the bottom of a phone, the pane it docks in, else a column at the right */
    private fun mobileW(): Int = dockView()?.width?.takeIf { it > 0 } ?: if (sheetBottom) screenW()
        else if (dialog) minOf(dp(if (wide) 560 else 480), (screenW() * 0.9f).toInt())
        else minOf(dp(if (wide) 460 else 420), (screenW() * 0.62f).toInt())

    /** a page shown in the pane of the screen it was opened from (tablet Settings): no scrim, the screen stays usable */
    private fun dockView(): View? = if (mobile && page) (owner as? DockHost)?.dock?.takeIf { it.isShown && it.width > 0 } else null
    val docked get() = dockView() != null
    private val loc = IntArray(2)
    private val loc2 = IntArray(2)

    /** height of the rows of the sheet (and its header), for sheets as high as their content */
    private fun contentH(): Int {
        var h = headH + list.padV + list.padBottom + quick.heightIn(mobileW())
        for (i in items.indices) h += list.heightOf?.invoke(i) ?: list.rowH
        return h + (topView?.let { dp(16) + maxOf(dp(64), it.minimumHeight) } ?: 0)
    }

    /** Lays the sheet out for the way the device is held (also after a rotation). */
    fun relayout() {
        if (!mobile) return
        val lp = (panel.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(-1, -1)
        val rlp = root.layoutParams as? FrameLayout.LayoutParams
        val dv = dockView()
        val host = root.parent as? View
        val bars = act.sysBars
        fun back(vararg radii: Float) {
            panel.background = android.graphics.drawable.GradientDrawable().apply { setColor(if (page && dv == null) M.BG else BODY); cornerRadii = radii }
            panel.clipToOutline = true
        }
        fun all(r: Float) = back(r, r, r, r, r, r, r, r)
        list.fadeInto = if (page && dv == null) M.BG else BODY
        grip.visibility = if (sheetBottom) View.VISIBLE else View.GONE
        cross?.visibility = if (sheetBottom) View.GONE else View.VISIBLE
        lp.topMargin = 0; lp.bottomMargin = 0; lp.marginStart = 0; lp.marginEnd = 0
        if (dv != null && host != null && rlp != null) {
            dv.getLocationInWindow(loc); host.getLocationInWindow(loc2)
            // measured on the screen, where the pane already is on its side
            //noinspection RtlHardcoded
            rlp.gravity = Gravity.TOP or Gravity.LEFT
            rlp.width = dv.width; rlp.height = dv.height
            rlp.leftMargin = loc[0] - loc2[0] - host.paddingLeft; rlp.topMargin = loc[1] - loc2[1] - host.paddingTop
            root.layoutParams = rlp
            lp.width = -1; lp.height = -1; lp.gravity = Gravity.TOP
            panel.setPadding(0, 0, 0, 0)
            all(dpf(28f))
            panel.layoutParams = lp
            list.relayoutRows()
            return
        } else if (rlp != null && (rlp.width != -1 || rlp.height != -1)) {
            rlp.width = -1; rlp.height = -1; rlp.leftMargin = 0; rlp.topMargin = 0
            root.layoutParams = rlp
        }
        val r = dpf(28f)
        val rtl = act.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        when {
            // tablets: as high as its rows, at most 85 % of the screen, in the middle
            dialog -> {
                lp.width = mobileW(); lp.height = contentH().coerceAtMost((screenH() * 0.85f).toInt()); lp.gravity = Gravity.CENTER
                panel.setPadding(0, 0, 0, 0); all(r)
            }
            page && sheetBottom || page && act.isPhone -> {
                lp.width = -1; lp.height = -1; lp.gravity = Gravity.BOTTOM
                panel.setPadding(bars.left, bars.top, bars.right, bars.bottom); all(0f)
            }
            // as high as its rows, at most 88 % of the screen; a list of its own takes most of it
            sheetBottom -> {
                panel.setPadding(0, 0, 0, bars.bottom)
                lp.width = -1; lp.gravity = Gravity.BOTTOM
                val most = minOf((screenH() * 0.9f).toInt(), screenH() - bars.top - dp(24))
                lp.height = if (content != null) most else (contentH() + bars.bottom).coerceAtMost(most)
                panel.translationY = 0f
                back(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            // a list of its own from the side of the groups pane, the menus from the other, both clear of the edges
            else -> {
                lp.width = if (content != null) minOf(dp(400), (screenW() * 0.85f).toInt()) else mobileW()
                lp.height = -1; lp.gravity = if (content != null) Gravity.START else Gravity.END
                lp.topMargin = bars.top + dp(8); lp.bottomMargin = bars.bottom + dp(8)
                val start = if (rtl) bars.right else bars.left; val end = if (rtl) bars.left else bars.right
                if (content != null) lp.marginStart = start + dp(8) else lp.marginEnd = end + dp(8)
                panel.setPadding(0, 0, 0, 0); all(r)
            }
        }
        panel.layoutParams = lp
        list.relayoutRows()
    }

    /** touch interface: the panel comes in from where it is attached; [done] once it has gone when [out] */
    internal fun slide(out: Boolean, done: () -> Unit = {}) {
        leaving = out
        val far = when { dialog || docked -> 0f; sheetBottom && !page -> panel.height.takeIf { it > 0 }?.toFloat() ?: dpf(400f); else -> dpf(56f) }
        val up = sheetBottom && !page
        val side = if ((content != null) == (act.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)) far else -far
        val a = if (up) 1f else 0f
        fun away() { panel.alpha = a; if (up) panel.translationY = far else if (page || !dialog) panel.translationX = side; if (dialog) { panel.scaleX = 0.94f; panel.scaleY = 0.94f } }
        if (out) {
            root.background?.let { b -> android.animation.ObjectAnimator.ofInt(b, "alpha", 0).setDuration(Motion.SHORT).start() }
            // dragged most of the way already: it only goes on from there
            panel.animate().alpha(a).translationY(if (up) far else 0f).translationX(if (up || dialog) 0f else side).scaleX(if (dialog) 0.94f else 1f).scaleY(if (dialog) 0.94f else 1f)
                .setInterpolator(Motion.exit).setDuration(Motion.SHORT).withEndAction(done).start()
        } else {
            away()
            root.background?.let { b -> b.alpha = 0; android.animation.ObjectAnimator.ofInt(b, "alpha", 255).setDuration(Motion.MEDIUM).start() }
            panel.animate().alpha(1f).translationY(0f).translationX(0f).scaleX(1f).scaleY(1f).setInterpolator(Motion.enter).setDuration(Motion.MEDIUM).withEndAction(done).start()
        }
    }

    fun show() {
        act.showPanel(this)
        // the scrim goes under the first panel that covers the screen (a docked page does not)
        root.background = if (!docked && act.panelsDockedOnly(this)) Scrim(act) else null
        if (mobile) { relayout(); slide(false) }
        if (mobile && !page) root.requestApplyInsets()
        if (topView != null) {
            topView.requestFocus()
            // the keyboard is for text fields only: over the wheel picker it would swallow the D-pad and Back
            if (topView.onCheckIsTextEditor()) act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(topView, 0)
        } else (content ?: list).requestFocus()
    }
    /** another panel covers this one: a screen reader leaves it alone */
    internal fun shutOut(yes: Boolean) {
        root.importantForAccessibility = if (yes) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun focusList() { list.requestFocus() }
    fun focusRow(i: Int) { if (i in items.indices) { list.setFocus(i); list.requestFocus() } }
    fun close() { act.closePanel(this) }
    fun focus() { (content ?: list).requestFocus() }

    // ---- the sheet of a [content] view

    private var dragFar = false

    /** the sheet follows the finger down; let go far or fast enough, it closes, else it comes back */
    private fun drag(dy: Float, end: Float) {
        if (!sheetBottom) return
        if (end.isNaN()) {
            panel.animate().cancel(); panel.translationY = dy.coerceAtLeast(0f)
            // far enough: let go now, it closes
            val far = dy > panel.height * 0.25f
            if (far && !dragFar) Haptics.gesture(panel)
            dragFar = far
            return
        }
        dragFar = false
        if (dy > panel.height * 0.25f || end > dp(1000) && dy > dp(8)) close()
        else panel.animate().translationY(0f).setInterpolator(Motion.enter).setDuration(Motion.MEDIUM).start()
    }
}

/**
 * The top of a sheet from the bottom (handle and title): a vertical drag on it moves the sheet ([onDrag] with the
 * distance, then once more with the speed at the end; NaN while it moves). Taps go to what it holds (the back arrow).
 */
private class SheetTop(ctx: android.content.Context, private val onDrag: (Float, Float) -> Unit) : LinearLayout(ctx) {
    private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
    private var y0 = 0f
    private var dragging = false
    private var vt: android.view.VelocityTracker? = null

    override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { y0 = e.rawY; dragging = false; vt?.recycle(); vt = android.view.VelocityTracker.obtain() }
            android.view.MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.rawY - y0) > slop) dragging = true
        }
        track(e)
        return dragging
    }

    /** the speed is measured on the screen: the sheet moves under the finger */
    private fun track(e: android.view.MotionEvent) {
        val m = android.view.MotionEvent.obtain(e); m.setLocation(e.rawX, e.rawY); vt?.addMovement(m); m.recycle()
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { y0 = e.rawY; dragging = false; vt?.recycle(); vt = android.view.VelocityTracker.obtain(); track(e) }
            android.view.MotionEvent.ACTION_MOVE -> {
                track(e)
                if (kotlin.math.abs(e.rawY - y0) > slop) dragging = true
                if (dragging) onDrag(e.rawY - y0, Float.NaN)
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                track(e)
                val v = vt?.let { it.computeCurrentVelocity(1000); it.yVelocity } ?: 0f
                vt?.recycle(); vt = null
                if (dragging) onDrag(e.rawY - y0, if (e.actionMasked == android.view.MotionEvent.ACTION_UP) v else 0f)
                else if (e.actionMasked == android.view.MotionEvent.ACTION_UP) performClick()
                dragging = false
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

/** A screen with a pane where the pages of the settings it opens are shown (tablet Settings) instead of a sheet. */
interface DockHost { val dock: View }

/** [over] (with its alpha) laid over this opaque colour */
private infix fun Int.blend(over: Int): Int {
    val a = (over ushr 24) / 255f
    fun ch(sh: Int) = (((this shr sh) and 0xFF) * (1 - a) + ((over shr sh) and 0xFF) * a + 0.5f).toInt()
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/**
 * The 60 % black laid over the screen under the first panel (measured: white text behind it reads 102). The guide's preview picture stays undimmed, as on the
 * reference (the video sits under its hole).
 */
private class Scrim(private val act: MainActivity) : android.graphics.drawable.Drawable() {
    /** touch screens: lighter, over the video too */
    private val depth = if (act.isTv) 0x99 else 0x80
    private val p = android.graphics.Paint().apply { color = depth shl 24 }
    private val hole = android.graphics.Rect()
    private val path = android.graphics.Path()
    override fun draw(c: android.graphics.Canvas) {
        hole.setEmpty(); if (act.isTv) act.top?.takeIf { it.video == Screen.VIDEO_PREVIEW }?.scrimHole(hole)
        if (hole.isEmpty || act.playing == null) { c.drawRect(bounds, p); return }
        val r = com.thoxy.teluma.util.dpf(8f)
        path.rewind(); path.fillType = android.graphics.Path.FillType.EVEN_ODD
        path.addRect(android.graphics.RectF(bounds), android.graphics.Path.Direction.CW)
        path.addRoundRect(android.graphics.RectF(hole), r, r, android.graphics.Path.Direction.CW)
        c.drawPath(path, p)
    }
    private var level = 255
    override fun setAlpha(a: Int) { level = a; p.alpha = depth * a / 255; invalidateSelf() }
    override fun getAlpha() = level
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
