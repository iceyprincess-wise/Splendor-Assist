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
    protected fun candidate(frame: RuntimeFrame, action: ActionClass, origin: RuntimeEntity,
        x: Float, y: Float, authority: Float, duration: Long, slot: Int = 0, targetId: Int? = null): EngineContribution? {
        if (!x.isFinite() || !y.isFinite() || x !in 0f..frame.captureWidth || y !in 0f..frame.captureHeight) return null
        val isDiscrete = slot != 0 && (action == ActionClass.PASS || action == ActionClass.SHOT ||
            action == ActionClass.TACKLE || action == ActionClass.THROUGH ||
            action == ActionClass.CROSS || action == ActionClass.SWITCH || action == ActionClass.PRESSURE_CALL)
        val cleanDur = antiLatency.cleanseDuration(duration, isDiscreteTap = isDiscrete)
        return EngineContribution(engineName, action, x, y, authority,
            minOf(frame.confidence, origin.confidence), cleanDur, slot, origin.x, origin.y, origin.id, targetId)
    }
}

class DreadnoughtBumperEngine : ObservedGameplayEngine() {
    override val engineName = "DREADNOUGHT_BUMPER"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || frame.hasBall) return null
        val opponent = entity(frame, frame.ownerId)?.takeUnless { it.teammate } ?: return null
        val defender = entity(frame, frame.defenderId)?.takeIf { it.teammate } ?: return null
        val distance = hypot(opponent.x - defender.x, opponent.y - defender.y)
        if (distance > 45f + margin(frame)) return null
        val close = distance <= 15f + margin(frame)
        return candidate(frame, ActionClass.DEFEND, defender,
            opponent.x, opponent.y,
            if (close) 0.95f else 0.85f, if (close) 28L else 42L, if (close) 2 else 4, opponent.id)
    }
}

class FormationsAnchorEngine : ObservedGameplayEngine() {
    override val engineName = "FORMATIONS_ANCHOR"
    override val capabilities = setOf(EngineCapability.DEFENSE, EngineCapability.MOVEMENT)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || frame.hasBall || frame.attackDirection == 0) return null
        val defender = entity(frame, frame.defenderId)?.takeIf { it.teammate } ?: return null
        val teammates = frame.entities.filter { it.teammate && it.id != defender.id }
        if (teammates.size < 3) return null
        // Observed back line along the landscape attack axis; no fabricated home zone/role.
        val back = teammates.sortedBy { it.x * frame.attackDirection }.take(3)
        val baseline = back.map { it.x }.average().toFloat()
        if ((defender.x - baseline) * frame.attackDirection <= 60f + margin(frame)) return null
        return candidate(frame, ActionClass.DEFEND, defender, baseline, defender.y, 0.96f, 52L)
    }
}

class AbsoluteMagneticFeetEngine : ObservedGameplayEngine() {
    override val engineName = "MAGNETIC_FEET"
    override val capabilities = setOf(EngineCapability.DEFENSE, EngineCapability.MOVEMENT)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || frame.hasBall) return null
        val vx = frame.ballVelocityX; val vy = frame.ballVelocityY
        val speedSquared = vx * vx + vy * vy
        // 30 fps ground pass floor: 3.0 px/frame (speedSquared >= 9f, 1.5x above the
        // 2 px/frame jitter floor — catches incoming passes 1-2 frames earlier than 5 px/frame).
        if (!speedSquared.isFinite() || speedSquared < 9f) return null
        val defender = entity(frame, frame.defenderId)?.takeIf { it.teammate }
            ?: entity(frame, frame.cursorId)?.takeIf { it.teammate && !it.isGoalkeeper }
            ?: return null
        val t = ((defender.x - frame.ballX) * vx + (defender.y - frame.ballY) * vy) / speedSquared
        if (t !in 0f..6f) return null // forward ray, bounded prediction horizon
        val rawX = frame.ballX + vx * t
        val rawY = frame.ballY + vy * t
        if (!rawX.isFinite() || !rawY.isFinite()) return null
        val x = rawX.coerceIn(0f, frame.captureWidth)
        val y = rawY.coerceIn(0f, frame.captureHeight)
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
        // 30 fps tick-aligned crisp intercept duration (28..44 ms instead of 90 ms latch lock).
        val durationMs = (28L + (t / 6f * 16f).toLong()).coerceIn(28L, 44L)
        // Close-lock targetId prevents AimMotion subtracting defender velocity and reversing
        // the intercept stick when the defender is already within 18 px of the cut point.
        val lockTargetId = if (miss <= 18f) defender.id else null
        return candidate(frame, ActionClass.DEFEND, defender, x, y, interceptAuthority, durationMs, 0, lockTargetId)
    }
}

class LaserPassDirectorEngine : ObservedGameplayEngine() {
    override val engineName = "LASER_PASS_DIRECTOR"
    override val capabilities = setOf(EngineCapability.ATTACK, EngineCapability.PASSING)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || !frame.hasBall || frame.attackDirection == 0) return null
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
                // Crisp release on PASS button (Slot 3): 18 ms under close press (<=55 px),
                // else 22..32 ms by distance. Previously passed slot 1 (Through) by mistake.
                val passDist = hypot(dx, dy)
                val durationMs = if (nearestDefDist <= 55f) {
                    18L
                } else {
                    (22L + (passDist / 260f * 10f).toLong()).coerceIn(22L, 32L)
                }
                return candidate(frame, ActionClass.PASS, passer, x, y, 0.91f, durationMs, 3, target.id)
            }
        }
        return null
    }
}

class ApexFinisherEngine : ObservedGameplayEngine() {
    override val engineName = "APEX_FINISHER"
    override val capabilities = setOf(EngineCapability.ATTACK)
    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame) || !frame.hasBall || !frame.goalDetected || !frame.goalkeeperVisible ||
            frame.goalConfidence < 0.45f || frame.attackDirection == 0) return null
        val shooter = entity(frame, frame.ownerId)?.takeIf { it.teammate } ?: return null
        val width = frame.goalWidth
        if (width <= 10f || frame.goalBottomY <= frame.goalTopY ||
            !frame.goalkeeperX.isFinite() || !frame.goalkeeperY.isFinite()) return null
        if ((frame.goalCenterX - shooter.x) * frame.attackDirection <= 0f) return null
        // Proximity heuristic, not a penalty-area detector or keeper-team classifier.
        if (hypot(frame.ballX - frame.goalCenterX, frame.ballY - frame.goalCenterY) > width * 2f ||
            hypot(frame.goalkeeperX - frame.goalCenterX, frame.goalkeeperY - frame.goalCenterY) > width) return null
        val left = frame.goalLeftX + minOf(5f, width * 0.1f)
        val right = frame.goalRightX - minOf(5f, width * 0.1f)
        val y = frame.goalCenterY
        val x = if (hypot(frame.goalkeeperX - left, frame.goalkeeperY - y) >
            hypot(frame.goalkeeperX - right, frame.goalkeeperY - y)) left else right
        return candidate(frame, ActionClass.SHOT, shooter, x, y, 0.98f, 28L, 2)
    }
}
