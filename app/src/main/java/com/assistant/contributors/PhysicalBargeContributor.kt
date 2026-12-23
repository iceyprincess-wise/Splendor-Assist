package com.assistant.contributors

import com.assistant.BeatenPresserTracker
import com.assistant.PhysicalBargeEngine
import com.assistant.runtime.*

/*
 * G-M — Physical Barge contributor.
 *
 * When the barge window is open (presser inside contact distance of
 * a carrier-paced ball, approach not from behind), offer a DEFEND
 * contribution with barge=true toward the carrier. The barge flag
 * (EngineContribution.barge) is the Q68-31 channel: RuntimeDecisionLoop
 * .chooseRequest renders it as a short, hard swipe (duration clamped
 * to <= 20 ms) instead of an ordinary DEFEND drag. Authority 0.75 —
 * a barge is a committed physical challenge, not a jog. Silent when
 * the window is closed: no barge without contact range, no barge from
 * behind (that is a foul, and the foul-risk gate in BeastTackleEngine
 * owns that judgement).
 *
 * TACKLE TAP (2026-11-29): at contact distance the honest actuation
 * is the Tackle button, not a joystick swipe — the offer is now
 * ActionClass.TACKLE (slot 2, like SHOT). barge=true is kept: the
 * duration clamp (<= 20 ms) still applies and the flag still marks
 * the dispatch as a committed physical challenge in the log. D2/D14:
 * the shared beaten tracker suppresses the window for 4 frames
 * (200 ms) after a lost duel.
 */
object PhysicalBargeContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "PhysicalBarge", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "PhysicalBarge"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val window = PhysicalBargeEngine.window(frame)
        if (!window.open) return null
        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.TACKLE,
            targetX = frame.ballX.coerceAtLeast(0f),
            targetY = frame.ballY.coerceAtLeast(0f),
            authority = 0.75f,
            confidence = frame.confidence,
            durationHintMs = 20L,
            barge = true
        )
    }

    override fun reset() {
        BeatenPresserTracker.reset()
    }
}
