package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.RectF
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

// The categories of a section of the touch interface (docs/mobile.md). Playlists can have hundreds of groups, so never
// one chip per group: TV, Movies and Series show a bar of a few chips (their own entries, then the groups used last)
// and a button that opens the whole searchable list in a sheet; Sport shows the current category as a button that opens
// the list as a page; tablets held sideways keep the list as a pane at the left. Playlist names are folding headings
// (the folded playlists of the TV guide, App.prefs.foldedPlaylists); the rows are drawn, not views, so long lists stay
// light.

/** A row of the list: a category ([count] < 0: not shown) or the heading of a playlist ([pl]). */
class Category(val label: String, val count: Int = -1, val header: Boolean = false, val pl: Long = 0, val tag: Any? = null)

/** What a section gives its category list. */
interface CategorySource {
    /** every category in order, the pinned ones (Favourites, All...) first, then each playlist's under its heading */
    fun categories(): List<Category>
    fun isSelected(c: Category): Boolean
    fun pick(c: Category)
    /** long press on a category: its options (hide, lock, sort...) */
    fun options(c: Category) {}
    /** the group bar: the section's own entries (Favourites, All...), always at its start */
    fun pinned(c: Category): Boolean = false
    /** the group bar: the category among the recent ones (null: never kept there) */
    fun key(c: Category): String? = null
    /** the group bar: a glyph shown instead of the words (Favourites: the star), 0 = the words */
    fun icon(c: Category): Int = 0
}

/** The searchable list of the categories: a field on top, then the rows (headings fold their playlist). */
@SuppressLint("ViewConstructor")
class CategoryList(private val act: MainActivity, private val src: CategorySource) : LinearLayout(act) {
    private val field = EditText(act).apply {
        hint = act.getString(R.string.m_find_category)
        setSingleLine(); style(15f, M.TEXT); setHintTextColor(M.TEXT3)
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        background = M.round(M.RAISED, 24f)
        setPadding(dp(16), 0, dp(16), 0)
        setCompoundDrawablesRelativeWithIntrinsicBounds(act.getDrawable(R.drawable.ic_search)?.mutate()?.apply { setTint(M.TEXT3) }, null, null, null)
        compoundDrawablePadding = dp(10)
    }
    private val list = ListPane(act)
    private var all: List<Category> = emptyList()
    private var rows: List<Category> = emptyList()
    private var query = ""
    /** after a pick: the keyboard goes away */
    var onPicked: (() -> Unit)? = null
    /** the sheet it is shown in ([categorySheet]), null in a pane or a page */
    var sheet: SidePanel? = null
    /** shown in its sheet (still open) */
    val open get() = sheet?.let { act.panelOpen(it) } == true

