package com.thoxy.teluma.player

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import com.thoxy.teluma.App

/**
 * Louder sound and night mode (Teluma additions), made by Android's own effects on the audio session of the player.
 * They work on decoded sound only: Dolby or DTS passed through to an amplifier leaves the device as it came. A device
 * without one of the effects plays without it.
 */
class SoundFx {
    private var session = 0
    private var boostDb = 0
    private var night = false
    private var louder: LoudnessEnhancer? = null
    private var even: DynamicsProcessing? = null

    /** The player's sound goes to [id] from now on (0: not known yet). */
    fun session(id: Int) { if (id == session) return; release(); session = id; apply() }

    fun set(boostDb: Int, night: Boolean) {
        if (boostDb == this.boostDb && night == this.night) return
        this.boostDb = boostDb; this.night = night
        apply()
    }

    private fun apply() {
        if (session <= 0) return
        // nothing asked: no effect is made at all (some boxes add a delay to a session with effects)
        if (boostDb > 0) try { (louder ?: LoudnessEnhancer(session).also { louder = it }).run { setTargetGain(boostDb * 100); enabled = true } } catch (_: Throwable) { louder = null }
        else { louder?.let { try { it.release() } catch (_: Throwable) {} }; louder = null }
        if (night && canNight) { if (even == null) even = try { evened(session) } catch (_: Throwable) { null } }
        else { even?.let { try { it.release() } catch (_: Throwable) {} }; even = null }
    }

    fun release() {
        for (e in listOfNotNull(louder, even)) try { e.release() } catch (_: Throwable) {}
        louder = null; even = null
    }

    companion object {
        /** the steps offered, in dB */
        val BOOSTS = listOf(0, 3, 6, 9)
        /** how far one channel can be set apart from the others, in dB */
        const val OFFSET_MAX = 12
        /** the volume factor of [db] below 0 (1 above: an effect does that part) */
        fun factor(db: Int): Float = if (db >= 0) 1f else Math.pow(10.0, db / 20.0).toFloat()
        /** DynamicsProcessing came with Android 9 */
        val canNight get() = android.os.Build.VERSION.SDK_INT >= 28

        /** more volume than the stream's own (dB), and loud and quiet passages brought closer: kept for every stream */
        var boost: Int
            get() = App.prefs.i("snd_boost", 0).coerceIn(0, BOOSTS.last())
            set(v) = App.prefs.setI("snd_boost", v)
        var nightMode: Boolean
            get() = App.prefs.b("snd_night", false)
            set(v) = App.prefs.setB("snd_night", v)

        /** One band for the whole sound: what is louder than -35 dB is held back 4 to 1, the rest raised, and a limiter against clipping. */
        @android.annotation.SuppressLint("UseRequiresApi") // (that annotation is not among the libraries of the app)
        @android.annotation.TargetApi(28)
        private fun evened(session: Int): DynamicsProcessing {
            val band = DynamicsProcessing.MbcBand(true, 20_000f, 5f, 200f, 4f, -35f, 6f, -90f, 1f, 0f, 9f)
            val mbc = DynamicsProcessing.Mbc(true, true, 1).apply { setBand(0, band) }
            val limiter = DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -2f, 0f)
            val config = DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, 2, false, 0, true, 1, false, 0, true)
                .setMbcAllChannelsTo(mbc).setLimiterAllChannelsTo(limiter).build()
            return DynamicsProcessing(0, session, config).apply { enabled = true }
        }
    }
}
