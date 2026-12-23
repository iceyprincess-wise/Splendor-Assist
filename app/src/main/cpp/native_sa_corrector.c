#include "native_breadcrumb.h"
#include "native_contract.h"
#include <jni.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

#include <math.h>
#include <stdint.h>

static inline float branchless_coerce(float value, float min_val, float max_val) {
    float r = value;
    r = 0.5f * (r + min_val + fabsf(r - min_val));
    r = 0.5f * (r + max_val - fabsf(max_val - r));
    return r;
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeSACorrectPass(
        JNIEnv* env, jobject thiz,
        jfloat ballX, jfloat ballY, jfloat intendedX, jfloat intendedY,
        jfloat receiverVx, jfloat receiverVy, jfloat nearestOppX, jfloat nearestOppY,
        jfloat pressure, jfloat screenW, jfloat screenH, jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 3)) return;
    const jfloat contract_values[] = {ballX, ballY, intendedX, intendedY, receiverVx, receiverVy, nearestOppX, nearestOppY, pressure, screenW, screenH};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeSACorrectPass");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float dx = intendedX - ballX;
    float dy = intendedY - ballY;
    float distSq = dx * dx + dy * dy;
    float dist = (distSq > 0.0f) ? sqrtf(distSq) : 0.0f;

    float widthScale = (screenW > 1.0f) ? (screenW / 1600.0f) : 1.0f;
    float travelS = branchless_coerce((dist / fmaxf(1.0f, 800.0f * widthScale)) + 0.16f, 0.0f, 0.55f);
    // Receiver velocity is px/frame at ~20 fps processed capture rate (not 60 fps).
    float predX = intendedX + receiverVx * 20.0f * travelS;
    float predY = intendedY + receiverVy * 20.0f * travelS;

    float saDx = nearestOppX - intendedX;
    float saDy = nearestOppY - intendedY;
    float saDistSq = saDx * saDx + saDy * saDy;
    float saDist = (saDistSq > 0.0f) ? sqrtf(saDistSq) : 0.0f;

    float maxEvade = (screenW > 1.0f) ? fminf(120.0f, fmaxf(24.0f, screenW * 0.075f)) : 120.0f;
    float minEvade = maxEvade * 0.33f;
    float evadeMag = branchless_coerce(maxEvade - saDist * 0.5f, minEvade, maxEvade);
    float evadeX = (saDist > 1e-4f) ? (-saDx / saDist * evadeMag) : 0.0f;
    float evadeY = (saDist > 1e-4f) ? (-saDy / saDist * evadeMag) : 0.0f;

    r[0] = branchless_coerce(predX + evadeX, 0.0f, screenW);
    r[1] = branchless_coerce(predY + evadeY, 0.0f, screenH);
    r[2] = branchless_coerce(0.55f + pressure * 0.45f, 0.0f, 1.0f);
    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeSACorrectShot(
        JNIEnv* env, jobject thiz,
        jfloat ballX, jfloat ballY, jfloat glX, jfloat grX, jfloat gtY, jfloat gbY,
        jfloat gkX, jboolean gkVis, jboolean goalDet, jfloat screenW, jfloat screenH, jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 4)) return;
    const jfloat contract_values[] = {ballX, ballY, glX, grX, gtY, gbY, gkX, screenW, screenH};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeSACorrectShot");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float minX = glX <= grX ? glX : grX; float maxX = glX <= grX ? grX : glX;
    float minY = gtY <= gbY ? gtY : gbY; float maxY = gtY <= gbY ? gbY : gtY;

    float goalDetMask = (float)goalDet;
    float goalCX = goalDetMask * ((minX + maxX) * 0.5f) + (1.0f - goalDetMask) * screenW;
    float goalCY = goalDetMask * ((minY + maxY) * 0.5f) + (1.0f - goalDetMask) * ballY;

    float dx = ballX - goalCX; float dy = ballY - goalCY;
    float distSq = dx * dx + dy * dy;
    float dist = (distSq > 0.0f) ? sqrtf(distSq) : 0.0f;

    float gkVisMask = (float)gkVis;
    float gkActiveMask = goalDetMask * gkVisMask;

    float halfW = fmaxf(1.0f, (maxX - minX) * 0.5f);
    float awayRightMask = branchless_coerce(0.5f + 0.5f * ((goalCX - gkX) / halfW), 0.0f, 1.0f);
    float awayLeftMask = 1.0f - awayRightMask;

    float openXRight = goalCX + (maxX - goalCX) * 0.75f;
    float openXLeft = goalCX - (goalCX - minX) * 0.75f;

    float gkOffsetX = openXRight * awayRightMask + openXLeft * awayLeftMask;
    float openX = goalCX * (1.0f - gkActiveMask) + gkOffsetX * gkActiveMask;

    openX = branchless_coerce(openX, minX, maxX);
    openX = branchless_coerce(openX, 0.0f, screenW);
    goalCY = branchless_coerce(goalCY, 0.0f, screenH);

    float maxShotDist = (screenW > 1.0f) ? (screenW * 0.65f) : 725.0f;
    float proximity = branchless_coerce(1.0f - (dist / maxShotDist), 0.0f, 1.0f);

    r[0] = openX;
    r[1] = goalCY;
    r[2] = branchless_coerce(0.70f + proximity * 0.30f, 0.0f, 1.0f);
    r[3] = goalDetMask;

    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeSACorrectCross(
        JNIEnv* env, jobject thiz,
        jfloat ballX, jfloat ballY, jfloat rx, jfloat ry, jfloat rvx, jfloat rvy,
        jfloat gcx, jfloat gcy, jfloat laneScore, jfloat screenW, jfloat screenH, jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 4)) return;
    const jfloat contract_values[] = {ballX, ballY, rx, ry, rvx, rvy, gcx, gcy, laneScore, screenW, screenH};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeSACorrectCross");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float dx = rx - ballX; float dy = ry - ballY;
    float distSq = dx * dx + dy * dy;
    float dist = (distSq > 0.0f) ? sqrtf(distSq) : 0.0f;

    float widthScale = (screenW > 1.0f) ? (screenW / 1600.0f) : 1.0f;
    float travelS = branchless_coerce((dist / fmaxf(1.0f, 700.0f * widthScale)) + 0.06f, 0.0f, 0.55f);
    float predX = rx + rvx * 20.0f * travelS;
    float predY = ry + rvy * 20.0f * travelS;

    float dpdx = predX - gcx; float dpdy = predY - gcy;
    float distPredSq = dpdx * dpdx + dpdy * dpdy;
    float distPredToGoal = (distPredSq > 0.0f) ? sqrtf(distPredSq) : 0.0f;

    float closeDist = (screenW > 1.0f) ? fminf(220.0f, fmaxf(48.0f, screenW * 0.14f)) : 220.0f;
    float closeMask = branchless_coerce((closeDist - distPredToGoal) / fmaxf(1.0f, closeDist * 0.5f), 0.0f, 1.0f);
    float penOffset = (screenW > 1.0f) ? fminf(160.0f, fmaxf(32.0f, screenW * 0.10f)) : 160.0f;
    float penX = (gcx >= screenW * 0.5f)
        ? branchless_coerce(gcx - penOffset, 0.0f, screenW)
        : branchless_coerce(gcx + penOffset, 0.0f, screenW);

    float targetX = predX * closeMask + (predX * 0.55f + penX * 0.45f) * (1.0f - closeMask);
    float targetY = predY * closeMask + (predY * 0.55f + gcy * 0.45f) * (1.0f - closeMask);

    targetX = branchless_coerce(targetX, 0.0f, screenW);
    targetY = branchless_coerce(targetY, 0.0f, screenH);

    float maxCrossDist = (screenW > 1.0f) ? (screenW * 0.85f) : 900.0f;
    float distFactor = branchless_coerce(1.0f - (dist / maxCrossDist), 0.0f, 1.0f);
    float laneFactor = branchless_coerce(laneScore * 10.0f, 0.0f, 1.0f);

    r[0] = targetX;
    r[1] = targetY;
    r[2] = branchless_coerce(laneFactor * 0.75f + distFactor * 0.25f, 0.0f, 1.0f);
    r[3] = 1.0f;

    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeSACorrectKeeper(
        JNIEnv* env, jobject thiz,
        jfloat ballX, jfloat ballY, jfloat glX, jfloat grX, jfloat gtY, jfloat gbY,
        jfloat screenW, jfloat screenH, jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 3)) return;
    const jfloat contract_values[] = {ballX, ballY, glX, grX, gtY, gbY, screenW, screenH};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeSACorrectKeeper");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float minY = gtY <= gbY ? gtY : gbY; float maxY = gtY <= gbY ? gbY : gtY;
    float goalMidY = (minY > 0.0f && maxY > minY) ? (minY + maxY) * 0.5f : ballY;
    float gl = glX <= grX ? glX : grX; float gr = glX <= grX ? grX : glX;

    float interceptX = branchless_coerce(ballX, fmaxf(gl, 0.0f), fminf(gr, screenW));

    r[0] = interceptX;
    r[1] = goalMidY;
    r[2] = 0.0f; /* No keeper-correction confidence is measured here: this function is pure geometry (clamp + goal mid-Y). Callers must use the goal detector's real confidence instead of this slot. */
    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}
