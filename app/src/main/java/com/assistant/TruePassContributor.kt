package com.assistant

import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.runtime.*
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/**
 * TruePassContributor — zero-allocation passing contributor upgraded for
 * instant one-touch release under pressure and user-intent directional channeling.
 */
object TruePassContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "TruePass", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "TruePass"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)

    private const val CLOSE_PRESS_RADIUS_PX = 55f

    @Volatile var identityConfidenceMin: Float = 0f
    @Volatile var staminaWeight: Float = 0.15f
    @Volatile var facingWeight: Float = 0.20f

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.viableLaneCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall || frame.viableLaneCount <= 0) return null
        // Never double-fire a second Pass tap on top of the user's own Pass button press/tap.
        if ((frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)) != 0 ||
            UserIntentVision.isPassJustRequested(140L)
        ) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null } ?: return null
        if (System.currentTimeMillis() - scene.timestamp !in 0L..250L) return null
        val players = scene.trackedPlayers
        val size = players.size

        var bestReceiver: TrackedPlayer? = null
        var minDistance = Float.MAX_VALUE
        val targetId = frame.passTargetId
        if (targetId != null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.id == targetId && p.isUserTeam && !p.isGoalkeeper &&
                    p.lastSeenFrame == scene.frameNumber &&
                    p.identityConfidence >= identityConfidenceMin
                ) {
                    bestReceiver = p
                    minDistance = hypot(
                        (p.x - frame.passTargetX).toDouble(),
                        (p.y - frame.passTargetY).toDouble()
                    ).toFloat()
                    break
                }
            }
        }

        if (bestReceiver != null && minDistance >= 120f) {
            bestReceiver = null
            minDistance = Float.MAX_VALUE
        }

        val userDir = frame.userIntentDirection
        val hasUserDir = userDir != null &&
            userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
            userDir.dirX.isFinite() && userDir.dirY.isFinite()

        if (bestReceiver == null) {
            var bestScore = Float.NEGATIVE_INFINITY
            for (i in 0 until size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber &&
                    p.id != frame.ownerId &&
                    p.identityConfidence >= identityConfidenceMin
                ) {
                    val d = hypot((p.x - frame.passTargetX).toDouble(), (p.y - frame.passTargetY).toDouble()).toFloat()
                    var score = -d
                    // Channel user's live stick direction toward aligned receivers.
                    if (hasUserDir) {
                        val pdx = p.x - frame.ballX
                        val pdy = p.y - frame.ballY
                        val plen = hypot(pdx.toDouble(), pdy.toDouble()).toFloat()
                        if (plen > 10f) {
                            val align = (pdx / plen) * userDir!!.dirX + (pdy / plen) * userDir.dirY
                            score += align * 60f
                        }
                    }
                    if (score > bestScore) {
                        bestScore = score
                        minDistance = d
                        bestReceiver = p
                    }
                }
            }
        }

        var nearestDefenderToReceiver: TrackedPlayer? = null
        var nearestDefToBall = Float.MAX_VALUE
        var minDefDistance = Float.MAX_VALUE
        for (i in 0 until size) {
            val p = players[i]
            if (!p.isUserTeam && p.lastSeenFrame == scene.frameNumber) {
                val dBall = hypot((p.x - frame.ballX).toDouble(), (p.y - frame.ballY).toDouble()).toFloat()
                if (dBall < nearestDefToBall) nearestDefToBall = dBall
                if (bestReceiver != null) {
                    val dRec = hypot((p.x - bestReceiver.x).toDouble(), (p.y - bestReceiver.y).toDouble()).toFloat()
                    if (dRec < minDefDistance) {
                        minDefDistance = dRec
                        nearestDefenderToReceiver = p
                    }
                }
            }
        }
        // Fallback nearest-defender scan from frame.entities if scene had no opponent in frameNumber.
        if (nearestDefToBall == Float.MAX_VALUE) {
            val entities = frame.entities
            for (i in 0 until entities.size) {
                val e = entities[i]
                if (!e.teammate) {
                    val dBall = hypot((e.x - frame.ballX).toDouble(), (e.y - frame.ballY).toDouble()).toFloat()
                    if (dBall < nearestDefToBall) nearestDefToBall = dBall
                }
            }
        }

        val receiverSpeed = if (bestReceiver != null) hypot(
            bestReceiver.velocityXPerSecond.toDouble(),
            bestReceiver.velocityYPerSecond.toDouble()
        ).toFloat() else 0f
        val mode = if (receiverSpeed >= ThroughBallLaneAnalysisEngine.RUN_DIRECTION_MIN_PX_PER_S)
            PassMode.INTO_SPACE else PassMode.DIRECT_TO_TARGET

        val r = if (bestReceiver != null && minDistance < 120f) {
            TrueTargetPassingEngine.optimizeWithAdvancedTactics(
                frame.ballX, frame.ballY,
                bestReceiver.x, bestReceiver.y,
                bestReceiver.velocityXPerSecond, bestReceiver.velocityYPerSecond,
                frame.defenderDensity,
                nearestDefenderToReceiver?.x, nearestDefenderToReceiver?.y,
                mode = mode
            )
        } else {
            TrueTargetPassingEngine.optimize(
                frame.ballX, frame.ballY,
                frame.passTargetX, frame.passTargetY,
                1.0f,
                mode = mode
            )
        }

        if (bestReceiver != null && nearestDefenderToReceiver != null &&
            TrueTargetPassingEngine.defenderWinsRace(
                frame.ballX, frame.ballY,
                r.correctedX, r.correctedY,
                nearestDefenderToReceiver.x, nearestDefenderToReceiver.y,
                nearestDefenderToReceiver.velocityXPerSecond, nearestDefenderToReceiver.velocityYPerSecond
            )
        ) return null

        val staminaFactor = if (bestReceiver != null && staminaWeight > 0f) {
            1f - staminaWeight * (1f - bestReceiver.staminaEstimate)
        } else 1f
        val facingFactor = if (facingWeight > 0f && frame.carrierHeadingAtRelease != 0f) {
            val passAngle = atan2(
                (r.correctedY - frame.ballY).toDouble(),
                (r.correctedX - frame.ballX).toDouble()
            ).toFloat()
            val alignment = ((cos((frame.carrierHeadingAtRelease - passAngle).toDouble()) + 1.0) / 2.0).toFloat()
            1f - facingWeight * (1f - alignment)
        } else 1f
        val authority = ((1f - r.interceptionRisk) * frame.bestLaneConfidence.coerceAtLeast(0.3f) * staminaFactor * facingFactor).coerceIn(0f, 1f)

        // Crisp pressure-aware release: never bloat pass power bar with holdStretchMs under
        // close press (holding Pass in eFootball delays release and gets the carrier tackled).
        val passDist = hypot((r.correctedX - frame.ballX).toDouble(), (r.correctedY - frame.ballY).toDouble()).toFloat()
        val durationMs = when {
            nearestDefToBall <= CLOSE_PRESS_RADIUS_PX -> 20L
            passDist <= 140f -> 24L
            passDist <= 220f -> 30L
            else -> 38L
        }

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.PASS,
            targetX = r.correctedX,
            targetY = r.correctedY,
            authority = authority,
            confidence = frame.confidence,
            durationHintMs = durationMs,
            targetEntityId = bestReceiver?.id,
            mode = mode
        )
    }
}
