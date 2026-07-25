package com.sodamusic.player

import com.sodamusic.player.audio.NativeAudioPlayer
import com.sodamusic.player.audio.effects.AudioEffect
import com.sodamusic.player.audio.effects.EffectProcessor
import com.sodamusic.player.model.PlayState
import com.sodamusic.player.model.Track
import com.sodamusic.player.model.TrackSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.ExperimentalForeignApi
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
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSURL
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import kotlin.math.PI
import kotlin.math.sin

@OptIn(ExperimentalForeignApi::class)
class IOSAudioPlayer : NativeAudioPlayer {

    override val sampleRate: Int = 44100

    private var player: AVAudioPlayer? = null
    private var playJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val _playState = MutableStateFlow(PlayState.IDLE)
    override val playState: StateFlow<PlayState> = _playState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    override val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    override val spectrum: StateFlow<FloatArray> = MutableStateFlow(FloatArray(0))

    private var totalDuration: Long = 0
    private var currentEffect: AudioEffect = AudioEffect.NONE

    override val positionMs: Long get() = _currentPosition.value
    override val durationMs: Long get() = totalDuration

    override fun play(track: Track, effectProcessor: EffectProcessor) {
        stop()
        _playState.value = PlayState.BUFFERING
        _currentPosition.value = 0L

        val url = when (val source = track.source) {
            is TrackSource.Local -> NSURL.fileURLWithPath(source.filePath)
            is TrackSource.Online -> {
                if (source.streamUrl.startsWith("demo://")) {
                    val serial = source.streamUrl.substringAfterLast('/').toIntOrNull() ?: 1
                    val baseFreq = 220f + (serial - 1) * 55f
                    createDemoWav(track.durationMs.coerceAtLeast(60_000), baseFreq)?.let { NSURL.fileURLWithPath(it) }
                } else {
                    NSURL.URLWithString(source.streamUrl)
                }
            }
            is TrackSource.ContentUri -> NSURL.URLWithString(source.uri)
        }

        if (url == null) {
            _playState.value = PlayState.ERROR
            return
        }

        val audioPlayer = AVAudioPlayer(url, null)
        if (audioPlayer == null) {
            _playState.value = PlayState.ERROR
            return
        }

        audioPlayer.prepareToPlay()
        applyEffect(effectProcessor.currentEffect)
        totalDuration = (audioPlayer.duration * 1000.0).toLong().coerceAtLeast(track.durationMs)
        player = audioPlayer

        if (!audioPlayer.play()) {
            _playState.value = PlayState.ERROR
            return
        }
        _playState.value = PlayState.PLAYING
        startPositionTicker()
    }

    private fun startPositionTicker() {
        playJob?.cancel()
        playJob = scope.launch {
            while (isActive && _playState.value == PlayState.PLAYING) {
                val current = player ?: break
                _currentPosition.value = (current.currentTime * 1000.0).toLong()
                if (totalDuration > 0 && _currentPosition.value >= totalDuration - 120) {
                    _playState.value = PlayState.STOPPED
                    break
                }
                delay(100)
            }
        }
    }

    override fun pause() {
        player?.pause()
        _playState.value = PlayState.PAUSED
    }

    override fun resume() {
        val current = player ?: return
        if (current.play()) {
            _playState.value = PlayState.PLAYING
            startPositionTicker()
        }
    }

    override fun stop() {
        playJob?.cancel()
        playJob = null
        player?.stop()
        player = null
        _playState.value = PlayState.STOPPED
        _currentPosition.value = 0L
        totalDuration = 0L
    }

    override fun seekTo(positionMs: Long) {
        player?.currentTime = positionMs.toDouble().coerceAtLeast(0.0) / 1000.0
        _currentPosition.value = positionMs.coerceAtLeast(0L)
    }

    override fun setVolume(volume: Float) {
        player?.volume = volume.coerceIn(0f, 1f)
    }

