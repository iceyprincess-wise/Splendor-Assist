#include "native_breadcrumb.h"
#include "native_contract.h"
#include <jni.h>
#include <math.h>
#include <stdint.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846f
#endif

#define RAD_TO_DEG 57.2957795f
#define DEG_TO_RAD 0.0174532925f

/* SPLENDOR_AGILITY_UNITS_V5 - 30 FPS Lead Predictive Kinematics
 *
 * outBuffer layout (10 floats, unchanged ABI vs V4):
 *   [0] stabilityBoost        (1.5 .. 15.0)  - Body balance & physical hold weight
 *   [1] controlRetentionBoost (0.0 .. 1.0)   - Tight touch stick dampening
 *   [2] turnAssist            (0.0 .. 1.0)   - Finesse dribble micro-turn gain
 *   [3] shieldAngle           (0.0 .. 360.0) - Predictive back-to-defender angle
 *   [4] shieldDuration        (45.0 .. 160.0)- Hold duration in milliseconds
 *   [5] shieldActive          (0.0 or 1.0)   - Aggressive engagement state
 *   [6] escapeAngle           (0.0 .. 360.0) - Tangential burst-dribble exit vector
 *   [7] burstIntensity        (0.0 .. 1.0)   - Knock-on / sprint exit urgency
 *   [8] threatLevel           (0.0 .. 1.0)   - Combined proximity + closing speed threat
 *   [9] predictedDist         (0.0 .. far)   - Closest projected isotropic distance in [0, leadTime]
 *
 * V5 UPGRADES (calibrated for 30 fps capture + 30 fps eFootball, Redmi 15C):
 * 1. Isotropic perspective preservation: infers caller's Y-perspective stretch
 *    (e.g. 1.6f from AgilityObservation, 1.0f from unstretched callers) from
 *    (opponentDistance, dx0, dy0) so predictedDist stays in isotropic pitch
 *    units instead of silently dropping the stretch on vertical matchups.
 * 2. Time-of-Closest-Approach (TCA) kinematics: evaluates predictedDist at
 *    clamp(tca, 0, leadTimeSec) so imminent collisions are never missed when
 *    a fast tackler crosses past the carrier within leadTimeSec, and caps the
 *    angle lookahead at 0.80 * tca so shieldAngle NEVER flips 180 deg straight
 *    into an oncoming tackler.
 * 3. Reachable burst intensity: adds closing-rush urgency (normClosing * 0.35f)
 *    alongside threatLevel * 0.80f + turnIntensity * 0.25f so burst exits can
 *    cross AgilityBurstLatch.BURST_ON (0.75f) on imminent closing tackles even
 *    when turnIntensity == 0 (no passTargetId / straight dribble).
 * 4. Forward-compatible tangential escape: 85 deg lateral slip on head-on
 *    defenders (cos(85 deg) > 0, survives RDL's userIntentDirection gate and
 *    beats the tackler without reversing), scaling to 115 deg for side
 *    defenders (preserving the No58 same-side sign invariant across all 4
 *    quadrants) and preserving movement angle for trailing defenders behind
 *    the carrier (>115 deg) without overshooting back toward them.
 * 5. 30 fps non-saturating hold duration: smooth [45..118] ms modulation inside
 *    the [45..160] contract instead of slamming every close duel to 160 ms.
 * 6. Overflow-proof float clamping (safe_clamp via fminf/fmaxf + hypotf):
 *    eliminates NaN outputs from Inf - Inf in the old branchless_coerce on
 *    extreme finite coordinates/velocities. Default leadTimeSec fallback 0.10f
 *    (3 frames @ 30 fps) matches AgilityContributor.LEAD_TIME_SEC.
 */

