#include "native_breadcrumb.h"
#include <jni.h>
#include <string.h>

#include <stdint.h>
#include <math.h>
#include <pthread.h>

#define MAX_PIXELS 1048576
#define MAX_ROW_WIDTH 4096
#define MAX_LABELS 49152

/* Rolling 2-row buffers + per-label stats replace the old 12.76 MB full-frame
 * g_labels/g_kinds/200k-label static .bss footprint (~2.1 MB total: >10.5 MB
 * permanent RSS saved on 4 GB Redmi 15C HyperOS 4) and eliminate Pass 2's
 * full-frame RGBA memory re-read. */
static int g_parent[MAX_LABELS];
static int g_minX[MAX_LABELS];
static int g_minY[MAX_LABELS];
static int g_maxX[MAX_LABELS];
static int g_maxY[MAX_LABELS];
static int g_count[MAX_LABELS];
static int g_sumR[MAX_LABELS];
static int g_sumG[MAX_LABELS];
static int g_sumB[MAX_LABELS];
static int g_rowLabels[2][MAX_ROW_WIDTH];
static unsigned char g_rowKinds[2][MAX_ROW_WIDTH];

/* Matches JerseyColorSegmentation.kt (6a rules) identically:
 *  2 = USER (Dortmund yellow shirt OR Coke light-blue shorts)
 *  4 = GOALKEEPER (green-dominant)
 *  3 = OPPONENT (saturated blue)
 *  1 = luminance-gated fallback (ball/lines/bright kits)
 * The stale pre-6a red->2 rule is removed. */
static inline int foreground_kind(int r, int g, int b) {
    if (r > 140 && g > 100 && b < 90 && r > g && g > b) return 2;
    if (b > 140 && b > r + 20 && b > g + 15 && g > 100) return 2;
    if (g > 160 && g > r + 60 && g > b + 60) return 4;
    if (b > 140 && b > r + 50 && b > g + 50) return 3;
    return 1;
}
static int g_temp_blobs[10000 * 8]; // Static temp buffer for JNI copy decoupling

static pthread_mutex_t g_vision_mutex = PTHREAD_MUTEX_INITIALIZER;

static inline int find_root(int i) {
    int root = i;
    while (g_parent[root] != root) {
        root = g_parent[root];
    }
    int curr = i;
    while (curr != root) {
        int next = g_parent[curr];
        g_parent[curr] = root;
        curr = next;
    }
    return root;
}

static inline void union_labels(int a, int b) {
    int rootA = find_root(a);
    int rootB = find_root(b);
    if (rootA != rootB) {
        if (rootA < rootB) {
            g_parent[rootB] = rootA;
        } else {
            g_parent[rootA] = rootB;
        }
    }
}

/* Return codes (batch 5, Task 5 C-side gap — mirrors the
 * nativePreprocessFrame table in native_vision_preprocessor.c, No68-H-D59):
 *   >= 0  success: number of blobs written to outputBlobs
 *   -1  null byteBuffer / outputBlobs
 *   -2  byteBuffer is not a direct buffer (no address)
 *   -3  bad geometry (non-positive width/height, width > MAX_ROW_WIDTH,
 *       pixelStride < 3, rowStride < width*pixelStride,
 *       width*height > MAX_PIXELS, or threshold not in [0, 1])
 *   -4  direct buffer capacity smaller than the bytes the geometry needs
 *   -5  bad output array (GetArrayLength/8 <= 0, i.e. no room for a blob)
 */
