/*
 * native_post_mask.c — #122 (gap 8, FIRST native piece).
 *
 * The goal reader's hottest pass, moved to native: PostPairReader step 1,
 * the full-frame postlike mask (PostPairReader.kt read(), BooleanArray
 * w*h). At the 640x288 working space that is 184,320 pixels, each tested
 * in Kotlin with three ByteBuffer.get() calls (~553k bounds-checked
 * method calls per frame) — the proven cost driver of the reader:goal
 * stage (max 859 ms/frame in v300; #115's degrade skips this scan under
 * brake, this piece makes the scan itself cheap, so the two compose:
 * native scan normally, blob fallback under brake).
 *
 * SCOPE: step 1 ONLY. The downstream bars / two-pass measurement / pair
 * scoring stay in Kotlin, untouched — they scale with the number of
 * postlike pixels (small), not with w*h. The ring reader and optical
 * variance are separate future pieces.
 *
 * EQUIVALENCE: the mask is a pure per-pixel predicate with fixed
 * constants (WHITE_MIN 195, ACHRO_R_MIN 140, ACHRO_TOL 14 — the same
 * values as PostPairReader.kt). The scalar C loop is a line-for-line
 * port of isPostPixel; the NEON path is the same predicate vectorised
 * (16 pixels per iteration, tight layout only). The harness executes the
 * scalar path against a reference implementation on a corpus (random
 * tight + strided frames, threshold edges, synthetic posts) and
 * cross-compiles the NEON path for aarch64.
 *
 * NEON RUNTIME PROOF: the sandbox has no ARM CPU, so NEON runtime
 * equivalence is UNPROVEN here and is guarded on-device by a one-time
 * self-check (neon_self_check): on first use the NEON and scalar paths
 * run on the same deterministic 64-pixel pattern; on ANY mismatch NEON
 * is disabled for the process lifetime and the scalar path runs. A
 * wrong mask is a wrong detection, so the NEON path must never run
 * unverified — the self-check is that verification, on the phone.
 *
 * FAIL-OPEN: the JNI entry returns a negative error code (table below)
 * on any bad input, and the Kotlin call site falls back to the
 * byte-identical Kotlin scan. A native throw (UnsatisfiedLinkError on
 * an old .so, any JNI error) is caught by the same fallback. The
 * Kotlin path is never removed. This method is NOT in the
 * RegisterNatives table (name lookup, like 21 of 24 methods): a
 * signature mistake here must never fail the whole library load
 * (the no58 lesson — a wrong RegisterNatives string returns JNI_ERR
 * for all 24 methods). The exported JNI name is the lookup key.
 *
 * JNI CROSSING: one call per frame, never per-pixel (the audit proved
 * zero JNI calls inside a loop today; this keeps it that way). The
 * output is the caller's BooleanArray, filled in place — no new
 * allocation on the hot path.
 *
 * Error codes (mirroring native_vision_blob.c):
 *  -1  null buffer or null output array
 *  -2  buffer is not a direct ByteBuffer (GetDirectBufferAddress NULL)
 *  -3  bad geometry (w/h <= 0, pixelStride < 3, rowStride < w*pixelStride,
 *      w*h > POST_MASK_MAX_PIXELS)
 *  -4  direct buffer capacity smaller than the bytes the geometry needs
 *  -5  bad output array (length < w*h, or elements unavailable)
 * >=0  postlike pixel count (the mask is in `out`)
 */

#ifndef POST_MASK_NO_JNI
#include "native_breadcrumb.h"
#include <jni.h>
#endif

#include <stdint.h>
#include <string.h>
#include <pthread.h>

#ifdef __aarch64__
#include <arm_neon.h>
#endif

#define POST_WHITE_MIN 195
#define POST_ACHRO_R_MIN 140
#define POST_ACHRO_TOL 14
#define POST_MASK_MAX_PIXELS 1000000L

/* The Kotlin rule, line for line (PostPairReader.isPostPixel):
 * postlike = (min channel >= 195) OR (R >= 140 AND |R-G| <= 14 AND
 * |G-B| <= 14). Inputs are bytes 0..255, so the int diffs cannot
 * overflow. */
