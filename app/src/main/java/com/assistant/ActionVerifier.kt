package com.assistant






































import com.assistant.diagnostic.CrashBundleAssembler
import com.assistant.runtime.*


























import kotlin.math.*




























object ActionVerifier {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ActionVerifier")

    fun verify(
        action: AgentAction,
        before: RuntimeObservation,
        after: RuntimeObservation
    ): ActionVerification {

        return when (action) {

            AgentAction.ObserveOnly ->
                ActionVerification(
                    verified = true,
                    detail = "Observation-only decision completed."
                )

            AgentAction.RunSelfHealCheck -> {
                // SPLENDOR_P11_D06: verified only on real recovery. The old
                // `|| agentStillAlive` made verified=true whenever the daemon
                // merely kept running — 4,328 consecutive verified=true
                // cycles in the 2026-11-12 log with zero recovery.
                val recoveryImproved =
                    (!before.health.frameAlive && after.health.frameAlive) ||
                    (!before.health.decisionAlive && after.health.decisionAlive)

                ActionVerification(
                    verified = recoveryImproved,
                    detail =
                        if (recoveryImproved)
                            "Runtime health improved after self-heal action."
                        else
                            "Self-heal action produced no verified recovery yet."
                )
            }

            AgentAction.RefreshPerformance -> {
                // SPLENDOR_P11_D06: the old `after.timestampMs >=
                // before.timestampMs` is always true, so verified was a
                // tautology. RefreshPerformance is only selected while
                // load-shed is HEAVY, so verified means the shed cleared.
                val shedCleared = before.loadShed == "HEAVY" && after.loadShed != "HEAVY"
                ActionVerification(
                    verified = shedCleared,
                    detail =
                        if (shedCleared)
                            "Load-shed cleared after performance refresh (HEAVY -> ${after.loadShed})."
                        else
                            "Performance state refresh completed; load-shed still ${after.loadShed} — no verified improvement."
                )
            }

            AgentAction.ReigniteFleet -> {
                // SPLENDOR_P11_D06: the old `|| after.timestampMs >=
                // before.timestampMs` is always true, so verified was a
                // tautology even when nothing was reignited.
                val fleetImproved = !before.health.boosterAlive && after.health.boosterAlive
                ActionVerification(
                    verified = fleetImproved,
                    detail =
                        if (fleetImproved) "Booster fleet reignition verified (boosterAlive improved)."
                        else "Fleet reignition command dispatched; awaiting adapter heartbeat cross-process propagation."
                )
            }

            // AGENT PROMOTION (piece 1): verified by the contributor's own
            // output, never by "command invoked". Level 1: contributed
            // count for that name rising. Level 2 (full re-register, async):
            // verified when the name is registered again — contribution
            // recovery is judged on later cycles by the policy's
            // self-cleaning, not in this tick. A level-1 "not verified"
            // in-cycle usually means no collect cycle ran between the
            // repair and this check, not that the repair failed — the
            // grace window in the policy gives it 10 cycles to recover.
            is AgentAction.RepairContributor -> {
                val contributedNow = GameplayEngineRegistry.contributedSnapshot()[action.name] ?: 0L
                val failuresNow = GameplayEngineRegistry.failuresSnapshot()[action.name] ?: 0L
                val registeredNow = GameplayEngineRegistry.getRegisteredNames().contains(action.name)
                val verified = if (action.level == 1) {
                    contributedNow > action.contributedBefore
                } else {
                    registeredNow
                }
                ActionVerification(
                    verified = verified,
                    detail = "RepairContributor ${action.name} level=${action.level}: contributed ${action.contributedBefore} -> $contributedNow, failures ${action.failuresBefore} -> $failuresNow, registered=$registeredNow."
                )
            }

            is AgentAction.AuditExecution -> {
                ActionVerification(
                    verified = true,
                    detail = "EXEC_AUDIT: ${action.finding}"
                )
            }

            // AGENT PROMOTION (piece 2): verified by reading back the
            // bundle from the HealLog's in-memory event store
            // (healEvents is updated synchronously in record() before
            // the async HealLogIO file write, so a present event proves
            // the bundle was accepted for write; the file write itself
            // is async and is NOT claimed here). The match is on
            // category + signature so an unrelated bundle cannot
            // verify this action.
            is AgentAction.InvestigateLastDeath -> {
                val present = try {
                    RuntimeSelfHealEngine.healEvents.any {
                        it.category == CrashBundleAssembler.BUNDLE_CATEGORY &&
                            it.fix.contains(action.bundle.signature)
                    }
                } catch (_: Throwable) {
                    false
                }
                ActionVerification(
                    verified = present,
                    detail =
                        if (present)
                            "Crash bundle present in HealLog (signature=${action.bundle.signature}, recurrence=${action.bundle.recurrenceCount}); file write async via HealLogIO to /sdcard/Splendor-Assist/SplendorHealLog.txt."
                        else
                            "Crash bundle NOT found in HealLog after InvestigateLastDeath — recordAgentHeal did not store the event."
                )
            }
        }
    }
}

// 6a: the trailing KDoc below described AttackAxisModel (horizontal
// attack-axis inference) — it was a mega-file split leftover at the
// end of this file. Moved verbatim to AttackAxisModel.kt.
