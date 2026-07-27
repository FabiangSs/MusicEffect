/* SodaDSP - implementation. See soda_dsp.h for the design notes. */
#include "soda_dsp.h"
#include <math.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define SODA_MIN(a,b) (((a)<(b))?(a):(b))
#define SODA_MAX(a,b) (((a)>(b))?(a):(b))
#define SODA_CLAMPF(x,lo,hi) (((x)<(lo))?(lo):(((x)>(hi))?(hi):(x)))

/* ------------------------------------------------------------------ */
/* Biquad (Direct Form I, float). Same cookbook design as the Kotlin    */
/* BiquadFilter so presets port 1:1, but kept independent for the C path.*/
/* ------------------------------------------------------------------ */
typedef struct {
    float b0, b1, b2, a1, a2;
    float x1, x2, y1, y2;
} Biquad;

static void bq_reset(Biquad* f) { f->x1=f->x2=f->y1=f->y2=0.f; }

static void bq_set_raw(Biquad* f, float b0,float b1,float b2,float a1,float a2,float a0){
    f->b0=b0/a0; f->b1=b1/a0; f->b2=b2/a0; f->a1=a1/a0; f->a2=a2/a0;
}

static void bq_peaking(Biquad* f, float sr, float hz, float q, float gainDb) {
    float A = sqrtf(powf(10.f, gainDb/40.f));
    float w0 = 2.f*(float)M_PI*hz/sr;
    float sn = sinf(w0), cs = cosf(w0);
    float alpha = sn/(2.f*q);
    bq_set_raw(f,
        1.f+alpha*A, -2.f*cs, 1.f-alpha*A,
        -2.f*cs, 1.f-alpha/A,
        1.f+alpha/A);
}

static void bq_lowshelf(Biquad* f, float sr, float hz, float gainDb) {
    float A = sqrtf(powf(10.f, gainDb/40.f));
    float w0 = 2.f*(float)M_PI*hz/sr;
    float sn = sinf(w0), cs = cosf(w0);
    float alpha = sn/2.f * sqrtf((A+1.f/A)*(1.f/1.f-1.f)+2.f);
    float ap1=A+1.f, am1=A-1.f, sq2a=2.f*sqrtf(A)*alpha;
    bq_set_raw(f,
        A*(ap1-am1*cs+sq2a), 2.f*A*(am1-ap1*cs), A*(ap1-am1*cs-sq2a),
        -2.f*(am1+ap1*cs), ap1+am1*cs-sq2a,
        ap1+am1*cs+sq2a);
}

static void bq_highshelf(Biquad* f, float sr, float hz, float gainDb) {
    float A = sqrtf(powf(10.f, gainDb/40.f));
    float w0 = 2.f*(float)M_PI*hz/sr;
    float sn = sinf(w0), cs = cosf(w0);
    float alpha = sn/2.f * sqrtf((A+1.f/A)*(1.f/1.f-1.f)+2.f);
    float ap1=A+1.f, am1=A-1.f, sq2a=2.f*sqrtf(A)*alpha;
    bq_set_raw(f,
        A*(ap1+am1*cs+sq2a), -2.f*A*(am1+ap1*cs), A*(ap1+am1*cs-sq2a),
        2.f*(am1-ap1*cs), ap1-am1*cs-sq2a,
        ap1-am1*cs+sq2a);
}

static void bq_lowpass(Biquad* f, float sr, float hz, float q) {
    float w0 = 2.f*(float)M_PI*hz/sr;
    float sn=sinf(w0), cs=cosf(w0);
    float alpha = sn/(2.f*q);
    bq_set_raw(f,
        (1.f-cs)/2.f, 1.f-cs, (1.f-cs)/2.f,
        -2.f*cs, 1.f-alpha,
        1.f+alpha);
}

static void bq_notch(Biquad* f, float sr, float hz, float q) {
    float w0 = 2.f*(float)M_PI*hz/sr;
    float sn=sinf(w0), cs=cosf(w0);
    float alpha = sn/(2.f*q);
    bq_set_raw(f,
        1.f, -2.f*cs, 1.f,
        -2.f*cs, 1.f-alpha,
        1.f+alpha);
}

static inline float bq_process(Biquad* f, float x) {
    float y = f->b0*x + f->b1*f->x1 + f->b2*f->x2 - f->a1*f->y1 - f->a2*f->y2;
    f->x2=f->x1; f->x1=x;
    f->y2=f->y1; f->y1=y;
    return y;
}

/* ------------------------------------------------------------------ */
/* One-pole low-pass (used for reverb feedback damping + head shadow).  */
/* ------------------------------------------------------------------ */
typedef struct { float a, z; } OnePole;
static void op_set(OnePole* o, float sr, float hz) {
    float t = expf(-2.f*(float)M_PI*hz/sr);
    o->a = 1.f - t;          /* y += a*(x-y) */
}
static inline float op_process(OnePole* o, float x) {
    o->z += o->a*(x - o->z);
    return o->z;
}

