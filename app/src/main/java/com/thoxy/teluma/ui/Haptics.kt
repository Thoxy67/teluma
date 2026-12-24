package com.thoxy.teluma.ui

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * What the finger feels on phones and tablets, in one place, so that the same thing always feels the same: a press, a
 * switch, a step of a slider, a gesture that takes, something done, something refused. The phone's own setting for
 * touch feedback decides whether anything is felt (performHapticFeedback follows it); a TV has nothing to vibrate.
 * A long press handled by a View's own listener is felt already: only the drawn lists ask for [long].
 */
object Haptics {
    private const val R = Build.VERSION_CODES.R
    private const val U = Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** a button */
    fun tap(v: View) = feel(v, HapticFeedbackConstants.VIRTUAL_KEY)
    /** a key of the remote, several in a row: lighter than a button */
    fun key(v: View) = feel(v, HapticFeedbackConstants.KEYBOARD_TAP)
    /** a drawn row, card or cell held: its menu opens */
    fun long(v: View) = feel(v, HapticFeedbackConstants.LONG_PRESS)

    /** a switch or a check box, now [on] */
    fun toggle(v: View, on: Boolean) = feel(v, if (Build.VERSION.SDK_INT >= U) { if (on) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF }
        else HapticFeedbackConstants.CONTEXT_CLICK)

    /** another choice of a few (tabs, groups, sections) */
    fun pick(v: View) = feel(v, if (Build.VERSION.SDK_INT >= U) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK)

    private var lastStep = 0L
    /** one step of a slider under the finger: never more than about 25 a second, a quick drag would only buzz */
    fun step(v: View) {
        val now = SystemClock.uptimeMillis()
        if (now - lastStep < 40) return
        lastStep = now
        feel(v, if (Build.VERSION.SDK_INT >= U) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
    }

    /** a drag took hold, or went far enough for letting go to do something */
    fun gesture(v: View) = feel(v, if (Build.VERSION.SDK_INT >= U) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CLOCK_TICK)
    /** the end of a slider */
    fun edge(v: View) = feel(v, HapticFeedbackConstants.CONTEXT_CLICK)
    /** done: a favourite, a reminder, a recording */
    fun done(v: View) = feel(v, if (Build.VERSION.SDK_INT >= R) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK)
    /** refused: a wrong PIN */
    fun refused(v: View) = feel(v, if (Build.VERSION.SDK_INT >= R) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)

    private fun feel(v: View, what: Int) { v.performHapticFeedback(what) }
}

/** The steps of a value under the finger: [Haptics.step] when it enters another one, [Haptics.edge] when it reaches an end. */
class HapticSteps(private val steps: Int) {
    private var at = -1
    fun start(value: Float) { at = of(value) }
    /** [value] 0..1 */
    fun move(v: View, value: Float) {
        val n = of(value)
        if (n == at) return
        at = n
        if (n == 0 || n == steps) Haptics.edge(v) else Haptics.step(v)
    }
    private fun of(value: Float) = (value.coerceIn(0f, 1f) * steps + 0.5f).toInt()
}
