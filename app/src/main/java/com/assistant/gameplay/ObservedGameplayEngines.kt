package com.assistant.gameplay

import com.assistant.runtime.*

import kotlin.math.hypot

/** All distances and velocities are capture pixels and pixels per observed frame.
 * Defender identity is the vision estimate, never a claim of game cursor selection.
 * Confidence-dependent margins handle uncertain boundaries; they do not prove low graphics accuracy.
 */
abstract class ObservedGameplayEngine : GameplayContributor {
    override val antiLatency: com.assistant.latency.EngineAntiLatency by lazy {
        com.assistant.latency.EngineAntiLatency(
            engineName = engineName,
            maxFrameAgeMs = 125L,
            maxComputeBudgetMs = 3f
        )
    }
    override fun fastGate(frame: RuntimeFrame) = frame.trusted && !frame.panic &&
        frame.captureWidth > 0f && frame.captureHeight > 0f && frame.entities.isNotEmpty()
    protected fun margin(frame: RuntimeFrame) = 5f * (1f - frame.confidence.coerceIn(0f, 1f))
    protected fun entity(frame: RuntimeFrame, id: Int?) = frame.entities.firstOrNull { it.id == id }
    protected fun world(frame: RuntimeFrame): FootballWorldState =
        frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
    protected fun candidate(
        frame: RuntimeFrame,
        action: ActionClass,
        origin: RuntimeEntity,
        x: Float,
        y: Float,
        authority: Float,
        duration: Long,
        slot: Int = 0,
        targetId: Int? = null,
        intentType: ActionIntentType = when (action) {
            ActionClass.PASS -> ActionIntentType.PASS
            ActionClass.SHOT -> ActionIntentType.SHOT
            ActionClass.CROSS -> ActionIntentType.CROSS
            ActionClass.THROUGH -> ActionIntentType.THROUGH_PASS
            ActionClass.TACKLE -> ActionIntentType.TACKLE
            ActionClass.DEFEND -> ActionIntentType.INTERCEPT
            ActionClass.SWITCH -> ActionIntentType.SWITCH_PLAYER
            ActionClass.KEEPER -> ActionIntentType.GK_ACTION
            ActionClass.MOVE, ActionClass.EVADE -> ActionIntentType.MOVE
            else -> ActionIntentType.NONE
        },
        actionPhase: ActionPhase = world(frame).controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
        expectedEffect: String = "${engineName.lowercase()}-${action.name.lowercase()}"
    ): EngineContribution? {
        if (!x.isFinite() || !y.isFinite() || x !in 0f..frame.captureWidth || y !in 0f..frame.captureHeight) return null
        val isDiscrete = slot != 0 && (action == ActionClass.PASS || action == ActionClass.SHOT ||
            action == ActionClass.TACKLE || action == ActionClass.THROUGH ||
            action == ActionClass.CROSS || action == ActionClass.SWITCH || action == ActionClass.PRESSURE_CALL)
        val cleanDur = antiLatency.cleanseDuration(duration, isDiscreteTap = isDiscrete)
        val conf = minOf(frame.confidence, origin.confidence)
        return ActionIntent(
            intent = intentType,
            actionClass = action,
            sourceEngine = engineName,
            confidence = conf,
            urgency = authority,
            authority = authority,
            targetX = x,
            targetY = y,
            durationHintMs = cleanDur,
            controlSlot = slot,
            aimOriginX = origin.x,
            aimOriginY = origin.y,
            aimEntityId = origin.id,
            targetEntityId = targetId,
            actionPhase = actionPhase,
            expectedEffect = expectedEffect
        ).toContribution()
    }
}

