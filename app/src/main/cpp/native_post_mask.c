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

#include <math.h>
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

/* Full PostPairReader constants — identical to PostPairReader.kt (v3 mirror). */
#define POST_PAIR_MAX_W 640
#define POST_PAIR_MAX_H 1024
#define POST_PAIR_MAX_PIXELS 262144
#define POST_PAIR_MAX_COL_RUNS 32
#define POST_MIN_RUN 20
#define POST_MIN_SPAN 25.0f
#define POST_MAX_SPAN 520.0f
#define POST_LEAN_MAX 0.105f
#define POST_RESID_MAX 3.0f
#define POST_COVER_MIN 0.80f
#define POST_IQR_MAX 6.0f
#define POST_THICK_NEAR_MIN 10.0f
#define POST_THICK_NEAR_MAX 25.0f
#define POST_THICK_FAR_MIN 1.0f
#define POST_THICK_FAR_MAX 2.0f
#define POST_H_STRONG 60
#define POST_H_FAR 20
#define POST_H_BOTH_TALL 150
#define POST_JOIN_OVERLAP_MIN 50
#define POST_JOIN_OVERLAP_FRAC 0.25f
#define POST_EXTEND_MAX 120
#define POST_EXTEND_WINDOW 12
#define POST_EXTEND_NEAR 6.0f
#define POST_EXTEND_THICK_MIN 3
#define POST_EXTEND_THICK_MAX 13
#define POST_ANCHOR_BOTTOM_MARGIN 5
#define POST_GOAL_LINE_WINDOW 16
#define POST_GOAL_LINE_MAX_THICK 5
#define POST_GOAL_LINE_COVER_FRAC 0.8f
#define POST_GOAL_LINE_PERSIST_FRAC 0.5f

/* The Kotlin rule, line for line (PostPairReader.isPostPixel):
 * postlike = (min channel >= 195) OR (R >= 140 AND |R-G| <= 14 AND
 * |G-B| <= 14). Inputs are bytes 0..255, so the int diffs cannot
 * overflow. */
