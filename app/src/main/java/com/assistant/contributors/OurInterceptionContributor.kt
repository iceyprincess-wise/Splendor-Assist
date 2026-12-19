package com.assistant.contributors

import com.assistant.OpponentPassLaneEngine
import com.assistant.runtime.*
import kotlin.math.atan2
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
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "OurInterception",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && frame.captureWidth > 0f && frame.captureHeight > 0f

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

        // LIGHTWEIGHT-2E4 (3): intent commit — the carrier's heading is
        // atan2 of his measured velocity (the same atan2
        // TrackedPlayer.headingRadians carries); null when he is static,
        // and the heading term then reads neutral inside the engine.
        val carrierSpeed = hypot(
            carrier.velocityXPerSecond.toDouble(),
            carrier.velocityYPerSecond.toDouble()
        ).toFloat()
        val carrierHeading: Float? = if (carrierSpeed > 1f) {
            atan2(
                carrier.velocityYPerSecond.toDouble(),
                carrier.velocityXPerSecond.toDouble()
            ).toFloat()
        } else null

        // The mirror race, every defender: collect (defender, lane),
        // apply the race veto, then take the fastest arrival first.
        // Intent commit (gated by intentWeight, default 0f): when the
        // weight is set, the pre-move commits to the carrier's most
        // likely target (predictTarget) instead of the fastest arrival
        // — but ONLY among lanes that already passed the same race
        // veto, and only when such a candidate exists; otherwise the
        // pick is exactly today's fastest arrival. At the 0f default
        // the target is never computed and the pick is unchanged.
        data class Candidate(
            val defenderId: Int,
            val lane: OpponentPassLaneEngine.LaneIntercept,
            val isPredictedTarget: Boolean = false
        )
        val candidates = ArrayList<Candidate>()
        for (defender in defenders) {
            val lanes = OpponentPassLaneEngine.analyze(
                carrier.x, carrier.y, receivers, defender, carrierHeading
            )
            val target = if (OpponentPassLaneEngine.intentWeight > 0f) {
                OpponentPassLaneEngine.predictTarget(lanes)
            } else null
            for (lane in lanes) {
                if (!lane.predictedIntercept) continue
                // Race veto: cannot arrive (defender time past ball
                // time + buffer) => never offered, however good the lane.
                if (lane.defenderTimeSec > lane.ballTimeSec +
                    OpponentPassLaneEngine.SAFE_PASS_BUFFER_SEC
                ) continue
                candidates.add(
                    Candidate(defender.id, lane, lane.receiverId == target?.first)
                )
            }
        }
        if (candidates.isEmpty()) return null
        val best = candidates.filter { it.isPredictedTarget }
            .minByOrNull { it.lane.defenderTimeSec }
            ?: candidates.minByOrNull { it.lane.defenderTimeSec } ?: return null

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
