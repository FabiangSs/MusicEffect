package com.sodamusic.player.audio.effects

import kotlin.math.PI
import kotlin.math.sin

/**
 * Vinyl wow/flutter + surface noise (Kotlin port of the C engine's Vinyl).
 * Wow (~0.7 Hz) and flutter (~9 Hz) modulate a tiny delay line so the pitch
 * wobbles like a turntable, instead of just amplitude-modulating as the old
 * engine did. A cheap LCG adds broadband surface hiss/crackle.
 */
class VinylProcessor(private val sampleRate: Int) {
    private val buf = FloatArray(2048)
    private var pos = 0
    private var phase = 0f
    private var wow = 0f
    private var flutter = 0f
    private var noise = 0f
    private var rng = 12345f

    fun set(wowAmount: Float, flutterAmount: Float, noiseAmount: Float) {
        wow = wowAmount
        flutter = flutterAmount
        noise = noiseAmount
    }

    fun isActive() = wow > 0f || flutter > 0f || noise > 0f

    fun reset() {
        buf.fill(0f)
        pos = 0
        phase = 0f
    }

    fun process(x: Float): Float {
        if (wow <= 0f && flutter <= 0f && noise <= 0f) return x
        phase += 2f * PI.toFloat() * 0.7f / sampleRate
        val flt = phase * 13f
        val mod = sin(phase) * wow + sin(flt) * flutter
        val delay = 8f + 30f * mod
        val n = buf.size
        buf[pos] = x
        val di = delay.toInt()
        val df = delay - di
        var i0 = pos - di; if (i0 < 0) i0 += n
        var i1 = i0 - 1; if (i1 < 0) i1 += n
        pos = (pos + 1) % n
        var y = buf[i0] + (buf[i1] - buf[i0]) * df
        if (noise > 0f) y += rand() * noise
        return y
    }

    private fun rand(): Float {
        rng = rng * 1103515245f + 12345f
        val r = rng / 65536f - (rng / 65536f).toInt().toFloat()
        return 2f * r - 1f
    }
}
