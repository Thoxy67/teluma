package com.thoxy.teluma.player

import android.content.Context
import android.os.Build
import android.view.Display

/** The HDR kinds the display takes (Display.HdrCapabilities.HDR_TYPE_*): what is passed through to it as it is. */
object DisplayHdr {
    fun types(ctx: Context): Set<Int> = try {
        val d = ctx.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        when {
            d == null -> emptySet()
            Build.VERSION.SDK_INT >= 34 -> d.mode.supportedHdrTypes.toSet()
            else -> @Suppress("DEPRECATION") d.hdrCapabilities?.supportedHdrTypes?.toSet().orEmpty()
        }
    } catch (_: Throwable) { emptySet() }
}
