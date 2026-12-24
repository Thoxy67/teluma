package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.Paint
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.dpf

/**
 * The marks of the TV guide, as on the reference: a bell on a programme with a reminder, the record mark (ring and dot)
 * on one whose recording is planned, a red dot while it records. They sit after the times in the details and at the
 * right end of the programme's cell, every one at 60 % (white, black on the focused cell, red for the dot).
 * Measured at 1920 x 1080: bell 16 dp; ring 12.5 dp across in the details, 11.75 dp in a cell; dot 12 / 11 dp.
 */
object GuideMarks {
    const val NONE = 0
    const val REMINDER = 1
    const val RECORD = 2
    const val RECORDING = 3

    // by "<playlist id>/<channel key>"
    private var reminders: Map<String, Set<Long>> = emptyMap()
    private var recordings: Map<String, List<Db.Recording>> = emptyMap()
    private val listeners = ArrayList<() -> Unit>()
    private val changed: () -> Unit = { reload() }
    private var hooked = false

    /** [l] runs on the UI thread each time the marks change; the first call loads them. */
    fun listen(l: () -> Unit) {
        listeners += l
        if (!hooked) { hooked = true; Reminders.listeners += changed; Recorder.listeners += changed }
        reload()
    }

    fun unlisten(l: () -> Unit) { listeners -= l }

    fun reload() {
        App.io.execute {
            val rem = App.db.reminders().groupBy { "${it.pl}/${it.ch}" }.mapValues { e -> e.value.map { it.start }.toSet() }
            val rec = App.db.recordings().filter { it.state == Db.Recording.SCHEDULED || it.state == Db.Recording.RUNNING }.groupBy { "${it.pl}/${it.ch}" }
            App.main.post { reminders = rem; recordings = rec; listeners.toList().forEach { it() } }
        }
    }

    /** the mark of the programme [start]..[stop] of channel [c] */
    fun of(c: Channel, start: Long, stop: Long): Int {
        if (recordings.isEmpty() && reminders.isEmpty()) return NONE
        val ch = "${c.pl}/${c.key}"
        // a recording marks the programme whose end it covers (it starts before the programme ends)
        recordings[ch]?.firstOrNull { it.start < stop && it.stop >= stop }?.let { return if (it.state == Db.Recording.RUNNING) RECORDING else RECORD }
        return if (reminders[ch]?.contains(start) == true) REMINDER else NONE
    }

    private val bell by lazy { App.app.getDrawable(R.drawable.ic_bell)?.mutate() }
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Draws [mark] centred on [cx], [cy]; [dark] on a light (focused) background; [details] for the size of the details line. */
    fun draw(c: Canvas, mark: Int, cx: Float, cy: Float, dark: Boolean, details: Boolean) {
        val col = if (dark) 0x99000000.toInt() else 0x99FFFFFF.toInt()
        when (mark) {
            REMINDER -> c.drawIcon(bell, cx - dpf(8f), cy - dpf(8f), dpf(16f), col)
            RECORD -> {
                val stroke = dpf(1.25f)
                ringP.strokeWidth = stroke; ringP.color = col; fillP.color = col
                c.drawCircle(cx, cy, dpf(if (details) 6.25f else 5.875f) - stroke / 2, ringP)
                c.drawCircle(cx, cy, dpf(1.75f), fillP)
            }
            RECORDING -> { fillP.color = 0x99FF0000.toInt(); c.drawCircle(cx, cy, dpf(if (details) 6f else 5.5f), fillP) }
        }
    }
}
