package com.thoxy.teluma.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Environment
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Logos
import com.thoxy.teluma.feature.NetStorage
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style
import java.io.File

/**
 * Settings > Other > Recording > Recordings folder, and Appearance > Logos > Logos folder ([logos]):
 * a guided step like the one of the reference, measured at 1920x1080
 * (density 2): left panel 470 dp #232629 with the 128 dp folder icon at x = 56 dp and the 36 dp light title on a 198 dp
 * column at x = 208 dp; rows 297.5 dp wide from x = 490 dp ("Folder path" with its value, 62.5 dp; "Select folder", 44 dp);
 * 1 dp divider at 807.5 dp; "OK" / "Cancel", 112 x 44 dp from x = 827.5 dp. Nothing is saved before OK.
 */
class FolderScreen(act: MainActivity, private val logos: Boolean = false) : Screen(act) {
    private val root = object : FrameLayout(act) {
        override fun focusSearch(focused: View?, direction: Int): View? =
            android.view.FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: focused
    }
    override val view: View get() = root
    /** a file system path, or (logos) the address of a folder picked in the system's document picker */
    private var path = if (logos) Logos.folder else Recorder.place(act)
    private val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val pathValue = text(shown(path), 12.15f, 0xFF5D5F61.toInt())

    private fun shown(p: String) = if (!logos) NetStorage.label(p) else if (p.isEmpty()) "—" else Logos.labelOf(p)
    private val pathRow: LinearLayout
    private val select: View

    private fun text(t: String, size: Float, color: Int) = TextView(act).apply {
        text = t; style(size, color); typeface = condensed; maxLines = 1; ellipsize = TextUtils.TruncateAt.START
    }

