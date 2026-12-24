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
const val ROW_H = 45
/** touch interface: added to the rows of the panels so that every row is at least 48 dp high */
private const val TOUCH_EXTRA = 8f

/**
 * Right-hand settings panel, measured on the reference app at 1920x1080 (density 2):
 * 360 dp wide, 72 dp header #333639 with a 20 dp medium title, body #232629, rows 45 dp (63 with a value,
 * 62 when the label wraps, 38 for a blue section header), label 13.5 dp #F0F0F1, value 10.5 dp grey,
 * focus = #E0E2E4 rounded pill inset 8 dp with black text, switches 40x24 dp on the right,
 * choices with a radio button on the left (20 dp ring, 2 dp stroke, 10 dp dot) in the 40 dp icon slot.
 */
class SidePanel(private val act: MainActivity, title: String, private var items: List<MenuItem>, private val wide: Boolean = false, private val initial: Int = -1,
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
    }
    private val list = ListPane(act)
    /** touch interface: a sheet with a back arrow and taller rows */
    private val mobile = !act.isTv
    private val panel = LinearLayout(act)
    /** touch interface: the handle at the top of the sheet of a [content] view from the bottom */
    private val grip by lazy {
        object : View(act) {
            private val p = com.thoxy.teluma.util.fill(M.TEXT3)
            override fun onDraw(c: Canvas) { val w = dpf(36f); c.drawRoundRect((width - w) / 2, height / 2f - dpf(2f), (width + w) / 2, height / 2f + dpf(2f), dpf(2f), dpf(2f), p) }
        }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    }

    /** screen this panel was opened over (set by the activity) */
    var owner: Screen? = null
    /** back to where a screen reader was before the panel came over it (set by the activity) */
    internal var reading: (() -> Unit)? = null

    companion object {
        val BODY get() = T.SURFACE
        val HEAD get() = T.SURFACE_LIGHT
        const val PILL = 0xFFE0E2E4.toInt()
        const val LABEL = 0xFFF0F0F1.toInt()
        const val VALUE = 0xFFA4A7AA.toInt()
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
            // touch: a back arrow before the title (the whole header is the size of a touch target)
            head.setPaddingRelative(dp(4), 0, dp(16), 0)
            head.background = null
            val bar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(HEAD) }
            bar.addView(act.iconButton(R.drawable.ic_back, act.getString(R.string.km_k_back), LABEL) { close() }.apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
            bar.addView(head, LinearLayout.LayoutParams(0, -1, 1f))
            if (content != null) {
                // the handle and the title drag the sheet down; the back arrow still closes it with a tap
                val top = SheetTop(act) { dy, end -> drag(dy, end) }.apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(HEAD) }
                top.addView(grip, LinearLayout.LayoutParams(-1, dp(20)))
                top.addView(bar, LinearLayout.LayoutParams(-1, dp(52)))
                panel.addView(top, LinearLayout.LayoutParams(-1, -2))
                // the keyboard takes its room from the bottom: the search field and its matches stay above it; where
                // that leaves little room (a phone held sideways) the title goes while the keyboard is up
                root.setOnApplyWindowInsetsListener { v, ins ->
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        val ime = ins.getInsets(android.view.WindowInsets.Type.ime()).bottom
                        val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
                        val pad = (ime - bars).coerceAtLeast(0)
                        v.setPadding(0, 0, 0, pad)
                        top.visibility = if (pad > 0 && screenH() - pad < dp(320)) View.GONE else View.VISIBLE
                    }
                    ins
                }
            } else panel.addView(bar, LinearLayout.LayoutParams(-1, dp(60)))
        } else panel.addView(head, LinearLayout.LayoutParams(-1, dp(72)))
        topView?.let { panel.addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(26), dp(20), dp(2)) }) }
        val tv = tp(13.5f, LABEL); val tvF = tp(13.5f, T.onPill(0xFF000000.toInt()))
        // values: Roboto Condensed 12 dp (measured on the reference: same width as Roboto 10.5 dp, 2 px taller)
        val condensed = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.NORMAL)
        val tvv = tp(12f, VALUE).apply { typeface = condensed }; val tvvF = tp(12f, T.onPill2(0xFF1E1F20.toInt())).apply { typeface = condensed }
        val tDis = tp(13.5f, DIM); val tHead = tp(12f, BLUE)
        val tvvDis = tp(12f, DIM).apply { typeface = condensed }
        val tInfo = tp(13.5f, INFO); val tvvInfo = tp(12f, INFO).apply { typeface = condensed }
        val icons = HashMap<Int, android.graphics.drawable.Drawable?>()
        val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = dpf(2f) }
        val dot = com.thoxy.teluma.util.fill(0)
        val swTrack = com.thoxy.teluma.util.fill(0); val swKnob = com.thoxy.teluma.util.fill(0)
        val wraps = HashMap<String, android.text.StaticLayout>()
        fun wrapped(text: String, p: android.text.TextPaint, w: Int) = wraps.getOrPut(text + w + p.color) {
            android.text.StaticLayout.Builder.obtain(text, 0, text.length, p, w.coerceAtLeast(1)).setMaxLines(3)
                .setEllipsize(android.text.TextUtils.TruncateAt.END).setLineSpacing(0f, 1f).build()
        }
        // text column: row inset 8 dp + text inset 16 dp each side, minus the switch / check / icon slots
        fun textW(it: MenuItem): Float {
            val rowW = (if (mobile) mobileW() else if (act.isPhone) act.resources.displayMetrics.widthPixels else dp(if (wide) 440 else 360)) - dp(16)
            return rowW - dpf(32f) - (if (it.icon != 0) dpf(40f) else 0f) - (if (it.switch != null) dpf(64f) else if (it.checked != null || it.swatch != null) dpf(40f) else 0f)
        }
        fun wraps(it: MenuItem) = !isHeader(it) && tv.measureText(it.label) > textW(it)
        /** lines of the label (1..3) */
        fun lines(it: MenuItem) = if (isHeader(it) || tv.measureText(it.label) <= textW(it)) 1 else wrapped(it.label, tv, textW(it).toInt()).lineCount
        fun valueWraps(it: MenuItem) = it.value != null && !it.oneLine && tvv.measureText(it.value) > textW(it)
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
        // the reference leaves 16.5 dp under the last row of a scrolled panel (8 dp above the first)
        list.padH = dp(8); list.padV = dp(8); list.padBottom = dpf(16.5f).toInt()
        // like the reference, the focused row stays in the middle of the panel once the list scrolls
        list.centerFocus = true
        list.radius = dpf(6f)
        list.focusPillColor = T.pill(PILL)
        list.pageKeys = false // CH+/- and Page up/down do nothing in the reference panels
        // reference heights: 90 px one line, 123 two lines or label + value, 156 three lines or two-line label + value
        list.heightOf = { i -> val it = items[i]; val n = lines(it); dpf(when {
            isHeader(it) -> 38f; isNote(it) -> noteHeight(it).toFloat()
            it.value != null && n >= 3 -> 95f; it.value != null && n == 2 -> 79f
            it.value != null && valueWraps(it) -> 75.5f; it.value != null -> 61.5f
            n >= 3 -> 78f; n == 2 -> 62f; else -> ROW_H.toFloat() } + (if (mobile && !isHeader(it) && !isNote(it)) TOUCH_EXTRA else 0f)).toInt() }
        list.focusable = { i -> items[i].enabled && !items[i].header && !items[i].info }
        list.count = items.size
        list.labelOf = { i -> items.getOrNull(i)?.let { listOfNotNull(it.label, it.value).joinToString(", ") } }
        list.checkedOf = { i -> items.getOrNull(i)?.let { it.switch ?: it.checked } }
        list.headingOf = { i -> items.getOrNull(i)?.header == true }
        list.enabledOf = { i -> items.getOrNull(i)?.let { it.enabled || it.header || it.info || isNote(it) } != false }
        // a screen reader says the title as the panel opens
        if (android.os.Build.VERSION.SDK_INT >= 28) { panel.accessibilityPaneTitle = title; head.isAccessibilityHeading = true }
        list.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val it = items[i]
            var x = r.left + dpf(16f)
            val right = r.right - dpf(16f)
            if (isHeader(it)) {
                c.textAt(it.label, x, r.centerY() + dpf(2f), tHead, right - x)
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
                        x + dpf(4f), r.centerY() - dpf(8f), dpf(16f), if (f) (if (T.SEL_ACCENT) BODY blend T.pill(PILL) else PILL) else BODY)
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
                    // the reference's switch, measured at 1920x1080: 24.5 x 14 dp track ending 11.5 dp before the text edge,
                    // 20 dp thumb overhanging it (centre 33.5 dp from that edge when off, 14 dp when on); on the focus pill
                    // the track turns light grey and the thumb black (on) or mid grey (off)
                    val sy = r.centerY()
                    swTrack.color = when {
                        !it.enabled -> (BODY and 0xFFFFFF) or 0xFF000000.toInt() blend 0x0AFFFFFF
                        f && !T.SEL_ACCENT -> 0xFFD4D6D7.toInt()
                        on -> (BODY and 0xFFFFFF) or 0xFF000000.toInt() blend ((BLUE and 0xFFFFFF) or 0x18000000)
                        else -> (BODY and 0xFFFFFF) or 0xFF000000.toInt() blend 0x18FFFFFF
                    }
                    c.drawRoundRect(right - dpf(36f), sy - dpf(7f), right - dpf(11.5f), sy + dpf(7f), dpf(7f), dpf(7f), swTrack)
                    swKnob.color = when {
                        !it.enabled -> 0xFF5E5E5E.toInt()
                        on -> if (f) T.onPill(0xFF000000.toInt()) else BLUE
                        else -> if (f && !T.SEL_ACCENT) 0xFF8D8D8D.toInt() else 0xFFBCBCBC.toInt()
                    }
                    c.drawCircle(if (on) right - dpf(14f) else right - dpf(33.5f), sy, dpf(10f), swKnob)
                }
                val w = textW(it)
                val p = if (it.info) tInfo else if (!it.enabled) tDis else if (f) tvF else tv
                // value paint: greyed with its row (parental options while the control is off), light grey on information rows
                val pv = if (it.info) tvvInfo else if (!it.enabled && it.row) tvvDis else if (f) tvvF else tvv
                if (it.value != null && p.measureText(it.label) > w) {
                    // two-line label with its value underneath
                    val l = wrapped(it.label, p, w.toInt())
                    val vh = dpf(18f)
                    val top = r.centerY() - (l.height + vh) / 2f
                    c.save(); c.translate(x, top); l.drawUpright(c); c.restore()
                    c.textAt(it.value, x, top + l.height + vh / 2f + dpf(2f), pv, w)
                } else if (it.value != null && !it.oneLine && tvv.measureText(it.value) > w) {
                    // value on two lines (long URLs)
                    val vl = wrapped(it.value, pv, w.toInt())
                    val lh = dpf(22f)
                    val top = r.centerY() - (lh + vl.height) / 2f
                    c.textAt(it.label, x, top + lh / 2f, p, w)
                    c.save(); c.translate(x, top + lh - dpf(0.5f)); vl.drawUpright(c); c.restore()
                } else if (it.value != null) {
                    c.textAt(it.label, x, r.top + r.height() * 0.361f, p, w)
                    c.textAt(it.value, x, r.top + r.height() * 0.681f, pv, w)
                } else if (p.measureText(it.label) <= w) c.textAt(it.label, x, r.centerY(), p, w)
                else {
                    val l = wrapped(it.label, p, w.toInt())
                    c.save(); c.translate(x, r.centerY() - l.height / 2f); l.drawUpright(c); c.restore()
                }
            }
        }
        list.onClick = { i ->
            val it = items[i]
            if (it.enabled && !it.info) {
                if (it.checked != null) Haptics.toggle(list, it.checked != true) else Haptics.tap(list)
                if (!it.keepOpen) close()
                it.action?.invoke()
                act.refreshPanels()
            }
        }
        panel.addView(content ?: list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (mobile) { root.addView(panel); relayout() }
        else root.addView(panel, FrameLayout.LayoutParams(panelW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        val first = items.indexOfFirst { it.enabled && !it.header && !it.info }.coerceAtLeast(0)
        if (initial >= 0) list.post { list.setFocus(initial, center = true) }
        else items.indexOfFirst { it.checked == true }.takeIf { it >= 0 }?.let { list.post { list.setFocus(it, center = true) } }
            ?: list.post { list.setFocus(first) }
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
        items = b()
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
        var h = dp(60) + list.padV + dpf(16.5f).toInt()
        for (i in items.indices) h += list.heightOf?.invoke(i) ?: list.rowH
        return h + (topView?.let { dp(80) } ?: 0)
    }

    /** Lays the sheet out for the way the device is held (also after a rotation). */
    fun relayout() {
        if (!mobile) return
        val lp = (panel.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(-1, -1)
        val rlp = root.layoutParams as? FrameLayout.LayoutParams
        val dv = dockView()
        val host = root.parent as? View
        if (dv != null && host != null && rlp != null) {
            dv.getLocationInWindow(loc); host.getLocationInWindow(loc2)
            // measured on the screen, where the pane already is on its side
            //noinspection RtlHardcoded
            rlp.gravity = Gravity.TOP or Gravity.LEFT
            rlp.width = dv.width; rlp.height = dv.height
            rlp.leftMargin = loc[0] - loc2[0] - host.paddingLeft; rlp.topMargin = loc[1] - loc2[1] - host.paddingTop
            root.layoutParams = rlp
            lp.width = -1; lp.height = -1; lp.gravity = Gravity.TOP
            panel.background = android.graphics.drawable.GradientDrawable().apply { setColor(BODY); cornerRadius = dpf(16f) }
            panel.clipToOutline = true
            panel.layoutParams = lp
            list.relayoutRows()
            return
        } else if (rlp != null && (rlp.width != -1 || rlp.height != -1)) {
            rlp.width = -1; rlp.height = -1; rlp.leftMargin = 0; rlp.topMargin = 0
            root.layoutParams = rlp
        }
        if (content != null) {
            panel.translationY = 0f
            grip.visibility = if (sheetBottom) View.VISIBLE else View.GONE
            val r = dpf(16f)
            if (sheetBottom) {
                // most of the height, the screen still showing above it
                lp.width = -1; lp.height = -1; lp.topMargin = (screenH() * 0.08f).toInt(); lp.gravity = Gravity.BOTTOM
                panel.background = android.graphics.drawable.GradientDrawable().apply { setColor(BODY); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            } else {
                // from the left (the side of the groups pane of a tablet held sideways), rounded on its open side
                lp.width = minOf(dp(400), (screenW() * 0.85f).toInt()); lp.height = -1; lp.topMargin = 0; lp.gravity = Gravity.START
                val rtl = act.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                panel.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(BODY); cornerRadii = if (rtl) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r) else floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                }
            }
            panel.clipToOutline = true
        } else if (dialog) {
            // tablets: as high as its rows, at most 85 % of the screen, in the middle
            lp.width = mobileW(); lp.height = contentH().coerceAtMost((screenH() * 0.85f).toInt()); lp.gravity = Gravity.CENTER
            panel.background = android.graphics.drawable.GradientDrawable().apply { setColor(BODY); cornerRadius = dpf(16f) }
            panel.clipToOutline = true
        } else if (sheetBottom && page) {
            lp.width = -1; lp.height = -1; lp.gravity = Gravity.BOTTOM
            panel.setBackgroundColor(BODY); panel.clipToOutline = false
        } else if (sheetBottom) {
            // as high as its rows, at most 88 % of the screen
            lp.width = -1; lp.height = contentH().coerceAtMost((screenH() * 0.88f).toInt()); lp.gravity = Gravity.BOTTOM
            panel.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(BODY); val r = dpf(16f); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            panel.clipToOutline = true
        } else {
            lp.width = mobileW(); lp.height = -1; lp.gravity = Gravity.END
            panel.setBackgroundColor(BODY); panel.clipToOutline = false
        }
        panel.layoutParams = lp
        list.relayoutRows()
    }

    fun show() {
        act.showPanel(this)
        // the scrim goes under the first panel that covers the screen (a docked page does not)
        root.background = if (!docked && act.panelsDockedOnly(this)) Scrim(act) else null
        if (mobile) relayout()
        if (content != null) root.requestApplyInsets()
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
        if (dy > panel.height * 0.25f || end > dp(1000) && dy > dp(8)) panel.animate().translationY(panel.height.toFloat()).setDuration(160).withEndAction { close() }.start()
        else panel.animate().translationY(0f).setDuration(160).start()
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
    private val p = android.graphics.Paint().apply { color = 0x99000000.toInt() }
    private val hole = android.graphics.Rect()
    private val path = android.graphics.Path()
    override fun draw(c: android.graphics.Canvas) {
        hole.setEmpty(); act.top?.takeIf { it.video == Screen.VIDEO_PREVIEW }?.scrimHole(hole)
        if (hole.isEmpty || act.playing == null) { c.drawRect(bounds, p); return }
        val r = com.thoxy.teluma.util.dpf(8f)
        path.rewind(); path.fillType = android.graphics.Path.FillType.EVEN_ODD
        path.addRect(android.graphics.RectF(bounds), android.graphics.Path.Direction.CW)
        path.addRoundRect(android.graphics.RectF(hole), r, r, android.graphics.Path.Direction.CW)
        c.drawPath(path, p)
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