class DreadnoughtBumperEngine : ObservedGameplayEngine() {
    override val engineName = "DREADNOUGHT_BUMPER"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || frame.hasBall) return null
        val ws = world(frame)
        val opponent = entity(frame, frame.ownerId)?.takeUnless { it.teammate } ?: return null
        val defender = entity(frame, frame.defenderId)?.takeIf { it.teammate } ?: return null
        val distance = hypot(opponent.x - defender.x, opponent.y - defender.y)
        if (distance > 45f + margin(frame)) return null
        val close = distance <= 15f + margin(frame)
        return candidate(
            frame, ActionClass.DEFEND, defender,
            opponent.x, opponent.y,
            if (close) 0.95f else 0.85f, if (close) 92L else 125L, if (close) 2 else 4, opponent.id,
            intentType = ActionIntentType.TACKLE,
            actionPhase = ws.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "dreadnought-barge-tackle"
        )
    }
}

class AbsoluteMagneticFeetEngine : ObservedGameplayEngine() {
    override val engineName = "MAGNETIC_FEET"
    override val capabilities = setOf(EngineCapability.DEFENSE, EngineCapability.MOVEMENT)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || frame.hasBall) return null
        val ws = world(frame)
        val vx = frame.ballVelocityX; val vy = frame.ballVelocityY
        val speedSquared = vx * vx + vy * vy
        // Ground pass floor: 3.0 px/frame (speedSquared >= 9f, 1.5x above jitter floor).
        if (!speedSquared.isFinite() || speedSquared < 9f) return null
        val defender = entity(frame, frame.defenderId)?.takeIf { it.teammate }
            ?: entity(frame, frame.cursorId)?.takeIf { it.teammate && !it.isGoalkeeper }
            ?: return null
        val t = ((defender.x - ws.ball.x) * vx + (defender.y - ws.ball.y) * vy) / speedSquared
        if (t !in 0f..6f) return null // forward ray, bounded prediction horizon
        val rawX = ws.ball.x + vx * t
        val rawY = ws.ball.y + vy * t
        if (!rawX.isFinite() || !rawY.isFinite()) return null
        val x = rawX.coerceIn(0f, ws.captureWidth)
        val y = rawY.coerceIn(0f, ws.captureHeight)
        val dx = x - defender.x
        val dy = y - defender.y
        val miss = hypot(dx, dy)
        // Factor in defender's own velocity already carrying them toward the intercept line.
        val closingBonus = if (miss > 0.5f && defender.velocityX.isFinite() && defender.velocityY.isFinite()) {
            val toward = (defender.velocityX * dx + defender.velocityY * dy) / miss
            (toward * minOf(t, 3f) * 0.5f).coerceIn(0f, 15f)
        } else 0f
        val allowed = 28f + margin(frame) + closingBonus
        if (miss > allowed) return null
        val interceptQuality = (1f - miss / allowed).coerceIn(0f, 1f)
        val horizonQuality = (1f - t / 6f).coerceIn(0f, 1f)
        val interceptAuthority = (0.58f + 0.40f * interceptQuality * horizonQuality).coerceIn(0f, 0.98f)
        // Authoritative 20fps-visible intercept hold (96..136 ms = 2..2.7 game ticks).
        val durationMs = (96L + (t / 6f * 40f).toLong()).coerceIn(96L, 136L)
        // Close-lock targetId prevents AimMotion subtracting defender velocity and reversing
        // the intercept stick when the defender is already within 18 px of the cut point.
        val lockTargetId = if (miss <= 18f) defender.id else null
        return candidate(
            frame, ActionClass.DEFEND, defender, x, y, interceptAuthority, durationMs, 0, lockTargetId,
            intentType = ActionIntentType.INTERCEPT,
            actionPhase = ws.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "magnetic-feet-intercept"
        )
    }
}

