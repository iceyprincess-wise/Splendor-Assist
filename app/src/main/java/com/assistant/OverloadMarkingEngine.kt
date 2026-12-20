package com.assistant

import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * G-O — Overload marking (2v1) engine (engine-ideas §7, Ed D14).
 *
 * Ed: two players marking one player aggressively, no space — but only
 * one player was controlled. The 2v1 is Konami's official "Call for
 * Pressure" (Call 2nd Defender), a GAME COMMAND, not a second
 * joystick: Classic mobile = slide/flick the Pressure button UP;
 * Konami: "Call for Pressure applies to the player with the Next
 * Player Indicator displayed above his head" (the brown-arrow /
 * next-switch player). The game itself drives that second man at the
 * carrier while the joystick steers the controlled man — so this
 * engine does NOT need two joysticks and does NOT alternate control.
 * The old header ("the secondary CANNOT be driven") is WRONG and is
 * replaced by this: the engine decides WHEN to call, the game drives
 * the second man.
 *
 * (a) TARGETING NEEDS NO ARROW ID: by Konami's own manual the call
 * already applies to exactly the Next Player Indicator player, so
 * the decision never names him. frame.switchCandidateId exists but
 * is BLOCKED (stays -1: no arrow signal exists anywhere in this
 * tree — no vision reader for the indicator yet, future work, NOT
 * this piece), and this engine does not read it and does not block
 * on it. The secondaryDefenderId this plan still names is the
 * nearest other man to the threat — the plan's expectation of who
 * the game will send, used for the radius/cover checks, NOT a
 * claim that it IS the arrow man.
 *
 * (b) THE DECISION (this file): callForPressure is true only at the
 * trap moment — the threat (carrier) is inside the threat radius,
 * the controlled man AND the second man are both inside the marker
 * radius (both can close), and the controlled man can cover the
 * escape route (he is goalside of the carrier: nearer our goal than
 * the carrier is, so the carrier cannot slip past him toward goal).
 * SHORT BURSTS ONLY: a burst lasts BURST_FRAMES, then a forced
 * COOLDOWN_FRAMES silence — holding the call permanently drags a
 * second player out of shape (Konami guides). State is frameId-keyed,
 * so calling plan() twice for one frame (FrameAssembler, then a
 * contributor) cannot double-advance a burst.
 *
 * ACTUATION IS NOT HERE: the flick-up gesture / tap path is built by
 * the press builder. The trigger signal is OverloadPlan.callForPressure
 * (this file) — the coordinator wires it onto the frame (one
 * FrameAssembler copy line + one RuntimeFrame field) for the press
 * builder's actuation to read. Until that actuation lands, the call
 * is decided and logged, not executed — this file claims nothing
 * else. MarkingContributor reads the plan directly and, on a call,
 * drives the controlled man AT the carrier (the other half of the
 * trap) so the decision has a live in-slice consumer today.
 *
 * DEFECT 7 — RE-PLAN (2026-11-29): the old plan returned none when
 * fewer than two markers sat inside the 0.35-height radius, so the
 * 2v1 evaporated the moment a marker stepped out. Now the plan names
 * the two nearest non-keeper teammates to the threat regardless of
 * radius (re-plan to the next nearest man), and the radius gates only
 * the CALL, never the plan. The keeper is excluded from both markers
 * (PlayerSwitchContributor precedent — the keeper never leaves goal
 * to press); the primary is still the nearest marker.
 */
data class OverloadPlan(
    /** Top-threat opponent id, or null when no overload is possible. */
    val opponentId: Int?,
    val primaryDefenderId: Int?,
    val secondaryDefenderId: Int?,
    /** Tight mark point (on the opponent, goal side). */
    val targetX: Float,
    val targetY: Float,
    /**
     * Call for Pressure decision (WHEN-only): true only in a burst at
     * the trap moment (see header). Trigger signal for the press
     * builder's actuation; read it off this plan, not off any arrow id.
     */
    val callForPressure: Boolean = false,
    /**
     * True only on the frame a burst STARTS: the single frame the
     * PRESSURE_CALL flick is emitted on (MarkingContributor). Later
     * burst frames steer the controlled man instead.
     */
    val isBurstStart: Boolean = false
)

object OverloadMarkingEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "OverloadMarkingEngine")

    /** The overload target must be this close to our goal to be worth 2 men. */
    const val THREAT_RADIUS_FRACTION_OF_WIDTH = 0.40f
    /** Both markers must be within this of the threat to close the space. */
    const val MARKER_RADIUS_FRACTION_OF_HEIGHT = 0.35f
    /** One call burst: 6 frames = 300 ms at the 20 fps processed rate. CHOSEN. */
    private const val BURST_FRAMES = 6L
    /** Forced silence between bursts: 20 frames = 1 s at 20 fps. CHOSEN. */
    private const val COOLDOWN_FRAMES = 20L

    // Call-burst state. @Volatile: plan() runs on the capture thread;
    // nothing else writes these. FrameId-keyed, so a double call for
    // one frame cannot advance a burst twice.
    @Volatile private var burstStartFrameId: Long = -1L
    @Volatile private var lastBurstEndFrameId: Long = -1L

    fun plan(frame: RuntimeFrame): OverloadPlan {
        val none = OverloadPlan(null, null, null, 0f, 0f)
        if (!frame.trusted) return none
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return none
        val teammates = frame.entities.filter { it.teammate && !it.isGoalkeeper }
        val opponents = frame.entities.filter { !it.teammate }
        if (teammates.size < 2 || opponents.isEmpty()) return none
        val goalCx = if (frame.goalDetected) frame.goalCenterX else
            if (frame.attackDirection < 0) frame.captureWidth else 0f
        val goalCy = if (frame.goalDetected) frame.goalCenterY else frame.captureHeight * 0.5f
        val threatRadius = THREAT_RADIUS_FRACTION_OF_WIDTH * frame.captureWidth
        // Top threat: nearest our goal, inside the threat radius.
        val threat = opponents
            .filter { e -> hypot(e.x - goalCx, e.y - goalCy) <= threatRadius }
            .minByOrNull { e -> hypot(e.x - goalCx, e.y - goalCy) } ?: return none
        // DEFECT 7: the two nearest markers, REGARDLESS of radius —
        // the plan never evaporates when a marker steps outside it.
        // The radius gates only the call, below.
        val rankedMarkers = teammates.sortedBy { t -> hypot(t.x - threat.x, t.y - threat.y) }
        val primary = rankedMarkers[0]
        val secondary = rankedMarkers[1]
        val assignment = MarkingEngine.assignmentFor(primary.id, threat, goalCx, goalCy, frame)
        val call = decideCall(frame, threat.x, threat.y, goalCx, goalCy, primary, secondary)
        // Burst-start frame: decideCall() set burstStartFrameId to this
        // frame when it opened the burst; later burst frames keep the
        // earlier id. FrameId-keyed, so a double plan() call for one
        // frame reports the same start.
        val isBurstStart = call && burstStartFrameId == frame.frameId
        return OverloadPlan(
            opponentId = threat.id,
            primaryDefenderId = primary.id,
            secondaryDefenderId = secondary.id,
            targetX = assignment.targetX,
            targetY = assignment.targetY,
            callForPressure = call,
            isBurstStart = isBurstStart
        )
    }

    /**
     * WHEN to call for pressure: trap moment + escape-route cover +
     * burst/cooldown. The controlled man is the blue-ring player
     * (frame.cursorId), else frame.defenderId, else the teammate
     * nearest the ball. Cover check: he must be goalside of the
     * carrier (nearer our goal than the carrier is) — otherwise the
     * carrier's escape lane toward goal is open and the call only
     * drags a second man out of shape.
     */
    private fun decideCall(
        frame: RuntimeFrame,
        threatX: Float,
        threatY: Float,
        goalCx: Float,
        goalCy: Float,
        primary: com.assistant.runtime.RuntimeEntity,
        secondary: com.assistant.runtime.RuntimeEntity
    ): Boolean {
        val markerRadius = MARKER_RADIUS_FRACTION_OF_HEIGHT * frame.captureHeight
        // Both men must be close enough to close the space.
        if (hypot(primary.x - threatX, primary.y - threatY) > markerRadius) return endBurst(frame)
        if (hypot(secondary.x - threatX, secondary.y - threatY) > markerRadius) return endBurst(frame)
        // Escape-route cover: the controlled man must be goalside.
        val controlled = frame.cursorId?.let { id -> frame.entities.firstOrNull { it.id == id && it.teammate } }
            ?: frame.defenderId?.let { id -> frame.entities.firstOrNull { it.id == id && it.teammate } }
            ?: frame.entities.filter { it.teammate }
                .minByOrNull { e -> hypot(e.x - frame.ballX, e.y - frame.ballY) }
            ?: return endBurst(frame)
        val controlledToGoal = hypot(controlled.x - goalCx, controlled.y - goalCy)
        val threatToGoal = hypot(threatX - goalCx, threatY - goalCy)
        if (controlledToGoal >= threatToGoal) return endBurst(frame)
        // Burst/cooldown: a burst runs BURST_FRAMES, then silence.
        if (frame.frameId < burstStartFrameId || frame.frameId < lastBurstEndFrameId) {
            // Frame ids regressed (session reset) — drop burst state.
            burstStartFrameId = -1L
            lastBurstEndFrameId = -1L
        }
        if (burstStartFrameId >= 0L) {
            if (frame.frameId - burstStartFrameId < BURST_FRAMES) return true
            lastBurstEndFrameId = frame.frameId
            burstStartFrameId = -1L
            return false
        }
        if (lastBurstEndFrameId >= 0L && frame.frameId - lastBurstEndFrameId < COOLDOWN_FRAMES) return false
        burstStartFrameId = frame.frameId
        return true
    }

    /** A failed gate ends any running burst (no burst straddles a dead trap). */
    private fun endBurst(frame: RuntimeFrame): Boolean {
        if (burstStartFrameId >= 0L) {
            lastBurstEndFrameId = frame.frameId
            burstStartFrameId = -1L
        }
        return false
    }
}
