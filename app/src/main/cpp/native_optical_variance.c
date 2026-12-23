#include "native_breadcrumb.h"
#include <jni.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

#include <stdint.h>
#include <math.h>

#ifdef __aarch64__
#include <arm_neon.h>
#endif

#define FRAME_SAME_MAX_RECTS 64

JNIEXPORT jfloat JNICALL
Java_com_assistant_NativeBridge_nativeComputeOpticalVariance(
        JNIEnv* env, jobject thiz,
        jobject currentBuffer, jobject previousBuffer,
        jint width, jint height, jint stride,
        jint roiX, jint roiY, jint roiW, jint roiH) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeComputeOpticalVariance");
#endif
    (void)thiz;

    if (!env || !currentBuffer || !previousBuffer || width <= 0 || height <= 0 || stride <= 0 ||
        (int64_t)stride < (int64_t)width * 4 || roiW <= 0 || roiH <= 0) return 0.0f;
    int64_t required = (int64_t)(height - 1) * stride + (int64_t)width * 4;
    if ((*env)->GetDirectBufferCapacity(env, currentBuffer) < required ||
        (*env)->GetDirectBufferCapacity(env, previousBuffer) < required) return 0.0f;
    uint8_t* curr = (uint8_t*)(*env)->GetDirectBufferAddress(env, currentBuffer);
    uint8_t* prev = (uint8_t*)(*env)->GetDirectBufferAddress(env, previousBuffer);
    if (!curr || !prev) return 0.0f;

    uint64_t sad = 0;
    uint64_t pixels = 0;

    int x0 = roiX < 0 ? 0 : roiX;
    int y0 = roiY < 0 ? 0 : roiY;
    int64_t right = (int64_t)roiX + roiW;
    int x1 = right > width ? width : (right < 0 ? 0 : (int)right);
    int64_t bottom = (int64_t)roiY + roiH;
    int y1 = bottom > height ? height : (bottom < 0 ? 0 : (int)bottom);

#ifdef __aarch64__
    static const uint8_t rgbMaskBytes[16] = {
        0xFF, 0xFF, 0xFF, 0x00, 0xFF, 0xFF, 0xFF, 0x00,
        0xFF, 0xFF, 0xFF, 0x00, 0xFF, 0xFF, 0xFF, 0x00
    };
    const uint8x16_t rgbMask = vld1q_u8(rgbMaskBytes);
#endif

    for (int y = y0; y < y1; y += 4) {
        const uint8_t* cRow = curr + (size_t)y * (size_t)stride;
        const uint8_t* pRow = prev + (size_t)y * (size_t)stride;
        int x = x0;
#ifdef __aarch64__
        uint32_t cPack[4];
        uint32_t pPack[4];
        for (; x + 12 < x1; x += 16) {
            memcpy(&cPack[0], cRow + (size_t)x * 4, 4);
            memcpy(&cPack[1], cRow + (size_t)(x + 4) * 4, 4);
            memcpy(&cPack[2], cRow + (size_t)(x + 8) * 4, 4);
            memcpy(&cPack[3], cRow + (size_t)(x + 12) * 4, 4);
            memcpy(&pPack[0], pRow + (size_t)x * 4, 4);
            memcpy(&pPack[1], pRow + (size_t)(x + 4) * 4, 4);
            memcpy(&pPack[2], pRow + (size_t)(x + 8) * 4, 4);
            memcpy(&pPack[3], pRow + (size_t)(x + 12) * 4, 4);
            uint8x16_t vc = vld1q_u8((const uint8_t*)cPack);
            uint8x16_t vp = vld1q_u8((const uint8_t*)pPack);
            uint8x16_t diff = vandq_u8(vabdq_u8(vc, vp), rgbMask);
            sad += (uint64_t)vaddlvq_u8(diff);
            pixels += 12;
        }
#endif
        for (; x < x1; x += 4) {
            size_t idx = (size_t)x * 4;
            int diffR = (int)cRow[idx] - (int)pRow[idx];
            int diffG = (int)cRow[idx + 1] - (int)pRow[idx + 1];
            int diffB = (int)cRow[idx + 2] - (int)pRow[idx + 2];
            sad += (uint64_t)((diffR < 0 ? -diffR : diffR) +
                              (diffG < 0 ? -diffG : diffG) +
                              (diffB < 0 ? -diffB : diffB));
            pixels += 3;
        }
    }

    if (pixels == 0) return 0.0f;
    float variance = (float)sad / ((float)pixels * 255.0f);
    return variance > 1.0f ? 1.0f : variance;
}

static inline int point_in_rects(int x, int y, const int* rects, int rectCount) {
    for (int i = 0; i < rectCount; i++) {
        const int* r = rects + i * 4;
        if (x >= r[0] && x < r[2] && y >= r[1] && y < r[3]) return 1;
    }
    return 0;
}

/* Native C/NEON frame deduplication replacing Kotlin's per-pixel CaptureContent.same()
 * loop in OverlayService. Compares RGB bytes (ignoring alpha), skipping pixels inside
 * capture-space self-mask ignore rectangles [left, top, right, bottom].
 *
 * Returns:
 *   1   frames are visibly identical outside ignoreRects
 *   0   frames differ on at least one non-ignored pixel
 *  -1   null buffer
 *  -2   buffer is not direct
 *  -3   invalid geometry or rectCount > FRAME_SAME_MAX_RECTS
 *  -4   buffer capacity smaller than geometry requires
 *  -5   ignoreRects shorter than rectCount * 4
 */
