package com.assistant.hub

import com.assistant.overlay.interceptor.GoalMouthGeometry
import com.assistant.runtime.RuntimeFrame
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure Kotlin tactical visual cue builder for the Read-Only Tactical HUD Overlay.
 *
 * Consumes a live [RuntimeFrame] + [VisionSurroundingsAnalyzer] + landscape [GoalMouthGeometry]
 * and outputs up to 5 clean, uncluttered screen-normalized cues (0..1 space) while strictly
 * avoiding the bottom-center 2D Radar Minimap (`x in 0.30..0.70, y >= 0.72`) and top HUD bar
 * (`y <= 0.12`) so MediaProjection capture stays 100% free of overlay feedback loops.
 */
object TacticalHudCueBuilder {

    // Protected HUD/minimap exclusion zones in normalized screen coordinates [0..1].
    const val RADAR_EXCLUSION_MIN_X = 0.30f
    const val RADAR_EXCLUSION_MAX_X = 0.70f
    const val RADAR_EXCLUSION_MIN_Y = 0.72f
    const val TOP_HUD_EXCLUSION_MAX_Y = 0.12f

    data class LineCue(
        val startNormX: Float,
        val startNormY: Float,
        val endNormX: Float,
        val endNormY: Float,
        val isThroughBall: Boolean = false
    )

    data class PressEscapeCue(
        val carrierNormX: Float,
        val carrierNormY: Float,
        val escapeNormX: Float,
        val escapeNormY: Float,
        val tier: VisionSurroundingsAnalyzer.PressureTier
    )

    data class GoalCue(
        val targetNormX: Float,
        val targetNormY: Float,
        val isGkRushAlert: Boolean
    )

    data class TacticalHudFrame(
        val active: Boolean = false,
        val passLane: LineCue? = null,
        val pressEscape: PressEscapeCue? = null,
        val offsideLineNormX: Float? = null,
        val cutbackThreat: LineCue? = null,
        val goalCue: GoalCue? = null
    )

    /** Returns true if a normalized point sits inside the protected Radar or Top HUD zone. */
    fun isInProtectedCaptureZone(normX: Float, normY: Float): Boolean {
        if (normY <= TOP_HUD_EXCLUSION_MAX_Y) return true
        if (normY >= RADAR_EXCLUSION_MIN_Y && normX in RADAR_EXCLUSION_MIN_X..RADAR_EXCLUSION_MAX_X) {
            return true
        }
        return false
    }

    /** Clamps a normalized coordinate cleanly outside the Top HUD and Radar minimap zones. */
    fun clampSafePoint(normX: Float, normY: Float): Pair<Float, Float> {
        val sx = normX.coerceIn(0.03f, 0.97f)
        var sy = normY.coerceIn(TOP_HUD_EXCLUSION_MAX_Y + 0.02f, 0.94f)
        if (sy >= RADAR_EXCLUSION_MIN_Y && sx in RADAR_EXCLUSION_MIN_X..RADAR_EXCLUSION_MAX_X) {
            sy = RADAR_EXCLUSION_MIN_Y - 0.02f
        }
        return sx to sy
    }

