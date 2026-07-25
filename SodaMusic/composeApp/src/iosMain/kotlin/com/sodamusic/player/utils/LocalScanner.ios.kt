package com.sodamusic.player.utils

import kotlinx.cinterop.ExperimentalForeignApi
import com.sodamusic.player.model.Track
import com.sodamusic.player.model.TrackSource
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSURL
import kotlin.math.abs

private val supportedExts = setOf("mp3", "m4a", "aac", "wav", "aif", "aiff", "caf", "flac", "ogg")

@OptIn(ExperimentalForeignApi::class)
actual suspend fun scanLocalTracks(): List<Track> {
    val docsDir = "${NSHomeDirectory()}/Documents"
    val fileManager = NSFileManager.defaultManager
    val names = fileManager.contentsOfDirectoryAtPath(docsDir, error = null) ?: return emptyList()

    val tracks = mutableListOf<Track>()
    for ((idx, raw) in names.withIndex()) {
        val fileName = raw as? String ?: continue
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext !in supportedExts) continue
        val path = "$docsDir/$fileName"
        if (!fileManager.fileExistsAtPath(path)) continue

        val url = NSURL.fileURLWithPath(path)
        val audioPlayer = AVAudioPlayer(url, null)
        val durationMs = ((audioPlayer?.duration ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
        val title = fileName.substringBeforeLast('.').ifBlank { "音频文件" }
        tracks += Track(
            id = "ios_local_${abs(path.hashCode())}_$idx",
            title = title,
            artist = "本地文件",
            durationMs = durationMs,
            source = TrackSource.Local(path),
            coverColor = colorForTitle(title)
        )
    }
    return tracks.sortedBy { it.title.lowercase() }
}

private fun colorForTitle(title: String): Long {
    val palette = longArrayOf(
        0xFF8AA86F, 0xFF6F8A9F, 0xFFA08B6B, 0xFFB08A6F,
        0xFF88AA77, 0xFF6B7A8A, 0xFF9F8AA8, 0xFF7A9F8A
    )
    val hash = title.hashCode() and Int.MAX_VALUE
    return palette[hash % palette.size]
}
