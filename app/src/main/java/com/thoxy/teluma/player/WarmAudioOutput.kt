package com.thoxy.teluma.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider

/**
 * Keeps the sound output (the AudioTrack) of the stream left for the next one. ExoPlayer drops it at every channel
 * change and makes a new one: that costs its start-up on every zap and, with passthrough, closes the HDMI bitstream
 * (AC-3 / E-AC-3) between two channels, which the TV or amplifier then has to lock on again before any sound comes.
 * Here the output given back is paused, emptied and kept [KEEP_MS]; the next stream with the same output settings
 * (encoding, rate, channels, buffer...) gets it back as it was new. Tunneled and offloaded outputs are never kept.
 */
@OptIn(UnstableApi::class)
class WarmAudioOutputProvider(inner: AudioOutputProvider) : ForwardingAudioOutputProvider(inner) {
    private val lock = Any()
    private var parked: AudioOutput? = null
    private var parkedConfig: AudioOutputProvider.OutputConfig? = null
    private val main = Handler(Looper.getMainLooper())
    private val expire = Runnable { drop() }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val kept = synchronized(lock) {
            val p = parked
            val same = p != null && parkedConfig == config
            parked = null; parkedConfig = null
            main.removeCallbacks(expire)
            if (p != null && !same) { p.release(); null } else p
        }
        if (kept != null) { ZapTrace.mark("audio output kept from the last stream"); return Warm(kept, config) }
        return Warm(super.getAudioOutput(config), config)
    }

    /** Releases the output kept, if any. */
    fun drop() {
        val p = synchronized(lock) { parked.also { parked = null; parkedConfig = null } }
        main.removeCallbacks(expire)
        p?.release()
    }

    override fun release() { drop(); super.release() }

    private fun park(out: AudioOutput, config: AudioOutputProvider.OutputConfig) {
        val old = synchronized(lock) { parked.also { parked = out; parkedConfig = config } }
        old?.release()
        main.removeCallbacks(expire)
        main.postDelayed(expire, KEEP_MS)
    }

    private inner class Warm(private val out: AudioOutput, private val config: AudioOutputProvider.OutputConfig) : ForwardingAudioOutput(out) {
        private val listeners = ArrayList<AudioOutput.Listener>()
        private var released = false

        override fun addListener(listener: AudioOutput.Listener) { listeners += listener; super.addListener(listener) }
        override fun removeListener(listener: AudioOutput.Listener) { listeners -= listener; super.removeListener(listener) }

        override fun release() {
            if (released) return
            released = true
            // what the next stream could not take as new: speed changed, tunneling (bound to the video), offload
            val keep = !config.isTunneling && !config.isOffload && !out.isOffloadedPlayback && out.playbackParameters == PlaybackParameters.DEFAULT
            if (keep) try {
                for (l in listeners) out.removeListener(l)
                listeners.clear()
                out.pause()
                out.flush()
                park(out, config)
                return
            } catch (_: Exception) {}
            out.release()
        }
    }

    private companion object {
        /** longer than a channel change takes, short enough not to hold the output after playback stopped */
        const val KEEP_MS = 5_000L
    }
}
