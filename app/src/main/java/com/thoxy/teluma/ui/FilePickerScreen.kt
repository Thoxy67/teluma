package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.NetStorage
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.line
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.tp
import java.io.File

/**
 * The reference's file picker (a guided step), for a folder (recordings, backup) or a backup file to restore.
 * Measured at 1920x1080 (density 2): left panel 470 dp #232629 with the 128 dp folder icon and, on the 198 dp column,
 * the folder's name in 36 dp light ("Storage" above the storage devices) and the description; rows 297.5 dp wide from
 * 490 dp: a 32 dp icon 14 dp in (folder white, file grey #A1A2A3; black / #5E5F60 on the pill), the name in Roboto
 * Condensed 14 dp from 540 dp on up to two lines, 57 dp high (60.5 dp with two lines), 8 dp apart; the label of the
 * focused row stays on the keyline. ".." first (up, then to the storage devices), the folders by name, then (restore)
 * the backup files; "No folders" / "No files" greyed when there is nothing. Buttons from 827.5 dp: the action of the
 * mode ("Save" / "Select", applied at once), "Setup SMB", "System picker", "Cancel". The picker opens on the internal storage.
 *
 * Network storages: "Setup SMB" (the reference's) and "Setup SFTP" (Teluma's) save a server ([NetSetupScreen]); the
 * saved servers are listed after the storage devices and browse like them (listed off the UI thread). Long OK or
 * Menu on one asks "Delete storage?". A place is a path of the device or net://<server>/<path> ([NetStorage]).
 */
