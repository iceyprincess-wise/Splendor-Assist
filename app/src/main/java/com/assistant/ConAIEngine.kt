package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass

import com.assistant.runtime.EngineContribution


import com.assistant.runtime.RuntimeFrame


















import java.util.concurrent.atomic.AtomicLong

import kotlin.math.*




























object ConAIEngine {
    private val metaDecisions = AtomicLong(0L)
    private val metaOverrides = AtomicLong(0L)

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
                    c.actionClass != ActionClass.TACKLE && c.actionClass != ActionClass.PRESSURE_CALL)
        }
        if (validCandidates.isEmpty()) return null

        val tacticalCandidates = validCandidates.filter {
            it.actionClass != ActionClass.MOVE && it.actionClass != ActionClass.NONE
        }

        if (frame.hasBall && tacticalCandidates.isNotEmpty()) {
            val bestTactical = tacticalCandidates.maxByOrNull { it.weight * it.authority }
            if (bestTactical != null && bestTactical.authority >= 0.30f) {
                metaOverrides.incrementAndGet()
                return bestTactical
            }
        }

        if (!frame.hasBall) {
            // TACKLE / PRESSURE_CALL (2026-11-29) are defensive
            // actions: they belong in defCandidates, or the off-ball
            // branch would return a DEFEND offer whenever one exists
            // and a 0.90 tackle tap could never win arbitration — the
            // new classes would have no consumer. They are not COVER
            // offers (the cover filter below still requires DEFEND).
            val defCandidates = validCandidates.filter {
                it.actionClass == ActionClass.DEFEND || it.actionClass == ActionClass.KEEPER ||
                    it.actionClass == ActionClass.TACKLE || it.actionClass == ActionClass.PRESSURE_CALL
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
                val keeper = defCandidates.filter { it.actionClass == ActionClass.KEEPER }
                    .maxByOrNull { it.weight * it.authority }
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
                defCandidates.maxByOrNull { it.weight * it.authority }
            }
            if (bestDef != null && bestDef.authority >= 0.25f) {
                return bestDef
            }
        }

        val hasTactical = tacticalCandidates.isNotEmpty()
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
