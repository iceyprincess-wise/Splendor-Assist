/*
 * native_ring_scan.c — #127 (gap 8, SECOND native piece).
 *
 * The ring reader's hottest pass, moved to native:
 * ControlledRingReader.read() step 1, the whole-frame scan at step 2
 * (ControlledRingReader.kt read()). At the 640x288 working space that
 * is 320x144 = 46,080 sampled pixels, each tested in Kotlin with
 * three ByteBuffer.get() calls (~138k bounds-checked method calls
 * per frame) plus the two colour predicates — the proven cost driver
 * of the reader:ring stage (2-28 ms/frame avg, max 56 ms in v300;
 * a 56 ms reader can blow the 50 ms frame budget on its own). The
 * downstream band grouping + evaluateBand stay in Kotlin, untouched
 * — they scale with the number of counting rows (<= 144), not w*h.
 *
 * SCOPE: the scan ONLY (per-pixel classify + per-row reduction).
 * The band grouping, the gates (width 28-60, height 8-22, aspect,
 * density, match fraction, 70% majority) and mergeInto stay in
 * Kotlin — they are the decision logic, not the hot loop. The
 * optical variance pass is a separate future piece.
 *
 * EQUIVALENCE: the scan is a pure per-pixel classification with
 * fixed constants (the same values as ControlledRingReader.kt).
 * The scalar C loop is a line-for-line port of the Kotlin scan
 * (same step-2 grid, same cyan-first else-if priority — a pixel
 * can satisfy BOTH rules, e.g. R 160, G 250, B 200, and Kotlin
 * calls it cyan). The NEON path is the same classification
 * vectorised (16 sampled pixels per iteration, tight layout only).
 * The harness executes the scalar path against a reference
 * implementation on a corpus (random tight + strided frames,
 * threshold edges for BOTH rules, synthetic rings, full 640x288)
 * and cross-compiles the NEON path for aarch64.
 *
 * NEON RUNTIME PROOF: the sandbox has no ARM CPU, so NEON runtime
 * equivalence is UNPROVEN here and is guarded on-device by a
 * one-time self-check (ring_neon_self_check): on first use the NEON
 * and scalar paths run on the same deterministic 66x8 pattern
 * (formula + 16 threshold edges, both rules); on ANY mismatch NEON
 * is disabled for the process lifetime and the scalar path runs. A
 * wrong scan is a wrong ring read, so the NEON path must never run
 * unverified — the self-check is that verification, on the phone.
 *
 * FAIL-OPEN: the JNI entry returns a negative error code (table
 * below) on any bad input, and the Kotlin call site falls back to
 * the byte-identical Kotlin scan. A native throw
 * (UnsatisfiedLinkError on an old .so, any JNI error) is caught by
 * the same fallback. The Kotlin path is never removed. The entry
 * validates ALL inputs before writing anything, so a failed call
 * leaves the caller's arrays pristine for the fallback. This method
 * is NOT in the RegisterNatives table (name lookup, like 23 of 26
 * methods): a signature mistake here must never fail the whole
 * library load (the no58 lesson — a wrong RegisterNatives string
 * returns JNI_ERR for all 26 methods). The exported JNI name is the
 * lookup key.
 *
 * JNI CROSSING: one call per frame, never per-pixel (the audit proved
 * zero JNI calls inside a loop today; this keeps it that way). The
 * per-row arrays are the caller's, filled in place — no new
 * allocation on the hot path.
 *
 * Error codes (mirroring native_post_mask.c / native_vision_blob.c):
 *  -1  null buffer or null output array
 *  -2  buffer is not a direct ByteBuffer (GetDirectBufferAddress NULL)
 *  -3  bad geometry (w/h <= 0, pixelStride < 3, rowStride < w*pixelStride,
 *      w*h > RING_SCAN_MAX_PIXELS)
 *  -4  direct buffer capacity smaller than the bytes the geometry needs
 *  -5  bad output array (length < rowCount, or elements unavailable)
 * >=0  counting-row count (rows with span >= 14 and >= 3 matches)
 */

