package com.assistant.hub

import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Pure-heuristic carrier surroundings analyzer for Button Hubs.
 *
 * Resolves in <0.1 ms (zero ML/TFLite):
 *  1. The user-controlled player (blue cursor ring via `frame.cursorId` / `isControlled`).
 *  2. The current ball carrier (ours in Attacking, opponent in Defending).
 *  3. The nearest opponent around the controlled/possessing player (distance, angle, pressure tier,
 *     and count of nearby markers).
 *  4. Best open pass receiver, best through-ball lead target, and best switch defender.
 *  5. Pitch zone flags (attacking wing cross zone, own defensive box) and Attacking/Defending phase.
 */
object VisionSurroundingsAnalyzer {

    enum class PressureTier { OPEN, PRESSED, TIGHT }

    data class TargetPoint(
        val entityId: Int?,
        val x: Float,
        val y: Float,
        val score: Float
    )

    data class SurroundingsSnapshot(
        val phase: ClassicControlCatalog.PitchPhase,
        val controlledPlayer: RuntimeEntity?,
        val ballCarrier: RuntimeEntity?,
        val nearestOpponent: RuntimeEntity?,
        val nearestOpponentDistPx: Float,
        val nearestOpponentAngleRad: Float,
        val pressureTier: PressureTier,
        val nearbyOpponentsCount: Int,
        val bestPassTarget: TargetPoint?,
        val bestThroughTarget: TargetPoint?,
        val bestSwitchDefender: RuntimeEntity?,
        val inWingCrossZone: Boolean,
        val inOwnDefensiveBox: Boolean
    )

