package com.thoxy.teluma.ui

import android.content.ClipboardManager
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.upright
import com.thoxy.teluma.util.visible

/**
 * Add-a-playlist assistant in guided steps: icon and title on the left, rows in the middle, buttons on the right.
 * Type -> account or link -> download and summary (channels, movies, series) with the name -> (M3U: guide address) -> apply.
 *
 * Geometry measured on the reference at 1920x1080 (density 2), a leanback guided step:
 * left panel 470 dp #232629 with a 128 dp icon and a 36 dp light title on a 198 dp column, both on the 40 % keyline;
 * rows 297.5 x 44 dp every 52 dp from x = 490 dp, label Roboto Condensed 14 dp, value 12.15 dp (row 62.5 dp), field being
 * edited underlined under its label (row 83.5 dp); the focused row never moves (its label sits on the keyline), the list scrolls;
 * 1 dp divider at 807.5 dp, then the buttons, 112 x 44 dp from x = 827.5 dp.
 *
 * With [onGroup] it is the "Create group" assistant of the reference instead: the parent playlist (all of them or the
 * current one), then the name of the group, "Apply" / "Previous".
 */
/**
 * Copy mode of the guide, Right: the groups the selected channels go to (several can be ticked), under the name of their
 * playlist; "Copy" / "Move" stay dimmed until one is ticked, "Create group" adds a group to the list (ticked).
 */
class CopyTargets(val playlist: String, val groups: List<Pair<String, String>>, val copy: (List<String>) -> Unit, val move: (List<String>) -> Unit,
                  val create: (then: (key: String, label: String) -> Unit) -> Unit)

/**
 * Confirmation of the reference in a guided step (Settings > Playlists > Delete playlist): warning icon, question and
 * message on a wider left panel, the action then "Cancel" on the right, the action focused.
 */
class GuidedConfirm(val title: String, val message: String, val yes: String, val ok: () -> Unit)