static inline int post_like(uint8_t r, uint8_t g, uint8_t b) {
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
static inline uint8x16_t post_mask_neon_eval(
    uint8x16_t r, uint8x16_t g, uint8x16_t b,
    uint8x16_t v195, uint8x16_t v140, uint8x16_t v14
) {
    uint8x16_t mn = vminq_u8(vminq_u8(r, g), b);
    uint8x16_t white = vcgeq_u8(mn, v195);
    uint8x16_t d1 = vabdq_u8(r, g);
    uint8x16_t d2 = vabdq_u8(g, b);
    uint8x16_t achro = vandq_u8(
        vandq_u8(vcgeq_u8(r, v140), vcleq_u8(d1, v14)),
        vcleq_u8(d2, v14));
    return vshrq_n_u8(vorrq_u8(white, achro), 7);
}

/* Row-strided NEON RGB mask (pixelStride == 3, any rowStride >= w*3). */
static int post_mask_neon_rgb(const uint8_t* px, int w, int h, int stride, uint8_t* out) {
    int count = 0;
    const uint8x16_t v195 = vdupq_n_u8(POST_WHITE_MIN);
    const uint8x16_t v140 = vdupq_n_u8(POST_ACHRO_R_MIN);
    const uint8x16_t v14 = vdupq_n_u8(POST_ACHRO_TOL);
    for (int y = 0; y < h; y++) {
        const uint8_t* row = px + (size_t)y * (size_t)stride;
        uint8_t* orow = out + (size_t)y * (size_t)w;
        int x = 0;
        for (; x + 16 <= w; x += 16) {
            uint8x16x3_t rgb = vld3q_u8(row + (size_t)x * 3);
            uint8x16_t bits = post_mask_neon_eval(rgb.val[0], rgb.val[1], rgb.val[2], v195, v140, v14);
            vst1q_u8(orow + x, bits);
            count += (int)vaddvq_u8(bits);
        }
        for (; x < w; x++) {
            const uint8_t* p = row + (size_t)x * 3;
            uint8_t like = (uint8_t)post_like(p[0], p[1], p[2]);
            orow[x] = like;
            count += like;
        }
    }
    return count;
}

/* Row-strided NEON RGBA mask (pixelStride == 4, any rowStride >= w*4) —
 * the live Android ImageReader RGBA_8888 layout. If canReadLastAlpha == 0,
 * leaves the final pixel of the last row to scalar so vld4q_u8 never reads
 * the 4th byte past a tight 3-byte-terminated capacity bound. */
static int post_mask_neon_rgba(const uint8_t* px, int w, int h, int stride,
                               int canReadLastAlpha, uint8_t* out) {
    int count = 0;
    const uint8x16_t v195 = vdupq_n_u8(POST_WHITE_MIN);
    const uint8x16_t v140 = vdupq_n_u8(POST_ACHRO_R_MIN);
    const uint8x16_t v14 = vdupq_n_u8(POST_ACHRO_TOL);
    for (int y = 0; y < h; y++) {
        const uint8_t* row = px + (size_t)y * (size_t)stride;
        uint8_t* orow = out + (size_t)y * (size_t)w;
        int vecLimit = (y == h - 1 && !canReadLastAlpha) ? (w - 1) : w;
        int x = 0;
        for (; x + 16 <= vecLimit; x += 16) {
            uint8x16x4_t rgba = vld4q_u8(row + (size_t)x * 4);
            uint8x16_t bits = post_mask_neon_eval(rgba.val[0], rgba.val[1], rgba.val[2], v195, v140, v14);
            vst1q_u8(orow + x, bits);
            count += (int)vaddvq_u8(bits);
        }
        for (; x < w; x++) {
            const uint8_t* p = row + (size_t)x * 4;
            uint8_t like = (uint8_t)post_like(p[0], p[1], p[2]);
            orow[x] = like;
            count += like;
        }
    }
    return count;
}

/* One-time self-check: NEON vs scalar for both strided RGB (3) and strided
 * RGBA (4) on deterministic 66x2 patterns with threshold edges + scalar tail. */
static int neon_self_check(void) {
    static const uint8_t edges[8][3] = {
        {195, 195, 195}, {194, 255, 255}, {140, 140, 140}, {139, 140, 140},
        {140, 154, 140}, {140, 155, 140}, {200, 200, 190}, {255, 255, 255}
    };
    const int w = 66, h = 2;
    const int s3 = w * 3 + 5;
    const int s4 = w * 4 + 12;
    uint8_t pat3[2 * (66 * 3 + 5)];
    uint8_t pat4[2 * (66 * 4 + 12)];
    uint8_t ref[66 * 2], got[66 * 2];
    memset(pat3, 0xFF, sizeof(pat3));
    memset(pat4, 0xFF, sizeof(pat4));
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            int idx = y * w + x;
            uint8_t r = (uint8_t)((idx * 37 + 11) & 0xFF);
            uint8_t g = (uint8_t)((idx * 91 + 7) & 0xFF);
            uint8_t b = (uint8_t)((idx * 53 + 3) & 0xFF);
            if (y == 0 && x < 8) {
                r = edges[x][0]; g = edges[x][1]; b = edges[x][2];
            }
            pat3[y * s3 + x * 3 + 0] = r;
            pat3[y * s3 + x * 3 + 1] = g;
            pat3[y * s3 + x * 3 + 2] = b;
            pat4[y * s4 + x * 4 + 0] = r;
            pat4[y * s4 + x * 4 + 1] = g;
            pat4[y * s4 + x * 4 + 2] = b;
            pat4[y * s4 + x * 4 + 3] = 255;
        }
    }
    int r3 = post_mask_scalar(pat3, w, h, s3, 3, ref);
    int g3 = post_mask_neon_rgb(pat3, w, h, s3, got);
    if (r3 != g3 || memcmp(ref, got, sizeof(ref)) != 0) return 0;

    int r4 = post_mask_scalar(pat4, w, h, s4, 4, ref);
    int g4 = post_mask_neon_rgba(pat4, w, h, s4, 1, got);
    if (r4 != g4 || memcmp(ref, got, sizeof(ref)) != 0) return 0;

    int g4t = post_mask_neon_rgba(pat4, w, h, s4, 0, got);
    if (r4 != g4t || memcmp(ref, got, sizeof(ref)) != 0) return 0;
    return 1;
}

static pthread_once_t g_post_mask_neon_once = PTHREAD_ONCE_INIT;
static int g_post_mask_neon_ok = 0;
static void post_mask_neon_init_once(void) {
    g_post_mask_neon_ok = neon_self_check();
}
#endif /* __aarch64__ */

