package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.hypot

object TrueCrossContributor : GameplayContributor {
    override val engineName = "TrueCross"
    override val capabilities = setOf(EngineCapability.ATTACK, EngineCapability.PASSING)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "TrueCross",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.goalDetected &&
            (frame.viableLaneCount > 0 || frame.bestLaneConfidence > 0f)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        if (!world.goal.detected) return null
        if (world.passTarget.viableLaneCount <= 0 && world.passTarget.bestLaneConfidence <= 0f) return null
        if (!world.passTarget.valid) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
        val receiver = scene?.trackedPlayers
            ?.filter { it.isUserTeam && !it.isGoalkeeper }
            ?.minByOrNull {
                hypot(
                    (it.x - world.passTarget.targetX).toDouble(),
                    (it.y - world.passTarget.targetY).toDouble()
                )
            }

        val result = TrueCrossEngine.compute(
            world.ball.x, world.ball.y,
            receiver?.x ?: world.passTarget.targetX,
            receiver?.y ?: world.passTarget.targetY,
            receiver?.velocityXPerSecond ?: 0f,
            receiver?.velocityYPerSecond ?: 0f,
            world.goal.centerX, world.goal.centerY,
            world.passTarget.bestLaneConfidence.coerceAtLeast(0.1f)
        ) ?: return null

        val boost = if (frame.enabled) 0.14f else 0f
        val authority = (result.confidence + boost).coerceIn(0f, 1f)
        return ActionIntent(
            intent = ActionIntentType.CROSS,
            actionClass = ActionClass.CROSS,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = result.targetX,
            targetY = result.targetY,
            durationHintMs = 42L,
            targetEntityId = receiver?.id ?: world.passTarget.receiverId,
            mode = result.mode,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "true-cross-to-box"
        ).toContribution()
    }
}