static int post_like(uint8_t r, uint8_t g, uint8_t b) {
    uint8_t mn = r < g ? (r < b ? r : b) : (g < b ? g : b);
    if (mn >= POST_WHITE_MIN) return 1;
    if (r >= POST_ACHRO_R_MIN) {
        int d1 = r > g ? (int)r - (int)g : (int)g - (int)r;
        int d2 = g > b ? (int)g - (int)b : (int)b - (int)g;
        if (d1 <= POST_ACHRO_TOL && d2 <= POST_ACHRO_TOL) return 1;
    }
    return 0;
}

/* Scalar mask: any stride / pixelStride. Writes 0/1 per pixel into out
 * (w*h bytes) and returns the postlike count. */
static int post_mask_scalar(const uint8_t* px, int w, int h, int stride,
                            int pstride, uint8_t* out) {
    int count = 0;
    for (int y = 0; y < h; y++) {
        const uint8_t* row = px + (size_t)y * (size_t)stride;
        uint8_t* orow = out + (size_t)y * (size_t)w;
        for (int x = 0; x < w; x++) {
            const uint8_t* p = row + (size_t)x * (size_t)pstride;
            uint8_t like = (uint8_t)post_like(p[0], p[1], p[2]);
            orow[x] = like;
            count += like;
        }
    }
    return count;
}

#ifdef __aarch64__
/* NEON mask: tightly-packed RGB only (stride == w*3, pixelStride == 3),
 * so the frame is one contiguous run of 3-byte pixels. 16 pixels per
 * iteration: vld3 deinterleaves R/G/B, the same predicate as post_like
 * runs on whole vectors, 0/1 bytes stored. The tail (total % 16) runs
 * scalar. `total` is w*h. */
static int post_mask_neon(const uint8_t* px, int total, uint8_t* out) {
    int count = 0;
    const uint8x16_t v195 = vdupq_n_u8(POST_WHITE_MIN);
    const uint8x16_t v140 = vdupq_n_u8(POST_ACHRO_R_MIN);
    const uint8x16_t v14 = vdupq_n_u8(POST_ACHRO_TOL);
    int i = 0;
    for (; i + 16 <= total; i += 16) {
        uint8x16x3_t rgb = vld3q_u8(px + (size_t)i * 3);
        uint8x16_t mn = vminq_u8(vminq_u8(rgb.val[0], rgb.val[1]), rgb.val[2]);
        uint8x16_t white = vcgeq_u8(mn, v195);
        uint8x16_t d1 = vabdq_u8(rgb.val[0], rgb.val[1]);
        uint8x16_t d2 = vabdq_u8(rgb.val[1], rgb.val[2]);
        uint8x16_t achro = vandq_u8(
            vandq_u8(vcgeq_u8(rgb.val[0], v140), vcleq_u8(d1, v14)),
            vcleq_u8(d2, v14));
        uint8x16_t like = vorrq_u8(white, achro);
        uint8x16_t bits = vshrq_n_u8(like, 7);
        vst1q_u8(out + i, bits);
        count += (int)vaddvq_u8(bits);
    }
    for (; i < total; i++) {
        const uint8_t* p = px + (size_t)i * 3;
        uint8_t like = (uint8_t)post_like(p[0], p[1], p[2]);
        out[i] = like;
        count += like;
    }
    return count;
}

/* One-time self-check: NEON vs scalar on the same deterministic
 * 64-pixel pattern. Any mismatch disables NEON for the process
 * lifetime. The pattern is a fixed formula (no frame data), chosen to
 * exercise both rules and the threshold edges. */
static int neon_self_check(void) {
    uint8_t pat[64 * 3];
    uint8_t ref[64];
    uint8_t got[64];
    for (int i = 0; i < 64; i++) {
        pat[i * 3 + 0] = (uint8_t)((i * 37 + 11) & 0xFF);
        pat[i * 3 + 1] = (uint8_t)((i * 91 + 7) & 0xFF);
        pat[i * 3 + 2] = (uint8_t)((i * 53 + 3) & 0xFF);
    }
    /* Threshold edges, overwriting the first 8 pattern pixels. */
    static const uint8_t edges[8][3] = {
        {195, 195, 195}, {194, 255, 255}, {140, 140, 140}, {139, 140, 140},
        {140, 154, 140}, {140, 155, 140}, {200, 200, 190}, {255, 255, 255}
    };
    for (int i = 0; i < 8; i++) {
        pat[i * 3 + 0] = edges[i][0];
        pat[i * 3 + 1] = edges[i][1];
        pat[i * 3 + 2] = edges[i][2];
    }
    post_mask_scalar(pat, 64, 1, 64 * 3, 3, ref);
    post_mask_neon(pat, 64, got);
    return memcmp(ref, got, 64) == 0;
}

