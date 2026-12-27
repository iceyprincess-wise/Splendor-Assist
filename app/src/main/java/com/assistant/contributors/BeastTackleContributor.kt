package com.assistant.contributors

import com.assistant.BeatenPresserTracker
import com.assistant.BeastTackleEngine
import com.assistant.runtime.*

/*
 * G-N — Beast Tackle contributor (rough play, Ed D11 / §7).
 *
 * Offers a hard tackle (DEFEND, authority 0.90, 20 ms) ONLY when
 * BeastTackleEngine's window is open — which already includes the
 * foul-risk gate (no from-behind, no last-man, no own-box) and the
 * D14 tight-line guard (carrier ahead of the tight line, presser is
 * the designated presser; the line holders never leave). When the
 * window is closed the contributor is silent and the ordinary press
 * owns the frame. A foul that earns a card is a loss, so the gate —
 * not the aggression — is the authority here.
 *
 * TACKLE TAP (2026-11-29): the offer is a real tap of the Tackle
 * button — ActionClass.TACKLE, slot 2 (same button as Shoot in
 * attack), gated on slot 2 trained like SHOT. D2/D14: the shared
 * beaten tracker suppresses the window for 4 frames (200 ms) after
 * a lost duel, so a missed tap is not re-offered next frame.
 */
object BeastTackleContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "BeastTackle", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "BeastTackle"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val window = BeastTackleEngine.window(frame)
        if (!window.open) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        return ActionIntent(
            intent = ActionIntentType.TACKLE,
            actionClass = ActionClass.TACKLE,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = 0.90f,
            authority = 0.90f,
            targetX = world.ball.x.coerceAtLeast(0f),
            targetY = world.ball.y.coerceAtLeast(0f),
            durationHintMs = 20L,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "standing-tackle-win-ball"
        ).toContribution()
    }

    override fun reset() {
        BeatenPresserTracker.reset()
    }
}
