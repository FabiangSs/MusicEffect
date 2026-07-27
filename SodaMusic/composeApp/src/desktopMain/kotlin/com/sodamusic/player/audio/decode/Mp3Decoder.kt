package com.sodamusic.player.audio.decode

import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Header
import javazoom.jl.decoder.SampleBuffer
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.math.min

/**
 * Decodes an MP3 file to interleaved-stereo 16-bit PCM ShortArray using JLayer.
 *
 * Uses JLayer's built-in [SampleBuffer] (the tested, canonical path) rather than
 * a hand-rolled Obuffer. The earlier custom Obuffer applied the wrong float->short
 * scale and clipped ~99% of samples, which was the source of the desktop crackle.
 *
 * Per frame we copy [SampleBuffer]'s interleaved output (its internal buffer is
 * reused across frames, so each must be copied before the next decode). Mono
 * sources are upmixed to stereo so downstream code can always assume 2 channels.
 */
object Mp3Decoder {
    data class Result(
        val samples: ShortArray,
        val sampleRate: Int,
        val channels: Int,
        val durationMs: Long
    )

    fun decode(path: Path): Result? {
        var sampleRate = 0
        var sourceChannels = 0
        val chunks = ArrayList<ShortArray>(4096)
        var total = 0

        try {
            val raw = skipId3v2(path.inputStream().buffered())
            // Guard wrapper: JLayer's Bitstream closes its InputStream on EOS; we
            // own the underlying stream and close it ourselves.
            val guarded = object : InputStream() {
                override fun read() = raw.read()
                override fun read(b: ByteArray, off: Int, len: Int) = raw.read(b, off, len)
                override fun available() = raw.available()
                override fun close() { /* guard */ }
                fun reallyClose() = raw.close()
            }

            val bitstream = Bitstream(guarded)
            val decoder = javazoom.jl.decoder.Decoder()
            var sb: SampleBuffer? = null

            while (true) {
                val header: Header = bitstream.readFrame() ?: break
                if (sampleRate == 0) {
                    sampleRate = header.frequency()
                    sourceChannels = if (header.mode() == Header.SINGLE_CHANNEL) 1 else 2
                    sb = SampleBuffer(sampleRate, sourceChannels).also { decoder.setOutputBuffer(it) }
                }
                decoder.decodeFrame(header, bitstream)
                val buf = sb!!.buffer
                val len = sb!!.bufferLength
                // SampleBuffer reuses its internal array between frames -> copy now.
                chunks.add(buf.copyOf(len))
                total += len
                bitstream.closeFrame()
            }
            guarded.reallyClose()

            if (sampleRate <= 0 || total == 0) return null
        } catch (t: Throwable) {
            return null
        }

        // Merge per-frame chunks into one contiguous buffer.
        val samples = ShortArray(total)
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, samples, off, c.size)
            off += c.size
        }

        // Upmix mono -> stereo.
        if (sourceChannels == 1) {
            val stereo = ShortArray(total * 2)
            var i = 0
            while (i < total) {
                val v = samples[i]
                stereo[i * 2] = v
                stereo[i * 2 + 1] = v
                i++
            }
            val durationMs = total * 1000L / sampleRate
            return Result(stereo, sampleRate, 2, durationMs)
        }

        val totalPerChannel = samples.size / 2
        val durationMs = totalPerChannel * 1000L / sampleRate
        return Result(samples, sampleRate, 2, durationMs)
    }

    private fun skipId3v2(inputStream: BufferedInputStream): BufferedInputStream {
        val pbis = PushbackInputStream(inputStream, 10)
        val head = ByteArray(10)
        val readN = pbis.read(head)
        if (readN < 10) {
            if (readN > 0) pbis.unread(head, 0, readN)
            return BufferedInputStream(pbis)
        }
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val size = ((head[6].toInt() and 0x7F) shl 21) or
                    ((head[7].toInt() and 0x7F) shl 14) or
                    ((head[8].toInt() and 0x7F) shl 7) or
                    (head[9].toInt() and 0x7F)
            var remaining = size.toLong()
            val skipBuf = ByteArray(8192)
            while (remaining > 0) {
                val skipped = pbis.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                if (skipped < 0) break
                remaining -= skipped
            }
            return BufferedInputStream(pbis)
        }
        pbis.unread(head)
        return BufferedInputStream(pbis)
    }
}
