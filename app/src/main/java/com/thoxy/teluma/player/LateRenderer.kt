package com.thoxy.teluma.player

import androidx.media3.exoplayer.Renderer

/**
 * The text renderer shown another time than the player's: [lateUs] later (or earlier, below 0). Everything else is
 * [r]'s own. The default methods of the interface are passed on by hand: Kotlin's delegation leaves them out.
 */
internal class LateRenderer(private val r: Renderer, private val lateUs: () -> Long) : Renderer by r {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = r.render((positionUs - lateUs()).coerceAtLeast(0), elapsedRealtimeUs)
    override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long) = r.getDurationToProgressUs((positionUs - lateUs()).coerceAtLeast(0), elapsedRealtimeUs)
    override fun supportsResetPositionWithoutKeyFrameReset(positionUs: Long) = r.supportsResetPositionWithoutKeyFrameReset(positionUs)
    override fun setPlaybackSpeed(current: Float, target: Float) = r.setPlaybackSpeed(current, target)
    override fun enableMayRenderStartOfStream() = r.enableMayRenderStartOfStream()
    override fun handleMessage(type: Int, message: Any?) = r.handleMessage(type, message)
    override fun release() = r.release()
}