static int post_mask_dispatch(const uint8_t* px, int w, int h, int stride,
                              int pstride, int canReadLastAlpha, uint8_t* out) {
#ifdef __aarch64__
    if (pstride == 3 || pstride == 4) {
        pthread_once(&g_post_mask_neon_once, post_mask_neon_init_once);
        if (g_post_mask_neon_ok) {
            if (pstride == 4) {
                return post_mask_neon_rgba(px, w, h, stride, canReadLastAlpha, out);
            }
            return post_mask_neon_rgb(px, w, h, stride, out);
        }
    }
#else
    (void)canReadLastAlpha;
#endif
    return post_mask_scalar(px, w, h, stride, pstride, out);
}

/* ================= Full Zero-Alloc C PostPairReader ================= */

typedef struct {
    int x0;
    int x1;
    int top;
    int bot;
} PostRawBar;

typedef struct {
    int x0;
    int x1;
    int top;
    int bot;
    float thickness;
    float cxTop;
    float cxBot;
    float slope;
    float resid;
    float cov;
    float iqr;
} PostMeasuredBar;

#ifndef POST_MASK_NO_JNI
static pthread_mutex_t g_post_pair_mutex = PTHREAD_MUTEX_INITIALIZER;
#endif
static uint8_t g_post_mask[POST_PAIR_MAX_PIXELS];
static int g_colRunTop[POST_PAIR_MAX_W][POST_PAIR_MAX_COL_RUNS];
static int g_colRunBot[POST_PAIR_MAX_W][POST_PAIR_MAX_COL_RUNS];
static int g_colRunCount[POST_PAIR_MAX_W];
static PostRawBar g_rawBars[POST_PAIR_MAX_W];
static PostMeasuredBar g_measuredBars[POST_PAIR_MAX_W];

static void sort_floats(float* a, int n) {
    for (int i = 1; i < n; i++) {
        float key = a[i];
        int j = i - 1;
        while (j >= 0 && a[j] > key) {
            a[j + 1] = a[j];
            j--;
        }
        a[j + 1] = key;
    }
}

static float median_sorted(const float* s, int n) {
    if (n <= 0) return 0.0f;
    return (n & 1) ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) * 0.5f;
}

static float percentile_sorted(const float* s, int n, float p) {
    if (n <= 0) return 0.0f;
    if (n == 1) return s[0];
    float rank = (p / 100.0f) * (float)(n - 1);
    int lo = (int)rank;
    if (lo < 0) lo = 0;
    if (lo > n - 1) lo = n - 1;
    int hi = (lo + 1 < n) ? (lo + 1) : (n - 1);
    float frac = rank - (float)lo;
    return s[lo] + frac * (s[hi] - s[lo]);
}

static void fit_centreline(const int* ys, const float* cs, int n,
                           float* cTop, float* cBot, float* yTop, float* yBot,
                           float* sortBuf) {
    int k = n / 3;
    if (k < 1) k = 1;
    for (int i = 0; i < k; i++) sortBuf[i] = cs[i];
    sort_floats(sortBuf, k);
    *cTop = median_sorted(sortBuf, k);

    for (int i = 0; i < k; i++) sortBuf[i] = cs[n - k + i];
    sort_floats(sortBuf, k);
    *cBot = median_sorted(sortBuf, k);

    int sumTop = 0, sumBot = 0;
    for (int i = 0; i < k; i++) sumTop += ys[i];
    for (int i = n - k; i < n; i++) sumBot += ys[i];
    *yTop = (float)sumTop / (float)k;
    *yBot = (float)sumBot / (float)k;
}

static inline float eval_centre(int y, float cTop, float cBot, float yTop, float yBot) {
    return (yBot > yTop) ? (cTop + (cBot - cTop) * ((float)y - yTop) / (yBot - yTop)) : cTop;
}

