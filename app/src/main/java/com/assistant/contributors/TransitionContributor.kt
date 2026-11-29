package com.assistant.contributors

import com.assistant.DefensiveStanceProducer
import com.assistant.runtime.*

/*
 * Transition contributor (D19 + D20 pivot).
 *
 * Tracks possession change across frames and answers it with a real
 * DEFEND offer. The app drives ONE controlled player and there is no
 * second input stream, so every branch steers that one player
 * (frame.defenderId when the world store names one, else the
 * teammate nearest the ball — the Marking pattern).
 *
 * STATE: one @Volatile last-frame hasBall (Boolean?, null = no frame
 * seen yet), held inside this contributor object — the same
 * @Volatile-private-var pattern AutoEngageContributor and
 * BodyWeightPressContributor already use. It advances ONLY in
 * contribute(), once per trusted frame, AFTER the branch decision
 * is computed from the previous value, so a frame can never eat its
 * own edge; reset() clears it. fastGate is frame.trusted alone so
 * contribute() runs on every trusted frame and no edge is missed
 * through a gate (the registry calls update() then contribute()
 * per contributor per trusted frame — GameplayEngineRegistry).
 * Untrusted frames are skipped by the registry, so the state can go
 * one frame stale across a trust gap; that is accepted, not hidden.
 * A single-frame hasBall flicker (ownership confidence wobble)
 * reads as a turnover — the flip is taken at face value, documented
 * here, and any debounce is a later tuning decision, not silently
 * baked in now.
 *
 * BRANCHES (first match wins, all real DEFEND offers with real
 * targets — no labels):
 *   1. JUST LOST (turnover: lastHasBall == true, now !hasBall):
 *      counter-press — drive the controlled player AT the ball
 *      (the carrier is on the ball; the nearest opponent to the
 *      ball is named as targetEntityId, the carrier). PRESS mode.
 *      Authority 0.55f, or defenderDensity * 0.9 (floored 0.05f,
 *      capped 0.55f) while the defensive line is broken (dragOutHeld)
 *      so the drag-out cover (authority defenderDensity,
 *      DefenseContributor) still owns the man then (D21 lesson).
 *   2. JUST REGAINED (lastHasBall == false, now hasBall): hold
 *      shape — drive the controlled player back to the midfield line
 *      (measured midfieldLineX, stanceMidfieldX fallback; own-Y
 *      lane preserved). HOLD mode. Authority 0.50f, same drag-out
 *      scaling as branch 1. Needs a midfield known; without one the
 *      branch offers nothing (but the state still advances).
 *   3. PIVOT (D20 — steady state, no fresh turnover, we HAVE the
 *      ball, shape intact): one midfielder holds between the lines
 *      linking defence to attack. Target X = the midpoint of the
 *      defensive line X (frame.defensiveLineX) and the midfield line
 *      X (frame.midfieldLineX), clamped inside that interval; Y =
 *      the controlled player's current Y. HOLD mode, authority
 *      0.45f. Gates, all required: a measured midfield
 *      (midfieldFound) AND a stance (stanceMidfieldFound — the
 *      defensive line X comes from the same stance producer, so the
 *      stance flag is what makes defensiveLineX real rather than its
 *      0f default) AND shape intact (midfield spread within the D14
 *      0.30 bound and compactness not tripped, same bars as
 *      MidfieldHoldContributor). GOALSIDE: the interval itself is
 *      goalside-bounded — the pivot never goes ahead of the midfield
 *      line nor behind the defensive line. When a goal IS detected
 *      (goalDetected — never an invented position), the target is
 *      additionally nudged up to 10% of the inter-line gap toward
 *      the detected goal centre X, but ONLY toward the defensive
 *      side of the midpoint and clamped inside the interval, so the
 *      nudge can only ever deepen the pivot (more goalside), never
 *      push him forward; with no goal detected the plain midpoint
 *      stands.
 *
 * No tackle button, no TACKLE ActionClass: the counter-press steers
 * the controlled man at the carrier (the press builder owns tackle
 * actuation). confidence is the frame confidence; durationHintMs
 * is 40L (Marking precedent).
 */
object TransitionContributor : GameplayContributor {
    override val engineName = "Transition"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    @Volatile
    private var lastHasBall: Boolean? = null

