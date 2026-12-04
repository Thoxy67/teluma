package com.thoxy.teluma.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator

/**
 * The one motion of the Teluma logo (ours, not the reference's): while the grid and the white stem are already there,
 * the three cells of the T bar light up one after the other, red, green, blue, from left to right.
 * Each cell fades in over [CELL] ms, [STAGGER] ms after the one before: [DURATION] ms in all. No scale, no bounce, no glow.
 *
 * The same timing drives the splash screen of Android 12+ (res/drawable/logo_splash.xml, kept in step by hand),
 * the welcome screen, the heading of the main menus (with the bar of the wordmark's T) and the add-a-playlist assistant.
 * With "Remove animations" (animator duration scale 0) nothing moves: the logo simply shows.
 * Nothing is allocated while it runs: one animator per logo, the drawing reuses its paint and rectangle.
 */
class LogoAnim(private val target: () -> Unit) {
    constructor(view: android.view.View) : this({ view.invalidate() })

    private val anim = ValueAnimator.ofFloat(0f, DURATION.toFloat()).apply {
        duration = DURATION
        interpolator = LinearInterpolator()
        addUpdateListener { target() }
    }

    val running get() = anim.isRunning

    /** Plays the motion from its start (nothing when animations are off). */
    fun play() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        anim.start()
        target()
    }

    fun stop() { if (anim.isRunning) anim.end() }

    /** How lit the bar cell [i] (0 red, 1 green, 2 blue) is: 0 to 1. */
    fun cell(i: Int): Float {
        if (!anim.isRunning) return 1f
        val t = (anim.animatedValue as Float - i * STAGGER) / CELL
        // smooth in and out: each cell appears little by little
        return if (t <= 0f) 0f else if (t >= 1f) 1f else t * t * (3f - 2f * t)
    }

    companion object {
        const val CELL = 400L
        const val STAGGER = 250L
        const val DURATION = CELL + 2 * STAGGER

        /** the cells in the 108-unit canvas of res/drawable/ic_logo.xml: 12 units square, radius 3, 15 apart, from (33, 33) */
        const val X0 = 33f
        const val PITCH = 15f
        const val SIDE = 12f
        const val RADIUS = 3f

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        /**
         * Draws the logo [logo] (res/drawable/ic_logo.xml) in [left], [top], its 108-unit canvas [size] px wide.
         * At rest it is the drawable itself; while [motion] runs, the same nine cells drawn here, the bar's ones
         * fading from an off cell to their colour. Main thread only (shared paint).
         */
        fun draw(c: Canvas, motion: LogoAnim?, logo: Drawable, left: Float, top: Float, size: Float) {
            if (motion == null || !motion.running) {
                logo.setBounds(left.toInt(), top.toInt(), (left + size).toInt(), (top + size).toInt())
                logo.draw(c)
                return
            }
            val u = size / 108f
            for (row in 0..2) for (col in 0..2) {
                val x = left + (X0 + col * PITCH) * u; val y = top + (X0 + row * PITCH) * u
                rect.set(x, y, x + SIDE * u, y + SIDE * u)
                paint.color = if (row > 0 && col == 1) LogoTile.WHITE else LogoTile.OFF
                c.drawRoundRect(rect, RADIUS * u, RADIUS * u, paint)
                if (row == 0) {
                    val lit = motion.cell(col)
                    if (lit <= 0f) continue
                    paint.color = LogoTile.RGB[col]
                    paint.alpha = (lit * 255).toInt()
                    c.drawRoundRect(rect, RADIUS * u, RADIUS * u, paint)
                }
            }
        }
    }
}

/**
 * The logo alone as a drawable (welcome screen, assistant). Its motion plays each time it comes on screen:
 * an ImageView tells its drawable through [setVisible] when it is attached, shown again or its window comes back.
 */
class LogoDrawable(ctx: android.content.Context) : Drawable() {
    private val logo = ctx.getDrawable(com.thoxy.teluma.R.drawable.ic_logo)!!
    private val motion = LogoAnim { invalidateSelf() }

    // hidden until its view says it shows, so that showing always counts as a change
    init { super.setVisible(false, false) }

    override fun draw(c: Canvas) {
        val b = bounds
        LogoAnim.draw(c, motion, logo, b.left.toFloat(), b.top.toFloat(), b.width().toFloat())
    }
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (changed && visible) motion.play() else if (!visible) motion.stop()
        return changed
    }
    override fun getIntrinsicWidth() = logo.intrinsicWidth
    override fun getIntrinsicHeight() = logo.intrinsicHeight
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * The logo as a view (the add-a-playlist assistant): the motion of [LogoAnim] each time it comes on screen and, while
 * [loading] is on (a playlist being downloaded, checked or applied), a loop of 1.2 s in which a soft wave of light
 * crosses the nine cells from the top left corner to the bottom right one, each in its own colour (the bar's red,
 * green and blue, the stem's white, the white of the cells that are off). It stops on the still logo when the loading
 * ends or fails, and never runs with "Remove animations". The 108-unit canvas of res/drawable/ic_logo.xml fills the view.
 */
class LogoMark(ctx: android.content.Context) : android.view.View(ctx) {
    private val logo = ctx.getDrawable(com.thoxy.teluma.R.drawable.ic_logo)!!
    private val intro = LogoAnim(this)
    private var shown = false
    private var phase = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val loop = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = LOOP
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    /** a playlist is being loaded: the wave runs (when the view shows and animations are on) */
    var loading = false
        set(v) { if (field != v) { field = v; sync() } }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible == shown) return
        shown = isVisible
        if (isVisible && !loading) intro.play() else intro.stop()
        sync()
    }

    private fun sync() {
        val run = loading && shown && ValueAnimator.areAnimatorsEnabled()
        if (run && !loop.isRunning) { intro.stop(); loop.start() }
        else if (!run && loop.isRunning) { loop.cancel(); phase = 0f }
        invalidate()
    }

    override fun onDetachedFromWindow() { loop.cancel(); intro.stop(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val size = minOf(width, height).toFloat()
        val left = (width - size) / 2; val top = (height - size) / 2
        if (!loop.isRunning) { LogoAnim.draw(c, intro, logo, left, top, size); return }
        val u = size / 108f
        for (row in 0..2) for (col in 0..2) {
            // the wave reaches each diagonal of the grid a little later; each cell glows for under half the loop
            var t = phase - (row + col) * 0.11f
            if (t < 0f) t += 1f
            val glow = if (t < 0.45f) kotlin.math.sin(Math.PI * t / 0.45f).toFloat().let { it * it } else 0f
            val color: Int; val alpha: Float
            when {
                row == 0 -> { color = LogoTile.RGB[col]; alpha = 0.4f + 0.6f * glow }
                col == 1 -> { color = LogoTile.WHITE; alpha = 0.4f + 0.6f * glow }
                else -> { color = 0xFFFFFFFF.toInt(); alpha = 0.12f + 0.3f * glow }
            }
            paint.color = color
            paint.alpha = (alpha * 255).toInt()
            val x = left + (LogoAnim.X0 + col * LogoAnim.PITCH) * u; val y = top + (LogoAnim.X0 + row * LogoAnim.PITCH) * u
            rect.set(x, y, x + LogoAnim.SIDE * u, y + LogoAnim.SIDE * u)
            c.drawRoundRect(rect, LogoAnim.RADIUS * u, LogoAnim.RADIUS * u, paint)
        }
    }

    private companion object { const val LOOP = 1200L }
}
