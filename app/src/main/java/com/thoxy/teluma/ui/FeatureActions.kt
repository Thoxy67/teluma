package com.thoxy.teluma.ui

import android.os.Build
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.Backup
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.feature.SeriesRules
import com.thoxy.teluma.util.Http
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time

// What the user sees of the features in com.thoxy.teluma.feature: confirmations, popups, file pickers.
// The features themselves know nothing about screens, so another interface can drive them the same way.

fun MainActivity.toggleMyList(e: Db.ListEntry, done: (() -> Unit)? = null) =
    MyList.toggle(e) { on -> Haptics.done(window.decorView); toast(getString(if (on) R.string.mylist_added else R.string.mylist_removed)); done?.invoke() }

/** [admitted]: the PIN of a locked channel was asked for already */
fun MainActivity.recordNow(c: Channel, p: Program?, admitted: Boolean = false): Unit = if (!admitted) watchGate(c) { recordNow(c, p, true) } else recordWarning { Recorder.recordNow(this, c, p) { Haptics.done(window.decorView); toast(getString(if (p != null) R.string.rec_until_end else R.string.rec_one_hour)) } }

/** A programme already broadcast, taken from the channel's archive. */
fun MainActivity.recordPast(c: Channel, p: Program) = watchGate(c) { recordWarning { Recorder.recordPast(this, c, p) { Haptics.done(window.decorView); toast(getString(R.string.rec_archive_started)) } } }

fun MainActivity.scheduleRecording(c: Channel, p: Program) = watchGate(c) { recordWarning { Recorder.schedule(this, c, p) { Haptics.done(window.decorView); toast(getString(R.string.recording_scheduled)); askExactAlarms() } } }

/** Records every coming airing of [p]'s title on [c], or forgets the series (asked first: its planned recordings go too). */
fun MainActivity.toggleSeries(c: Channel, p: Program) {
    val rule = SeriesRules.ruleFor(c, p.title)
    if (rule != null) { removeSeries(rule); return }
    watchGate(c) { recordWarning { SeriesRules.add(c, p.title) { n -> Haptics.done(window.decorView); toast(getString(R.string.rec_series_on, n)); askExactAlarms() } } }
}

fun MainActivity.removeSeries(rule: Db.RecRule) =
    confirm2(getString(R.string.rec_series_off_q), rule.title, getString(R.string.rec_stop), getString(R.string.v_cancel)) { SeriesRules.remove(rule) { refreshPanels() } }

/**
 * Before a recording, until "Don't show again" is ticked, the reference warns that recording may not work everywhere
 * (measured at 1920 x 1080: the 528 dp card of its dialogs, the message, the box, then Settings on the left, Cancel and
 * Record on the right; the box has the focus).
 */