#ifndef RING_SCAN_NO_JNI
#include "native_breadcrumb.h"
#include <jni.h>
#endif

#include <stdint.h>
#include <string.h>
#include <pthread.h>

#ifdef __aarch64__
#include <arm_neon.h>
#endif

/* Ring colour rules — same values as ControlledRingReader.kt. */
#define RING_CYAN_GREEN_MIN 200
#define RING_CYAN_GREEN_MINUS_RED 90
#define RING_CYAN_GREEN_MINUS_BLUE 10
#define RING_CYAN_BLUE_MIN 140
#define RING_PALE_RED_MIN 160
#define RING_PALE_GREEN_MIN 205
#define RING_PALE_BLUE_MIN 135
#define RING_PALE_GREEN_MINUS_RED 10
#define RING_PALE_GREEN_MINUS_BLUE 25

#define RING_SCAN_STEP 2
#define RING_MIN_ROW_SPAN 14
#define RING_MIN_ROW_MATCH 3
#define RING_SCAN_MAX_PIXELS 1000000L

/* The Kotlin rules, line for line (ControlledRingReader.isCyan /
 * isPale): cyan first, else pale. Inputs are bytes 0..255, so the
 * int diffs cannot overflow. Returns 1 = cyan, 2 = pale, 0 = neither. */
static int ring_classify(uint8_t r, uint8_t g, uint8_t b) {
    if (g >= RING_CYAN_GREEN_MIN &&
        (int)g - (int)r >= RING_CYAN_GREEN_MINUS_RED &&
        (int)g - (int)b >= RING_CYAN_GREEN_MINUS_BLUE &&
        b >= RING_CYAN_BLUE_MIN) return 1;
    if (r >= RING_PALE_RED_MIN && g >= RING_PALE_GREEN_MIN &&
        b >= RING_PALE_BLUE_MIN &&
        (int)g - (int)r >= RING_PALE_GREEN_MINUS_RED &&
        (int)g - (int)b >= RING_PALE_GREEN_MINUS_BLUE) return 2;
    return 0;
}

/* Scalar scan: any stride / pixelStride. Samples the step-2 grid
 * (x = 0,2,4...; y = 0,2,4...), classifies each sampled pixel,
 * reduces into the per-row arrays, and computes rowCounting. Writes
 * every row's 5 outputs. Returns the counting-row count (>= 0).
 * The caller guarantees the buffer holds every sampled pixel (the
 * JNI entry's capacity check); the loop itself does no per-pixel
 * bounds check, exactly like the post-mask scalar loop. */
static int ring_scan_scalar(const uint8_t* px, int w, int h, int stride,
                            int pstride, int* rowMinX, int* rowMaxX,
                            int* rowCyan, int* rowPale,
                            uint8_t* rowCounting) {
    int rowCount = (h + RING_SCAN_STEP - 1) / RING_SCAN_STEP;
    for (int ri = 0; ri < rowCount; ri++) {
        rowMinX[ri] = 0x7FFFFFFF;
        rowMaxX[ri] = (int)0x80000000;
        rowCyan[ri] = 0;
        rowPale[ri] = 0;
    }
    int y = 0;
    for (int ri = 0; ri < rowCount; ri++, y += RING_SCAN_STEP) {
        const uint8_t* row = px + (size_t)y * (size_t)stride;
        for (int x = 0; x < w; x += RING_SCAN_STEP) {
            const uint8_t* p = row + (size_t)x * (size_t)pstride;
            int c = ring_classify(p[0], p[1], p[2]);
            if (c == 1) {
                rowCyan[ri]++;
                if (x < rowMinX[ri]) rowMinX[ri] = x;
                if (x > rowMaxX[ri]) rowMaxX[ri] = x;
            } else if (c == 2) {
                rowPale[ri]++;
                if (x < rowMinX[ri]) rowMinX[ri] = x;
                if (x > rowMaxX[ri]) rowMaxX[ri] = x;
            }
        }
        int span = rowMinX[ri] == 0x7FFFFFFF ? 0 : rowMaxX[ri] - rowMinX[ri] + 1;
        rowCounting[ri] = (uint8_t)(span >= RING_MIN_ROW_SPAN &&
                                     rowCyan[ri] + rowPale[ri] >= RING_MIN_ROW_MATCH);
    }
    int counting = 0;
    for (int ri = 0; ri < rowCount; ri++) counting += rowCounting[ri];
    return counting;
}