JNIEXPORT jint JNICALL
Java_com_assistant_NativeBridge_nativeFrameSame(
        JNIEnv* env, jclass clazz,
        jobject bufA, jobject bufB,
        jint width, jint height, jint rowStride, jint pixelStride,
        jintArray ignoreRects, jint rectCount) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeFrameSame");
#endif
    (void)clazz;

    if (!env || bufA == NULL || bufB == NULL) return -1;
    if (width <= 0 || height <= 0 || pixelStride < 3 ||
        (jlong)rowStride < (jlong)width * (jlong)pixelStride ||
        rectCount < 0 || rectCount > FRAME_SAME_MAX_RECTS) {
        return -3;
    }

    const uint8_t* a = (const uint8_t*)(*env)->GetDirectBufferAddress(env, bufA);
    const uint8_t* b = (const uint8_t*)(*env)->GetDirectBufferAddress(env, bufB);
    if (!a || !b) return -2;

    jlong capA = (*env)->GetDirectBufferCapacity(env, bufA);
    jlong capB = (*env)->GetDirectBufferCapacity(env, bufB);
    jlong required = (jlong)(height - 1) * (jlong)rowStride +
                     (jlong)(width - 1) * (jlong)pixelStride + 3;
    if (capA < 0 || capB < 0) return -2;
    if (capA < required || capB < required) return -4;

    int rects[FRAME_SAME_MAX_RECTS * 4];
    int nRects = 0;
    if (rectCount > 0) {
        if (ignoreRects == NULL || (*env)->GetArrayLength(env, ignoreRects) < rectCount * 4) {
            return -5;
        }
        (*env)->GetIntArrayRegion(env, ignoreRects, 0, rectCount * 4, rects);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return -5;
        }
        nRects = rectCount;
    }

    /* Pass 1: 4x subsampled early-exit scan (finds moving frames ~4x faster). */
    for (int y = 0; y < height; y++) {
        const uint8_t* ra = a + (size_t)y * (size_t)rowStride;
        const uint8_t* rb = b + (size_t)y * (size_t)rowStride;
        for (int x = 0; x < width; x += 4) {
            size_t off = (size_t)x * (size_t)pixelStride;
            if (ra[off] != rb[off] || ra[off + 1] != rb[off + 1] || ra[off + 2] != rb[off + 2]) {
                if (!point_in_rects(x, y, rects, nRects)) return 0;
            }
        }
    }

    /* Pass 2: Full scan on suspected duplicate. */
#ifdef __aarch64__
    int canReadFullLastAlpha = (pixelStride == 4) &&
        (capA >= (jlong)(height - 1) * (jlong)rowStride + (jlong)width * 4) &&
        (capB >= (jlong)(height - 1) * (jlong)rowStride + (jlong)width * 4);
    if (pixelStride == 4) {
        static const uint8_t rgbMaskBytes[16] = {
            0xFF, 0xFF, 0xFF, 0x00, 0xFF, 0xFF, 0xFF, 0x00,
            0xFF, 0xFF, 0xFF, 0x00, 0xFF, 0xFF, 0xFF, 0x00
        };
        const uint8x16_t rgbMask = vld1q_u8(rgbMaskBytes);
        for (int y = 0; y < height; y++) {
            const uint8_t* ra = a + (size_t)y * (size_t)rowStride;
            const uint8_t* rb = b + (size_t)y * (size_t)rowStride;
            int vecLimit = (y == height - 1 && !canReadFullLastAlpha) ? (width - 1) : width;
            int x = 0;
            for (; x + 4 <= vecLimit; x += 4) {
                uint8x16_t va = vld1q_u8(ra + (size_t)x * 4);
                uint8x16_t vb = vld1q_u8(rb + (size_t)x * 4);
                uint8x16_t diff = vandq_u8(veorq_u8(va, vb), rgbMask);
                if (vmaxvq_u8(diff) != 0) {
                    for (int k = 0; k < 4; k++) {
                        int px = x + k;
                        size_t off = (size_t)px * 4;
                        if (ra[off] != rb[off] || ra[off + 1] != rb[off + 1] || ra[off + 2] != rb[off + 2]) {
                            if (!point_in_rects(px, y, rects, nRects)) return 0;
                        }
                    }
                }
            }
            for (; x < width; x++) {
                size_t off = (size_t)x * 4;
                if (ra[off] != rb[off] || ra[off + 1] != rb[off + 1] || ra[off + 2] != rb[off + 2]) {
                    if (!point_in_rects(x, y, rects, nRects)) return 0;
                }
            }
        }
        return 1;
    }
#endif

    for (int y = 0; y < height; y++) {
        const uint8_t* ra = a + (size_t)y * (size_t)rowStride;
        const uint8_t* rb = b + (size_t)y * (size_t)rowStride;
        for (int x = 0; x < width; x++) {
            if ((x & 3) == 0) continue;
            size_t off = (size_t)x * (size_t)pixelStride;
            if (ra[off] != rb[off] || ra[off + 1] != rb[off + 1] || ra[off + 2] != rb[off + 2]) {
                if (!point_in_rects(x, y, rects, nRects)) return 0;
            }
        }
    }
    return 1;
}
