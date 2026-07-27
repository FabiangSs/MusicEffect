package com.sodamusic.player.audio.effects

/**
 * Thin JNI wrapper around the native SodaDSP engine (libsodadsp.so, built from
 * src/nativeDsp/c). The engine owns all HRTF / FDN-reverb / EQ state behind an
 * opaque handle carried as a Long.
 *
 * If the native library fails to load (rare ABI/build issue) `available` is
 * false and the player falls back to plain PCM playback instead of crashing.
 */
class NativeDsp private constructor(private val handle: Long, val sampleRate: Int) {

    fun configure(effect: AudioEffect) {
        if (handle != 0L) nativeConfigure(handle, effect.ordinal)
    }

    fun reset() { if (handle != 0L) nativeReset(handle) }

    /** Process interleaved stereo float [-1,1] in place. frames = sample pairs. */
    fun process(data: FloatArray, frames: Int) {
        if (handle != 0L) nativeProcess(handle, data, frames)
    }

    private var released = false
    fun release() {
        if (!released && handle != 0L) {
            nativeDestroy(handle)
            released = true
        }
    }

    companion object {
        @Volatile
        private var loadFailed = false

        val available: Boolean
            get() {
                if (loadFailed) return false
                if (!loaded) {
                    try {
                        System.loadLibrary("sodadsp")
                        loaded = true
                    } catch (e: Throwable) {
                        loadFailed = true
                    }
                }
                return loaded
            }
        private var loaded = false

        /** Create an engine; returns null if the native lib isn't available. */
        fun create(sampleRate: Int): NativeDsp? {
            if (!available) return null
            return try {
                val h = nativeCreate(sampleRate)
                if (h == 0L) null else NativeDsp(h, sampleRate)
            } catch (e: UnsatisfiedLinkError) {
                null
            }
        }

        @JvmStatic external fun nativeCreate(sr: Int): Long
        @JvmStatic external fun nativeDestroy(h: Long)
        @JvmStatic external fun nativeConfigure(h: Long, effectId: Int)
        @JvmStatic external fun nativeEffect(h: Long): Int
        @JvmStatic external fun nativeReset(h: Long)
        @JvmStatic external fun nativeProcess(h: Long, data: FloatArray, frames: Int)
    }
}
