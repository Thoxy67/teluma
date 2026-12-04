package androidx.media3.exoplayer.audio

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

/**
 * Teluma: the AudioTrack output provider DefaultAudioSink builds for itself, with the audio capabilities given (the
 * builder's setter is package-private). Null capabilities: the device's own, as DefaultAudioSink does without them.
 */
@OptIn(UnstableApi::class)
object TelumaAudioOutputs {
    fun audioTrackProvider(ctx: Context, caps: AudioCapabilities?): AudioTrackAudioOutputProvider =
        AudioTrackAudioOutputProvider.Builder(ctx).apply { if (caps != null) setAudioCapabilities(caps) }.build()
}