static int find_raw_bars(const uint8_t* like, int w, int h) {
    for (int x = 0; x < w; x++) {
        int rc = 0;
        int y = 0;
        while (y < h) {
            if (!like[y * w + x]) { y++; continue; }
            int top = y;
            while (y < h && like[y * w + x]) y++;
            if (y - top >= POST_MIN_RUN && rc < POST_PAIR_MAX_COL_RUNS) {
                g_colRunTop[x][rc] = top;
                g_colRunBot[x][rc] = y - 1;
                rc++;
            }
        }
        g_colRunCount[x] = rc;
    }

    int barCount = 0;
    int x = 0;
    while (x < w) {
        int rc = g_colRunCount[x];
        if (rc == 0) { x++; continue; }
        int bestIdx = 0;
        int bestLen = g_colRunBot[x][0] - g_colRunTop[x][0] + 1;
        for (int i = 1; i < rc; i++) {
            int l = g_colRunBot[x][i] - g_colRunTop[x][i] + 1;
            if (l > bestLen) { bestLen = l; bestIdx = i; }
        }
        int top = g_colRunTop[x][bestIdx];
        int bot = g_colRunBot[x][bestIdx];
        int x1 = x;
        while (x1 + 1 < w && g_colRunCount[x1 + 1] > 0) {
            int nextRc = g_colRunCount[x1 + 1];
            int bestNext = -1;
            int bestOv = 0;
            for (int i = 0; i < nextRc; i++) {
                int t = g_colRunTop[x1 + 1][i];
                int bo = g_colRunBot[x1 + 1][i];
                int hi = bot < bo ? bot : bo;
                int lo = top > t ? top : t;
                int ov = hi - lo + 1;
                if (ov > bestOv) {
                    bestOv = ov;
                    bestNext = i;
                }
            }
            if (bestNext < 0) break;
            int extLen = bot - top + 1;
            int candTop = g_colRunTop[x1 + 1][bestNext];
            int candBot = g_colRunBot[x1 + 1][bestNext];
            int candLen = candBot - candTop + 1;
            int shorter = candLen < extLen ? candLen : extLen;
            if (bestOv < POST_JOIN_OVERLAP_MIN ||
                (float)bestOv < POST_JOIN_OVERLAP_FRAC * (float)shorter) {
                break;
            }
            x1++;
            if (candTop < top) top = candTop;
            if (candBot > bot) bot = candBot;
        }
        g_rawBars[barCount].x0 = x;
        g_rawBars[barCount].x1 = x1;
        g_rawBars[barCount].top = top;
        g_rawBars[barCount].bot = bot;
        barCount++;
        x = x1 + 1;
    }
    return barCount;
}

