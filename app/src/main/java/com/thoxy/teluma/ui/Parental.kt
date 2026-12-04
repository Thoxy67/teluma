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
fun MainActivity.withPin(locked: Boolean, action: () -> Unit) {
    val p = App.prefs
    if (!locked || p.pin.isEmpty() || !p.parental) { action(); return }
    if ((Repo.unlocked || Repo.unlockedSwitch) && !p.pinOnlyChannels) { action(); return }
    enterPin(getString(R.string.pin_enter)) {
        when (p.pinKeep) { 1 -> Repo.unlockedSwitch = true; 2 -> Repo.unlocked = true }
        action()
    }
}

private var pinFails = 0
private var pinBlockedUntil = 0L

/** Asks for the current PIN with the chosen input method; five wrong codes block the entry for a while. */
fun MainActivity.enterPin(title: String, ok: () -> Unit) {
    val left = pinBlockedUntil - android.os.SystemClock.elapsedRealtime()
    if (left > 0) { toast(getString(R.string.pin_blocked, ((left + 999) / 1000).toInt())); return }
    askPinAny(title) { pin ->
        if (pin == App.prefs.pin) { pinFails = 0; ok() }
        else if (++pinFails >= 5) {
            pinFails = 0; pinBlockedUntil = android.os.SystemClock.elapsedRealtime() + PIN_BLOCK_SEC * 1000L
            toast(getString(R.string.pin_blocked, PIN_BLOCK_SEC))
        } else enterPin(getString(R.string.pin_wrong), ok)
    }
}

private const val PIN_BLOCK_SEC = 30

/** New PIN, typed twice. */
fun MainActivity.createPin(title: String, done: () -> Unit) {
    askPinAny(title) { a ->
        askPinAny(getString(R.string.pin_confirm)) { b ->
            if (a == b) { App.prefs.pin = a; done() } else createPin(getString(R.string.pin_mismatch), done)
        }
    }
}

/** PIN entry with the method of Settings > Parental controls: the four wheels or the keyboard. */
fun MainActivity.askPinAny(title: String, done: (String) -> Unit) =
    if (App.prefs.pinMethod == 1) askPin(title, done) else askPinWheel(title, done)

/** Keyboard entry: four digits typed in a field. */
fun MainActivity.askPin(title: String, done: (String) -> Unit) {
    val e = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        setTextColor(T.TEXT); textSize = 22f; gravity = Gravity.CENTER
        filters = arrayOf(android.text.InputFilter.LengthFilter(4))
    }
    val box = FrameLayout(this).apply { setPadding(dp(40), dp(8), dp(40), 0); addView(e) }
    android.app.AlertDialog.Builder(this).setTitle(title).setView(box)
        .setPositiveButton(android.R.string.ok) { _, _ -> e.text.toString().takeIf { it.length == 4 }?.let(done) }
        .setNegativeButton(android.R.string.cancel, null).show()
    e.requestFocus()
}

/**
 * PIN creation card of the reference guide ("Manage locking", "Lock channel" without a PIN), measured at 1920x1080:
 * 340 dp wide card, title 20 dp medium on two lines, four digit wheels 41 dp apart. Up / Down turn the wheel,
 * Left / Right change wheel, OK goes to the next wheel and accepts on the last one, Back cancels.
 */
fun MainActivity.askPinWheel(title: String, done: (String) -> Unit) {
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
        }
        override fun onKeyDown(k: Int, e: android.view.KeyEvent): Boolean {
            when (k) {
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (digits[col] < 9) digits[col]++
                android.view.KeyEvent.KEYCODE_DPAD_UP -> if (digits[col] > 0) digits[col]--
                android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (col > 0) col--
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (col < 3) col++
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (e.repeatCount == 0) { if (col < 3) col++ else { d.dismiss(); done(digits.joinToString("")) } }
                in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> {
                    digits[col] = k - android.view.KeyEvent.KEYCODE_0
                    if (col < 3) col++
                }
                else -> return super.onKeyDown(k, e)
            }
            invalidate(); return true
        }
    }
    d.setContentView(v)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(dp(340), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.6f)
    }
    d.show()
    v.requestFocus()
}