    override fun reset() {
        lastHasBall = null
    }

    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted) return null
        val previousHasBall = lastHasBall
        val result = decide(frame, previousHasBall)
        lastHasBall = frame.hasBall
        return result
    }

    private fun decide(frame: RuntimeFrame, previousHasBall: Boolean?): EngineContribution? {
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return null
        val controlled = frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
            ?: frame.entities.filter { it.teammate }.minByOrNull { e ->
                (e.x - frame.ballX) * (e.x - frame.ballX) +
                    (e.y - frame.ballY) * (e.y - frame.ballY)
            } ?: return null
        val controlledY = controlled.y.coerceIn(0f, frame.captureHeight)
        val coverScaledAuthority = { cap: Float ->
            if (frame.dragOutHeld) (frame.defenderDensity * 0.9f).coerceIn(0.05f, cap)
            else cap
        }
        // Branch 1: just lost — counter-press at the ball/carrier.
        if (previousHasBall == true && !frame.hasBall) {
            val carrier = frame.entities.filter { !it.teammate }.minByOrNull { e ->
                (e.x - frame.ballX) * (e.x - frame.ballX) +
                    (e.y - frame.ballY) * (e.y - frame.ballY)
            }
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = frame.ballX.coerceIn(0f, frame.captureWidth),
                targetY = frame.ballY.coerceIn(0f, frame.captureHeight),
                authority = coverScaledAuthority(0.55f),
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = carrier?.id ?: controlled.id,
                defenseMode = DefenseMode.PRESS
            )
        }
        // Branch 2: just regained — hold shape, back to the midfield line.
        if (previousHasBall == false && frame.hasBall) {
            if (!frame.midfieldFound && !frame.stanceMidfieldFound) return null
            val lineX = if (frame.midfieldFound) {
                frame.midfieldLineX.coerceIn(frame.midfieldMinX, frame.midfieldMaxX)
                    .coerceIn(0f, frame.captureWidth)
            } else {
                frame.stanceMidfieldX.coerceIn(0f, frame.captureWidth)
            }
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = lineX,
                targetY = controlledY,
                authority = coverScaledAuthority(0.50f),
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = controlled.id,
                defenseMode = DefenseMode.HOLD
            )
        }
        // Branch 3 (D20): pivot — steady state, we have the ball,
        // no fresh turnover, shape intact.
        if (previousHasBall == true && frame.hasBall &&
            frame.midfieldFound && frame.stanceMidfieldFound
        ) {
            val brokenBySpread = frame.midfieldSpread >
                frame.captureWidth * DefensiveStanceProducer.MAX_MIDFIELD_SPREAD_FRACTION
            val brokenByCompactness =
                frame.midfieldCompactness > 0.55f && frame.midfieldConfidence > 0f
            if (brokenBySpread || brokenByCompactness) return null
            val defX = frame.defensiveLineX.coerceIn(0f, frame.captureWidth)
            val midX = frame.midfieldLineX
                .coerceIn(frame.midfieldMinX, frame.midfieldMaxX)
                .coerceIn(0f, frame.captureWidth)
            val lo = minOf(defX, midX)
            val hi = maxOf(defX, midX)
            var targetX = (defX + midX) * 0.5f
            // Goalside nudge, detected goal only: toward the goal
            // centre, only when it lies on the DEFENSIVE side of the
            // midpoint (the defensiveLineX side — low X when attacking
            // right, high X when attacking left), at most 10% of the
            // inter-line gap, clamped in-interval.
            if (frame.goalDetected && frame.goalCenterX.isFinite()) {
                val goalX = frame.goalCenterX.coerceIn(0f, frame.captureWidth)
                val goalOnDefensiveSide = if (defX < midX) goalX < targetX else goalX > targetX
                if (goalOnDefensiveSide) {
                    val step = (hi - lo) * 0.10f * if (goalX < targetX) -1f else 1f
                    targetX = (targetX + step).coerceIn(lo, hi)
                }
            }
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = targetX.coerceIn(lo, hi).coerceIn(0f, frame.captureWidth),
                targetY = controlledY,
                authority = 0.45f,
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = controlled.id,
                defenseMode = DefenseMode.HOLD
            )
        }
        return null
    }
}
