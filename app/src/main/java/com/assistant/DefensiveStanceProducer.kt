package com.assistant

import com.assistant.runtime.RuntimeEntity
import kotlin.math.sqrt

/**
 * L13 — Defensive Stance Producer (DefensiveStanceProducer).
 *
 * Gap (Q68-85): the LongBall ↔ DefensiveLine handshake was missing because
 * the stance geometry itself was undefined in-repo — no stance producer
 * existed.
 *
 * Contract: in = ThreatDecision + `computeUserLine` output; out =
 * defensive stance (line position + shape); caller = VisionCore (after
 * DefensiveLineEngine.computeUserLine — this is that function's first
 * live caller); consumer = the defensive-line contributors (via
 * RuntimeFrame: defensiveLineX / defensiveLineSpread / stanceTight /
 * dragOutHeld) + LowBlockContainmentEngine (when wired — its slot span
 * reads the stance through the frame in the next round).
 *
 * D14 (Ed, §5): the stance spec is TIGHT defensive line + TIGHT
 * midfield, no break under aggressive drag-out. That is implemented as
 * clamps, not as following the players:
 *   - line spread (maxX-minX of the user line) is clamped to 25% of the
 *     capture width; the midfield spread to 30%.
 *   - the midfield sits one step ahead of the line toward the ball
 *     (12% of the width), so line and midfield stay compact together.
 *   - when a drag-out stretches the line past the tight bound, the stance
 *     does NOT follow the dragged player: the spread stays clamped and
 *     dragOutHeld=true names the hold. The line holds its shape instead
 *     of breaking.
 *   - dragOutGapX (queue item 9, L1) names WHERE the hold is: the vacated
 *     slot on the tight line — the band end (average ± half the 25%
 *     band) on the outlier side (the line end further from the average).
 *     The controlled player is driven to it by DefenseContributor: if
 *     he is the dragged-out man this is his recovery to the line; if
 *     another man was dragged out, this is the cover rotation filling
 *     the gap. One target, one joystick, either way. 0f when no
 *     drag-out is held.
 * The stance is a pure function of the user line + ball X: no threat
 * input is needed for the geometry (the ThreatDecision selects which
 * defensive behaviour runs; the stance only says where the line stands).
 * A missing user line reads found=false — never a fabricated line.
 *
 * Pure Kotlin (no Android): pinned in the batch-1 harness (group 20).
 */
data class DefensiveStance(
    val found: Boolean,
    val lineX: Float = 0f,
    val lineSpread: Float = 0f,
    val midfieldX: Float = 0f,
    val midfieldSpread: Float = 0f,
    val tight: Boolean = false,
    val dragOutHeld: Boolean = false,
    val dragOutGapX: Float = 0f
)

