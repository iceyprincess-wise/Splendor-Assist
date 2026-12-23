package com.assistant.hub

import com.assistant.runtime.ActionClass
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Complete eFootball Mobile Classic (Virtual Pad) button and directional-flick catalog,
 * verified against Konami's Classic command specification and live Attacking/Defending HUDs.
 *
 * Pure Kotlin (no Android dependencies) so every command mapping and stroke vector is
 * directly unit-testable on the JVM.
 */
object ClassicControlCatalog {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ClassicControlCatalog",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 1f
    )

    /** The 4 dual-mode Classic right-side buttons + the dedicated Manual Overlay GK trigger. */
    enum class ButtonHubSlot(val slotId: Int, val attackLabel: String, val defendLabel: String) {
        THROUGH_MATCHUP(1, "Through", "Match-up"),
        SHOOT_TACKLE(2, "Shoot", "Tackle"),
        PASS_SWITCH(3, "Pass", "Switch"),
        DASH_PRESSURE(4, "Dash", "Dash & Pressure"),
        MANUAL_GK(5, "GK", "GK")
    }

    /** Exact user finger gesture classified on an overlay trigger pad or evdev slot. */
    enum class ButtonGestureKind {
        TAP,
        HOLD,
        FLICK_UP,
        FLICK_DOWN,
        FLICK_LEFT,
        FLICK_RIGHT
    }

    /** Active pitch control phase determining Attacking vs Defending button semantics. */
    enum class PitchPhase {
        ATTACKING,
        DEFENDING
    }

    /** Complete set of eFootball Mobile Classic commands across Attacking, Defending, and GK. */
    enum class ClassicCommand(
        val actionClass: ActionClass,
        val isPurpleStunning: Boolean = false,
        val isDiscreteTap: Boolean = true
    ) {
        // --- ATTACKING: Pass (Slot 3: 4 arrows) ---
        GROUND_PASS(ActionClass.PASS, isPurpleStunning = false, isDiscreteTap = true),
        LOFTED_PASS(ActionClass.PASS, isPurpleStunning = false, isDiscreteTap = false),
        CROSS(ActionClass.CROSS, isPurpleStunning = false, isDiscreteTap = false),
        LOW_CROSS(ActionClass.CROSS, isPurpleStunning = false, isDiscreteTap = false),
        STUNNING_LOW_PASS(ActionClass.PASS, isPurpleStunning = true, isDiscreteTap = false),
        STUNNING_LOFTED_PASS(ActionClass.PASS, isPurpleStunning = true, isDiscreteTap = false),
        STUNNING_CROSS(ActionClass.CROSS, isPurpleStunning = true, isDiscreteTap = false),
        STUNNING_LOW_CROSS(ActionClass.CROSS, isPurpleStunning = true, isDiscreteTap = false),

        // --- ATTACKING: Through (Slot 1: 4 arrows) ---
        LOW_THROUGH(ActionClass.THROUGH, isPurpleStunning = false, isDiscreteTap = true),
        CHIPPED_THROUGH(ActionClass.THROUGH, isPurpleStunning = false, isDiscreteTap = false),
        STUNNING_LOW_THROUGH(ActionClass.THROUGH, isPurpleStunning = true, isDiscreteTap = false),
        STUNNING_CHIPPED_THROUGH(ActionClass.THROUGH, isPurpleStunning = true, isDiscreteTap = false),

        // --- ATTACKING: Shoot / Clear (Slot 2: 4 arrows) ---
        NORMAL_SHOT(ActionClass.SHOT, isPurpleStunning = false, isDiscreteTap = true),
        CHIP_SHOT(ActionClass.SHOT, isPurpleStunning = false, isDiscreteTap = false),
        FINESSE_SHOT(ActionClass.SHOT, isPurpleStunning = false, isDiscreteTap = false),
        STUNNING_SHOT(ActionClass.SHOT, isPurpleStunning = true, isDiscreteTap = false),
        CLEARANCE(ActionClass.DEFEND, isPurpleStunning = false, isDiscreteTap = true),

        // --- ATTACKING: Dash (Slot 4: 0 arrows) ---
        DASH_SPRINT(ActionClass.MOVE, isPurpleStunning = false, isDiscreteTap = false),
        SHARP_TOUCH(ActionClass.MOVE, isPurpleStunning = false, isDiscreteTap = false),

        // --- DEFENDING: Switch (Slot 3: 4 arrows) ---
        CURSOR_SWITCH(ActionClass.SWITCH, isPurpleStunning = false, isDiscreteTap = true),
        DIRECTIONAL_SWITCH_UP(ActionClass.SWITCH, isPurpleStunning = false, isDiscreteTap = true),
        DIRECTIONAL_SWITCH_DOWN(ActionClass.SWITCH, isPurpleStunning = false, isDiscreteTap = true),
        DIRECTIONAL_SWITCH_LEFT(ActionClass.SWITCH, isPurpleStunning = false, isDiscreteTap = true),
        DIRECTIONAL_SWITCH_RIGHT(ActionClass.SWITCH, isPurpleStunning = false, isDiscreteTap = true),

        // --- DEFENDING: Match-up (Slot 1: UP/DOWN arrows) ---
        MATCH_UP(ActionClass.DEFEND, isPurpleStunning = false, isDiscreteTap = false),
        CALL_FOR_PRESSURE(ActionClass.PRESSURE_CALL, isPurpleStunning = false, isDiscreteTap = false),
        GK_RUSH_OUT(ActionClass.KEEPER, isPurpleStunning = false, isDiscreteTap = false),

        // --- DEFENDING: Tackle (Slot 2: 0 arrows) ---
        STANDING_TACKLE(ActionClass.TACKLE, isPurpleStunning = false, isDiscreteTap = true),

        // --- DEFENDING: Dash & Pressure (Slot 4: 4 arrows) ---
        DASH_AND_PRESSURE(ActionClass.DEFEND, isPurpleStunning = false, isDiscreteTap = false),
        SHOULDER_CHARGE(ActionClass.TACKLE, isPurpleStunning = false, isDiscreteTap = true),

        // --- MANUAL OVERLAY GK TRIGGER (Slot 5: strict user hold/tap only) ---
        GK_MANUAL_RUSH_SAVE(ActionClass.KEEPER, isPurpleStunning = false, isDiscreteTap = false),
        GK_MANUAL_EMERGENCY_CLEAR(ActionClass.KEEPER, isPurpleStunning = false, isDiscreteTap = false)
    }

    /** Concrete capture-space stroke ready for dispatch. */
    data class StrokeSpec(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long,
        val actionClass: ActionClass
    )

    /**
     * Classifies a finger touch on a button pad into TAP, HOLD, or 4-way FLICK.
     */
    fun classifyGesture(
        dxPx: Float,
        dyPx: Float,
        holdDurationMs: Long,
        flickThresholdPx: Float = 28f,
        holdThresholdMs: Long = 190L
    ): ButtonGestureKind {
        val dist = hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat()
        if (dist.isFinite() && dist >= flickThresholdPx) {
            return if (abs(dxPx) >= abs(dyPx)) {
                if (dxPx < 0f) ButtonGestureKind.FLICK_LEFT else ButtonGestureKind.FLICK_RIGHT
            } else {
                if (dyPx < 0f) ButtonGestureKind.FLICK_UP else ButtonGestureKind.FLICK_DOWN
            }
        }
        return if (holdDurationMs >= holdThresholdMs) ButtonGestureKind.HOLD else ButtonGestureKind.TAP
    }

    /**
     * Resolves the exact eFootball Mobile Classic command for (slot, gesture, phase, pitch zone).
     */
    fun resolveCommand(
        slot: ButtonHubSlot,
        gesture: ButtonGestureKind,
        phase: PitchPhase,
        inWingCrossZone: Boolean = false,
        inOwnDefensiveBox: Boolean = false
    ): ClassicCommand {
        if (slot == ButtonHubSlot.MANUAL_GK) {
            return if (gesture == ButtonGestureKind.FLICK_UP) {
                ClassicCommand.GK_MANUAL_EMERGENCY_CLEAR
            } else {
                ClassicCommand.GK_MANUAL_RUSH_SAVE
            }
        }

        return when (phase) {
            PitchPhase.ATTACKING -> when (slot) {
                ButtonHubSlot.PASS_SWITCH -> when (gesture) {
                    ButtonGestureKind.TAP, ButtonGestureKind.HOLD -> ClassicCommand.GROUND_PASS
                    ButtonGestureKind.FLICK_UP -> if (inWingCrossZone) ClassicCommand.CROSS else ClassicCommand.LOFTED_PASS
                    ButtonGestureKind.FLICK_DOWN -> if (inWingCrossZone) ClassicCommand.LOW_CROSS else ClassicCommand.LOFTED_PASS
                    ButtonGestureKind.FLICK_LEFT -> if (inWingCrossZone) ClassicCommand.STUNNING_LOW_CROSS else ClassicCommand.STUNNING_LOW_PASS
                    ButtonGestureKind.FLICK_RIGHT -> if (inWingCrossZone) ClassicCommand.STUNNING_CROSS else ClassicCommand.STUNNING_LOFTED_PASS
                }

                ButtonHubSlot.THROUGH_MATCHUP -> when (gesture) {
                    ButtonGestureKind.TAP, ButtonGestureKind.HOLD -> ClassicCommand.LOW_THROUGH
                    ButtonGestureKind.FLICK_UP, ButtonGestureKind.FLICK_DOWN -> ClassicCommand.CHIPPED_THROUGH
                    ButtonGestureKind.FLICK_LEFT -> ClassicCommand.STUNNING_LOW_THROUGH
                    ButtonGestureKind.FLICK_RIGHT -> ClassicCommand.STUNNING_CHIPPED_THROUGH
                }

                ButtonHubSlot.SHOOT_TACKLE -> when (gesture) {
                    ButtonGestureKind.TAP, ButtonGestureKind.HOLD ->
                        if (inOwnDefensiveBox) ClassicCommand.CLEARANCE else ClassicCommand.NORMAL_SHOT
                    ButtonGestureKind.FLICK_UP -> ClassicCommand.CHIP_SHOT
                    ButtonGestureKind.FLICK_DOWN -> ClassicCommand.FINESSE_SHOT
                    ButtonGestureKind.FLICK_LEFT, ButtonGestureKind.FLICK_RIGHT -> ClassicCommand.STUNNING_SHOT
                }

                ButtonHubSlot.DASH_PRESSURE -> when (gesture) {
                    ButtonGestureKind.TAP -> ClassicCommand.SHARP_TOUCH
                    else -> ClassicCommand.DASH_SPRINT
                }

                ButtonHubSlot.MANUAL_GK -> ClassicCommand.GK_MANUAL_RUSH_SAVE
            }

            PitchPhase.DEFENDING -> when (slot) {
                ButtonHubSlot.PASS_SWITCH -> when (gesture) {
                    ButtonGestureKind.TAP, ButtonGestureKind.HOLD -> ClassicCommand.CURSOR_SWITCH
                    ButtonGestureKind.FLICK_UP -> ClassicCommand.DIRECTIONAL_SWITCH_UP
                    ButtonGestureKind.FLICK_DOWN -> ClassicCommand.DIRECTIONAL_SWITCH_DOWN
                    ButtonGestureKind.FLICK_LEFT -> ClassicCommand.DIRECTIONAL_SWITCH_LEFT
                    ButtonGestureKind.FLICK_RIGHT -> ClassicCommand.DIRECTIONAL_SWITCH_RIGHT
                }

                ButtonHubSlot.THROUGH_MATCHUP -> when (gesture) {
                    ButtonGestureKind.FLICK_UP -> ClassicCommand.CALL_FOR_PRESSURE
                    ButtonGestureKind.FLICK_DOWN -> ClassicCommand.GK_RUSH_OUT
                    else -> ClassicCommand.MATCH_UP
                }

                ButtonHubSlot.SHOOT_TACKLE -> ClassicCommand.STANDING_TACKLE

                ButtonHubSlot.DASH_PRESSURE -> when (gesture) {
                    ButtonGestureKind.FLICK_UP -> ClassicCommand.CALL_FOR_PRESSURE
                    ButtonGestureKind.FLICK_DOWN -> ClassicCommand.GK_RUSH_OUT
                    ButtonGestureKind.FLICK_LEFT, ButtonGestureKind.FLICK_RIGHT -> ClassicCommand.SHOULDER_CHARGE
                    else -> ClassicCommand.DASH_AND_PRESSURE
                }

                ButtonHubSlot.MANUAL_GK -> ClassicCommand.GK_MANUAL_RUSH_SAVE
            }
        }
    }

    /**
     * Converts a resolved [ClassicCommand] into its authoritative 20 FPS-visible capture-space
     * stroke anchored on the exact target button centre `(startX, startY)`.
     *
     * Directional flicks strictly follow Konami's Classic arrow directions so Stunning Passes
     * (purple), Finesse/Chip shots, Call for Pressure (▲), and GK Rush Out (▼) always execute
     * the exact in-game command the user intended.
     */
    fun buildButtonStroke(
        command: ClassicCommand,
        startX: Float,
        startY: Float,
        frameW: Float,
        frameH: Float,
        userHoldMs: Long = 0L,
        engineDurationHintMs: Long = 0L,
        aimDirX: Float = 0f,
        aimDirY: Float = 0f
    ): StrokeSpec {
        val minDim = minOf(frameW, frameH).coerceAtLeast(1f)
        val microTapRadius = (minDim * 0.044f).coerceIn(10f, 15f)
        val flickRadius = (minDim * 0.095f).coerceIn(22f, 34f)
        val stunningFlickRadius = (minDim * 0.115f).coerceIn(26f, 40f)

        val normAimLen = hypot(aimDirX.toDouble(), aimDirY.toDouble()).toFloat()
        val ux = if (normAimLen.isFinite() && normAimLen > 0.01f) aimDirX / normAimLen else 1f
        val uy = if (normAimLen.isFinite() && normAimLen > 0.01f) aimDirY / normAimLen else 0f

        // Power-gauge charging: if the user held the pad longer, scale smoothly within safe bounds
        // while always keeping the minimum >= 20 FPS frame visibility.
        val chargeBonusMs = ((userHoldMs - 140L).coerceAtLeast(0L) / 3L).coerceIn(0L, 65L)

        var dx = ux * microTapRadius
        var dy = uy * microTapRadius
        var baseDur = if (engineDurationHintMs > 0L) engineDurationHintMs else 78L

        when (command) {
            ClassicCommand.GROUND_PASS,
            ClassicCommand.LOW_THROUGH -> {
                dx = ux * microTapRadius
                dy = uy * microTapRadius
                baseDur = (if (engineDurationHintMs > 0L) engineDurationHintMs else 76L) + chargeBonusMs
            }

            ClassicCommand.NORMAL_SHOT,
            ClassicCommand.CLEARANCE -> {
                dx = ux * microTapRadius
                dy = uy * microTapRadius
                baseDur = (if (engineDurationHintMs > 0L) engineDurationHintMs else 98L) + chargeBonusMs
            }

            ClassicCommand.STANDING_TACKLE,
            ClassicCommand.SHOULDER_CHARGE,
            ClassicCommand.CURSOR_SWITCH -> {
                dx = ux * microTapRadius
                dy = uy * microTapRadius
                baseDur = 74L
            }

            ClassicCommand.LOFTED_PASS,
            ClassicCommand.CROSS,
            ClassicCommand.CHIPPED_THROUGH,
            ClassicCommand.CHIP_SHOT,
            ClassicCommand.CALL_FOR_PRESSURE,
            ClassicCommand.DIRECTIONAL_SWITCH_UP -> {
                dx = 0f
                dy = -flickRadius
                baseDur = (if (command == ClassicCommand.CALL_FOR_PRESSURE) 110L else 108L) + chargeBonusMs
            }

            ClassicCommand.LOW_CROSS,
            ClassicCommand.FINESSE_SHOT,
            ClassicCommand.GK_RUSH_OUT,
            ClassicCommand.GK_MANUAL_RUSH_SAVE,
            ClassicCommand.DIRECTIONAL_SWITCH_DOWN -> {
                dx = 0f
                dy = flickRadius
                baseDur = when (command) {
                    ClassicCommand.GK_RUSH_OUT, ClassicCommand.GK_MANUAL_RUSH_SAVE -> 145L
                    ClassicCommand.DIRECTIONAL_SWITCH_DOWN -> 85L
                    else -> 112L + chargeBonusMs
                }
            }

            ClassicCommand.STUNNING_LOW_PASS,
            ClassicCommand.STUNNING_LOW_CROSS,
            ClassicCommand.STUNNING_LOW_THROUGH,
            ClassicCommand.STUNNING_SHOT -> {
                dx = -stunningFlickRadius
                dy = 0f
                baseDur = 122L + chargeBonusMs
            }

            ClassicCommand.STUNNING_LOFTED_PASS,
            ClassicCommand.STUNNING_CROSS,
            ClassicCommand.STUNNING_CHIPPED_THROUGH -> {
                dx = stunningFlickRadius
                dy = 0f
                baseDur = 126L + chargeBonusMs
            }

            ClassicCommand.DIRECTIONAL_SWITCH_LEFT -> {
                dx = -flickRadius
                dy = 0f
                baseDur = 85L
            }

            ClassicCommand.DIRECTIONAL_SWITCH_RIGHT -> {
                dx = flickRadius
                dy = 0f
                baseDur = 85L
            }

            ClassicCommand.MATCH_UP,
            ClassicCommand.DASH_AND_PRESSURE -> {
                dx = ux * microTapRadius
                dy = uy * microTapRadius
                baseDur = 148L
            }

            ClassicCommand.DASH_SPRINT,
            ClassicCommand.SHARP_TOUCH -> {
                dx = ux * flickRadius
                dy = uy * flickRadius
                baseDur = 118L
            }

            ClassicCommand.GK_MANUAL_EMERGENCY_CLEAR -> {
                dx = ux * microTapRadius
                dy = uy * microTapRadius
                baseDur = 120L
            }
        }

        val endX = (startX + dx).coerceIn(0f, (frameW - 1f).coerceAtLeast(0f))
        val endY = (startY + dy).coerceIn(0f, (frameH - 1f).coerceAtLeast(0f))
        val cleanDur = antiLatency.cleanseDuration(baseDur, isDiscreteTap = command.isDiscreteTap)

        return StrokeSpec(
            startX = startX.coerceIn(0f, (frameW - 1f).coerceAtLeast(0f)),
            startY = startY.coerceIn(0f, (frameH - 1f).coerceAtLeast(0f)),
            endX = endX,
            endY = endY,
            durationMs = cleanDur,
            actionClass = command.actionClass
        )
    }
}
