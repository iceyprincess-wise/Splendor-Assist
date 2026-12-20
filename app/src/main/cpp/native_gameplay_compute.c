#include "native_breadcrumb.h"
#include <jni.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

#include <stdint.h>
#include <math.h>

static inline float splendor_coerce_in(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeBallRetentionShieldCompute(
    JNIEnv *env,
    jclass clazz,
    jboolean hasBall,
    jboolean trusted,
    jfloat confidence,
    jfloat ballX,
    jfloat ballY,
    jint viableLaneCount,
    jfloat passTargetX,
    jfloat passTargetY,
    jint zonesLeftTheirs,
    jint zonesMidTheirs,
    jint zonesRightTheirs,
    jfloat defenderDensity,
    jint laneCount,
    jfloat frameWidth,
    jfloat frameHeight,
    jfloatArray resultBuffer
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeBallRetentionShieldCompute");
#endif

    (void)clazz;

    if (!resultBuffer || (*env)->GetArrayLength(env, resultBuffer) < 5) return;

    jfloat *res = (*env)->GetPrimitiveArrayCritical(env, resultBuffer, NULL);
    if (!res) return;

    if (!hasBall || !trusted || !isfinite(confidence) || confidence <= 0.0f ||
        !isfinite(ballX) || !isfinite(ballY) || !isfinite(passTargetX) || !isfinite(passTargetY) ||
        !isfinite(defenderDensity) || !isfinite(frameWidth) || !isfinite(frameHeight)) {
        res[0] = 0.0f; res[1] = 0.0f; res[2] = 0.0f; res[3] = 0.0f; res[4] = 0.0f;
        (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
        return;
    }

    float shieldX, shieldY;
    /* SPLENDOR_BALL_RETENTION_REAL_TELEMETRY_V1 - the frame dimensions are now
       supplied by the caller. The previous hard-coded 1650x720 landscape pitch
       was mixed with capture-space ballX/ballY (e.g. 288x640), so the zone
       branch produced a shield X on the wrong scale and every retention target
       was clamped to the capture edge. */
    const float SCREEN_W = (frameWidth > 1.0f) ? frameWidth : 1650.0f;
    const float SCREEN_H = (frameHeight > 1.0f) ? frameHeight : 720.0f;

    if (viableLaneCount > 0 && (passTargetX > 0.0f || passTargetY > 0.0f)) {
        shieldX = splendor_coerce_in(ballX + (passTargetX - ballX) * 0.60f, 0.0f, SCREEN_W);
        shieldY = splendor_coerce_in(ballY + (passTargetY - ballY) * 0.60f, 0.0f, SCREEN_H);
    } else {
        float ll = (float)zonesLeftTheirs;
        float ml = (float)zonesMidTheirs;
        float rl = (float)zonesRightTheirs;
        float mn = ll < ml ? (ll < rl ? ll : rl) : (ml < rl ? ml : rl);
        
        if (ll == mn) shieldX = SCREEN_W * 0.15f;
        else if (rl == mn) shieldX = SCREEN_W * 0.85f;
        else shieldX = SCREEN_W * 0.50f;
        
        float stepY = fminf(20.0f, SCREEN_H * 0.04f);
        shieldY = splendor_coerce_in(ballY - stepY, 0.0f, SCREEN_H);
    }

    float authority;
    if (defenderDensity > 0.65f) authority = 1.0f;
    else if (defenderDensity > 0.50f) authority = 0.90f;
    else authority = 0.80f;

    float risk;
    if (laneCount > 0) {
        risk = 1.0f - ((float)viableLaneCount / (float)laneCount);
    } else {
        risk = defenderDensity;
    }

    res[0] = 1.0f;
    res[1] = shieldX;
    res[2] = shieldY;
    res[3] = authority;
    res[4] = splendor_coerce_in(risk, 0.0f, 1.0f);

    (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
}


JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeInstantInterceptCompute(
    JNIEnv *env,
    jclass clazz,
    jboolean hasBall,
    jboolean trusted,
    jfloat confidence,
    jboolean ownerHasOwner,
    jfloat ownerX,
    jfloat ownerY,
    jfloat ownerVx,
    jfloat ownerVy,
    jboolean ownerIsUserTeam,
    jfloat ballX,
    jfloat ballY,
    jfloat screenW,
    jfloat screenH,
    jfloatArray resultBuffer
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeInstantInterceptCompute");
#endif

    (void)clazz;

    if (!resultBuffer || (*env)->GetArrayLength(env, resultBuffer) < 5) return;

    jfloat *res = (*env)->GetPrimitiveArrayCritical(env, resultBuffer, NULL);
    if (!res) return;

    if (hasBall || !trusted || !isfinite(confidence) || confidence <= 0.0f ||
        !isfinite(ownerX) || !isfinite(ownerY) || !isfinite(ownerVx) || !isfinite(ownerVy) ||
        !isfinite(ballX) || !isfinite(ballY) || !isfinite(screenW) || !isfinite(screenH)) {
        res[0] = 0.0f; res[1] = 0.0f; res[2] = 0.0f; res[3] = 0.0f; res[4] = 0.0f;
        (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
        return;
    }

    if (!ownerHasOwner || ownerIsUserTeam) {
        if (ballX <= 0.0f && ballY <= 0.0f) {
            res[0] = 0.0f; res[1] = 0.0f; res[2] = 0.0f; res[3] = 0.0f; res[4] = 0.0f;
        } else {
            res[0] = 1.0f;
            res[1] = ballX;
            res[2] = ballY;
            res[3] = 1.0f;
            res[4] = 0.0f;
        }
        (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
        return;
    }

    const float LOOK_AHEAD_FRAMES = 2.0f;
    /* No68-I-D20: screen size is passed by the caller now. It used to be
     * guessed from the coordinate magnitude (>320 -> 1650x720 else 288x640),
     * which is wrong on any capture size other than those two. */
    float SCREEN_W = screenW > 0.0f ? screenW : 1650.0f;
    float SCREEN_H = screenH > 0.0f ? screenH : 720.0f;

    float px = ownerX + (ownerVx * LOOK_AHEAD_FRAMES);
    if (px < 0.0f) px = 0.0f; else if (px > SCREEN_W) px = SCREEN_W;
    
    float py = ownerY + (ownerVy * LOOK_AHEAD_FRAMES);
    if (py < 0.0f) py = 0.0f; else if (py > SCREEN_H) py = SCREEN_H;

    float dx = px - ballX;
    float dy = py - ballY;
    float dist = sqrtf(dx * dx + dy * dy);

    res[0] = 1.0f;
    res[1] = px;
    res[2] = py;
    res[3] = 1.0f;
    res[4] = dist;

    (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
}


JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeBuildUpPressCompute(
    JNIEnv *env,
    jclass clazz,
    jboolean hasBall,
    jboolean trusted,
    jfloat confidence,
    jboolean ownerHasOwner,
    jfloat ownerX,
    jfloat ownerY,
    jboolean ownerIsUserTeam,
    jfloat ballX,
    jfloat ballY,
    jfloat screenW,
    jfloat screenH,
    jfloatArray resultBuffer
) {
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeBuildUpPressCompute");
#endif

    (void)clazz;

    if (!resultBuffer || (*env)->GetArrayLength(env, resultBuffer) < 4) return;

    jfloat *res = (*env)->GetPrimitiveArrayCritical(env, resultBuffer, NULL);
    if (!res) return;

    if (hasBall || !trusted || !isfinite(confidence) || confidence <= 0.0f ||
        !isfinite(ownerX) || !isfinite(ownerY) || !isfinite(ballX) || !isfinite(ballY) ||
        !isfinite(screenW) || !isfinite(screenH)) {
        res[0] = 0.0f; res[1] = 0.0f; res[2] = 0.0f; res[3] = 0.0f;
        (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
        return;
    }

    if (!ownerHasOwner || ownerIsUserTeam) {
        if (ballX <= 0.0f && ballY <= 0.0f) {
            res[0] = 0.0f; res[1] = 0.0f; res[2] = 0.0f; res[3] = 0.0f;
        } else {
            res[0] = 1.0f;
            res[1] = ballX;
            res[2] = ballY;
            res[3] = 1.0f;
        }
        (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
        return;
    }

    /* No68-I-D20: screen size is passed by the caller now. It used to be
     * hardcoded 1650x720 (the fallback size, not the live 288x640 capture),
     * so the clamp below could never bind live — and would be wrong on any
     * other capture size. */
    float SCREEN_W = screenW > 0.0f ? screenW : 1650.0f;
    float SCREEN_H = screenH > 0.0f ? screenH : 720.0f;

    float px = ownerX;
    if (px < 0.0f) px = 0.0f; else if (px > SCREEN_W) px = SCREEN_W;
    
    float py = ownerY;
    if (py < 0.0f) py = 0.0f; else if (py > SCREEN_H) py = SCREEN_H;

    res[0] = 1.0f;
    res[1] = px;
    res[2] = py;
    res[3] = 1.0f;

    (*env)->ReleasePrimitiveArrayCritical(env, resultBuffer, res, 0);
}
