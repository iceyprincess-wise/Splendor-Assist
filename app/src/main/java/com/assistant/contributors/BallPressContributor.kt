package com.assistant.contributors

import com.assistant.BeatenPresserTracker
import com.assistant.StaminaEngine
import com.assistant.TackleTimingEngine
import com.assistant.runtime.*

/*
 * Out-of-possession press contributor (Task C item (d) onboarding).
 *
 * When we do not have the ball, the frame's ball position IS the pressing
 * target - no invented coordinates. Deliberately silent while user panic mode
 * is on and deliberately modest in authority (0.35–0.70); the keeper family
 * outranks it only when priority >= 105 (priority/150 >= 0.70).
 */
object BallPressContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "BallPress", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "BallPress"
    override val capabilities = setOf(EngineCapability.DEFENSE)

        // SPLENDOR_V43_FAST_GATE
    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted && !frame.hasBall && !frame.panic

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        if (frame.panic) return null // silent while user panic mode is on (frame.panic is the toggle, not a threat panic)
        // Pressing is only meaningful when both sides are actually visible.
        if (frame.playerCount <= 0 || frame.opponentCount <= 0) return null

        val outnumbered = frame.opponentCount > frame.playerCount
        val base = if (outnumbered) 0.45f else 0.35f

        // G-B (batch 4): stamina scales the press — a tired team presses
        // softer (scale in [0.55, 1.0], never silent). G-K (batch 4):
        // an open tackle window turns the press into a tackle at the
        // right moment — authority lifts toward 0.90 and the duration
        // shortens, so the press becomes the tackle instead of a jog.
        // D2/D14: a BEATEN presser offers nothing — not even the base
        // press (driving him at the ball again IS the blind re-offer).
        // The frame falls through to the cover/recovery path.
        // TACKLE TAP (2026-11-29): the tackle is a real tap of the
        // Tackle button (slot 2, same button as Shoot in attack) —
        // ActionClass.TACKLE routes from the slot centre, gated on
        // slot 2 trained, like SHOT. The base press stays a DEFEND
        // joystick drag: that drag IS the run at the carrier.
        val staminaScale = StaminaEngine.pressScale(frame)
        val tackle = TackleTimingEngine.window(frame)
        if (tackle.beaten) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val authority = if (tackle.open) {
            (0.55f + 0.35f * tackle.quality).coerceIn(0f, 1f)
        } else {
            (base + 0.25f * world.defenderDensity.coerceIn(0f, 1f)) * staminaScale
        }.coerceIn(0f, 1f)

        return ActionIntent(
            intent = if (tackle.open) ActionIntentType.TACKLE else ActionIntentType.PRESS,
            actionClass = if (tackle.open) ActionClass.TACKLE else ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = world.ball.x.coerceAtLeast(0f),
            targetY = world.ball.y.coerceAtLeast(0f),
            durationHintMs = if (tackle.open) 20L else 35L,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = if (tackle.open) "ball-press-tackle" else "ball-press-contain"
        ).toContribution()
    }

    override fun reset() {
        BeatenPresserTracker.reset()
    }
}