#ifdef __aarch64__
/* NEON scan of one sampled row (tight layout only: pixelStride == 3,
 * stride == w*3). 16 sampled pixels per iteration = 32 consecutive
 * frame pixels: two vld3 loads, then vuzp1 takes the even lanes (the
 * step-2 samples) of each channel. The colour predicates run on whole
 * vectors; the per-lane masks are stored to the stack and reduced by
 * a short scalar loop (min/max x, counts) — only the predicate math
 * is vectorised. The tail (sampled count not a multiple of 16) runs
 * scalar. `minX`/`maxX`/`cyan`/`pale` are the row's running totals. */
static void ring_scan_row_neon(const uint8_t* row, int w, int* minX,
                               int* maxX, int* cyan, int* pale) {
    const uint8x16_t v200 = vdupq_n_u8(RING_CYAN_GREEN_MIN);
    const uint8x16_t v140 = vdupq_n_u8(RING_CYAN_BLUE_MIN);
    const uint8x16_t v160 = vdupq_n_u8(RING_PALE_RED_MIN);
    const uint8x16_t v205 = vdupq_n_u8(RING_PALE_GREEN_MIN);
    const uint8x16_t v135 = vdupq_n_u8(RING_PALE_BLUE_MIN);
    const int16x8_t v90 = vdupq_n_s16(RING_CYAN_GREEN_MINUS_RED);
    const int16x8_t v10 = vdupq_n_s16(RING_CYAN_GREEN_MINUS_BLUE);
    const int16x8_t v25 = vdupq_n_s16(RING_PALE_GREEN_MINUS_BLUE);
    int sampled = (w + 1) / 2;  /* x = 0,2,4,... */
    int i = 0;  /* sampled-pixel index */
    uint8_t cMask[16];
    uint8_t pMask[16];
    /* Full blocks: each needs 32 frame pixels (x0..x0+31), so only
     * while x0+32 <= w. The tail below handles the rest scalar. */
    for (; (i + 16) * 2 <= w; i += 16) {
        int x0 = i * 2;  /* first frame x of this block */
        uint8x16x3_t rgb0 = vld3q_u8(row + (size_t)x0 * 3);
        uint8x16x3_t rgb1 = vld3q_u8(row + (size_t)(x0 + 16) * 3);
        uint8x16_t r = vuzp1q_u8(rgb0.val[0], rgb1.val[0]);
        uint8x16_t g = vuzp1q_u8(rgb0.val[1], rgb1.val[1]);
        uint8x16_t b = vuzp1q_u8(rgb0.val[2], rgb1.val[2]);
        /* Signed diffs via widening subtract on lo/hi halves
         * (g-r and g-b can be negative; vabd would be wrong). */
        int16x8_t grLo = vsubl_u8(vget_low_u8(g), vget_low_u8(r));
        int16x8_t grHi = vsubl_u8(vget_high_u8(g), vget_high_u8(r));
        int16x8_t gbLo = vsubl_u8(vget_low_u8(g), vget_low_u8(b));
        int16x8_t gbHi = vsubl_u8(vget_high_u8(g), vget_high_u8(b));
        /* cyan = g>=200 && g-r>=90 && g-b>=10 && b>=140 */
        uint8x16_t c1 = vcombine_u8(vmovn_u16(vcgeq_s16(grLo, v90)),
                                     vmovn_u16(vcgeq_s16(grHi, v90)));
        uint8x16_t c2 = vcombine_u8(vmovn_u16(vcgeq_s16(gbLo, v10)),
                                     vmovn_u16(vcgeq_s16(gbHi, v10)));
        uint8x16_t cyanMask = vandq_u8(vandq_u8(vandq_u8(vcgeq_u8(g, v200), c1), c2),
                                       vcgeq_u8(b, v140));
        /* pale = r>=160 && g>=205 && b>=135 && g-r>=10 && g-b>=25 */
        uint8x16_t p3 = vcombine_u8(vmovn_u16(vcgeq_s16(grLo, v10)),
                                     vmovn_u16(vcgeq_s16(grHi, v10)));
        uint8x16_t p4 = vcombine_u8(vmovn_u16(vcgeq_s16(gbLo, v25)),
                                     vmovn_u16(vcgeq_s16(gbHi, v25)));
        uint8x16_t paleMask = vandq_u8(vandq_u8(vandq_u8(vandq_u8(vcgeq_u8(r, v160),
                                       vcgeq_u8(g, v205)), vcgeq_u8(b, v135)), p3), p4);
        vst1q_u8(cMask, cyanMask);
        vst1q_u8(pMask, paleMask);
        /* Cyan-first priority, exactly like the Kotlin else-if: a
         * pixel satisfying both rules counts as cyan, never pale. */
        for (int k = 0; k < 16; k++) {
            int x = x0 + 2 * k;
            if (cMask[k]) {
                (*cyan)++;
                if (x < *minX) *minX = x;
                if (x > *maxX) *maxX = x;
            } else if (pMask[k]) {
                (*pale)++;
                if (x < *minX) *minX = x;
                if (x > *maxX) *maxX = x;
            }
        }
    }
    /* Tail: remaining sampled pixels, scalar. */
    for (; i < sampled; i++) {
        int x = i * 2;
        const uint8_t* p = row + (size_t)x * 3;
        int c = ring_classify(p[0], p[1], p[2]);
        if (c == 1) {
            (*cyan)++;
            if (x < *minX) *minX = x;
            if (x > *maxX) *maxX = x;
        } else if (c == 2) {
            (*pale)++;
            if (x < *minX) *minX = x;
            if (x > *maxX) *maxX = x;
        }
    }
}

