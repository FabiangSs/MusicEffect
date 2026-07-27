package com.sodamusic.player

import com.sodamusic.player.audio.NativeAudioPlayer
import com.sodamusic.player.audio.decode.Mp3Decoder
import com.sodamusic.player.audio.effects.AudioEffect
import com.sodamusic.player.audio.effects.EffectProcessor
import com.sodamusic.player.audio.effects.FFT
import com.sodamusic.player.audio.effects.Resampler
import com.sodamusic.player.model.PlayState
import com.sodamusic.player.model.Track
import com.sodamusic.player.model.TrackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Path
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine
import kotlin.math.min

/**
 * Desktop player. Real-time, per-chunk pipeline:
 *
 *   JLayer/WAV decode  ->  [per-track EffectProcessor at the playback rate]  ->  SourceDataLine
 *
 * Refactor notes (these were the sources of the old crackle):
 *   - The line is opened at the SOURCE sample rate, so in the common case there is
 *     NO resampling at all (the old code resampled to 44.1k for DSP and back, twice,
 *     with a filter-less linear interpolator -> aliasing on 48k->44.1k downsamples).
 *   - DSP runs at the playback rate (a per-track EffectProcessor), so EQ/reverb/HRTF
 *     coefficients are correct without resampling-for-DSP.
 *   - Mono is upmixed to stereo up front (the old resample branch skipped this for
 *     mono sources -> garbled interleaving).
 *   - No manual throttle: SourceDataLine.write() is blocking and is the only
 *     backpressure, so the buffer can't underrun from a bad delay calc.
 *   - Effects are applied per chunk in real time, so switching a preset mid-track
 *     is live, and seek actually jumps the read head (+ flush).
 */
class DesktopAudioPlayer : NativeAudioPlayer {

    override val sampleRate: Int = 44100

    private var line: SourceDataLine? = null
    private var playJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _playState = MutableStateFlow(PlayState.IDLE)
    override val playState: StateFlow<PlayState> = _playState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    override val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _spectrum = MutableStateFlow(FloatArray(32))
    override val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    @Volatile private var paused = false
    @Volatile private var totalDurationMs: Long = 0
    @Volatile private var pendingEffect: AudioEffect = AudioEffect.NONE
    @Volatile private var pendingSeekMs: Long = -1L

    override val positionMs: Long get() = _currentPosition.value
    override val durationMs: Long get() = totalDurationMs

    override fun play(track: Track, effectProcessor: EffectProcessor) {
        stop()
        _playState.value = PlayState.BUFFERING
        _currentPosition.value = 0L
        pendingEffect = effectProcessor.currentEffect
        pendingSeekMs = -1L

        playJob = scope.launch {
            val decoded = decodeToPcm(track)
            if (decoded == null) {
                _playState.value = PlayState.ERROR
                return@launch
            }
            // Always stereo from here on (mono sources are upmixed up front).
            val srcPcm = if (decoded.channels == 1) monoToStereo(decoded.samples) else decoded.samples
            val srcSr = decoded.sampleRate
            totalDurationMs = (srcPcm.size / 2L) * 1000L / srcSr

            // Open the line at the SOURCE rate. Only if the OS mixer rejects it do we
            // fall back to 48k/44.1k and resample once (single pass, no double hop).
            val opened = openLineAt(srcSr)
            if (opened == null) {
                _playState.value = PlayState.ERROR
                return@launch
            }
            val (dataLine, playSr) = opened
            line = dataLine

            val pcm = if (playSr != srcSr) Resampler.resampleStereo(srcPcm, srcSr, playSr) else srcPcm
            val totalFrames = pcm.size / 2

            // DSP at the playback rate -> correct coefficients, no resample-for-DSP.
            val dsp = EffectProcessor(playSr).also { it.configure(pendingEffect) }
            var currentEffect = pendingEffect

            dataLine.start()
            _playState.value = PlayState.PLAYING

            val chunkFrames = 2048
            val frameSize = 4
            val byteBuf = ByteArray(chunkFrames * frameSize)
            val floatBuf = FloatArray(chunkFrames * 2)
            val spectrumBuf = FloatArray(256)
            var frameOff = 0
            var chunkCounter = 0

            try {
                while (isActive && _playState.value != PlayState.STOPPED) {
                    if (paused) { delay(15); continue }

                    // Live effect switch at the chunk boundary.
                    if (pendingEffect != currentEffect) {
                        currentEffect = pendingEffect
                        dsp.configure(currentEffect)
                    }

                    // Real seek: drop the buffered audio and jump the read head.
                    if (pendingSeekMs >= 0) {
                        val target = (pendingSeekMs * playSr / 1000).toInt().coerceIn(0, (totalFrames - 1))
                        try { dataLine.flush(); dataLine.start() } catch (_: Exception) {}
                        frameOff = target
                        pendingSeekMs = -1L
                    }

                    if (frameOff >= totalFrames) break
                    val frames = min(chunkFrames, totalFrames - frameOff)
                    val base = frameOff * 2

                    if (currentEffect != AudioEffect.NONE) {
                        // s16 -> float, run the chain, -> s16 bytes.
                        for (i in 0 until frames * 2) floatBuf[i] = pcm[base + i] / 32768f
                        dsp.processInterleaved(floatBuf, 0, frames)
                        var bi = 0
                        for (i in 0 until frames * 2) {
                            val s = (floatBuf[i] * 32767f).toInt().coerceIn(-32768, 32767)
                            byteBuf[bi++] = (s and 0xFF).toByte()
                            byteBuf[bi++] = ((s shr 8) and 0xFF).toByte()
                        }
                    } else {
                        // Bit-perfect passthrough (no float round-trip).
                        var bi = 0
                        for (i in 0 until frames * 2) {
                            val s = pcm[base + i].toInt()
                            byteBuf[bi++] = (s and 0xFF).toByte()
                            byteBuf[bi++] = ((s shr 8) and 0xFF).toByte()
                        }
                    }

                    // Blocking write = the only backpressure. Never more than one
                    // buffer ahead, so no underrun from a bad throttle.
                    dataLine.write(byteBuf, 0, frames * frameSize)
                    frameOff += frames
                    _currentPosition.value = frameOff * 1000L / playSr

                    // Spectrum every 4 chunks (~93 ms) to keep GC light. Reuses a buffer.
                    chunkCounter++
                    if (chunkCounter % 4 == 0) updateSpectrum(pcm, frameOff, spectrumBuf)
                }
                try { if (!paused) dataLine.drain() } catch (_: Exception) {}
                _playState.value = PlayState.STOPPED
            } catch (e: Exception) {
                e.printStackTrace()
                _playState.value = PlayState.ERROR
            } finally {
                try { dataLine.close() } catch (_: Exception) {}
                line = null
            }
        }
    }

