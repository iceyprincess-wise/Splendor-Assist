package com.assistant.hub

import com.assistant.hub.TacticalHudCueBuilder.GoalCue
import com.assistant.hub.TacticalHudCueBuilder.LineCue
import com.assistant.hub.TacticalHudCueBuilder.PressEscapeCue
import com.assistant.hub.TacticalHudCueBuilder.TacticalHudFrame
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure-Kotlin temporal & spatial stabilizer for the Read-Only Tactical HUD Overlay.
 *
 * Eliminates the strobe-flash defects seen in v397 live Redmi 15C match logs (602 ATK<->DEF
 * phase flips and 83 visualState transitions across a single match):
 *  - Phase hysteresis: requires [PHASE_FLIP_CONFIRM_FRAMES] consecutive frames of the opposite
 *    phase before flipping Attacking <-> Defending cues.
 *  - Per-cue persistence: holds each cue for [CUE_HOLD_MS] across brief vision drops.
 *  - Spatial EMA smoothing: blends cue endpoints by [EMA_ALPHA] (snapping on large jumps
 *    >= [SNAP_THRESHOLD]) so lines glide smoothly instead of teleporting/jittering.
 *  - Visibility debounce: hides immediately on hard hide (ModMenu/settings/disabled) but
 *    requires [HIDE_CONFIRM_TICKS] consecutive off-pitch ticks before hiding transiently.
 */