class FilePickerScreen(
    act: MainActivity,
    private val mode: Int,
    /** a folder ("Save" / "Select") or, in [RESTORE] mode, the backup file chosen: a path or a net:// place */
    private val onPick: (String) -> Unit,
    /** "System picker" */
    private val onSystem: () -> Unit,
) : Screen(act) {
    companion object {
        const val RECORDINGS = 0
        const val BACKUP = 1
        const val RESTORE = 2
        const val SUBTITLE = 3
        /** a channel's logo */
        const val IMAGE = 4
        private val IMAGES = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
        private const val UP = 0; private const val DIR = 1; private const val FILE = 2; private const val EMPTY = 3
        private const val PILL = 0xFFDEE0E2.toInt()
        private const val DIM = 0xFF4D5052.toInt()
    }

    /** [place]: a path of the device or a net:// place; [server]: a saved network storage (a root) */
    private class Entry(val label: String, val place: String?, val kind: Int, val server: NetStorage.Server? = null)

    private val icon = ImageView(act)
    private val title = TextView(act)
    private val subtitle = TextView(act)
    private val texts = LinearLayout(act)
    private val panel = View(act)
    private val divider = View(act)
    private val list = ListPane(act)
    private val actions = ListPane(act)
    private var entries: List<Entry> = emptyList()
    private var acts: List<Pair<String, () -> Unit>> = emptyList()
    /** current folder (a path or a net:// place); null = the storage devices */
    private var dir: String? = null
    private val volumes: List<Pair<String, String>> = volumes().map { it.first.path to it.second }
    /** counts the listings: a network answer for a folder that was left is dropped */
    private var listing = 0

    private val root = object : FrameLayout(act) {
        override fun onMeasure(wSpec: Int, hSpec: Int) {
            place(MeasureSpec.getSize(hSpec))
            super.onMeasure(wSpec, hSpec)
        }
        override fun focusSearch(focused: View?, direction: Int): View? = focused
    }
    override val view: View get() = root

    private val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val tL = tp(14f, 0xFFFFFFFF.toInt()).apply { typeface = condensed }
    private val icFolder = act.getDrawable(R.drawable.ic_folder)
    private val icFile = act.getDrawable(R.drawable.ic_file)
    private val layouts = HashMap<String, StaticLayout>()
    /** text column of an icon row: from 540 dp to 14 dp before the end of the 297.5 dp row */
    private val textW get() = (dpf(297.5f) - dpf(64f)).toInt()

    private fun layout(t: String) = layouts.getOrPut(t) {
        StaticLayout.Builder.obtain(t, 0, t.length, tL, textW).setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
    }
    private fun textH(e: Entry) = if (e.kind == EMPTY) dpf(19f) else if (layout(e.label).lineCount > 1) dpf(35.5f) else dpf(19f)
    private fun rowH(e: Entry) = when {
        e.kind == EMPTY -> dp(44)
        layout(e.label).lineCount > 1 -> dpf(60.5f).toInt()
        else -> dp(57)
    }

    init {
        root.setBackgroundColor(T.SURFACE_DARK)
        panel.setBackgroundColor(T.SURFACE)
        root.addView(panel, FrameLayout.LayoutParams(dp(470), -1))
        icon.setImageResource(R.drawable.ic_folder)
        icon.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        root.addView(icon, FrameLayout.LayoutParams(dp(128), dp(128)).apply { marginStart = dp(56) })
        texts.orientation = LinearLayout.VERTICAL
        title.style(36f, 0xFFF1F1F1.toInt()).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, dp(4))
        }
        subtitle.style(14f, 0xFF919394.toInt()); subtitle.setLineSpacing(dpf(3f), 1f)
        subtitle.text = act.getString(when (mode) { RECORDINGS -> R.string.fp_rec_desc; BACKUP -> R.string.fp_backup_desc; SUBTITLE -> R.string.fp_sub_desc; IMAGE -> R.string.fp_img_desc; else -> R.string.fp_restore_desc }) +
            "\n\n" + act.getString(if (mode == RESTORE) R.string.fp_restricted_backup else R.string.fp_restricted)
        texts.addView(title, LinearLayout.LayoutParams(-1, -2)); texts.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        root.addView(texts, FrameLayout.LayoutParams(dp(198), -2).apply { marginStart = dp(208) })
        root.addView(list, FrameLayout.LayoutParams(dpf(297.5f).toInt(), -1).apply { marginStart = dp(490) })
        divider.setBackgroundColor(0xFF222527.toInt())
        root.addView(divider, FrameLayout.LayoutParams(dp(1), -1).apply { marginStart = dpf(807.5f).toInt() })
        root.addView(actions, FrameLayout.LayoutParams(dp(112), -1).apply { marginStart = dpf(827.5f).toInt() })

        for (l in listOf(list, actions)) {
            l.rowH = dp(44); l.gap = dp(8); l.padH = 0; l.padV = 0; l.radius = dpf(6f)
            l.focusPillColor = PILL; l.pageKeys = false
        }
        list.heightOf = { i -> rowH(entries[i]) }
        list.focusable = { i -> entries.getOrNull(i)?.kind != EMPTY }
        list.binder = { c: Canvas, i: Int, r: RectF, f: Boolean -> drawEntry(c, entries[i], r, f) }
        list.onClick = { i -> entries.getOrNull(i)?.let { open(it) } }
        list.onLongClick = { i -> entries.getOrNull(i)?.server?.let { askDelete(it) } }
        list.onMenu = { entries.getOrNull(list.focus)?.server?.let { askDelete(it) } }
        list.onRight = { actions.requestFocus(); true }
        list.onLeft = { true }

        val tA = tp(14f, 0xFFFFFFFF.toInt()).apply { typeface = condensed }
        fun twoLines(t: String) = tA.measureText(t) > dp(112) - dpf(28f)
        actions.heightOf = { i -> acts.getOrNull(i)?.let { if (twoLines(it.first)) dpf(60.5f).toInt() else dp(44) } ?: dp(44) }
        actions.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val t = acts[i].first
            tA.color = if (f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            val w = r.width() - dpf(28f)
            if (twoLines(t)) {
                var n = tA.breakText(t, true, w, null)
                t.lastIndexOf(' ', n).takeIf { it > 0 }?.let { n = it }
                c.line(t.substring(0, n).trimEnd(), r.left + dpf(14f), r.top + dpf(27f), tA)
                c.line(t.substring(n).trimStart(), r.left + dpf(14f), r.top + dpf(43.5f), tA)
            } else c.line(t, r.left + dpf(14f), r.top + dpf(27f), tA)
        }
        actions.onClick = { i -> acts.getOrNull(i)?.second?.invoke() }
        actions.onLeft = { list.requestFocus(); true }
        actions.onRight = { true }

        val back = act.getString(R.string.g_cancel)
        acts = when (mode) {
            RECORDINGS -> listOf(act.getString(R.string.fp_select) to { dir?.let { onPick(it) }; Unit })
            BACKUP -> listOf(act.getString(R.string.fp_save) to { dir?.let { onPick(it) }; Unit })
            else -> emptyList()
        } + listOf(act.getString(R.string.fp_setup_smb) to { setup(NetStorage.SMB) }, act.getString(R.string.fp_setup_sftp) to { setup(NetStorage.SFTP) }, "Google Drive" to { drive() },
            act.getString(R.string.fp_system) to { onSystem() }, back to { act.pop() })
        actions.count = acts.size
        show(volumes.firstOrNull()?.first)
    }

    /** the label of the focused row sits 201.5 dp down (the keyline of 0.4 x height, less 14.5 dp) */
    private fun place(h: Int) {
        val key = (h * 0.4f).toInt()
        (icon.layoutParams as FrameLayout.LayoutParams).topMargin = key - dp(64)
        (texts.layoutParams as FrameLayout.LayoutParams).topMargin = key - dpf(42.5f).toInt()
        val label = key - dpf(14.5f).toInt()
        list.anchorOf = { i -> entries.getOrNull(i)?.let { e -> (label - (rowH(e) - textH(e)) / 2).toInt() } ?: label }
        list.anchor = key - dp(27)
        actions.anchor = key - dp(27)
    }

    private fun drawEntry(c: Canvas, e: Entry, r: RectF, f: Boolean) {
        if (e.kind == EMPTY) {
            tL.color = DIM
            c.line(e.label, r.left + dpf(14f), r.top + dpf(27f), tL)
            return
        }
        val iconTint = if (e.kind == FILE) (if (f) 0xFF5E5F60.toInt() else 0xFFA1A2A3.toInt()) else if (f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        c.drawIcon(if (e.kind == FILE) icFile else icFolder, r.left + dpf(14f), r.centerY() - dpf(16.5f), dpf(32f), iconTint)
        tL.color = if (f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val l = layout(e.label)
        c.save()
        // the text block is centred in the row, its first baseline 14.5 dp under its top (as in a 44 dp row: 27 dp)
        c.translate(r.left + dpf(50f), r.centerY() - textH(e) / 2f + dpf(14.5f) - l.getLineBaseline(0))
        l.drawUpright(c)
        c.restore()
    }

    private fun open(e: Entry) {
        when (e.kind) {
            UP -> { val from = dir; show(parentOf(dir), from) }
            DIR -> show(e.place)
            FILE -> e.place?.let { onPick(it) }
        }
    }

    /** a storage device or a server's root: above it come the roots */
    private fun isRoot(d: String) = volumes.any { it.first == d } || (NetStorage.isNet(d) && NetStorage.pathOf(d).isEmpty())

    private fun parentOf(d: String?): String? = when {
        d == null || isRoot(d) -> null
        NetStorage.isNet(d) -> d.substringBeforeLast('/')
        else -> File(d).parent
    }

    /** "Setup SMB" / "Setup SFTP": the server saved shows among the roots, focused */
    private fun setup(kind: Int) {
        act.push(NetSetupScreen(act, kind) { s -> act.pop(); show(null, NetStorage.place(s, "")) })
    }

    /** the page of the account, or its storage once it is connected */
    private fun drive() {
        val g = com.thoxy.teluma.feature.GoogleDrive
        if (g.connected) { NetStorage.save(g.server); show(null, NetStorage.place(g.server, "")) }
        else SettingsMenu(act).googleDrive { show(null, NetStorage.place(g.server, "")) }
    }

    private fun askDelete(s: NetStorage.Server) {
        act.confirm2(act.getString(R.string.fp_delete_storage_q), s.label, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
            if (s.kind == NetStorage.DRIVE) com.thoxy.teluma.feature.GoogleDrive.disconnect() else NetStorage.remove(s.id)
            show(null)
        }
    }

    /** Shows [d] (null = the storage devices), the focus on [from] when coming back up from it, else on the first row. */
    private fun show(d: String?, from: String? = null) {
        dir = d
        val n = ++listing
        if (d == null) {
            title.text = act.getString(R.string.fp_storage)
            setEntries(volumes.map { (f, name) -> Entry(name, f, DIR) } +
                NetStorage.all().map { Entry(it.label, NetStorage.place(it, ""), DIR, it) }, from)
            return
        }
        title.text = volumes.firstOrNull { it.first == d }?.second ?: NetStorage.label(d).takeIf { NetStorage.isNet(d) && isRoot(d) } ?: NetStorage.nameOf(d)
        if (!NetStorage.isNet(d)) {
            // read off the UI thread (a slow card, a folder of thousands of files); the last list stays until then
            com.thoxy.teluma.App.io.execute {
                val all = (File(d).listFiles() ?: emptyArray()).filter { !it.isHidden }.map { Triple(it.name, it.isDirectory, it.isFile) }
                com.thoxy.teluma.App.main.post { if (n == listing) setEntries(folder(d, all), from) }
            }
            return
        }
        // a network folder: ".." at once, the rest once listed
        setEntries(listOf(Entry("..", null, UP)), null)
        val s = NetStorage.serverOf(d)
        com.thoxy.teluma.App.io.execute {
            val r = try { s?.let { NetStorage.open(it).use { fs -> fs.list(NetStorage.pathOf(d)) } } ?: throw java.io.FileNotFoundException(d) }
                catch (e: Throwable) { e }
            com.thoxy.teluma.App.main.post {
                if (n != listing) return@post
                if (r is Throwable) {
                    act.toast(act.getString(R.string.net_failed, NetSetupScreen.reason(act, r)))
                    if (isRoot(d)) show(null, d) else show(parentOf(d), null)
                } else @Suppress("UNCHECKED_CAST") setEntries(folder(d, (r as List<com.thoxy.teluma.util.remote.RemoteEntry>)
                    .filter { !it.name.startsWith(".") }.map { Triple(it.name, it.dir, !it.dir) }), from)
            }
        }
    }

    /** ".." first, the folders by name, then (restore) the backup files; "No folders" / "No files" when empty */
    private fun folder(d: String, all: List<Triple<String, Boolean, Boolean>>): List<Entry> {
        val out = ArrayList<Entry>()
        out += Entry("..", null, UP)
        val dirs = all.filter { it.second }.sortedBy { it.first.lowercase() }
        val types = when (mode) { RESTORE -> setOf(com.thoxy.teluma.feature.Backup.EXT.removePrefix(".")); SUBTITLE -> SUB_TYPES; IMAGE -> IMAGES; else -> emptySet() }
        val files = if (types.isEmpty()) emptyList() else all.filter { it.third && it.first.substringAfterLast('.', "").lowercase() in types }.sortedBy { it.first.lowercase() }
        dirs.forEach { out += Entry(it.first, NetStorage.join(d, it.first), DIR) }
        files.forEach { out += Entry(it.first, NetStorage.join(d, it.first), FILE) }
        if (dirs.isEmpty() && files.isEmpty()) out += Entry(act.getString(if (types.isNotEmpty()) R.string.fp_no_files else R.string.f_no_folders), null, EMPTY)
        return out
    }

    private fun setEntries(out: List<Entry>, from: String?) {
        entries = out
        list.count = out.size
        list.relayoutRows()
        list.setFocus(from?.let { f -> out.indexOfFirst { it.place == f } }?.takeIf { it >= 0 } ?: 0)
        list.requestFocus()
    }

    /** the internal storage first, then every mounted card or drive, with the names the system gives them */
    private fun volumes(): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        val sm = act.getSystemService(StorageManager::class.java)
        if (Build.VERSION.SDK_INT >= 30 && sm != null) {
            for (v in sm.storageVolumes) if (v.state == Environment.MEDIA_MOUNTED) v.directory?.let { out += it to v.getDescription(act) }
        }
        if (out.isEmpty()) {
            out += Environment.getExternalStorageDirectory() to act.getString(R.string.fp_storage)
            act.getExternalFilesDirs(null).filterNotNull().mapNotNull { f -> generateSequence(f) { it.parentFile }.firstOrNull { it.name == "Android" }?.parentFile }
                .filter { p -> out.none { it.first == p } && p.isDirectory }.forEach { out += it to it.name }
        }
        return out
    }

    private var shown = false
    /** opens with the focus on the first row of the list */
    override fun onShow() { if (!shown) { shown = true; root.post { list.requestFocus() } } }

    /** Back goes up one folder (the focus on the one left); on a storage device, or above, it closes the picker */
    override fun onBack(): Boolean {
        val d = dir ?: return false
        if (volumes.any { it.first == d }) return false
        show(parentOf(d), d)
        return true
    }

    override fun onKey(e: KeyEvent): Boolean = false
}
