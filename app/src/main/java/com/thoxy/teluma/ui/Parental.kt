package com.thoxy.teluma.ui

import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp

/**
 * Runs [action] if nothing is locked; otherwise asks for the PIN first.
 * Locked channels and groups come here already cleared by [Repo.isLocked] while the session is unlocked
 * ("Don't require PIN after unlocking"); the other gates (settings, options) follow the same choice unless
 * "Don't require for channels only" is on.
 */
fun MainActivity.withPin(locked: Boolean, cancelled: () -> Unit = {}, action: () -> Unit) {
    val p = App.prefs
    if (!locked || p.pin.isEmpty() || !p.parental) { action(); return }
    if ((Repo.unlocked || Repo.unlockedSwitch) && !p.pinOnlyChannels) { action(); return }
    enterPin(getString(R.string.pin_enter), cancelled) {
        when (p.pinKeep) { 1 -> Repo.unlockedSwitch = true; 2 -> Repo.unlocked = true }
        action()
    }
}

/**
 * Something else than playing is done with channel [c] (recording it, a multiview screen, another app): the PIN first
 * when it is locked, unless it is the channel on screen. What plays in the player is asked for in Playback.play itself.
 */
fun MainActivity.watchGate(c: com.thoxy.teluma.data.Channel?, action: () -> Unit) {
    val cur = playing?.takeIf { it.admitted }?.channel
    withPin(c != null && com.thoxy.teluma.player.Playback.needsPin(Repo.isLocked(c), false, cur != null && cur.same(c)), action = action)
}

/** Time left (ms) of a block of the PIN entry that ends at [until]; a clock set back must not make it longer than it is. */
internal fun pinBlockLeft(until: Long, now: Long): Long = (until - now).coerceIn(0, PIN_BLOCK_SEC * 1000L)

/** the same block on the clock that nobody can set, for as long as the app runs */
private var pinBlockedUntil = 0L

/**
 * Asks for the current PIN with the chosen input method; five wrong codes block the entry for a while. The count and
 * the block are kept (seconds of the day's clock): closing the app does not give five more tries. [cancelled]: no code was given.
 */
fun MainActivity.enterPin(title: String, cancelled: () -> Unit = {}, ok: () -> Unit) {
    val left = maxOf(pinBlockLeft(App.prefs.i("pin_block", 0) * 1000L, System.currentTimeMillis()), pinBlockedUntil - android.os.SystemClock.elapsedRealtime())
    if (left > 0) { toast(getString(R.string.pin_blocked, ((left + 999) / 1000).toInt())); cancelled(); return }
    askPinAny(title, cancelled) { pin ->
        if (App.prefs.pinIs(pin)) { App.prefs.setI("pin_fails", 0); ok(); return@askPinAny }
        Haptics.refused(window.decorView)
        val fails = App.prefs.i("pin_fails", 0) + 1
        if (fails >= 5) {
            App.prefs.setI("pin_fails", 0)
            App.prefs.setI("pin_block", (System.currentTimeMillis() / 1000).toInt() + PIN_BLOCK_SEC)
            pinBlockedUntil = android.os.SystemClock.elapsedRealtime() + PIN_BLOCK_SEC * 1000L
            toast(getString(R.string.pin_blocked, PIN_BLOCK_SEC)); cancelled()
        } else { App.prefs.setI("pin_fails", fails); enterPin(getString(R.string.pin_wrong), cancelled, ok) }
    }
}

private const val PIN_BLOCK_SEC = 30

/** New PIN, typed twice. */
fun MainActivity.createPin(title: String, done: () -> Unit) {
    askPinAny(title) { a ->
        askPinAny(getString(R.string.pin_confirm)) { b ->
            if (a == b) { App.prefs.pin = a; done() } else { Haptics.refused(window.decorView); createPin(getString(R.string.pin_mismatch), done) }
        }
    }
}

/** PIN entry with the method of Settings > Parental controls: the four wheels (for the keys of a remote) or the keyboard, always it on touch. */
fun MainActivity.askPinAny(title: String, cancelled: () -> Unit = {}, done: (String) -> Unit) {
    // one question at a time: a later one (another channel asked for meanwhile) takes the place of the first
    pinDialog?.takeIf { it.isShowing }?.dismiss()
    pinDialog = if (App.prefs.pinMethod == 1 || !isTv) askPin(title, cancelled, done) else askPinWheel(title, cancelled, done)
}

/** Keyboard entry: four digits typed in a field. */
fun MainActivity.askPin(title: String, cancelled: () -> Unit = {}, done: (String) -> Unit): android.app.Dialog {
    val e = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        setTextColor(T.TEXT); textSize = 22f; gravity = Gravity.CENTER
        filters = arrayOf(android.text.InputFilter.LengthFilter(4))
    }
    val box = FrameLayout(this).apply { setPadding(dp(40), dp(8), dp(40), 0); addView(e) }
    val d = android.app.AlertDialog.Builder(this).setTitle(title).setView(box)
        .setPositiveButton(android.R.string.ok) { _, _ -> e.text.toString().let { if (it.length == 4) done(it) else cancelled() } }
        .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled() }
        .setOnCancelListener { cancelled() }.show()
    e.requestFocus()
    return d
}