/* NEON scan: tight layout only. Same step-2 grid and outputs as the
 * scalar path. Returns the counting-row count (>= 0). */
static int ring_scan_neon(const uint8_t* px, int w, int h, int stride,
                          int* rowMinX, int* rowMaxX, int* rowCyan,
                          int* rowPale, uint8_t* rowCounting) {
    int rowCount = (h + 1) / 2;
    for (int ri = 0; ri < rowCount; ri++) {
        rowMinX[ri] = 0x7FFFFFFF;
        rowMaxX[ri] = (int)0x80000000;
        rowCyan[ri] = 0;
        rowPale[ri] = 0;
    }
    int y = 0;
    for (int ri = 0; ri < rowCount; ri++, y += 2) {
        const uint8_t* row = px + (size_t)y * (size_t)stride;
        ring_scan_row_neon(row, w, &rowMinX[ri], &rowMaxX[ri],
                           &rowCyan[ri], &rowPale[ri]);
        int span = rowMinX[ri] == 0x7FFFFFFF ? 0 : rowMaxX[ri] - rowMinX[ri] + 1;
        rowCounting[ri] = (uint8_t)(span >= RING_MIN_ROW_SPAN &&
                                     rowCyan[ri] + rowPale[ri] >= RING_MIN_ROW_MATCH);
    }
    int counting = 0;
    for (int ri = 0; ri < rowCount; ri++) counting += rowCounting[ri];
    return counting;
}

/* One-time self-check: NEON vs scalar on the same deterministic
 * 66x8 pattern (formula + 16 threshold edges, both rules). Any
 * mismatch disables NEON for the process lifetime. w=66 exercises
 * both the 32-pixel NEON blocks (2 per row) and the 1-pixel scalar
 * tail. */