static inline float fast_atan2f(float y, float x) {
    float abs_y = fabsf(y);
    float abs_x = fabsf(x);
    float min_val = (abs_x < abs_y) ? abs_x : abs_y;
    float max_val = (abs_x > abs_y) ? abs_x : abs_y;
    float safe_max = (max_val > 0.0001f) ? max_val : 0.0001f;

    float r = min_val / safe_max;
    float r2 = r * r;
    float angle = (((-0.04649647f * r2 + 0.15931422f) * r2 - 0.32762281f) * r2 + 0.9998660f) * r;

    float crossMask = (abs_y > abs_x) ? 1.0f : 0.0f;
    angle = angle * (1.0f - crossMask) + ((M_PI / 2.0f) - angle) * crossMask;

    float negXMask = (x < 0.0f) ? 1.0f : 0.0f;
    angle = angle * (1.0f - negXMask) + (M_PI - angle) * negXMask;

    float negYMask = (y < 0.0f) ? 1.0f : 0.0f;
    angle = angle * (1.0f - negYMask) + (-angle) * negYMask;

    return angle;
}

static inline float fast_wrap_360(float angle) {
    if (!isfinite(angle)) return 0.0f;
    float q = floorf(angle * (1.0f / 360.0f));
    angle = angle - q * 360.0f;
    if (angle >= 360.0f) angle -= 360.0f;
    if (angle < 0.0f) angle += 360.0f;
    return isfinite(angle) ? angle : 0.0f;
}

static inline float safe_clamp(float value, float min_val, float max_val) {
    if (!isfinite(value)) return min_val;
    return fminf(fmaxf(value, min_val), max_val);
}