    fun build(frame: RuntimeFrame?): TacticalHudFrame {
        if (frame == null || !frame.trusted || !frame.enabled) return TacticalHudFrame()
        val w = frame.captureWidth
        val h = frame.captureHeight
        if (w <= 0f || h <= 0f) return TacticalHudFrame()

        val surr = VisionSurroundingsAnalyzer.analyze(frame)
        val attackDir = if (frame.attackDirection != 0) frame.attackDirection else 1

        // 1. Open Pass / Through-Ball Lane (Attacking)
        var passLane: LineCue? = null
        if (frame.hasBall) {
            val carrier = surr.ballCarrier ?: surr.controlledPlayer
            val target = surr.bestThroughTarget ?: surr.bestPassTarget
            if (carrier != null && target != null) {
                val (sx, sy) = clampSafePoint(carrier.x / w, carrier.y / h)
                val (ex, ey) = clampSafePoint(target.x / w, target.y / h)
                passLane = LineCue(sx, sy, ex, ey, isThroughBall = (surr.bestThroughTarget != null))
            }
        }

        // 2. Carrier Press Halo & Escape-Angle Vector (Attacking under pressure)
        var pressEscape: PressEscapeCue? = null
        if (frame.hasBall && surr.pressureTier != VisionSurroundingsAnalyzer.PressureTier.OPEN) {
            val carrier = surr.ballCarrier ?: surr.controlledPlayer
            if (carrier != null && surr.nearestOpponent != null) {
                val escapeRad = surr.nearestOpponentAngleRad + Math.PI.toFloat()
                val stepNorm = 0.07f
                val (cx, cy) = clampSafePoint(carrier.x / w, carrier.y / h)
                val (ex, ey) = clampSafePoint(
                    cx + cos(escapeRad) * stepNorm,
                    cy + sin(escapeRad) * stepNorm * 1.4f
                )
                pressEscape = PressEscapeCue(cx, cy, ex, ey, surr.pressureTier)
            }
        }

        // 3. Live Landscape Offside Line (last outfield opponent along attack axis)
        var offsideLineNormX: Float? = null
        if (frame.hasBall) {
            val opponents = frame.entities.filter { !it.teammate && it.x.isFinite() }
            val lastDef = if (attackDir >= 0) {
                opponents.maxByOrNull { it.x }
            } else {
                opponents.minByOrNull { it.x }
            }
            if (lastDef != null) {
                offsideLineNormX = (lastDef.x / w).coerceIn(0.08f, 0.92f)
            }
        }

        // 4. Defending Threat / Cutback Lane (Defending)
        var cutbackThreat: LineCue? = null
        if (!frame.hasBall) {
            val oppCarrier = surr.ballCarrier
            if (oppCarrier != null) {
                val threatReceiver = frame.entities
                    .filter { !it.teammate && it.id != oppCarrier.id && it.x.isFinite() && it.y.isFinite() }
                    .minByOrNull { e ->
                        val goalX = if (attackDir >= 0) 0f else w
                        hypot((e.x - goalX).toDouble(), (e.y - h * 0.5f).toDouble())
                    }
                if (threatReceiver != null) {
                    val (sx, sy) = clampSafePoint(oppCarrier.x / w, oppCarrier.y / h)
                    val (ex, ey) = clampSafePoint(threatReceiver.x / w, threatReceiver.y / h)
                    cutbackThreat = LineCue(sx, sy, ex, ey)
                }
            }
        }

        // 5. Open Goal Corner (Attacking) or 1v1 GK Rush Timing Alert (Defending)
        var goalCue: GoalCue? = null
        val mouth = GoalMouthGeometry.resolve(frame, w, h)
        if (frame.hasBall && mouth.valid) {
            val keeperY = if (frame.goalkeeperVisible && frame.goalkeeperY.isFinite() && frame.goalkeeperY > 0f) {
                frame.goalkeeperY
            } else {
                (mouth.goalTopY + mouth.goalBottomY) * 0.5f
            }
            val corner = mouth.openCornerTarget(frame.goalkeeperX, keeperY)
            if (corner != null) {
                val (gx, gy) = clampSafePoint(corner.first / w, corner.second / h)
                goalCue = GoalCue(gx, gy, isGkRushAlert = false)
            }
        } else if (!frame.hasBall && surr.inOwnDefensiveBox && surr.ballCarrier != null && surr.nearbyOpponentsCount >= 1) {
            val ownGoalNormX = if (attackDir >= 0) 0.08f else 0.92f
            val (gx, gy) = clampSafePoint(ownGoalNormX, 0.50f)
            goalCue = GoalCue(gx, gy, isGkRushAlert = true)
        }

        val any = passLane != null || pressEscape != null || offsideLineNormX != null ||
            cutbackThreat != null || goalCue != null
        return TacticalHudFrame(
            active = any,
            passLane = passLane,
            pressEscape = pressEscape,
            offsideLineNormX = offsideLineNormX,
            cutbackThreat = cutbackThreat,
            goalCue = goalCue
        )
    }
}
