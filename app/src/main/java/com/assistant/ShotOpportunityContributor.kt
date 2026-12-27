package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*

object ShotOpportunityContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ShotOpportunity", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "ShotOpportunity"
    override val capabilities = setOf(EngineCapability.ATTACK)
    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.goalDetected

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val goal = world.goal
        if (!goal.detected) return null
        if (!goal.inAttackDirection) return null
        val goalDistance = hypot(goal.centerX - world.ball.x, goal.centerY - world.ball.y)
        val r = ShotOpportunityAnalysisEngine.analyze(goalDistance, world.defenderDensity)
        if (r.openSideScore <= 0f) return null
        if (goal.width <= 1f) return null
        val inset = goal.width * 0.18f
        val leftAim = goal.leftX + inset
        val rightAim = goal.rightX - inset
        val aimX = when {
            !goal.goalkeeperVisible -> goal.centerX
            goal.goalkeeperX <= goal.centerX -> rightAim
            else -> leftAim
        }
        val goalHeight = (goal.bottomY - goal.topY).coerceAtLeast(1f)
        val lowAimY = (goal.bottomY - goalHeight * 0.15f).coerceIn(goal.topY, goal.bottomY)
        val durationHintMs = ShotTypeEngine.select(frame, aimX, lowAimY)?.durationHintMs ?: 35L
        val authority = (r.openSideScore / 4f).coerceIn(0f, 1f)
        return ActionIntent(
            intent = ActionIntentType.SHOT,
            actionClass = ActionClass.SHOT,
            sourceEngine = engineName,
            confidence = r.confidence.coerceIn(0f, 1f),
            urgency = authority,
            authority = authority,
            targetX = aimX.coerceIn(0f, world.captureWidth),
            targetY = lowAimY.coerceIn(0f, world.captureHeight),
            durationHintMs = durationHintMs,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "shot-open-side-opportunity"
        ).toContribution()
    }
}