/* ------------------------------------------------------------------ */
/* Compressor (peak-tracking, smooth attack/release, makeup gain).      */
/* ------------------------------------------------------------------ */
typedef struct {
    float threshold;   /* dB */
    float ratio;
    float attack, release; /* coeffs */
    float makeup;
    float env;         /* dB reduction envelope */
} Comp;

static void comp_set(Comp* c, float sr, float thrDb, float ratio, float atkMs, float relMs, float makeupDb) {
    c->threshold = thrDb;
    c->ratio = SODA_CLAMPF(ratio,1.f,20.f);
    /* time-constant coeffs: 1 - exp(-1/(ms*0.001*sr)) */
    c->attack  = 1.f - expf(-1.f/(atkMs*0.001f*sr));
    c->release = 1.f - expf(-1.f/(relMs*0.001f*sr));
    c->makeup  = powf(10.f, makeupDb/20.f);
    c->env = 0.f;
}
static inline float comp_process(Comp* c, float x) {
    /* peak level in dB */
    float lx = fabsf(x);
    float ldb = (lx>1e-9f) ? 20.f*log10f(lx) : -200.f;
    float over = ldb - c->threshold;
    float target = (over>0.f) ? over*(1.f - 1.f/c->ratio) : 0.f;
    float coeff = (target > c->env) ? c->attack : c->release;
    c->env += coeff*(target - c->env);
    float g = powf(10.f, -c->env/20.f) * c->makeup;
    return x * g;
}

/* ------------------------------------------------------------------ */
/* FDN reverb: 8 delay lines, Householder feedback matrix, per-line     */
/* damping, 4 input allpass diffusors, stereo decorrelated output.      */
/* ------------------------------------------------------------------ */
#define FDN_N 8

typedef struct {
    int    len;        /* delay length in samples */
    int    pos;
    float* buf;        /* len floats */
    float  feedback;   /* per-line gain (sets T60) */
} FdnLine;

typedef struct {
    FdnLine line[FDN_N];
    OnePole damp[FDN_N];     /* HF damping in feedback path */
    /* input diffusion allpasses */
    float* ap_buf[4];
    int    ap_len[4];
    int    ap_pos[4];
    float  ap_gain[4];
    float  wet, dry;
    int    sr;
} Fdn;

static void ap_init(float** buf, int* len, int* pos, int n, float gain) {
    *buf = (float*)calloc((size_t)n, sizeof(float));
    *len = n; *pos = 0;
    (void)gain;
}

static void fdn_init(Fdn* r, int sr) {
    r->sr = sr;
    float scale = sr/44100.f;
    /* prime-scaled delay lengths for a smooth, aperiodic decay */
    static const int primes[FDN_N] = {1687,2101,2521,2999,3313,3787,4201,4637};
    for (int i=0;i<FDN_N;i++) {
        int n = (int)(primes[i]*scale);
        if (n < 16) n = 16;
        r->line[i].len = n;
        r->line[i].pos = 0;
        r->line[i].buf = (float*)calloc((size_t)n, sizeof(float));
        r->line[i].feedback = 0.80f;
        op_set(&r->damp[i], sr, 6000.f);
    }
    static const int apl[4] = {142,379,457,277};
    for (int i=0;i<4;i++) {
        ap_init(&r->ap_buf[i], &r->ap_len[i], &r->ap_pos[i], (int)(apl[i]*scale), 0.7f);
        r->ap_gain[i] = 0.7f;
    }
    r->wet = 0.f; r->dry = 1.f;
}

static void fdn_free(Fdn* r) {
    for (int i=0;i<FDN_N;i++) free(r->line[i].buf);
    for (int i=0;i<4;i++) free(r->ap_buf[i]);
}

static inline float allpass(Fdn* r, int i, float x) {
    float* b = r->ap_buf[i];
    int n = r->ap_len[i];
    float delayed = b[r->ap_pos[i]];
    float y = delayed - r->ap_gain[i]*x;
    b[r->ap_pos[i]] = x + r->ap_gain[i]*delayed;
    r->ap_pos[i] = (r->ap_pos[i]+1) % n;
    return y;
}

/*
 * Set approximate T60 (seconds). Larger T60 -> higher per-line feedback.
 * Derives per-line gain so that the line's own decay hits -60 dB at T60:
 *   g = 10^(-3 * (len/sr) / T60)
 */
static void fdn_set_t60(Fdn* r, float t60) {
    if (t60 < 0.05f) t60 = 0.05f;
    for (int i=0;i<FDN_N;i++) {
        float dl = (float)r->line[i].len / (float)r->sr;
        r->line[i].feedback = powf(10.f, -3.f*dl/t60);
    }
}

