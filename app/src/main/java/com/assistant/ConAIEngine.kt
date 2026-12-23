package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass

import com.assistant.runtime.EngineContribution


import com.assistant.runtime.RuntimeFrame


















import java.util.concurrent.atomic.AtomicLong

import kotlin.math.*




























object ConAIEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ConAIEngine",
        maxFrameAgeMs = 140L,
        maxComputeBudgetMs = 2f
    )

    private val metaDecisions = AtomicLong(0L)
    private val metaOverrides = AtomicLong(0L)

    // KEEPER PICK (Fix 3, 2026-12-06): best KEEPER offer by score; an
    // exact score tie breaks toward the quicker action (shorter
    // durationHintMs), so the 26 ms panic dive outranks the 28 ms bias
    // dive when both saturate on the same decision. Pure (no Android,
    // no I/O); used by both off-ball KEEPER selections in arbitrate().
    // A tie-break only — whenever scores differ the winner is unchanged.
    private fun bestKeeper(candidates: List<EngineContribution>): EngineContribution? {
        var best: EngineContribution? = null
        for (c in candidates) {
            if (c.actionClass != ActionClass.KEEPER) continue
            val b = best
            if (b == null) { best = c; continue }
            val s = c.weight * c.authority
            val bs = b.weight * b.authority
            if (s > bs || (s == bs && c.durationHintMs < b.durationHintMs)) best = c
        }
        return best
    }

    fun arbitrate(
        frame: RuntimeFrame,
        candidates: List<EngineContribution>,
        netHold: Boolean
    ): EngineContribution? {
        if (candidates.isEmpty()) return null
        metaDecisions.incrementAndGet()

        val validCandidates = candidates.filter { c ->
            c.weight.isFinite() && c.weight > 0f &&
                // TACKLE / PRESSURE_CALL (2026-11-29) are DEFEND-family:
                // a tackle tap / pressure flick must survive netHold
                // exactly like a DEFEND drag, or the new classes could
                // never dispatch.
                !(netHold && c.actionClass != ActionClass.MOVE && c.actionClass != ActionClass.DEFEND &&
                    c.actionClass != ActionClass.TACKLE && c.actionClass != ActionClass.PRESSURE_CALL &&
                    c.actionClass != ActionClass.SWITCH)
        }
        if (validCandidates.isEmpty()) return null

        if (frame.hasBall) {
            val attackingTacticalCandidates = validCandidates.filter {
                it.actionClass == ActionClass.EVADE ||
                    it.actionClass == ActionClass.SHOT ||
                    it.actionClass == ActionClass.PASS ||
                    it.actionClass == ActionClass.THROUGH ||
                    it.actionClass == ActionClass.CROSS
            }
            val bestMove = validCandidates
                .filter { it.actionClass == ActionClass.MOVE }
                .maxByOrNull { it.weight * it.authority }
            val bestUrgentTactical = attackingTacticalCandidates
                .filter {
                    it.actionClass == ActionClass.EVADE ||
                        (it.actionClass == ActionClass.SHOT && it.authority >= 0.78f)
                }
                .maxByOrNull { it.weight * it.authority }
            if (bestUrgentTactical != null && bestUrgentTactical.authority >= 0.30f) {
                metaOverrides.incrementAndGet()
                return bestUrgentTactical
            }
            val bestOtherTactical = attackingTacticalCandidates
                .filter {
                    it.actionClass != ActionClass.EVADE &&
                        !(it.actionClass == ActionClass.SHOT && it.authority >= 0.78f)
                }
                .maxByOrNull { it.weight * it.authority }
            val bestMoveScore = bestMove?.let { it.weight * it.authority } ?: 0f
            if (bestOtherTactical != null &&
                bestOtherTactical.authority >= 0.82f &&
                bestOtherTactical.weight * bestOtherTactical.authority > bestMoveScore
            ) {
                metaOverrides.incrementAndGet()
                return bestOtherTactical
            }
            if (bestMove != null) {
                return bestMove
            }
            if (bestOtherTactical != null && bestOtherTactical.authority >= 0.30f) {
                metaOverrides.incrementAndGet()
                return bestOtherTactical
            }
        }

        if (!frame.hasBall) {
            // TACKLE / PRESSURE_CALL / SWITCH are defensive actions: they belong
            // in defCandidates, or the off-ball branch returns a DEFEND offer
            // whenever one exists and SWITCH can never win arbitration.
            val defCandidates = validCandidates.filter {
                it.actionClass == ActionClass.DEFEND || it.actionClass == ActionClass.KEEPER ||
                    it.actionClass == ActionClass.TACKLE || it.actionClass == ActionClass.PRESSURE_CALL ||
                    it.actionClass == ActionClass.SWITCH
            }
            // DEFECT 8 — cover ladder (off-ball DEFEND arm only). While
            // the line is broken (frame.dragOutHeld) a COVER-mode offer
            // outranks every non-COVER DEFEND offer, whatever its
            // weight: the named rivals are BuildUpPress (authority up
            // to 1.0), BodyWeightPress (0.80 fixed) and MidfieldHold
            // (0.60 fixed) — all three can out-weigh a cover whose
            // authority is only defenderDensity, which is exactly the
            // starvation this ladder ends. This is a tie-break /
            // priority on defenseMode, NOT an authority rewrite: no
            // authority is changed, and the 0.25 authority floor below
            // still applies to the winner. A live KEEPER offer is
            // carved out before the cover rule — a save in progress
            // outranks line reform. When the line is whole
            // (dragOutHeld false) the ladder is unchanged: plain
            // weight*authority, BuildUpPress may press.
            val bestDef = if (frame.dragOutHeld) {
                val keeper = bestKeeper(defCandidates)
                val cover = defCandidates.filter {
                    it.actionClass == ActionClass.DEFEND &&
                        it.defenseMode == DefenseMode.COVER
                }.maxByOrNull { it.weight * it.authority }
                // D8 (Ed's decision, 2026-11-29): SITUATIONAL, not a
                // blanket rule. A TACKLE offer gets the KEEPER-style
                // carve-out ONLY when a genuine point-blank tackle is
                // on: BeastTackleEngine.window(frame).open — ball speed
                // <= 150 px/s, nearest teammate within 0.12 x capture
                // height of the ball, not from behind (dot <= 0.5),
                // not in our own box, hasCover (not last man), carrier
                // >= 40 px ahead of the tight line (BeastTackleEngine
                // :61-113). Then the tackle wins and takes the ball
                // right there. In every other broken-line scenario
                // COVER wins, exactly as before. PRESSURE_CALL is NOT
                // carved out: the second man comes in only once the
                // line is re-formed or the tackle is on.
                val tackle = defCandidates.filter { it.actionClass == ActionClass.TACKLE }
                    .maxByOrNull { it.weight * it.authority }
                val pointBlankTackle =
                    if (tackle != null && BeastTackleEngine.window(frame).open) tackle else null
                keeper ?: pointBlankTackle ?: cover ?: defCandidates.maxByOrNull { it.weight * it.authority }
            } else {
                // PANIC CARVE-OUT (Fix 3, 2026-12-06): a saturated KEEPER
                // offer (authority 1.0 = threat priority at/above the
                // PANIC line, since authority is priority/150 with fluid
                // 1.0 off-ball) is a save in progress — it outranks a
                // DEFEND offer whatever the learned multipliers say.
                // v347 proof: PanicSave contributed saturated (auth 1.0)
                // on 168 + 305 frames (hos3-1 / hos4-2) yet dispatched
                // 0 times in 15,128 [Dispatch] lines, because
                // PanicSave / KeeperBias / ThreatPriority all saturate
                // at authority 1.0 on the same decision with the same
                // confidence and all credits 1.0 live, so the score is
                // decided only by per-class reliability — and any exact
                // tie breaks by registration order (ThreatPriority 136,
                // KeeperBias 138, PanicSave 139), against PanicSave.
                // Same carve-out shape as the dragOutHeld branch above
                // (D8): KEEPER first, best KEEPER by score. No authority
                // rewrite, no engine-name matching, no threshold touched.
                // Falls through to the plain max when no KEEPER is
                // saturated, so every non-panic frame is unchanged.
                bestKeeper(defCandidates.filter { it.authority >= 1.0f })
                    ?: defCandidates.maxByOrNull { it.weight * it.authority }
            }
            if (bestDef != null && bestDef.authority >= 0.25f) {
                return bestDef
            }
        }

        val hasTactical = validCandidates.any { it.actionClass != ActionClass.MOVE && it.actionClass != ActionClass.NONE }
        return validCandidates.maxByOrNull { c ->
            val scale = if (c.actionClass == ActionClass.MOVE && hasTactical) 0.35f else 1.0f
            c.weight * c.authority * scale
        }
    }

    // Item 16 Letter C (B1): live reader is GameplayRoomActivity, which
    // shows metaDecisions / metaOverrides on the diagnostics screen.
    fun diagnostics(): Map<String, Any> = mapOf(
        "metaDecisions" to metaDecisions.get(),
        "metaOverrides" to metaOverrides.get()
    )
}

/* ========
ActionVerifier
======== */