class LaserPassDirectorEngine : ObservedGameplayEngine() {
    override val engineName = "LASER_PASS_DIRECTOR"
    override val capabilities = setOf(EngineCapability.ATTACK, EngineCapability.PASSING)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || !frame.hasBall || frame.attackDirection == 0) return null
        val ws = world(frame)
        val passer = entity(frame, frame.ownerId)?.takeIf { it.teammate } ?: return null
        var hasOpponent = false
        var nearestDefDist = Float.MAX_VALUE
        val entities = frame.entities
        for (i in 0 until entities.size) {
            val e = entities[i]
            if (!e.teammate) {
                hasOpponent = true
                val d = hypot(e.x - passer.x, e.y - passer.y)
                if (d < nearestDefDist) nearestDefDist = d
            }
        }
        if (!hasOpponent) return null // absence of detections is not proof of a clear lane
        val marginVal = margin(frame)
        val targets = entities.filter { it.teammate && it.id != passer.id }
            .sortedByDescending { (it.x - passer.x) * frame.attackDirection }
        for (target in targets) {
            val x = target.x
            val y = target.y
            if ((x - passer.x) * frame.attackDirection <= 0f) continue
            val dx = x - passer.x; val dy = y - passer.y; val length = dx * dx + dy * dy
            if (length <= 0f) continue
            var obstructed = false
            for (i in 0 until entities.size) {
                val opponent = entities[i]
                if (opponent.teammate) continue
                val t = (((opponent.x - passer.x) * dx + (opponent.y - passer.y) * dy) / length).coerceIn(0f, 1f)
                if (hypot(opponent.x - passer.x - t * dx, opponent.y - passer.y - t * dy) < 18f + marginVal) {
                    obstructed = true
                    break
                }
            }
            if (!obstructed) {
                // Authoritative sharp PASS on Slot 3: 72 ms under close press (<=55 px),
                // else 78..106 ms scaled by pass distance so power bar actually charges at 20fps.
                val passDist = hypot(dx, dy)
                val durationMs = if (nearestDefDist <= 55f) {
                    72L
                } else {
                    (78L + (passDist / 260f * 28f).toLong()).coerceIn(78L, 106L)
                }
                return candidate(
                    frame, ActionClass.PASS, passer, x, y, 0.91f, durationMs, 3, target.id,
                    intentType = ActionIntentType.PASS,
                    actionPhase = ws.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
                    expectedEffect = "laser-pass-clear-lane"
                )
            }
        }
        return null
    }
}

class ApexFinisherEngine : ObservedGameplayEngine() {
    override val engineName = "APEX_FINISHER"
    override val capabilities = setOf(EngineCapability.ATTACK)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        val ws = world(frame)
        val goal = ws.goal
        if (!fastGate(frame) || !frame.hasBall || !goal.detected || !goal.goalkeeperVisible ||
            goal.confidence < 0.45f || frame.attackDirection == 0) return null
        val shooter = entity(frame, frame.ownerId)?.takeIf { it.teammate } ?: return null
        val width = goal.width
        if (width <= 10f || goal.bottomY <= goal.topY ||
            !goal.goalkeeperX.isFinite() || !goal.goalkeeperY.isFinite()) return null
        if ((goal.centerX - shooter.x) * frame.attackDirection <= 0f) return null
        // Proximity heuristic, not a penalty-area detector or keeper-team classifier.
        if (hypot(ws.ball.x - goal.centerX, ws.ball.y - goal.centerY) > width * 2f ||
            hypot(goal.goalkeeperX - goal.centerX, goal.goalkeeperY - goal.centerY) > width) return null
        val left = goal.leftX + minOf(5f, width * 0.1f)
        val right = goal.rightX - minOf(5f, width * 0.1f)
        val y = goal.centerY
        val x = if (hypot(goal.goalkeeperX - left, goal.goalkeeperY - y) >
            hypot(goal.goalkeeperX - right, goal.goalkeeperY - y)) left else right
        return candidate(
            frame, ActionClass.SHOT, shooter, x, y, 0.98f, 112L, 2,
            intentType = ActionIntentType.SHOT,
            actionPhase = ws.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "apex-far-corner-shot"
        )
    }
}