static int ring_neon_self_check(void) {
    int w = 66, h = 8, stride = w * 3;
    uint8_t px[66 * 8 * 3];
    for (int i = 0; i < 66 * 8; i++) {
        px[i * 3 + 0] = (uint8_t)((i * 37 + 11) & 0xFF);
        px[i * 3 + 1] = (uint8_t)((i * 91 + 7) & 0xFF);
        px[i * 3 + 2] = (uint8_t)((i * 53 + 3) & 0xFF);
    }
    /* Threshold edges, overwriting the first 16 pixels. */
    static const uint8_t edges[16][3] = {
        {110, 200, 140},  /* cyan, exact minima (g-r=90, g-b=60) */
        {110, 200, 190},  /* cyan, exact minima (g-b=10) */
        {111, 200, 140},  /* cyan fails: g-r=89 */
        {110, 199, 140},  /* cyan fails: g<200 */
        {110, 200, 139},  /* cyan fails: b<140 */
        {160, 250, 200},  /* BOTH rules: Kotlin calls it cyan */
        {160, 205, 135},  /* pale, exact minima */
        {159, 205, 135},  /* pale fails: r<160 */
        {160, 204, 135},  /* pale fails: g<205 */
        {160, 205, 134},  /* pale fails: b<135 */
        {200, 209, 150},  /* pale fails: g-r=9 */
        {180, 209, 185},  /* pale fails: g-b=24 */
        {90, 213, 150},   /* cyan, measured 2024 */
        {17, 207, 153},   /* cyan, measured 2027 */
        {161, 209, 137},  /* pale, measured 2027 */
        {211, 247, 193}   /* pale, measured 2027 */
    };
    for (int i = 0; i < 16; i++) {
        px[i * 3 + 0] = edges[i][0];
        px[i * 3 + 1] = edges[i][1];
        px[i * 3 + 2] = edges[i][2];
    }
    int rowCount = (h + 1) / 2;
    int refMin[4], refMax[4], refCyan[4], refPale[4];
    uint8_t refCnt[4];
    int gotMin[4], gotMax[4], gotCyan[4], gotPale[4];
    uint8_t gotCnt[4];
    int ref = ring_scan_scalar(px, w, h, stride, 3, refMin, refMax,
                               refCyan, refPale, refCnt);
    int got = ring_scan_neon(px, w, h, stride, gotMin, gotMax,
                             gotCyan, gotPale, gotCnt);
    return ref == got &&
           memcmp(refMin, gotMin, sizeof(refMin)) == 0 &&
           memcmp(refMax, gotMax, sizeof(refMax)) == 0 &&
           memcmp(refCyan, gotCyan, sizeof(refCyan)) == 0 &&
           memcmp(refPale, gotPale, sizeof(refPale)) == 0 &&
           memcmp(refCnt, gotCnt, sizeof(refCnt)) == 0;
}

/* NATIVE-HARDEN (Dec 10 crash round): the one-time NEON self-check flags
 * were plain statics raced by VisionBench (background thread) and live
 * VisionCore on the first frame. pthread_once makes the init atomic. */
static pthread_once_t g_ring_neon_once = PTHREAD_ONCE_INIT;
static int g_ring_neon_ok = 0;
static void ring_neon_init_once(void) {
    g_ring_neon_ok = ring_neon_self_check();
}
#endif /* __aarch64__ */