static int analyse_raw_bar(const uint8_t* like, int w, int h, const PostRawBar* raw, PostMeasuredBar* out) {
    int x0 = raw->x0, x1 = raw->x1, top = raw->top, bot = raw->bot;
    int height = bot - top + 1;
    int allow = (int)ceilf(POST_LEAN_MAX * (float)height);
    if (allow < 4) allow = 4;

    int ys1[POST_PAIR_MAX_H];
    float cs1[POST_PAIR_MAX_H];
    float sortBuf[POST_PAIR_MAX_H];
    int n1 = 0;

    int lo1 = x0 - allow; if (lo1 < 0) lo1 = 0;
    int hi1 = x1 + allow; if (hi1 >= w) hi1 = w - 1;

    for (int y = top; y <= bot; y++) {
        const uint8_t* row = like + (size_t)y * (size_t)w;
        int bestLen = 0;
        float bestC = 0.0f;
        int x = lo1;
        while (x <= hi1) {
            if (!row[x]) { x++; continue; }
            int t = x;
            while (x <= hi1 && row[x]) x++;
            int b = x - 1;
            int len = b - t + 1;
            if (len > bestLen) {
                bestLen = len;
                bestC = (float)t + (float)(b - t) * 0.5f;
            }
        }
        if (bestLen > 0) {
            ys1[n1] = y;
            cs1[n1] = bestC;
            n1++;
        }
    }
    if (n1 == 0) return 0;

    float cTop = 0.0f, cBot = 0.0f, yTop = 0.0f, yBot = 0.0f;
    fit_centreline(ys1, cs1, n1, &cTop, &cBot, &yTop, &yBot, sortBuf);

    int extTop = top;
    int extBot = bot;
    for (int y = top - 1; y >= 0 && top - y <= POST_EXTEND_MAX; y--) {
        float cx = eval_centre(y, cTop, cBot, yTop, yBot);
        int lo = (int)(cx - (float)POST_EXTEND_WINDOW); if (lo < 0) lo = 0;
        int hi = (int)(cx + (float)POST_EXTEND_WINDOW); if (hi >= w) hi = w - 1;
        const uint8_t* row = like + (size_t)y * (size_t)w;
        int foundNear = 0;
        int x = lo;
        while (x <= hi) {
            if (!row[x]) { x++; continue; }
            int t = x;
            while (x <= hi && row[x]) x++;
            int b = x - 1;
            int len = b - t + 1;
            float c = (float)t + (float)(b - t) * 0.5f;
            if (fabsf(c - cx) <= POST_EXTEND_NEAR &&
                len >= POST_EXTEND_THICK_MIN && len <= POST_EXTEND_THICK_MAX) {
                foundNear = 1;
                break;
            }
        }
        if (!foundNear) break;
        extTop = y;
    }
    for (int y = bot + 1; y < h && y - bot <= POST_EXTEND_MAX; y++) {
        float cx = eval_centre(y, cTop, cBot, yTop, yBot);
        int lo = (int)(cx - (float)POST_EXTEND_WINDOW); if (lo < 0) lo = 0;
        int hi = (int)(cx + (float)POST_EXTEND_WINDOW); if (hi >= w) hi = w - 1;
        const uint8_t* row = like + (size_t)y * (size_t)w;
        int foundNear = 0;
        int x = lo;
        while (x <= hi) {
            if (!row[x]) { x++; continue; }
            int t = x;
            while (x <= hi && row[x]) x++;
            int b = x - 1;
            int len = b - t + 1;
            float c = (float)t + (float)(b - t) * 0.5f;
            if (fabsf(c - cx) <= POST_EXTEND_NEAR &&
                len >= POST_EXTEND_THICK_MIN && len <= POST_EXTEND_THICK_MAX) {
                foundNear = 1;
                break;
            }
        }
        if (!foundNear) break;
        extBot = y;
    }

    int height2 = extBot - extTop + 1;
    int allow2 = (int)ceilf(POST_LEAN_MAX * (float)height2);
    if (allow2 < 4) allow2 = 4;
    int lo2 = x0 - allow2; if (lo2 < 0) lo2 = 0;
    int hi2 = x1 + allow2; if (hi2 >= w) hi2 = w - 1;

    int ys2[POST_PAIR_MAX_H];
    float cs2[POST_PAIR_MAX_H];
    float lens2[POST_PAIR_MAX_H];
    int n2 = 0;

    for (int yy = extTop; yy <= extBot; yy++) {
        float cx = eval_centre(yy, cTop, cBot, yTop, yBot);
        const uint8_t* row = like + (size_t)yy * (size_t)w;
        int foundAny = 0;
        float bestDist = 1e9f;
        float bestC = 0.0f;
        int bestLen = 0;
        int x = lo2;
        while (x <= hi2) {
            if (!row[x]) { x++; continue; }
            int t = x;
            while (x <= hi2 && row[x]) x++;
            int b = x - 1;
            float c = (float)t + (float)(b - t) * 0.5f;
            float dist = fabsf(c - cx);
            if (!foundAny || dist < bestDist) {
                foundAny = 1;
                bestDist = dist;
                bestC = c;
                bestLen = b - t + 1;
            }
        }
        if (foundAny && bestDist <= POST_EXTEND_NEAR) {
            ys2[n2] = yy;
            cs2[n2] = bestC;
            lens2[n2] = (float)bestLen;
            n2++;
        }
    }
    if (n2 == 0) return 0;

    float cov = (float)n2 / (float)height2;
    for (int i = 0; i < n2; i++) sortBuf[i] = lens2[i];
    sort_floats(sortBuf, n2);
    float thick = median_sorted(sortBuf, n2);
    float iqr = percentile_sorted(sortBuf, n2, 75.0f) - percentile_sorted(sortBuf, n2, 25.0f);

    float cTop2 = 0.0f, cBot2 = 0.0f, yTop2 = 0.0f, yBot2 = 0.0f;
    fit_centreline(ys2, cs2, n2, &cTop2, &cBot2, &yTop2, &yBot2, sortBuf);
    float slope = fabsf(cBot2 - cTop2) / fmaxf(1.0f, yBot2 - yTop2);
    float resid = 0.0f;
    if (yBot2 > yTop2) {
        for (int i = 0; i < n2; i++) {
            sortBuf[i] = fabsf(cs2[i] - eval_centre(ys2[i], cTop2, cBot2, yTop2, yBot2));
        }
        sort_floats(sortBuf, n2);
        resid = median_sorted(sortBuf, n2);
    }

    out->x0 = x0;
    out->x1 = x1;
    out->top = extTop;
    out->bot = extBot;
    out->thickness = thick;
    out->cxTop = cTop2;
    out->cxBot = cBot2;
    out->slope = slope;
    out->resid = resid;
    out->cov = cov;
    out->iqr = iqr;
    return 1;
}