fun MainActivity.recordWarning(go: () -> Unit) {
    if (App.prefs.b("rec_warned", false)) { go(); return }
    val d = android.app.Dialog(this)
    d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val scale = com.thoxy.teluma.util.textScale
    fun text(t: String, size: Float, color: Int) = android.widget.TextView(this).apply {
        text = t; setTextColor(color); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, com.thoxy.teluma.util.dpf(size) * scale)
    }
    val focusBg = { android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply { setColor(T.pill(SidePanel.PILL)); cornerRadius = com.thoxy.teluma.util.dpf(8f) })
    } }
    // the reference's dialog buttons: 14 sp, 16 dp on each side (its 5.4 style states both)
    fun button(t: String, run: () -> Unit) = text(t, 14f, 0xFFFFFFFF.toInt()).apply {
        isFocusable = true; isFocusableInTouchMode = true; isClickable = true
        gravity = android.view.Gravity.CENTER
        setPadding(com.thoxy.teluma.util.dp(16), 0, com.thoxy.teluma.util.dp(16), 0)
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(T.onPill(0xFF000000.toInt()), 0xFFFFFFFF.toInt())))
        background = focusBg()
        setOnClickListener { d.dismiss(); run() }
    }
    val box = android.widget.CheckBox(this).apply {
        text = getString(R.string.dont_show_again); setTextColor(0xFFA7A8A9.toInt())
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, com.thoxy.teluma.util.dpf(16f) * scale)
        buttonTintList = android.content.res.ColorStateList.valueOf(0xFFA7A8A9.toInt())
        isFocusable = true
    }
    fun remember() { if (box.isChecked) App.prefs.setB("rec_warned", true) }
    val card = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        background = android.graphics.drawable.GradientDrawable().apply { setColor(SidePanel.BODY); cornerRadius = com.thoxy.teluma.util.dpf(12f) }
        setPaddingRelative(com.thoxy.teluma.util.dp(24),com.thoxy.teluma.util.dp(20), com.thoxy.teluma.util.dp(12), com.thoxy.teluma.util.dp(12))
        addView(text(getString(R.string.rec_warning), 16f, 0xFFA7A8A9.toInt()), android.widget.LinearLayout.LayoutParams(-1, -2).apply { marginEnd = com.thoxy.teluma.util.dp(12) })
        addView(box, android.widget.LinearLayout.LayoutParams(-2, com.thoxy.teluma.util.dp(32)).apply { topMargin = com.thoxy.teluma.util.dp(16) })
        addView(android.widget.LinearLayout(this@recordWarning).apply {
            addView(button(getString(R.string.settings)) { remember(); SettingsMenu(this@recordWarning).recordings() }, android.widget.LinearLayout.LayoutParams(-2, dialogButtonH(com.thoxy.teluma.util.dp(36))))
            addView(android.view.View(this@recordWarning), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
            addView(button(getString(android.R.string.cancel)) { remember() }, android.widget.LinearLayout.LayoutParams(-2, dialogButtonH(com.thoxy.teluma.util.dp(36))))
            addView(button(getString(R.string.rec_warning_ok)) { remember(); go() }, android.widget.LinearLayout.LayoutParams(-2, dialogButtonH(com.thoxy.teluma.util.dp(36))))
        }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = com.thoxy.teluma.util.dp(4); marginStart = -com.thoxy.teluma.util.dp(12) })
    }
    d.setContentView(card)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(dialogW(com.thoxy.teluma.util.dp(528)), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.6f)
    }
    d.show()
    box.requestFocus()
}


/**
 * Android 12+: reminders and scheduled recordings are on time only with the "alarms & reminders" access.
 * The system page is opened once, the first time something is scheduled without it.
 */
private fun MainActivity.askExactAlarms() {
    if (android.os.Build.VERSION.SDK_INT < 31 || App.prefs.b("exact_asked", false)) return
    if (getSystemService(android.app.AlarmManager::class.java)?.canScheduleExactAlarms() != false) return
    App.prefs.setB("exact_asked", true)
    try { startActivity(android.content.Intent(EXACT_ALARM_SETTINGS, android.net.Uri.parse("package:$packageName"))) } catch (_: Throwable) {}
}

/** Sets the reminder of a coming programme, or removes it when it has one. */
fun MainActivity.toggleReminder(c: Channel, p: Program) {
    // reference: without the "alarms & reminders" access no reminder is set; it asks for the access instead
    // and without "display over other apps" it asks for that one (checked after the alarms, as the reference does)
    if (exactAlarms() && overlays()) { doToggleReminder(c, p); return }
    Reminders.all { l -> when {
        Reminders.has(c, p, l) -> doToggleReminder(c, p)
        !exactAlarms() -> askExactAlarmsDialog()
        else -> askOverlayDialog()
    } }
}

private fun MainActivity.overlays() = android.provider.Settings.canDrawOverlays(this)

/** The reference's message-only dialog for the "display over other apps" access: Cancel, or Settings to its system page. */
private fun MainActivity.askOverlayDialog() =
    confirm2("", getString(R.string.overlay_q), getString(R.string.settings), getString(R.string.v_cancel)) {
        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName"))) } catch (_: Throwable) {}
    }