    fun analyze(frame: RuntimeFrame): SurroundingsSnapshot {
        val w = frame.captureWidth.coerceAtLeast(1f)
        val h = frame.captureHeight.coerceAtLeast(1f)
        val entities = frame.entities

        // 1. Resolve user-controlled player (blue cursor ring first, then isControlled, then owner/nearest teammate).
        val controlled = frame.cursorId?.let { cid -> entities.firstOrNull { it.id == cid && it.teammate } }
            ?: entities.firstOrNull { it.teammate && it.isControlled }
            ?: frame.ownerId?.let { oid -> entities.firstOrNull { it.id == oid && it.teammate } }
            ?: entities.filter { it.teammate && !it.isGoalkeeper }
                .minByOrNull { dist(it.x, it.y, frame.ballX, frame.ballY) }

        // 2. Resolve effective Attacking vs Defending phase & actual ball carrier.
        val owner = frame.ownerId?.let { oid -> entities.firstOrNull { it.id == oid } }
        val effectiveAttacking = frame.hasBall || (owner != null && owner.teammate)
        val phase = if (effectiveAttacking) {
            ClassicControlCatalog.PitchPhase.ATTACKING
        } else {
            ClassicControlCatalog.PitchPhase.DEFENDING
        }

        val carrier = if (effectiveAttacking) {
            owner?.takeIf { it.teammate } ?: controlled
        } else {
            owner?.takeIf { !it.teammate }
                ?: entities.filter { !it.teammate }
                    .minByOrNull { dist(it.x, it.y, frame.ballX, frame.ballY) }
        }

        val anchorX = carrier?.x ?: controlled?.x ?: frame.ballX
        val anchorY = carrier?.y ?: controlled?.y ?: frame.ballY

        // 3. Nearest opponent & surrounding pressure around whoever possesses / is controlled.
        val opponents = entities.filter { !it.teammate }
        var nearestOpp: RuntimeEntity? = null
        var nearestOppDist = Float.MAX_VALUE
        var nearbyCount = 0
        val closeRadius = minOf(w, h) * 0.22f
        val tightRadius = minOf(w, h) * 0.12f
        for (opp in opponents) {
            val d = dist(opp.x, opp.y, anchorX, anchorY)
            if (d < nearestOppDist) {
                nearestOppDist = d
                nearestOpp = opp
            }
            if (d <= closeRadius) nearbyCount++
        }
        val nearestAngle = if (nearestOpp != null) {
            atan2((nearestOpp.y - anchorY).toDouble(), (nearestOpp.x - anchorX).toDouble()).toFloat()
        } else 0f
        val pressureTier = when {
            nearestOpp == null -> PressureTier.OPEN
            nearestOppDist <= tightRadius || nearbyCount >= 2 -> PressureTier.TIGHT
            nearestOppDist <= closeRadius -> PressureTier.PRESSED
            else -> PressureTier.OPEN
        }

        // 4. Best pass receiver & through-ball space lead around carrier.
        val attackDir = frame.attackDirection
        val teammates = entities.filter { it.teammate && !it.isGoalkeeper && it.id != carrier?.id }
        var bestPass: TargetPoint? = null
        var bestThrough: TargetPoint? = null

        for (tm in teammates) {
            val d = dist(tm.x, tm.y, anchorX, anchorY)
            if (d < 16f || d > w * 0.72f) continue
            val laneClearance = minLineClearance(anchorX, anchorY, tm.x, tm.y, opponents)
            val forwardGain = if (attackDir != 0) ((tm.x - anchorX) * attackDir) / w else 0f
            val distPenalty = (d / w) * 0.35f
            val passScore = (laneClearance / (minOf(w, h) * 0.25f)).coerceIn(0f, 1.4f) +
                forwardGain.coerceIn(-0.4f, 0.9f) - distPenalty
            if (bestPass == null || passScore > bestPass.score) {
                bestPass = TargetPoint(tm.id, tm.x, tm.y, passScore)
            }

            // Through-ball leads ahead of teammate's velocity (or along attack direction into open space).
            val leadSec = 0.28f
            val vx = if (tm.velocityXPerSecond.isFinite()) tm.velocityXPerSecond else 0f
            val vy = if (tm.velocityYPerSecond.isFinite()) tm.velocityYPerSecond else 0f
            val defaultRunX = if (attackDir != 0) attackDir * (w * 0.06f) else 0f
            val leadX = (tm.x + (if (hypot(vx.toDouble(), vy.toDouble()) > 10.0) vx * leadSec else defaultRunX))
                .coerceIn(w * 0.04f, w * 0.96f)
            val leadY = (tm.y + vy * leadSec).coerceIn(h * 0.06f, h * 0.94f)
            val throughClearance = minLineClearance(anchorX, anchorY, leadX, leadY, opponents)
            val throughScore = (throughClearance / (minOf(w, h) * 0.25f)).coerceIn(0f, 1.5f) +
                (if (attackDir != 0) ((leadX - anchorX) * attackDir / w).coerceIn(-0.2f, 1.2f) else 0.1f)
            if (bestThrough == null || throughScore > bestThrough.score) {
                bestThrough = TargetPoint(tm.id, leadX, leadY, throughScore)
            }
        }

        // Fall back to frame.passTarget if no teammate list was populated.
        if (bestPass == null && frame.passTargetX.isFinite() && frame.passTargetY.isFinite() &&
            (frame.passTargetX > 0f || frame.passTargetY > 0f)
        ) {
            bestPass = TargetPoint(frame.passTargetId, frame.passTargetX, frame.passTargetY, frame.bestLaneConfidence)
        }
        if (bestThrough == null && bestPass != null) {
            val leadDx = if (attackDir != 0) attackDir * (w * 0.06f) else 0f
            bestThrough = TargetPoint(
                bestPass.entityId,
                (bestPass.x + leadDx).coerceIn(0f, w - 1f),
                bestPass.y,
                bestPass.score * 0.9f
            )
        }

        // 5. Best switch defender when defending (teammate closest to cutting off opponent ball carrier).
        val bestSwitchDef = if (!effectiveAttacking) {
            val oppTargetX = carrier?.x ?: frame.ballX
            val oppTargetY = carrier?.y ?: frame.ballY
            entities.filter { it.teammate && !it.isGoalkeeper && it.id != controlled?.id }
                .minByOrNull { dist(it.x, it.y, oppTargetX, oppTargetY) }
        } else null

        // 6. Pitch zone flags (wing crossing zone & own defensive box).
        val inAttackingThird = when {
            attackDir > 0 -> anchorX >= w * 0.66f
            attackDir < 0 -> anchorX <= w * 0.34f
            else -> anchorX <= w * 0.28f || anchorX >= w * 0.72f
        }
        val nearTouchline = anchorY <= h * 0.26f || anchorY >= h * 0.74f
        val inWingCrossZone = inAttackingThird && nearTouchline

        val inOwnDefensiveBox = when {
            attackDir > 0 -> frame.ballX <= w * 0.24f && frame.ballY in (h * 0.22f)..(h * 0.78f)
            attackDir < 0 -> frame.ballX >= w * 0.76f && frame.ballY in (h * 0.22f)..(h * 0.78f)
            else -> (frame.ballX <= w * 0.18f || frame.ballX >= w * 0.82f) && frame.ballY in (h * 0.22f)..(h * 0.78f)
        }

        return SurroundingsSnapshot(
            phase = phase,
            controlledPlayer = controlled,
            ballCarrier = carrier,
            nearestOpponent = nearestOpp,
            nearestOpponentDistPx = if (nearestOpp != null) nearestOppDist else Float.MAX_VALUE,
            nearestOpponentAngleRad = nearestAngle,
            pressureTier = pressureTier,
            nearbyOpponentsCount = nearbyCount,
            bestPassTarget = bestPass,
            bestThroughTarget = bestThrough,
            bestSwitchDefender = bestSwitchDef,
            inWingCrossZone = inWingCrossZone,
            inOwnDefensiveBox = inOwnDefensiveBox
        )
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float =
        hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()

    /** Shortest perpendicular distance from any opponent to the segment (x1,y1)->(x2,y2). */
    private fun minLineClearance(
        x1: Float, y1: Float, x2: Float, y2: Float,
        opponents: List<RuntimeEntity>
    ): Float {
        if (opponents.isEmpty()) return 999f
        val vx = x2 - x1
        val vy = y2 - y1
        val lenSq = vx * vx + vy * vy
        if (lenSq < 1f) return 0f
        var minD = Float.MAX_VALUE
        for (opp in opponents) {
            val t = (((opp.x - x1) * vx + (opp.y - y1) * vy) / lenSq).coerceIn(0f, 1f)
            val px = x1 + t * vx
            val py = y1 + t * vy
            val d = dist(opp.x, opp.y, px, py)
            if (d < minD) minD = d
        }
        return minD
    }
}
