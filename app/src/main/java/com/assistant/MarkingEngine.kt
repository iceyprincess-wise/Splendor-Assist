package com.assistant

import com.assistant.runtime.MarkingAssignment
import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * G-F — Marking Engine (engine-ideas §4).
 *
 * Gap (absence PROVEN, repo map G6): defenders were never assigned to
 * mark specific opponents. Man/zonal mark: 0 files.
 *
 * Assignments are greedy by threat: opponents are ranked by distance
 * to OUR goal (nearest first — the most dangerous), then by distance
 * to the ball; each is paired with the nearest still-free teammate.
 * The mark target is tight to the opponent (the mark stands on the
 * goal side of the man, between him and our goal, so the mark is a
 * goal-side position, not the opponent's exact pixel).
 *
 * The assignments are published on the frame (FrameAssembler) so the
 * defensive-line contributors can read the same plan, and
 * MarkingContributor drives the controlled defender to his
 * assignment. D14 guard: marking never drags the line — the assignment
 * target is clamped to stay on the goal side of the opponent and never
 * beyond the tight defensive line toward the attack end; the line
 * itself (defensiveLineX) is untouched by this engine.
 *
 * MarkingAssignment lives in com.assistant.runtime (RuntimeFrame.kt) —
 * the frame carries it, so the engine uses the same type, not a copy.
 *
 * DEFECT 6 — STICKINESS (2026-11-29): assign() used to re-pair
 * greedily every frame with no hysteresis, so assignments flickered
 * as a dragged defender moved. This object now keeps minimal state
 * (previous defender→opponent pairs + the frame each pair started):
 * a pair is kept unless the fresh pairing is clearly better (the new
 * distance beats the old one by STICK_MARGIN) or the hold timer
 * (MAX_HOLD_FRAMES) expires. State is frameId-keyed, so a session
 * reset (frameId regresses) clears it; it is read only by assign()
 * in this file. The dragged-out defender
 * (frame.draggedOutDefenderId, while frame.dragOutHeld) is excluded
 * from the free pool for the frame — his job is the gap/line
 * recovery the DefenseContributor drives him to (frame.dragOutGapX);
 * his would-be opponent is re-paired to the next free marker below,
 * never left to the dragged man.
 *
 * DEFECT 7 — LINE-VS-MAN (2026-11-29): the D14 clamp used to pull a
 * mark target back onto the line and silently free the man. Now, when
 * a mark target is clamped back onto the line, the marker is NOT
 * consumed for that opponent and the opponent is queued for a
 * re-pair to the next free marker; only if no free marker can hold
 * him tight (second clamp) is he left without an assignment — and
 * then he is NOT dropped silently: FrameAssembler derives
 * frame.unmarkedOpponentIds from exactly the opponents with no
 * assignment, so he surfaces there (DEFECT 13), and
 * MarkingContributor drives the controlled defender to the nearest
 * unmarked man when he has no assignment of his own.
 */
object MarkingEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MarkingEngine")

    /** A fresh pairing must beat the held one by this much to steal it. CHOSEN. */
    private const val STICK_MARGIN = 0.15f
    /** Max frames a pair is held against a merely-better fresh pairing (500 ms at 20 fps). CHOSEN. */
    private const val MAX_HOLD_FRAMES = 10L

    // DEFECT 6 state: previous frame's defender -> opponent pairs and
    // the frameId each pair started on. @Volatile: assign() runs on the
    // capture thread; nothing else writes these.
    @Volatile private var prevPair = mapOf<Int, Int>()
    @Volatile private var prevHeldSince = mapOf<Int, Long>()
    @Volatile private var prevFrameId = -1L

    fun assign(frame: RuntimeFrame): List<MarkingAssignment> {
        if (!frame.trusted) return emptyList()
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return emptyList()
        // Session reset: frameIds regressed — stale pairs mean nothing.
        if (frame.frameId < prevFrameId) {
            prevPair = emptyMap()
            prevHeldSince = emptyMap()
        }
        prevFrameId = frame.frameId
        // DEFECT 6: the dragged-out defender is out of shape; he does
        // not take a marking job this frame (gap cover owns him).
        val draggedOutId = if (frame.dragOutHeld) frame.draggedOutDefenderId else -1
        val teammates = frame.entities.filter { it.teammate && it.id != draggedOutId }
        val opponents = frame.entities.filter { !it.teammate }
        if (teammates.isEmpty() || opponents.isEmpty()) return emptyList()
        val goalCx = if (frame.goalDetected) frame.goalCenterX else
            if (frame.attackDirection < 0) frame.captureWidth else 0f
        val goalCy = if (frame.goalDetected) frame.goalCenterY else frame.captureHeight * 0.5f
        // Threat order: nearest our goal first, then nearest the ball.
        val ranked = opponents.sortedWith(
            compareBy(
                { e -> hypot(e.x - goalCx, e.y - goalCy) },
                { e -> hypot(e.x - frame.ballX, e.y - frame.ballY) }
            )
        )
        val byId = frame.entities.associateBy { it.id }
        // DEFECT 7 pass 1: greedy pairing, but a D14 line-clamp does NOT
        // consume the marker — the opponent is queued for a re-pair and
        // the marker stays free for the next man in threat order.
        val free = teammates.toMutableList()
        val fresh = mutableListOf<MarkingAssignment>()
        val clampedQueue = mutableListOf<RuntimeEntity>()
        for (opp in ranked) {
            val marker = free.minByOrNull { t -> hypot(t.x - opp.x, t.y - opp.y) } ?: break
            val (assignment, clamped) = assignmentForDetailed(marker.id, opp, goalCx, goalCy, frame)
            if (clamped) {
                clampedQueue.add(opp)
                continue
            }
            free.remove(marker)
            fresh.add(assignment)
        }
        // DEFECT 7 pass 2: re-pair each clamp-freed opponent to the next
        // free marker. A second clamp means no free marker can hold him
        // tight — he stays unassigned and surfaces in
        // frame.unmarkedOpponentIds (DEFECT 13), never dropped silently.
        for (opp in clampedQueue) {
            val marker = free.minByOrNull { t -> hypot(t.x - opp.x, t.y - opp.y) } ?: break
            val (assignment, clamped) = assignmentForDetailed(marker.id, opp, goalCx, goalCy, frame)
            if (clamped) continue
            free.remove(marker)
            fresh.add(assignment)
        }
        // DEFECT 6: sticky pass over the fresh pairing. A held pair
        // survives unless the fresh pairing is clearly better
        // (STICK_MARGIN) or its hold timer expired. A freed fresh
        // opponent (his defender kept his old man) is re-paired to the
        // next still-free defender, or left unassigned (unmarked list).
        val result = linkedMapOf<Int, MarkingAssignment>()
        val keptStamps = mutableMapOf<Int, Long>()
        val freedOpponents = mutableListOf<RuntimeEntity>()
        for (assignment in fresh) {
            val defId = assignment.defenderId
            val prevOppId = prevPair[defId]
            val prevOpp = if (prevOppId != null) byId[prevOppId] else null
            if (prevOpp != null && !prevOpp.teammate && prevOpp.id != assignment.opponentId &&
                result.none { it.value.opponentId == prevOpp.id }
            ) {
                val defender = byId[defId] ?: continue
                val heldSince = prevHeldSince[defId] ?: frame.frameId
                val age = frame.frameId - heldSince
                val oldDist = hypot(defender.x - prevOpp.x, defender.y - prevOpp.y)
                val newOpp = byId[assignment.opponentId]
                val newDist = if (newOpp != null) hypot(defender.x - newOpp.x, defender.y - newOpp.y) else Float.MAX_VALUE
                val clearlyBetter = newDist < oldDist * (1f - STICK_MARGIN)
                if (!clearlyBetter && age <= MAX_HOLD_FRAMES) {
                    result[defId] = assignmentFor(defId, prevOpp, goalCx, goalCy, frame)
                    keptStamps[defId] = heldSince
                    if (newOpp != null) freedOpponents.add(newOpp)
                    continue
                }
            }
            result[defId] = assignment
        }
        for (opp in freedOpponents) {
            if (result.values.any { it.opponentId == opp.id }) continue
            val usedDefenders = result.keys
            val marker = frame.entities
                .filter { it.teammate && it.id != draggedOutId && it.id !in usedDefenders }
                .minByOrNull { t -> hypot(t.x - opp.x, t.y - opp.y) } ?: continue
            val (assignment, clamped) = assignmentForDetailed(marker.id, opp, goalCx, goalCy, frame)
            if (clamped) continue
            result[marker.id] = assignment
        }
        val out = result.values.toList()
        // Publish the new state for the next frame's sticky pass.
        prevPair = out.associate { it.defenderId to it.opponentId }
        val newStamps = mutableMapOf<Int, Long>()
        for (a in out) newStamps[a.defenderId] = keptStamps[a.defenderId] ?: frame.frameId
        prevHeldSince = newStamps
        return out
    }

    /** Goal-side mark point for one defender/opponent pair. */
    fun assignmentFor(
        defenderId: Int,
        opponent: RuntimeEntity,
        goalCx: Float,
        goalCy: Float,
        frame: RuntimeFrame
    ): MarkingAssignment = assignmentForDetailed(defenderId, opponent, goalCx, goalCy, frame).first

    /**
     * Same as [assignmentFor], plus whether the D14 line clamp fired.
     * clampedByLine = true means the raw mark point lay beyond the
     * tight line toward the attack end and was pulled back onto it —
     * the marker is no longer tight on the man (DEFECT 7). A plain
     * screen-edge clamp does NOT count.
     */
    private fun assignmentForDetailed(
        defenderId: Int,
        opponent: RuntimeEntity,
        goalCx: Float,
        goalCy: Float,
        frame: RuntimeFrame
    ): Pair<MarkingAssignment, Boolean> {
        // Stand between the opponent and our goal, half a step off him:
        // 12% of the opponent-to-goal distance toward the goal.
        val dx = goalCx - opponent.x
        val dy = goalCy - opponent.y
        val dist = hypot(dx, dy).coerceAtLeast(1f)
        val step = (dist * 0.12f).coerceAtMost(40f)
        // Queue item 9 (L1b): the D14 guard this header always claimed
        // but assignmentFor never enforced — before this round the target
        // was clamped only to screen bounds, so a mark could drag its
        // man off the tight line (a drag-out SOURCE). The target must
        // never cross the tight line toward the attack end: the line is
        // the stance band [lineX ± spread/2] (frame.defensiveLineX /
        // defensiveLineSpread), the goal side is goalCx. Guarded on
        // stanceTight: without a measured stance there is no line to
        // clamp to, and the screen clamp below still applies.
        val rawTx = opponent.x + dx / dist * step
        var clampedByLine = false
        val tx = if (frame.stanceTight) {
            val halfSpread = frame.defensiveLineSpread * 0.5f
            if (goalCx <= frame.defensiveLineX) {
                val bound = frame.defensiveLineX + halfSpread
                if (rawTx > bound) clampedByLine = true
                rawTx.coerceAtMost(bound)
            } else {
                val bound = frame.defensiveLineX - halfSpread
                if (rawTx < bound) clampedByLine = true
                rawTx.coerceAtLeast(bound)
            }
        } else rawTx
        val txClamped = tx.coerceIn(0f, frame.captureWidth)
        val ty = (opponent.y + dy / dist * step).coerceIn(0f, frame.captureHeight)
        return MarkingAssignment(defenderId, opponent.id, txClamped, ty) to clampedByLine
    }
}