static void fdn_set_damping(Fdn* r, float hz) {
    for (int i=0;i<FDN_N;i++) op_set(&r->damp[i], r->sr, hz);
}

static void fdn_set_mix(Fdn* r, float wet) {
    r->wet = SODA_CLAMPF(wet, 0.f, 1.f);
    r->dry = 1.f - r->wet;
}

static void fdn_reset(Fdn* r) {
    for (int i=0;i<FDN_N;i++){ memset(r->line[i].buf,0,r->line[i].len*sizeof(float)); r->line[i].pos=0; r->damp[i].z=0.f; }
    for (int i=0;i<4;i++){ memset(r->ap_buf[i],0,r->ap_len[i]*sizeof(float)); r->ap_pos[i]=0; }
}

/*
 * Stereo-in / stereo-out. The mono input (L+R)/2 drives the network after
 * diffusion; L and R are tapped from decorrelated line pairs so the wet
 * signal has a wide, natural image.
 */
static void fdn_process(Fdn* r, float lin, float rin, float* outL, float* outR) {
    float in = 0.5f*(lin+rin);
    /* input diffusion */
    for (int i=0;i<4;i++) in = allpass(r, i, in);

    /* read taps */
    float tap[FDN_N];
    for (int i=0;i<FDN_N;i++) {
        int idx = r->line[i].pos - 1;
        if (idx < 0) idx += r->line[i].len;
        tap[i] = r->line[i].buf[idx];
    }

    /* Householder feedback matrix: y = x - (2/N) * sum(x) */
    float s = 0.f; for (int i=0;i<FDN_N;i++) s += tap[i];
    float k = 2.f/(float)FDN_N;
    for (int i=0;i<FDN_N;i++) {
        float fb = tap[i] - k*s;
        fb = op_process(&r->damp[i], fb);   /* per-line HF damping */
        r->line[i].buf[r->line[i].pos] = in + fb * r->line[i].feedback;
        r->line[i].pos = (r->line[i].pos+1) % r->line[i].len;
    }

    /* decorrelated stereo tap */
    float wL = 0.5f*(tap[0] + tap[1] - tap[2] - tap[3]);
    float wR = 0.5f*(tap[4] + tap[5] - tap[6] - tap[7]);

    *outL = lin*r->dry + wL*r->wet;
    *outR = rin*r->dry + wR*r->wet;
}

/* ------------------------------------------------------------------ */
/* HRTF binaural renderer.                                              */
/*                                                                      */
/* A virtual source at azimuth theta (rad, 0=front, +pi/2=right) and    */
/* elevation phi is rendered to a pair of ear signals via:             */
/*   - ITD  : Woodworth interaural time difference as a fractional      */
/*            delay on the contralateral ear (max ~0.6 ms).             */
/*   - ILD  : far-ear head-shadow = one-pole LPF whose cutoff drops as  */
/*            |sin(theta)| grows, plus a broadband attenuation.         */
/*   - Pinna: a fixed notch near 9 kHz per ear (elevation cue).         */
/*                                                                      */
/* For the spatial presets the source azimuth is slowly rotated by an   */
/* LFO so the ambience orbits the listener's head - the real thing, not */
/* a Haas phaser.                                                      */
/* ------------------------------------------------------------------ */
#define HRTF_DL 128   /* per-ear delay line (max ITD ~27 samples @44.1k) */

typedef struct {
    /* per-ear fractional-delay line */
    float dl[HRTF_DL];
    int   pos;
    /* per-ear head-shadow one-pole LPF */
    OnePole shadow;
    /* per-ear pinna notch */
    Biquad pinna;
} HrtfEar;

typedef struct {
    HrtfEar ear[2];       /* [0]=left, [1]=right */
    float   azimuth;      /* current source azimuth (rad) */
    float   elevation;    /* current elevation (rad) */
    int     rotating;     /* 1 -> sweep azimuth with LFO */
    float   lfoPhase;     /* LFO phase for rotation */
    float   lfoRate;      /* Hz */
    float   lfoDepth;     /* rad (peak azimuth) */
    float   gain;         /* overall render gain */
    int     sr;
} Hrtf;

static const float HEAD_RADIUS = 0.0875f;   /* m */
static const float SOUND_SPEED = 343.f;     /* m/s */

static void hrtf_init(Hrtf* h, int sr) {
    memset(h, 0, sizeof(*h));
    h->sr = sr;
    h->gain = 1.f;
    for (int e=0; e<2; e++) {
        op_set(&h->ear[e].shadow, sr, 9000.f);
        bq_notch(&h->ear[e].pinna, sr, 9000.f, 2.5f);
    }
}

static void hrtf_reset(Hrtf* h) {
    for (int e=0;e<2;e++){ memset(h->ear[e].dl,0,sizeof(h->ear[e].dl)); h->ear[e].pos=0;
        h->ear[e].shadow.z=0.f; bq_reset(&h->ear[e].pinna); }
    h->lfoPhase = 0.f;
}