/* NATIVE-HARDEN (Dec 10 crash round): the one-time NEON self-check flags
 * were plain statics raced by VisionBench (background thread) and live
 * VisionCore on the first frame. pthread_once makes the init atomic. */
static pthread_once_t g_post_mask_neon_once = PTHREAD_ONCE_INIT;
static int g_post_mask_neon_ok = 0;
static void post_mask_neon_init_once(void) {
    g_post_mask_neon_ok = neon_self_check();
}
#endif /* __aarch64__ */

#ifndef POST_MASK_NO_JNI
JNIEXPORT jint JNICALL
Java_com_assistant_NativeBridge_nativePostMask(
    JNIEnv* env,
    jclass clazz,
    jobject buffer,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jbooleanArray outMask
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativePostMask");
#endif

    (void)clazz;

    if (buffer == NULL || outMask == NULL) {
        return -1;
    }
    if (width <= 0 || height <= 0 || pixelStride < 3 ||
        (jlong)rowStride < (jlong)width * (jlong)pixelStride ||
        (jlong)width * (jlong)height > POST_MASK_MAX_PIXELS) {
        return -3;
    }

    uint8_t* px = (uint8_t*)(*env)->GetDirectBufferAddress(env, buffer);
    if (!px) return -2;

    /* FIX 1 (blob pattern): validate direct buffer capacity to prevent
     * SIGSEGV on an out-of-bounds read. */
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    jlong required = (jlong)(height - 1) * (jlong)rowStride +
                     (jlong)(width - 1) * (jlong)pixelStride + 3;
    /* NATIVE-HARDEN (Dec 10 crash round): GetDirectBufferCapacity returns
     * -1 for a non-direct/invalidated buffer; the old
     * `capacity >= 0 && capacity < required` guard bypassed the -4 check
     * exactly then. Match native_shot_scan.c: -2 for < 0, -4 for short. */
    if (capacity < 0) return -2;
    if (capacity < required) return -4;

    if ((*env)->GetArrayLength(env, outMask) < width * height) return -5;

    jboolean* out = (*env)->GetBooleanArrayElements(env, outMask, NULL);
    if (!out) {
        /* NATIVE-HARDEN (Dec 10 crash round): a NULL array lock leaves a
         * pending JNI exception; clear it so the -5 return is what the
         * Kotlin caller sees, matching native_shot_scan.c. */
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return -5;
    }

    int count;
#ifdef __aarch64__
    if (pixelStride == 3 && rowStride == (jlong)width * (jlong)pixelStride) {
        pthread_once(&g_post_mask_neon_once, post_mask_neon_init_once);
        if (g_post_mask_neon_ok) {
            count = post_mask_neon(px, width * height, (uint8_t*)out);
        } else {
            count = post_mask_scalar(px, width, height, rowStride, pixelStride,
                                     (uint8_t*)out);
        }
    } else {
        count = post_mask_scalar(px, width, height, rowStride, pixelStride,
                                 (uint8_t*)out);
    }
#else
    count = post_mask_scalar(px, width, height, rowStride, pixelStride,
                             (uint8_t*)out);
#endif

    (*env)->ReleaseBooleanArrayElements(env, outMask, out, 0);
    return count;
}
#endif /* POST_MASK_NO_JNI */

/* Host test main: executes the scalar path against an independently
 * transcribed reference of the Kotlin rule, on a corpus that exposes
 * stride, channel-order and threshold errors. Built with
 *   gcc -DPOST_MASK_TEST_MAIN -DPOST_MASK_NO_JNI native_post_mask.c
 * (the JNI wrapper and the NEON path are excluded on a non-ARM host;
 * the NEON path is verified by the aarch64 cross-compile plus the
 * on-device self-check). Exit 0 iff every case matches byte for byte.
 */
#ifdef POST_MASK_TEST_MAIN
#include <stdio.h>
#include <stdlib.h>

static int ref_like(int r, int g, int b) {
    int mn = r < g ? (r < b ? r : b) : (g < b ? g : b);
    if (mn >= 195) return 1;
    if (r >= 140) {
        int d1 = r > g ? r - g : g - r;
        int d2 = g > b ? g - b : b - g;
        if (d1 <= 14 && d2 <= 14) return 1;
    }
    return 0;
}

static uint32_t rng_state = 0x12345678u;
static uint32_t rng_next(void) {
    rng_state = rng_state * 1664525u + 1013904223u;
    return rng_state >> 24;
}