    init {
        orientation = VERTICAL
        addView(field, LayoutParams(-1, dp(M.TOUCH)).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })
        addView(list, LayoutParams(-1, 0, 1f))
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim()?.lowercase().orEmpty(); filter(); list.setFocus(0) }
        })
        val tName = tp(15.5f, M.TEXT); val tSel = tp(15.5f, M.ON_SEL).apply { typeface = M.medium }; val tCount = tp(13f, M.TEXT3); val tCountSel = tp(13f, M.ON_SEL2)
        val tHead = tp(13.5f, T.ACCENT_LIGHT, true)
        val check = act.getDrawable(R.drawable.ic_check)?.mutate()
        val chevDown = act.getDrawable(R.drawable.ic_expand_more)?.mutate(); val chevRight = act.getDrawable(R.drawable.ic_chevron_right)?.mutate()
        list.rowH = dp(52); list.gap = dp(2); list.radius = dpf(26f); list.padH = dp(12)
        list.checkedPillColor = M.SEL
        list.heightOf = { i -> if (rows.getOrNull(i)?.header == true) dp(M.TOUCH) else list.rowH }
        list.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val row = rows[i]
            if (row.header) {
                c.textAt(row.label.uppercase(), r.left + dpf(12f), r.centerY(), tHead, r.width() - dpf(56f))
                if (query.isEmpty()) c.drawIcon(if (row.pl in App.prefs.foldedPlaylists) chevRight else chevDown, r.right - dpf(36f), r.centerY() - dpf(12f), dpf(24f), T.ACCENT_LIGHT)
            } else {
                val countW = if (row.count >= 0) dpf(56f) else 0f
                val on = i == list.checked
                val x = r.left + dpf(if (on) 46f else 18f)
                if (on) c.drawIcon(check, r.left + dpf(16f), r.centerY() - dpf(10f), dpf(20f), M.ON_SEL)
                c.textAt(row.label, x, r.centerY(), if (on) tSel else tName, r.right - x - dpf(18f) - countW)
                if (row.count >= 0) {
                    val t = row.count.toString()
                    c.textAt(t, r.right - dpf(18f) - tCount.measureText(t), r.centerY(), if (on) tCountSel else tCount, countW)
                }
            }
        }
        list.onClick = { i -> rows.getOrNull(i)?.let { tap(it) } }
        list.onLongClick = { i -> rows.getOrNull(i)?.takeIf { !it.header }?.let { src.options(it) } }
    }

    private fun tap(c: Category) {
        if (c.header) {
            if (query.isNotEmpty()) return
            val f = App.prefs.foldedPlaylists
            App.prefs.foldedPlaylists = if (c.pl in f) f - c.pl else f + c.pl
            filter()
            return
        }
        hideKeyboard()
        src.pick(c)
        onPicked?.invoke()
        mark()
    }

    // the sheet gives its focus to the rows, not to the field: the keyboard waits for a tap on the field
    override fun requestFocus(direction: Int, previouslyFocusedRect: android.graphics.Rect?): Boolean = list.requestFocus()

    fun hideKeyboard() {
        act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    /** the categories changed (playlist reloaded, a group hidden) or are shown again */
    fun refresh(center: Boolean = true) {
        all = src.categories()
        filter()
        if (center) list.checked.takeIf { it >= 0 }?.let { list.post { list.setFocus(it, center = true) } }
    }

    /** the current category changed outside the list */
    fun mark() { list.checked = rows.indexOfFirst { !it.header && src.isSelected(it) }; list.invalidate() }

    private fun filter() {
        val out = ArrayList<Category>()
        if (query.isEmpty()) {
            val folded = App.prefs.foldedPlaylists
            var hide = false
            for (c in all) {
                if (c.header) { hide = c.pl in folded; out += c } else if (!hide) out += c
            }
        } else {
            // the matches, under the heading of their playlist
            var head: Category? = null
            var headDone = false
            for (c in all) {
                if (c.header) { head = c; headDone = false; continue }
                if (c.label.lowercase().contains(query)) {
                    if (head != null && !headDone) { out += head; headDone = true }
                    out += c
                }
            }
        }
        rows = out
        list.count = out.size
        list.relayoutRows()
        mark()
    }
}

/** The groups used last in a section, most recent first: [MAX] per section and per set of playlists on. */
object RecentGroups {
    const val MAX = 6
    private fun pref(section: Int) = "m_rgroups${section}_" + Repo.active.keys.sorted().joinToString(".")
    fun get(section: Int): List<String> = App.prefs.sv(pref(section))?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
    fun add(section: Int, key: String?) {
        key ?: return
        val l = get(section)
        if (l.firstOrNull() == key) return
        App.prefs.setSv(pref(section), (listOf(key) + l.filter { it != key }).take(MAX).joinToString("\n"))
    }
}

/**
 * The group bar of TV, Movies and Series on phones and tablets held upright: a button fixed at the left that opens every
 * group in a sheet ([openAll]), then one row of chips that scrolls: the section's own entries, then the groups used last
 * (most recent first), filled with the playlist's first groups while fewer were used, so that a new user sees real
 * groups at once. The group in use is always there on the light pill; picked in the sheet, it comes first after the
 * section's entries. A chip switches the group in place; a long press does what it does in the list.
 */
