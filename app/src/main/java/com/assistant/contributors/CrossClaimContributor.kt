package com.assistant.contributors

import com.assistant.overlay.interceptor.*
import com.assistant.runtime.*

/* Cross-claim keeper action. Contributes only when the engine asks for
   something other than HOLD, and only when collision risk permits a claim. */
object CrossClaimContributor : GameplayContributor {
    override val engineName = "CrossClaim"
    override val capabilities = setOf(EngineCapability.KEEPER, EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "CrossClaim",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        emergencyExempt = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val decision = ThreatPriorityContributor.decisionOf(frame) ?: return null

        val action = try { CrossClaimEngine.evaluate(decision) } catch (_: Throwable) { null }
            ?: return null
        if (action == CrossAction.HOLD) return null

        // No66-D2: allowClaim is LOW || MEDIUM (HIGH vetoes) — the same
        // predicate the router's CLAIM gate uses. A CROSS claim is always
        // MEDIUM live (BOX zone + pri>=100), never LOW.
        val claimAllowed = try {
            CollisionAvoidanceEngine.allowClaim(CollisionAvoidanceEngine.evaluate(decision))
        } catch (_: Throwable) { false }
        if (!claimAllowed) return null

        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val authority = (decision.priority / 150f).coerceIn(0f, 1f)
        return ActionIntent(
            intent = ActionIntentType.GK_ACTION,
            actionClass = ActionClass.KEEPER,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = world.ball.x.coerceAtLeast(0f),
            targetY = world.ball.y.coerceAtLeast(0f),
            durationHintMs = 32L,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "gk-cross-claim"
        ).toContribution()
    }
}
