package com.assistant.contributors

import com.assistant.BallOwnershipEngine
import com.assistant.runtime.*
import kotlin.math.sqrt

/*
 * Second-ball contributor (D18).
 *
 * Fires when the ball is LOOSE and drives the controlled player to
 * it — the second ball after a tackle, a clearance, or a rebound
 * that nobody owns yet. Follows the Marking pattern: reads the
 * published frame fields, resolves the controlled id, emits ONE
 * EngineContribution through the ordinary contributor path.
 *
 * Loose = ALL three legs (no new threshold invented silently):
 *   - we do NOT have the ball (frame.hasBall);
 *   - NO player is within BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE
 *     (60f, the existing ownership rule, imported — never re-tuned
 *     and never duplicated) of the ball, over ALL entities on the
 *     frame, either team: the ownership engine's own rule counts the
 *     closest player regardless of team, so this check does too.
 *     frame.ownerId is NOT used as the ownership test: it is only
 *     published when ownership confidence >= 0.2, so a low-confidence
 *     owner would read as "loose" through ownerId alone.
 *   - the ball is slow: |ball velocity| <= LOOSE_BALL_MAX_SPEED_PX_PER_S.
 *     150 px/s is NEW stated tuning, not a measured constant — a pass
 *     crosses the capture (~1000+ px) in about a second, so a ball
 *     travelling far faster than this is a live pass, not a loose
 *     ball to chase; a ball rolling or sitting after a challenge is
 *     far slower. Needs live-play calibration.
 * Ball speed uses the frame's per-second velocities
 * (ballVelocityXPerSecond / ballVelocityYPerSecond), never the
 * per-frame EMA velocities.
 *
 * Target: the ball itself (ballX/ballY — the loose ball has no
 * carrier, so there is no carrier to aim at). The controlled entity
 * is frame.defenderId when the world store names one, else the
 * teammate nearest the ball (the Marking pattern); with no teammate
 * on the frame there is nobody to steer and the contributor offers
 * nothing.
 *
 * Class is DEFEND (a chase of a loose ball while defending), mode
 * PRESS (closing the ball down). Authority is situational, not
 * fixed (D21 lesson): 0.50f normally — below MidfieldHold's 0.60
 * and below Marking's 0.55, so a live mark still wins; while the defensive line is broken (dragOutHeld) it is
 * defenderDensity * 0.9 floored at 0.05f and capped at 0.50f, so it
 * stays strictly below the drag-out cover's own authority
 * (defenderDensity, DefenseContributor) whenever that cover is live
 * — the cover owns the controlled man then. The 0.05f floor keeps
 * the weight (authority * confidence) above zero so the registry
 * does not drop the offer outright (GameplayEngineRegistry drops
 * weight <= 0). confidence is the frame confidence;
 * durationHintMs is 40L (Marking precedent). No tackle button, no
 * TACKLE ActionClass: this contributor only steers the controlled
 * man to the ball (the press builder owns tackle actuation).
 */
object SecondBallContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "SecondBall", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)
    override val engineName = "SecondBall"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    /** NEW stated tuning (see header): needs live-play calibration. */
    const val LOOSE_BALL_MAX_SPEED_PX_PER_S = 150f

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        if (world.captureWidth <= 0f || world.captureHeight <= 0f) return null
        if (!world.ball.x.isFinite() || !world.ball.y.isFinite()) return null
        val ballSpeed = world.ball.speedPxPerSec
        if (!ballSpeed.isFinite() || ballSpeed > LOOSE_BALL_MAX_SPEED_PX_PER_S) return null
        val nearestSq = frame.entities.minOfOrNull { e ->
            val dx = e.x - world.ball.x
            val dy = e.y - world.ball.y
            dx * dx + dy * dy
        } ?: return null
        val maxDist = BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE
        if (nearestSq <= maxDist * maxDist) return null
        val controlled = frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate && !it.isGoalkeeper }
            ?: frame.entities.filter { it.teammate && !it.isGoalkeeper }.minByOrNull { e ->
                (e.x - world.ball.x) * (e.x - world.ball.x) +
                    (e.y - world.ball.y) * (e.y - world.ball.y)
            }
            ?: frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
            ?: frame.entities.filter { it.teammate }.minByOrNull { e ->
                (e.x - world.ball.x) * (e.x - world.ball.x) +
                    (e.y - world.ball.y) * (e.y - world.ball.y)
            } ?: return null
        val authority = if (frame.dragOutHeld) {
            (world.defenderDensity * 0.9f).coerceIn(0.05f, 0.50f)
        } else {
            0.50f
        }
        return ActionIntent(
            intent = ActionIntentType.RECOVER,
            actionClass = ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = world.ball.x.coerceIn(0f, world.captureWidth),
            targetY = world.ball.y.coerceIn(0f, world.captureHeight),
            durationHintMs = 40L,
            targetEntityId = controlled.id,
            defenseMode = DefenseMode.PRESS,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "second-ball-recovery"
        ).toContribution()
    }
}
