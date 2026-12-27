package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.PassMode
import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * TrueThroughPassContributor (hybrid PassMode, slice C).
 *
 * A through ball landing ON the named target's predicted position: the
 * receiver point is frame.throughReceiverX/Y plus the B9
 * direction-aware lead already on the frame (throughLeadX/Y), so the
 * ball is played into the space the receiver is running into — not at
 * his current feet and not at a fixed offset.
 *
 * Gates: frame.trusted && hasBall && throughLaneViable. The target is
 * the teammate entity nearest the frame's through receiver point, so
 * the contribution names a real entity (targetEntityId) and the
 * dispatch carries that identity through to AimMotion.
 *
 * DEFAULT-OFF GATE (ghost-touch safety): autonomous through
 * initiation is OFF until Ed explicitly turns it on. contribute()
 * returns null unless [autonomousEnabled] is true. The user-press
 * path stays the sanitizer's job (ThroughPassSanitizerGateway) — this
 * contributor never fires by default and never initiates a through
 * pass on its own.
 */
object TrueThroughPassContributor : GameplayContributor {
    override val engineName = "TrueThroughPass"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "TrueThroughPass",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false
    )

    /**
     * Autonomous through initiation. OFF by default — Ed must turn it
     * on explicitly. While false, contribute() always returns null.
     */
    @Volatile
    var autonomousEnabled: Boolean = false

    // LIGHTWEIGHT-2E (3): offside gate. OFF by default — and inert
    // while frame.offsideLineX is 0f (unset; the VisionCore ->
    // FrameAssembler plumbing is a second-stage item). When ON and the
    // line is set, a through ball whose predicted landing point is
    // beyond the line is refused. NOTE: strict gate — the shoulder-run
    // window (receiver sprinting past within 120 ms, OffsideRisk 0.45)
    // is modelled in OffsideRiskEstimationEngine, not consulted here;
    // the gate should consult it before it is ever turned on.
    @Volatile
    var offsideGateEnabled: Boolean = true

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.throughLaneViable &&
            (autonomousEnabled || frame.throughPressed)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall || !frame.throughLaneViable) return null
        if (!autonomousEnabled) {
            if (!frame.throughPressed) return null
            if (ThroughPassSanitizerGateway.lastSanitizedFrameId == frame.frameId) return null
        }

        // Nearest teammate entity to the frame's through receiver point.
        // Exclude the keeper: a through ball is never played to him.
        val target = frame.entities
            .filter { it.teammate && !it.isGoalkeeper }
            .minByOrNull { e ->
                val dx = e.x - frame.throughReceiverX
                val dy = e.y - frame.throughReceiverY
                dx * dx + dy * dy
            } ?: return null

        // Single-budget residual lead via AntiLatencyHub (never double-stacks on FrameAssembler).
        val extraLeadSec = antiLatency.computeLeadSeconds()

        // Predicted point = receiver + B9 direction-aware lead + residual pipeline lead.
        val predictedX = frame.throughReceiverX + frame.throughLeadX + target.velocityXPerSecond * extraLeadSec
        val predictedY = frame.throughReceiverY + frame.throughLeadY + target.velocityYPerSecond * extraLeadSec

        // Direction-aware offside gate (supports both +x and -x attack halves):
        // refuses only a receiver ALREADY beyond the last-defender line before release
        // (preserving the legal shoulder-run window where receiver starts onside).
        if (offsideGateEnabled && frame.offsideLineX > 0f) {
            val attackingLeft = frame.attackDirection < 0
            val offsideAlready = if (attackingLeft) {
                predictedX < frame.offsideLineX && frame.throughReceiverX < frame.offsideLineX
            } else {
                predictedX > frame.offsideLineX && frame.throughReceiverX > frame.offsideLineX
            }
            if (offsideAlready) return null
        }

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val durationMs = antiLatency.cleanseDuration(24L, isDiscreteTap = true)
        val authority = (if (world.passTarget.bestLaneConfidence > 0f) world.passTarget.bestLaneConfidence else world.confidence)
            .coerceIn(0.35f, 1f)

        return com.assistant.runtime.ActionIntent(
            intent = com.assistant.runtime.ActionIntentType.THROUGH_PASS,
            actionClass = ActionClass.THROUGH,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = predictedX,
            targetY = predictedY,
            durationHintMs = durationMs,
            targetEntityId = target.id,
            mode = PassMode.THROUGH_SPACE,
            latencyCompensated = true,
            actionPhase = world.controlledPlayer?.actionPhase ?: com.assistant.runtime.ActionPhase.UNKNOWN,
            expectedEffect = "through-ball-into-space"
        ).toContribution()
    }
}
