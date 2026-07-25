package com.sodamusic.player

import com.sodamusic.player.audio.NativeAudioPlayer
import com.sodamusic.player.audio.effects.EffectProcessor
import com.sodamusic.player.model.PlayState
import com.sodamusic.player.model.Track
import com.sodamusic.player.model.TrackSource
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
import platform.Foundation.NSURL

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

    override val positionMs: Long get() = _currentPosition.value
    override val durationMs: Long get() = totalDuration

    override fun play(track: Track, effectProcessor: EffectProcessor) {
        stop()
        _playState.value = PlayState.BUFFERING
        _currentPosition.value = 0L

        val url = when (val source = track.source) {
            is TrackSource.Local -> NSURL.fileURLWithPath(source.filePath)
            is TrackSource.Online -> {
                if (source.streamUrl.startsWith("demo://")) null else NSURL.URLWithString(source.streamUrl)
            }
            is TrackSource.ContentUri -> null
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

    override fun release() {
        stop()
        scope.coroutineContext[Job]?.cancel()
    }
}
