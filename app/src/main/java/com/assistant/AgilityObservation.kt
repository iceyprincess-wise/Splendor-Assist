package com.assistant

import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*

// No58-D1 (V4-readiness): the pitch is a broadcast camera view, not a
// top-down map, so a pixel step in Y covers more pitch than the same step
// in X (foreshortening). The observation corrects the Y delta by this
// stretch BEFORE computing opponentDistance, so the distance the native
// engine sees is in roughly isotropic pitch units. DEFAULT is a DOCUMENTED
// DEFAULT, not a measured calibration: the midpoint of the 1.45-1.75 range
// in the V4 checklist. No homography or perspective factor exists anywhere
// in the repo (verified: no homography/perspective code in app, core or
// cpp; CameraProfile.captureToScreenX/Y is a linear scale only), so there
// is no measured value to use yet — replace this default with a measured
// per-camera value when one exists. Callers may pass their own stretch;
// an invalid value (non-finite or <= 0) falls back to 1 (no correction).
const val DEFAULT_PERSPECTIVE_STRETCH_Y = 1.6f

// No58-D2: threat look-ahead horizon for defender selection, in seconds.
// threat = distance - closingSpeed * THREAT_LOOKAHEAD_SEC; closingSpeed is
// px/s, so the product is px and the score stays in px (lower = more urgent).
const val THREAT_LOOKAHEAD_SEC = 0.25f

/**
 * Pixel motion and distance; referenceSpeed is the capture diagonal (model scale, not a game stat).
 *
 * V5 additive trailing defaults (source-compatible with all existing callers/tests):
 * - headingDegrees: actual carrier velocity heading (atan2(vy, vx)) when moving (>1 px/s),
 *   else directionDegrees. Passed to native_agility_physics.c so C reconstructs real carrier
 *   velocity (playerVx, playerVy) instead of projecting speed along a rearward passTargetId.
 * - carrierVelocityXPerSecond / carrierVelocityYPerSecond: raw measured carrier velocity (px/s).
 * - captureWidth / captureHeight: live frame dimensions so AgilityContributor scales units
 *   without relying on stale CameraProfile fallbacks.
 * - usedCursorFallback: true when carrier was recovered via frame.cursorId after ownerId flickered null.
 */
data class AgilityObservation(
    val carrierId: Int,
    val x: Float,
    val y: Float,
    val opponentX: Float,
    val opponentY: Float,
    val speed: Float,
    val distance: Float,
    val directionDegrees: Float,
    val turnIntensity: Float,
    val confidence: Float,
    val referenceSpeed: Float,
    val oppVelocityXPerSecond: Float,
    val oppVelocityYPerSecond: Float,
    val closingSpeed: Float,
    val headingDegrees: Float = directionDegrees,
    val carrierVelocityXPerSecond: Float = 0f,
    val carrierVelocityYPerSecond: Float = 0f,
    val captureWidth: Float = 0f,
    val captureHeight: Float = 0f,
    val usedCursorFallback: Boolean = false
)

private fun isValidAgilityEntity(p: RuntimeEntity): Boolean =
    p.x.isFinite() && p.y.isFinite() &&
        p.confidence.isFinite() && p.confidence > 0f &&
        p.velocityXPerSecond.isFinite() && p.velocityYPerSecond.isFinite()

/**
 * Pure, zero-allocation explanation of why [observeAgility] returned null on [frame].
 * Called ONLY on the miss path when logging is due, so Agility can never fail silently.
 */
fun explainAgilityObservationMiss(frame: RuntimeFrame): String {
    if (!frame.enabled) return "assist-disabled"
    if (!frame.trusted) return "frame-untrusted"
    if (!frame.hasBall) return "no-possession"
    if (!frame.captureWidth.isFinite() || !frame.captureHeight.isFinite() ||
        frame.captureWidth <= 0f || frame.captureHeight <= 0f
    ) return "invalid-capture-dims"

    val entities = frame.entities
    var carrierFound = false
    val ownerId = frame.ownerId
    if (ownerId != null) {
        for (i in entities.indices) {
            val e = entities[i]
            if (e.id == ownerId && e.teammate && isValidAgilityEntity(e)) {
                carrierFound = true
                break
            }
        }
    }
    if (!carrierFound) {
        val cursorId = frame.cursorId
        if (cursorId != null) {
            for (i in entities.indices) {
                val e = entities[i]
                if (e.id == cursorId && e.teammate && isValidAgilityEntity(e)) {
                    carrierFound = true
                    break
                }
            }
        }
    }
    if (!carrierFound) {
        return when {
            ownerId == null && frame.cursorId == null -> "no-owner-or-cursor"
            else -> "carrier-not-in-entities"
        }
    }

    for (i in entities.indices) {
        val e = entities[i]
        if (!e.teammate && isValidAgilityEntity(e)) {
            return "non-finite-kinematics"
        }
    }
    return "no-valid-opponent"
}

