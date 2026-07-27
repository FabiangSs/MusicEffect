package com.sodamusic.player.audio.effects

import kotlin.math.abs
import kotlin.math.tanh

/**
 * Chains all DSP blocks. Mirrors the native C engine (soda_dsp.c) so desktop
 * and Android sound the same:
 *
 *   EQ (5-band, separate L/R) -> compressor -> saturation ->
 *   spatial stage (HRTF binaural / karaoke) -> M/S widener ->
 *   FDN reverb -> vinyl wow/flutter -> soft-clip.
 *
 * The spatial presets (360° / 3D / spatial / live / hall) render the Mid signal
 * to a static front HRTF and the Side (ambience) signal through a rotating
 * HRTF, so the sound genuinely orbits the head instead of faking width with a
 * Haas delay. Processes interleaved stereo float [-1, 1]; all scratch buffers
 * are reused across calls.
 */
class EffectProcessor(private val sampleRate: Int) {

    // EQ: 5 bands, with SEPARATE state per channel (the old single-biquad chain
    // leaked state between L and R - fixed here to match the C engine).
    private val eqL = Array(5) { BiquadFilter(sampleRate) }
    private val eqR = Array(5) { BiquadFilter(sampleRate) }

    private val compL = Compressor(sampleRate)
    private val compR = Compressor(sampleRate)
    private val reverb = FdnReverb(sampleRate)
    private val hrtfMid = HrtfBinaural(sampleRate)
    private val hrtfSide = HrtfBinaural(sampleRate)
    private val bassKeep = OnePole()   // karaoke: keep center bass
    private val vinyl = VinylProcessor(sampleRate)

    private var spatialMode = SpatialMode.NONE
    private var satDrive = 0f
    private var sideGain = 1f
    private var outGain = 1f

    // Reusable scratch buffers, grown on first use.
    private var left = FloatArray(0)
    private var right = FloatArray(0)
    // Reused stereo output holder for the HRTF/reverb renderers so the per-sample
    // loop allocates nothing (avoids Pair<Float,Float> boxing).
    private val stereoOut = FloatArray(2)

    var currentEffect: AudioEffect = AudioEffect.NONE
        private set

    init {
        bassKeep.set(sampleRate, 220f)
        configure(AudioEffect.NONE)
    }