static int bar_is_strong(const PostMeasuredBar* m) {
    int h = m->bot - m->top + 1;
    return m->thickness >= POST_THICK_NEAR_MIN && m->thickness <= POST_THICK_NEAR_MAX &&
           m->iqr <= POST_IQR_MAX && h >= POST_H_STRONG &&
           m->slope <= POST_LEAN_MAX && m->resid <= POST_RESID_MAX &&
           m->cov >= POST_COVER_MIN;
}

static int bar_is_far(const PostMeasuredBar* m) {
    int h = m->bot - m->top + 1;
    return m->thickness >= POST_THICK_FAR_MIN && m->thickness <= POST_THICK_FAR_MAX &&
           m->iqr <= POST_IQR_MAX && h >= POST_H_FAR &&
           m->slope <= POST_LEAN_MAX && m->resid <= POST_RESID_MAX &&
           m->cov >= POST_COVER_MIN;
}

static int goal_line_persists(const uint8_t* like, int w, int yy, int lCx, int rCx, float span) {
    const uint8_t* row = like + (size_t)yy * (size_t)w;
    int x = 0;
    while (x < w) {
        if (!row[x]) { x++; continue; }
        int tt = x;
        while (x < w && row[x]) x++;
        int bb = x - 1;
        int hi = bb < rCx ? bb : rCx;
        int lo = tt > lCx ? tt : lCx;
        int ov = hi - lo + 1;
        if ((float)ov >= POST_GOAL_LINE_PERSIST_FRAC * span) return 1;
    }
    return 0;
}

static int goal_line_ok(const uint8_t* like, int w, int h,
                        const PostMeasuredBar* l, const PostMeasuredBar* r) {
    float span = r->cxBot - l->cxBot;
    if (span < POST_MIN_SPAN) return 0;
    int base = l->bot > r->bot ? l->bot : r->bot;
    int yEnd = base + POST_GOAL_LINE_WINDOW;
    if (yEnd > h) yEnd = h;
    int lCx = (int)l->cxBot;
    int rCx = (int)r->cxBot;

    for (int y = base; y < yEnd; y++) {
        const uint8_t* row = like + (size_t)y * (size_t)w;
        int x = 0;
        while (x < w) {
            if (!row[x]) { x++; continue; }
            int t = x;
            while (x < w && row[x]) x++;
            int b = x - 1;
            if ((float)t <= l->cxBot && (float)b >= r->cxBot &&
                (float)(b - t + 1) >= POST_GOAL_LINE_COVER_FRAC * span) {
                int topY = y;
                while (topY - 1 >= 0 && goal_line_persists(like, w, topY - 1, lCx, rCx, span)) topY--;
                int botY = y;
                while (botY + 1 < h && goal_line_persists(like, w, botY + 1, lCx, rCx, span)) botY++;
                if (botY - topY + 1 <= POST_GOAL_LINE_MAX_THICK) return 1;
            }
        }
    }
    return 0;
}

/* Full C PostPairReader core (caller holds g_post_pair_mutex).
 * Returns 1 if pair found (writes 16 floats to out16), 0 if no pair. */
