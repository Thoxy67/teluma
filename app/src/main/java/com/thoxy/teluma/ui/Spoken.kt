package com.thoxy.teluma.ui

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.Time
import java.util.Locale

// What a screen reader is told: the words, and which of the news of the player are worth a word.

/** [parts] one after the other, without the empty ones nor those already said. */
internal fun spoken(vararg parts: String?): String = parts.mapNotNull { p -> p?.trim()?.takeIf { it.isNotEmpty() } }.distinct().joinToString(", ")

/** Hours, minutes and seconds of [ms], for words: the units that are 0 are left out, but "0 seconds" for nothing at all. */
internal fun timeUnits(ms: Long): List<Pair<Char, Int>> {
    val s = (ms / 1000).coerceAtLeast(0)
    val l = listOf('h' to (s / 3600).toInt(), 'm' to (s / 60 % 60).toInt(), 's' to (s % 60).toInt()).filter { it.second > 0 }
    return l.ifEmpty { listOf('s' to 0) }
}

/** "1 hour, 12 minutes, 5 seconds" in the language of the app: "1:12:05" is read as a time of the day. */
internal fun spokenTime(ms: Long): String = spokenUnits(timeUnits(ms))

/** "12 minutes": one wheel of a time ('h', 'm' or 's' as in [timeUnits]). */
internal fun spokenUnit(n: Int, unit: Char): String = spokenUnits(listOf(unit to n))

private fun spokenUnits(units: List<Pair<Char, Int>>): String {
    val m = units.map { (u, n) -> Measure(n, when (u) { 'h' -> MeasureUnit.HOUR; 'm' -> MeasureUnit.MINUTE; else -> MeasureUnit.SECOND }) }
    return MeasureFormat.getInstance(Locale.getDefault(), MeasureFormat.FormatWidth.WIDE).formatMeasures(*m.toTypedArray())
}

/** "12 minutes of 45 minutes": where a seek bar is. */
internal fun spokenPosition(ctx: Context, pos: Long, length: Long): String =
    if (length <= 0) spokenTime(pos) else ctx.getString(R.string.sr_of, spokenTime(pos.coerceAtMost(length)), spokenTime(length))

/** Where [pos] is on a bar of [length], 0 to 1. */
internal fun barShare(pos: Long, length: Long): Float = if (length <= 0) 0f else (pos.toFloat() / length).coerceIn(0f, 1f)

/** What the icons beside a channel say: it is a favourite, it is behind the PIN. */
internal fun channelState(ctx: Context, c: Channel): String? = spoken(
    if (c.fav) ctx.getString(R.string.g_favorites) else null,
    if (Repo.lockedRaw(c)) ctx.getString(R.string.g_ch_locked) else null).ifEmpty { null }

/** What the marks of a programme say: on now, a reminder, a recording, or that the archive still has it. */
internal fun programState(ctx: Context, c: Channel, p: Program, now: Long = Time.now()): String? = spoken(
    if (p.isNow(now)) ctx.getString(R.string.ctl_live) else null,
    when (GuideMarks.of(c, p.start, p.stop)) {
        GuideMarks.REMINDER -> ctx.getString(R.string.reminder)
        GuideMarks.RECORD -> ctx.getString(R.string.recording_scheduled)
        GuideMarks.RECORDING -> ctx.getString(R.string.recording_running)
        else -> null
    },
    if (p.stop <= now && c.hasCatchup && p.stop > now - c.catchupDays * 86_400_000L) ctx.getString(R.string.catchup) else null).ifEmpty { null }

/**
 * The news of the player that are told aloud: another channel or title once, and of an error that it is tried again,
 * then that it is given up, not each of the attempts. Nothing about buffering.
 */
internal class PlayerNews {
    private var item: Any? = null
    private var stage = 0

    /** True when [key] is not what was told last. An item with an error of its own starts afresh. */
    fun item(key: Any?): Boolean {
        if (key == item) return false
        item = key; stage = 0
        return key != null
    }

    /** True for the first failure and for the [last] one. */
    fun error(last: Boolean): Boolean {
        val s = if (last) 2 else 1
        if (s <= stage) return false
        stage = s
        return true
    }

    /** the picture plays: the next error is a new one */
    fun plays() { stage = 0 }
}

/** A screen reader is on that is used with the finger: nothing may leave the screen by itself then. */
internal fun touchReader(ctx: Context): Boolean =
    (ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).let { it.isEnabled && it.isTouchExplorationEnabled }

/**
 * A seek bar of Android's own says "42 %", and again each time the playback moves it: [state] says the times instead, when
 * the reader comes on the bar and once it has been moved.
 */
internal class SeekWords(private val state: () -> String) : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        if (Build.VERSION.SDK_INT >= 30) info.stateDescription = state()
        else info.contentDescription = spoken(host.contentDescription?.toString(), state())
    }

    override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) {
        val moves = event.eventType == AccessibilityEvent.TYPE_VIEW_SELECTED || event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (!moves) super.sendAccessibilityEventUnchecked(host, event)
    }

    private var say: Runnable? = null

    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
        val done = super.performAccessibilityAction(host, action, args)
        if (done && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                action == android.R.id.accessibilityActionSetProgress)) {
            say?.let { host.removeCallbacks(it) }
            say = Runnable { DrawnNodes.announce(host, state()) }.also { host.postDelayed(it, 400) }
        }
        return done
    }
}