    fun configure(effect: AudioEffect) {
        currentEffect = effect

        // Neutral baseline.
        eqSet(0, PEAKING, 500f, 1f, 0f)
        eqSet(1, PEAKING, 1500f, 1f, 0f)
        eqSet(2, PEAKING, 4000f, 1f, 0f)
        eqSet(3, LOWSHELF, 200f, 1f, 0f)
        eqSet(4, HIGHSHELF, 6000f, 1f, 0f)
        compL.setParameters(0f, 1f, 10f, 100f, 0f)
        compR.setParameters(0f, 1f, 10f, 100f, 0f)
        sideGain = 1f; satDrive = 0f; outGain = 1f
        spatialMode = SpatialMode.NONE
        reverb.setT60(1.0f); reverb.setDamping(6000f); reverb.setMix(0f)
        vinyl.set(0f, 0f, 0f)
        hrtfMid.place(0f, 0f); hrtfSide.place(0f, 0f)
        hrtfMid.gain = 1f; hrtfSide.gain = 0f

        when (effect) {
            AudioEffect.NONE -> Unit

            AudioEffect.SMART -> {
                eqSet(3, LOWSHELF, 150f, 1f, 3f)
                eqSet(2, PEAKING, 3000f, 1.5f, 2f)
                eqSet(4, HIGHSHELF, 8000f, 1f, 2f)
                compL.setParameters(-12f, 2f, 10f, 200f, 1f)
                compR.setParameters(-12f, 2f, 10f, 200f, 1f)
                sideGain = 1.2f
            }

            AudioEffect.SURROUND_360 -> {
                spatialMode = SpatialMode.ROTATE
                hrtfSide.rotate(0.12f, 1.05f)
                hrtfMid.place(0f, 0.15f)
                hrtfMid.gain = 1.0f; hrtfSide.gain = 1.1f
                reverb.setT60(2.0f); reverb.setDamping(5500f); reverb.setMix(0.28f)
                eqSet(4, HIGHSHELF, 8000f, 1f, 1.5f)
                sideGain = 1.15f
            }

            AudioEffect.SUPER_BASS -> {
                eqSet(3, LOWSHELF, 80f, 1f, 12f)
                eqSet(0, PEAKING, 200f, 0.8f, 4f)
                compL.setParameters(-14f, 3f, 8f, 150f, 2f)
                compR.setParameters(-14f, 3f, 8f, 150f, 2f)
                sideGain = 1.05f
                outGain = 0.9f
            }

            AudioEffect.CLEAR_VOCALS -> {
                eqSet(3, LOWSHELF, 250f, 1f, -4f)
                eqSet(1, PEAKING, 2500f, 1.2f, 5f)
                eqSet(2, PEAKING, 5000f, 0.8f, 3f)
                eqSet(4, HIGHSHELF, 8000f, 1f, 2f)
                compL.setParameters(-10f, 2f, 5f, 100f, 1f)
                compR.setParameters(-10f, 2f, 5f, 100f, 1f)
                sideGain = 0.9f
            }

            AudioEffect.AUDIO_3D -> {
                spatialMode = SpatialMode.ROTATE
                hrtfSide.rotate(0.07f, 0.7f)
                hrtfMid.place(0f, 0.25f)
                hrtfMid.gain = 1.0f; hrtfSide.gain = 0.9f
                reverb.setT60(1.4f); reverb.setDamping(6500f); reverb.setMix(0.18f)
                eqSet(3, LOWSHELF, 200f, 1f, -2f)
                sideGain = 1.1f
            }

            AudioEffect.HIFI_LIVE -> {
                spatialMode = SpatialMode.FRONT
                hrtfMid.place(0f, 0.1f)
                hrtfMid.gain = 1.0f; hrtfSide.gain = 0.0f
                reverb.setT60(2.4f); reverb.setDamping(5000f); reverb.setMix(0.30f)
                eqSet(4, HIGHSHELF, 7000f, 1f, 3f)
                eqSet(3, LOWSHELF, 120f, 1f, 2f)
                compL.setParameters(-8f, 2.5f, 15f, 300f, 2f)
                compR.setParameters(-8f, 2.5f, 15f, 300f, 2f)
                sideGain = 1.2f
            }

            AudioEffect.DYNAMIC_EDM -> {
                eqSet(3, LOWSHELF, 100f, 1f, 8f)
                eqSet(4, HIGHSHELF, 9000f, 1f, 6f)
                eqSet(0, PEAKING, 300f, 2f, -3f)
                compL.setParameters(-10f, 6f, 3f, 50f, 4f)
                compR.setParameters(-10f, 6f, 3f, 50f, 4f)
                sideGain = 1.3f
                satDrive = 0.1f
            }

            AudioEffect.ROCK -> {
                eqSet(3, LOWSHELF, 100f, 1f, 5f)
                eqSet(2, PEAKING, 3000f, 1f, 3f)
                eqSet(4, HIGHSHELF, 6000f, 1f, 4f)
                eqSet(0, PEAKING, 400f, 1.5f, -3f)
                compL.setParameters(-8f, 5f, 5f, 80f, 3f)
                compR.setParameters(-8f, 5f, 5f, 80f, 3f)
                satDrive = 0.15f
                sideGain = 1.2f
            }

            AudioEffect.VINTAGE -> {
                eqSet(3, LOWSHELF, 100f, 1f, -8f)
                eqSet(4, HIGHSHELF, 5000f, 1f, -6f)
                eqSet(1, PEAKING, 1500f, 0.7f, 2f)
                satDrive = 0.25f
                vinyl.set(0.003f, 0.001f, 0.0008f)
                reverb.setT60(0.8f); reverb.setDamping(4500f); reverb.setMix(0.10f)
                sideGain = 0.9f
            }

            AudioEffect.SPATIAL_AUDIO -> {
                spatialMode = SpatialMode.ROTATE
                hrtfSide.rotate(0.09f, 1.25f)
                hrtfMid.place(0f, 0.2f)
                hrtfMid.gain = 1.0f; hrtfSide.gain = 1.25f
                reverb.setT60(2.6f); reverb.setDamping(5200f); reverb.setMix(0.34f)
                eqSet(4, HIGHSHELF, 8000f, 1f, 1.5f)
                eqSet(3, LOWSHELF, 100f, 1f, 2f)
                sideGain = 1.2f
            }

            AudioEffect.CONCERT_HALL -> {
                spatialMode = SpatialMode.FRONT
                hrtfMid.place(0f, 0.08f)
                hrtfMid.gain = 1.0f; hrtfSide.gain = 0.0f
                reverb.setT60(3.4f); reverb.setDamping(4500f); reverb.setMix(0.42f)
                eqSet(4, HIGHSHELF, 7000f, 1f, 2f)
                eqSet(3, LOWSHELF, 120f, 1f, 2f)
                sideGain = 1.25f
            }

            AudioEffect.KARAOKE -> {
                spatialMode = SpatialMode.KARAOKE
                eqSet(1, PEAKING, 2500f, 1.2f, 3f)
                eqSet(4, HIGHSHELF, 8000f, 1f, 2f)
                reverb.setT60(1.2f); reverb.setDamping(6000f); reverb.setMix(0.12f)
                sideGain = 1.4f
                outGain = 0.95f
            }
        }

        // Full reset on preset change so filter/delay/reverb state doesn't leak.
        reset()
    }

