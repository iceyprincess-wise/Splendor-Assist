package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame

object SupportContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Support", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)
    override val engineName = "Support"
    override val capabilities = setOf(EngineCapability.SUPPORT, EngineCapability.MOVEMENT)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.viableLaneCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // Support run: fire when our team has possession (hasBall == true)
        // and viable passing/support space exists.
        if (!frame.trusted || !frame.hasBall) return null
        if (frame.viableLaneCount <= 0) return null
        val targetX = frame.passTargetX.coerceAtLeast(0f)
        val targetY = frame.passTargetY.coerceAtLeast(0f)
        if (targetX <= 0f && targetY <= 0f) return null

        // Authority: blend lane confidence with share of lanes that are viable
        val laneShare = frame.viableLaneCount.toFloat() /
                        frame.laneCount.toFloat().coerceAtLeast(1f)
        val authority = (frame.bestLaneConfidence * 0.65f + laneShare * 0.35f)
                        .coerceIn(0f, 1f)

        return EngineContribution(
            engine          = engineName,
            actionClass     = ActionClass.MOVE,
            targetX         = targetX,
            targetY         = targetY,
            authority       = authority,
            confidence      = frame.confidence,
            durationHintMs  = 40L
        )
    }
}