private fun MainActivity.doToggleReminder(c: Channel, p: Program) =
    Reminders.toggle(this, c, p) { added -> Haptics.done(window.decorView); toast(getString(if (added) R.string.reminder_added else R.string.reminder_deleted)); if (added) askExactAlarms() }

private fun MainActivity.exactAlarms() = android.os.Build.VERSION.SDK_INT < 31 ||
    getSystemService(android.app.AlarmManager::class.java)?.canScheduleExactAlarms() != false

/** Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM (Android 12) by its value: the page is only opened from Android 12 on ([exactAlarms]). */
private const val EXACT_ALARM_SETTINGS = "android.settings.REQUEST_SCHEDULE_EXACT_ALARM"

/** The reference's dialog: Cancel, or Settings to the system page of the access. */
private fun MainActivity.askExactAlarmsDialog() =
    confirm2("", getString(R.string.exact_alarms_q), getString(R.string.settings), getString(R.string.v_cancel)) {
        try { startActivity(android.content.Intent(EXACT_ALARM_SETTINGS, android.net.Uri.parse("package:$packageName"))) } catch (_: Throwable) {}
    }

/**
 * A reminder is due while the app is in front: popup with Watch / Watch later / Dismiss. The default action of
 * Settings > Other > Reminders has the focus and runs by itself when the popup timeout is over ("None" keeps the popup).
 */
fun MainActivity.showReminder(r: Db.Reminder) {
    val c = Repo.channel(r.pl, r.ch)
    fun watch() { if (c != null) { playChannel(c, null); if (top?.isPlayer != true) push(player()) } }
    fun later() = Reminders.snooze(this, r)
    var answered = false
    val entries = listOf<() -> Unit>({ watch() }, { later() }, { })
    val shown = SidePanel(this, getString(R.string.reminder), listOf(
        MenuItem(r.title, r.chName + " · " + Time.range(r.start, r.stop), info = true),
        MenuItem(getString(R.string.v_watch), icon = R.drawable.ic_tv, enabled = c != null, row = true) { answered = true; watch() },
        MenuItem(getString(R.string.r_watch_later)) { answered = true; later() },
        MenuItem(getString(R.string.r_dismiss)) { answered = true },
    ), initial = 1 + App.prefs.reminderAction.coerceIn(0, 2))
    shown.show()
    val sec = App.prefs.reminderTimeout
    if (sec > 0) App.main.postDelayed({
        if (!answered && panelOpen(shown)) { shown.close(); entries[App.prefs.reminderAction.coerceIn(0, 2)]() }
    }, sec * 1000L)
}

/**
 * Folders and files outside the app need the "all files" access (Android 11+) or the storage permission (before):
 * like the reference, a card asks for it and "Settings" opens the system page; [then] runs once it is there.
 */
fun MainActivity.withAllFiles(then: () -> Unit) {
    val ok = if (Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager()
        else checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    if (ok) { then(); return }
    if (Build.VERSION.SDK_INT < 30) { withPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) { if (it) then() }; return }
    confirm("", getString(R.string.f_all_files, getString(R.string.app_name)), getString(R.string.settings)) {
        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:$packageName"))) }
        catch (_: Throwable) { try { startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Throwable) {} }
    }
}

/**
 * What a picker of the system is opened for. The app can be killed while it is in front (little memory): what waited
 * for the answer is gone, but Android starts the app again with the choice, and this says where it goes ([takePicked]).
 */
object Picked {
    const val PLAYLIST = "playlist"
    const val RESTORE = "restore"
    const val BACKUP = "backup"
    const val LOGOS = "logos"
    const val RECORDINGS = "recordings"
    /** (given up when the app was closed under the picker: the film is gone) */
    const val SUBTITLE = "subtitle"
    const val IMAGE = "image"
}

