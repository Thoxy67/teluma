package com.thoxy.teluma.player

import android.app.Activity
import android.os.Build

/** Auto frame rate: asks the display for the refresh rate that fits the video. */
object Afr {
    private var changed = false

    /**
     * Picks the display mode for the video: with [rate] the refresh rate that is a multiple of [fps], with [resolution]
     * the display size closest to the picture ([videoH] lines); what is not asked for stays as it is.
     */
    fun apply(act: Activity, fps: Float, rate: Boolean = true, resolution: Boolean = false, videoH: Int = 0) {
        if (fps < 10f || !rate && !resolution) return
        @Suppress("DEPRECATION")
        val display = (if (Build.VERSION.SDK_INT >= 30) act.display else act.windowManager.defaultDisplay) ?: return
        val cur = display.mode
        val all = display.supportedModes
        // smallest display size that still holds the picture, else the largest there is
        val height = if (resolution && videoH > 0) (all.map { it.physicalHeight }.filter { it >= videoH }.minOrNull() ?: all.maxOf { it.physicalHeight }) else cur.physicalHeight
        val sized = all.filter { it.physicalHeight == height }.let { l -> l.filter { it.physicalWidth == cur.physicalWidth }.ifEmpty { l } }
        fun score(r: Float): Float { val k = Math.round(r / fps).coerceAtLeast(1); return kotlin.math.abs(r - k * fps) + k * 0.01f }
        val best = (if (rate) sized.minByOrNull { score(it.refreshRate) }?.takeIf { score(it.refreshRate) <= 0.5f } else null)
            ?: sized.minByOrNull { kotlin.math.abs(it.refreshRate - cur.refreshRate) } ?: return
        if (best.modeId == cur.modeId) return
        val lp = act.window.attributes
        lp.preferredDisplayModeId = best.modeId
        act.window.attributes = lp
        changed = true
    }

    fun reset(act: Activity) {
        if (!changed) return
        val lp = act.window.attributes
        lp.preferredDisplayModeId = 0
        act.window.attributes = lp
        changed = false
    }
}
