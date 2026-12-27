package com.assistant.contributors

import com.assistant.CrossVariantEngine
import com.assistant.runtime.*

import kotlin.math.hypot

/*
 * Cross-delivery contributor (Task C item (d) - previously deferred, now
 * unblocked by real goal data in the frame).
 *
 * A cross is a pass whose target is in front of the DETECTED goal. This
 * engine therefore requires BOTH real facts at once:
 *  - a viable lane with a real computed target (same source PassLane uses);
 *  - a detected goal frame, with the lane's target actually landing in the
 *    box region in front of it (within 1.5 goal-widths of the goal center).
 *
 * When both hold, it outranks a plain pass (delivering into the box beats
 * recycling possession); when either is missing it stays silent and lets
 * PassLane or ShotContributor own the frame. Distance gate keeps it from
 * double-claiming point-blank situations that are really shots.
 */
object CrossDeliveryContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "CrossDelivery", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "CrossDelivery"
    override val capabilities = setOf(EngineCapability.ATTACK, EngineCapability.PASSING)

    private const val MIN_LANE_CONFIDENCE = 0.30f
    private const val MIN_GOAL_CONFIDENCE = 0.25f
    private const val BOX_REACH_GOAL_WIDTHS = 1.5f
    private const val MIN_CROSS_DISTANCE_PX = 180f

        // SPLENDOR_V43_FAST_GATE
    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && frame.hasBall && frame.goalDetected && frame.viableLaneCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val pass = world.passTarget
        val goal = world.goal
        if (!pass.valid || pass.viableLaneCount <= 0) return null
        if (pass.bestLaneConfidence < MIN_LANE_CONFIDENCE) return null
        if (!goal.detected || goal.confidence < MIN_GOAL_CONFIDENCE) return null
        if (goal.width <= 1f) return null

        // The lane target must land in the box region in front of the goal.
        val reach = goal.width * BOX_REACH_GOAL_WIDTHS
        val targetToGoal = hypot(
            pass.targetX - goal.centerX,
            pass.targetY - goal.centerY
        )
        if (targetToGoal > reach) return null

        // Point-blank delivery is a shot's frame, not a cross's.
        val ballTravel = hypot(
            pass.targetX - world.ball.x,
            pass.targetY - world.ball.y
        )
        if (ballTravel < MIN_CROSS_DISTANCE_PX) return null

        // Delivering closer to the goal centre is worth more (boxCloseness); zone balance is not an input here.
        val boxCloseness = (1f - targetToGoal / reach).coerceIn(0f, 1f)
        val authority =
            (0.40f + 0.30f * boxCloseness + 0.20f * pass.bestLaneConfidence)
                .coerceIn(0f, 1f)

        // G-H (batch 4): cross-variant selection — low / driven / early /
        // floated, from box occupancy + crosser position + near/far post.
        // The variant moves the target INSIDE the box region only and
        // adjusts the duration. shootingViable is the D8 SHOT cross
        // type (a viable shooting lane), the frame's own signal.
        val variant = CrossVariantEngine.select(
            frame,
            pass.targetX,
            pass.targetY,
            shootingViable = frame.crossType == CrossType.SHOT
        )
        val finalTargetX = (variant?.targetX ?: pass.targetX).coerceAtLeast(0f)
        val finalTargetY = (variant?.targetY ?: pass.targetY).coerceAtLeast(0f)
        val durationHint = variant?.durationHintMs ?: 50L
        val confidence = (world.confidence *
            (0.5f * pass.bestLaneConfidence + 0.5f * goal.confidence))
            .coerceIn(0f, 1f)

        return ActionIntent(
            intent = ActionIntentType.CROSS,
            actionClass = ActionClass.CROSS,
            sourceEngine = engineName,
            confidence = confidence,
            urgency = authority,
            authority = authority,
            targetX = finalTargetX,
            targetY = finalTargetY,
            durationHintMs = durationHint,
            targetEntityId = pass.receiverId,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "cross-delivery-variant"
        ).toContribution()
    }
}
