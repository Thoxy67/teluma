package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.R
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.visible

/**
 * The frame of the screens of the touch interface: it can leave a box of its own uncovered ([hole]), where the
 * video, which lies under the screens, shows through (the mini player).
 */
class ScreensFrame(ctx: android.content.Context) : FrameLayout(ctx) {
    /** in this view's coordinates; empty = none */
    val hole = Rect()

    override fun dispatchDraw(c: Canvas) {
        if (hole.isEmpty) { super.dispatchDraw(c); return }
        c.save()
        c.clipOutRect(hole)
        super.dispatchDraw(c)
        c.restore()
    }
}

/**
 * The mini player of the touch interface (docs/mobile.md): a channel playing on TV keeps playing in a small box in the
 * corner while another section is shown (Search, Sport, Movies...). Tap: back to TV (to the player when TV has no room
 * for the video); the cross stops playback. Pages without the navigation (a film's page, the player) do not have it:
 * the channel is suspended there as before and comes back with the section.
 */
@SuppressLint("ViewConstructor")
class MiniPlayer(private val act: MainActivity, private val screens: ScreensFrame) {
    val view = FrameLayout(act).apply {
        visibility = View.GONE
        isClickable = true
        contentDescription = act.getString(R.string.tv)
        foreground = GradientDrawable().apply { setColor(0); setStroke(dp(1), 0x40FFFFFF); cornerRadius = dp(4).toFloat() }
        setOnClickListener { open() }
    }
    private val close = act.iconButton(R.drawable.ic_cancel, act.getString(R.string.km_a_stop), size = 40) { act.stopMini() }.apply {
        elevation = dp(2).toFloat()
    }
    private val rect = Rect()

    init {
        view.addView(close, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); marginEnd = dp(4) })
    }

    /** the screen on top is a section of the navigation other than TV (or a page of TV: a channel's schedule), while a channel plays */
    fun wanted(s: Screen?, playing: Playing?): Boolean =
        !act.isTv && s != null && s.navSection != Section.NONE && (s.navSection != Section.TV || s is ChannelSchedule) && !act.isInPictureInPictureMode &&
            (playing == null || playing.kind != Playing.VOD)

    /** shown when [wanted] and something plays; [out] gets its box in the root's coordinates (empty when hidden) */
    fun sync(on: Boolean, out: Rect) {
        out.setEmpty()
        if (!on || screens.width == 0) { hide(); return }
        val w = minOf(dp(if (act.isTablet) 320 else 208), (screens.width * 0.55f).toInt())
        val h = w * 9 / 16
        val m = dp(12)
        // tablet Settings show their pages on the right: the box goes to the left, over the list (mirrored right to left)
        val left = (act.top as? DockHost)?.dock?.isShown == true
        val x = if (left != com.thoxy.teluma.util.Rtl.on) m else screens.width - w - m
        rect.set(x, screens.height - h - m, x + w, screens.height - m)
        if (screens.hole != rect) { screens.hole.set(rect); screens.invalidate() }
        out.set(rect)
        act.root.offsetDescendantRectToMyCoords(screens, out)
        val lp = view.layoutParams as FrameLayout.LayoutParams
        if (lp.width != out.width() || lp.height != out.height() || lp.leftMargin != out.left || lp.topMargin != out.top) {
            lp.width = out.width(); lp.height = out.height(); lp.leftMargin = out.left; lp.topMargin = out.top
            // a place on the screen, already on its side
            //noinspection RtlHardcoded
            lp.gravity = Gravity.TOP or Gravity.LEFT
            view.layoutParams = lp
        }
        view.visible(true)
    }

    fun hide() {
        if (!screens.hole.isEmpty) { screens.hole.setEmpty(); screens.invalidate() }
        view.visible(false)
    }

    private fun open() {
        val was = act.playing
        act.openSection(Section.TV)
        // a phone held sideways has no room for the video on TV: the player (the channel suspended meanwhile comes back)
        if (act.top?.video == Screen.VIDEO_NONE && was != null) act.push(act.player())
    }
}
