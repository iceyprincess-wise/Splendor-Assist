package com.assistant.contributors

import com.assistant.ShotTypeEngine
import com.assistant.runtime.*
import kotlin.math.hypot

/*
 * Shot contributor (Task C item (d) - previously deferred, now unblocked).
 *
 * This engine was deliberately NOT onboarded until the frame carried the
 * goal detector's real output. It aims only at coordinates the vision
 * pipeline actually produced:
 *
 *  - fires only when the goal frame is DETECTED this frame (real box, real
 *    confidence), we have the ball, and the ball is within shooting range
 *    of the goal it can see;
 *  - aim point is INSIDE the detected goal mouth, biased toward the half
 *    away from the goalkeeper when the keeper is visible, straight at the
 *    center when not;
 *  - silent otherwise. No goal in view = no shot. Ever.
 */
object ShotContributor : GameplayContributor {
    override val engineName = "Shot"
    override val capabilities = setOf(EngineCapability.ATTACK)

    private const val MIN_GOAL_CONFIDENCE = 0.30f
    // SPLENDOR_P12_T4_SHOT_RANGE: 620px was never normalized, so the
    // effective shooting range changed with capture size. Same 620px at a
    // 1080px-wide capture, scaled by the live capture width.
    private const val MAX_SHOT_RANGE_FRACTION_OF_WIDTH = 620f / 1080f
    private const val MOUTH_INSET = 0.18f // keep the aim inside the posts

        // SPLENDOR_V43_FAST_GATE
    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && frame.hasBall && frame.goalDetected

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // No68-F-D14: contribute() used to depend on fastGate() to make
        // possessionWeight/trustWeight 1.0 (fluidMultiplier was always 1.0
        // via the registry). Enforce the preconditions here instead, so a
        // direct call cannot emit a zero-authority SHOT, and drop the dead
        // weights.
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val goal = world.goal
        if (!frame.hasBall || !frame.trusted) return null
        if (world.confidence < 0.05f) return null
        if (!goal.detected) return null
        if (goal.confidence < MIN_GOAL_CONFIDENCE) return null
        if (goal.width <= 1f) return null
        if (!goal.inAttackDirection) return null

        val range = hypot(
            goal.centerX - world.ball.x,
            goal.centerY - world.ball.y
        )
        val maxRange = if (world.captureWidth > 0f) MAX_SHOT_RANGE_FRACTION_OF_WIDTH * world.captureWidth else 620f
        if (range > maxRange) return null

        // Aim inside the mouth, away from the keeper if we can see one.
        val inset = goal.width * MOUTH_INSET
        val leftAim = goal.leftX + inset
        val rightAim = goal.rightX - inset
        var aimX = when {
            !goal.goalkeeperVisible -> goal.centerX
            goal.goalkeeperX <= goal.centerX -> rightAim
            else -> leftAim
        }
        val goalHeight = (goal.bottomY - goal.topY).coerceAtLeast(1f)
        var aimY = (goal.bottomY - goalHeight * 0.15f).coerceIn(goal.topY, goal.bottomY)

        val proximity = (1f - range / maxRange).coerceIn(0f, 1f)
        val keeperBonus = if (goal.goalkeeperVisible) 0.15f else 0f
        var authority =
            (0.35f + 0.35f * proximity + 0.15f * goal.confidence + keeperBonus)
                .coerceIn(0f, 1f)

        val shotType = ShotTypeEngine.select(frame, aimX, aimY)
        aimX = shotType?.aimX ?: aimX
        aimY = shotType?.aimY ?: aimY
        val durationHint = antiLatency.cleanseDuration(shotType?.durationHintMs ?: 112L, isDiscreteTap = false)

        if (frame.matchStateKnown && frame.matchPhase == MatchPhase.LATE) {
            authority = when {
                frame.matchScoreFor < frame.matchScoreAgainst -> (authority + 0.10f).coerceIn(0f, 1f)
                frame.matchScoreFor > frame.matchScoreAgainst -> (authority - 0.05f).coerceIn(0f, 1f)
                else -> authority
            }
        }

        return ActionIntent(
            intent = ActionIntentType.SHOT,
            actionClass = ActionClass.SHOT,
            sourceEngine = engineName,
            confidence = minOf(world.confidence, goal.confidence).coerceIn(0f, 1f),
            urgency = authority,
            authority = authority,
            targetX = aimX.coerceIn(0f, world.captureWidth),
            targetY = aimY.coerceIn(0f, world.captureHeight),
            durationHintMs = durationHint,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "shot-open-corner"
        ).toContribution()
    }

    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "Shot",
        maxFrameAgeMs = 105L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false
    )
}
