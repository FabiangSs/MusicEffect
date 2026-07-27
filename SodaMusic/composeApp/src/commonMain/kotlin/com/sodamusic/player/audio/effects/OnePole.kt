package com.sodamusic.player.audio.effects

import kotlin.math.exp

/**
 * One-pole low-pass: y += a * (x - y). Used for reverb feedback damping,
 * HRTF head-shadow, and the karaoke bass-keeper. Mirrors the OnePole in the
 * native C engine.
 */
class OnePole {
    private var a = 1f
    private var z = 0f

    fun set(sampleRate: Int, hz: Float) {
        val t = exp(-2.0 * Math.PI * hz / sampleRate).toFloat()
        a = 1f - t
    }

    fun process(x: Float): Float {
        z += a * (x - z)
        return z
    }

    fun reset() { z = 0f }
}
