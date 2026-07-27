package com.sodamusic.player.audio.effects

/**
 * 8-line Feedback Delay Network reverb with a Householder feedback matrix,
 * per-line HF damping, and 4 input diffusion allpasses. Stereo-in / stereo-out
 * with decorrelated taps. Kotlin port of the C engine's Fdn.
 *
 * Far lusher and more natural than the parallel-comb Freeverb it replaces:
 * the Householder matrix is lossless/orthogonal so energy decays smoothly with
 * no ringing modes, and per-line damping gives a controllable high-frequency
 * decay (brighter or darker tails).
 */
class FdnReverb(private val sampleRate: Int) {

    private class Line(len: Int) {
        val buf = FloatArray(len)
        var pos = 0
        var feedback = 0.8f
    }

    private class AllPass(len: Int, var gain: Float) {
        val buf = FloatArray(len)
        var pos = 0
    }

    private val lines: Array<Line>
    private val damp: Array<OnePole>
    private val ap: Array<AllPass>
    private val tap = FloatArray(8)   // reused tap buffer (no per-sample alloc)
    private var wet = 0f
    private var dry = 1f

    init {
        val scale = sampleRate.toFloat() / 44100f
        val primes = intArrayOf(1687, 2101, 2521, 2999, 3313, 3787, 4201, 4637)
        lines = Array(8) { i ->
            var n = (primes[i] * scale).toInt()
            if (n < 16) n = 16
            Line(n)
        }
        damp = Array(8) { OnePole().apply { set(sampleRate, 6000f) } }
        val apl = intArrayOf(142, 379, 457, 277)
        ap = Array(4) { i -> AllPass((apl[i] * scale).toInt().coerceAtLeast(8), 0.7f) }
        setT60(1.0f)
    }

    /** Approximate reverb time (seconds). */
    fun setT60(t60: Float) {
        val t = t60.coerceAtLeast(0.05f)
        for (i in lines.indices) {
            val dl = lines[i].buf.size.toFloat() / sampleRate
            lines[i].feedback = Math.pow(10.0, -3.0 * dl / t).toFloat()
        }
    }

    fun setDamping(hz: Float) {
        for (d in damp) d.set(sampleRate, hz)
    }

    fun setMix(wetAmount: Float) {
        wet = wetAmount.coerceIn(0f, 1f)
        dry = 1f - wet
    }

    fun isActive() = wet > 0f

    fun reset() {
        for (l in lines) { l.buf.fill(0f); l.pos = 0 }
        for (d in damp) d.reset()
        for (a in ap) { a.buf.fill(0f); a.pos = 0 }
    }

    private fun allPass(i: Int, x: Float): Float {
        val a = ap[i]
        val n = a.buf.size
        val delayed = a.buf[a.pos]
        val y = delayed - a.gain * x
        a.buf[a.pos] = x + a.gain * delayed
        a.pos = (a.pos + 1) % n
        return y
    }

    /**
     * Stereo-in / stereo-out. Writes the wet/dry mix into out[0] (L) and out[1] (R)
     * of the supplied [out] buffer rather than returning a Pair, so the per-sample
     * loop allocates nothing.
     */
    fun processInto(lin: Float, rin: Float, out: FloatArray) {
        var inp = 0.5f * (lin + rin)
        for (i in ap.indices) inp = allPass(i, inp)

        for (i in lines.indices) {
            val l = lines[i]
            var idx = l.pos - 1
            if (idx < 0) idx += l.buf.size
            tap[i] = l.buf[idx]
        }

        // Householder: y = x - (2/N) * sum(x)
        var s = 0f
        for (t in tap) s += t
        val k = 2f / 8f
        for (i in lines.indices) {
            val l = lines[i]
            val fb = damp[i].process(tap[i] - k * s)
            l.buf[l.pos] = inp + fb * l.feedback
            l.pos = (l.pos + 1) % l.buf.size
        }

        val wL = 0.5f * (tap[0] + tap[1] - tap[2] - tap[3])
        val wR = 0.5f * (tap[4] + tap[5] - tap[6] - tap[7])
        out[0] = lin * dry + wL * wet
        out[1] = rin * dry + wR * wet
    }
}