#ifndef RING_SCAN_NO_JNI
JNIEXPORT jint JNICALL
Java_com_assistant_NativeBridge_nativeRingScan(
    JNIEnv* env,
    jclass clazz,
    jobject buffer,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jintArray rowMinX,
    jintArray rowMaxX,
    jintArray rowCyan,
    jintArray rowPale,
    jbooleanArray rowCounting
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeRingScan");
#endif

    (void)clazz;

    if (buffer == NULL || rowMinX == NULL || rowMaxX == NULL ||
        rowCyan == NULL || rowPale == NULL || rowCounting == NULL) {
        return -1;
    }
    if (width <= 0 || height <= 0 || pixelStride < 3 ||
        (jlong)rowStride < (jlong)width * (jlong)pixelStride ||
        (jlong)width * (jlong)height > RING_SCAN_MAX_PIXELS) {
        return -3;
    }

    uint8_t* px = (uint8_t*)(*env)->GetDirectBufferAddress(env, buffer);
    if (!px) return -2;

    /* FIX 1 (blob pattern): validate direct buffer capacity to prevent
     * SIGSEGV on an out-of-bounds read. The largest sampled pixel is
     * the largest even x < w on the largest even y < h. */
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    /* NATIVE-HARDEN (Dec 10 crash round): GetDirectBufferCapacity returns
     * -1 for a non-direct/invalidated buffer; the old
     * `capacity >= 0 && capacity < required` guard bypassed the -4 check
     * exactly then. Match native_shot_scan.c: -2 for < 0, -4 for short. */
    if (capacity < 0) return -2;
    int yMax = (height % 2 == 0) ? height - 2 : height - 1;
    int xMax = (width % 2 == 0) ? width - 2 : width - 1;
    /* NATIVE-HARDEN (Dec 10 crash round): the NEON tight-layout path reads
     * pixel x = width - 1 on the last sampled row (vld3q at x0+16 loads
     * 16 pixels from x0+16, so the last block reaches x = width - 1),
     * i.e. 3 bytes past the xMax-based bound when width is even. In the
     * tight case (pixelStride == 3, rowStride == width * 3) require the
     * full last row: yMax * rowStride + width * 3. */
    jlong required = (pixelStride == 3 && rowStride == (jlong)width * 3)
        ? (jlong)yMax * (jlong)rowStride + (jlong)width * 3
        : (jlong)yMax * (jlong)rowStride +
          (jlong)xMax * (jlong)pixelStride + 3;
    if (capacity < required) return -4;

    int rowCount = (height + 1) / 2;
    if ((*env)->GetArrayLength(env, rowMinX) < rowCount ||
        (*env)->GetArrayLength(env, rowMaxX) < rowCount ||
        (*env)->GetArrayLength(env, rowCyan) < rowCount ||
        (*env)->GetArrayLength(env, rowPale) < rowCount ||
        (*env)->GetArrayLength(env, rowCounting) < rowCount) {
        return -5;
    }

    jint* minX = (*env)->GetIntArrayElements(env, rowMinX, NULL);
    jint* maxX = (*env)->GetIntArrayElements(env, rowMaxX, NULL);
    jint* cyan = (*env)->GetIntArrayElements(env, rowCyan, NULL);
    jint* pale = (*env)->GetIntArrayElements(env, rowPale, NULL);
    jboolean* counting = (*env)->GetBooleanArrayElements(env, rowCounting, NULL);
    if (!minX || !maxX || !cyan || !pale || !counting) {
        if (minX) (*env)->ReleaseIntArrayElements(env, rowMinX, minX, JNI_ABORT);
        if (maxX) (*env)->ReleaseIntArrayElements(env, rowMaxX, maxX, JNI_ABORT);
        if (cyan) (*env)->ReleaseIntArrayElements(env, rowCyan, cyan, JNI_ABORT);
        if (pale) (*env)->ReleaseIntArrayElements(env, rowPale, pale, JNI_ABORT);
        if (counting) (*env)->ReleaseBooleanArrayElements(env, rowCounting, counting, JNI_ABORT);
        /* NATIVE-HARDEN (Dec 10 crash round): a NULL array lock leaves a
         * pending JNI exception; clear it so the -5 return is what the
         * Kotlin caller sees, matching native_shot_scan.c. */
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return -5;
    }

    int count;
#ifdef __aarch64__
    if (pixelStride == 3 && rowStride == (jlong)width * (jlong)pixelStride) {
        pthread_once(&g_ring_neon_once, ring_neon_init_once);
        if (g_ring_neon_ok) {
            count = ring_scan_neon(px, width, height, rowStride,
                                   (int*)minX, (int*)maxX, (int*)cyan,
                                   (int*)pale, (uint8_t*)counting);
        } else {
            count = ring_scan_scalar(px, width, height, rowStride, pixelStride,
                                     (int*)minX, (int*)maxX, (int*)cyan,
                                     (int*)pale, (uint8_t*)counting);
        }
    } else {
        count = ring_scan_scalar(px, width, height, rowStride, pixelStride,
                                 (int*)minX, (int*)maxX, (int*)cyan,
                                 (int*)pale, (uint8_t*)counting);
    }
#else
    count = ring_scan_scalar(px, width, height, rowStride, pixelStride,
                             (int*)minX, (int*)maxX, (int*)cyan,
                             (int*)pale, (uint8_t*)counting);
#endif

    (*env)->ReleaseIntArrayElements(env, rowMinX, minX, 0);
    (*env)->ReleaseIntArrayElements(env, rowMaxX, maxX, 0);
    (*env)->ReleaseIntArrayElements(env, rowCyan, cyan, 0);
    (*env)->ReleaseIntArrayElements(env, rowPale, pale, 0);
    (*env)->ReleaseBooleanArrayElements(env, rowCounting, counting, 0);
    return count;
}
#endif /* RING_SCAN_NO_JNI */