static int failures = 0;
static int cases = 0;

static void check_frame(const uint8_t* px, int w, int h, int stride,
                        int pstride, const char* name) {
    cases++;
    uint8_t* got = (uint8_t*)malloc((size_t)w * h);
    uint8_t* exp = (uint8_t*)malloc((size_t)w * h);
    if (!got || !exp) { fprintf(stderr, "OOM in %s\n", name); failures++; return; }
    int exp_count = 0;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            const uint8_t* p = px + (size_t)y * stride + (size_t)x * pstride;
            int like = ref_like(p[0], p[1], p[2]);
            exp[y * w + x] = (uint8_t)like;
            exp_count += like;
        }
    }
    int got_count = post_mask_scalar(px, w, h, stride, pstride, got);
    if (got_count != exp_count || memcmp(got, exp, (size_t)w * h) != 0) {
        fprintf(stderr, "MISMATCH %s (%dx%d stride=%d pstride=%d): got=%d exp=%d\n",
                name, w, h, stride, pstride, got_count, exp_count);
        failures++;
    }
    free(got);
    free(exp);
}

int main(void) {
    /* 1. Random frames, tight + strided, pstride 3 and 4. Padding bytes
     * are filled 0xFF: a stride misread would flip the mask. */
    for (int t = 0; t < 200; t++) {
        int w = 1 + (int)(rng_next() % 640);
        int h = 1 + (int)(rng_next() % 288);
        int pstride = (t % 2 == 0) ? 3 : 4;
        int pad = (int)(rng_next() % 17);
        int stride = w * pstride + pad;
        uint8_t* px = (uint8_t*)malloc((size_t)stride * h);
        for (size_t i = 0; i < (size_t)stride * h; i++) px[i] = (uint8_t)rng_next();
        char name[64];
        snprintf(name, sizeof(name), "random-%d", t);
        check_frame(px, w, h, stride, pstride, name);
        free(px);
    }
    /* 2. Threshold edges: every boundary value of both rules. */
    {
        static const uint8_t edges[][3] = {
            {195, 195, 195}, {194, 195, 195}, {195, 194, 195}, {195, 195, 194},
            {140, 140, 140}, {139, 140, 140}, {140, 154, 140}, {140, 155, 140},
            {140, 140, 154}, {140, 140, 155}, {141, 127, 141}, {255, 255, 255},
            {0, 0, 0}, {200, 200, 190}, {200, 200, 186}, {200, 200, 185}
        };
        int n = (int)(sizeof(edges) / sizeof(edges[0]));
        uint8_t* px = (uint8_t*)malloc((size_t)n * 3);
        for (int i = 0; i < n; i++) {
            px[i * 3 + 0] = edges[i][0];
            px[i * 3 + 1] = edges[i][1];
            px[i * 3 + 2] = edges[i][2];
        }
        check_frame(px, n, 1, n * 3, 3, "threshold-edges");
        free(px);
    }
    /* 3. Synthetic posts: dark frame, two white vertical bars — the
     * reader's real input shape. */
    {
        int w = 640, h = 288, stride = w * 3;
        uint8_t* px = (uint8_t*)calloc((size_t)stride * h, 1);
        for (int y = 20; y < 280; y++) {
            for (int x = 70; x < 90; x++) {
                px[y * stride + x * 3 + 0] = 250;
                px[y * stride + x * 3 + 1] = 250;
                px[y * stride + x * 3 + 2] = 250;
            }
            for (int x = 580; x < 600; x++) {
                px[y * stride + x * 3 + 0] = 245;
                px[y * stride + x * 3 + 1] = 248;
                px[y * stride + x * 3 + 2] = 242;
            }
        }
        check_frame(px, w, h, stride, 3, "synthetic-posts");
        free(px);
    }
    /* 4. Full working-space random frame, tight layout (the live case). */
    {
        int w = 640, h = 288, stride = w * 3;
        uint8_t* px = (uint8_t*)malloc((size_t)stride * h);
        for (size_t i = 0; i < (size_t)stride * h; i++) px[i] = (uint8_t)rng_next();
        check_frame(px, w, h, stride, 3, "full-640x288");
        free(px);
    }
    printf("post_mask_test: %d cases, %d failures\n", cases, failures);
    return failures == 0 ? 0 : 1;
}
#endif /* POST_MASK_TEST_MAIN */