    /**
     * Process interleaved stereo buffer [L,R,L,R,...] in place.
     * Frame count = buffer.size / 2 (measured from [offset]).
     */
    fun processInterleaved(buffer: FloatArray, offset: Int, frameCount: Int) {
        if (left.size < frameCount) {
            left = FloatArray(frameCount)
            right = FloatArray(frameCount)
        }

        // Deinterleave.
        for (i in 0 until frameCount) {
            left[i] = buffer[offset + i * 2]
            right[i] = buffer[offset + i * 2 + 1]
        }

        // EQ chain - separate state per channel, cascaded band-by-band.
        for (band in 0..4) {
            eqL[band].processBlock(left, left, 0, frameCount)
            eqR[band].processBlock(right, right, 0, frameCount)
        }

        val drive = if (satDrive > 0f) 1f + satDrive * 4f else 0f
        val useReverb = reverb.isActive()
        val useVinyl = vinyl.isActive()
        val og = outGain

        // Per-sample: compressor -> saturation -> spatial -> widener -> reverb -> vinyl -> out.
        for (i in 0 until frameCount) {
            var l = compL.processSample(left[i])
            var r = compR.processSample(right[i])

            if (drive > 0f) {
                l = tanh(l * drive)
                r = tanh(r * drive)
            }

            // Spatial stage.
            when (spatialMode) {
                SpatialMode.ROTATE -> {
                    val mid = 0.5f * (l + r)
                    val side = 0.5f * (l - r)
                    hrtfMid.renderInto(mid, stereoOut)
                    val ml = stereoOut[0]; val mr = stereoOut[1]
                    hrtfSide.renderInto(side, stereoOut)
                    val sl = stereoOut[0]; val sr = stereoOut[1]
                    l = ml + sl
                    r = mr + sr
                }
                SpatialMode.FRONT -> {
                    val mid = 0.5f * (l + r)
                    val side = 0.5f * (l - r)
                    hrtfMid.renderInto(mid, stereoOut)
                    l = stereoOut[0] + side
                    r = stereoOut[1] - side
                }
                SpatialMode.KARAOKE -> {
                    val mid = 0.5f * (l + r)
                    val side = 0.5f * (l - r)
                    val bass = bassKeep.process(mid)
                    l = side + bass
                    r = -side + bass
                }
                SpatialMode.NONE -> Unit
            }

            // M/S widener with a mono-compat clamp (|side| can't run away).
            if (sideGain != 1f) {
                val mid = 0.5f * (l + r)
                var side = 0.5f * (l - r) * sideGain
                val lim = abs(mid) * 1.5f + 0.05f
                if (side > lim) side = lim
                if (side < -lim) side = -lim
                l = mid + side
                r = mid - side
            }

            // FDN reverb.
            if (useReverb) {
                reverb.processInto(l, r, stereoOut)
                l = stereoOut[0]; r = stereoOut[1]
            }

            // Vinyl wow/flutter + noise.
            if (useVinyl) {
                l = vinyl.process(l)
                r = vinyl.process(r)
            }

            // Output gain + soft clip to protect the DAC.
            buffer[offset + i * 2] = tanh(l * og)
            buffer[offset + i * 2 + 1] = tanh(r * og)
        }
    }

    fun reset() {
        for (b in 0..4) { eqL[b].reset(); eqR[b].reset() }
        compL.reset(); compR.reset()
        reverb.reset()
        hrtfMid.reset(); hrtfSide.reset()
        vinyl.reset()
        bassKeep.reset()
    }

    // EQ band type ids (match the C engine).
    private companion object {
        const val PEAKING = 0
        const val LOWSHELF = 1
        const val HIGHSHELF = 2
        const val LOWPASS = 3
        const val NOTCH = 4
    }

    private fun eqSet(band: Int, type: Int, hz: Float, q: Float, gain: Float) {
        for (c in 0..1) {
            val bq = if (c == 0) eqL[band] else eqR[band]
            when (type) {
                PEAKING -> bq.setPeaking(hz, q, gain)
                LOWSHELF -> bq.setLowShelf(hz, gain)
                HIGHSHELF -> bq.setHighShelf(hz, gain)
                LOWPASS -> bq.setLowPass(hz, q)
                NOTCH -> bq.setNotch(hz, q)
            }
        }
    }

    private enum class SpatialMode { NONE, ROTATE, FRONT, KARAOKE }
}
