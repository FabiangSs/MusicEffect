package com.sodamusic.player

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.Visualizer
import com.sodamusic.player.audio.MediaCodecDecoder
import com.sodamusic.player.audio.NativeAudioPlayer
import com.sodamusic.player.audio.effects.AudioEffect
import com.sodamusic.player.audio.effects.EffectProcessor
import com.sodamusic.player.audio.effects.NativeDsp
import com.sodamusic.player.model.PlayState
import com.sodamusic.player.model.Track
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

/**
 * Android player built on a fully owned pipeline:
 *
 *   MediaCodec decode  ->  native SodaDSP (HRTF 3D + FDN reverb, C/NDK)  ->  AudioTrack
 *
 * Owning the decode/playback path is what lets us insert real custom DSP on
 * Android (the old MediaPlayer + platform-AudioFx path couldn't). Effects are
 * applied per chunk in real time, so switching a preset mid-track is live.
 *
 * The Visualizer attaches to the AudioTrack session so the on-screen spectrum
 * reflects the post-DSP output. If the native lib is unavailable we fall back
 * to plain PCM playback (no crash).
 */
class AndroidAudioPlayer : NativeAudioPlayer {

    override val sampleRate: Int = 44100

    private var audioTrack: AudioTrack? = null
    private var nativeDsp: NativeDsp? = null
    private var visualizer: Visualizer? = null
    private var playJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val _playState = MutableStateFlow(PlayState.IDLE)
    override val playState: StateFlow<PlayState> = _playState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    override val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _spectrum = MutableStateFlow(FloatArray(SPECTRUM_BANDS))
    override val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    @Volatile private var totalDurationMs: Long = 0
    @Volatile private var currentSampleRate: Int = 44100
    @Volatile private var paused = false
    @Volatile private var pendingEffect: AudioEffect = AudioEffect.NONE
    @Volatile private var pendingSeekMs: Long = -1L
    @Volatile private var volume: Float = 1f

    override val positionMs: Long get() = _currentPosition.value
    override val durationMs: Long get() = totalDurationMs

    override fun play(track: Track, effectProcessor: EffectProcessor) {
        stop()
        _playState.value = PlayState.BUFFERING
        _currentPosition.value = 0L
        pendingEffect = effectProcessor.currentEffect
        pendingSeekMs = -1L

        playJob = scope.launch {
            val decoded = MediaCodecDecoder.decode(appContext, track)
            if (decoded == null) {
                _playState.value = PlayState.ERROR
                return@launch
            }
            val pcm = decoded.samples
            val sr = decoded.sampleRate
            currentSampleRate = sr
            totalDurationMs = (pcm.size / 2L) * 1000L / sr

            // Native DSP at the source rate. Created only when an effect is
            // active (or the lib is missing -> null -> plain playback).
            val dsp = if (NativeDsp.available) NativeDsp.create(sr) else null
            nativeDsp = dsp
            var currentEffect = pendingEffect
            dsp?.configure(currentEffect)

            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf * 2, 64 * 1024)
            val at = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: Exception) {
                e.printStackTrace()
                _playState.value = PlayState.ERROR
                return@launch
            }
            audioTrack = at
            try { at.setVolume(volume) } catch (_: Exception) {}
            attachVisualizer(at.audioSessionId)
            at.play()
            _playState.value = PlayState.PLAYING
            startPositionTracking(pcm, sr)

            val chunkFrames = 1024
            val floatBuf = FloatArray(chunkFrames * 2)
            val byteBuf = ByteArray(chunkFrames * 4)
            var frameOff = 0
            val totalFrames = pcm.size / 2