/**
 * PIN creation card of the reference guide ("Manage locking", "Lock channel" without a PIN), measured at 1920x1080:
 * 340 dp wide card, title 20 dp medium on two lines, four digit wheels 41 dp apart. Up / Down turn the wheel,
 * Left / Right change wheel, OK goes to the next wheel and accepts on the last one, Back cancels.
 */
fun MainActivity.askPinWheel(title: String, cancelled: () -> Unit = {}, done: (String) -> Unit): android.app.Dialog {
    val d = android.app.Dialog(this)
    d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val digits = IntArray(4)
    var col = 0
    val v = object : android.view.View(this) {
        val tTitle = com.thoxy.teluma.util.tp(20f, 0xFFFFFFFF.toInt()).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        // measured on the reference: the four digits in one grey (the focused one is not lit), its neighbours dimmer
        val tCur = com.thoxy.teluma.util.tp(24f, 0xFFBDBEBF.toInt()); val tSel = tCur; val tDim = com.thoxy.teluma.util.tp(24f, 0xFF707274.toInt())
        val card = com.thoxy.teluma.util.fill(SidePanel.BODY)
        val text = android.text.StaticLayout.Builder.obtain(title, 0, title.length, tTitle, dp(292)).setMaxLines(3).build()
        init { isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false }
        /** OK: the next wheel, the PIN on the last one */
        fun next() { if (col < 3) { col++; invalidate() } else { d.dismiss(); done(digits.joinToString("")) } }
        val nodes = DrawnNodes(this, object : WheelItems(4) {
            override val current get() = col
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                val x = com.thoxy.teluma.util.dpf(108f) + id * com.thoxy.teluma.util.dpf(41f)
                out.set(x - com.thoxy.teluma.util.dpf(20f), com.thoxy.teluma.util.dpf(125f), x + com.thoxy.teluma.util.dpf(20f), com.thoxy.teluma.util.dpf(187.5f))
                return id in 0..3
            }
            override fun label(id: Int) = getString(R.string.sr_digit, id + 1, 4)
            override fun state(id: Int) = digits.getOrNull(id)?.toString()
            override fun turn(id: Int, dir: Int): Boolean {
                if (digits[id] + dir !in 0..9) return false
                col = id; digits[id] += dir; invalidate(); return true
            }
            override fun click(id: Int, long: Boolean) { col = id; next() }
        })
        override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(dp(340), dp(256))
        override fun onDraw(c: android.graphics.Canvas) {
            c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), com.thoxy.teluma.util.dpf(8f), com.thoxy.teluma.util.dpf(8f), card)
            c.save(); c.translate(dp(24).toFloat(), dp(20).toFloat()); text.draw(c); c.restore()
            val cy = com.thoxy.teluma.util.dpf(156.25f); val step = com.thoxy.teluma.util.dpf(62.5f)
            for (i in 0 until 4) {
                val cx = com.thoxy.teluma.util.dpf(108f) + i * com.thoxy.teluma.util.dpf(41f)
                fun put(n: Int, y: Float, p: android.text.TextPaint) { val s = n.toString(); c.drawText(s, cx - p.measureText(s) / 2, y - (p.descent() + p.ascent()) / 2, p) }
                put(digits[i], cy, if (i == col) tSel else tCur)
                // the wheels stop at 0 and 9 (no neighbour past them), as on the reference
                if (i == col) { if (digits[i] < 9) put(digits[i] + 1, cy + step, tDim); if (digits[i] > 0) put(digits[i] - 1, cy - step, tDim) }
            }
            nodes.drawn()
        }
        override fun onKeyDown(k: Int, e: android.view.KeyEvent): Boolean {
            when (k) {
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (digits[col] < 9) { digits[col]++; nodes.changed(col) }
                android.view.KeyEvent.KEYCODE_DPAD_UP -> if (digits[col] > 0) { digits[col]--; nodes.changed(col) }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (col > 0) col--
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (col < 3) col++
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (e.repeatCount == 0) next()
                in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> {
                    digits[col] = k - android.view.KeyEvent.KEYCODE_0
                    if (col < 3) col++
                }
                else -> return super.onKeyDown(k, e)
            }
            invalidate(); return true
        }
    }
    // said by a screen reader when the card opens
    d.setTitle(title)
    d.setContentView(v)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(dp(340),android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.6f)
    }
    d.setOnCancelListener { cancelled() }
    d.show()
    v.requestFocus()
    return d
}