    override fun applyEffect(effect: AudioEffect) {
        currentEffect = effect
        val p = player ?: return
        p.enableRate = true
        when (effect) {
            AudioEffect.NONE -> {
                p.rate = 1.0f
                p.pan = 0.0f
                p.volume = 1.0f
            }
            AudioEffect.SMART -> {
                p.rate = 1.02f
                p.pan = 0.0f
                p.volume = 1.0f
            }
            AudioEffect.SURROUND_360 -> {
                p.rate = 1.01f
                p.pan = 0.28f
                p.volume = 1.0f
            }
            AudioEffect.SUPER_BASS -> {
                p.rate = 0.98f
                p.pan = 0.0f
                p.volume = 1.08f
            }
            AudioEffect.CLEAR_VOCALS -> {
                p.rate = 1.03f
                p.pan = 0.0f
                p.volume = 0.98f
            }
            AudioEffect.AUDIO_3D -> {
                p.rate = 1.01f
                p.pan = -0.18f
                p.volume = 1.0f
            }
            AudioEffect.HIFI_LIVE -> {
                p.rate = 1.01f
                p.pan = 0.0f
                p.volume = 1.03f
            }
            AudioEffect.DYNAMIC_EDM -> {
                p.rate = 1.05f
                p.pan = 0.0f
                p.volume = 1.08f
            }
            AudioEffect.ROCK -> {
                p.rate = 1.03f
                p.pan = 0.0f
                p.volume = 1.05f
            }
            AudioEffect.VINTAGE -> {
                p.rate = 0.94f
                p.pan = 0.0f
                p.volume = 0.95f
            }
        }
    }

    override fun release() {
        stop()
        scope.coroutineContext[Job]?.cancel()
    }

    private fun createDemoWav(durationMs: Long, baseFreq: Float): String? {
        val sampleRate = 44100
        val channels = 2
        val frames = (sampleRate * durationMs / 1000L).toInt()
        val pcm = ByteArray(frames * channels * 2)
        var o = 0
        for (i in 0 until frames) {
            val t = i.toFloat() / sampleRate
            val env = sin(PI.toFloat() * t / (durationMs / 1000f)).coerceAtLeast(0f)
            val mixed = (
                sin(2f * PI.toFloat() * baseFreq * t) * 0.25f +
                sin(2f * PI.toFloat() * (baseFreq * 1.25f) * t) * 0.20f +
                sin(2f * PI.toFloat() * (baseFreq * 1.5f) * t) * 0.20f +
                sin(2f * PI.toFloat() * (baseFreq * 2f) * t) * 0.15f
            ) * (0.55f + env * 0.45f)
            val sample = (mixed.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            val lo = (sample.toInt() and 0xFF).toByte()
            val hi = ((sample.toInt() shr 8) and 0xFF).toByte()
            pcm[o++] = lo; pcm[o++] = hi
            pcm[o++] = lo; pcm[o++] = hi
        }

        val dataSize = pcm.size
        val wav = ByteArray(44 + dataSize)
        fun putU16(pos: Int, v: Int) {
            wav[pos] = (v and 0xFF).toByte()
            wav[pos + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun putU32(pos: Int, v: Int) {
            wav[pos] = (v and 0xFF).toByte()
            wav[pos + 1] = ((v shr 8) and 0xFF).toByte()
            wav[pos + 2] = ((v shr 16) and 0xFF).toByte()
            wav[pos + 3] = ((v shr 24) and 0xFF).toByte()
        }
        wav[0] = 'R'.code.toByte(); wav[1] = 'I'.code.toByte(); wav[2] = 'F'.code.toByte(); wav[3] = 'F'.code.toByte()
        putU32(4, 36 + dataSize)
        wav[8] = 'W'.code.toByte(); wav[9] = 'A'.code.toByte(); wav[10] = 'V'.code.toByte(); wav[11] = 'E'.code.toByte()
        wav[12] = 'f'.code.toByte(); wav[13] = 'm'.code.toByte(); wav[14] = 't'.code.toByte(); wav[15] = ' '.code.toByte()
        putU32(16, 16)
        putU16(20, 1)
        putU16(22, channels)
        putU32(24, sampleRate)
        putU32(28, sampleRate * channels * 2)
        putU16(32, channels * 2)
        putU16(34, 16)
        wav[36] = 'd'.code.toByte(); wav[37] = 'a'.code.toByte(); wav[38] = 't'.code.toByte(); wav[39] = 'a'.code.toByte()
        putU32(40, dataSize)
        pcm.copyInto(wav, destinationOffset = 44)

        val docsDir = "${NSHomeDirectory()}/Documents"
        val outPath = "$docsDir/sodamusic_demo_${baseFreq.toInt()}.wav"
        val fp = fopen(outPath, "wb") ?: return null
        try {
            wav.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1u, wav.size.toULong(), fp)
            }
        } finally {
            fclose(fp)
        }
        return outPath
    }
}