@SuppressLint("ViewConstructor")
class GroupBar(private val act: MainActivity, private val src: CategorySource, private val section: Int, openAll: () -> Unit) : LinearLayout(act) {
    private val all = TextView(act).apply {
        style(14f, M.ON_TONAL); typeface = M.medium
        maxLines = 1; gravity = Gravity.CENTER
        setCompoundDrawablesRelativeWithIntrinsicBounds(act.getDrawable(R.drawable.ic_list)?.mutate()?.apply { setTint(M.ON_TONAL) }, null, null, null)
        setPadding(dp(12), 0, dp(12), 0)
        minWidth = dp(M.TOUCH)
        background = M.assist()
        contentDescription = act.getString(R.string.m_categories)
        tooltipText = contentDescription
        isClickable = true; isFocusable = true
        setOnClickListener { openAll() }
    }
    private val scroll = HorizontalScrollView(act).apply {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(32))
    }
    private val row = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(4), 0, dp(12), 0) }
    /** the chips in their order (what a swipe walks through) */
    var chips: List<Category> = emptyList(); private set
    private var groups = 0

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(all, LayoutParams(-2, dp(M.TOUCH)).apply { marginStart = dp(12); marginEnd = dp(4) })
        scroll.addView(row, ViewGroup.LayoutParams(-2, dp(M.TOUCH + 4)))
        addView(scroll, LayoutParams(0, -2, 1f))
    }

    override fun onMeasure(ws: Int, hs: Int) {
        // the number of groups beside the icon while the bar has room for it
        val roomy = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED || MeasureSpec.getSize(ws) >= dp(320)
        val t = if (roomy && groups > 0) groups.toString() else ""
        if (all.text.toString() != t) { all.text = t; all.compoundDrawablePadding = if (t.isEmpty()) 0 else dp(6) }
        super.onMeasure(ws, hs)
    }

    /** Builds the chips again from the categories of the section (they changed, or the group in use is not among them). */
    fun refresh() {
        val cats = src.categories()
        val pinned = ArrayList<Category>()
        val others = ArrayList<Category>()
        // with several playlists a group says which one it is from: the name of its heading, in smaller words
        val heading = HashMap<Category, String>()
        val several = cats.count { it.header } > 1
        var head: Category? = null
        for (c in cats) {
            if (c.header) { head = c; continue }
            if (src.pinned(c)) pinned += c
            else { others += c; if (several) head?.let { heading[c] = it.label } }
        }
        groups = others.size
        val byKey = HashMap<String, Category>()
        for (c in others) src.key(c)?.let { byKey.putIfAbsent(it, c) }
        val used = ArrayList(RecentGroups.get(section).mapNotNull { byKey[it] })
        val sel = cats.firstOrNull { !it.header && src.isSelected(it) }
        if (sel != null && !src.pinned(sel) && sel !in used) used.add(0, sel)
        // a new user (fewer groups used than places): the playlist's first groups, in its order
        for (c in others) { if (used.size >= RecentGroups.MAX) break; if (c !in used && src.key(c) != null) used += c }
        chips = pinned + used.take(RecentGroups.MAX)
        row.removeAllViews()
        for (c in chips) row.addView(chip(c, heading[c]), LinearLayout.LayoutParams(-2, dp(M.TOUCH)).apply { marginEnd = dp(8) })
        requestLayout()
        mark()
    }

    private fun chip(c: Category, from: String?) = TextView(act).apply {
        maxLines = 1; gravity = Gravity.CENTER
        style(14f, M.TEXT)
        tag = from
        val icon = src.icon(c)
        if (icon != 0) {
            // a glyph alone (the word stays for screen readers and the tooltip)
            setCompoundDrawablesRelativeWithIntrinsicBounds(act.getDrawable(icon)?.mutate(), null, null, null)
            setPadding(dp(14), 0, dp(14), 0)
            tooltipText = c.label
        } else {
            setPadding(dp(14), 0, dp(14), 0)
            text = label(c.label, from, false)
        }
        contentDescription = if (from != null) "${c.label}, $from" else c.label
        isClickable = true; isFocusable = true
        setOnClickListener { if (!src.isSelected(c)) { Haptics.pick(this); src.pick(c) } }
        setOnLongClickListener { src.options(c); true }
    }

    /** "News  Playlist" with the playlist's name smaller and dimmer, kept short */
    private fun label(name: String, from: String?, on: Boolean): CharSequence {
        if (from == null) return name
        val pl = if (from.length > 14) from.take(13).trimEnd() + "…" else from
        return android.text.SpannableString("$name  $pl").apply {
            val at = name.length + 2
            setSpan(android.text.style.RelativeSizeSpan(0.8f), at, length, 0)
            setSpan(android.text.style.ForegroundColorSpan(if (on) M.ON_SEL2 else M.TEXT3), at, length, 0)
        }
    }

    /** The group in use changed: its chip takes the pill (the chips are made again when it is not among them). */
    fun select() {
        if (chips.isNotEmpty() && chips.none { src.isSelected(it) }) { refresh(); return }
        mark()
    }

    private fun mark() {
        var at = -1
        chips.forEachIndexed { i, c ->
            val v = row.getChildAt(i) as? TextView ?: return@forEachIndexed
            val on = src.isSelected(c)
            if (on) at = i
            v.setTextColor(if (on) M.ON_SEL else M.TEXT)
            v.typeface = if (on) M.medium else android.graphics.Typeface.DEFAULT
            v.background = M.filter(on)
            v.isSelected = on
            // a chip that is a glyph alone keeps it
            if (src.icon(c) != 0) v.compoundDrawablesRelative[0]?.setTint(if (on) M.ON_SEL else M.TEXT) else v.check(act, on)
            (v.tag as? String)?.let { v.text = label(c.label, it, on) }
        }
        // the chip in use scrolled into view, clear of the faded ends
        if (at >= 0) post {
            val v = row.getChildAt(at) ?: return@post
            val fade = dp(32)
            if (v.left - fade < scroll.scrollX) scroll.smoothScrollTo((v.left - fade).coerceAtLeast(0), 0)
            else if (v.right + fade > scroll.scrollX + scroll.width) scroll.smoothScrollTo(v.right + fade - scroll.width, 0)
        }
    }

    /** The chip next to the one in use ([dir] 1: the next, -1: the previous), or null at the end of the bar. */
    fun neighbour(dir: Int): Category? {
        val i = chips.indexOfFirst { src.isSelected(it) }
        return if (i < 0) null else chips.getOrNull(i + dir)
    }
}

