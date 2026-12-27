#include "native_breadcrumb.h"
#include "native_contract.h"
#include <jni.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

#include <math.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846f
#endif

/* Noise floor for reliable movement-derived heading proxy: 15.0 px/s (15^2 = 225). */
#define MIN_FACING_SPEED_SQ 225.0f

static inline float fast_atan2f(float y, float x) {
    if (x == 0.0f && y == 0.0f) return 0.0f;
    float abs_y = fabsf(y);
    float abs_x = fabsf(x);
    float min_val = (abs_x < abs_y) ? abs_x : abs_y;
    float max_val = (abs_x > abs_y) ? abs_x : abs_y;
    if (max_val == 0.0f) return 0.0f;
    
    float r = min_val / max_val;
    float r2 = r * r;
    float angle = (((-0.04649647f * r2 + 0.15931422f) * r2 - 0.32762281f) * r2 + 0.9998660f) * r;
    
    if (abs_y > abs_x) angle = (M_PI / 2.0f) - angle;
    if (x < 0.0f) angle = M_PI - angle;
    if (y < 0.0f) angle = -angle;
    return angle;
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeKickingPostureImpl(
        JNIEnv* env, jclass clazz,
        jfloat carrierX, jfloat carrierY,
        jfloat carrierVx, jfloat carrierVy,
        jfloat targetX, jfloat targetY,
        jfloat pitchWidth, jfloat pitchHeight,
        jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 4)) return;
    const jfloat contract_values[] = {carrierX, carrierY, carrierVx, carrierVy, targetX, targetY, pitchWidth, pitchHeight};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeKickingPostureImpl");
#endif


    jfloat* result = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!result) return;

    float dx = targetX - carrierX;
    float dy = targetY - carrierY;
    
    float targetAngleRad = fast_atan2f(dy, dx);
    float vMagSq = carrierVx * carrierVx + carrierVy * carrierVy;
    float facingAngleRad = (vMagSq >= MIN_FACING_SPEED_SQ) ? fast_atan2f(carrierVy, carrierVx) : targetAngleRad;

    float diffRad = targetAngleRad - facingAngleRad;
    
    float q = floorf((diffRad + M_PI) * (1.0f / (2.0f * M_PI)));
    diffRad = diffRad - q * (2.0f * M_PI);

    float absDiffDeg = fabsf(diffRad) * 57.29578f;
    
    float balanceScore = 1.0f - ((absDiffDeg - 45.0f) > 0.0f ? (absDiffDeg - 45.0f) : 0.0f) * 0.007407407f;
    balanceScore = (balanceScore < 0.0f) ? 0.0f : ((balanceScore > 1.0f) ? 1.0f : balanceScore);

    float correctedX = targetX;
    float correctedY = targetY;
    float requiresAdjustTouch = 0.0f;

    if (absDiffDeg > 60.0f) {
        float ramp = (absDiffDeg - 60.0f) / 50.0f;
        if (ramp > 1.0f) ramp = 1.0f;
        float maxCorrectionRad = 0.4363323f;
        float appliedCorrectionRad = maxCorrectionRad * ramp;
        float sign = (diffRad > 0.0f) ? 1.0f : -1.0f;
        float correctedAngleRad = targetAngleRad - (sign * appliedCorrectionRad);
        
        float dMagSq = dx * dx + dy * dy;
        float dist = (dMagSq > 0.0f) ? sqrtf(dMagSq) : 0.0f;
        
        correctedX = carrierX + cosf(correctedAngleRad) * dist;
        correctedY = carrierY + sinf(correctedAngleRad) * dist;
        
        if (pitchWidth > 0.0f) {
            correctedX = (correctedX < 0.0f) ? 0.0f : ((correctedX > pitchWidth) ? pitchWidth : correctedX);
        }
        if (pitchHeight > 0.0f) {
            correctedY = (correctedY < 0.0f) ? 0.0f : ((correctedY > pitchHeight) ? pitchHeight : correctedY);
        }
        
        if (absDiffDeg > 110.0f) {
            requiresAdjustTouch = 1.0f;
        }
    }

    result[0] = correctedX;
    result[1] = correctedY;
    result[2] = balanceScore;
    result[3] = requiresAdjustTouch;

    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, result, 0);
}
