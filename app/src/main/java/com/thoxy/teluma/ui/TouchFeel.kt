package com.thoxy.teluma.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.EdgeEffect
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill

// What the drawn lists and poster walls (ListPane, PosterGrid) add under a finger: the row pressed lights up, the end of
// the list gives way. The TV has no finger: they hold none of this there.

/** Short movements of the touch interface; none with "Remove animations" (the system then ends every animator at once). */
object Motion {
    val on get() = ValueAnimator.areAnimatorsEnabled()
    /** in: quick at first, then a long soft end (Material 3, "emphasized decelerate") */
    val enter = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    val exit = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
    const val SHORT = 150L
    const val MEDIUM = 280L
}

/** The item under the finger, lit while it is held and fading once let go. */
class PressInk(private val view: View) {
    var item = -1; private set
    private var level = 0f
    private var fade: ValueAnimator? = null
    private val paint = fill(0)

    fun press(i: Int) { fade?.cancel(); item = i; level = 1f; view.invalidate() }

    /** [tapped]: a quick tap is over before the press shows, it lights the item all the same */
    fun release(tapped: Int = -1) {
        if (tapped >= 0) { item = tapped; level = 1f }
        if (item < 0 || fade?.isRunning == true && tapped < 0) return
        fade?.cancel()
        fade = ValueAnimator.ofFloat(level, 0f).apply {
            duration = 220
            addUpdateListener { level = it.animatedValue as Float; if (level == 0f) item = -1; view.invalidate() }
            start()
        }
    }

    /** the paint to lay over item [i], null when it is not pressed */
    fun over(i: Int): Paint? = if (i != item || level <= 0f) null else paint.apply { color = ((level * 0x1F).toInt() shl 24) or (T.TEXT and 0xFFFFFF) }
}

/** The end of a list: it stretches (Android 12+) or glows when pulled further, as the system's own lists do. */
class Overscroll(private val view: View) {
    private val top = EdgeEffect(view.context).apply { color = T.ACCENT }
    private val bottom = EdgeEffect(view.context).apply { color = T.ACCENT }

    /** pulled [by] pixels past an end (negative: the top) */
    fun pull(by: Float, e: MotionEvent) {
        val h = view.height.coerceAtLeast(1); val x = (e.x / view.width.coerceAtLeast(1)).coerceIn(0f, 1f)
        if (by < 0) top.onPull(-by / h, x) else if (by > 0) bottom.onPull(by / h, 1 - x)
        view.postInvalidateOnAnimation()
    }
    /** a fling reached an end at [v] pixels a second */
    fun hit(v: Float, atTop: Boolean) {
        val e = if (atTop) top else bottom
        if (e.isFinished) { e.onAbsorb(v.toInt().coerceAtLeast(1)); view.postInvalidateOnAnimation() }
    }
    fun release() { top.onRelease(); bottom.onRelease(); view.postInvalidateOnAnimation() }

    /** drawn last, over the rows */
    fun glow(c: Canvas) {
        var again = false
        if (!top.isFinished) { top.setSize(view.width, view.height); again = top.draw(c) }
        if (!bottom.isFinished) {
            c.save(); c.translate(0f, view.height.toFloat()); c.rotate(180f, view.width / 2f, 0f)
            bottom.setSize(view.width, view.height); again = bottom.draw(c) || again
            c.restore()
        }
        if (again) view.postInvalidateOnAnimation()
    }
}

/** A row's own card in a run of them: large corners at the ends of the run, small ones between two rows. */
class SegmentShape {
    private val path = Path()
    private val radii = FloatArray(8)
    private val r = RectF()
    fun draw(c: Canvas, box: RectF, first: Boolean, last: Boolean, big: Float, p: Paint) {
        val small = dpf(4f)
        radii.fill(if (first) big else small, 0, 4); radii.fill(if (last) big else small, 4, 8)
        r.set(box); if (!last) r.bottom -= dpf(2f)
        path.rewind(); path.addRoundRect(r, radii, Path.Direction.CW)
        c.drawPath(path, p)
    }
}
