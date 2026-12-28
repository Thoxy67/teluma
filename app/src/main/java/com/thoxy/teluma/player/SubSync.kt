package com.thoxy.teluma.player

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds how late a subtitle file is from the sound of the film: when someone talks against when a cue is shown. How loud
 * the sound is says little (music and noises are louder than voices); what gives speech away is its rhythm, the syllables:
 * [VoiceMeter] keeps the level of five bands of the voice every 10 ms, and [voice] is how much these move from one
 * syllable to the next. Measured on seven recordings of broadcasts with their teletext subtitles, films and talk.
 */
object SubSync {
    /** the grid times are compared on */
    const val BIN_MS = 50
    /** how far a file is looked for, earlier and later: what the subtitle delay can be set to */
    const val RANGE_MS = 60_000
    private const val LAGS = RANGE_MS / BIN_MS
    private const val FRAMES = BIN_MS / VoiceMeter.FRAME_MS

    /** [delayMs]: how much later the cues should be. [peak]: how well they match there, [next]: at the best other place, [z]: against all the others. */
    class Guess(val delayMs: Int, val peak: Float, val next: Float, val z: Float) {
        /** Stands out from every other place. A file for another film gets there about once in a hundred, with [agrees]. */
        val clear get() = z > 4f && peak - next > 0.12f
        fun agrees(o: Guess?) = o != null && abs(o.delayMs - delayMs) <= 500
    }

    /** The rhythm of speech in [n] frames of [VoiceMeter.BANDS] levels, one value for each [BIN_MS]. */
    fun voice(levels: FloatArray, n: Int): FloatArray {
        val bins = n / FRAMES
        val out = FloatArray(bins)
        val f = FloatArray(n)
        for (b in 0 until VoiceMeter.BANDS) {
            for (i in 0 until n) f[i] = levels[i * VoiceMeter.BANDS + b]
            // quicker than half a second, slower than 50 ms: syllables
            val fast = mean(f, 5); val slow = mean(f, 50)
            for (i in 0 until n) { val d = fast[i] - slow[i]; f[i] = d * d }
            val m = mean(f, 40)
            for (i in 0 until bins) { var s = 0f; for (k in 0 until FRAMES) s += sqrt(m[i * FRAMES + k].coerceAtLeast(0f)); out[i] += s / FRAMES }
        }
        return mean(out, 9)
    }

    /** each value becomes the mean of the [w] around it (fewer at both ends) */
    private fun mean(x: FloatArray, w: Int): FloatArray {
        val sum = DoubleArray(x.size + 1)
        for (i in x.indices) sum[i + 1] = sum[i] + x[i]
        return FloatArray(x.size) { i -> val a = maxOf(0, i - w / 2); val b = minOf(x.size, i - w / 2 + w); ((sum[b] - sum[a]) / (b - a)).toFloat() }
    }

    /** Where [voice], heard from [fromMs] of the film on, matches the times of [cues] (start and end, ms); null: nothing to compare. */
    fun guess(voice: FloatArray, fromMs: Long, cues: List<LongRange>): Guess? {
        val n = voice.size
        if (n < 200) return null
        // a cue is on screen: from RANGE before what was heard to RANGE after it
        val on = BooleanArray(n + 2 * LAGS)
        val zero = fromMs - RANGE_MS
        for (c in cues) {
            val a = ((c.first - zero) / BIN_MS).coerceIn(0, on.size.toLong()).toInt(); val b = ((c.last - zero) / BIN_MS).coerceIn(0, on.size.toLong()).toInt()
            for (i in a until b) on[i] = true
        }
        val avg = voice.average().toFloat()
        var dev = 0.0
        for (v in voice) dev += (v - avg) * (v - avg)
        dev = sqrt(dev / n)
        if (dev < 1e-6) return null
        val e = FloatArray(n) { ((voice[it] - avg) / dev).toFloat() }
        var count = 0
        for (i in 0 until n) if (on[i]) count++
        val r = FloatArray(2 * LAGS + 1)
        for (j in r.indices) {
            if (j > 0) { if (on[j - 1]) count--; if (on[j + n - 1]) count++ }
            val share = count.toFloat() / n
            val spread = sqrt(share * (1 - share))
            // nearly always or nearly never a cue: nothing to go by
            if (spread < 0.2f) continue
            var s = 0f
            for (i in 0 until n) if (on[j + i]) s += e[i]
            r[j] = s / n / spread
        }
        val best = r.indices.maxBy { r[it] }
        if (r[best] <= 0f) return null
        var next = 0f; var sum = 0.0; var sq = 0.0; var k = 0
        for (j in r.indices) if (abs(j - best) > 2_000 / BIN_MS) { next = maxOf(next, r[j]); sum += r[j]; sq += r[j] * r[j]; k++ }
        val std = sqrt(sq / k - (sum / k) * (sum / k)).toFloat()
        return if (std < 1e-6f) null else Guess((LAGS - best) * BIN_MS, r[best], next, r[best] / std)
    }
}

