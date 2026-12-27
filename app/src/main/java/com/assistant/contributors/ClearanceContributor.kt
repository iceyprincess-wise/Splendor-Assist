package com.assistant.contributors

import com.assistant.ClearanceEngine
import com.assistant.runtime.*

/*
 * G-I — Clearance contributor.
 *
 * Under pressure in our own third with the ball: clear it upfield
 * toward the touchline (ClearanceEngine's target). SHOT-class: a
 * clearance is a kick toward a target, and the shoot button is the
 * kick input (requiredControlSlot routes SHOT from slot 2 like any
 * shot). High authority (0.80) — when the clearance window is open,
 * keeping the ball is already lost; the clearance outranks recycling
 * possession. Silent when not under pressure: no hoofing without cause.
 */
object ClearanceContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Clearance", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "Clearance"
    override val capabilities = setOf(EngineCapability.DEFENSE, EngineCapability.ATTACK)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val decision = ClearanceEngine.decide(frame)
        if (!decision.clear) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        return ActionIntent(
            intent = ActionIntentType.CLEAR,
            actionClass = ActionClass.SHOT,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = 0.80f,
            authority = 0.80f,
            targetX = decision.targetX.coerceIn(0f, world.captureWidth),
            targetY = decision.targetY.coerceIn(0f, world.captureHeight),
            durationHintMs = 35L,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "clearance-upfield"
        ).toContribution()
    }
}