static int post_pair_read_core(const uint8_t* px, int w, int h, int stride,
                               int pstride, int canReadLastAlpha, float* out16) {
    int postCount = post_mask_dispatch(px, w, h, stride, pstride, canReadLastAlpha, g_post_mask);
    out16[15] = (float)postCount;
    if (postCount < POST_MIN_RUN * 2) return 0;

    int rawCount = find_raw_bars(g_post_mask, w, h);
    int measuredCount = 0;
    for (int i = 0; i < rawCount; i++) {
        if (analyse_raw_bar(g_post_mask, w, h, &g_rawBars[i], &g_measuredBars[measuredCount])) {
            measuredCount++;
        }
    }
    if (measuredCount < 2) return 0;

    for (int pass = 0; pass < 2; pass++) {
        float conf = (pass == 0) ? 0.9f : 0.65f;
        int poolIdx[POST_PAIR_MAX_W];
        int poolCount = 0;
        for (int i = 0; i < measuredCount; i++) {
            int ok = (pass == 0) ? bar_is_strong(&g_measuredBars[i]) : bar_is_far(&g_measuredBars[i]);
            if (ok) poolIdx[poolCount++] = i;
        }
        int bestL = -1, bestR = -1;
        int bestTall = -1;
        float bestSpan = -1.0f;
        int bestHeight = -1;
        for (int i = 0; i < poolCount; i++) {
            for (int j = i + 1; j < poolCount; j++) {
                const PostMeasuredBar* l = &g_measuredBars[poolIdx[i]];
                const PostMeasuredBar* r = &g_measuredBars[poolIdx[j]];
                float span = r->cxBot - l->cxBot;
                if (span < POST_MIN_SPAN || span > POST_MAX_SPAN) continue;
                int anchor = (l->bot >= h - POST_ANCHOR_BOTTOM_MARGIN &&
                              r->bot >= h - POST_ANCHOR_BOTTOM_MARGIN) ||
                             goal_line_ok(g_post_mask, w, h, l, r);
                if (!anchor) continue;
                int lh = l->bot - l->top + 1;
                int rh = r->bot - r->top + 1;
                int bothTall = (lh >= POST_H_BOTH_TALL && rh >= POST_H_BOTH_TALL) ? 1 : 0;
                int heightSum = lh + rh;
                int better = (bothTall > bestTall) ||
                             (bothTall == bestTall && span > bestSpan) ||
                             (bothTall == bestTall && span == bestSpan && heightSum > bestHeight);
                if (better) {
                    bestTall = bothTall;
                    bestSpan = span;
                    bestHeight = heightSum;
                    bestL = poolIdx[i];
                    bestR = poolIdx[j];
                }
            }
        }
        if (bestL >= 0 && bestR >= 0) {
            const PostMeasuredBar* l = &g_measuredBars[bestL];
            const PostMeasuredBar* r = &g_measuredBars[bestR];
            out16[0] = (float)l->x0;
            out16[1] = (float)l->x1;
            out16[2] = (float)l->top;
            out16[3] = (float)l->bot;
            out16[4] = l->thickness;
            out16[5] = l->cxTop;
            out16[6] = l->cxBot;
            out16[7] = (float)r->x0;
            out16[8] = (float)r->x1;
            out16[9] = (float)r->top;
            out16[10] = (float)r->bot;
            out16[11] = r->thickness;
            out16[12] = r->cxTop;
            out16[13] = r->cxBot;
            out16[14] = conf;
            return 1;
        }
    }
    return 0;
}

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

    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    jlong required = (jlong)(height - 1) * (jlong)rowStride +
                     (jlong)(width - 1) * (jlong)pixelStride + 3;
    if (capacity < 0) return -2;
    if (capacity < required) return -4;

    if ((*env)->GetArrayLength(env, outMask) < width * height) return -5;

    jboolean* out = (*env)->GetBooleanArrayElements(env, outMask, NULL);
    if (!out) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return -5;
    }

    int canReadLastAlpha = (pixelStride == 4) &&
        (capacity >= (jlong)(height - 1) * (jlong)rowStride + (jlong)width * 4);
    int count = post_mask_dispatch(px, width, height, rowStride, pixelStride,
                                   canReadLastAlpha, (uint8_t*)out);

    (*env)->ReleaseBooleanArrayElements(env, outMask, out, 0);
    return count;
}

/* Full zero-alloc native PostPairReader (steps 1..3 in one JNI call).
 * Returns: 1 = pair found (written to outResult[0..15]), 0 = no pair, <0 = error. */
JNIEXPORT jint JNICALL
Java_com_assistant_NativeBridge_nativePostPairRead(
    JNIEnv* env,
    jclass clazz,
    jobject buffer,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jfloatArray outResult
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativePostPairRead");
#endif

    (void)clazz;

    if (buffer == NULL || outResult == NULL) return -1;
    if (width <= 0 || height <= 0 || width > POST_PAIR_MAX_W || height > POST_PAIR_MAX_H ||
        pixelStride < 3 || (jlong)rowStride < (jlong)width * (jlong)pixelStride ||
        (jlong)width * (jlong)height > POST_PAIR_MAX_PIXELS) {
        return -3;
    }

    uint8_t* px = (uint8_t*)(*env)->GetDirectBufferAddress(env, buffer);
    if (!px) return -2;

    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    jlong required = (jlong)(height - 1) * (jlong)rowStride +
                     (jlong)(width - 1) * (jlong)pixelStride + 3;
    if (capacity < 0) return -2;
    if (capacity < required) return -4;

    if ((*env)->GetArrayLength(env, outResult) < 16) return -5;

    int canReadLastAlpha = (pixelStride == 4) &&
        (capacity >= (jlong)(height - 1) * (jlong)rowStride + (jlong)width * 4);

    float localOut[16];
    memset(localOut, 0, sizeof(localOut));

    pthread_mutex_lock(&g_post_pair_mutex);
    int found = post_pair_read_core(px, width, height, rowStride, pixelStride,
                                    canReadLastAlpha, localOut);
    pthread_mutex_unlock(&g_post_pair_mutex);

    (*env)->SetFloatArrayRegion(env, outResult, 0, 16, localOut);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return -5;
    }
    return found;
}
#endif /* POST_MASK_NO_JNI */