/**
 * The level of five bands of the voice every [FRAME_MS], from the decoded sound of a player. Fed on its playback thread
 * while the viewer asked for it, and read from another one.
 */
class VoiceMeter {
    private val levels = FloatArray(MAX_FRAMES * BANDS)
    private var frames = 0
    private var startUs = 0L
    private var rate = 0
    private var channels = 0

    private var step = 1
    private var perFrame = 1
    /** samples of the film's sound since [startUs] */
    private var samples = 0L
    private var held = 0f; private var heldN = 0
    private var inFrame = 0
    private val filters = Array(BANDS) { Band() }
    private val energy = FloatArray(BANDS)

    /** what was heard, without a gap: from when in the film (ms), how many frames, their levels */
    class Heard(val fromMs: Long, val frames: Int, val levels: FloatArray)
    @Synchronized fun heard() = Heard(startUs / 1000, frames, levels.copyOf(frames * BANDS))
    val seconds: Int @Synchronized get() = frames * FRAME_MS / 1000

    /** Decoded sound at [timeUs] of the film, 16 bits or [float] samples; [b] is left as it is. */
    @Synchronized fun add(b: ByteBuffer, timeUs: Long, rate: Int, channels: Int, float: Boolean) {
        if (rate < 8_000 || channels < 1) return
        // the film was moved, or its sound changed: from here again
        if (rate != this.rate || channels != this.channels || abs(startUs + samples * 1_000_000 / rate - timeUs) > 150_000) restart(timeUs, rate, channels)
        val bytes = if (float) 4 else 2
        // the voices are in the centre of a surround sound, in both sides of the others
        val centre = channels >= 6
        val n = b.remaining() / (bytes * channels)
        var at = b.position()
        for (i in 0 until n) {
            val from = if (centre) 2 else 0; val to = if (centre) 3 else minOf(channels, 2)
            var s = 0f
            for (c in from until to) s += if (float) b.getFloat(at + c * 4) else b.getShort(at + c * 2) / 32768f
            at += bytes * channels
            held += s / (to - from)
            if (++heldN == step) { sample(held / step); held = 0f; heldN = 0 }
        }
        samples += n
    }

    private fun restart(timeUs: Long, rate: Int, channels: Int) {
        this.rate = rate; this.channels = channels
        startUs = timeUs; samples = 0; frames = 0
        // voices need no more than 12 000 samples a second
        step = (rate / 12_000).coerceAtLeast(1)
        perFrame = rate / step * FRAME_MS / 1000
        held = 0f; heldN = 0; inFrame = 0; energy.fill(0f)
        for (i in 0 until BANDS) filters[i].set(EDGES[i], EDGES[i + 1], rate / step)
    }

    private fun sample(x: Float) {
        if (frames >= MAX_FRAMES) return
        for (i in 0 until BANDS) { val y = filters[i].next(x); energy[i] += y * y }
        if (++inFrame < perFrame) return
        for (i in 0 until BANDS) { levels[frames * BANDS + i] = log10(energy[i] / perFrame + 1e-8f); energy[i] = 0f }
        inFrame = 0; frames++
    }

    /** what lies between two pitches (a second order band-pass) */
    private class Band {
        private var b0 = 0f; private var a1 = 0f; private var a2 = 0f
        private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f
        fun set(low: Float, high: Float, rate: Int) {
            val mid = sqrt(low * high).coerceAtMost(rate * 0.45f); val w = 2 * PI * mid / rate
            val alpha = sin(w) / (2 * mid / (high - low)); val a0 = 1 + alpha
            b0 = (alpha / a0).toFloat(); a1 = (-2 * cos(w) / a0).toFloat(); a2 = ((1 - alpha) / a0).toFloat()
            x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f
        }
        fun next(x: Float): Float {
            val y = b0 * (x - x2) - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    companion object {
        const val BANDS = 5
        const val FRAME_MS = 10
        /** the longest it listens: three minutes */
        const val MAX_S = 180
        private const val MAX_FRAMES = MAX_S * 1000 / FRAME_MS
        private val EDGES = floatArrayOf(200f, 400f, 800f, 1_500f, 2_500f, 4_000f)
    }
}