/* Set the static source position (non-rotating). */
static void hrtf_place(Hrtf* h, float azimuthRad, float elevRad) {
    h->azimuth = azimuthRad; h->elevation = elevRad;
    h->rotating = 0;
}

/* Rotate the source around the head: center=0 (front), depth=peak offset. */
static void hrtf_rotate(Hrtf* h, float rateHz, float depthRad) {
    h->rotating = 1;
    h->lfoRate = rateHz;
    h->lfoDepth = depthRad;
    h->azimuth = 0.f;
}

/*
 * Render one mono input sample to a stereo (L,R) pair.
 *   theta>0 -> source to the right -> LEFT ear is delayed/attenuated.
 */
static void hrtf_render(Hrtf* h, float in, float* outL, float* outR) {
    float theta = h->azimuth;
    if (h->rotating) {
        theta = sinf(h->lfoPhase) * h->lfoDepth;
        h->lfoPhase += 2.f*(float)M_PI*h->lfoRate / (float)h->sr;
        if (h->lfoPhase > 2.f*(float)M_PI) h->lfoPhase -= 2.f*(float)M_PI;
    }

    /* Woodworth ITD (seconds). Sign: theta>0 (right) -> left ear lags. */
    float itd_s = (HEAD_RADIUS/SOUND_SPEED) * (theta + sinf(theta));
    float delaySamples = fabsf(itd_s) * (float)h->sr;
    /* far ear = left if theta>0, right if theta<0 */
    int farEar = (theta >= 0.f) ? 0 : 1;

    /* shadow amount grows with lateral angle */
    float lateral = fabsf(sinf(theta));
    float shadowAtten = 1.f - 0.35f*lateral;          /* broadband */
    float shadowCut = 9000.f - 6500.f*lateral;         /* LPF cutoff drops */
    if (shadowCut < 1500.f) shadowCut = 1500.f;

    /* write input into both ear delay lines */
    for (int e=0; e<2; e++) {
        HrtfEar* ear = &h->ear[e];
        ear->dl[ear->pos] = in;
        ear->pos = (ear->pos + 1) % HRTF_DL;
    }

    float l=0.f, r=0.f;
    for (int e=0; e<2; e++) {
        HrtfEar* ear = &h->ear[e];
        /* fractional delay only on the far ear */
        float s;
        if (e == farEar && delaySamples > 0.5f) {
            float d = delaySamples;
            int di = (int)d;
            float df = d - (float)di;
            int n = HRTF_DL;
            int i0 = ear->pos - di - 1; if (i0<0) i0 += n;
            int i1 = i0 - 1; if (i1<0) i1 += n;
            float a = ear->dl[i0];
            float b = ear->dl[i1];
            s = a + (b - a)*df;
        } else {
            int i0 = ear->pos - 1; if (i0<0) i0 += HRTF_DL;
            s = ear->dl[i0];
        }
        /* head shadow on far ear */
        if (e == farEar) {
            op_set(&ear->shadow, h->sr, shadowCut);
            s = op_process(&ear->shadow, s) * shadowAtten;
        }
        /* pinna notch on both ears */
        s = bq_process(&ear->pinna, s);
        if (e==0) l = s; else r = s;
    }
    *outL = l * h->gain;
    *outR = r * h->gain;
}

/* ------------------------------------------------------------------ */
/* Vinyl wow/flutter: tiny modulated delay + surface noise.            */
/* ------------------------------------------------------------------ */
typedef struct {
    float  buf[2048];
    int    pos;
    float  phase;
    float  wow;       /* pitch wobble depth (fraction) */
    float  flutter;   /* fast wobble depth */
    float  noise;     /* broadband surface noise gain */
} Vinyl;

static void vinyl_init(Vinyl* v) { memset(v,0,sizeof(*v)); }
static void vinyl_reset(Vinyl* v) { memset(v->buf,0,sizeof(v->buf)); v->pos=0; v->phase=0.f; }
static void vinyl_set(Vinyl* v, float wow, float flutter, float noise) {
    v->wow=wow; v->flutter=flutter; v->noise=noise;
}

/* cheap deterministic noise (no rand() to stay thread-stable & alloc-free) */
static inline float soda_rand(float* state) {
    *state = *state * 1103515245.f + 12345.f;
    /* map int range to [-1,1] */
    float r = (*state / 65536.f) - (float)(int)(*state/65536.f);
    return 2.f*r - 1.f;
}