    /** focusable row: light pill and black text while focused */
    private fun row(label: String, run: () -> Unit) = text(label, 14f, 0xFFFFFFFF.toInt()).apply {
        isFocusable = true; isFocusableInTouchMode = true; isClickable = true; defaultFocusHighlightEnabled = false
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(T.onPill(0xFF000000.toInt()), 0xFFFFFFFF.toInt())))
        background = StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(T.pill(0xFFDEE0E2.toInt())); cornerRadius = dpf(6f) }) }
        setOnClickListener { run() }
    }

    init {
        root.setBackgroundColor(T.SURFACE_DARK)
        root.addView(View(act).apply { setBackgroundColor(T.SURFACE) }, FrameLayout.LayoutParams(dp(470), -1))
        root.addView(ImageView(act).apply { setImageResource(R.drawable.ic_folder) }, FrameLayout.LayoutParams(dp(128), dp(128)).apply { leftMargin = dp(56); topMargin = dp(152) })
        root.addView(LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(act).apply {
                text = act.getString(if (logos) R.string.t_logos_folder else R.string.v_rec_folder); style(36f, 0xFFF1F1F1.toInt()); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, dp(4))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(act).apply { text = act.getString(if (logos) R.string.t_logos_folder_desc else R.string.f_rec_desc); style(14f, 0xFF919394.toInt()); setLineSpacing(dpf(3f), 1f) }, LinearLayout.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(dp(198), -2).apply { leftMargin = dp(208); topMargin = dpf(173.5f).toInt() })

        // "Folder path": label and value, edited with OK
        pathRow = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true; defaultFocusHighlightEnabled = false
            val label = text(act.getString(R.string.f_folder_path), 14f, 0xFFFFFFFF.toInt())
            addView(label); addView(pathValue, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            background = StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(T.pill(0xFFDEE0E2.toInt())); cornerRadius = dpf(6f) }) }
            setOnFocusChangeListener { _, f -> label.setTextColor(if (f) T.onPill(0xFF000000.toInt()) else 0xFFFFFFFF.toInt()); pathValue.setTextColor(if (f) T.onPill2(0xFF6F7071.toInt()) else 0xFF5D5F61.toInt()) }
            setOnClickListener { act.editText(act.getString(R.string.f_folder_path), if (path.startsWith("content://") || NetStorage.isNet(path)) "" else path) { v -> if (v.isNotBlank() || logos) setPath(v) } }
        }
        root.addView(pathRow, FrameLayout.LayoutParams(dpf(297.5f).toInt(), dpf(62.5f).toInt()).apply { leftMargin = dp(490); topMargin = dp(118) })
        select = row(act.getString(R.string.f_select_folder)) { browse() }
        root.addView(select, FrameLayout.LayoutParams(dpf(297.5f).toInt(), dp(44)).apply { leftMargin = dp(490); topMargin = dp(189) })
        root.addView(View(act).apply { setBackgroundColor(0xFF222527.toInt()) }, FrameLayout.LayoutParams(dp(1), -1).apply { leftMargin = dpf(807.5f).toInt() })
        root.addView(row(act.getString(android.R.string.ok)) { apply() }, FrameLayout.LayoutParams(dp(112), dp(44)).apply { leftMargin = dpf(827.5f).toInt(); topMargin = dp(189) })
        root.addView(row(act.getString(R.string.g_cancel)) { act.pop() }, FrameLayout.LayoutParams(dp(112), dp(44)).apply { leftMargin = dpf(827.5f).toInt(); topMargin = dp(241) })
    }

    private var shown = false
    /** like the reference, the screen opens on "Select folder" */
    override fun onShow() { super.onShow(); if (!shown) { shown = true; root.post { select.requestFocus() } } }

    private fun setPath(v: String) { path = v.trim(); pathValue.text = shown(path) }

    /** OK: the folder must exist (or be creatable) and accept files. Logos: any folder that can be read, or none. */
    private fun apply() {
        if (logos) {
            Logos.folder = path
            act.pop(); com.thoxy.teluma.data.Repo.reload { act.refreshPanels() }
            return
        }
        // a folder of a network storage is checked over the network, off the UI thread
        val p = path
        val wait = if (NetStorage.isNet(p)) act.progress(act.getString(R.string.net_testing)) else null
        App.io.execute {
            val ok = NetStorage.writableDir(p)
            App.main.post {
                wait?.dismiss()
                if (!ok) { act.toast(act.getString(R.string.f_rec_failed)); return@post }
                App.prefs.recDir = if (!NetStorage.isNet(p) && File(p) == Recorder.defaultDir(act)) "" else p
                act.pop(); act.refreshPanels()
            }
        }
    }

    /**
     * "Select folder": logos are only read, so the system's folder picker gives that access without any permission.
     * Recordings: the reference's file picker; its "Select" applies the folder at once, as OK would.
     */
    private fun browse() {
        if (logos && act.pickFolder(Picked.LOGOS) { uri -> setPath(uri) }) return
        act.withAllFiles {
            act.push(FilePickerScreen(act, FilePickerScreen.RECORDINGS, onPick = { dir -> act.pop(); setPath(dir); apply() }, onSystem = {
                if (!act.pickFolder(Picked.RECORDINGS) { uri -> treePath(uri)?.let { act.pop(); setPath(it); apply() } ?: act.toast(act.getString(R.string.f_rec_failed)) })
                    act.toast(act.getString(R.string.fp_no_system))
            }))
        }
    }

    /** The folder [uri] was chosen in the system's picker, the app killed meanwhile: shown here, applied by OK as any other. */
    fun openChosen(uri: String) { (if (logos) uri else treePath(uri))?.let { setPath(it) } ?: act.toast(act.getString(R.string.f_rec_failed)) }

    /** the file system path of a folder chosen in the system picker (internal storage or a card), null when it has none */
    private fun treePath(uri: String): String? = try {
        val id = android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(uri))
        val vol = id.substringBefore(':'); val rel = id.substringAfter(':', "")
        val base = if (vol == "primary") Environment.getExternalStorageDirectory() else File("/storage/$vol")
        (if (rel.isEmpty()) base else File(base, rel)).path
    } catch (_: Throwable) { null }

    override fun onKey(e: KeyEvent): Boolean = false
}