fun observeAgility(
    frame: RuntimeFrame,
    perspectiveStretchY: Float = DEFAULT_PERSPECTIVE_STRETCH_Y
): AgilityObservation? {
    if (!frame.trusted || !frame.hasBall || !frame.captureWidth.isFinite() ||
        !frame.captureHeight.isFinite() || frame.captureWidth <= 0f || frame.captureHeight <= 0f
    ) return null

    // Zero-allocation carrier resolution: prefer ownerId; fall back to ring-marked cursorId
    // when ownerId transiently flickers null during tight dribbles (never guesses an unowned
    // teammate when both ownerId and cursorId are null).
    val entities = frame.entities
    var carrier: RuntimeEntity? = null
    var usedCursorFallback = false
    val ownerId = frame.ownerId
    if (ownerId != null) {
        for (i in entities.indices) {
            val e = entities[i]
            if (e.id == ownerId && e.teammate && isValidAgilityEntity(e)) {
                carrier = e
                break
            }
        }
    }
    if (carrier == null) {
        val cursorId = frame.cursorId
        if (cursorId != null) {
            for (i in entities.indices) {
                val e = entities[i]
                if (e.id == cursorId && e.teammate && isValidAgilityEntity(e)) {
                    carrier = e
                    usedCursorFallback = true
                    break
                }
            }
        }
    }
    if (carrier == null) return null

    // No58-D3 + V5 zero-allocation single-pass threat scan:
    // Every valid defender is scored by time-to-intercept proxy
    //   threat = perspective-corrected distance - closingSpeed * THREAT_LOOKAHEAD_SEC
    // Lowest score wins. Single loop eliminates per-frame ArrayList + lambda allocations
    // on Redmi 15C at 30 fps and avoids duplicate hypot() evaluations.
    val stretch = if (perspectiveStretchY.isFinite() && perspectiveStretchY > 0f) perspectiveStretchY else 1f
    val cx = carrier.x
    val cy = carrier.y
    val cvx = carrier.velocityXPerSecond
    val cvy = carrier.velocityYPerSecond

    var bestOpponent: RuntimeEntity? = null
    var bestThreat = Float.POSITIVE_INFINITY
    var bestDistance = 0f
    var bestClosing = 0f

    for (i in entities.indices) {
        val opp = entities[i]
        if (opp.teammate || !isValidAgilityEntity(opp)) continue
        val dx = opp.x - cx
        val dy = opp.y - cy
        val rawDist = hypot(dx, dy)
        val closing = if (rawDist > 0f) {
            val relVx = opp.velocityXPerSecond - cvx
            val relVy = opp.velocityYPerSecond - cvy
            -((relVx * dx + relVy * dy) / rawDist)
        } else 0f
        val dist = hypot(dx, dy * stretch)
        val threat = dist - closing * THREAT_LOOKAHEAD_SEC
        if (threat.isFinite() && threat < bestThreat) {
            bestThreat = threat
            bestOpponent = opp
            bestDistance = dist
            bestClosing = closing
        }
    }
    val opponent = bestOpponent ?: return null

    val speed = hypot(cvx, cvy)
    val reference = hypot(frame.captureWidth, frame.captureHeight)
    if (!speed.isFinite() || !bestDistance.isFinite() || !bestClosing.isFinite() || !reference.isFinite()) return null

    val heading = atan2(cvy, cvx)
    val desired = if (frame.passTargetId != null && frame.passTargetX.isFinite() && frame.passTargetY.isFinite())
        atan2(frame.passTargetY - cy, frame.passTargetX - cx) else heading
    // No58-D4: directionDegrees holds the DESIRED direction (toward passTarget when set,
    // velocity heading otherwise). headingDegrees carries the ACTUAL carrier velocity heading
    // when moving (>1 px/s) so native kinematics project along real motion rather than a
    // rearward pass target.
    val turn = if (speed > 0f) abs(atan2(sin(desired - heading), cos(desired - heading))) / PI.toFloat() else 0f
    val desiredDeg = Math.toDegrees(desired.toDouble()).toFloat()
    val headingDeg = if (speed > 1f) Math.toDegrees(heading.toDouble()).toFloat() else desiredDeg

    // No58-D5: confidence is the weakest link (min of frame, carrier and opponent), coerced to 0..1.
    return AgilityObservation(
        carrierId = carrier.id,
        x = cx,
        y = cy,
        opponentX = opponent.x,
        opponentY = opponent.y,
        speed = speed,
        distance = bestDistance,
        directionDegrees = desiredDeg,
        turnIntensity = turn,
        confidence = minOf(frame.confidence, carrier.confidence, opponent.confidence).coerceIn(0f, 1f),
        referenceSpeed = reference,
        oppVelocityXPerSecond = opponent.velocityXPerSecond,
        oppVelocityYPerSecond = opponent.velocityYPerSecond,
        closingSpeed = bestClosing,
        headingDegrees = headingDeg,
        carrierVelocityXPerSecond = cvx,
        carrierVelocityYPerSecond = cvy,
        captureWidth = frame.captureWidth,
        captureHeight = frame.captureHeight,
        usedCursorFallback = usedCursorFallback
    )
}
