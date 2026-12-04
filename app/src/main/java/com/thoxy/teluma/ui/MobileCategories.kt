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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

// The categories of a section of the touch interface (docs/mobile.md): playlists can have hundreds of groups, so no row
// of chips. Phones and tablets held upright show the current category as a button that opens the searchable list as a
// page; tablets held sideways keep the list as a pane at the left. Playlist names are folding headings (the folded
// playlists of the TV guide, App.prefs.foldedPlaylists); the rows are drawn, not views, so long lists stay light.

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

    init {
        orientation = VERTICAL
        addView(field, LayoutParams(-1, dp(M.TOUCH)).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })
        addView(list, LayoutParams(-1, 0, 1f))
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim()?.lowercase().orEmpty(); filter(); list.setFocus(0) }
        })
        val tName = tp(15.5f, M.TEXT); val tSel = tp(15.5f, M.TEXT, true); val tCount = tp(13f, M.TEXT3)
        val tHead = tp(13.5f, T.ACCENT_LIGHT, true)
        val chevDown = act.getDrawable(R.drawable.ic_expand_more)?.mutate(); val chevRight = act.getDrawable(R.drawable.ic_chevron_right)?.mutate()
        list.rowH = dp(52); list.gap = dp(2); list.radius = dpf(10f)
        list.checkedPillColor = M.RAISED
        list.heightOf = { i -> if (rows.getOrNull(i)?.header == true) dp(M.TOUCH) else list.rowH }
        list.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val row = rows[i]
            if (row.header) {
                c.textAt(row.label.uppercase(), r.left + dpf(12f), r.centerY(), tHead, r.width() - dpf(56f))
                if (query.isEmpty()) c.drawIcon(if (row.pl in App.prefs.foldedPlaylists) chevRight else chevDown, r.right - dpf(36f), r.centerY() - dpf(12f), dpf(24f), T.ACCENT_LIGHT)
            } else {
                val countW = if (row.count >= 0) dpf(56f) else 0f
                c.textAt(row.label, r.left + dpf(14f), r.centerY(), if (i == list.checked) tSel else tName, r.width() - dpf(28f) - countW)
                if (row.count >= 0) {
                    val t = row.count.toString()
                    c.textAt(t, r.right - dpf(14f) - tCount.measureText(t), r.centerY(), tCount, countW)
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
        setPadding(dp(16), 0, dp(10), 0)
        setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, act.getDrawable(R.drawable.ic_expand_more)?.mutate()?.apply { setTint(M.TEXT) }, null)
        compoundDrawablePadding = dp(6)
        background = M.ripple(M.round(M.RAISED, 20f), 20f)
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