    /**
     * Try the source rate first; fall back to 48 kHz then 44.1 kHz. Returns the
     * opened line and the rate it actually got. Buffer targets ~350 ms.
     */
    private fun openLineAt(srcSr: Int): Pair<SourceDataLine, Int>? {
        val candidates = linkedSetOf(srcSr, 48000, 44100)
        for (sr in candidates) {
            val fmt = AudioFormat(sr.toFloat(), 16, 2, true, false)
            try {
                val dl = AudioSystem.getSourceDataLine(fmt)
                val bufBytes = (sr * 4 * 350 / 1000).coerceIn(32768, 262144)
                dl.open(fmt, bufBytes)
                return dl to sr
            } catch (_: Exception) {
                // try next candidate rate
            }
        }
        return null
    }

    /** Window the interleaved-stereo PCM around [head], downmix to mono, FFT -> bands. */
    private fun updateSpectrum(samples: ShortArray, head: Int, mono: FloatArray) {
        val window = mono.size
        if (samples.size < window * 2) return
        val startBase = (head - window / 2) * 2
        val start = startBase.coerceIn(0, samples.size - window * 2)
        for (i in 0 until window) {
            val s0 = samples[start + i * 2].toInt()
            val s1 = samples[start + i * 2 + 1].toInt()
            mono[i] = ((s0 + s1) / 2).toFloat() / 32768f
        }
        _spectrum.value = FFT.computeBands(mono, 32)
    }

    private fun monoToStereo(mono: ShortArray): ShortArray {
        val out = ShortArray(mono.size * 2)
        for (i in mono.indices) { out[i * 2] = mono[i]; out[i * 2 + 1] = mono[i] }
        return out
    }

    private data class Decoded(val samples: ShortArray, val sampleRate: Int, val channels: Int)

    private fun decodeToPcm(track: Track): Decoded? {
        return when (val s = track.source) {
            is TrackSource.ContentUri -> decodeDemoTone(track) // desktop doesn't use content URIs
            is TrackSource.Local -> {
                val file = File(s.filePath)
                if (!file.exists()) return decodeDemoTone(track)
                val lower = s.filePath.lowercase()
                when {
                    lower.endsWith(".wav") -> {
                        val wav = readWav(file.toPath()) ?: return decodeDemoTone(track)
                        Decoded(wav.first, wav.second, wav.third)
                    }
                    lower.endsWith(".mp3") -> {
                        val mp3 = Mp3Decoder.decode(file.toPath()) ?: return decodeDemoTone(track)
                        Decoded(mp3.samples, mp3.sampleRate, mp3.channels)
                    }
                    else -> decodeDemoTone(track)
                }
            }
            is TrackSource.Online -> {
                if (s.streamUrl.startsWith("demo://")) {
                    val num = s.streamUrl.substringAfterLast("/").toIntOrNull() ?: 1
                    val baseFreq = 220f + (num - 1) * 55f
                    decodeDemoTone(track, baseFreq)
                } else decodeDemoTone(track)
            }
        }
    }

