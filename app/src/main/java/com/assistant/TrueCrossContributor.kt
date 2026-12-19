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
        if (!frame.goalDetected) return null
        if (frame.viableLaneCount <= 0 && frame.bestLaneConfidence <= 0f) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
        val receiver = scene?.trackedPlayers
            ?.filter { it.isUserTeam && !it.isGoalkeeper }
            ?.minByOrNull {
                hypot(
                    (it.x - frame.passTargetX).toDouble(),
                    (it.y - frame.passTargetY).toDouble()
                )
            }

        val goalCX = (frame.goalLeftX + frame.goalRightX) * 0.5f
        val goalCY = (frame.goalTopY + frame.goalBottomY) * 0.5f

        val result = TrueCrossEngine.compute(
            frame.ballX, frame.ballY,
            receiver?.x ?: frame.passTargetX,
            receiver?.y ?: frame.passTargetY,
            receiver?.velocityXPerSecond ?: 0f,
            receiver?.velocityYPerSecond ?: 0f,
            goalCX, goalCY,
            frame.bestLaneConfidence.coerceAtLeast(0.1f)
        ) ?: return null

        val boost = if (frame.enabled) 0.14f else 0f
        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.CROSS,
            targetX = result.targetX,
            targetY = result.targetY,
            authority = (result.confidence + boost).coerceIn(0f, 1f),
            confidence = frame.confidence,
            durationHintMs = 42L,
            // Hybrid PassMode (slice B): mode comes from the engine
            // (DIRECT_TO_TARGET when the predicted point is used as-is,
            // INTO_SPACE when blended toward goal); receiver id tags the
            // contribution for the consumer.
            targetEntityId = receiver?.id,
            mode = result.mode
        )
    }
}