static inline float vinyl_process(Vinyl* v, float x, float sr, float* rng) {
    if (v->wow<=0.f && v->flutter<=0.f && v->noise<=0.f) return x;
    v->phase += 2.f*(float)M_PI*0.7f/sr;          /* wow ~0.7 Hz */
    float flt = v->phase*13.f;
    float mod = sinf(v->phase)*v->wow + sinf(flt)*v->flutter;
    float delay = 8.f + 30.f*mod;                  /* 8..38 samples */
    int n = 2048;
    v->buf[v->pos] = x;
    int di = (int)delay;
    float df = delay - (float)di;
    int i0 = v->pos - di; if (i0<0) i0 += n;
    int i1 = i0 - 1; if (i1<0) i1 += n;
    v->pos = (v->pos+1) % n;
    float y = v->buf[i0] + (v->buf[i1]-v->buf[i0])*df;
    if (v->noise>0.f) y += soda_rand(rng)*v->noise;
    return y;
}

/* ------------------------------------------------------------------ */
/* Engine: holds all module state + the active preset config.          */
/* ------------------------------------------------------------------ */
typedef enum {
    SPATIAL_NONE=0, SPATIAL_ROTATE, SPATIAL_FRONT, SPATIAL_KARAOKE
} SpatialMode;

struct SodaEngine {
    int sr;
    int effect;

    /* EQ: 5 bands per channel */
    Biquad eqL[5], eqR[5];

    Comp compL, compR;

    Fdn  fdn;
    Hrtf hrtfMid;     /* renders the Mid (center) signal */
    Hrtf hrtfSide;    /* renders the Side (ambience) signal */
    int  spatialMode;

    Vinyl vinyl;
    float rng;        /* noise state */

    /* M/S widener */
    float sideGain;
    float satDrive;   /* 0 = bypass, else 1+drive*4 */
    float outGain;

    /* Karaoke: low-passed Mid (bass is center-panned; keep it while dropping
       center vocals). Dedicated filter so it isn't clobbered by the HRTF. */
    OnePole bassKeep;

    /* scratch (per-block) */
    float* L;
    float* R;
    int    scratchCap;
};

SodaEngine* soda_create(int sampleRate) {
    SodaEngine* e = (SodaEngine*)calloc(1, sizeof(SodaEngine));
    if (!e) return NULL;
    e->sr = sampleRate;
    comp_set(&e->compL, sampleRate, 0.f, 1.f, 10.f, 100.f, 0.f);
    comp_set(&e->compR, sampleRate, 0.f, 1.f, 10.f, 100.f, 0.f);
    fdn_init(&e->fdn, sampleRate);
    hrtf_init(&e->hrtfMid, sampleRate);
    hrtf_init(&e->hrtfSide, sampleRate);
    vinyl_init(&e->vinyl);
    e->rng = 12345.f;
    e->sideGain = 1.f;
    e->outGain = 1.f;
    e->scratchCap = 0;
    op_set(&e->bassKeep, sampleRate, 220.f);
    soda_configure(e, 0);
    return e;
}

void soda_destroy(SodaEngine* e) {
    if (!e) return;
    fdn_free(&e->fdn);
    free(e->L);
    free(e->R);
    free(e);
}

static void eq_all_reset(SodaEngine* e) {
    for (int i=0;i<5;i++){ bq_reset(&e->eqL[i]); bq_reset(&e->eqR[i]); }
}

static void eq_flat(SodaEngine* e) {
    bq_peaking(&e->eqL[0], e->sr, 500.f, 1.f, 0.f);  bq_peaking(&e->eqR[0], e->sr, 500.f, 1.f, 0.f);
    bq_peaking(&e->eqL[1], e->sr, 1500.f, 1.f, 0.f); bq_peaking(&e->eqR[1], e->sr, 1500.f, 1.f, 0.f);
    bq_peaking(&e->eqL[2], e->sr, 4000.f, 1.f, 0.f); bq_peaking(&e->eqR[2], e->sr, 4000.f, 1.f, 0.f);
    bq_lowshelf(&e->eqL[3], e->sr, 200.f, 0.f);      bq_lowshelf(&e->eqR[3], e->sr, 200.f, 0.f);
    bq_highshelf(&e->eqL[4], e->sr, 6000.f, 0.f);    bq_highshelf(&e->eqR[4], e->sr, 6000.f, 0.f);
}

void soda_reset(SodaEngine* e) {
    if (!e) return;
    eq_all_reset(e);
    e->compL.env = e->compR.env = 0.f;
    fdn_reset(&e->fdn);
    hrtf_reset(&e->hrtfMid);
    hrtf_reset(&e->hrtfSide);
    vinyl_reset(&e->vinyl);
    e->bassKeep.z = 0.f;
}