/* Host test main: executes the scalar path against an independently
 * transcribed reference of the Kotlin rule, on a corpus that exposes
 * stride, channel-order, step-2 and threshold errors. Built with
 *   gcc -DRING_SCAN_TEST_MAIN -DRING_SCAN_NO_JNI native_ring_scan.c
 * (the JNI wrapper and the NEON path are excluded on a non-ARM host;
 * the NEON path is verified by the aarch64 cross-compile plus the
 * on-device self-check). Exit 0 iff every case matches exactly.
 */
#ifdef RING_SCAN_TEST_MAIN
#include <stdio.h>
#include <stdlib.h>

static int ref_classify(int r, int g, int b) {
    if (g >= 200 && g - r >= 90 && g - b >= 10 && b >= 140) return 1;
    if (r >= 160 && g >= 205 && b >= 135 && g - r >= 10 && g - b >= 25) return 2;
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
    int rowCount = (h + 1) / 2;
    int* gotMin = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* gotMax = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* gotCyan = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* gotPale = (int*)malloc(sizeof(int) * (size_t)rowCount);
    uint8_t* gotCnt = (uint8_t*)malloc((size_t)rowCount);
    int* expMin = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* expMax = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* expCyan = (int*)malloc(sizeof(int) * (size_t)rowCount);
    int* expPale = (int*)malloc(sizeof(int) * (size_t)rowCount);
    uint8_t* expCnt = (uint8_t*)malloc((size_t)rowCount);
    if (!gotMin || !gotMax || !gotCyan || !gotPale || !gotCnt ||
        !expMin || !expMax || !expCyan || !expPale || !expCnt) {
        fprintf(stderr, "OOM in %s\n", name);
        failures++;
        return;
    }
    /* Reference: the Kotlin scan, transcribed independently. */
    for (int ri = 0; ri < rowCount; ri++) {
        expMin[ri] = 0x7FFFFFFF;
        expMax[ri] = (int)0x80000000;
        expCyan[ri] = 0;
        expPale[ri] = 0;
    }
    int y = 0;
    for (int ri = 0; ri < rowCount; ri++, y += 2) {
        for (int x = 0; x < w; x += 2) {
            const uint8_t* p = px + (size_t)y * stride + (size_t)x * pstride;
            int c = ref_classify(p[0], p[1], p[2]);
            if (c == 1) {
                expCyan[ri]++;
                if (x < expMin[ri]) expMin[ri] = x;
                if (x > expMax[ri]) expMax[ri] = x;
            } else if (c == 2) {
                expPale[ri]++;
                if (x < expMin[ri]) expMin[ri] = x;
                if (x > expMax[ri]) expMax[ri] = x;
            }
        }
        int span = expMin[ri] == 0x7FFFFFFF ? 0 : expMax[ri] - expMin[ri] + 1;
        expCnt[ri] = (uint8_t)(span >= 14 && expCyan[ri] + expPale[ri] >= 3);
    }
    int exp_count = 0;
    for (int ri = 0; ri < rowCount; ri++) exp_count += expCnt[ri];
    int got_count = ring_scan_scalar(px, w, h, stride, pstride,
                                     gotMin, gotMax, gotCyan, gotPale, gotCnt);
    if (got_count != exp_count ||
        memcmp(gotMin, expMin, sizeof(int) * (size_t)rowCount) != 0 ||
        memcmp(gotMax, expMax, sizeof(int) * (size_t)rowCount) != 0 ||
        memcmp(gotCyan, expCyan, sizeof(int) * (size_t)rowCount) != 0 ||
        memcmp(gotPale, expPale, sizeof(int) * (size_t)rowCount) != 0 ||
        memcmp(gotCnt, expCnt, (size_t)rowCount) != 0) {
        fprintf(stderr, "MISMATCH %s (%dx%d stride=%d pstride=%d): got=%d exp=%d\n",
                name, w, h, stride, pstride, got_count, exp_count);
        failures++;
    }
    free(gotMin); free(gotMax); free(gotCyan); free(gotPale); free(gotCnt);
    free(expMin); free(expMax); free(expCyan); free(expPale); free(expCnt);
}