/**
 * Every group of a section ([CategoryList]: search, pinned ones, folding playlist headings, long press) as a sheet over
 * the screen: from the bottom on a phone held upright, from the left on a phone held sideways and a tablet held upright.
 * A group picked closes it.
 */
fun MainActivity.categorySheet(src: CategorySource): CategoryList {
    val list = CategoryList(this, src)
    val panel = SidePanel(this, getString(R.string.m_categories), emptyList(), content = list)
    list.onPicked = { panel.close() }
    panel.onClose = { list.hideKeyboard() }
    list.sheet = panel
    panel.show()
    list.refresh()
    return list
}

/**
 * The button that names the current category ("All channels  300 ▾") and opens the list as a page; held in a
 * frame so that it keeps its own width in a row.
 */
@SuppressLint("ViewConstructor")
class CategoryButton(private val act: MainActivity, open: () -> Unit) : FrameLayout(act) {
    private val pill = TextView(act).apply {
        style(15f, M.TEXT); typeface = M.medium
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(16), 0, dp(10), 0)
        setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, act.getDrawable(R.drawable.ic_expand_more)?.mutate()?.apply { setTint(M.TEXT) }, null)
        compoundDrawablePadding = dp(6)
        background = M.ripple(M.round(M.RAISED, 12f), 12f)
        isClickable = true; isFocusable = true
        setOnClickListener { open() }
    }

    init { addView(pill, LayoutParams(-2, dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) }) }

    fun set(label: String, count: Int = -1) {
        val t = if (count >= 0) "$label  ·  $count" else label
        pill.text = t
        pill.contentDescription = act.getString(R.string.m_categories) + ": " + t
    }
}

/**
 * The list of categories as a page of its own (phones, tablets held upright). It keeps the navigation of its section,
 * and a channel playing keeps playing in the mini player.
 */
class CategoryPicker(act: MainActivity, private val src: CategorySource, private val section: Int) : Screen(act) {
    override val navSection get() = section
    private val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(M.BG) }
    override val view: View get() = root
    private val list = CategoryList(act, src)

    init {
        root.addView(act.topBar(act.getString(R.string.m_categories), { list.hideKeyboard(); act.goBack() }), LinearLayout.LayoutParams(-1, -2))
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        list.onPicked = { if (act.top === this) act.goBack() }
        list.refresh()
    }

    override fun onHide() { list.hideKeyboard() }
}