/* helper to configure EQ band by index on both channels */
static void eq_set(SodaEngine* e, int band, int type, float hz, float q, float gainDb) {
    /* type: 0=peaking,1=lowshelf,2=highshelf,3=lowpass,4=notch */
    for (int c=0;c<2;c++) {
        Biquad* f = c==0 ? &e->eqL[band] : &e->eqR[band];
        switch (type) {
            case 0: bq_peaking(f, e->sr, hz, q, gainDb); break;
            case 1: bq_lowshelf(f, e->sr, hz, gainDb); break;
            case 2: bq_highshelf(f, e->sr, hz, gainDb); break;
            case 3: bq_lowpass(f, e->sr, hz, q); break;
            case 4: bq_notch(f, e->sr, hz, q); break;
            default: break;
        }
    }
}

void soda_configure(SodaEngine* e, int effectId) {
    if (!e) return;
    e->effect = effectId;

    /* neutral baseline */
    eq_flat(e);
    comp_set(&e->compL, e->sr, 0.f, 1.f, 10.f, 100.f, 0.f);
    comp_set(&e->compR, e->sr, 0.f, 1.f, 10.f, 100.f, 0.f);
    e->sideGain = 1.f;
    e->satDrive = 0.f;
    e->outGain = 1.f;
    e->spatialMode = SPATIAL_NONE;
    fdn_set_t60(&e->fdn, 1.0f);
    fdn_set_damping(&e->fdn, 6000.f);
    fdn_set_mix(&e->fdn, 0.f);
    vinyl_set(&e->vinyl, 0.f, 0.f, 0.f);
    hrtf_place(&e->hrtfMid, 0.f, 0.f);
    hrtf_place(&e->hrtfSide, 0.f, 0.f);
    e->hrtfMid.gain = 1.f; e->hrtfSide.gain = 0.f;

    switch (effectId) {
        case 0: /* NONE */
            break;

        case 1: /* SMART */
            eq_set(e,3,1,150.f,0,3.f);
            eq_set(e,2,0,3000.f,1.5f,2.f);
            eq_set(e,4,2,8000.f,1.f,2.f);
            comp_set(&e->compL, e->sr, -12.f, 2.f, 10.f, 200.f, 1.f);
            comp_set(&e->compR, e->sr, -12.f, 2.f, 10.f, 200.f, 1.f);
            e->sideGain = 1.2f;
            break;

        case 2: /* SURROUND_360 - rotating binaural + hall reverb */
            e->spatialMode = SPATIAL_ROTATE;
            hrtf_rotate(&e->hrtfSide, 0.12f, 1.05f);   /* ~6 deg/s orbit */
            hrtf_place(&e->hrtfMid, 0.f, 0.15f);
            e->hrtfMid.gain = 1.0f; e->hrtfSide.gain = 1.1f;
            fdn_set_t60(&e->fdn, 2.0f);
            fdn_set_damping(&e->fdn, 5500.f);
            fdn_set_mix(&e->fdn, 0.28f);
            eq_set(e,4,2,8000.f,1.f,1.5f);
            e->sideGain = 1.15f;
            break;

        case 3: /* SUPER_BASS */
            eq_set(e,3,1,80.f,1.f,12.f);
            eq_set(e,0,0,200.f,0.8f,4.f);
            comp_set(&e->compL, e->sr, -14.f, 3.f, 8.f, 150.f, 2.f);
            comp_set(&e->compR, e->sr, -14.f, 3.f, 8.f, 150.f, 2.f);
            e->sideGain = 1.05f;
            e->outGain = 0.9f;
            break;

        case 4: /* CLEAR_VOCALS */
            eq_set(e,3,1,250.f,1.f,-4.f);
            eq_set(e,1,0,2500.f,1.2f,5.f);
            eq_set(e,2,0,5000.f,0.8f,3.f);
            eq_set(e,4,2,8000.f,1.f,2.f);
            comp_set(&e->compL, e->sr, -10.f, 2.f, 5.f, 100.f, 1.f);
            comp_set(&e->compR, e->sr, -10.f, 2.f, 5.f, 100.f, 1.f);
            e->sideGain = 0.9f;
            break;

        case 5: /* AUDIO_3D - slow spatial + room */
            e->spatialMode = SPATIAL_ROTATE;
            hrtf_rotate(&e->hrtfSide, 0.07f, 0.7f);
            hrtf_place(&e->hrtfMid, 0.f, 0.25f);
            e->hrtfMid.gain = 1.0f; e->hrtfSide.gain = 0.9f;
            fdn_set_t60(&e->fdn, 1.4f);
            fdn_set_damping(&e->fdn, 6500.f);
            fdn_set_mix(&e->fdn, 0.18f);
            eq_set(e,3,1,200.f,1.f,-2.f);
            e->sideGain = 1.1f;
            break;

        case 6: /* HIFI_LIVE - front-stage + hall */
            e->spatialMode = SPATIAL_FRONT;
            hrtf_place(&e->hrtfMid, 0.f, 0.1f);
            e->hrtfMid.gain = 1.0f; e->hrtfSide.gain = 0.0f;
            fdn_set_t60(&e->fdn, 2.4f);
            fdn_set_damping(&e->fdn, 5000.f);
            fdn_set_mix(&e->fdn, 0.30f);
            eq_set(e,4,2,7000.f,1.f,3.f);
            eq_set(e,3,1,120.f,1.f,2.f);
            comp_set(&e->compL, e->sr, -8.f, 2.5f, 15.f, 300.f, 2.f);
            comp_set(&e->compR, e->sr, -8.f, 2.5f, 15.f, 300.f, 2.f);
            e->sideGain = 1.2f;
            break;

        case 7: /* DYNAMIC_EDM */
            eq_set(e,3,1,100.f,1.f,8.f);
            eq_set(e,4,2,9000.f,1.f,6.f);
            eq_set(e,0,0,300.f,2.f,-3.f);
            comp_set(&e->compL, e->sr, -10.f, 6.f, 3.f, 50.f, 4.f);
            comp_set(&e->compR, e->sr, -10.f, 6.f, 3.f, 50.f, 4.f);
            e->sideGain = 1.3f;
            e->satDrive = 0.1f;
            break;

        case 8: /* ROCK */
            eq_set(e,3,1,100.f,1.f,5.f);
            eq_set(e,2,0,3000.f,1.f,3.f);
            eq_set(e,4,2,6000.f,1.f,4.f);
            eq_set(e,0,0,400.f,1.5f,-3.f);
            comp_set(&e->compL, e->sr, -8.f, 5.f, 5.f, 80.f, 3.f);
            comp_set(&e->compR, e->sr, -8.f, 5.f, 5.f, 80.f, 3.f);
            e->satDrive = 0.15f;
            e->sideGain = 1.2f;
            break;

        case 9: /* VINTAGE */
            eq_set(e,3,1,100.f,1.f,-8.f);
            eq_set(e,4,2,5000.f,1.f,-6.f);
            eq_set(e,1,0,1500.f,0.7f,2.f);
            e->satDrive = 0.25f;
            vinyl_set(&e->vinyl, 0.003f, 0.001f, 0.0008f);
            fdn_set_t60(&e->fdn, 0.8f);
            fdn_set_damping(&e->fdn, 4500.f);
            fdn_set_mix(&e->fdn, 0.10f);
            e->sideGain = 0.9f;
            break;

        case 10: /* SPATIAL_AUDIO - strong orbit + wide lush reverb */
            e->spatialMode = SPATIAL_ROTATE;
            hrtf_rotate(&e->hrtfSide, 0.09f, 1.25f);
            hrtf_place(&e->hrtfMid, 0.f, 0.2f);
            e->hrtfMid.gain = 1.0f; e->hrtfSide.gain = 1.25f;
            fdn_set_t60(&e->fdn, 2.6f);
            fdn_set_damping(&e->fdn, 5200.f);
            fdn_set_mix(&e->fdn, 0.34f);
            eq_set(e,4,2,8000.f,1.f,1.5f);
            eq_set(e,3,1,100.f,1.f,2.f);
            e->sideGain = 1.2f;
            break;

        case 11: /* CONCERT_HALL - long lush FDN, subtle stage */
            e->spatialMode = SPATIAL_FRONT;
            hrtf_place(&e->hrtfMid, 0.f, 0.08f);
            e->hrtfMid.gain = 1.0f; e->hrtfSide.gain = 0.0f;
            fdn_set_t60(&e->fdn, 3.4f);
            fdn_set_damping(&e->fdn, 4500.f);
            fdn_set_mix(&e->fdn, 0.42f);
            eq_set(e,4,2,7000.f,1.f,2.f);
            eq_set(e,3,1,120.f,1.f,2.f);
            e->sideGain = 1.25f;
            break;

        case 12: /* KARAOKE - center vocal removal, keep bass */
            e->spatialMode = SPATIAL_KARAOKE;
            eq_set(e,1,0,2500.f,1.2f,3.f);   /* vocal presence lift on what remains */
            eq_set(e,4,2,8000.f,1.f,2.f);
            fdn_set_t60(&e->fdn, 1.2f);
            fdn_set_damping(&e->fdn, 6000.f);
            fdn_set_mix(&e->fdn, 0.12f);
            e->sideGain = 1.4f;              /* widen the residual side */
            e->outGain = 0.95f;
            break;

        default:
            break;
    }

    soda_reset(e);
}

