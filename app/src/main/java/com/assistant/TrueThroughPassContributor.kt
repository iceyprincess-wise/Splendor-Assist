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

    /**
     * Autonomous through initiation. OFF by default — Ed must turn it
     * on explicitly. While false, contribute() always returns null.
     */
    @Volatile
    var autonomousEnabled: Boolean = false

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!autonomousEnabled) return null
        if (!frame.trusted || !frame.hasBall || !frame.throughLaneViable) return null

        // Nearest teammate entity to the frame's through receiver point.
        // Exclude the keeper: a through ball is never played to him.
        val target = frame.entities
            .filter { it.teammate && !it.isGoalkeeper }
            .minByOrNull { e ->
                val dx = e.x - frame.throughReceiverX
                val dy = e.y - frame.throughReceiverY
                dx * dx + dy * dy
            } ?: return null

        // Predicted point = receiver + the B9 direction-aware lead
        // already on the frame (throughLeadX/Y).
        val predictedX = frame.throughReceiverX + frame.throughLeadX
        val predictedY = frame.throughReceiverY + frame.throughLeadY

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.THROUGH,
            targetX = predictedX,
            targetY = predictedY,
            mode = PassMode.THROUGH_SPACE,
            targetEntityId = target.id,
            authority = frame.bestLaneConfidence,
            confidence = frame.confidence,
            durationHintMs = 60L
        )
    }
}
