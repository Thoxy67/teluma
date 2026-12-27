package com.thoxy.teluma.player

import android.content.Context

/** The HDR kinds the display takes (Display.HdrCapabilities.HDR_TYPE_*): what is passed through to it as it is. */
object DisplayHdr {
    fun types(ctx: Context): Set<Int> = try {
        com.thoxy.teluma.util.Compat.display(ctx)?.let { com.thoxy.teluma.util.Compat.hdrTypes(it).toSet() }.orEmpty()
    } catch (_: Throwable) { emptySet() }
}
