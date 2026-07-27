/*
 * SodaDSP - native audio effect engine (C99).
 *
 * Real-time DSP chain intended to run inside the decode -> DSP -> playback
 * pipeline. The standout features vs. the old Kotlin-only engine:
 *
 *   - HRTF binaural panner: true interaural time/level differences + pinna
 *     notch + late-field externalization. The "360° surround" / "3D" /
 *     "spatial audio" presets rotate a virtual source around the head instead
 *     of faking width with a Haas delay (which only ever sounded like phasing).
 *   - FDN reverb: 8-line Feedback Delay Network with a Householder matrix and
 *     per-line damping. Lush, smooth, stereo-in / stereo-out - far better than
 *     the parallel-comb Freeverb it replaces.
 *   - Improved compressor, waveshaper saturation, M/S widener with a mono
 *     compatibility clamp, and vinyl wow/flutter.
 *
 * Pure C99, no libc++ / STL, so the same source compiles under the Android NDK
 * (CMake/externalNativeBuild) and could be reused from Swift later. All state
 * lives behind an opaque handle; process() is block-based and allocation-free
 * after create().
 *
 * Effect IDs MUST stay in lock-step with the Kotlin AudioEffect enum ordinal
 * (see commonMain/.../effects/AudioEffect.kt).
 */
#ifndef SODA_DSP_H
#define SODA_DSP_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct SodaEngine SodaEngine;

/* Lifecycle. */
SodaEngine* soda_create(int sampleRate);
void        soda_destroy(SodaEngine* e);

/* Apply a preset. Resets all filter/delay state so nothing leaks across switches. */
void soda_configure(SodaEngine* e, int effectId);
int  soda_effect(const SodaEngine* e);

/* Clear all internal state (keep current preset). */
void soda_reset(SodaEngine* e);

/*
 * Process interleaved stereo float [-1,1] in place.
 *   data   : [L0,R0,L1,R1,...] length = frames*2
 *   frames : number of sample pairs
 */
void soda_process(SodaEngine* e, float* data, int frames);

#ifdef __cplusplus
}
#endif

#endif /* SODA_DSP_H */
