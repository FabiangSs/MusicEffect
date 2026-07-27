package com.sodamusic.player.audio.effects

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Parametric HRTF binaural renderer (Kotlin port of the C engine's Hrtf).
 *
 * A virtual source at azimuth theta / elevation phi is rendered to a pair of
 * ear signals via:
 *   - ITD  : Woodworth interaural time difference as a fractional delay on the
 *            contralateral ear (max ~0.6 ms).
 *   - ILD  : far-ear head shadow = one-pole LPF whose cutoff drops as |sin(theta)|
 *            grows, plus a broadband attenuation.
 *   - Pinna: a notch near 9 kHz per ear (elevation cue).
 *
 * For the spatial presets the azimuth is slowly rotated by an LFO so the
 * ambience orbits the listener's head - the real thing, not a Haas phaser.
 */
class HrtfBinaural(private val sampleRate: Int) {

    private class Ear(sr: Int) {
        val dl = FloatArray(HRTF_DL)
        var pos = 0
        val shadow = OnePole()
        val pinna = BiquadFilter(sr)
    }

    private val ears = arrayOf(Ear(sampleRate), Ear(sampleRate))

    private var azimuth = 0f
    private var rotating = false
    private var lfoPhase = 0f
    private var lfoRate = 0f
    private var lfoDepth = 0f
    var gain = 1f

    init {
        ears[0].shadow.set(sampleRate, 9000f)
        ears[1].shadow.set(sampleRate, 9000f)
        ears[0].pinna.setNotch(9000f, 2.5f)
        ears[1].pinna.setNotch(9000f, 2.5f)
    }

    fun place(azimuthRad: Float, elevRad: Float) {
        azimuth = azimuthRad
        rotating = false
    }

    fun rotate(rateHz: Float, depthRad: Float) {
        rotating = true
        lfoRate = rateHz
        lfoDepth = depthRad
        azimuth = 0f
    }

    fun reset() {
        for (e in ears) {
            e.dl.fill(0f)
            e.pos = 0
            e.shadow.reset()
            e.pinna.reset()
        }
        lfoPhase = 0f
    }

    /**
     * Render one mono input sample to a stereo (L,R) pair. theta>0 -> source right.
     *
     * Writes L into out[0] and R into out[1] of the supplied [out] buffer (length >= 2)
     * rather than returning a Pair, so the hot per-sample loop allocates nothing.
     */
    fun renderInto(input: Float, out: FloatArray) {
        val theta = if (rotating) {
            val t = sin(lfoPhase) * lfoDepth
            lfoPhase += 2f * PI.toFloat() * lfoRate / sampleRate
            if (lfoPhase > 2f * PI.toFloat()) lfoPhase -= 2f * PI.toFloat()
            t
        } else azimuth

        // Woodworth ITD. theta>0 (right) -> left ear lags.
        val itdS = (HEAD_RADIUS / SOUND_SPEED) * (theta + sin(theta))
        val delaySamples = abs(itdS) * sampleRate
        val farEar = if (theta >= 0f) 0 else 1

        val lateral = abs(sin(theta))
        val shadowAtten = 1f - 0.35f * lateral
        var shadowCut = 9000f - 6500f * lateral
        if (shadowCut < 1500f) shadowCut = 1500f

        for (e in ears) {
            e.dl[e.pos] = input
            e.pos = (e.pos + 1) % HRTF_DL
        }

        var l = 0f
        var r = 0f
        for (e in 0..1) {
            val ear = ears[e]
            val s: Float = if (e == farEar && delaySamples > 0.5f) {
                val di = delaySamples.toInt()
                val df = delaySamples - di
                val n = HRTF_DL
                var i0 = ear.pos - di - 1; if (i0 < 0) i0 += n
                var i1 = i0 - 1; if (i1 < 0) i1 += n
                val a = ear.dl[i0]
                val b = ear.dl[i1]
                a + (b - a) * df
            } else {
                var i0 = ear.pos - 1; if (i0 < 0) i0 += HRTF_DL
                ear.dl[i0]
            }
            val ss = if (e == farEar) {
                ear.shadow.set(sampleRate, shadowCut)
                ear.shadow.process(s) * shadowAtten
            } else s
            val out = ear.pinna.processSample(ss)
            if (e == 0) l = out else r = out
        }
        out[0] = l * gain
        out[1] = r * gain
    }

    companion object {
        private const val HRTF_DL = 128
        private const val HEAD_RADIUS = 0.0875f
        private const val SOUND_SPEED = 343f
    }
}
