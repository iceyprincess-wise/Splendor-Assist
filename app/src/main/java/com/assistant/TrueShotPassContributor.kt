package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.PassMode
import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * TrueShotPassContributor (hybrid PassMode, slice C).
 *
 * Truthful definition: there is NO shot-pass button in eFootball.
 * This is a target-locked DRIVEN pass (a PASS action, not a SHOT) —
 * a longer, harder pass to a named receiver, for distance TruePass
 * would under-hit.
 *
 * Honest limit: PA1 + Smart Assist still re-pick the receiver in
 * game, so this is a driven-pass suggestion, not a hit guarantee.
 * The mode/target identity it carries (DIRECT_TO_TARGET + the
 * receiver id) is what lets AimMotion use the target's real velocity
 * instead of null — it does not force the game to pick that receiver.
 *
 * Gates like TruePass (trusted, hasBall, viableLaneCount > 0) plus
 * distance from ball to pass target > 250 px: driven passes need
 * distance; short passes stay TruePass's.
 */
object TrueShotPassContributor : GameplayContributor {
    override val engineName = "TrueShotPass"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "TrueShotPass",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.viableLaneCount > 0

    private const val MIN_DRIVEN_DISTANCE_PX = 250f

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall || frame.viableLaneCount <= 0) return null

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val passTarget = world.passTarget
        if (!passTarget.valid) return null
        val distToTarget = hypot(
            (passTarget.targetX - world.ball.x).toDouble(),
            (passTarget.targetY - world.ball.y).toDouble()
        ).toFloat()
        if (distToTarget <= MIN_DRIVEN_DISTANCE_PX) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null } ?: return null
        if (System.currentTimeMillis() - scene.timestamp !in 0L..250L) return null
        val players = scene.trackedPlayers
        val size = players.size

        // Pick the receiver like TruePassContributor does: the
        // targetId player when fresh, else the nearest
        // teammate to the pass target.
        var bestReceiver: TrackedPlayer? = null
        var minDistance = Float.MAX_VALUE
        val targetId = passTarget.receiverId
        if (targetId != null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.id == targetId && p.isUserTeam && !p.isGoalkeeper &&
                    p.lastSeenFrame == scene.frameNumber
                ) {
                    bestReceiver = p
                    minDistance = hypot(
                        (p.x - passTarget.targetX).toDouble(),
                        (p.y - passTarget.targetY).toDouble()
                    ).toFloat()
                    break
                }
            }
        }
        if (bestReceiver == null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber) {
                    val d = hypot((p.x - passTarget.targetX).toDouble(), (p.y - passTarget.targetY).toDouble()).toFloat()
                    if (d < minDistance) {
                        minDistance = d
                        bestReceiver = p
                    }
                }
            }
        }
        if (bestReceiver == null) return null

        var nearestDefender: TrackedPlayer? = null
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

        val r = TrueTargetPassingEngine.optimizeWithAdvancedTactics(
            world.ball.x, world.ball.y,
            bestReceiver.x, bestReceiver.y,
            bestReceiver.velocityXPerSecond, bestReceiver.velocityYPerSecond,
            world.defenderDensity,
            nearestDefender?.x, nearestDefender?.y
        )

        // Distance-calibrated power: a driven pass travels ~750 px/s,
        // clamped to the 45–120 ms gesture window.
        val durationHintMs = ((distToTarget / 750f) * 1000f).coerceIn(45f, 120f).toLong()
        // The 0.8 keeps this from outranking TruePass blindly: the
        // driven pass is the longer, riskier option for the same lane.
        val authority = ((1f - r.interceptionRisk) * passTarget.bestLaneConfidence * 0.8f).coerceIn(0f, 1f)

        return com.assistant.runtime.ActionIntent(
            intent = com.assistant.runtime.ActionIntentType.PASS,
            actionClass = ActionClass.PASS,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = r.correctedX,
            targetY = r.correctedY,
            durationHintMs = durationHintMs,
            targetEntityId = bestReceiver.id,
            mode = PassMode.DIRECT_TO_TARGET,
            actionPhase = world.controlledPlayer?.actionPhase ?: com.assistant.runtime.ActionPhase.UNKNOWN,
            expectedEffect = "driven-long-pass"
        ).toContribution()
    }
}