static inline float sanitize_finite(float val, float fallback) {
    return isfinite(val) ? val : fallback;
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeAgilityPhysicsImpl(
        JNIEnv* env, jclass clazz,
        jfloat playerVelocity, jfloat opponentDistance,
        jfloat movementAngleDegrees, jfloat possessionConfidence,
        jfloat turnIntensity, jfloat playerX, jfloat playerY,
        jfloat oppX, jfloat oppY, jfloat oppVx, jfloat oppVy,
        jfloat leadTimeSec, jfloat aggressionFactor,
        jfloatArray outBuffer,
        jfloat nearUnits, jfloat proxUnits, jfloat softUnits, jfloat farUnits,
        jfloat maxVelocity, jfloat shieldBase, jfloat shieldProx,
        jfloat shieldSpeed, jfloat shieldConf, jfloat durationBase,
        jfloat confFloor, jfloat distGuard) {

#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("Java_com_assistant_NativeBridge_nativeAgilityPhysicsImpl");
#endif

    if (!splendor_array(env, outBuffer, 10)) return;

    const jfloat scales[] = {nearUnits, proxUnits, softUnits, farUnits, maxVelocity, distGuard};
    if (!splendor_finite(env, scales, 6)) return;
    for (int i = 0; i < 6; i++) {
        if (scales[i] <= 0.0f) {
            splendor_reject(env, "Agility scales must be positive");
            return;
        }
    }

    const jfloat coefficients[] = {shieldBase, shieldProx, shieldSpeed, shieldConf, durationBase, confFloor};
    if (!splendor_finite(env, coefficients, 6)) return;

    /* Sanitize live telemetry (guards NaN, Inf, and extreme finite overflow values) */
    playerVelocity       = safe_clamp(sanitize_finite(playerVelocity, 0.0f), 0.0f, maxVelocity);
    opponentDistance     = safe_clamp(sanitize_finite(opponentDistance, farUnits), 0.0f, farUnits);
    movementAngleDegrees = fast_wrap_360(sanitize_finite(movementAngleDegrees, 0.0f));
    possessionConfidence = safe_clamp(sanitize_finite(possessionConfidence, 0.0f), 0.0f, 1.0f);
    turnIntensity        = safe_clamp(sanitize_finite(turnIntensity, 0.0f), 0.0f, 1.0f);
    playerX              = sanitize_finite(playerX, 0.0f);
    playerY              = sanitize_finite(playerY, 0.0f);
    oppX                 = sanitize_finite(oppX, 0.0f);
    oppY                 = sanitize_finite(oppY, 0.0f);

    float velClamp = fminf(fmaxf(maxVelocity * 4.0f, 1.0f), 1.0e6f);
    oppVx                = safe_clamp(sanitize_finite(oppVx, 0.0f), -velClamp, velClamp);
    oppVy                = safe_clamp(sanitize_finite(oppVy, 0.0f), -velClamp, velClamp);
    leadTimeSec          = safe_clamp(sanitize_finite(leadTimeSec, 0.10f), 0.0f, 0.45f);
    aggressionFactor     = safe_clamp(sanitize_finite(aggressionFactor, 1.35f), 0.5f, 2.5f);

    /* 1. Predictive Defender Intercept Kinematics (Isotropic TCA) */
    float moveRad = movementAngleDegrees * DEG_TO_RAD;
    float playerVx = cosf(moveRad) * playerVelocity;
    float playerVy = sinf(moveRad) * playerVelocity;

    /* Current vector from player to defender (screen space) */
    float dx0 = oppX - playerX;
    float dy0 = oppY - playerY;
    if (!isfinite(dx0) || !isfinite(dy0)) {
        dx0 = 0.0f;
        dy0 = 0.0f;
    }
    float rawDist = hypotf(dx0, dy0);
    if (!isfinite(rawDist)) {
        rawDist = farUnits;
    }

    /* Infer caller's isotropic Y-perspective stretch (e.g. 1.6f from AgilityObservation,
     * 1.0f from unstretched callers) when opponentDistance is unclamped. */
    float yStretch = 1.0f;
    if (fabsf(dy0) > 0.5f && fabsf(dx0) < 1.0e7f && fabsf(dy0) < 1.0e7f &&
        opponentDistance < 1.0e7f && opponentDistance > rawDist + 0.01f &&
        opponentDistance < farUnits - 0.01f) {
        float excessSq = opponentDistance * opponentDistance - dx0 * dx0;
        if (isfinite(excessSq) && excessSq > dy0 * dy0) {
            float inferred = sqrtf(excessSq) / fabsf(dy0);
            if (isfinite(inferred)) {
                yStretch = safe_clamp(inferred, 1.0f, 2.5f);
            }
        }
    }

    float rvx = oppVx - playerVx;
    float rvy = oppVy - playerVy;

    /* 2. Closing Speed along line of sight (positive = defender actively closing gap) */
    float closingSpeed = 0.0f;
    if (rawDist > 0.001f && fabsf(dx0) < 1.0e7f && fabsf(dy0) < 1.0e7f) {
        /* Vector from defender to player is (-dx0, -dy0) */
        float cs = (rvx * (-dx0) + rvy * (-dy0)) / rawDist;
        if (isfinite(cs)) {
            closingSpeed = cs;
        }
    }
    float normClosing = safe_clamp(closingSpeed / maxVelocity, 0.0f, 1.5f);

    /* Time of Closest Approach (TCA) in isotropic pitch space over [0, leadTimeSec].
     * predictedDist uses tDist = min(tca, leadTimeSec) so imminent collisions are never
     * missed; shield/escape angle uses tAngle = min(0.80 * tca, leadTimeSec) so the
     * predicted defender never crosses through the carrier and flips shieldAngle 180 deg. */
    float tDist = leadTimeSec;
    float tAngle = leadTimeSec;
    if (fabsf(dx0) < 1.0e7f && fabsf(dy0) < 1.0e7f) {
        float dy0S = dy0 * yStretch;
        float rvyS = rvy * yStretch;
        float rvSq = rvx * rvx + rvyS * rvyS;
        if (isfinite(rvSq) && rvSq > 1.0e-4f) {
            float dotIso = dx0 * rvx + dy0S * rvyS;
            if (isfinite(dotIso) && dotIso < 0.0f) {
                float tca = -dotIso / rvSq;
                if (isfinite(tca) && tca >= 0.0f) {
                    tDist = (tca < leadTimeSec) ? tca : leadTimeSec;
                    float safeAngleLead = tca * 0.80f;
                    tAngle = (safeAngleLead < leadTimeSec) ? safeAngleLead : leadTimeSec;
                }
            }
        }
    }

    float predDistDx = dx0 + rvx * tDist;
    float predDistDy = (dy0 + rvy * tDist) * yStretch;
    float predictedDist = hypotf(predDistDx, predDistDy);
    if (!isfinite(predictedDist)) {
        predictedDist = opponentDistance;
    }
    predictedDist = safe_clamp(predictedDist, 0.0f, farUnits);

    /* Use the tighter of current isotropic distance vs. closest projected distance */
    float effectiveDist = (predictedDist < opponentDistance) ? predictedDist : opponentDistance;

    /* Screen-space predicted defender offset for shield/escape angles */
    float predDeltaX = dx0 + rvx * tAngle;
    float predDeltaY = dy0 + rvy * tAngle;
    if (!isfinite(predDeltaX) || !isfinite(predDeltaY)) {
        predDeltaX = dx0;
        predDeltaY = dy0;
    }

    /* 3. Normalized Speed & Aggressive Proximity Envelopes */
    float speedRatio = safe_clamp(playerVelocity / maxVelocity, 0.0f, 1.0f);
    float normDist   = effectiveDist / nearUnits;

    /* Engagement envelope scaled by aggressionFactor */
    float upperFuzz = 2.6f * aggressionFactor;
    float lowerFuzz = 1.25f * aggressionFactor;

    float velMask       = safe_clamp(speedRatio * 4.0f, 0.0f, 1.0f);
    float closeProxMask = safe_clamp((lowerFuzz - normDist) * 2.5f, 0.0f, 1.0f);
    float medProxMask   = safe_clamp((upperFuzz - normDist) * 2.0f, 0.0f, 1.0f);

    /* Threat level combines isotropic proximity + defender rush speed */
    float proximity   = safe_clamp(1.0f - (effectiveDist / proxUnits), 0.0f, 1.0f);
    float threatLevel = safe_clamp(proximity * 0.65f + normClosing * 0.55f, 0.0f, 1.0f);

    /* Aggressive activation: triggers at 0.28 threshold or immediately on high closing threat */
    float shieldActiveRaw = medProxMask * (velMask + closeProxMask - velMask * closeProxMask) + (normClosing * 0.45f);
    shieldActiveRaw = safe_clamp(shieldActiveRaw, 0.0f, 1.0f);
    jfloat shieldActive = (shieldActiveRaw > 0.28f || threatLevel > 0.45f) ? 1.0f : 0.0f;

    /* 4. Boosts, Retention & High-Gain Micro-Turn Assist */
    float conf = possessionConfidence;
    float shieldBoost = (shieldBase + proximity * shieldProx + speedRatio * shieldSpeed + conf * shieldConf + normClosing * 2.5f) * aggressionFactor;
    float softP = safe_clamp(1.0f - (effectiveDist / softUnits), 0.0f, 1.0f);
    float distBoost = 3.5f + softP * 5.0f * conf;
    float baseBoost = 2.0f + conf * 2.0f;

    float stabilityBoost = shieldBoost * shieldActive + distBoost * (1.0f - shieldActive) * medProxMask + baseBoost * (1.0f - medProxMask);
    stabilityBoost = safe_clamp(stabilityBoost, 1.5f, 15.0f);

    float controlRetentionBoost = safe_clamp((conf * 0.55f + proximity * 0.45f) * aggressionFactor, 0.0f, 1.0f);

    float turnBase = turnIntensity * 0.65f + threatLevel * 0.45f;
    float turnConf = (conf > confFloor) ? conf : confFloor;
    float turnAssist = safe_clamp(turnBase * turnConf * aggressionFactor, 0.0f, 1.0f);

    /* 5. Predictive Shield Angle & Forward-Compatible Tangential Escape Vector */
    float shieldAngle;
    float defenderAngleDeg;
    if (fabsf(predDeltaX) < 0.0001f && fabsf(predDeltaY) < 0.0001f) {
        if (fabsf(dx0) >= 0.0001f || fabsf(dy0) >= 0.0001f) {
            defenderAngleDeg = fast_wrap_360(fast_atan2f(dy0, dx0) * RAD_TO_DEG);
        } else {
            defenderAngleDeg = fast_wrap_360(movementAngleDegrees);
        }
        shieldAngle = fast_wrap_360(defenderAngleDeg + 180.0f);
    } else {
        defenderAngleDeg = fast_wrap_360(fast_atan2f(predDeltaY, predDeltaX) * RAD_TO_DEG);
        /* Place player's back directly between ball and predicted defender position */
        shieldAngle = fast_wrap_360(defenderAngleDeg + 180.0f);
    }

    /* Tangential escape angle on the SAME side of the defender line as movement
     * (preserves No58 sign invariant: sin(escape - defender) shares sign with
     * sin(movement - defender) across all 4 quadrants):
     * - Head-on defender (|signedDiff| = 0): 85 deg lateral slip (cos(85) > 0,
     *   survives RDL userIntentDirection gate and beats tackler without reversing).
     * - Side defender (|signedDiff| = 90): 115 deg off defender (= V4 shield +/- 65).
     * - Trailing defender (|signedDiff| > 115): preserve movementAngleDegrees so
     *   escape never overshoots back toward the chasing defender's side. */
    float rawDiff = fast_wrap_360(movementAngleDegrees - defenderAngleDeg);
    float signedDiff = (rawDiff > 180.0f) ? (rawDiff - 360.0f) : rawDiff;
    float absDiff = fabsf(signedDiff);
    float clearanceDeg;
    if (absDiff < 90.0f) {
        clearanceDeg = 85.0f + (absDiff / 90.0f) * 30.0f;
    } else {
        clearanceDeg = (absDiff > 115.0f) ? absDiff : 115.0f;
    }
    float sideSign = (signedDiff >= 0.0f) ? 1.0f : -1.0f;
    float escapeAngle = fast_wrap_360(defenderAngleDeg + sideSign * clearanceDeg);

    /* Burst intensity spikes on imminent closing rush even with turnIntensity == 0
     * (straight dribble / no passTargetId), while staying below BURST_ON (0.75) for
     * distant or stationary defenders. */
    float burstIntensity = safe_clamp(
        (threatLevel * 0.80f + normClosing * 0.35f + turnIntensity * 0.25f) * shieldActive,
        0.0f, 1.0f
    );

    /* 6. 30 FPS Calibrated Shield Hold Duration (ms, preserves [45..160] ABI contract) */
    float safeNormDist = (normDist > distGuard) ? normDist : distGuard;
    float pBonus = safe_clamp(40.0f / safeNormDist, 0.0f, 45.0f);
    float vBonus = safe_clamp((speedRatio + normClosing) * 18.0f, 0.0f, 25.0f);
    float shieldDuration = (durationBase + pBonus + vBonus) * (0.85f + 0.15f * aggressionFactor);
    shieldDuration = safe_clamp(shieldDuration, 45.0f, 160.0f);

    /* Safe, non-blocking JNI array copy */
    jfloat out[10];
    out[0] = stabilityBoost;
    out[1] = controlRetentionBoost;
    out[2] = turnAssist;
    out[3] = shieldAngle;
    out[4] = shieldDuration;
    out[5] = shieldActive;
    out[6] = escapeAngle;
    out[7] = burstIntensity;
    out[8] = threatLevel;
    out[9] = predictedDist;
    (*env)->SetFloatArrayRegion(env, outBuffer, 0, 10, out);
}