int soda_effect(const SodaEngine* e) { return e ? e->effect : 0; }

/* ensure scratch L/R can hold `frames` samples */
static int ensure_scratch(SodaEngine* e, int frames) {
    if (e->scratchCap >= frames) return 1;
    free(e->L); free(e->R);
    e->L = (float*)malloc(sizeof(float)*frames);
    e->R = (float*)malloc(sizeof(float)*frames);
    if (!e->L || !e->R) { e->scratchCap = 0; return 0; }
    e->scratchCap = frames;
    return 1;
}

void soda_process(SodaEngine* e, float* data, int frames) {
    if (!e || !data || frames<=0) return;
    if (!ensure_scratch(e, frames)) return;

    /* deinterleave */
    for (int i=0;i<frames;i++) {
        e->L[i] = data[i*2];
        e->R[i] = data[i*2+1];
    }

    /* EQ (5-band, per channel) */
    for (int i=0;i<frames;i++) {
        float l = e->L[i], r = e->R[i];
        for (int b=0;b<5;b++) {
            l = bq_process(&e->eqL[b], l);
            r = bq_process(&e->eqR[b], r);
        }
        e->L[i] = l; e->R[i] = r;
    }

    /* Compressor (envelope tracks continuously across blocks) */
    for (int i=0;i<frames;i++) {
        e->L[i] = comp_process(&e->compL, e->L[i]);
        e->R[i] = comp_process(&e->compR, e->R[i]);
    }

    /* Saturation (tanh soft clip) */
    if (e->satDrive > 0.f) {
        float drive = 1.f + e->satDrive*4.f;
        for (int i=0;i<frames;i++) {
            e->L[i] = tanhf(e->L[i]*drive);
            e->R[i] = tanhf(e->R[i]*drive);
        }
    }

    /*
     * Spatial stage. Three modes:
     *   ROTATE  : Mid -> static front HRTF, Side -> rotating HRTF. Sum.
     *   FRONT   : Mid -> static front HRTF (externalization only). Side untouched.
     *   KARAOKE : remove center-panned vocal, keep low bass.
     *   NONE    : bypass.
     */
    if (e->spatialMode == SPATIAL_ROTATE) {
        for (int i=0;i<frames;i++) {
            float mid = 0.5f*(e->L[i]+e->R[i]);
            float side= 0.5f*(e->L[i]-e->R[i]);
            float ml, mr, sl, sr;
            hrtf_render(&e->hrtfMid, mid, &ml, &mr);
            hrtf_render(&e->hrtfSide, side, &sl, &sr);
            e->L[i] = ml + sl;
            e->R[i] = mr + sr;
        }
    } else if (e->spatialMode == SPATIAL_FRONT) {
        for (int i=0;i<frames;i++) {
            float mid = 0.5f*(e->L[i]+e->R[i]);
            float ml, mr;
            hrtf_render(&e->hrtfMid, mid, &ml, &mr);
            /* keep original side (ambience) but replace center with externalized mid */
            float side = 0.5f*(e->L[i]-e->R[i]);
            e->L[i] = ml + side;
            e->R[i] = mr - side;
        }
    } else if (e->spatialMode == SPATIAL_KARAOKE) {
        for (int i=0;i<frames;i++) {
            float mid = 0.5f*(e->L[i]+e->R[i]);
            float side= 0.5f*(e->L[i]-e->R[i]);
            /* keep the low-frequency center (bass/kick) via LPF; drop center
               vocals which live in the higher part of Mid */
            float bass = op_process(&e->bassKeep, mid);
            e->L[i] = side + bass;
            e->R[i] = -side + bass;
        }
    }

    /* M/S stereo widener with mono-compat clamp */
    if (e->sideGain != 1.f) {
        float g = e->sideGain;
        for (int i=0;i<frames;i++) {
            float mid = 0.5f*(e->L[i]+e->R[i]);
            float side= 0.5f*(e->L[i]-e->R[i]);
            side *= g;
            /* mono safety: never let |side| exceed |mid| by too much */
            float lim = fabsf(mid)*1.5f + 0.05f;
            if (side> lim) side= lim;
            if (side< -lim) side=-lim;
            e->L[i] = mid + side;
            e->R[i] = mid - side;
        }
    }

    /* FDN reverb (stereo in/out) */
    if (e->fdn.wet > 0.f) {
        for (int i=0;i<frames;i++) {
            float l, r;
            fdn_process(&e->fdn, e->L[i], e->R[i], &l, &r);
            e->L[i] = l; e->R[i] = r;
        }
    }

    /* Vinyl wow/flutter + noise */
    if (e->vinyl.wow>0.f || e->vinyl.flutter>0.f || e->vinyl.noise>0.f) {
        for (int i=0;i<frames;i++) {
            e->L[i] = vinyl_process(&e->vinyl, e->L[i], e->sr, &e->rng);
            e->R[i] = vinyl_process(&e->vinyl, e->R[i], e->sr, &e->rng);
        }
    }

    /* output gain + soft-limit, reinterleave */
    float og = e->outGain;
    for (int i=0;i<frames;i++) {
        float l = e->L[i]*og;
        float r = e->R[i]*og;
        /* soft clip to protect the DAC */
        l = tanhf(l);
        r = tanhf(r);
        data[i*2]   = l;
        data[i*2+1] = r;
    }
}
