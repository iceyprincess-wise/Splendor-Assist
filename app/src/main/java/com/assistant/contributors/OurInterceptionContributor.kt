package com.assistant.contributors

import com.assistant.OpponentPassLaneEngine
import com.assistant.runtime.*
import kotlin.math.hypot

/*
 * DEFECT 9 — OurInterceptionContributor: the defensive mirror of the
 * interception model. OpponentPassLaneEngine already scores OUR
 * controlled defender on the OPPONENT's lanes (carrier -> each
 * opponent receiver at his predicted position); this contributor runs
 * that SAME race (ball-time vs defender-time, same constants — never
 * re-tuned) for EVERY one of our defenders, not just the controlled
 * one: defenders are tried in order of defenderTime, and the first
 * lane that passes the race is offered as a DEFEND at the intercept
 * point. The engine name is "OurInterception" (register-ready).
 *
 * Race veto: a press that cannot arrive is never offered — a lane is
 * dropped when defenderTimeSec > ballTimeSec + SAFE_PASS_BUFFER_SEC
 * (0.08 s, the engine's own buffer). Lanes also need
 * predictedIntercept (risk >= INTERCEPT_RISK_THRESHOLD, 0.50).
 *
 * Gates (frame data only, no invented sensor): trusted, we do NOT
 * have the ball, the carrier is an opponent within the repo's 60 px
 * possession rule of the ball, at least one other opponent receiver
 * exists, and at least one non-keeper teammate exists to run the
 * lane. The keeper never runs an intercept lane.
 *
 * One joystick, one offer: the contribution names the fastest
 * defender (targetEntityId) and the intercept point, but the dispatch
 * still steers the controlled man — the intercept POINT is the value
 * here; which man the game actually moves is the cursor/switch's
 * job, not this contributor's. A second man is NOT driven from here:
 * engaging two men is the marking builder's Call for Pressure
 * decision, not a second mechanism in this file.
 *
 * Mode is PRESS, honestly (an intercept press); durationHintMs 40L
 * (Marking/Anticipation precedent). Authority is the lane risk
 * (0..1); confidence is the frame confidence.
 */
object OurInterceptionContributor : GameplayContributor {
    override val engineName = "OurInterception"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    // The repo's possession rule (AnticipationContributor): the carrier
    // must be within this distance of the ball to count as having it.
    private const val CARRIER_POSSESSION_RADIUS_PX = 60f

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return null

        // Carrier: the ball owner when it is an opponent; a loose ball
        // (no owner) falls back to the opponent nearest the ball.
        val ownerEntity = frame.ownerId?.let { id ->
            frame.entities.firstOrNull { it.id == id }
        }
        val carrier = when {
            ownerEntity != null && !ownerEntity.teammate -> ownerEntity
            ownerEntity == null -> frame.entities.filter { !it.teammate }
                .minByOrNull { e ->
                    (e.x - frame.ballX) * (e.x - frame.ballX) +
                        (e.y - frame.ballY) * (e.y - frame.ballY)
                }
            else -> null // we own it (hasBall is false but owner is ours) — no lane to cut
        } ?: return null
        val carrierDist = hypot(
            (carrier.x - frame.ballX).toDouble(),
            (carrier.y - frame.ballY).toDouble()
        ).toFloat()
        if (carrierDist > CARRIER_POSSESSION_RADIUS_PX) return null

        val receivers = frame.entities.filter { !it.teammate && it.id != carrier.id }
        if (receivers.isEmpty()) return null
        val defenders = frame.entities.filter { it.teammate && !it.isGoalkeeper }
        if (defenders.isEmpty()) return null

        // The mirror race, every defender: collect (defender, lane),
        // apply the race veto, then take the fastest arrival first.
        data class Candidate(
            val defenderId: Int,
            val lane: OpponentPassLaneEngine.LaneIntercept
        )
        val candidates = ArrayList<Candidate>()
        for (defender in defenders) {
            for (lane in OpponentPassLaneEngine.analyze(
                carrier.x, carrier.y, receivers, defender
            )) {
                if (!lane.predictedIntercept) continue
                // Race veto: cannot arrive (defender time past ball
                // time + buffer) => never offered, however good the lane.
                if (lane.defenderTimeSec > lane.ballTimeSec +
                    OpponentPassLaneEngine.SAFE_PASS_BUFFER_SEC
                ) continue
                candidates.add(Candidate(defender.id, lane))
            }
        }
        if (candidates.isEmpty()) return null
        val best = candidates.minByOrNull { it.lane.defenderTimeSec } ?: return null

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.DEFEND,
            targetX = best.lane.interceptX.coerceIn(0f, frame.captureWidth),
            targetY = best.lane.interceptY.coerceIn(0f, frame.captureHeight),
            authority = best.lane.risk.coerceIn(0f, 1f),
            confidence = frame.confidence,
            durationHintMs = 40L,
            targetEntityId = best.defenderId,
            defenseMode = DefenseMode.PRESS
        )
    }
}