            try {
                while (isActive && _playState.value != PlayState.STOPPED) {
                    if (paused) { delay(20); continue }

                    // Live effect switch (applied at chunk boundary).
                    if (pendingEffect != currentEffect) {
                        currentEffect = pendingEffect
                        dsp?.configure(currentEffect)
                    }

                    // Best-effort seek: flush and jump the read head.
                    if (pendingSeekMs >= 0) {
                        val target = (pendingSeekMs * sr / 1000).toInt().coerceIn(0, totalFrames - 1)
                        try { at.pause(); at.flush(); at.play() } catch (_: Exception) {}
                        frameOff = target
                        pendingSeekMs = -1L
                    }

                    if (frameOff >= totalFrames) break
                    val frames = minOf(chunkFrames, totalFrames - frameOff)
                    val base = frameOff * 2

                    if (currentEffect != AudioEffect.NONE && dsp != null) {
                        // s16 -> float, run native DSP, -> s16 bytes.
                        for (i in 0 until frames * 2) floatBuf[i] = pcm[base + i] / 32768f
                        dsp.process(floatBuf, frames)
                        var bi = 0
                        for (i in 0 until frames * 2) {
                            val s = (floatBuf[i] * 32767f).toInt().coerceIn(-32768, 32767)
                            byteBuf[bi++] = (s and 0xFF).toByte()
                            byteBuf[bi++] = ((s shr 8) and 0xFF).toByte()
                        }
                    } else {
                        // Raw PCM straight to bytes.
                        var bi = 0
                        for (i in 0 until frames * 2) {
                            val s = pcm[base + i].toInt()
                            byteBuf[bi++] = (s and 0xFF).toByte()
                            byteBuf[bi++] = ((s shr 8) and 0xFF).toByte()
                        }
                    }

                    val written = at.write(byteBuf, 0, frames * 4, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    frameOff += frames
                    _currentPosition.value = frameOff * 1000L / sr
                }
                try { if (!paused) at.stop() } catch (_: Exception) {}
                _playState.value = PlayState.STOPPED
            } catch (e: Exception) {
                e.printStackTrace()
                _playState.value = PlayState.ERROR
            } finally {
                try { at.release() } catch (_: Exception) {}
                audioTrack = null
                try { dsp?.release() } catch (_: Exception) {}
                nativeDsp = null
                detachVisualizer()
            }
        }
    }

    private fun startPositionTracking(pcm: ShortArray, sr: Int) {
        // _currentPosition is updated in the playback loop; nothing extra needed.
    }

    private fun attachVisualizer(sessionId: Int) {
        scope.launch {
            val granted = AndroidFilePicker.requestPermission(Manifest.permission.RECORD_AUDIO)
            if (granted) attachVisualizerInternal(sessionId)
        }
    }

    private fun attachVisualizerInternal(sessionId: Int) {
        detachVisualizer()
        try {
            val viz = Visualizer(sessionId)
            val captureSize = Visualizer.getCaptureSizeRange().let { it.getOrElse(1) { 256 } }
            viz.captureSize = captureSize.coerceAtLeast(64)
            viz.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        val data = fft ?: return
                        _spectrum.value = fftToBands(data)
                    }
                },
                Visualizer.getMaxCaptureRate() / 2,
                false,
                true
            )
            viz.enabled = true
            visualizer = viz
        } catch (_: Exception) {
            visualizer = null
        }
    }

    private fun detachVisualizer() {
        try { visualizer?.enabled = false; visualizer?.release() } catch (_: Exception) {}
        visualizer = null
        _spectrum.value = FloatArray(SPECTRUM_BANDS)
    }

    /** Convert Android Visualizer FFT bytes (interleaved re/im, scaled -128..127) to log-spaced bands. */
    private fun fftToBands(fft: ByteArray): FloatArray {
        val n = fft.size / 2
        if (n <= 1) return FloatArray(SPECTRUM_BANDS)
        val mags = FloatArray(n)
        var maxVal = 1e-9f
        for (k in 1 until n) {
            val re = fft[k * 2].toFloat()
            val im = fft[k * 2 + 1].toFloat()
            val mag = Math.sqrt((re * re + im * im).toDouble()).toFloat()
            mags[k] = mag
            if (mag > maxVal) maxVal = mag
        }
        val out = FloatArray(SPECTRUM_BANDS)
        val logN = kotlin.math.ln(n.toFloat())
        var prevBin = 0
        for (b in 0 until SPECTRUM_BANDS) {
            val hi = (logN * (b + 1) / SPECTRUM_BANDS).coerceIn(0f, logN)
            val binHi = kotlin.math.exp(hi.toDouble()).toInt().coerceIn(prevBin + 1, n)
            var sum = 0f; var count = 0
            for (k in (prevBin + 1) until binHi) {
                if (k in 1 until n) { sum += mags[k]; count++ }
            }
            val avg = if (count > 0) sum / count else 0f
            out[b] = (Math.pow((avg / maxVal).toDouble(), 0.6)).toFloat().coerceIn(0f, 1f)
            prevBin = binHi
        }
        return out
    }

    override fun pause() {
        paused = true
        try { audioTrack?.pause() } catch (_: Exception) {}
        if (_playState.value == PlayState.PLAYING || _playState.value == PlayState.BUFFERING) {
            _playState.value = PlayState.PAUSED
        }
    }

    override fun resume() {
        paused = false
        try { audioTrack?.play() } catch (_: Exception) {}
        if (_playState.value == PlayState.PAUSED) _playState.value = PlayState.PLAYING
    }

    override fun stop() {
        _playState.value = PlayState.STOPPED
        paused = false
        playJob?.cancel()
        playJob = null
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { nativeDsp?.release() } catch (_: Exception) {}
        nativeDsp = null
        detachVisualizer()
        totalDurationMs = 0
    }

    override fun seekTo(positionMs: Long) {
        pendingSeekMs = positionMs.coerceAtLeast(0L)
        _currentPosition.value = positionMs
    }

    override fun applyEffect(effect: AudioEffect) {
        pendingEffect = effect
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        try { audioTrack?.setVolume(volume) } catch (_: Exception) {}
    }

    override fun release() {
        stop()
        scope.coroutineContext[Job]?.cancel()
    }

    companion object {
        lateinit var appContext: Context
        private const val SPECTRUM_BANDS = 32
        @Suppress("unused")
        private const val TAG = "SodaAudio"
    }
}
