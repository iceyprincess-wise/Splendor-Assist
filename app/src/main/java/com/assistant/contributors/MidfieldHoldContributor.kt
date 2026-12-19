package com.assistant.contributors

import com.assistant.DefensiveStanceProducer
import com.assistant.runtime.*

/*
 * Midfield hold contributor (queue item 5, batch midfield; D17/D21).
 *
 * Drives the controlled player back to the midfield line when the
 * midfield is BROKEN (stretched past the tight shape Ed set in D14),
 * so the team holds its shape instead of chasing. Follows the
 * Marking pattern exactly: reads the published frame fields, resolves
 * the controlled id, emits ONE EngineContribution through the ordinary
 * contributor path — the app drives ONE controlled player and there is
 * no second input stream, so the hold steers that player.
 *
 * Gate (ALL must hold): frame trusted, we do NOT have the ball, and
 * a midfield is known — the MEASURED line (MidfieldLineEngine, via
 * the frame) is primary; the STANCE-derived midfield
 * (DefensiveStanceProducer, the D14 numbers wired onto the frame by
 * FrameAssembler) is the fallback when no measured line was found
 * this frame. A named dragged-out midfielder (midfieldDragOut-
 * DefenderId) or a held drag-out (dragOutHeld) also opens the gate:
 * the cover target is the named gap, not the line, so no line is
 * needed for those branches. BROKEN is either half:
 *   - spread: the midfield spread exceeds the capture width times
 *     DefensiveStanceProducer.MAX_MIDFIELD_SPREAD_FRACTION — the D14
 *     0.30 constant, imported, never re-tuned and never duplicated.
 *   - compactness: the midfield compactness exceeds 0.55 with a
 *     non-zero compactness confidence. 0.55 is the spread-out bar the
 *     pressing recogniser already uses for this same native quantity
 *     (PressingRecognitionEngine.kt:136) — reused here as stated
 *     tuning, not a new threshold. The confidence leg keeps a
 *     zero-confidence reading from holding the player.
 * Both halves are live readers of their fields — that is what makes
 * the compactness engine fully effective, not log-only.
 *
 * D17 DRAG-OUT ANSWER, in ladder order (first match wins):
 *   1. dragOutHeld (D21 YIELD): return null. The defensive line is
 *      broken and DefenseContributor already drives the controlled
 *      man to the vacated slot (frame.dragOutGapX) at authority
 *      defenderDensity. MidfieldHold's old fixed 0.60 stole that man
 *      whenever defenderDensity < 0.60 — the authority ladder is
 *      situational, not hard-coded: while the line is broken the
 *      defensive cover owns the one controlled player, full stop.
 *   2. Midfielder dragged out (D17b + D17c): frame.midfieldDragOut-
 *      DefenderId != -1 names the man whose slot is vacated and
 *      frame.midfieldDragOutGapX names the slot X. Drive the
 *      controlled man to that slot (COVER mode). This fires even when
 *      the spread/compactness halves do NOT trip BROKEN — a man who
 *      leaves the band stops widening the spread, so leaving the band
 *      must not hide him; the flag names him. Engine side:
 *      MidfieldLineEngine.compute(..., draggedOutId) extends the
 *      spread with the named man when a caller passes him, so the
 *      spread half trips too once wired.
 *   3. Defender dragged out, mild (D17a): frame.draggedOutDefenderId
 *      != -1 while dragOutHeld is false (the severe case already
 *      yielded in branch 1). A midfielder drops toward the gap: the
 *      target X is the mean of the line mean and the gap X
 *      (frame.dragOutGapX), clamped into the union of the line range
 *      and the gap — biased toward the gap, not just the line mean
 *      (COVER mode). With no line known the target is the gap alone.
 *   4. Plain broken hold: X = the midfield line averageX clamped
 *      into [minX, maxX] (the HomePositionProducer pattern — return
 *      to the tight line in your own lateral lane); in fallback, X =
 *      the stance-derived midfieldX (already clamped to the capture
 *      by the producer). Y = the controlled player's CURRENT Y (lane
 *      preserved, not invented): the controlled entity is
 *      frame.defenderId when the world store names one, else the
 *      teammate nearest the ball (the Marking pattern); with no
 *      teammate on the frame there is nobody to steer and the
 *      contributor offers nothing.
 *
 * Class is DEFEND, not a movement-class offer: the arbitration trace
 * (ConAIEngine) proves a movement-class offer while defending wins
 * only when no DEFEND/KEEPER offer has authority >= 0.25 and is then
 * scaled 0.35 — a hold that must move the defender while defending
 * has to be DEFEND. Authority is 0.60f FIXED (stated unmeasured
 * tuning, needs live-play calibration): it beats Marking's 0.55, and
 * loses to Defense whenever defenderDensity > 0.60. defenseMode is
 * HOLD for the plain hold, COVER for both drag-out covers.
 * confidence is the frame confidence; durationHintMs is 40L (Marking
 * precedent).
 */
object MidfieldHoldContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MidfieldHold", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)
    override val engineName = "MidfieldHold"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall &&
            (frame.midfieldFound || frame.stanceMidfieldFound ||
                frame.midfieldDragOutDefenderId != -1 || frame.dragOutHeld)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return null
        // D21: the defensive gap repair owns the controlled man while
        // the line is broken. Yield unconditionally — no authority we
        // could offer beats the cover without risking the steal, and
        // there is only one controlled player.
        if (frame.dragOutHeld) return null
        val measured = frame.midfieldFound
        if (!measured && !frame.stanceMidfieldFound &&
            frame.midfieldDragOutDefenderId == -1 &&
            frame.draggedOutDefenderId == -1
        ) return null
        val controlled = frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
            ?: frame.entities.filter { it.teammate }.minByOrNull { e ->
                (e.x - frame.ballX) * (e.x - frame.ballX) +
                    (e.y - frame.ballY) * (e.y - frame.ballY)
            } ?: return null
        val controlledY = controlled.y.coerceIn(0f, frame.captureHeight)
        // D17b/D17c: cover the dragged-out midfielder's vacated slot.
        // Fires on the flag alone — spread/compactness need not trip.
        if (frame.midfieldDragOutDefenderId != -1 && frame.midfieldDragOutGapX.isFinite()) {
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = frame.midfieldDragOutGapX.coerceIn(0f, frame.captureWidth),
                targetY = controlledY,
                authority = 0.60f,
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = controlled.id,
                defenseMode = DefenseMode.COVER
            )
        }
        val lineX = if (measured) {
            frame.midfieldLineX.coerceIn(frame.midfieldMinX, frame.midfieldMaxX)
                .coerceIn(0f, frame.captureWidth)
        } else {
            frame.stanceMidfieldX.coerceIn(0f, frame.captureWidth)
        }
        // D17a: a defender dragged out (mild — the severe case yielded
        // above) pulls a midfielder toward the gap: bias the hold
        // target toward the gap X instead of the bare line mean.
        if (frame.draggedOutDefenderId != -1 && frame.dragOutGapX.isFinite()) {
            val gapX = frame.dragOutGapX.coerceIn(0f, frame.captureWidth)
            val targetX = if (measured || frame.stanceMidfieldFound) {
                // Union range: the measured [minX, maxX] when a measured
                // line exists, else the [line, gap] span for the stance
                // fallback (which carries no min/max of its own).
                val lo = if (measured) minOf(frame.midfieldMinX, gapX) else minOf(lineX, gapX)
                val hi = if (measured) maxOf(frame.midfieldMaxX, gapX) else maxOf(lineX, gapX)
                ((lineX + gapX) * 0.5f).coerceIn(lo, hi).coerceIn(0f, frame.captureWidth)
            } else {
                gapX
            }
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = targetX,
                targetY = controlledY,
                authority = 0.60f,
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = controlled.id,
                defenseMode = DefenseMode.COVER
            )
        }
        val spread = if (measured) frame.midfieldSpread else frame.stanceMidfieldSpread
        val brokenBySpread = spread >
            frame.captureWidth * DefensiveStanceProducer.MAX_MIDFIELD_SPREAD_FRACTION
        val brokenByCompactness = measured &&
            frame.midfieldCompactness > 0.55f && frame.midfieldConfidence > 0f
        if (!brokenBySpread && !brokenByCompactness) return null
        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.DEFEND,
            targetX = lineX,
            targetY = controlledY,
            authority = 0.60f,
            confidence = frame.confidence,
            durationHintMs = 40L,
            targetEntityId = controlled.id,
            defenseMode = DefenseMode.HOLD
        )
    }
}