    private fun decodeDemoTone(track: Track, baseFreq: Float = 440f): Decoded {
        val sr = 44100
        val durMs = track.durationMs.coerceAtLeast(60_000)
        val totalFrames = (sr * durMs / 1000).toInt()
        val out = ShortArray(totalFrames * 2)
        for (i in 0 until totalFrames) {
            val t = i.toFloat() / sr.toFloat()
            val env = (kotlin.math.sin(kotlin.math.PI.toFloat() * t / (durMs / 1000f)) * 0.5f + 0.5f)
            val sample = (
                kotlin.math.sin(2f * kotlin.math.PI.toFloat() * baseFreq * t) * 0.25f +
                kotlin.math.sin(2f * kotlin.math.PI.toFloat() * (baseFreq * 1.25f) * t) * 0.20f +
                kotlin.math.sin(2f * kotlin.math.PI.toFloat() * (baseFreq * 1.5f) * t) * 0.20f +
                kotlin.math.sin(2f * kotlin.math.PI.toFloat() * (baseFreq * 2f) * t) * 0.15f
                ) * env * 0.7f
            val s = (sample * 32767f).toInt().toShort()
            out[i * 2] = s; out[i * 2 + 1] = s
        }
        return Decoded(out, sr, 2)
    }

    private fun readWav(path: Path): Triple<ShortArray, Int, Int>? {
        return try {
            RandomAccessFile(path.toFile(), "r").use { raf ->
                val riff = ByteArray(4); raf.read(riff)
                raf.readInt()
                val wave = ByteArray(4); raf.read(wave)
                var sr = 44100; var channels = 2; var bits = 16; var dataSize = 0L
                while (raf.filePointer < raf.length()) {
                    val id = ByteArray(4); raf.read(id)
                    val size = raf.readInt().toLong() and 0xFFFFFFFFL
                    when (String(id)) {
                        "fmt " -> {
                            raf.readShort()
                            channels = raf.readShort().toInt() and 0xFFFF
                            sr = raf.readInt()
                            raf.readInt()
                            raf.readShort()
                            bits = raf.readShort().toInt() and 0xFFFF
                            if (size > 16) raf.skipBytes((size - 16).toInt())
                        }
                        "data" -> { dataSize = size; break }
                        else -> raf.skipBytes(size.toInt())
                    }
                }
                if (dataSize == 0L || bits != 16) return null
                val totalSamples = (dataSize / 2).toInt()
                val raw = ShortArray(totalSamples)
                val bb = ByteArray(dataSize.toInt())
                raf.readFully(bb)
                for (i in 0 until totalSamples) {
                    raw[i] = ((bb[i * 2 + 1].toInt() shl 8) or (bb[i * 2].toInt() and 0xFF)).toShort()
                }
                Triple(raw, sr, channels)
            }
        } catch (_: Exception) { null }
    }

    override fun pause() {
        paused = true
        if (_playState.value == PlayState.PLAYING || _playState.value == PlayState.BUFFERING) {
            _playState.value = PlayState.PAUSED
        }
        try { line?.stop() } catch (_: Exception) {}
    }

    override fun resume() {
        paused = false
        if (_playState.value == PlayState.PAUSED) _playState.value = PlayState.PLAYING
        try { line?.start() } catch (_: Exception) {}
    }

    override fun stop() {
        _playState.value = PlayState.STOPPED
        paused = false
        pendingSeekMs = -1L
        playJob?.cancel()
        playJob = null
        try { line?.stop(); line?.flush(); line?.close() } catch (_: Exception) {}
        line = null
        _spectrum.value = FloatArray(32)
    }

    override fun seekTo(positionMs: Long) {
        pendingSeekMs = positionMs.coerceAtLeast(0L)
        _currentPosition.value = positionMs
    }

    override fun applyEffect(effect: AudioEffect) {
        pendingEffect = effect
    }

    override fun setVolume(volume: Float) {
        val dl = line ?: return
        try {
            val gain = dl.getControl(FloatControl.Type.MASTER_GAIN) as? FloatControl
            gain?.value = 20f * kotlin.math.log10(volume.coerceAtLeast(0.001f).toDouble()).toFloat()
        } catch (_: Exception) {}
    }

    override fun release() {
        stop()
        scope.coroutineContext[Job]?.cancel()
    }
}