JNIEXPORT jint JNICALL
Java_com_assistant_NativeBridge_nativeExtractBlobs(
    JNIEnv *env,
    jclass clazz,
    jobject byteBuffer,
    jint width,
    jint height,
    jint rowStride,
    jint pixelStride,
    jfloat threshold,
    jintArray outputBlobs
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeExtractBlobs");
#endif

    (void)clazz;

    // Defensive input validation (distinct codes, see the table above).
    if (byteBuffer == NULL || outputBlobs == NULL) {
        return -1;
    }
    if (width <= 0 || height <= 0 || width > MAX_ROW_WIDTH || pixelStride < 3 ||
        (jlong)rowStride < (jlong)width * (jlong)pixelStride ||
        (jlong)width * (jlong)height > MAX_PIXELS || !isfinite(threshold) ||
        threshold < 0.0f || threshold > 1.0f) {
        return -3;
    }

    uint8_t* pixels = (uint8_t*) (*env)->GetDirectBufferAddress(env, byteBuffer);
    if (!pixels) return -2;

    // FIX 1: Validate direct buffer capacity to prevent SIGSEGV OOB read
    jlong capacity = (*env)->GetDirectBufferCapacity(env, byteBuffer);
    jlong requiredBytes = (jlong)(height - 1) * (jlong)rowStride + (jlong)(width - 1) * (jlong)pixelStride + 3;
    if (capacity < 0) return -2;
    if (capacity < requiredBytes) return -4;

    int maxBlobs = (*env)->GetArrayLength(env, outputBlobs) / 8;
    if (maxBlobs <= 0) return -5;
    if (maxBlobs > 10000) maxBlobs = 10000;

    // FIX 2: Lock mutex and compute OUTSIDE JNI critical section
    pthread_mutex_lock(&g_vision_mutex);

    int thresholdInt = (int)(threshold * 255.0f);
    int nextLabel = 1;

    if ((jlong)width * (jlong)height > MAX_PIXELS || width > MAX_ROW_WIDTH) {
        pthread_mutex_unlock(&g_vision_mutex);
        return -3;
    }

    // Adaptive pitch-grass exclusion (active ONLY on full match frames >= 64x64
    // where >= 20% of the playable pitch region is green grass; small/synthetic
    // test buffers run the exact original rule unchanged).
    int isPitchFrame = 0;
    int grassR = 0, grassG = 0, grassB = 0, grassLum = 120;
    if (width >= 64 && height >= 64) {
        int gx0 = width / 10;
        int gx1 = width - gx0;
        int gy0 = (height * 18) / 100;
        int gy1 = (height * 82) / 100;
        int stepX = (gx1 - gx0) / 8;
        int stepY = (gy1 - gy0) / 8;
        if (stepX < 1) stepX = 1;
        if (stepY < 1) stepY = 1;
        int totalSamples = 0, grassSamples = 0;
        int sumGR = 0, sumGG = 0, sumGB = 0;
        for (int sy = gy0; sy < gy1; sy += stepY) {
            const uint8_t* srow = pixels + (size_t)sy * (size_t)rowStride;
            for (int sx = gx0; sx < gx1; sx += stepX) {
                const uint8_t* sp = srow + (size_t)sx * (size_t)pixelStride;
                int sr = sp[0], sg = sp[1], sb = sp[2];
                totalSamples++;
                if (sg > sr + 8 && sg > sb + 12 && sg >= 70 && sg <= 200 && sr >= 30 && sr <= 160 && sb >= 15 && sb <= 130) {
                    sumGR += sr; sumGG += sg; sumGB += sb;
                    grassSamples++;
                }
            }
        }
        if (totalSamples > 0 && grassSamples * 5 >= totalSamples && grassSamples >= 8) {
            isPitchFrame = 1;
            grassR = sumGR / grassSamples;
            grassG = sumGG / grassSamples;
            grassB = sumGB / grassSamples;
            grassLum = (grassR * 13933 + grassG * 46871 + grassB * 4732) >> 16;
        }
    }
    const int grassSum = (grassR + grassG + grassB > 0) ? (grassR + grassG + grassB) : 1;
    const int pitchBandTop = height / 7;
    const int pitchBandBot = (height * 7) / 8;
    const int darkKitMaxLum = (grassLum > 42) ? (grassLum - 32) : 10;

    // Pass 1: Assign labels (8-connectivity) using 2 rolling rows and
    // accumulate per-label bbox/count/RGB sums directly in L1 cache.
    for (int y = 0; y < height; y++) {
        const uint8_t* row = pixels + (size_t)y * (size_t)rowStride;
        int* curLabels = g_rowLabels[y & 1];
        int* prevLabels = g_rowLabels[(y - 1) & 1];
        unsigned char* curKinds = g_rowKinds[y & 1];
        unsigned char* prevKinds = g_rowKinds[(y - 1) & 1];
        const int inPitchBand = isPitchFrame && y >= pitchBandTop && y <= pitchBandBot;

        for (int x = 0; x < width; x++) {
            const uint8_t* p = row + (size_t)x * (size_t)pixelStride;
            int r = p[0];
            int g = p[1];
            int b = p[2];

            int lum = (r * 13933 + g * 46871 + b * 4732) >> 16;
            int kind = foreground_kind(r, g, b);
            int isForeground = 0;

            if (isPitchFrame) {
                int dr = r - grassR; if (dr < 0) dr = -dr;
                int dg = g - grassG; if (dg < 0) dg = -dg;
                int db = b - grassB; if (db < 0) db = -db;
                int sum = r + g + b;
                int gChromaDiff = g * grassSum - grassG * sum;
                if (gChromaDiff < 0) gChromaDiff = -gChromaDiff;
                int bChromaDiff = b * grassSum - grassB * sum;
                if (bChromaDiff < 0) bChromaDiff = -bChromaDiff;
                int isChromaGrass = (g > r + 8 && g > b + 12 && sum >= 60 &&
                    lum >= (grassLum >> 1) && lum <= (grassLum + 55) &&
                    gChromaDiff * 20 <= grassSum * sum &&
                    bChromaDiff * 20 <= grassSum * sum);
                int isPitchGrass = (g > r + 6 && g > b + 8 && dr <= 28 && dg <= 30 && db <= 28) || isChromaGrass;
                if (isPitchGrass && kind != 4) {
                    kind = 0;
                    isForeground = 0;
                } else if (kind != 1) {
                    isForeground = 1;
                } else if (lum >= thresholdInt) {
                    isForeground = 1;
                } else if (inPitchBand && lum <= darkKitMaxLum && lum >= 8 && !(g > r + 6 && g > b + 8)) {
                    // Dark/black/navy kits inside the playable pitch band (not grass shadow).
                    kind = 5;
                    isForeground = 1;
                } else if (inPitchBand && (r - g > 38 || r - b > 48)) {
                    // Red/maroon/orange kits inside the playable pitch band.
                    kind = 6;
                    isForeground = 1;
                }
            } else {
                isForeground = (kind != 1 || lum >= thresholdInt);
            }

            curKinds[x] = (unsigned char)kind;

            if (isForeground) {
                int label = 0;
                int leftLabel = 0, topLabel = 0, topLeftLabel = 0, topRightLabel = 0;

                if (x > 0 && curKinds[x - 1] == kind) leftLabel = curLabels[x - 1];
                if (y > 0) {
                    if (prevKinds[x] == kind) topLabel = prevLabels[x];
                    if (x > 0 && prevKinds[x - 1] == kind) topLeftLabel = prevLabels[x - 1];
                    if (x < width - 1 && prevKinds[x + 1] == kind) topRightLabel = prevLabels[x + 1];
                }

                int minLabel = 0;
                if (leftLabel > 0 && (minLabel == 0 || leftLabel < minLabel)) minLabel = leftLabel;
                if (topLabel > 0 && (minLabel == 0 || topLabel < minLabel)) minLabel = topLabel;
                if (topLeftLabel > 0 && (minLabel == 0 || topLeftLabel < minLabel)) minLabel = topLeftLabel;
                if (topRightLabel > 0 && (minLabel == 0 || topRightLabel < minLabel)) minLabel = topRightLabel;

                if (minLabel == 0) {
                    if (nextLabel < MAX_LABELS) {
                        label = nextLabel++;
                        g_parent[label] = label;
                        g_minX[label] = x; g_maxX[label] = x;
                        g_minY[label] = y; g_maxY[label] = y;
                        g_count[label] = 1;
                        g_sumR[label] = r; g_sumG[label] = g; g_sumB[label] = b;
                    }
                } else {
                    label = minLabel;
                    if (leftLabel > 0 && leftLabel != minLabel) union_labels(leftLabel, minLabel);
                    if (topLabel > 0 && topLabel != minLabel) union_labels(topLabel, minLabel);
                    if (topLeftLabel > 0 && topLeftLabel != minLabel) union_labels(topLeftLabel, minLabel);
                    if (topRightLabel > 0 && topRightLabel != minLabel) union_labels(topRightLabel, minLabel);
                    if (x < g_minX[label]) g_minX[label] = x;
                    if (x > g_maxX[label]) g_maxX[label] = x;
                    if (y < g_minY[label]) g_minY[label] = y;
                    if (y > g_maxY[label]) g_maxY[label] = y;
                    g_count[label]++;
                    g_sumR[label] += r;
                    g_sumG[label] += g;
                    g_sumB[label] += b;
                }
                curLabels[x] = label;
            } else {
                curLabels[x] = 0;
            }
        }
    }

    // Pass 2: Merge non-root labels into their canonical roots in O(nextLabel)
    // (zero full-frame pixel re-read).
    for (int i = 1; i < nextLabel; i++) {
        int root = find_root(i);
        if (root != i && g_count[i] > 0) {
            if (g_minX[i] < g_minX[root]) g_minX[root] = g_minX[i];
            if (g_maxX[i] > g_maxX[root]) g_maxX[root] = g_maxX[i];
            if (g_minY[i] < g_minY[root]) g_minY[root] = g_minY[i];
            if (g_maxY[i] > g_maxY[root]) g_maxY[root] = g_maxY[i];
            g_count[root] += g_count[i];
            g_sumR[root] += g_sumR[i];
            g_sumG[root] += g_sumG[i];
            g_sumB[root] += g_sumB[i];
            g_count[i] = 0;
        }
    }

    // Pass 3: Extract unique roots to local temp buffer
    int blobCount = 0;

    for (int i = 1; i < nextLabel; i++) {
        if (g_parent[i] == i && g_count[i] > 0) {
            if (blobCount < maxBlobs) {
                int offset = blobCount * 8;
                g_temp_blobs[offset + 0] = g_minX[i];
                g_temp_blobs[offset + 1] = g_minY[i];
                g_temp_blobs[offset + 2] = g_maxX[i];
                g_temp_blobs[offset + 3] = g_maxY[i];
                g_temp_blobs[offset + 4] = g_count[i];
                g_temp_blobs[offset + 5] = g_sumR[i];
                g_temp_blobs[offset + 6] = g_sumG[i];
                g_temp_blobs[offset + 7] = g_sumB[i];
                blobCount++;
            } else {
                break;
            }
        }
    }

    // Copy without pinning ART GC via GetPrimitiveArrayCritical.
    int ok = 1;
    if (blobCount > 0) {
        (*env)->SetIntArrayRegion(env, outputBlobs, 0, blobCount * 8, g_temp_blobs);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            ok = 0;
        }
    }
    pthread_mutex_unlock(&g_vision_mutex);
    return ok ? blobCount : -1;
}