int main(void) {
    /* 1. Random frames, tight + strided, pstride 3 and 4. Padding bytes
     * are filled 0xFF: a stride misread would flip the scan. */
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
    /* 2. Threshold edges for BOTH rules: every boundary value, as a
     * 1-row frame and as a 3-row frame (row reduction across rows). */
    {
        static const uint8_t edges[][3] = {
            {110, 200, 140}, {111, 200, 140}, {110, 199, 140}, {110, 200, 139},
            {110, 200, 190}, {110, 200, 191}, {160, 250, 200},
            {160, 205, 135}, {159, 205, 135}, {160, 204, 135}, {160, 205, 134},
            {200, 209, 150}, {180, 209, 185}, {90, 213, 150}, {17, 207, 153},
            {161, 209, 137}, {211, 247, 193}, {0, 0, 0}, {255, 255, 255},
            {100, 100, 100}, {200, 200, 200}
        };
        int n = (int)(sizeof(edges) / sizeof(edges[0]));
        uint8_t* px = (uint8_t*)malloc((size_t)n * 3);
        for (int i = 0; i < n; i++) {
            px[i * 3 + 0] = edges[i][0];
            px[i * 3 + 1] = edges[i][1];
            px[i * 3 + 2] = edges[i][2];
        }
        check_frame(px, n, 1, n * 3, 3, "threshold-edges-1row");
        free(px);
        /* Same edges repeated over 3 sampled rows (h=5, step 2). */
        int w3 = n, h3 = 5, stride3 = w3 * 3;
        uint8_t* px3 = (uint8_t*)malloc((size_t)stride3 * h3);
        for (int y = 0; y < h3; y++) {
            for (int i = 0; i < n; i++) {
                px3[y * stride3 + i * 3 + 0] = edges[i][0];
                px3[y * stride3 + i * 3 + 1] = edges[i][1];
                px3[y * stride3 + i * 3 + 2] = edges[i][2];
            }
        }
        check_frame(px3, w3, h3, stride3, 3, "threshold-edges-3rows");
        free(px3);
    }
    /* 3. Synthetic rings: dark frame, one cyan ellipse ring and one
     * pale ellipse ring — the reader's real input shape. */
    {
        int w = 640, h = 288, stride = w * 3;
        uint8_t* px = (uint8_t*)calloc((size_t)stride * h, 1);
        /* Cyan ring: centre (200,150), radii 50x18, 2-3 px stroke. */
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double dx = (x - 200) / 50.0, dy = (y - 150) / 18.0;
                double d = dx * dx + dy * dy;
                if (d > 0.85 && d < 1.15) {
                    px[y * stride + x * 3 + 0] = 90;
                    px[y * stride + x * 3 + 1] = 220;
                    px[y * stride + x * 3 + 2] = 155;
                }
                double dx2 = (x - 450) / 45.0, dy2 = (y - 220) / 16.0;
                double d2 = dx2 * dx2 + dy2 * dy2;
                if (d2 > 0.85 && d2 < 1.15) {
                    px[y * stride + x * 3 + 0] = 190;
                    px[y * stride + x * 3 + 1] = 230;
                    px[y * stride + x * 3 + 2] = 170;
                }
            }
        }
        check_frame(px, w, h, stride, 3, "synthetic-rings");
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
    printf("ring_scan_test: %d cases, %d failures\n", cases, failures);
    return failures == 0 ? 0 : 1;
}
#endif /* RING_SCAN_TEST_MAIN */