class TacticalHudStabilizer(
    private val phaseFlipConfirmFrames: Int = PHASE_FLIP_CONFIRM_FRAMES,
    private val cueHoldMs: Long = CUE_HOLD_MS,
    private val emaAlpha: Float = EMA_ALPHA,
    private val snapThreshold: Float = SNAP_THRESHOLD,
    private val hideConfirmTicks: Int = HIDE_CONFIRM_TICKS
) {
    private enum class HudPhase { NONE, ATTACKING, DEFENDING }

    private var lockedPhase: HudPhase = HudPhase.NONE
    private var pendingPhase: HudPhase = HudPhase.NONE
    private var pendingPhaseCount: Int = 0

    private var heldPassLane: LineCue? = null
    private var passLaneSeenMs: Long = 0L

    private var heldPressEscape: PressEscapeCue? = null
    private var pressEscapeSeenMs: Long = 0L

    private var heldOffsideX: Float? = null
    private var offsideSeenMs: Long = 0L

    private var heldCutbackThreat: LineCue? = null
    private var cutbackSeenMs: Long = 0L

    private var heldGoalCue: GoalCue? = null
    private var goalSeenMs: Long = 0L

    private var stabilizedVisible: Boolean = false
    private var offPitchHideStreak: Int = 0

    fun reset() {
        lockedPhase = HudPhase.NONE
        pendingPhase = HudPhase.NONE
        pendingPhaseCount = 0
        heldPassLane = null
        passLaneSeenMs = 0L
        heldPressEscape = null
        pressEscapeSeenMs = 0L
        heldOffsideX = null
        offsideSeenMs = 0L
        heldCutbackThreat = null
        cutbackSeenMs = 0L
        heldGoalCue = null
        goalSeenMs = 0L
        stabilizedVisible = false
        offPitchHideStreak = 0
    }

    /**
     * Debounces transient off-pitch classifier glitches while honoring hard-hide signals
     * (ModMenu open, settings screen, disabled, or HUD toggle off) immediately.
     */
    fun stabilizeVisibility(rawVisible: Boolean, hardHide: Boolean): Boolean {
        if (hardHide) {
            stabilizedVisible = false
            offPitchHideStreak = 0
            return false
        }
        if (rawVisible) {
            stabilizedVisible = true
            offPitchHideStreak = 0
            return true
        }
        if (!stabilizedVisible) return false
        offPitchHideStreak++
        if (offPitchHideStreak >= hideConfirmTicks) {
            stabilizedVisible = false
            offPitchHideStreak = 0
            return false
        }
        return true
    }

    fun update(raw: TacticalHudFrame, nowMs: Long): TacticalHudFrame {
        val incomingPhase = classifyPhase(raw)
        if (incomingPhase != HudPhase.NONE) {
            if (lockedPhase == HudPhase.NONE) {
                lockedPhase = incomingPhase
                pendingPhase = HudPhase.NONE
                pendingPhaseCount = 0
            } else if (incomingPhase == lockedPhase) {
                pendingPhase = HudPhase.NONE
                pendingPhaseCount = 0
            } else {
                if (pendingPhase == incomingPhase) {
                    pendingPhaseCount++
                } else {
                    pendingPhase = incomingPhase
                    pendingPhaseCount = 1
                }
                if (pendingPhaseCount >= phaseFlipConfirmFrames) {
                    lockedPhase = incomingPhase
                    pendingPhase = HudPhase.NONE
                    pendingPhaseCount = 0
                    clearOppositePhaseCues(incomingPhase)
                }
            }
        }

        val effectiveAttack = lockedPhase == HudPhase.ATTACKING
        val effectiveDefend = lockedPhase == HudPhase.DEFENDING

        if (effectiveAttack) {
            raw.passLane?.let { incoming ->
                heldPassLane = smoothLine(heldPassLane, incoming)
                passLaneSeenMs = nowMs
            }
            raw.pressEscape?.let { incoming ->
                heldPressEscape = smoothPress(heldPressEscape, incoming)
                pressEscapeSeenMs = nowMs
            }
            raw.offsideLineNormX?.let { incoming ->
                heldOffsideX = smoothScalar(heldOffsideX, incoming)
                offsideSeenMs = nowMs
            }
            raw.goalCue?.takeIf { !it.isGkRushAlert }?.let { incoming ->
                heldGoalCue = smoothGoal(heldGoalCue?.takeIf { !it.isGkRushAlert }, incoming)
                goalSeenMs = nowMs
            }
            heldCutbackThreat = null
            if (heldGoalCue?.isGkRushAlert == true) heldGoalCue = null
        } else if (effectiveDefend) {
            raw.cutbackThreat?.let { incoming ->
                heldCutbackThreat = smoothLine(heldCutbackThreat, incoming)
                cutbackSeenMs = nowMs
            }
            raw.goalCue?.takeIf { it.isGkRushAlert }?.let { incoming ->
                heldGoalCue = smoothGoal(heldGoalCue?.takeIf { it.isGkRushAlert }, incoming)
                goalSeenMs = nowMs
            }
            heldPassLane = null
            heldPressEscape = null
            heldOffsideX = null
            if (heldGoalCue?.isGkRushAlert == false) heldGoalCue = null
        }

        // Expire stale cues that have not been refreshed within cueHoldMs.
        if (heldPassLane != null && nowMs - passLaneSeenMs > cueHoldMs) heldPassLane = null
        if (heldPressEscape != null && nowMs - pressEscapeSeenMs > cueHoldMs) heldPressEscape = null
        if (heldOffsideX != null && nowMs - offsideSeenMs > cueHoldMs) heldOffsideX = null
        if (heldCutbackThreat != null && nowMs - cutbackSeenMs > cueHoldMs) heldCutbackThreat = null
        if (heldGoalCue != null && nowMs - goalSeenMs > cueHoldMs) heldGoalCue = null

        val outPass = if (effectiveAttack) heldPassLane else null
        val outPress = if (effectiveAttack) heldPressEscape else null
        val outOffside = if (effectiveAttack) heldOffsideX else null
        val outCutback = if (effectiveDefend) heldCutbackThreat else null
        val outGoal = heldGoalCue
        val any = outPass != null || outPress != null || outOffside != null ||
            outCutback != null || outGoal != null

        return TacticalHudFrame(
            active = any,
            passLane = outPass,
            pressEscape = outPress,
            offsideLineNormX = outOffside,
            cutbackThreat = outCutback,
            goalCue = outGoal
        )
    }

    private fun classifyPhase(frame: TacticalHudFrame): HudPhase {
        if (!frame.active) return HudPhase.NONE
        val hasAttack = frame.passLane != null || frame.pressEscape != null ||
            frame.offsideLineNormX != null || (frame.goalCue != null && !frame.goalCue.isGkRushAlert)
        val hasDefend = frame.cutbackThreat != null || (frame.goalCue != null && frame.goalCue.isGkRushAlert)
        return when {
            hasAttack && !hasDefend -> HudPhase.ATTACKING
            hasDefend && !hasAttack -> HudPhase.DEFENDING
            hasAttack -> HudPhase.ATTACKING
            else -> HudPhase.NONE
        }
    }

    private fun clearOppositePhaseCues(newPhase: HudPhase) {
        if (newPhase == HudPhase.ATTACKING) {
            heldCutbackThreat = null
            cutbackSeenMs = 0L
            if (heldGoalCue?.isGkRushAlert == true) {
                heldGoalCue = null
                goalSeenMs = 0L
            }
        } else if (newPhase == HudPhase.DEFENDING) {
            heldPassLane = null
            passLaneSeenMs = 0L
            heldPressEscape = null
            pressEscapeSeenMs = 0L
            heldOffsideX = null
            offsideSeenMs = 0L
            if (heldGoalCue?.isGkRushAlert == false) {
                heldGoalCue = null
                goalSeenMs = 0L
            }
        }
    }

    private fun smoothScalar(prev: Float?, next: Float): Float {
        if (prev == null || abs(next - prev) >= snapThreshold) return next
        return prev + (next - prev) * emaAlpha
    }

    private fun smoothPair(prevX: Float, prevY: Float, nextX: Float, nextY: Float): Pair<Float, Float> {
        val dist = hypot((nextX - prevX).toDouble(), (nextY - prevY).toDouble()).toFloat()
        if (dist >= snapThreshold) return nextX to nextY
        return (prevX + (nextX - prevX) * emaAlpha) to (prevY + (nextY - prevY) * emaAlpha)
    }

    private fun smoothLine(prev: LineCue?, next: LineCue): LineCue {
        if (prev == null) return next
        val (sx, sy) = smoothPair(prev.startNormX, prev.startNormY, next.startNormX, next.startNormY)
        val (ex, ey) = smoothPair(prev.endNormX, prev.endNormY, next.endNormX, next.endNormY)
        return LineCue(sx, sy, ex, ey, isThroughBall = next.isThroughBall)
    }

    private fun smoothPress(prev: PressEscapeCue?, next: PressEscapeCue): PressEscapeCue {
        if (prev == null) return next
        val (cx, cy) = smoothPair(prev.carrierNormX, prev.carrierNormY, next.carrierNormX, next.carrierNormY)
        val (ex, ey) = smoothPair(prev.escapeNormX, prev.escapeNormY, next.escapeNormX, next.escapeNormY)
        return PressEscapeCue(cx, cy, ex, ey, next.tier)
    }

    private fun smoothGoal(prev: GoalCue?, next: GoalCue): GoalCue {
        if (prev == null || prev.isGkRushAlert != next.isGkRushAlert) return next
        val (gx, gy) = smoothPair(prev.targetNormX, prev.targetNormY, next.targetNormX, next.targetNormY)
        return GoalCue(gx, gy, next.isGkRushAlert)
    }

    companion object {
        const val PHASE_FLIP_CONFIRM_FRAMES = 4
        const val CUE_HOLD_MS = 450L
        const val EMA_ALPHA = 0.25f
        const val SNAP_THRESHOLD = 0.28f
        const val HIDE_CONFIRM_TICKS = 6
    }
}
