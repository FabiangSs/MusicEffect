package com.sodamusic.player.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.sodamusic.player.model.Track
import com.sodamusic.player.model.TrackSource
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/**
 * Decodes any format Android's MediaCodec understands (MP3/M4A/AAC/FLAC/OGG/WAV
 * ...) to interleaved-stereo 16-bit PCM at the source sample rate.
 *
 * This is the "decode" half of the Android pipeline (decode -> native DSP ->
 * AudioTrack). Synchronous MediaCodec loop; output is collected in chunks then
 * merged to avoid boxing 10M+ Shorts. Mono sources are upmixed to stereo so
 * downstream code can always assume 2 channels.
 */
object MediaCodecDecoder {

    data class Result(val samples: ShortArray, val sampleRate: Int, val channels: Int)

    private const val TIMEOUT_US = 10_000L

    fun decode(context: Context, track: Track): Result? {
        // Synthetic demo tone (desktop auto-test track / online demo://).
        when (val src = track.source) {
            is TrackSource.Online -> {
                if (src.streamUrl.startsWith("demo://")) {
                    val num = src.streamUrl.substringAfterLast("/").toIntOrNull() ?: 1
                    val baseFreq = 220f + (num - 1) * 55f
                    return decodeDemoTone(track, baseFreq)
                }
            }
            else -> Unit
        }

        val extractor = MediaExtractor()
        try {
            when (val src = track.source) {
                is TrackSource.Local -> extractor.setDataSource(src.filePath)
                is TrackSource.ContentUri -> extractor.setDataSource(context, Uri.parse(src.uri), null)
                is TrackSource.Online -> extractor.setDataSource(src.streamUrl)
            }
        } catch (e: Exception) {
            return null
        }

        return try {
            decodeExtractor(extractor)
        } catch (e: Exception) {
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun decodeExtractor(extractor: MediaExtractor): Result? {
        var audioTrack = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                audioTrack = i
                inputFormat = fmt
                break
            }
        }
        if (audioTrack < 0 || inputFormat == null) return null
        extractor.selectTrack(audioTrack)

        val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        val chunks = ArrayList<ShortArray>(64)
        var totalShorts = 0
        var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var srcChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var sawOutputFormat = false
        var inputDone = false
        var outputDone = false

        try {
            while (!outputDone) {
                // Feed input.
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // Drain output.
                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx >= 0 -> {
                        if (!sawOutputFormat) {
                            val of = codec.outputFormat
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            srcChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            sawOutputFormat = true
                        }
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (info.size > 0 && outBuf != null) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val n = info.size / 2 // 16-bit samples
                            val arr = ShortArray(n)
                            outBuf.asShortBuffer().get(arr)
                            chunks.add(arr)
                            totalShorts += n
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        srcChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        sawOutputFormat = true
                    }
                    // INFO_TRY_AGAIN_LATER: just loop.
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
        }

        if (totalShorts == 0) return null

        // Merge chunks.
        val merged = ShortArray(totalShorts)
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, merged, off, c.size)
            off += c.size
        }

        // Upmix mono -> stereo.
        val stereo = if (srcChannels == 1) {
            val s = ShortArray(totalShorts * 2)
            var i = 0
            while (i < totalShorts) {
                val v = merged[i]
                s[i * 2] = v
                s[i * 2 + 1] = v
                i++
            }
            s
        } else {
            merged
        }
        return Result(stereo, sampleRate, 2)
    }

    /** Same demo tone as the desktop player, so the synthetic test track matches. */
    private fun decodeDemoTone(track: Track, baseFreq: Float): Result {
        val sr = 44100
        val durMs = track.durationMs.coerceAtLeast(60_000)
        val frames = (sr * durMs / 1000).toInt()
        val out = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toFloat() / sr
            val env = (sin(PI.toFloat() * t / (durMs / 1000f)) * 0.5f + 0.5f)
            val sample = (
                sin(2f * PI.toFloat() * baseFreq * t) * 0.25f +
                sin(2f * PI.toFloat() * (baseFreq * 1.25f) * t) * 0.20f +
                sin(2f * PI.toFloat() * (baseFreq * 1.5f) * t) * 0.20f +
                sin(2f * PI.toFloat() * (baseFreq * 2f) * t) * 0.15f
                ) * env * 0.7f
            val s = (sample * 32767f).toInt().toShort()
            out[i * 2] = s; out[i * 2 + 1] = s
        }
        return Result(out, sr, 2)
    }
}
