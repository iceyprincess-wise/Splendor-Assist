package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.hypot

/**
 * TruePassContributor (moved here by Phase T, T-13 — it used to sit as
 * an orphan block at the end of TrueCrossContributor.kt).
 *
 * Upgraded zero-allocation GameplayContributor.
 * - Uses direct indexed array loop over tracked players to eliminate GC allocations.
 * - Leverages TrueTargetPassingEngine.optimizeWithAdvancedTactics for run prediction
 *   and defender density offset.
 */
object TruePassContributor : GameplayContributor {
    override val engineName = "TruePass"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)

    // LIGHTWEIGHT-2E5: consumer weights for the 2E vision fields.
    // All default to today's behaviour (0f = no effect):
    // - identityConfidenceMin: receivers below this identity
    //   confidence are not accepted as the pass target.
    // - staminaWeight: authority falls as the receiver tires.
    // - facingWeight: authority falls as the pass goes against the
    //   carrier's facing (frame.carrierHeadingAtRelease, 0f = unset).
    @Volatile var identityConfidenceMin: Float = 0f
    @Volatile var staminaWeight: Float = 0.15f
    @Volatile var facingWeight: Float = 0.20f

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.viableLaneCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall || frame.viableLaneCount <= 0) return null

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

        if (bestReceiver == null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber &&
                    p.identityConfidence >= identityConfidenceMin) {
                    val d = hypot((p.x - frame.passTargetX).toDouble(), (p.y - frame.passTargetY).toDouble()).toFloat()
                    if (d < minDistance) {
                        minDistance = d
                        bestReceiver = p
                    }
                }
            }
        }

        var nearestDefender: TrackedPlayer? = null
        if (bestReceiver != null) {
            var minDefDistance = Float.MAX_VALUE
            for (i in 0 until size) {
                val p = players[i]
                if (!p.isUserTeam && p.lastSeenFrame == scene.frameNumber) {
                    val d = hypot((p.x - bestReceiver.x).toDouble(), (p.y - bestReceiver.y).toDouble()).toFloat()
                    if (d < minDefDistance) {
                        minDefDistance = d
                        nearestDefender = p
                    }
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
                nearestDefender?.x, nearestDefender?.y,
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

        if (bestReceiver != null && nearestDefender != null &&
            TrueTargetPassingEngine.defenderWinsRace(
                frame.ballX, frame.ballY,
                r.correctedX, r.correctedY,
                nearestDefender.x, nearestDefender.y,
                nearestDefender.velocityXPerSecond, nearestDefender.velocityYPerSecond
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

        val pulse = try { RuntimePulseEngine.snapshot() } catch (_: Throwable) { null }
        val durationMs = 45L + ((pulse?.holdStretchMs ?: 0f) * 0.10f).toLong().coerceIn(0L, 15L)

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
