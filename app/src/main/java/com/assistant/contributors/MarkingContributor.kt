package com.assistant.contributors

import com.assistant.BeatenPresserTracker
import com.assistant.MarkingEngine
import com.assistant.OverloadMarkingEngine
import com.assistant.OverloadPlan
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.runtime.*
import kotlin.math.hypot

/*
 * G-F (+ G-O primary) — Marking contributor.
 *
 * Drives the controlled defender to his marking assignment
 * (MarkingEngine, published on the frame by FrameAssembler). The
 * controlled defender is frame.defenderId when the world store names
 * one, else the teammate nearest the ball. The mark target is the
 * goal-side point next to the assigned opponent — the defender stands
 * between his man and our goal.
 *
 * G-O — CALL FOR PRESSURE (Ed's 2v1 correction, 2026-11-29): the
 * 2v1 is Konami's "Call for Pressure", a game command the game
 * applies to the Next Player Indicator (brown-arrow) man — the game
 * drives the second man, no second joystick, no alternating control
 * (the old "secondary CANNOT be driven" claim is replaced, see
 * OverloadMarkingEngine). This contributor is the OTHER half of the
 * trap: when OverloadMarkingEngine.plan(frame).callForPressure is
 * true and the controlled man IS the primary, he is driven AT the
 * carrier (authority 0.65, above marking's 0.55) while the game
 * sends the arrow man in. The flick-up actuation itself is the press
 * builder's; the trigger signal is OverloadPlan.callForPressure.
 * When the controlled man is not the primary, the call still stands
 * (the press builder reads the plan) and he drives his own mark.
 *
 * DEFECT 13 — UNMARKED-MAN ALARM (2026-11-29): opponents with no
 * marking assignment are published on frame.unmarkedOpponentIds by
 * FrameAssembler — this contributor is a live reader of that list.
 * When the controlled defender has no marking assignment of his own,
 * he is driven to a goal-side mark on the nearest unmarked opponent
 * instead of standing idle while a man runs free. No silent drops:
 * every unmarked opponent is either covered here or stays on the
 * list for the next frame.
 */
object MarkingContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Marking", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "Marking"
    override val capabilities = setOf(EngineCapability.DEFENSE)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall &&
            (frame.markingAssignments.isNotEmpty() || frame.unmarkedOpponentIds.isNotEmpty())

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        if (frame.markingAssignments.isEmpty() && frame.unmarkedOpponentIds.isEmpty()) return null
        val controlledId = frame.defenderId ?: frame.entities
            .filter { it.teammate }
            .minByOrNull { e ->
                (e.x - frame.ballX) * (e.x - frame.ballX) +
                    (e.y - frame.ballY) * (e.y - frame.ballY)
            }?.id
        // G-O: the overload plan decides the call (WHEN-only); this
        // contributor reads it directly. plan() is frameId-keyed, so
        // this second call for the frame cannot advance a burst.
        val overload = try {
            OverloadMarkingEngine.plan(frame)
        } catch (_: Throwable) {
            OverloadPlan(null, null, null, 0f, 0f)
        }
        // Call for Pressure: the controlled man is the primary — drive
        // him AT the carrier (the trap's other half) while the game
        // sends the arrow man. Outranks the marking drive.
        if (overload.callForPressure && overload.opponentId != null &&
            controlledId != null && overload.primaryDefenderId == controlledId
        ) {
            val carrier = frame.entities.firstOrNull { it.id == overload.opponentId }
            if (carrier != null) {
                RuntimeLogger.log(
                    "CALLPRESSURE carrier=${carrier.id} primary=$controlledId " +
                        "secondary=${overload.secondaryDefenderId}",
                    "CALLPRESSURE"
                )
                // Beaten-state contract (press builder): judge every live
                // burst frame by owner continuity — a failed burst puts
                // this presser in the same 4-frame beaten state.
                val controlled = frame.entities.firstOrNull { it.id == controlledId }
                if (controlled != null) {
                    BeatenPresserTracker.noteAttempt(
                        frame, controlledId,
                        hypot(carrier.x - controlled.x, carrier.y - controlled.y)
                    )
                }
                // Burst-start frame only: emit the PRESSURE_CALL flick-up
                // (the game sends the arrow man). Later burst frames steer
                // the controlled man at the carrier (DEFEND below).
                // FOLLOW-UP (2026-11-29): authority 0.70 -> 0.85, burst
                // start ONLY. 0.70 could never win arbitration against a
                // live BodyWeightPress 0.80 / BuildUpPress 1.0 DEFEND —
                // PROVEN starvation (zero PRESSURE_CALL dispatched
                // in the v328 match; the trap firing count is unlogged).
                // 0.85 beats BodyWeight but not BuildUpPress 1.0, and
                // does NOT override the D8
                // ladder: in the broken-line branch cover still wins,
                // since the fallback is reached only when keeper,
                // point-blank tackle and cover are all null.
                if (overload.isBurstStart) {
                    return EngineContribution(
                        engine = engineName,
                        actionClass = ActionClass.PRESSURE_CALL,
                        targetX = carrier.x.coerceIn(0f, frame.captureWidth),
                        targetY = carrier.y.coerceIn(0f, frame.captureHeight),
                        authority = 0.85f,
                        confidence = frame.confidence,
                        durationHintMs = 20L,
                        targetEntityId = carrier.id,
                        defenseMode = DefenseMode.PRESS
                    )
                }
                return EngineContribution(
                    engine = engineName,
                    actionClass = ActionClass.DEFEND,
                    targetX = carrier.x.coerceIn(0f, frame.captureWidth),
                    targetY = carrier.y.coerceIn(0f, frame.captureHeight),
                    authority = 0.65f,
                    confidence = frame.confidence,
                    durationHintMs = 40L,
                    targetEntityId = carrier.id,
                    defenseMode = DefenseMode.PRESS
                )
            }
        }
        val assignment = frame.markingAssignments.firstOrNull { it.defenderId == controlledId }
        if (assignment != null) {
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = assignment.targetX.coerceIn(0f, frame.captureWidth),
                targetY = assignment.targetY.coerceIn(0f, frame.captureHeight),
                authority = 0.55f,
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = assignment.opponentId
            )
        }
        // DEFECT 13: no assignment for the controlled man — cover the
        // nearest unmarked opponent with a goal-side mark instead of
        // standing idle. The goal anchor matches MarkingEngine's.
        if (controlledId == null) return null
        val defender = frame.entities.firstOrNull { it.id == controlledId && it.teammate }
            ?: return null
        val goalCx = if (frame.goalDetected) frame.goalCenterX else
            if (frame.attackDirection < 0) frame.captureWidth else 0f
        val goalCy = if (frame.goalDetected) frame.goalCenterY else frame.captureHeight * 0.5f
        val unmarked = frame.unmarkedOpponentIds.mapNotNull { id ->
            frame.entities.firstOrNull { it.id == id && !it.teammate }
        }.minByOrNull { e ->
            (e.x - defender.x) * (e.x - defender.x) +
                (e.y - defender.y) * (e.y - defender.y)
        } ?: return null
        val cover = MarkingEngine.assignmentFor(controlledId, unmarked, goalCx, goalCy, frame)
        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.DEFEND,
            targetX = cover.targetX.coerceIn(0f, frame.captureWidth),
            targetY = cover.targetY.coerceIn(0f, frame.captureHeight),
            authority = 0.55f,
            confidence = frame.confidence,
            durationHintMs = 40L,
            targetEntityId = unmarked.id
        )
    }
}
