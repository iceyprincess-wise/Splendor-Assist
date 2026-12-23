package com.assistant

import com.assistant.runtime.PassMode
import kotlin.math.*
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

object TrueTargetPassingEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "TrueTargetPassingEngine")
    // D1 rebase fix: pass ball speed for the defender race veto.
    // 750 px/s — the same speed the lead math assumes (dist/750).
    // NOT OpponentPassLaneEngine.ESTIMATED_BALL_SPEED_PX_PER_SEC
    // (1450 px/s, driven/clearance speeds for opponent lanes).
    private const val PASS_BALL_SPEED_PX_PER_SEC = 750f
    // Queue item 6 (F1): the lead is now rate-independent. The receiver
    // velocity is px per SECOND (TrackedPlayer.velocityXPerSecond/Y,
    // filled by SceneTracker via PlayerMotionProducer) and the lead is
    // vPerSecond * travelS — no frame-rate constant anywhere. The old
    // 60 fps constant multiplied a px/frame velocity by 60, over-leading
    // 3x at the 20 fps processed rate (Q67-6); that question no longer
    // gates this maths.

    /**
     * @param retention 0..1 fraction along (start->end) to land on.
     * BUG FIX: retention now clamped. Old callers passed * 10f -> 10x overshoot.
     */
    fun optimize(
        startX: Float, startY: Float,
        endX: Float,   endY: Float,
        retention: Float,
        mode: PassMode = PassMode.DIRECT_TO_TARGET
    ): PassingAssistResult {
        val r = retention.coerceIn(0f, 1f)
        val dx = endX - startX
        val dy = endY - startY
        return PassingAssistResult(
            correctedX       = (startX + dx * r).coerceIn(0f, com.assistant.vision.CameraProfile.captureWidthOrFallback()),
            correctedY       = (startY + dy * r).coerceIn(0f, com.assistant.vision.CameraProfile.captureHeightOrFallback()),
            interceptionRisk = (1f - r).coerceIn(0f, 1f),
            mode             = mode
        )
    }

    // No68-A-D13: DELETED as PROVEN dead (full-tree grep, zero callers
    // in app, core, or tests): optimizeWithRunPrediction (subsumed by
    // optimizeWithAdvancedTactics, which the only caller uses; it also
    // always reported interceptionRisk 0 — see PassingAssistResult),
    // interceptionVector, and calculateDoublePressEscapeVector (orphaned
    // helpers for an escape path that was never built — no consumer,
    // and no non-speculative wiring exists; cf. Q67-9's deletion).
    // Per the queue-clearing rule, PROVEN totally dead and confirmed
    // not wireable is REMOVED with proof, not left to rot.

    /**
     * Advanced Run & Match-Up Interception Escape Optimization.
     *
     * No68-A-D13: the old defender offset was defender-position-blind:
     * whenever `defenderDensity > 0.5` it shifted the target 25 px to
     * the same rotational side (clockwise of the pass direction) with no
     * knowledge of where the defender actually stands — so when the
     * defender stood on the clockwise side, the "escape" moved the
     * target TOWARD them. The offset now takes the nearest defender's
     * real position (plumbed by TruePassContributor, which has the
     * scene) and always offsets to the side AWAY from them: the side is
     * the sign of the cross product of the pass direction with
     * (defender − ball). `null` defender = no defender known = no
     * offset (the old arbitrary side is not preserved). Magnitude
     * (25 px) and trigger (density > 0.5) are unchanged.
     *
     * No68-A-D4: `interceptionRisk` here is `defenderDensity * 0.7` —
     * a different meaning from `optimize()`'s `1 - retention` and
     * `optimizeWithRunPrediction()`'s constant 0 (deleted as dead,
     * see below). Do not compare risks across producers.
     */
    fun optimizeWithAdvancedTactics(
        ballX: Float, ballY: Float,
        receiverX: Float, receiverY: Float,
        receiverVxPerSecond: Float, receiverVyPerSecond: Float,
        defenderDensity: Float,
        nearestDefenderX: Float? = null,
        nearestDefenderY: Float? = null,
        mode: PassMode = PassMode.DIRECT_TO_TARGET
    ): PassingAssistResult {
        val dist = hypot((receiverX - ballX).toDouble(), (receiverY - ballY).toDouble()).toFloat()
        val travelS = (dist / 750f + 0.14f).coerceIn(0f, 0.55f)

        var predX = (receiverX + receiverVxPerSecond * travelS).coerceIn(0f, com.assistant.vision.CameraProfile.captureWidthOrFallback())
        var predY = (receiverY + receiverVyPerSecond * travelS).coerceIn(0f, com.assistant.vision.CameraProfile.captureHeightOrFallback())

        // Match-Up / Defender Shadow Offset — away from the real defender.
        if (defenderDensity > 0.5f && nearestDefenderX != null && nearestDefenderY != null) {
            val passAngle = atan2((predY - ballY).toDouble(), (predX - ballX).toDouble())
            val dirX = cos(passAngle)
            val dirY = sin(passAngle)
            // Cross product of the pass direction with (defender − ball):
            // > 0, defender is counter-clockwise of the line → offset
            // clockwise; < 0 → offset counter-clockwise. On the line
            // (== 0) either side is equally clear; take clockwise.
            val cross = dirX * (nearestDefenderY - ballY) - dirY * (nearestDefenderX - ballX)
            val sign = if (cross < 0.0) -1f else 1f
            // Offset pass vector 25px orthogonal to defender density cone,
            // on the side away from the defender.
            predX += (sin(passAngle) * 25.0 * sign).toFloat()
            predY -= (cos(passAngle) * 25.0 * sign).toFloat()
        }

        val risk = (defenderDensity * 0.7f).coerceIn(0f, 1f)

        return PassingAssistResult(
            correctedX = predX.coerceIn(0f, com.assistant.vision.CameraProfile.captureWidthOrFallback()),
            correctedY = predY.coerceIn(0f, com.assistant.vision.CameraProfile.captureHeightOrFallback()),
            interceptionRisk = risk,
            mode = mode
        )
    }

    /**
     * Hybrid PassMode (slice B): pure race check, reusing the
     * OpponentPassLaneEngine pattern — project the defender onto the
     * ball -> target segment, compare ball time (750 px/s — the pass
     * ball speed the lead math assumes, TrueTargetPassingEngine:81 —
     * NOT OpponentPassLaneEngine's 1450 px/s, which models driven /
     * clearance ball speeds for opponent lanes; using 1450 here halved
     * ballTime and under-vetoed ~2x, D1 rebase fix) against
     * defender time to the closest point (420 px/s + 0.12 s reaction).
     * The defender wins the race when defenderTime + 0.08 s buffer is
     * still under the ball time. A winning defender means the corrected
     * point is contested: TruePassContributor vetoes the lane instead
     * of dodging 25 px into the defender.
     */
    fun defenderWinsRace(
        ballX: Float, ballY: Float,
        targetX: Float, targetY: Float,
        defenderX: Float, defenderY: Float,
        defenderVxPerSecond: Float = 0f,
        defenderVyPerSecond: Float = 0f
    ): Boolean {
        val laneDx = targetX - ballX
        val laneDy = targetY - ballY
        val laneDistance = hypot(laneDx.toDouble(), laneDy.toDouble()).toFloat()
        if (laneDistance <= 0f) return false
        val pdX = defenderX - ballX
        val pdY = defenderY - ballY
        val projectionFactor = ((pdX * laneDx + pdY * laneDy) / (laneDistance * laneDistance)).coerceIn(0f, 1f)
        val closestX = ballX + projectionFactor * laneDx
        val closestY = ballY + projectionFactor * laneDy
        val ballTravelDistance = projectionFactor * laneDistance
        val distToIntercept = hypot((closestX - defenderX).toDouble(), (closestY - defenderY).toDouble()).toFloat()
        val capW = com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val scale = (if (capW.isFinite() && capW > 0f) capW / 1600f else 1f).coerceIn(0.35f, 1.5f)
        val ballSpeed = PASS_BALL_SPEED_PX_PER_SEC * scale
        val defSpeed = OpponentPassLaneEngine.DEFENDER_MAX_SPEED_PX_PER_SEC * scale
        val movingFloor = OpponentPassLaneEngine.MOVING_SPEED_PX_PER_SEC * scale

        var alignmentBonus = 0f
        if (distToIntercept > 0f) {
            val defVelMag = hypot(defenderVxPerSecond.toDouble(), defenderVyPerSecond.toDouble()).toFloat()
            if (defVelMag > movingFloor) {
                val alignment = ((defenderVxPerSecond * (closestX - defenderX)) +
                    (defenderVyPerSecond * (closestY - defenderY))) / (defVelMag * distToIntercept)
                alignmentBonus = (alignment * 0.15f).coerceIn(-0.1f, 0.2f)
            }
        }
        val ballTime = ballTravelDistance / ballSpeed
        val defenderTime = (distToIntercept / defSpeed) +
            OpponentPassLaneEngine.DEFENDER_REACTION_LATENCY_SEC - alignmentBonus
        return defenderTime + OpponentPassLaneEngine.SAFE_PASS_BUFFER_SEC < ballTime
    }

    fun currentPassingGraph()                        = Phase3WorldStateStore.current().passingGraph
    fun currentThroughBallAnalysis()                 = Phase3WorldStateStore.current().throughBallAnalysis
    fun currentCrossingLaneAnalysis()                = Phase3WorldStateStore.current().crossingLaneAnalysis
    fun currentShootingLaneAnalysis()                = Phase3WorldStateStore.current().shootingLaneAnalysis
    fun currentBlockedLanePredictionAnalysis()       = Phase3WorldStateStore.current().blockedLanePredictionAnalysis
    fun currentDefenderInterceptionPredictionAnalysis() = Phase3WorldStateStore.current().defenderInterceptionPredictionAnalysis
    fun currentOpenSpaceDetectionResult()            = Phase3WorldStateStore.current().openSpaceDetectionResult
    fun currentReceiverRankingResult()               = Phase3WorldStateStore.current().receiverRankingResult
    fun currentRunPredictionResult()                 = Phase3WorldStateStore.current().runPredictionResult
    fun currentOverlapDetectionResult()              = Phase3WorldStateStore.current().overlapDetectionResult
    fun currentCounterattackDetectionResult()        = Phase3WorldStateStore.current().counterattackDetectionResult
    fun currentFastBreakDetectionResult()            = Phase3WorldStateStore.current().fastBreakDetectionResult
    fun currentOffsideRiskEstimationResult()         = Phase3WorldStateStore.current().offsideRiskEstimationResult
}
