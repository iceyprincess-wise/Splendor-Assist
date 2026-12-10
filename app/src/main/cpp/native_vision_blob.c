#include "native_breadcrumb.h"
#include <jni.h>
#include <string.h>

#include <stdint.h>
#include <math.h>
#include <pthread.h>

#define MAX_PIXELS 1048576
#define MAX_LABELS 200000

static int g_parent[MAX_LABELS];
static int g_minX[MAX_LABELS];
static int g_minY[MAX_LABELS];
static int g_maxX[MAX_LABELS];
static int g_maxY[MAX_LABELS];
static int g_count[MAX_LABELS];
static int g_sumR[MAX_LABELS];
static int g_sumG[MAX_LABELS];
static int g_sumB[MAX_LABELS];
static int g_labels[MAX_PIXELS];
static unsigned char g_kinds[MAX_PIXELS];

static inline int foreground_kind(int r, int g, int b) {
    if (r > 140 && r > g+50 && r > b+50) return 2;
    if (b > 140 && b > r+50 && b > g+50) return 3;
    if (g > 160 && g > r+60 && g > b+60) return 4;
    return 1;
}
static int g_temp_blobs[10000 * 8]; // Static temp buffer for critical section decoupling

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
 * nativePreprocessFrame table in native_vision_preprocessor.c, No68-H-D59;
 * previously every failure returned -1, so the Kotlin caller
 * (VisionPreprocessor.process, which logs blobCount= on failure onset)
 * could not tell the causes apart):
 *   >= 0  success: number of blobs written to outputBlobs
 *   -1  null byteBuffer / outputBlobs
 *   -2  byteBuffer is not a direct buffer (no address)
 *   -3  bad geometry (non-positive width/height, pixelStride < 3,
 *       rowStride < width*pixelStride, width*height > MAX_PIXELS,
 *       or threshold not in [0, 1])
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
    if (width <= 0 || height <= 0 || pixelStride < 3 || (jlong)rowStride < (jlong)width * pixelStride ||
        (jlong)width * height > MAX_PIXELS || !isfinite(threshold) || threshold < 0.0f || threshold > 1.0f) {
        return -3;
    }

    uint8_t* pixels = (uint8_t*) (*env)->GetDirectBufferAddress(env, byteBuffer);
    if (!pixels) return -2;

    // FIX 1: Validate direct buffer capacity to prevent SIGSEGV OOB read
    jlong capacity = (*env)->GetDirectBufferCapacity(env, byteBuffer);
    jlong requiredBytes = (jlong)(height - 1) * rowStride + (jlong)(width - 1) * pixelStride + 3;
    /* NATIVE-HARDEN (Dec 10 crash round): GetDirectBufferCapacity returns
     * -1 for a non-direct/invalidated buffer; the old
     * `capacity >= 0 && capacity < required` guard bypassed the -4 check
     * exactly then. Match native_shot_scan.c: -2 for < 0, -4 for short. */
    if (capacity < 0) return -2;
    if (capacity < requiredBytes) return -4;

    int maxBlobs = (*env)->GetArrayLength(env, outputBlobs) / 8;
    if (maxBlobs <= 0) return -5;
    if (maxBlobs > 10000) maxBlobs = 10000;

    // FIX 2: Lock mutex and compute OUTSIDE JNI critical section
    pthread_mutex_lock(&g_vision_mutex);

    int thresholdInt = (int)(threshold * 255.0f);
    int nextLabel = 1;

    // Belt-and-braces re-check of the geometry validated above (same -3);
    // unreachable while the first check stands, kept so a future edit to
    // the first check cannot silently admit an oversize frame past the
    // mutex into the fixed-size label tables.
    if (width * height > MAX_PIXELS) {
        pthread_mutex_unlock(&g_vision_mutex);
        return -3;
    }

    // Pass 1: Assign labels (8-connectivity)
    for (int y = 0; y < height; y++) {
        const uint8_t* row = pixels + y * rowStride;
        for (int x = 0; x < width; x++) {
            const uint8_t* p = row + x * pixelStride;
            int r = p[0];
            int g = p[1];
            int b = p[2];
            
            int lum = (r * 13933 + g * 46871 + b * 4732) >> 16;
            int idx = y * width + x;
            
            const int kind = foreground_kind(r, g, b);
            g_kinds[idx] = (unsigned char)kind;
            if (kind != 1 || lum >= thresholdInt) {
                int label = 0;
                int leftLabel = 0, topLabel = 0, topLeftLabel = 0, topRightLabel = 0;
                
                if (x > 0 && g_kinds[idx - 1] == kind) leftLabel = g_labels[idx - 1];
                if (y > 0 && g_kinds[idx - width] == kind) topLabel = g_labels[idx - width];
                if (x > 0 && y > 0 && g_kinds[idx - width - 1] == kind) topLeftLabel = g_labels[idx - width - 1];
                if (x < width - 1 && y > 0 && g_kinds[idx - width + 1] == kind) topRightLabel = g_labels[idx - width + 1];
                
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
                        g_count[label] = 0;
                        g_sumR[label] = 0; g_sumG[label] = 0; g_sumB[label] = 0;
                    }
                } else {
                    label = minLabel;
                    if (leftLabel > 0 && leftLabel != minLabel) union_labels(leftLabel, minLabel);
                    if (topLabel > 0 && topLabel != minLabel) union_labels(topLabel, minLabel);
                    if (topLeftLabel > 0 && topLeftLabel != minLabel) union_labels(topLeftLabel, minLabel);
                    if (topRightLabel > 0 && topRightLabel != minLabel) union_labels(topRightLabel, minLabel);
                }
                g_labels[idx] = label;
            } else {
                g_labels[idx] = 0;
            }
        }
    }
    
    // Pass 2: Flatten and aggregate
    for (int y = 0; y < height; y++) {
        const uint8_t* row = pixels + y * rowStride;
        for (int x = 0; x < width; x++) {
            int idx = y * width + x;
            int label = g_labels[idx];
            if (label != 0) {
                int root = find_root(label);
                if (x < g_minX[root]) g_minX[root] = x;
                if (x > g_maxX[root]) g_maxX[root] = x;
                if (y < g_minY[root]) g_minY[root] = y;
                if (y > g_maxY[root]) g_maxY[root] = y;
                g_count[root]++;
                
                const uint8_t* p = row + x * pixelStride;
                g_sumR[root] += p[0];
                g_sumG[root] += p[1];
                g_sumB[root] += p[2];
            }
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
    
    // Keep the temporary output protected until its JNI copy completes.
    jint* out = (*env)->GetPrimitiveArrayCritical(env, outputBlobs, NULL);
    if (out) {
        memcpy(out, g_temp_blobs, blobCount * 8 * sizeof(jint));
        (*env)->ReleasePrimitiveArrayCritical(env, outputBlobs, out, 0);
    } else if ((*env)->ExceptionCheck(env)) {
        /* NATIVE-HARDEN (Dec 10 crash round): a NULL critical-section
         * pointer leaves a pending JNI exception (e.g. OOM); clear it so
         * the -1 return below is what the Kotlin caller sees, matching
         * native_shot_scan.c. */
        (*env)->ExceptionClear(env);
    }
    pthread_mutex_unlock(&g_vision_mutex);
    return out ? blobCount : -1;
}
