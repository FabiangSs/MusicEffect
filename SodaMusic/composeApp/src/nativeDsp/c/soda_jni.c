/*
 * JNI bridge for the SodaDSP engine. Exposes a tiny handle-based API to
 * Kotlin (com.sodamusic.player.audio.effects.NativeDsp). The handle is the
 * raw SodaEngine* carried as a jlong.
 *
 * Built into libsodadsp.so by CMake (see CMakeLists.txt) and loaded from
 * Kotlin via System.loadLibrary("sodadsp").
 */
#include <jni.h>
#include <stdint.h>
#include "soda_dsp.h"

#define JNI(fn) JNIEXPORT fn JNICALL

static inline SodaEngine* as_engine(jlong handle) {
    return (SodaEngine*)(intptr_t)handle;
}

JNI(jlong) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeCreate
        (JNIEnv* env, jclass cls, jint sampleRate) {
    (void)env; (void)cls;
    SodaEngine* e = soda_create((int)sampleRate);
    return (jlong)(intptr_t)e;
}

JNI(void) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeDestroy
        (JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    soda_destroy(as_engine(handle));
}

JNI(void) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeConfigure
        (JNIEnv* env, jclass cls, jlong handle, jint effectId) {
    (void)env; (void)cls;
    soda_configure(as_engine(handle), (int)effectId);
}

JNI(jint) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeEffect
        (JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    return (jint)soda_effect(as_engine(handle));
}

JNI(void) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeReset
        (JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    soda_reset(as_engine(handle));
}

/*
 * Process interleaved stereo float [-1,1] in place.
 *   data : FloatArray of length frames*2
 *   frames : sample-pair count
 */
JNI(void) Java_com_sodamusic_player_audio_effects_NativeDsp_nativeProcess
        (JNIEnv* env, jclass cls, jlong handle, jfloatArray data, jint frames) {
    (void)cls;
    SodaEngine* e = as_engine(handle);
    if (!e || !data || frames <= 0) return;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len < frames * 2) return;

    /* GetFloatArrayElements may copy; for 2048-frame blocks (~16 KB) this is
       cheap and safe. Release with mode 0 to write back. */
    float* p = (*env)->GetFloatArrayElements(env, data, NULL);
    if (!p) return;
    soda_process(e, p, (int)frames);
    (*env)->ReleaseFloatArrayElements(env, data, p, 0);
}
