package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*





import kotlin.math.hypot






















object ForwardRunContributor : GameplayContributor {
    override val engineName = "ForwardRun"
    override val capabilities = setOf(EngineCapability.MOVEMENT, EngineCapability.ATTACK)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ForwardRun",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.viableLaneCount > 0
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        // Without a viable lane, passTargetX/Y = 0 → hypot(0-ballX, 0-ballY) is
        // distance to screen corner — a corrupted input to the engine.
        if (frame.viableLaneCount <= 0) return null
        val s = (frame.bestLaneConfidence * 100f).toInt().coerceIn(0, 100)
        val r = ForwardRunOpportunityEngine.evaluate(s)
        // Run TOWARD the open lane, not back to ballX/ballY (zero-movement).
        val targetX = frame.passTargetX.coerceAtLeast(0f)
        val targetY = frame.passTargetY.coerceAtLeast(0f)
        // Authority scaling (fixed 2026-11-24, was /10): runBoost is 1.0-1.8
        // (ForwardRunOpportunityEngine: 1 + laneConfidence*0.8), so /2 maps it
        // to 0.50-0.90 — the same band as Dribble (0.45/0.55) and Evade.
        // The old /10 gave 0.10-0.18, near-inert in arbitration.
        return EngineContribution(engineName, ActionClass.MOVE,
            targetX, targetY,
            (r.runBoost / 2f).coerceIn(0f, 1f), r.confidence.coerceIn(0f, 1f), 38L)
    }
}

/* ========
InstantInterceptContributor
======== */