/** The choice [uri] of a picker opened for [what] ([Picked]) by an app killed since: the step it belongs to opens again with it. */
fun MainActivity.takePicked(what: String, uri: String) {
    when (what) {
        Picked.PLAYLIST -> push(WizardScreen(this, first = Repo.playlist == null).also { it.openLocal(uri) })
        Picked.RESTORE -> askRestore(uri) {}
        Picked.BACKUP -> saveBackup { contentResolver.openOutputStream(android.net.Uri.parse(uri)) }
        Picked.LOGOS, Picked.RECORDINGS -> push(FolderScreen(this, logos = what == Picked.LOGOS).also { it.openChosen(uri) })
    }
}

private fun MainActivity.saveBackup(open: () -> java.io.OutputStream?) {
    val wait = progress(getString(R.string.bk_creating))
    App.io.execute {
        var full: String? = null
        // (what is to be written first: a file is opened only for it)
        val ok = try { Backup.write(this).toByteArray().let { b -> open()?.use { it.write(b) } != null } } catch (e: Throwable) { if (e is com.thoxy.teluma.util.drive.DriveFull) full = e.message; false }
        App.main.post { wait.dismiss(); toast(full ?: getString(if (ok) R.string.bk_created else R.string.bk_failed)) }
    }
}

/**
 * Settings > General > Backup: the reference's folder picker, then the file written there (or where the system picker says).
 * Behind the PIN: the file holds the accounts.
 */
fun MainActivity.exportBackup() = withPin(App.prefs.parental) { withAllFiles {
    push(FilePickerScreen(this, FilePickerScreen.BACKUP, onPick = { dir ->
        pop()
        val name = Backup.fileName(this)
        saveBackup { if (com.thoxy.teluma.feature.NetStorage.isNet(dir)) com.thoxy.teluma.feature.NetStorage.write(com.thoxy.teluma.feature.NetStorage.join(dir, name))
            else java.io.FileOutputStream(java.io.File(dir, name)) }
    }, onSystem = {
        if (!createFile(Backup.fileName(this), Picked.BACKUP) { uri -> pop(); saveBackup { contentResolver.openOutputStream(uri) } }) toast(getString(R.string.fp_no_system))
    }))
} }

/**
 * Settings > General > Restore: the reference's "Backup file" step (address, clipboard or a local file), then the
 * confirmation. Behind the PIN: a backup without one would take the parental control away.
 */
fun MainActivity.restoreBackup() = withPin(App.prefs.parental) {
    push(WizardScreen(this, false, onRestore = { source, close -> askRestore(source, close) }))
}

/** A backup file was chosen ([source]: a path, a net:// place of a network storage, a content:// or an http address); [close] takes the steps away. */
private fun MainActivity.askRestore(source: String, close: () -> Unit) {
    close()
    confirm(getString(R.string.rs_question), getString(R.string.rs_message), getString(R.string.rs_restore)) {
        val wait = progress(getString(R.string.rs_restoring))
        App.io.execute {
            val ok = try { Backup.read(this, when {
                source.startsWith("/") -> java.io.File(source).readText()
                com.thoxy.teluma.feature.NetStorage.isNet(source) -> com.thoxy.teluma.feature.NetStorage.readText(source)
                else -> Http.text(source)
            }); true } catch (_: Throwable) { false }
            App.main.post {
                wait.dismiss()
                if (!ok) { toast(getString(R.string.rs_failed)); return@post }
                // like the reference the app starts again on the restored data, then downloads the playlists and guides
                Repo.load(App.prefs.playlistId) {
                    restartUi()
                    toast(getString(R.string.rs_done))
                    fun next(l: List<com.thoxy.teluma.data.Playlist>) { l.firstOrNull()?.let { pl -> Repo.sync(pl) { next(l.drop(1)) } } }
                    next(Repo.playlists().sortedBy { if (it.id == Repo.playlist?.id) 0 else 1 })
                }
            }
        }
    }
}
