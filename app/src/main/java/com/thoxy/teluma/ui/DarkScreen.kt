package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.style

/**
 * "Screen off, sound on" (Teluma addition): what plays goes on without its pictures, under a black screen. Any key or a
 * touch brings them back; the volume and the playback keys work in the dark.
 */
class DarkScreen(private val act: MainActivity, private val root: FrameLayout) {
    val on get() = cover.parent != null

    private val hint = TextView(act).apply { style(15f, 0xFF9E9FA0.toInt()); gravity = Gravity.CENTER; text = act.getString(R.string.p_screen_off_hint) }

    @SuppressLint("ClickableViewAccessibility")
    private val cover = FrameLayout(act).apply {
        setBackgroundColor(0xFF000000.toInt())
        contentDescription = hint.text
        addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { setMargins(dp(24), 0, dp(24), 0) })
        setOnClickListener { off() }
    }

    /** the brightness the window had (a swipe of the player may have set one) */
    private var brightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    /** the key that lit the screen up: the rest of its press does nothing else */
    private var waking = -1

    fun start() {
        if (on || act.playing == null) return
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
        hint.animate().cancel(); hint.alpha = 1f
        hint.animate().alpha(0f).setStartDelay(3_000).setDuration(800).start()
        DrawnNodes.announce(cover, hint.text.toString())
        // a TV has no brightness of its own to turn down: its picture is black
        if (!act.isTv) { brightness = act.window.attributes.screenBrightness; light(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF) }
        hold()
    }

    /** Another player or another stream: no pictures either. */
    fun hold() { if (on) act.engine?.setVideoEnabled(false) }

    fun off() {
        if (!on) return
        root.removeView(cover)
        if (!act.isTv) light(brightness)
        act.engine?.setVideoEnabled(true)
    }

    private fun light(v: Float) { act.window.attributes = act.window.attributes.apply { screenBrightness = v } }

    /** True when [e] was for the dark screen. */
    fun key(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) waking = -1
        if (e.keyCode == waking) { if (e.action == KeyEvent.ACTION_UP) waking = -1; return true }
        if (!on || e.keyCode in THROUGH) return false
        if (e.action == KeyEvent.ACTION_DOWN) { waking = e.keyCode; off() }
        return true
    }

    private companion object {
        val THROUGH = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_MUTE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)
    }
}
