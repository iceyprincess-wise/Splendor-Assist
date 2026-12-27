package com.assistant.contributors
import com.assistant.NativePorts

import com.assistant.runtime.*

object KeeperBiasContributor : GameplayContributor {
    override val engineName = "KeeperBias"
    override val capabilities = setOf(EngineCapability.KEEPER)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "KeeperBias",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        emergencyExempt = true
    )

    private val outBufferLocal = ThreadLocal.withInitial { FloatArray(4) }

    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val decision = ThreatPriorityContributor.decisionOf(frame) ?: return null

        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val outBuffer = outBufferLocal.get() ?: FloatArray(4)
        outBuffer.fill(0f)
        NativePorts.keeper(
            decision.zone.ordinal,
            decision.direction.ordinal,
            decision.priority,
            world.ball.x.coerceAtLeast(0f),
            world.ball.y.coerceAtLeast(0f),
            outBuffer
        )

        if (outBuffer[0] < 0.5f) return null // Invalid gate

        val w = world.captureWidth
        val h = world.captureHeight
        val authority = outBuffer[3].coerceIn(0f, 1f)

        return ActionIntent(
            intent = ActionIntentType.GK_ACTION,
            actionClass = ActionClass.KEEPER,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = outBuffer[1].coerceIn(0f, w),
            targetY = outBuffer[2].coerceIn(0f, h),
            durationHintMs = antiLatency.cleanseDuration(28L, isDiscreteTap = false),
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "gk-bias-position"
        ).toContribution()
    }
}