/* Host test main: executes scalar mask + full post_pair_read_core on a corpus.
 * Built with:
 *   gcc -O2 -Wall -Wextra -Werror -DPOST_MASK_TEST_MAIN -DPOST_MASK_NO_JNI native_post_mask.c -lm -lpthread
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
    {
        /* Synthetic RGBA posts anchored at bottom (640x288, padded rowStride). */
        int w = 640, h = 288, stride = w * 4 + 16;
        uint8_t* px = (uint8_t*)calloc((size_t)stride * h, 1);
        for (int y = 20; y < 287; y++) {
            for (int x = 70; x < 88; x++) {
                px[y * stride + x * 4 + 0] = 250;
                px[y * stride + x * 4 + 1] = 250;
                px[y * stride + x * 4 + 2] = 250;
                px[y * stride + x * 4 + 3] = 255;
            }
            for (int x = 570; x < 588; x++) {
                px[y * stride + x * 4 + 0] = 245;
                px[y * stride + x * 4 + 1] = 248;
                px[y * stride + x * 4 + 2] = 242;
                px[y * stride + x * 4 + 3] = 255;
            }
        }
        check_frame(px, w, h, stride, 4, "synthetic-posts-rgba");
        float out[16];
        cases++;
        int found = post_pair_read_core(px, w, h, stride, 4, 1, out);
        if (found != 1 || fabsf(out[14] - 0.9f) > 0.001f || out[0] != 70.0f || out[7] != 570.0f) {
            fprintf(stderr, "POST_PAIR FAIL bottom-anchored: found=%d conf=%.2f lx0=%.1f rx0=%.1f\n",
                    found, out[14], out[0], out[7]);
            failures++;
        }
        free(px);
    }
    {
        /* Synthetic goal-line-anchored pair (ends at y=220 with thin 2-row goal line). */
        int w = 640, h = 288, stride = w * 4;
        uint8_t* px = (uint8_t*)calloc((size_t)stride * h, 1);
        for (int y = 60; y <= 220; y++) {
            for (int x = 120; x < 136; x++) {
                px[y * stride + x * 4 + 0] = 240;
                px[y * stride + x * 4 + 1] = 240;
                px[y * stride + x * 4 + 2] = 240;
            }
            for (int x = 420; x < 436; x++) {
                px[y * stride + x * 4 + 0] = 240;
                px[y * stride + x * 4 + 1] = 240;
                px[y * stride + x * 4 + 2] = 240;
            }
        }
        for (int y = 221; y <= 222; y++) {
            for (int x = 115; x <= 440; x++) {
                px[y * stride + x * 4 + 0] = 235;
                px[y * stride + x * 4 + 1] = 235;
                px[y * stride + x * 4 + 2] = 235;
            }
        }
        float out[16];
        cases++;
        int found = post_pair_read_core(px, w, h, stride, 4, 1, out);
        if (found != 1 || fabsf(out[14] - 0.9f) > 0.001f) {
            fprintf(stderr, "POST_PAIR FAIL goal-line-anchored: found=%d conf=%.2f\n", found, out[14]);
            failures++;
        }
        /* Thick banner (20 rows) must NOT pass goal-line anchor. */
        for (int y = 221; y <= 240; y++) {
            for (int x = 115; x <= 440; x++) {
                px[y * stride + x * 4 + 0] = 235;
                px[y * stride + x * 4 + 1] = 235;
                px[y * stride + x * 4 + 2] = 235;
            }
        }
        cases++;
        int rejected = post_pair_read_core(px, w, h, stride, 4, 1, out);
        if (rejected != 0) {
            fprintf(stderr, "POST_PAIR FAIL thick-banner not rejected: found=%d\n", rejected);
            failures++;
        }
        free(px);
    }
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
