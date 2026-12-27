package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*




























object CrossContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Cross", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "Cross"
    override val capabilities = setOf(EngineCapability.ATTACK, EngineCapability.PASSING)

    // No67-D28: a cross needs the ball (as CrossDelivery requires); without
    // the gate this fired on defending frames and could win via the ConAI
    // fallback. Minimum lane confidence matches CrossDelivery (0.30).
    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && frame.hasBall && frame.viableLaneCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        if (frame.viableLaneCount <= 0) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        if (!world.passTarget.valid) return null
        if (world.passTarget.bestLaneConfidence < 0.30f) return null

        val strength = (world.passTarget.bestLaneConfidence * 100f).toInt().coerceIn(0, 100)
        val result = CrossPrecisionEngine.calculate(
            world.passTarget.targetX,
            world.passTarget.targetY,
            strength
        )
        val authority = result.confidence.coerceIn(0f, 1f)

        return com.assistant.runtime.ActionIntent(
            intent = com.assistant.runtime.ActionIntentType.CROSS,
            actionClass = ActionClass.CROSS,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = result.crossX.coerceAtLeast(0f),
            targetY = result.crossY.coerceAtLeast(0f),
            durationHintMs = 45L,
            targetEntityId = world.passTarget.receiverId,
            actionPhase = world.controlledPlayer?.actionPhase ?: com.assistant.runtime.ActionPhase.UNKNOWN,
            expectedEffect = "cross-precision-delivery"
        ).toContribution()
    }
}

/* ========
DashAnchorContributor
======== */
