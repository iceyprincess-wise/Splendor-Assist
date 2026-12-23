package com.assistant

import com.assistant.runtime.ActionClass
import kotlin.math.hypot

/**
 * Pure state machine for Android API 26+ continued joystick strokes
 * (`GestureDescription.StrokeDescription(..., willContinue = true)` -> `continueStroke(...)`).
 *
 * Why this matters for close-control / MagneticFeet / V5 Agility:
 *  - Standard one-shot Accessibility strokes press DOWN -> drag -> lift UP every ~60 ms,
 *    causing choppy micro-stutters during tight dribbling/shielding.
 *  - Continued strokes keep the virtual joystick pointer down across consecutive
 *    micro-deflection updates, only lifting when a discrete button (PASS/SHOT/THROUGH/CROSS/TACKLE)
 *    fires, when the chain expires (> MAX_CHAIN_IDLE_MS), or when the gesture is cancelled.
 *
 * Pure Kotlin (zero Android dependency inside the planner) so state transitions are 100% unit-tested.
 */
class ContinuousJoystickStrokeController(
    private val maxChainIdleMs: Long = 180L,
    private val maxContinuousSteps: Int = 8,
    private val maxJumpPx: Float = 220f
) {
    enum class StrokePlanKind {
        /** Standard one-shot press -> release stroke (discrete buttons or standalone tap). */
        ONE_SHOT,
        /** Start a new continued joystick chain (willContinue = true). */
        START_CONTINUED,
        /** Continue the currently active joystick stroke smoothly (continueStroke(..., willContinue = true)). */
        CONTINUE_CHAIN,
        /** Finalize the active joystick chain cleanly (continueStroke(..., willContinue = false)). */
        FINISH_CHAIN
    }

    data class StrokePlan(
        val kind: StrokePlanKind,
        val fromX: Float,
        val fromY: Float,
        val toX: Float,
        val toY: Float,
        val willContinue: Boolean
    )

    var chainActive: Boolean = false
        private set
    var lastEndX: Float = 0f
        private set
    var lastEndY: Float = 0f
        private set
    var lastUpdateMs: Long = 0L
        private set
    var chainSteps: Int = 0
        private set

    fun isContinuousCandidate(actionClass: ActionClass?): Boolean =
        actionClass == ActionClass.MOVE || actionClass == ActionClass.EVADE

    /**
     * Plans how to dispatch the next stroke given [actionClass], screen coordinates, and [nowMs].
     * Callers using `GestureDescription.StrokeDescription` should keep the returned `StrokeDescription`
     * whenever `plan.willContinue == true` and pass it into `continueStroke()` on `CONTINUE_CHAIN` / `FINISH_CHAIN`.
     */
    fun planNext(
        actionClass: ActionClass?,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        nowMs: Long,
        enabled: Boolean = true
    ): StrokePlan {
        if (!enabled || !isContinuousCandidate(actionClass)) {
            reset()
            return StrokePlan(StrokePlanKind.ONE_SHOT, startX, startY, endX, endY, willContinue = false)
        }

        if (chainActive) {
            val idleMs = nowMs - lastUpdateMs
            val jump = hypot((endX - lastEndX).toDouble(), (endY - lastEndY).toDouble()).toFloat()
            if (idleMs in 0L..maxChainIdleMs && jump <= maxJumpPx && chainSteps < maxContinuousSteps) {
                val fromX = lastEndX
                val fromY = lastEndY
                lastEndX = endX
                lastEndY = endY
                lastUpdateMs = nowMs
                chainSteps++
                val keepGoing = chainSteps < maxContinuousSteps
                if (!keepGoing) {
                    chainActive = false
                    return StrokePlan(StrokePlanKind.FINISH_CHAIN, fromX, fromY, endX, endY, willContinue = false)
                }
                return StrokePlan(StrokePlanKind.CONTINUE_CHAIN, fromX, fromY, endX, endY, willContinue = true)
            }
            // Expired or jumped too far: start fresh chain cleanly.
            reset()
        }

        chainActive = true
        lastEndX = endX
        lastEndY = endY
        lastUpdateMs = nowMs
        chainSteps = 1
        return StrokePlan(StrokePlanKind.START_CONTINUED, startX, startY, endX, endY, willContinue = true)
    }

    /** Called on gesture cancellation, foreground loss, or when switching away from movement. */
    fun reset() {
        chainActive = false
        lastEndX = 0f
        lastEndY = 0f
        lastUpdateMs = 0L
        chainSteps = 0
    }
}
