package com.assistant.contributors

import com.assistant.BallOwnershipEngine
import com.assistant.CutbackAnticipationEngine
import com.assistant.OpponentPassLaneEngine
import com.assistant.runtime.*
import kotlin.math.*

/*
 * Anticipation contributor (queue item 11).
 *
 * The don't-wait instinct: pre-move the controlled player to where the
 * opponent's play is GOING before it happens, instead of reacting to
 * where it is. Two offers, one contributor, cutback first:
 *   - F4 cutback cover: while the carrier drags a defender laterally,
 *     the controlled player is already moving into the channel on the
 *     opposite side — the space the cut will open. An imminent 1v1
 *     outranks a lane.
 *   - F3 lane intercept: the best reachable opponent pass lane (our
 *     controlled defender gets there with the full safe buffer to
 *     spare), pre-moving to the intercept point before the pass is
 *     played — including through-pass lanes, whose receiver runs into
 *     space behind our line.
 * Both offers need the carrier to HAVE the ball (within the repo's
 * 60 px possession rule); a pass already in flight is
 * InstantIntercept's job (F2), not this contributor's — the gates
 * separate them, so the two never compete on the same frame.
 *
 * Class is DEFEND (the midfield-hold pattern: a DEFEND offer while
 * defending; a movement-class offer would be scaled down by the DEFEND
 * arm). Authority is 1.0f on the narrow confirmed gate (item-10 F3
 * precedent: authority 1.0 on a confirmed threat — the gate IS the
 * safety net). Confidence is the frame confidence; durationHintMs is
 * 40L (InterceptMatrix precedent). One target, one joystick: the
 * contributor emits ONE EngineContribution through the ordinary
 * contributor path, and the arbitration trace (ConAIEngine) decides
 * whether it wins. At defenderDensity == 1.0 the tie goes to the
 * earlier-registered offer (Defense, InterceptMatrix, WingBlock,
 * InstantIntercept all precede Anticipation) — all intercept/defend
 * offers anyway.
 *
 * The keeper is never the dragged line defender: in a 1v1 he would be
 * the nearest user entity to the carrier, which would make the cover
 * target degenerate (midpoint to himself). He is excluded from the
 * dragged search by position (nearest user entity to the visible
 * keeper position); the lane intercept's nearest-gate then still
 * protects the controlled defender from a worse run.
 */
object AnticipationContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Anticipation", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)
    override val engineName = "Anticipation"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    // Detection-identity tolerance for the keeper entity (see below).
    private const val KEEPER_IDENTITY_RADIUS_PX = 20f

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && frame.entities.size >= 2

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        if (!world.captureWidth.isFinite() || !world.captureHeight.isFinite() ||
            world.captureWidth <= 0f || world.captureHeight <= 0f
        ) return null

        val carrier = frame.entities.filter { !it.teammate }
            .minByOrNull { e ->
                (e.x - world.ball.x) * (e.x - world.ball.x) +
                    (e.y - world.ball.y) * (e.y - world.ball.y)
            } ?: return null
        val carrierDist = hypot(carrier.x - world.ball.x, carrier.y - world.ball.y)
        if (carrierDist > BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE) return null

        val teammates = frame.entities.filter { it.teammate }
        if (teammates.isEmpty()) return null
        val keeperId = if (world.goal.goalkeeperVisible) {
            val nearestKeeper = teammates.minByOrNull { e ->
                (e.x - world.goal.goalkeeperX) * (e.x - world.goal.goalkeeperX) +
                    (e.y - world.goal.goalkeeperY) * (e.y - world.goal.goalkeeperY)
            }
            nearestKeeper?.takeIf { e ->
                hypot(e.x - world.goal.goalkeeperX, e.y - world.goal.goalkeeperY) <=
                    KEEPER_IDENTITY_RADIUS_PX
            }?.id
        } else null
        val outfield = if (keeperId != null) teammates.filter { it.id != keeperId } else teammates
        if (outfield.isEmpty()) return null

        val controlled = frame.defenderId?.let { id -> outfield.firstOrNull { it.id == id } }
            ?: frame.cursorId?.let { id -> outfield.firstOrNull { it.id == id } }
            ?: outfield.minByOrNull { e ->
                (e.x - world.ball.x) * (e.x - world.ball.x) + (e.y - world.ball.y) * (e.y - world.ball.y)
            } ?: return null

        val phase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN
        val dragged = outfield
            .filter { e ->
                hypot(e.x - carrier.x, e.y - carrier.y) <=
                    BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE
            }
            .minByOrNull { e -> hypot(e.x - carrier.x, e.y - carrier.y) }
        if (dragged != null) {
            val cover = CutbackAnticipationEngine.analyze(
                carrier.velocityXPerSecond, carrier.velocityYPerSecond,
                dragged, outfield,
                world.goal.goalkeeperX, world.goal.goalkeeperY, world.goal.goalkeeperVisible,
                world.ball.x, world.attackDirection,
                world.captureWidth, world.captureHeight
            )
            if (cover != null) {
                return ActionIntent(
                    intent = ActionIntentType.TRACK,
                    actionClass = ActionClass.DEFEND,
                    sourceEngine = engineName,
                    confidence = world.confidence,
                    urgency = 1.0f,
                    authority = 1.0f,
                    targetX = cover.targetX,
                    targetY = cover.targetY,
                    durationHintMs = 40L,
                    targetEntityId = controlled.id,
                    actionPhase = phase,
                    expectedEffect = "anticipation-cutback-cover"
                ).toContribution()
            }
        }

        val receivers = frame.entities.filter { !it.teammate && it.id != carrier.id }
        val carrierSpeed = hypot(carrier.velocityXPerSecond, carrier.velocityYPerSecond)
        val carrierHeading = if (carrierSpeed > 10f) {
            atan2(carrier.velocityYPerSecond, carrier.velocityXPerSecond)
        } else null
        val lanes = OpponentPassLaneEngine.analyze(
            carrier.x, carrier.y, receivers, controlled,
            carrierHeadingRadians = carrierHeading,
            captureWidth = world.captureWidth
        )
        val best = lanes.firstOrNull { it.reachable } ?: return null
        val nearest = outfield.minByOrNull { e ->
            (e.x - best.interceptX) * (e.x - best.interceptX) +
                (e.y - best.interceptY) * (e.y - best.interceptY)
        }
        if (nearest?.id != controlled.id) return null
        return ActionIntent(
            intent = ActionIntentType.INTERCEPT,
            actionClass = ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = 1.0f,
            authority = 1.0f,
            targetX = best.interceptX,
            targetY = best.interceptY,
            durationHintMs = 40L,
            targetEntityId = controlled.id,
            actionPhase = phase,
            expectedEffect = "anticipation-lane-intercept"
        ).toContribution()
    }
}
