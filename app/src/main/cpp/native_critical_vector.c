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
Java_com_assistant_NativeBridge_nativeCriticalScoringVector(
        JNIEnv* env, jobject thiz,
        jfloat strikerX, jfloat strikerY,
        jfloat gkX, jfloat gkY,
        jfloat goalLeftPostX, jfloat goalLeftPostY,
        jfloat goalRightPostX, jfloat goalRightPostY,
        jfloat controlOriginX, jfloat controlOriginY, jfloat controlRadius,
        jfloat aimY,
        jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 2)) return;
    const jfloat contract_values[] = {strikerX, strikerY, gkX, gkY, goalLeftPostX, goalLeftPostY, goalRightPostX, goalRightPostY, controlOriginX, controlOriginY, controlRadius, aimY};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeCriticalScoringVector");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float gkDistToLeft = hypotf(goalLeftPostX - gkX, goalLeftPostY - gkY);
    float gkDistToRight = hypotf(goalRightPostX - gkX, goalRightPostY - gkY);

    // BRANCHLESS TARGET SELECTION — Q-C3-1 (F01/F02/F03).
    // F01: bias flipped to the FAR post (was: gkDistToRight - gkDistToLeft,
    // which targeted the NEAR post in both cases). The old 0.01f blend gain
    // is superseded by the hard-pick step below, per the delegated design.
    // F02: hard pick of the farther corner — a saturated branchless step, so
    // the pick is 0 or 1 and the target is one inset corner or the other,
    // never the midpoint (a centred keeper + a blend aims at the keeper's
    // body). Tie -> left (deterministic): at tie the difference is 0, so
    // leftBias = coerce(1 + 0) = 1 -> left post. Keeper near the left post
    // (diff < 0) -> leftBias 0 -> right post (far); keeper near the right
    // post (diff > 0) -> leftBias 1 -> left post (far).
    // NOTE: the pick rule here MUST stay identical to ShotTargetMath.kt's
    // farCornerTarget (farther post, tie -> left, same 35 X-insets, same
    // aimY) — the Kotlin side computes the radius to the aim point this
    // targets, so if the two ever disagree the native lands off-target.
    float leftBias = branchless_coerce(1.0f + (gkDistToLeft - gkDistToRight) * 1000.0f, 0.0f, 1.0f);
    float rightBias = 1.0f - leftBias;

    float mouthSpan = fabsf(goalRightPostX - goalLeftPostX);
    float postInset = (mouthSpan > 0.0f) ? fminf(35.0f, mouthSpan * 0.45f) : 35.0f;
    float targetPostX = (goalLeftPostX + postInset) * leftBias + (goalRightPostX - postInset) * rightBias;
    // Shot core fix: the aim height is the caller's aimY (ShotTypeEngine
    // via the Kotlin side — POWER/FINESSE low, CHIP high), NOT the
    // diagonal corner's Y. The old corner Y (left = goalTopY + 15) is the
    // high corner that sent shots at the bar. The pick (leftBias /
    // rightBias — farther post, tie -> left) is unchanged and identical
    // to ShotTargetMath.kt's farCornerTarget; only the height moved.
    float targetPostY = aimY;

    float firingAngle = atan2f(targetPostY - strikerY, targetPostX - strikerX);

    r[0] = controlOriginX + (cosf(firingAngle) * controlRadius);
    r[1] = controlOriginY + (sinf(firingAngle) * controlRadius);

    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeCriticalTrueTargetPass(
        JNIEnv* env, jobject thiz,
        jfloat passButtonX, jfloat passButtonY,
        jfloat activeStrikerX, jfloat activeStrikerY,
        jfloat strikerVx, jfloat strikerVy,
        jboolean isLoftedContext,
        jfloat screenWidth, jfloat screenHeight,
        jfloatArray outBuffer) {
    if (!splendor_array(env, outBuffer, 2)) return;
    // 6a: finite-input contract (Task-5 class), mirroring
    // nativeCriticalScoringVector above. passButtonX/Y and
    // isLoftedContext are accepted but intentionally unused by the math
    // (the target is the striker's velocity lead point, not the button);
    // they stay in the signature because the JNI + Kotlin declarations
    // carry them — removing them would break the ABI for no behaviour
    // gain. Only the FINITE inputs are validated here.
    const jfloat contract_values[] = {passButtonX, passButtonY, activeStrikerX, activeStrikerY, strikerVx, strikerVy, screenWidth, screenHeight};
    if (!splendor_finite(env, contract_values, sizeof(contract_values)/sizeof(contract_values[0]))) return;

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeCriticalTrueTargetPass");
#endif

    jfloat* r = (*env)->GetPrimitiveArrayCritical(env, outBuffer, NULL);
    if (!r) return;

    float velocityMagnitude = hypotf(strikerVx, strikerVy);

    // BRANCHLESS LEAD SCALING: Smoothly transitions from 11.0 frames (0.55s at
    // 20fps processed rate) down to 4.0 frames (0.20s) as striker speed rises.
    // Previously 180 - velFactor*162 produced [18, 180] and fminf(..., 11.0f)
    // pinned every input to constant 11.0f.
    float velFactor = branchless_coerce(velocityMagnitude * 0.25f, 0.0f, 1.0f);
    float normalizedLead = 11.0f - (velFactor * 7.0f);

    float destX = activeStrikerX + (strikerVx * normalizedLead);
    float destY = activeStrikerY + (strikerVy * normalizedLead);

    // Proportional boundary margins so 640x288 capture retains full pitch height
    // (the old fixed 100px margin collapsed a 288px capture to an 88px strip).
    float marginX = (screenWidth > 0.0f) ? fminf(100.0f, screenWidth * 0.08f) : 0.0f;
    float marginY = (screenHeight > 0.0f) ? fminf(100.0f, screenHeight * 0.08f) : 0.0f;
    float safeW = (screenWidth > 2.0f * marginX) ? (screenWidth - marginX) : (screenWidth * 0.5f);
    float safeH = (screenHeight > 2.0f * marginY) ? (screenHeight - marginY) : (screenHeight * 0.5f);

    r[0] = branchless_coerce(destX, marginX, safeW);
    r[1] = branchless_coerce(destY, marginY, safeH);

    (*env)->ReleasePrimitiveArrayCritical(env, outBuffer, r, 0);
}