object DefensiveStanceProducer {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "DefensiveStanceProducer")

    /** D14 tight line: at most a quarter of the pitch width. */
    const val MAX_LINE_SPREAD_FRACTION = 0.25f
    /** D14 tight midfield: at most 30% of the pitch width. */
    const val MAX_MIDFIELD_SPREAD_FRACTION = 0.30f
    /** Midfield step ahead of the line, toward the ball. */
    const val MIDFIELD_AHEAD_FRACTION = 0.12f

    fun compute(
        userLine: DefensiveLineResult,
        ballX: Float,
        captureWidth: Float
    ): DefensiveStance {
        if (!userLine.found || captureWidth <= 0f) return DefensiveStance(found = false)
        val maxLineSpread = captureWidth * MAX_LINE_SPREAD_FRACTION
        val maxMidfieldSpread = captureWidth * MAX_MIDFIELD_SPREAD_FRACTION
        val rawSpread = (userLine.maxX - userLine.minX).coerceAtLeast(0f)
        val dragOutHeld = rawSpread > maxLineSpread
        val lineSpread = rawSpread.coerceAtMost(maxLineSpread)
        val lineX = userLine.averageX.coerceIn(0f, captureWidth)
        // Queue item 9 (L1): the vacated slot on the tight line. The
        // outlier is the line end further from the average; the slot is
        // the tight-band end (average ± half the 25% band) on that side.
        // Clamped to the capture; 0f when no drag-out is held.
        val dragOutGapX = if (dragOutHeld) {
            val outlierHigh = (userLine.maxX - lineX) >= (lineX - userLine.minX)
            val halfBand = maxLineSpread * 0.5f
            (lineX + (if (outlierHigh) halfBand else -halfBand)).coerceIn(0f, captureWidth)
        } else 0f
        val ahead = if (ballX >= lineX) 1f else -1f
        val midfieldX = (lineX + ahead * captureWidth * MIDFIELD_AHEAD_FRACTION).coerceIn(0f, captureWidth)
        val midfieldSpread = (rawSpread * 1.2f).coerceAtMost(maxMidfieldSpread)
        return DefensiveStance(
            found = true,
            lineX = lineX,
            lineSpread = lineSpread,
            midfieldX = midfieldX,
            midfieldSpread = midfieldSpread,
            tight = true,
            dragOutHeld = dragOutHeld,
            dragOutGapX = dragOutGapX
        )
    }

    /**
     * DEFECT 5 — dragged-out IDENTITY. Names WHICH defender was dragged
     * out of the tight line, so the frame can publish his id instead of
     * only the fact that a drag-out happened.
     *
     * Why this is a separate function from compute(): compute() takes a
     * DefensiveLineResult, and computeUserLine() already discarded every
     * identity (average/min/max X only) — no per-defender position
     * survives into it, so no id can be recovered there. The tracked
     * defenders live on the frame path (FrameAssembler holds the
     * projected entities), so the assembler calls this with them and
     * publishes the result. Producer computes, assembler publishes.
     *
     * Slot for each defender: X = the tight line (lineX); Y = his home
     * slot when it is known — homeY, used ONLY for the home defender
     * (homeDefenderId) and ONLY when homeFound is true; no home is ever
     * invented. Every other defender is measured against the line's
     * lateral centre (the median Y of the defenders supplied) — that
     * measured centre, not a fabricated home, is the Y fallback, and
     * it is also the fallback for the home defender when homeFound is
     * false. Displacement is Euclidean over (dx, dy), so a Y-AXIS
     * drag-out counts exactly like an X drag-out — the old X-spread
     * > 25% check alone missed a man pulled up/down the line.
     *
     * A defender counts as dragged out only past the tight bound
     * (dragOutFraction of captureWidth; default the D14 25% line
     * bound, 30% for the midfield call). The winner is the defender
     * furthest from his slot. gapY is his SIGNED Y displacement from
     * his slot (current Y minus slot Y). If no defender passes the
     * bound — or there is no line, no width, or no defenders — the
     * result is (-1, 0f): never a guessed id.
     */
    data class DraggedOutResult(val defenderId: Int = -1, val gapY: Float = 0f, val gapX: Float = 0f)

    fun identifyDraggedOut(
        defenders: List<RuntimeEntity>,
        lineX: Float,
        lineFound: Boolean,
        homeX: Float,
        homeY: Float,
        homeFound: Boolean,
        homeDefenderId: Int?,
        captureWidth: Float,
        dragOutFraction: Float = MAX_LINE_SPREAD_FRACTION
    ): DraggedOutResult {
        if (!lineFound || captureWidth <= 0f || defenders.isEmpty()) return DraggedOutResult()
        // Slot X is the tight line — except for the home defender,
        // whose own home X is his line slot (homeX is that
        // defender's position on the line, not a second line).
        val sortedY = defenders.map { it.y }.sorted()
        val lateralCentreY = sortedY[sortedY.size / 2]
        val threshold = captureWidth * dragOutFraction
        var bestId = -1
        var bestDist = 0f
        var bestGapY = 0f
        var bestGapX = 0f
        for (d in defenders) {
            val isHomeDefender = homeFound && homeDefenderId != null && d.id == homeDefenderId
            val slotX = if (isHomeDefender) homeX else lineX
            val slotY = if (isHomeDefender) homeY else lateralCentreY
            val dx = d.x - slotX
            val dy = d.y - slotY
            val dist = sqrt(dx * dx + dy * dy)
            if (dist > bestDist) {
                bestDist = dist
                bestId = d.id
                bestGapY = dy
                bestGapX = dx
            }
        }
        if (bestId < 0 || bestDist <= threshold) return DraggedOutResult()
        return DraggedOutResult(defenderId = bestId, gapY = bestGapY, gapX = bestGapX)
    }
}
