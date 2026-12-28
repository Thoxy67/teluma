package com.thoxy.teluma.player

import com.thoxy.teluma.App

/**
 * "Sync with the sound": [engine] plays on while its sound is measured, and the subtitle file added to it is compared
 * with it after a minute, then every quarter of a minute, until two answers in a row agree and stand out ([SubSync]).
 * Nothing is measured before nor after. [done] gets the delay to set, null when it is not sure enough. UI thread.
 */
class SubSyncRun(private val engine: Engine, private val file: String, /** the same film goes on, with that file shown */ private val still: () -> Boolean, private val done: (Int?) -> Unit) {
    private val meter = VoiceMeter()
    private var cues: List<LongRange>? = null
    private var nextAt = FIRST_S
    private var before: SubSync.Guess? = null
    private var heardFrom = -1L
    private var comparing = false
    private var over = false
    private val until = android.os.SystemClock.elapsedRealtime() + GIVE_UP_MS

    val seconds get() = meter.seconds
    val running get() = !over

    init {
        engine.listen(meter)
        App.io.execute {
            val c = runCatching { SubFile.times(file) }.getOrDefault(emptyList())
            App.main.post { if (!over) { if (c.size < 5) end(null) else cues = c } }
        }
        App.main.postDelayed(::tick, 1_000)
    }

    /** Stopped by the viewer, or something else plays: nothing is said. */
    fun stop() { if (!over) { over = true; engine.listen(null) } }

    private fun end(delay: Int?) { if (!over) { stop(); done(delay) } }

    private fun tick() {
        if (over) return
        if (!still()) { stop(); return }
        if (android.os.SystemClock.elapsedRealtime() > until) { end(null); return }
        val c = cues
        val s = meter.seconds
        // the film was moved: it is heard from the start again
        if (s < nextAt - STEP_S - 1) { nextAt = FIRST_S; before = null }
        if (s >= nextAt && c != null && !comparing) {
            comparing = true
            val h = meter.heard()
            App.io.execute {
                val g = runCatching { SubSync.guess(SubSync.voice(h.levels, h.frames), h.fromMs, c) }.getOrNull()
                App.main.post { comparing = false; if (!over) answer(g, h) }
            }
        }
        App.main.postDelayed(::tick, 1_000)
    }

    private fun answer(g: SubSync.Guess?, h: VoiceMeter.Heard) {
        // (heard from elsewhere than the answer before: that one does not count)
        val agreed = h.fromMs == heardFrom && g != null && g.clear && g.agrees(before)
        if (agreed) { end(g!!.delayMs); return }
        before = g; heardFrom = h.fromMs
        nextAt = h.frames * VoiceMeter.FRAME_MS / 1000 + STEP_S
        if (nextAt > VoiceMeter.MAX_S) end(null)
    }

    private companion object {
        const val FIRST_S = 60
        const val STEP_S = 15
        /** paused, or the film moved again and again */
        const val GIVE_UP_MS = 10 * 60_000L
    }
}