class WizardScreen(act: MainActivity, private val first: Boolean, private val onGroup: ((allPlaylists: Boolean, name: String) -> Unit)? = null,
                   private val copyTargets: CopyTargets? = null, private val onAdded: ((Playlist) -> Unit)? = null,
                   private val confirm: GuidedConfirm? = null,
                   /** Jellyfin: sign this account in again (Settings), or finish a Quick Connect started from a phone */
                   private val jfRelogin: Playlist? = null, private val jfQuickStart: JellyfinSync.QuickStart? = null,
                   /** Settings > General > Restore: the "Backup file" step instead; gets the file chosen and how to close the steps */
                   private val onRestore: ((source: String, close: () -> Unit) -> Unit)? = null) : Screen(act) {
    /**
     * [value] of an ACTION row is its grey description under the label. Touch interface only ([WizardTouch]): [icon] and
     * [desc] of a choice card, [uri] and [hint] of a field, [error] under it, [add] the button that adds the playlist.
     */
    internal class Row(var label: String, var value: String = "", val kind: Int = TEXT, var checked: Boolean = true,
                      val password: Boolean = false, var enabled: Boolean = true, val next: Boolean = false,
                      val icon: Int = 0, val desc: String = "", val uri: Boolean = false, val hint: String = "", val add: Boolean = false,
                      val action: (() -> Unit)? = null) {
        var error = ""
        companion object { const val TEXT = 0; const val CHECK = 1; const val ACTION = 2; const val HEADER = 3; const val RADIO = 4 }
    }

    private val icon = ImageView(act)
    private val title = TextView(act)
    private val subtitle = TextView(act)
    private val texts = LinearLayout(act)
    private val panel = View(act)
    private val divider = View(act)
    private val fields = ListPane(act)
    private val actions = ListPane(act)
    private val editor = EditText(act)
    private var rows: List<Row> = emptyList()
    private var acts: List<Row> = emptyList()
    private var editing: Row? = null

    /** Columns placed from the size of the screen; the focus never leaves the two lists. */
    private val root = object : FrameLayout(act) {
        override fun onMeasure(wSpec: Int, hSpec: Int) {
            place(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec))
            super.onMeasure(wSpec, hSpec)
        }
        override fun focusSearch(focused: View?, direction: Int): View? = focused
    }
    override val view: View get() = root

    // collected values
    private var type = Playlist.TYPE_M3U
    private val server = Row("", uri = true, hint = "http://example.com:8080")
    private val user = Row("")
    private val pass = Row("", password = true)
    private val m3uUrl = Row("", uri = true, hint = "https://example.com/playlist.m3u")
    private val m3uFile: Row = Row("", kind = Row.ACTION, icon = R.drawable.ic_folder) { pickLocal() }
    /** content:// address of the local playlist ([m3uFile] shows its name) */
    private var localUri = ""
    private val epgUrl = Row("", uri = true, hint = "https://example.com/epg.xml.gz")
    /** Settings > General > Restore: address of the backup file */
    private val backupUrl = Row("", uri = true, hint = "https://")
    private val live = Row("", kind = Row.CHECK)
    private val vod = Row("", kind = Row.CHECK)
    // M3U, step of the name: a TV playlist (channels and movies) or a VOD playlist (every entry a movie)
    private val tvList = Row("", kind = Row.RADIO, checked = true)
    private val vodList = Row("", kind = Row.RADIO, checked = false)
    private var counts = Triple(0, 0, 0)
    // Stalker portal: the address of the box, then what only some portals ask for
    private val mac = Row("", hint = "00:1A:79:00:00:00", value = App.prefs.sv("stalker_mac") ?: Stalker.randomMac().also { App.prefs.setSv("stalker_mac", it) })
    private val stLogin = Row("")
    private val stPass = Row("", password = true)
    private val deviceId = Row("")
    private val deviceId2 = Row("")
    private val serial = Row("")
    /** the account's simultaneous connections, when the user knows them (empty: what the provider says, else 1; 0: no limit) */
    private val conns = Row("", hint = act.getString(R.string.conn_hint))
    private fun connsRow() = conns.relabel("${s(R.string.link_max_conn)} (${s(R.string.optional)})")
    private val name = Row("")
    private var pending: Playlist? = null
    private var step = 0
    private val groupName = Row("")
    private var allPlaylists = false
    /** copy mode: the groups that can be ticked (key, row) */
    private val copyRows = ArrayList<Pair<String, Row>>()
    /** Teluma addition: the playlist can come from a phone instead (QR code under the title of the first step, see PhoneSetup) */
    private val phoneQr = PhoneQr(act, wizard = true, qrSize = dp(150))
    // Jellyfin (Teluma addition): server found on the network or typed, Quick Connect or password, libraries
    private val jfAddress = Row("", uri = true, hint = "192.168.1.10:8096")
    private val jfUser = Row("")
    private val jfPass = Row("", password = true)
    private var jfServer = ""
    private var jfServerName = ""
    private var jfDeviceId = Jellyfin.newDeviceId()
    private var jfAccount: Jellyfin.Account? = null
    private var jfLibs: List<Pair<Jellyfin.Library, Row>> = emptyList()
    private val jfFound = LinkedHashMap<String, Jellyfin.Companion.Found>()
    private var jfSearching = false
    /** cancels the discovery rounds and the Quick Connect polling of a step that was left */
    private var jfGen = 0
    /** the Quick Connect code, big, in the column of the rows */
    private val jfCode = TextView(act)
    private val tDesc = tp(12.15f, VALUE)
    private val descs = HashMap<String, android.text.StaticLayout>()
    /** a description wrapped to the row (lines 14 dp apart) */
    private fun descLayout(t: String) = descs.getOrPut(t) {
        val w = (dpf(297.5f) - dpf(28f)).toInt()
        android.text.StaticLayout.Builder.obtain(t, 0, t.length, tDesc, w).setLineSpacing(dpf(13.5f) - tDesc.fontSpacing, 1f).setIncludePad(false).build()
    }


    /** the logo at the foot of the TV assistant */
    private var tvLogo: LogoMark? = null
    /** the touch interface's assistant (null on TV) */
    private val touch: WizardTouch? = if (act.isTv) null else WizardTouch(act, back = { touchBack() }, tapRow = { onRow(it) },
        tapAction = { touchAction(it) }, edited = { r, t -> touchEdited(r, t) })
    /** the playlist is being applied (its first load): the logo keeps looping */
    private var applying = false
    /** the step shows an error (failed download, Jellyfin error) */
    private var errorStep = false
    /** place in the flow of the last step that had one (a Jellyfin wait keeps it) */
    private var lastPos = 0

    init {
        root.setBackgroundColor(BG)
        panel.setBackgroundColor(PANEL)
        root.addView(panel, FrameLayout.LayoutParams(0, -1))
        icon.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        root.addView(icon, FrameLayout.LayoutParams(dp(128), dp(128)).apply { marginStart = dp(56) })
        texts.orientation = LinearLayout.VERTICAL
        title.style(36f, 0xFFF1F1F1.toInt()).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, dp(4))
        }
        subtitle.style(14f, 0xFF919394.toInt()); subtitle.setLineSpacing(dpf(3f), 1f)
        texts.addView(title, LinearLayout.LayoutParams(-1, -2)); texts.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        root.addView(texts, FrameLayout.LayoutParams(dp(198), -2).apply { marginStart = dp(208) })
        if (act.isTv && onGroup == null && copyTargets == null && onRestore == null) texts.addView(phoneQr, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })
        phoneQr.onPhoneBusy = { busy, applied -> phoneBusy(busy, applied) }
        phoneQr.onPhoneChecked = { phoneChecked(it) }
        root.addView(fields, FrameLayout.LayoutParams(0, -1))
        divider.setBackgroundColor(0xFF222527.toInt())
        root.addView(divider, FrameLayout.LayoutParams(dp(1), -1))
        root.addView(actions, FrameLayout.LayoutParams(dp(112), -1))
        jfCode.style(64f, 0xFFFFFFFF.toInt()).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); letterSpacing = 0.12f; visibility = View.GONE }
        root.addView(jfCode, FrameLayout.LayoutParams(0, -2))
        // ours: the app's logo at the foot of the left panel of the add-a-playlist assistant (the step icons stay the reference's),
        // its grid on the icons' left edge, 40 dp over the bottom; it lights up as everywhere each time it shows
        // while a playlist loads it loops (LogoMark)
        if (onGroup == null && copyTargets == null && onRestore == null && act.isTv) root.addView(LogoMark(act).also { tvLogo = it },
            FrameLayout.LayoutParams(dp(72), dp(72), android.view.Gravity.BOTTOM or android.view.Gravity.START).apply { marginStart = dp(34); bottomMargin = dp(18) })

        val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        editor.apply {
            setSingleLine(); style(14f, 0xFF5D5F61.toInt()); typeface = condensed
            imeOptions = EditorInfo.IME_ACTION_NEXT
            background = Underline(); setPadding(dp(4), dp(8), dp(4), 0); gravity = android.view.Gravity.TOP or android.view.Gravity.START
            if (Build.VERSION.SDK_INT >= 29) textCursorDrawable = GradientDrawable().apply { setColor(0xFF49706E.toInt()); setSize(dp(2), 0) }
            visibility = View.GONE
            // a hardware Enter reaches this listener twice (key down, then key up): only the first one moves on
            setOnEditorActionListener { _, _, e -> if (e == null || e.action == KeyEvent.ACTION_DOWN) commitEdit(next = true); true }
            // once Back has put the keyboard away the field keeps the focus (its cursor shows it) and the arrows act as on
            // the reference: Up / Down close it on the row above / below (Up on the first row stays in it), Right at the
            // end of the text closes it on the buttons, Left and Right otherwise move the cursor
            setOnKeyListener { _, pressed, e ->
                // the field has the key really pressed; the buttons are on the left in a right-to-left interface, where an
                // address in Latin letters starts
                val k = Rtl.key(pressed)
                val against = Rtl.on && !Rtl.reads(text)
                val atStart = selectionStart == 0 && selectionEnd == 0
                val atEnd = selectionStart == text.length && selectionEnd == text.length
                when {
                    k == KeyEvent.KEYCODE_BACK -> { if (e.action == KeyEvent.ACTION_UP) commitEdit(next = false); e.action == KeyEvent.ACTION_UP }
                    e.action != KeyEvent.ACTION_DOWN -> false
                    k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_UP -> {
                        val d = if (k == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                        var n = (editing?.let { rows.indexOf(it) } ?: -1) + d
                        while (n in rows.indices && rows[n].kind == Row.HEADER) n += d
                        if (editing != null && n in rows.indices) { commitEdit(next = false); fields.setFocus(n); fields.requestFocus() }
                        true
                    }
                    k == KeyEvent.KEYCODE_DPAD_RIGHT && (if (against) atStart else atEnd) -> {
                        if (acts.isNotEmpty()) { commitEdit(next = false); actions.requestFocus() }
                        true
                    }
                    k == KeyEvent.KEYCODE_DPAD_LEFT && (if (against) atEnd else atStart) -> true
                    else -> false
                }
            }
        }
        root.addView(editor, FrameLayout.LayoutParams(0, dpf(37.5f).toInt()))
        // phones and tablets: a form of their own on the same steps (WizardTouch)
        touch?.let { root.removeAllViews(); root.addView(it.view, FrameLayout.LayoutParams(-1, -1)) }

        val tL = tp(14f, 0xFFFFFFFF.toInt()).apply { typeface = condensed }
        val tV = tp(12.15f, VALUE).apply { typeface = condensed }
        tDesc.typeface = condensed
        val box = fill(0); val boxLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1f) }
        val icCheck = act.getDrawable(R.drawable.ic_check)
        for (l in listOf(fields, actions)) {
            l.rowH = dp(44); l.gap = dp(8); l.padH = 0; l.padV = 0; l.radius = dpf(6f)
            l.focusPillColor = PILL; l.pageKeys = false
        }
        fun descLines(r: Row) = if (r.kind == Row.ACTION && r.value.isNotEmpty()) descLayout(r.value).lineCount else 0
        fields.heightOf = { i -> val r = rows[i]; dpf(when {
            r === editing -> 83.5f
            descLines(r) > 1 -> 62.5f + 14f * (descLines(r) - 1)
            r.kind != Row.CHECK && r.kind != Row.RADIO && r.value.isNotEmpty() && r.label.isNotEmpty() -> 62.5f
            else -> 44f }).toInt() }
        fields.binder = binder@{ c: Canvas, i: Int, r: RectF, f: Boolean ->
            val row = rows[i]
            val rt = r.top
            var x = r.left + dpf(14f)
            if (row.kind == Row.HEADER) { tL.color = HEADER_BLUE; c.line(row.label, x, rt + dpf(27f), tL, r.right - x - dpf(14f)); return@binder }
            val color = labelColor(row.enabled, f)
            if (row.kind == Row.RADIO) {
                // radio button of the reference: 6.5 dp ring (1.75 dp stroke), 3.25 dp dot when chosen, in a 20 dp slot
                // the reference keeps the button itself white when its row is greyed (error step)
                val rc = labelColor(true, f)
                val cx = x + dpf(7.5f); val cy = rt + dpf(22f)
                boxLine.color = rc; boxLine.strokeWidth = dpf(1.75f)
                c.drawCircle(cx, cy, dpf(5.75f), boxLine)
                boxLine.strokeWidth = dpf(1f)
                if (row.checked) { box.color = rc; c.drawCircle(cx, cy, dpf(3.25f), box) }
                x += dpf(20f)
            } else if (row.kind == Row.CHECK) {
                // 9 dp box in a 16 dp slot, like the system check box
                val l = x + dpf(3.5f); val t = rt + dpf(17.5f)
                if (row.checked) {
                    box.color = color
                    c.drawRoundRect(l, t, l + dpf(9f), t + dpf(9f), dpf(1f), dpf(1f), box)
                    c.drawIcon(icCheck, l + dpf(0.5f), t + dpf(0.5f), dpf(8f), if (f) PILL else BG)
                } else {
                    boxLine.color = color
                    c.drawRoundRect(l + dpf(0.5f), t + dpf(0.5f), l + dpf(8.5f), t + dpf(8.5f), dpf(1f), dpf(1f), boxLine)
                }
                x += dpf(20f)
            }
            tL.color = color
            // a field without a label (the name of a new group) shows its value in its place
            c.line(if (row.label.isEmpty() && row !== editing) row.value else row.label, x, rt + dpf(27f), tL, r.right - x - dpf(14f))
            if (row.kind == Row.ACTION && row.value.isNotEmpty()) {
                // description of an action, on as many lines as it needs
                val l = descLayout(row.value)
                tDesc.color = if (!row.enabled) DIM else if (f) VALUE_FOCUS else VALUE
                c.save(); c.translate(x, rt + dpf(46f) - l.getLineBaseline(0)); l.drawUpright(c); c.restore()
            } else if (row.kind != Row.CHECK && row.kind != Row.RADIO && row.value.isNotEmpty() && row !== editing && row.label.isNotEmpty()) {
                tV.color = if (f) VALUE_FOCUS else VALUE
                c.line(row.value, x, rt + dpf(46f), tV, r.right - x - dpf(14f))
            }
        }
        fields.focusable = { i -> rows.getOrNull(i)?.kind != Row.HEADER }
        fields.onClick = { i -> rows[i].takeIf { it.enabled }?.let { onRow(it) } }
        fields.onRight = { if (acts.isNotEmpty()) actions.requestFocus(); true }
        fields.onLeft = { true }

        val arrow = Path(); val arrowPaint = fill(0)
        // a label too long for the column takes two lines, the row 16.5 dp taller (the reference's "Create group")
        fun twoLines(a: Row) = !a.next && confirm == null && tL.measureText(a.label) > dp(112) - dpf(28f)
        actions.heightOf = { i -> dpf((acts.getOrNull(i)?.let { if (twoLines(it)) 60.5f else 44f } ?: 44f)).toInt() }
        actions.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val a = acts[i]
            val rt = r.top
            tL.color = labelColor(a.enabled, f)
            val w = r.width() - dpf(if (a.next) 40f else 28f)
            if (twoLines(a)) {
                var n = tL.breakText(a.label, true, w, null)
                a.label.lastIndexOf(' ', n).takeIf { it > 0 }?.let { n = it }
                c.line(a.label.substring(0, n).trimEnd(), r.left + dpf(14f), rt + dpf(27f), tL, w)
                c.line(a.label.substring(n).trimStart(), r.left + dpf(14f), rt + dpf(43.5f), tL, w)
            } else c.line(a.label, r.left + dpf(14f), rt + dpf(27f), tL, w)
            if (a.next) {
                // small triangle: 6 x 11.6 dp, 22.5 dp from the right edge (measured on the reference)
                val l = r.left + dpf(89.5f); val t = rt + dpf(15.6f)
                arrow.rewind(); arrow.moveTo(l, t); arrow.lineTo(l + dpf(6f), t + dpf(5.8f)); arrow.lineTo(l, t + dpf(11.6f)); arrow.close()
                arrowPaint.color = if (f) labelColor(a.enabled, true) else if (a.enabled) 0xFFE7E7E8.toInt() else 0xFF7D7E80.toInt()
                c.drawPath(arrow, arrowPaint)
            }
        }
        actions.onClick = { i -> acts[i].takeIf { it.enabled }?.action?.invoke() }
        actions.onLeft = { if (rows.isNotEmpty()) fields.requestFocus(); true }
        actions.onRight = { true }
        if (onRestore != null) showRestore() else if (confirm != null) showConfirm() else if (copyTargets != null) showCopyTargets() else if (onGroup != null) showGroupParent()
        else if (jfRelogin != null || jfQuickStart != null) jfStart() else showType()
    }

    private fun labelColor(enabled: Boolean, focused: Boolean) =
        if (enabled) (if (focused) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()) else if (focused) 0xFFA7A9AA.toInt() else DIM

    /** One line of text on its baseline, cut with an ellipsis. */
    private fun Canvas.line(text: String, x: Float, baseline: Float, p: TextPaint, maxW: Float) {
        if (text.isEmpty() || maxW <= 0) return
        val w = p.measureText(text)
        val t = if (w > maxW) TextUtils.ellipsize(text, p, maxW, TextUtils.TruncateAt.END) else text
        upright(x, x + if (w > maxW) p.measureText(t, 0, t.length) else w) { drawText(t, 0, t.length, x, baseline, p) }
    }

    /** Thin line under the field being edited. */
    private class Underline : Drawable() {
        private val p = fill(0xFF666769.toInt())
        override fun draw(c: Canvas) { val b = bounds; c.drawRect(b.left + dpf(4f), b.top + dpf(28.5f), b.right - dpf(4f), b.top + dpf(29.5f), p) }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun place(w: Int, h: Int) {
        if (!act.isTv) return
        val key = (h * 0.4f).toInt()
        // while the screen is measured: the margins are read at once, on the side of the layout direction
        fun View.at(x: Int, width: Int) {
            (layoutParams as FrameLayout.LayoutParams).let { it.marginStart = x; it.width = width; it.resolveLayoutDirection(root.layoutDirection) }
        }
        val phone = act.isPhone
        if (confirm != null && !phone) {
            // no rows: a 592 dp guidance panel (320 dp text column), the buttons 328 dp wide from 612 dp
            panel.at(0, dp(592)); fields.at(0, 0); divider.visible(false); actions.at(dp(612), dp(328))
            (icon.layoutParams as FrameLayout.LayoutParams).topMargin = key - dp(64)
            texts.at(dp(208), dp(320)); (texts.layoutParams as FrameLayout.LayoutParams).topMargin = key - dpf(42.5f).toInt()
            actions.anchor = key - dp(27)
            return
        }
        val actionsW = dp(112)
        val actionsX = if (phone) w - actionsW - dp(16) else dpf(827.5f).toInt()
        val dividerX = if (phone) actionsX - dp(16) else dpf(807.5f).toInt()
        val fieldsX = if (phone) dp(16) else dp(490)
        val fieldsW = if (phone) dividerX - dp(32) else dpf(297.5f).toInt()
        panel.at(0, if (phone) 0 else dp(470))
        icon.visible(!phone); texts.visible(!phone)
        (icon.layoutParams as FrameLayout.LayoutParams).topMargin = key - dp(64)
        (texts.layoutParams as FrameLayout.LayoutParams).topMargin = key - dpf(42.5f).toInt()
        fields.at(fieldsX, fieldsW); divider.at(dividerX, dp(1)); actions.at(actionsX, actionsW)
        val anchor = key - dp(27)
        fields.anchor = anchor; actions.anchor = anchor
        editor.at(fieldsX + dp(14), fieldsW - dp(28))
        jfCode.at(fieldsX + dp(14), fieldsW - dp(28)); (jfCode.layoutParams as FrameLayout.LayoutParams).topMargin = key - dp(48)
        (editor.layoutParams as FrameLayout.LayoutParams).topMargin = anchor + dp(33)
    }

    // ---- steps

    /**
     * Teluma addition for long translations: the title column is narrow (36 sp, 2 lines), so a title with a word wider
     * than the column (Gruppenname, подключение) or needing a third line is set a little smaller, never below 26 sp,
     * instead of being cut inside a word. English titles keep the reference size.
     */
    private fun fitTitle() {
        val w = dp(198)
        val paint = android.text.TextPaint(title.paint)
        val text = title.text.toString()
        var size = 36f
        while (size > 26f) {
            paint.textSize = dpf(size) * com.thoxy.teluma.util.textScale
            val wordsFit = text.split(' ').all { paint.measureText(it) <= w }
            val lines = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, w).build().lineCount
            if (wordsFit && lines <= 2) break
            size -= 2f
        }
        title.style(size, 0xFFF1F1F1.toInt())
    }

    private fun setStep(iconRes: Int, t: String, sub: String, r: List<Row>, a: List<Row>, focusActions: Boolean = false, focusRow: Int = 0) {
        settingStep = true
        errorStep = step == FAILED || iconRes == R.drawable.ic_warning && step != CONFIRM
        for (x in r) x.error = ""
        icon.setImageResource(iconRes)
        title.text = t; fitTitle(); subtitle.text = sub
        subtitle.visible(sub.isNotEmpty())
        phoneQr.visible(step == TYPE && act.isTv)
        jfCode.visible(step == JF_QUICK)
        rows = r; acts = a
        fields.count = r.size; actions.count = a.size
        fields.relayoutRows()
        fields.setFocus(focusRow); actions.setFocus(0)
        refreshActions()
        (if (focusActions || r.isEmpty()) actions else fields).requestFocus()
        settingStep = false
        tvLogo?.loading = loadingNow()
        touch?.show(touchStep())
    }

    private fun refreshActions() {
        if (step in FORMS) acts.firstOrNull()?.let { it.enabled = canNext() }
        if (step == COPY_TARGETS) copyRows.any { it.second.checked }.let { on -> acts.getOrNull(0)?.enabled = on; acts.getOrNull(1)?.enabled = on }
        fields.relayoutRows(); actions.invalidate()
        if (!settingStep) touch?.update(touchStep())
    }

    private fun canNext(): Boolean = when (step) {
        GROUP_NAME -> groupName.value.isNotBlank()
        RESTORE -> backupUrl.value.isNotBlank()
        XTREAM -> server.value.isNotBlank() && user.value.isNotBlank() && pass.value.isNotBlank() && (live.checked || vod.checked)
        M3U -> m3uUrl.value.isNotBlank() || localUri.isNotEmpty()
        STALKER -> server.value.isNotBlank() && mac.value.isNotBlank() && (live.checked || vod.checked)
        JF_ADDRESS -> jfAddress.value.isNotBlank()
        JF_PASSWORD -> jfUser.value.isNotBlank()
        JF_LIBS -> jfLibs.any { it.second.checked }
        else -> true
    }

    private fun s(id: Int) = act.getString(id)

    private fun showType() {
        step = TYPE
        setStep(R.drawable.ic_playlist_add, s(R.string.wz_type), "", listOf(
            Row(s(R.string.wz_m3u), kind = Row.ACTION, icon = R.drawable.ic_link, desc = s(R.string.wz_m3u_desc)) { type = Playlist.TYPE_M3U; showM3u() },
            Row(s(R.string.xtream), kind = Row.ACTION, icon = R.drawable.ic_login, desc = s(R.string.wz_xtream_desc)) { type = Playlist.TYPE_XTREAM; showXtream() },
            Row(s(R.string.stalker), kind = Row.ACTION, icon = R.drawable.ic_tv, desc = s(R.string.wz_stalker_desc)) { type = Playlist.TYPE_STALKER; showStalker() },
            // Teluma addition
            Row(s(R.string.jellyfin), kind = Row.ACTION, icon = R.drawable.ic_movie, desc = s(R.string.wz_jellyfin_desc)) { type = Playlist.TYPE_JELLYFIN; showJfServers() },
        ), listOf(Row(s(android.R.string.cancel), kind = Row.ACTION) { act.pop() }),
            focusRow = when (type) { Playlist.TYPE_XTREAM -> 1; Playlist.TYPE_STALKER -> 2; Playlist.TYPE_JELLYFIN -> 3; else -> 0 })
    }

    private fun showConfirm() {
        val c = confirm ?: return
        step = CONFIRM
        setStep(R.drawable.ic_warning, c.title, c.message, emptyList(), listOf(
            Row(c.yes, kind = Row.ACTION) { act.pop(); c.ok() },
            Row(s(android.R.string.cancel), kind = Row.ACTION) { act.pop() },
        ), focusActions = true)
    }

    /** The reference's "Backup file" step: an address typed or pasted (Apply), or a local backup chosen in the file picker. */
    private fun showRestore() {
        step = RESTORE
        val done = onRestore ?: return
        setStep(R.drawable.ic_restore_page, s(R.string.rs_file), s(R.string.rs_file_desc), listOf(
            backupUrl.relabel(s(R.string.wz_enter_url)),
            Row(s(R.string.wz_paste), kind = Row.ACTION, icon = R.drawable.ic_paste) { paste(backupUrl) },
            Row(s(R.string.rs_local), kind = Row.ACTION, icon = R.drawable.ic_folder) {
                act.withAllFiles {
                    act.push(FilePickerScreen(act, FilePickerScreen.RESTORE, onPick = { f -> done(f) { act.pop(); act.pop() } },
                        onSystem = { act.pickFile(Picked.RESTORE) { uri -> done(uri) { act.pop(); act.pop() } } }))
                }
            },
        ), listOf(
            Row(s(R.string.wz_apply), kind = Row.ACTION) { done(backupUrl.value.trim()) { act.pop() } },
            Row(s(android.R.string.cancel), kind = Row.ACTION) { act.pop() },
        ), focusRow = 2)
    }

    private fun showGroupParent() {
        step = GROUP_PARENT
        val current = Repo.playlist?.name.orEmpty()
        setStep(R.drawable.ic_playlist_check, s(R.string.g_parent_playlist), "", listOf(
            Row(s(R.string.g_all_playlists), kind = Row.ACTION, icon = R.drawable.ic_list) { allPlaylists = true; showGroupName() },
            Row(current, kind = Row.ACTION, icon = R.drawable.ic_playlist_check) { allPlaylists = false; showGroupName() },
        ), listOf(Row(s(android.R.string.cancel), kind = Row.ACTION) { act.pop() }), focusRow = 0)
    }

    private fun showCopyTargets() {
        step = COPY_TARGETS
        val ct = copyTargets ?: return
        if (copyRows.isEmpty()) for ((k, l) in ct.groups) copyRows += k to Row(l, kind = Row.CHECK, checked = false)
        fun picked() = copyRows.filter { it.second.checked }.map { it.first }
        val header = Row(ct.playlist, kind = Row.HEADER)
        val focus = fields.focus.takeIf { step == COPY_TARGETS && it > 0 } ?: 1
        setStep(R.drawable.ic_copy, s(R.string.g_select_groups), "", listOf(header) + copyRows.map { it.second }, listOf(
            Row(s(R.string.g_copy_verb), kind = Row.ACTION) { act.pop(); ct.copy(picked()) },
            Row(s(R.string.g_move), kind = Row.ACTION) { act.pop(); ct.move(picked()) },
            Row(s(R.string.g_create_group), kind = Row.ACTION) { ct.create { k, l -> copyRows += k to Row(l, kind = Row.CHECK, checked = true); showCopyTargets() } },
            Row(s(android.R.string.cancel), kind = Row.ACTION) { act.pop() },
        ), focusRow = focus.coerceAtMost(copyRows.size))
    }

    private fun showGroupName() {
        step = GROUP_NAME
        val parent = if (allPlaylists) s(R.string.g_all_playlists) else Repo.playlist?.name.orEmpty()
        setStep(R.drawable.ic_edit_square, s(R.string.g_group_name), s(R.string.g_parent_playlist) + ": " + parent, listOf(groupName), listOf(
            Row(s(R.string.g_apply), kind = Row.ACTION) { val n = groupName.value.trim(); act.pop(); onGroup?.invoke(allPlaylists, n) },
            Row(s(R.string.wz_back), kind = Row.ACTION) { showGroupParent() },
        ))
    }

    private fun nextBack(next: () -> Unit, back: () -> Unit) = listOf(
        Row(s(R.string.wz_next), kind = Row.ACTION, next = true) { next() },
        Row(s(R.string.wz_back), kind = Row.ACTION) { back() },
    )

    private fun showXtream() {
        step = XTREAM
        setStep(R.drawable.ic_login, s(R.string.xtream), "", listOf(
            server.relabel(s(R.string.wz_server)), user.relabel(s(R.string.username)), pass.relabel(s(R.string.password)),
            live.relabel(s(R.string.wz_include_live)), vod.relabel(s(R.string.wz_include_vod)), connsRow(),
        ), nextBack({ load() }, { showType() }))
    }

    private fun showStalker() {
        step = STALKER
        fun optional(label: String) = "$label (${s(R.string.optional)})"
        setStep(R.drawable.ic_login, s(R.string.stalker), "", listOf(
            server.relabel(s(R.string.wz_server)), mac.relabel(s(R.string.mac_address)),
            stLogin.relabel(optional(s(R.string.username))), stPass.relabel(optional(s(R.string.password))),
            deviceId.relabel(optional(s(R.string.device_id))), deviceId2.relabel(optional(s(R.string.device_id) + " 2")),
            serial.relabel(optional(s(R.string.serial_number))),
            live.relabel(s(R.string.wz_include_live)), vod.relabel(s(R.string.wz_include_vod)), connsRow(),
        ), nextBack({ load() }, { showType() }))
    }

    /** Back to the form of the chosen type. */
    private fun showForm() = when (type) { Playlist.TYPE_XTREAM -> showXtream(); Playlist.TYPE_STALKER -> showStalker(); Playlist.TYPE_JELLYFIN -> showJfLibs(); else -> showM3u() }

    /** M3U: an address typed or pasted, or a file of this device. */
    private fun showM3u(focusRow: Int = 0) {
        step = M3U
        setStep(R.drawable.ic_link, s(R.string.wz_m3u), "", listOf(
            m3uUrl.relabel(s(R.string.wz_enter_url)),
            Row(s(R.string.wz_paste), kind = Row.ACTION, icon = R.drawable.ic_paste) { paste(m3uUrl) },
            m3uFile.relabel(s(R.string.wz_local)),
            connsRow(),
        ), nextBack({ load() }, { showType() }), focusRow = focusRow)
    }

    private fun clipboard(): String {
        val clip = act.getSystemService(ClipboardManager::class.java)?.primaryClip
        return clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(act)?.toString()?.trim().orEmpty().lineSequence().firstOrNull()?.trim().orEmpty()
    }

    /** "Paste from clipboard", as on the reference: the field takes the clipboard (an empty one empties it), the focus goes to the buttons. */
    private fun paste(into: Row) {
        into.value = clipboard()
        if (into === m3uUrl) { localUri = ""; m3uFile.value = "" }
        refreshActions()
        actions.setFocus(0); actions.requestFocus()
    }

    private fun pickLocal(): Unit = act.pickFile(Picked.PLAYLIST) { uri -> takeLocal(uri) }

    private fun takeLocal(uri: String) {
        localUri = uri
        m3uFile.value = fileName(uri)
        m3uUrl.value = ""
        if (step == M3U) refreshActions()
    }

    /** The M3U step with the file [uri] already chosen (the app was killed while the system's picker was open). */
    fun openLocal(uri: String) { type = Playlist.TYPE_M3U; takeLocal(uri); showM3u() }

    private fun fileName(uri: String): String = try {
        act.contentResolver.query(android.net.Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Throwable) { null } ?: uri.substringAfterLast("%2F").substringAfterLast('/')

    private fun nameRow(enabled: Boolean) = name.relabel(s(R.string.wz_name)).also { it.enabled = enabled }

    /** Last buttons: an M3U list goes on to its guide address, the others are applied at once. */
    private fun endActions(enabled: Boolean): List<Row> {
        val back = Row(s(R.string.wz_back), kind = Row.ACTION, enabled = enabled) { discard(); showForm() }
        return if (type == Playlist.TYPE_M3U && !vodList.checked) listOf(Row(s(R.string.wz_next), kind = Row.ACTION, enabled = enabled, next = true) { showEpg() }, back)
        else listOf(Row(s(R.string.wz_apply), kind = Row.ACTION, enabled = enabled, add = onRestore == null) { apply() }, back)
    }

    /**
     * The download the step waits for. One given up (Previous, the steps closed) still ends some time later: its answer
     * must not be taken for that of the next try.
     */
    private var loadGen = 0

    /**
     * What went wrong in the user's words, when the failure has some (wrong password, account expired, what the server
     * answered); null when the step's general message says as much.
     */
    private fun cause(e: Throwable?): String? = when (e) {
        null -> null
        is IllegalStateException -> e.message?.ifBlank { null }
        is com.thoxy.teluma.util.Http.Status -> s(R.string.wz_failed_sub) + "\n" + e.message
        else -> null
    }

    /**
     * Downloads the playlist into a pending row, then shows what it contains. An M3U address that is really an
     * Xtream Codes account ([XtreamDetect]) is tried as one first; when that account does not load, or loads no
     * channel, the address is added again as the plain M3U it was ([tryXtream] false), and only that failing shows an
     * error ([why]: what the account's own failure said, the better explanation of the two).
     */
    private fun load(tryXtream: Boolean = true, mayReach: Boolean = false, why: String? = null) {
        // a playlist, portal or server of the local network: Android 17 asks the user first (LocalNet)
        if (!mayReach) {
            val address = when (type) { Playlist.TYPE_M3U -> m3uUrl.value; Playlist.TYPE_JELLYFIN -> jfServer; else -> server.value }
            com.thoxy.teluma.util.LocalNet.ensure(act, listOf(address)) { load(tryXtream, true, why) }
            return
        }
        discard()
        val gen = loadGen
        step = LOADING
        name.value = ""
        setStep(R.drawable.ic_download, s(R.string.wz_loading), "", listOf(nameRow(false)), endActions(false))
        val m3u = type == Playlist.TYPE_M3U
        val jf = type == Playlist.TYPE_JELLYFIN
        val acc = jfAccount?.takeIf { jf }?.copy(serverName = jfServerName, skip = jfLibs.filter { !it.second.checked }.map { it.first.id }.toSet())
        val opts = if (jf) Playlist.OPT_VOD else (if (live.checked || m3u) Playlist.OPT_LIVE else 0) or (if (vod.checked || m3u) Playlist.OPT_VOD else 0)
        val url = if (m3u) localUri.ifEmpty { m3uUrl.value.trim() } else if (acc != null) jfServer else server.value.trim()
        val stalker = type == Playlist.TYPE_STALKER
        val login = if (stalker) Stalker.normalizeMac(mac.value) else acc?.userName ?: user.value.trim()
        val secret = if (stalker) Stalker.Options(stLogin.value, stPass.value, deviceId.value, deviceId2.value, serial.value).pack() else acc?.pack() ?: pass.value.trim()
        val guessed = if (acc != null) "$jfServerName · ${acc.userName}" else if (url.startsWith("content://")) m3uFile.value.substringBeforeLast('.')
            else url.substringAfter("://").substringBefore('/').substringBefore('?')
                // the reference names an M3U playlist after its host alone, an account after host and port
                .let { h -> if (m3u) h.substringAfter('@').substringBefore(':') else h }
        App.io.execute {
            // an M3U address that is really an Xtream Codes account is added as one (no message: it simply shows as Xtream)
            val xt = if (tryXtream && m3u && url.startsWith("http", true)) com.thoxy.teluma.data.XtreamDetect.detect(url) else null
            // a new playlist starts with its own guide only (the M3U guide step, "Use default source", adds another)
            val id = if (xt != null) App.db.addPlaylist(guessed, Playlist.TYPE_XTREAM, xt.server, xt.user, xt.pass, "", opts)
                else App.db.addPlaylist(guessed, type, url, login, secret, "", opts)
            // not the user's before "Apply": the app killed until then, the next start removes it (Repo.load)
            App.prefs.markUnfinished(id, true)
            // the stream format the link asked for is this account's (the panel may narrow it at login)
            xt?.output?.let { App.prefs.setXtFormat(id, it) }
            // the limit the user typed (0: none); empty, the provider's or one stream
            if (!jf) conns.value.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { com.thoxy.teluma.data.Connections.setHand(id, it) }
            val pl = App.db.playlists().first { it.id == id }
            App.main.post {
                // given up while its row was being written: nobody waits for it any more
                if (gen != loadGen) { drop(pl); return@post }
                pending = pl
                Repo.sync(pl, epg = false) { e ->
                    if (gen != loadGen) return@sync
                    if (xt == null) { if (e != null) failed(if (jf) e.message else why ?: cause(e)) else loaded(pl); return@sync }
                    App.io.execute {
                        val works = e == null && App.db.counts(pl.id).first > 0
                        App.main.post {
                            if (gen != loadGen) return@post
                            if (works) loaded(pl) else load(tryXtream = false, why = (e as? IllegalStateException)?.let { cause(it) })
                        }
                    }
                }
            }
        }
    }

    /** The reference's error step: the step of the name with everything greyed but "Previous", the name row focused. */
    private fun failed(why: String? = null) {
        step = FAILED
        name.value = ""
        val r = if (type == Playlist.TYPE_M3U) listOf(nameRow(false), tvList.relabel(s(R.string.wz_tv_list)).also { it.enabled = false; it.checked = true },
            vodList.relabel(s(R.string.wz_vod_list)).also { it.enabled = false; it.checked = false }) else listOf(nameRow(false))
        setStep(R.drawable.ic_download, s(R.string.wz_failed), why ?: s(R.string.wz_failed_sub), r,
            endActions(false).also { it.last().enabled = true })
    }

    private fun loaded(pl: Playlist) {
        val gen = loadGen
        App.io.execute {
            val c = App.db.counts(pl.id)
            val fresh = App.db.playlists().firstOrNull { it.id == pl.id } ?: pl
            App.main.post {
                if (gen != loadGen || step != LOADING) return@post
                step = LOADED
                pending = fresh
                counts = c
                if (name.value.isBlank()) name.value = fresh.name
                // the guide step offers the address the list gives (url-tvg)
                if (type == Playlist.TYPE_M3U) epgUrl.value = App.prefs.plStr(fresh.id, "url_tvg").split(',').firstOrNull()?.trim().orEmpty()
                tvList.checked = true; vodList.checked = false; tvList.enabled = true; vodList.enabled = true
                showLoaded()
            }
        }
    }

    /** What the list holds, one line each: an M3U list has no series, a VOD list only movies (its channels too). */
    private fun summary(): String {
        val (ch, mv, se) = counts
        val pl = pending
        val m3u = type == Playlist.TYPE_M3U
        // only the counts that are not zero (an empty list shows none)
        val vodOnly = m3u && vodList.checked
        return listOfNotNull(
            act.getString(R.string.wz_channels, ch).takeIf { !vodOnly && ch > 0 },
            act.getString(R.string.wz_movies, if (vodOnly) ch + mv else mv).takeIf { (if (vodOnly) ch + mv else mv) > 0 },
            act.getString(R.string.wz_series, se).takeIf { se > 0 },
        ).joinToString("\n")
    }

    private fun showLoaded() {
        step = LOADED
        val r = if (type == Playlist.TYPE_M3U) listOf(nameRow(true), tvList.relabel(s(R.string.wz_tv_list)), vodList.relabel(s(R.string.wz_vod_list))) else listOf(nameRow(true))
        setStep(R.drawable.ic_download, s(R.string.wz_loaded), summary(), r, endActions(true))
    }

    /** a radio row was chosen: the summary and the buttons follow (a VOD list has no guide step) */
    private fun onRadio() {
        subtitle.text = summary()
        acts = endActions(true); actions.count = acts.size
        refreshActions()
    }

    /** M3U only: where the TV guide comes from (can stay empty). */
    private fun showEpg() {
        step = EPG
        val defaults = App.prefs.defaultSources
        setStep(R.drawable.ic_link, s(R.string.wz_epg_url), s(R.string.wz_epg_sub), listOf(
            epgUrl.relabel(s(R.string.wz_enter_url)),
            Row(s(R.string.wz_paste), kind = Row.ACTION, icon = R.drawable.ic_paste) { paste(epgUrl) },
            // the list's own address, to edit when its guide lives next to it under a similar address
            Row(s(R.string.wz_paste_playlist_url), s(R.string.wz_paste_playlist_url_sub), kind = Row.ACTION, icon = R.drawable.ic_link) {
                epgUrl.value = localUri.ifEmpty { m3uUrl.value.trim() }
                fields.setFocus(0); fields.relayoutRows(); touch?.update(touchStep())
            },
            Row(s(R.string.wz_use_default_source), kind = Row.ACTION, enabled = defaults.isNotEmpty(), icon = R.drawable.ic_calendar) {
                epgUrl.value = defaults.first(); refreshActions(); actions.setFocus(0); actions.requestFocus()
            },
        ), listOf(
            Row(s(R.string.wz_apply), kind = Row.ACTION, add = true) { apply() },
            Row(s(R.string.wz_back), kind = Row.ACTION) { showLoaded() },
        ))
    }

    /**
     * A validation sent from the phone started (the code was shown): the loading step of a playlist typed here, until
     * the TV switches to the guide; an error brings the first step back (the phone shows why).
     */
    private fun phoneBusy(busy: Boolean, applied: Boolean) {
        if (busy) {
            if (step != TYPE) return
            if (editing != null) commitEdit(false)
            step = PHONE_LOADING
            name.value = ""
            setStep(R.drawable.ic_download, s(R.string.wz_loading), s(R.string.ps_phone_busy), listOf(nameRow(false)),
                listOf(Row(s(R.string.wz_apply), kind = Row.ACTION, enabled = false), Row(s(R.string.wz_back), kind = Row.ACTION, enabled = false)))
        } else if (step == PHONE_LOADING && !applied) showType()
    }

    /** The playlists sent from the phone loaded: what they hold, while the guide gets ready. */
    private fun phoneChecked(c: Triple<Int, Int, Int>) {
        if (step != PHONE_LOADING) return
        val (ch, mv, se) = c
        val sub = listOfNotNull(
            act.getString(R.string.wz_channels, ch).takeIf { ch > 0 },
            act.getString(R.string.wz_movies, mv).takeIf { mv > 0 },
            act.getString(R.string.wz_series, se).takeIf { se > 0 },
        ).joinToString("\n")
        title.text = s(R.string.wz_loaded); fitTitle()
        subtitle.text = sub; subtitle.visible(sub.isNotEmpty())
    }

    private fun apply() {
        val pl0 = pending ?: return
        pending = null
        App.prefs.markUnfinished(pl0.id, false)
        // the first load of the new playlist: the logo loops until the guide shows
        applying = true
        tvLogo?.loading = true
        touch?.show(touchStep())
        pl0.name = name.value.ifBlank { pl0.name }
        val m3u = pl0.type == Playlist.TYPE_M3U
        val vodOnly = type == Playlist.TYPE_M3U && m3u && vodList.checked
        // M3U: the guide is the address of the guide step alone (the list's url-tvg only when kept there); the first
        // source ever added becomes the default source, as on the reference
        val epg = epgUrl.value.trim()
        if (m3u) {
            pl0.epg = if (vodOnly) "" else epg
            pl0.epgAuto = ""
            App.prefs.plPut(pl0.id, "no_auto_epg", true)
            if (epg.isNotEmpty() && !vodOnly) {
                App.prefs.epgPool = App.prefs.epgPool + epg
                if (App.prefs.defaultSources.isEmpty()) App.prefs.setSrcDefault(epg, true)
            }
        }
        App.io.execute {
            App.db.setPlaylistUser(pl0)
            App.db.setEpgAuto(pl0.id, pl0.epgAuto)
            if (vodOnly) App.db.updatePlaylistLogin(pl0.id, pl0.url, pl0.user, pl0.pass, Playlist.OPT_VOD)
            val pl = App.db.playlists().first { it.id == pl0.id }
            App.main.post {
                // the new list is switched on next to those already on (the reference keeps them), then its guide is fetched
                Repo.playlist?.let { cur -> if (cur.id != pl.id) App.prefs.enabledPlaylists = App.prefs.enabledPlaylists + cur.id }
                val go = {
                    Repo.load(pl.id) {
                        // first playlist: the guide; added from the settings: back to the list of playlists, on the new one
                        // (from Settings at the first start, the welcome screen underneath: the guide too)
                        if (onAdded != null && act.rootScreen !is WelcomeScreen) { act.pop(); onAdded.invoke(pl) } else act.restartUi()
                        Repo.syncEpgOnly(pl)
                    }
                }
                // a VOD list is read again with every entry as a movie
                if (vodOnly) Repo.sync(pl, epg = false) { go() } else go()
            }
        }
    }

    /** Gives up the download running and the playlist not accepted yet. */
    private fun discard() {
        loadGen++
        val pl = pending ?: return
        pending = null
        drop(pl)
    }

    private fun drop(pl: Playlist) = App.io.execute {
        App.db.deletePlaylist(pl.id)
        App.prefs.markUnfinished(pl.id, false)
        // the very first playlist shows as soon as it is read (Repo.load): it must not stay the current one
        App.main.post { if (Repo.playlist?.id == pl.id) Repo.load(-1) }
    }

    override fun onDestroy() { jfGen++; discard() }

    override fun onBack(): Boolean {
        if (editing != null) { commitEdit(false); return true }
        // accepted: its first load ends by itself (the guide, or the settings it was added from)
        if (applying) return true
        when (step) {
            GROUP_NAME -> { showGroupParent(); return true }
            XTREAM, M3U, STALKER -> { showType(); return true }
            LOADING, FAILED, LOADED -> { discard(); showForm(); return true }
            EPG -> { showLoaded(); return true }
            // the validation sent from the phone finishes on its own (the guide, or the first step on an error)
            PHONE_LOADING -> return true
            JF_SERVERS -> { if (jfRelogin != null || jfQuickStart != null) return false; showType(); return true }
            JF_ADDRESS -> { showJfServers(); return true }
            JF_METHOD -> { if (jfRelogin != null || jfQuickStart != null) return false; showJfServers(); return true }
            JF_QUICK, JF_PASSWORD, JF_BUSY, JF_LIBS -> { if (jfQuickStart != null && jfAccount == null) return false; showJfMethod(); return true }
        }
        return false
    }

    // ---- Jellyfin (Teluma addition): server -> Quick Connect or password -> libraries -> the usual download and name steps

    /** Settings > "Sign in again", or a Quick Connect started from a phone: straight to the sign-in. */
    private fun jfStart() {
        type = Playlist.TYPE_JELLYFIN
        jfRelogin?.let { pl ->
            val a = Jellyfin.Account.unpack(pl.pass)
            jfServer = pl.url; jfServerName = a.serverName.ifEmpty { pl.name }; jfDeviceId = a.deviceId.ifEmpty { jfDeviceId }; jfUser.value = pl.user
            showJfMethod(); return
        }
        val q = jfQuickStart ?: return
        jfServer = q.server; jfServerName = q.name; jfDeviceId = q.deviceId
        showJfQuick(q.code, q.secret)
    }

    /** Servers answering on the network, refreshed while the step shows, and "Type the address". */
    private fun showJfServers(mayReach: Boolean = false) {
        // the servers are looked for on the local network itself
        if (!mayReach) { com.thoxy.teluma.util.LocalNet.ensure(act, null) { showJfServers(true) }; return }
        step = JF_SERVERS
        val g = ++jfGen
        setStep(R.drawable.ic_search, s(R.string.jf_server), "", jfServerRows(), listOf(
            Row(s(R.string.jf_search_again), kind = Row.ACTION) { jfFound.clear(); showJfServers() },
            Row(s(R.string.wz_back), kind = Row.ACTION) { showType() },
        ), focusRow = 0)
        jfSearching = true; jfServersChanged()
        Thread {
            // a few rounds: servers starting meanwhile show up too
            for (round in 0 until 6) {
                if (g != jfGen) return@Thread
                runCatching { Jellyfin.discover(2500) { f -> App.main.post { if (g == jfGen && jfFound.put(f.id, f) == null) jfServersChanged() } } }
                if (round == 0) App.main.post { if (g == jfGen) { jfSearching = false; jfServersChanged() } }
                Thread.sleep(2000)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun jfServerRows(): List<Row> = jfFound.values.map { f -> Row(f.name, f.address, kind = Row.ACTION, icon = R.drawable.ic_tv) { jfCheck(f.address, f.fallback) } } +
        Row(s(R.string.jf_type_address), s(R.string.jf_type_address_sub), kind = Row.ACTION, icon = R.drawable.ic_edit_square) { showJfAddress() }

    /** a server answered (or the first round ended): the rows again, the focus kept on the same row */
    private fun jfServersChanged() {
        if (step != JF_SERVERS) return
        val focus = fields.focus
        val fresh = jfServerRows()
        // a new server comes before "Type the address": the focus follows the row it was on
        val keep = if (focus >= rows.size - 1) fresh.size - 1 else focus
        rows = fresh; fields.count = fresh.size; fields.relayoutRows(); fields.setFocus(keep.coerceIn(0, fresh.size - 1))
        subtitle.text = if (jfSearching) s(R.string.jf_looking) else if (jfFound.isEmpty()) s(R.string.jf_none_found) else ""
        subtitle.visible(subtitle.text.isNotEmpty())
        fields.invalidate()
        touch?.show(touchStep())
    }

    private fun showJfAddress() {
        step = JF_ADDRESS
        jfGen++
        setStep(R.drawable.ic_link, s(R.string.jf_server), s(R.string.jf_type_address_sub), listOf(jfAddress.relabel(s(R.string.wz_server))),
            nextBack({ jfCheck(jfAddress.value, null) }, { showJfServers() }))
    }

    /** A step that waits on the server: only "Previous", which gives up on it. */
    private fun jfBusy(title: String, sub: String, back: () -> Unit) {
        step = JF_BUSY
        setStep(R.drawable.ic_download, title, sub, emptyList(), listOf(Row(s(R.string.wz_back), kind = Row.ACTION) { jfGen++; back() }))
    }

    /** An error and "Previous". */
    private fun jfError(message: String, back: () -> Unit) {
        step = JF_BUSY
        jfGen++
        setStep(R.drawable.ic_warning, s(R.string.wz_failed), message, emptyList(), listOf(Row(s(R.string.wz_back), kind = Row.ACTION) { back() }))
    }

    /** Checks that a Jellyfin server answers at [address] (else at [fallback], the address its answer came from). */
    private fun jfCheck(address: String, fallback: String?, mayReach: Boolean = false) {
        if (!mayReach) { com.thoxy.teluma.util.LocalNet.ensure(act, listOfNotNull(address, fallback)) { jfCheck(address, fallback, true) }; return }
        val g = ++jfGen
        val back: () -> Unit = if (fallback == null) ({ showJfAddress() }) else ({ showJfServers() })
        jfBusy(s(R.string.jf_checking), address, back)
        App.io.execute {
            val r = runCatching { JellyfinSync.probe(address) }.recoverCatching { e -> if (fallback != null) JellyfinSync.probe(fallback) else throw e }
            App.main.post {
                if (g != jfGen) return@post
                r.onSuccess { (url, name, _) -> jfServer = url; jfServerName = name; showJfMethod() }
                    .onFailure { e -> jfError(e.message ?: s(R.string.jf_err_not_jellyfin), back) }
            }
        }
    }

    private fun showJfMethod() {
        step = JF_METHOD
        jfGen++
        setStep(R.drawable.ic_login, s(R.string.jf_sign_in), jfServerName + "\n" + jfServer, listOf(
            Row(s(R.string.jf_quick), s(R.string.jf_quick_sub), kind = Row.ACTION, icon = R.drawable.ic_lock_open) { jfQuick() },
            Row(s(R.string.jf_user_password), kind = Row.ACTION, icon = R.drawable.ic_login) { showJfPassword() },
        ), listOf(Row(s(R.string.wz_back), kind = Row.ACTION) { if (jfRelogin != null || jfQuickStart != null) act.pop() else showJfServers() }))
    }

    private fun jfQuick() {
        val g = ++jfGen
        jfBusy(s(R.string.jf_quick), s(R.string.jf_checking)) { showJfMethod() }
        App.io.execute {
            val r = runCatching { JellyfinSync.guest(jfServer, jfDeviceId).quickStart() }
            App.main.post {
                if (g != jfGen) return@post
                r.onSuccess { showJfQuick(it.code, it.secret) }.onFailure { e -> jfError(JellyfinSync.message(e)) { showJfMethod() } }
            }
        }
    }

    /** The code, big; the server is asked every 3 s whether it was accepted. */
    private fun showJfQuick(code: String, secret: String) {
        step = JF_QUICK
        val g = ++jfGen
        jfCode.text = code
        setStep(R.drawable.ic_login, s(R.string.jf_quick), s(R.string.jf_quick_note) + "\n\n" + s(R.string.jf_waiting), emptyList(),
            listOf(Row(s(R.string.wz_back), kind = Row.ACTION) { if (jfQuickStart != null && jfAccount == null) act.pop() else showJfMethod() }))
        val c = JellyfinSync.guest(jfServer, jfDeviceId)
        fun poll() {
            App.main.postDelayed({
                if (g != jfGen) return@postDelayed
                App.io.execute {
                    val r = runCatching { c.quickPoll(secret) }
                    App.main.post {
                        if (g != jfGen) return@post
                        r.onSuccess { a -> if (a != null) jfSignedIn(a) else poll() }
                            .onFailure { e -> jfError(JellyfinSync.message(e)) { if (jfQuickStart != null) act.pop() else showJfMethod() } }
                    }
                }
            }, 3000)
        }
        poll()
    }

    private fun showJfPassword() {
        step = JF_PASSWORD
        jfGen++
        setStep(R.drawable.ic_login, s(R.string.jf_sign_in), jfServerName, listOf(jfUser.relabel(s(R.string.username)), jfPass.relabel(s(R.string.password))),
            nextBack({ jfPassword() }, { showJfMethod() }))
    }

    private fun jfPassword() {
        val g = ++jfGen
        jfBusy(s(R.string.jf_sign_in), s(R.string.jf_checking)) { showJfPassword() }
        val (u, p) = jfUser.value.trim() to jfPass.value
        App.io.execute {
            val r = runCatching { JellyfinSync.guest(jfServer, jfDeviceId).signIn(u, p) }
            App.main.post {
                if (g != jfGen) return@post
                r.onSuccess { jfSignedIn(it) }.onFailure { e ->
                    val why = if (e is Jellyfin.Failure && e.code == Jellyfin.Failure.AUTH) s(R.string.jf_refused) else JellyfinSync.message(e)
                    jfError(act.getString(R.string.jf_sign_in_failed, why)) { showJfPassword() }
                }
            }
        }
    }

    /** Signed in: an account signed in again is saved (and refreshed); a new one goes on to its libraries. */
    private fun jfSignedIn(a: Jellyfin.Account) {
        jfAccount = a
        val g = ++jfGen
        jfRelogin?.let { pl ->
            val old = Jellyfin.Account.unpack(pl.pass)
            val fresh = a.copy(skip = old.skip, transcode = old.transcode, serverName = jfServerName)
            App.io.execute {
                App.db.updatePlaylistLogin(pl.id, jfServer, fresh.userName, fresh.pack(), pl.opts)
                val now = App.db.playlists().first { it.id == pl.id }
                App.main.post {
                    act.pop()
                    act.toast(act.getString(R.string.jf_signed_in_as, a.userName))
                    Repo.sync(now, epg = false) { e -> e?.let { act.toast(it.message ?: "") }; act.refreshPanels() }
                }
            }
            return
        }
        jfBusy(act.getString(R.string.jf_signed_in_as, a.userName), s(R.string.jf_checking)) { showJfMethod() }
        App.io.execute {
            val r = runCatching { Jellyfin(jfServer, a, JellyfinSync.device).libraries() }
            App.main.post {
                if (g != jfGen) return@post
                r.onSuccess { libs -> jfLibs = libs.map { it to Row(it.name, desc = JellyfinSync.kindsOf(it), kind = Row.CHECK, checked = true) }; showJfLibs() }
                    .onFailure { e -> jfError(JellyfinSync.message(e)) { showJfMethod() } }
            }
        }
    }

    /** Libraries to include, all ticked at first; then the playlist is downloaded as the others are. */
    private fun showJfLibs() {
        step = JF_LIBS
        jfGen++
        val a = jfAccount ?: return showJfMethod()
        val sub = act.getString(R.string.jf_signed_in_as, a.userName) + "\n" + if (jfLibs.isEmpty()) s(R.string.jf_no_library) else jfServerName
        setStep(R.drawable.ic_playlist_check, s(R.string.jellyfin), sub, listOf(Row(s(R.string.jf_libraries), kind = Row.HEADER)) + jfLibs.map { it.second },
            nextBack({ load() }, { showJfMethod() }), focusRow = 1)
    }

    // ---- touch interface (WizardTouch): the same steps as a form

    private var settingStep = false

    /** a playlist is being downloaded, checked or applied */
    private fun loadingNow() = applying || step == LOADING || step == PHONE_LOADING || step == JF_BUSY && !errorStep

    private fun isBack(a: Row) = a.label == s(R.string.wz_back) || a.label == s(android.R.string.cancel)

    /** The place of the step in the flow of the chosen type (none in the other assistants). */
    private fun progress(): Pair<Int, Int> {
        if (onGroup != null) return (if (step == GROUP_NAME) 2 else 1) to 2
        if (onRestore != null || confirm != null || copyTargets != null || jfRelogin != null || jfQuickStart != null) return 0 to 0
        val count = when (type) { Playlist.TYPE_XTREAM, Playlist.TYPE_STALKER -> 3; Playlist.TYPE_JELLYFIN -> 6; else -> if (vodList.checked) 3 else 4 }
        val pos = when (step) {
            TYPE -> 1
            XTREAM, STALKER, M3U, JF_SERVERS, JF_ADDRESS -> 2
            JF_METHOD -> 3
            JF_QUICK, JF_PASSWORD -> 4
            JF_LIBS -> 5
            LOADING, LOADED, FAILED -> if (type == Playlist.TYPE_JELLYFIN) 6 else 3
            EPG -> 4
            else -> lastPos
        }
        lastPos = pos
        return pos.coerceAtMost(count) to count
    }

    private fun touchStep(): TouchStep {
        val loading = loadingNow()
        val (pos, count) = progress()
        var primary: Row? = null
        val secondary = ArrayList<Row>()
        if (errorStep) primary = acts.lastOrNull { isBack(it) }
        else {
            val main = acts.filter { !isBack(it) }
            if (step == JF_SERVERS) secondary += main else { primary = main.firstOrNull(); secondary += main.drop(1) }
            if (step == CONFIRM) secondary += acts.filter { isBack(it) }
        }
        val label = primary?.let { if (it.add) s(R.string.add_playlist) else if (it.next) s(R.string.wz_continue) else it.label }.orEmpty()
        return TouchStep(if (applying) s(R.string.wz_loading) else title.text.toString(), if (applying) "" else subtitle.text.toString(), rows,
            primary, label, step in FORMS, secondary, pos, count, loading, errorStep && !loading, step == LOADED, step == CONFIRM,
            if (step == JF_QUICK) jfCode.text.toString() else null)
    }

    /** the back arrow: the step's own "Previous" / "Cancel" when it has one, else what Back does */
    private fun touchBack() {
        if (applying) return
        val b = acts.firstOrNull { isBack(it) && it.enabled }
        if (b != null) b.action?.invoke() else if (!onBack()) act.pop()
    }

    /** a button: on a form with something missing, the fields tell what instead (the step's own checks, canNext) */
    private fun touchAction(a: Row) {
        if (applying) return
        if (step in FORMS && a === acts.firstOrNull() && !canNext()) {
            markMissing(); touch?.update(touchStep()); touch?.focusError(); return
        }
        if (!a.enabled) return
        touch?.hideKeyboard()
        a.action?.invoke()
    }

    private fun touchEdited(r: Row, t: String) {
        r.value = t; r.error = ""
        if (r === m3uUrl && t.isNotEmpty()) { localUri = ""; m3uFile.value = "" }
        refreshActions()
    }

    /** the errors under the fields that keep [canNext] false */
    private fun markMissing() {
        fun req(r: Row) { r.error = if (r.value.isBlank()) s(R.string.wz_required) else "" }
        fun some(r: Row, any: Boolean) { r.error = if (any) "" else s(R.string.wz_pick_one) }
        when (step) {
            XTREAM -> { req(server); req(user); req(pass); some(vod, live.checked || vod.checked) }
            STALKER -> { req(server); req(mac); some(vod, live.checked || vod.checked) }
            M3U -> m3uUrl.error = if (m3uUrl.value.isBlank() && localUri.isEmpty()) s(R.string.wz_m3u_or_file) else ""
            GROUP_NAME -> req(groupName)
            RESTORE -> req(backupUrl)
            JF_ADDRESS -> req(jfAddress)
            JF_PASSWORD -> req(jfUser)
            JF_LIBS -> jfLibs.lastOrNull()?.second?.let { some(it, jfLibs.any { l -> l.second.checked }) }
        }
    }

    // ---- editing in place: the row grows, its field opens under the label

    private fun onRow(r: Row) {
        when (r.kind) {
            Row.CHECK -> { r.checked = !r.checked; rows.forEach { if (it.kind == Row.CHECK) it.error = "" }; refreshActions() }
            Row.RADIO -> if (!r.checked) { rows.filter { it.kind == Row.RADIO }.forEach { it.checked = it === r }; onRadio() }
            Row.ACTION -> r.action?.invoke()
            Row.TEXT -> startEdit(r)
        }
    }

    private fun startEdit(r: Row) {
        editing = r
        fields.relayoutRows()
        editor.setText(r.value)
        editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (r.password) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI)
        editor.typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        editor.setSelection(editor.text.length)
        editor.visible(true)
        editor.requestFocus()
        act.getSystemService(InputMethodManager::class.java)?.showSoftInput(editor, 0)
    }

    private fun commitEdit(next: Boolean) {
        val r = editing ?: return
        r.value = editor.text.toString().trim()
        if (r === m3uUrl && r.value.isNotEmpty()) { localUri = ""; m3uFile.value = "" }
        editing = null
        editor.visible(false)
        val i = rows.indexOf(r)
        // "Next" on the keyboard, as on the reference: account forms go to the row below (a field opens at once, a check
        // box takes the focus), the guide step stays on its field, the other steps go to the buttons
        val form = step == XTREAM || step == STALKER || step == JF_PASSWORD
        val n = if (next && step != EPG) i + 1 else i
        val opens = next && form && n < rows.size && rows[n].kind == Row.TEXT && rows[n].enabled
        if (!opens) act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(editor.windowToken, 0)
        refreshActions()
        if (n < rows.size && (!next || step == EPG || (form && rows[n].enabled))) { fields.setFocus(n); fields.requestFocus(); if (opens) startEdit(rows[n]) }
        else { actions.setFocus(0); actions.requestFocus() }
    }

    override fun onShow() { if (editing == null) (if (rows.isEmpty()) actions else fields).requestFocus() }

    private fun Row.relabel(l: String): Row = apply { label = l }

    private companion object {
        const val TYPE = 0; const val XTREAM = 1; const val M3U = 2; const val LOADING = 3; const val FAILED = 4
        const val LOADED = 5; const val STALKER = 6; const val EPG = 7; const val GROUP_PARENT = 8; const val GROUP_NAME = 9; const val COPY_TARGETS = 10; const val CONFIRM = 11
        const val JF_SERVERS = 12; const val JF_ADDRESS = 13; const val JF_METHOD = 14; const val JF_QUICK = 15; const val JF_PASSWORD = 16; const val JF_LIBS = 17
        const val JF_BUSY = 18; const val RESTORE = 19; const val PHONE_LOADING = 20
        const val HEADER_BLUE = 0xFF2196F3.toInt()
        val FORMS = setOf(XTREAM, M3U, STALKER, GROUP_NAME, JF_ADDRESS, JF_PASSWORD, JF_LIBS, RESTORE)
        val BG get() = T.SURFACE_DARK
        val PANEL get() = T.SURFACE
        const val PILL = 0xFFDEE0E2.toInt()
        const val DIM = 0xFF4D5052.toInt()
        const val VALUE = 0xFF5D5F61.toInt()
        const val VALUE_FOCUS = 0xFF6F7071.toInt()
    }
}
