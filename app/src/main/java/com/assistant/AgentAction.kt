package com.assistant






































import com.assistant.diagnostic.CrashBundleAssembler
import com.assistant.runtime.*


























import kotlin.math.*




























sealed class AgentAction {
    object ObserveOnly : AgentAction()
    object RunSelfHealCheck : AgentAction()
    object RefreshPerformance : AgentAction()
    object ReigniteFleet : AgentAction()

    // AGENT PROMOTION (piece 1): executor actions. RepairContributor
    // carries its own before-counts + repair level so the verifier can
    // judge recovery without a signature change. AuditExecution carries
    // the reconciliation finding computed at decision time.
    class RepairContributor(
        val name: String,
        val contributedBefore: Long,
        val failuresBefore: Long,
        val level: Int
    ) : AgentAction()

    class AuditExecution(
        val finding: String,
        val decisionsDelta: Long,
        val routedDelta: Long,
        val acceptedDelta: Long
    ) : AgentAction()

    // AGENT PROMOTION (piece 2): crash-bundle investigation. Carries
    // the bundle assembled at decision time (first cycles after App
    // start, previous death detected) so execute() only records it
    // and the verifier can judge the write without a signature change.
    class InvestigateLastDeath(
        val bundle: CrashBundleAssembler.CrashBundle
    ) : AgentAction()
}

/* ========
AgentDecision
======== */
