package com.assistant






































import com.assistant.diagnostic.RuntimeLogger
import com.assistant.runtime.*


























import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*




























object AgentDecisionPolicy {

    // SPLENDOR_P11_D13: decide() is first-match-wins — the if/else ORDER is
    // the priority. The `priority` numbers are labels only, never compared,
    // and must descend in checked order (100, 90, 80, 70, 60, 50, 45, 10); the old
    // RefreshPerformance 70 contradicted the order (checked AFTER
    // ReigniteFleet 60). See also the starvation interleave in
    // InAppAgentCore.tickSafely: one branch must not monopolise cycles.
    // 6a: the bus-degraded branch was labelled 55 while checked AFTER the
    // 50 branch — restored to 45 so the labels descend in checked order.
    // (Labels only: the sole reader logs priority, never compares it.)
    // AGENT PROMOTION (piece 1): per-cycle EXEC reconciliation baselines.
    // decide() runs once per agent cycle (InAppAgentCore.tickSafely only),
    // so these deltas are the cycle's own. First cycle seeds baselines.
    @Volatile private var prevDecisions: Long = -1L
    @Volatile private var prevRouted: Long = -1L
    @Volatile private var prevAccepted: Long = -1L
    @Volatile private var prevGeaReasons: Map<String, Long> = emptyMap()
    @Volatile private var prevRdlExits: Map<String, Long> = emptyMap()
    @Volatile private var decideCalls: Long = 0L
    @Volatile private var lastAuditCause: String = ""
    @Volatile private var lastAuditCycle: Long = -1L

    // AGENT PROMOTION (piece 1): repair attempts per contributor name.
    // Level 1 = per-name reset; level 2 = full re-register. A level-1
    // repair gets a grace window (contributions need collect cycles to
    // recover — a same-tick re-check would escalate a working fix).
    private val repairAttempts = ConcurrentHashMap<String, Int>()
    private val repairCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val repairExhausted = ConcurrentHashMap<String, Boolean>()

    private const val AUDIT_SUPPRESS_CYCLES = 30L // ~60 s at 2 s/cycle
    private const val REPAIR_GRACE_MS = 20_000L // 10 cycles
    private const val REPAIR_FULL_COOLDOWN_MS = 300_000L // 5 min
    private const val REPAIR_MAX_ATTEMPTS = 4
    private const val DEAD_MIN_COLLECT_CYCLES = 100L

    private fun geaReasons(snap: Map<String, Any>): Map<String, Long> {
        @Suppress("UNCHECKED_CAST")
        val raw = snap["rejectedByReason"] as? Map<String, Any> ?: return emptyMap()
        return raw.mapValues { (it.value as? Number)?.toLong() ?: 0L }
    }

    private fun rdlExits(snap: Map<String, Any>): Map<String, Long> {
        val keys = listOf(
            "idleUntrusted", "idleUntrustedFg", "idleFgOwnUi", "idleFgForceOff",
            "idleFgNotGame", "idleFgDisabled", "idleUntrustedFrame", "idleUntrustedVariance",
            "idleNoContribution", "gateBlocked", "staleFrame", "settingsExit",
            "routeRejected", "chooseNull", "moveHeldNoTouch", "intentHeld"
        )
        return keys.associateWith { (snap[it] as? Number)?.toLong() ?: 0L }
    }

    private fun largestDelta(before: Map<String, Long>, after: Map<String, Long>): Pair<String, Long>? =
        after.entries
            .map { (k, v) -> k to (v - (before[k] ?: 0L)) }
            .filter { it.second > 0L }
            .maxByOrNull { it.second }

    /**
     * Per-cycle EXEC reconciliation. Returns an AuditExecution when the
     * counters disagree AND the cause is new or the last audit is older
     * than AUDIT_SUPPRESS_CYCLES — the live lockout disagrees every
     * cycle, and an EXEC_AUDIT every 2 s would flood the HealLog.
     */
    private fun reconcileExecution(): AgentAction.AuditExecution? {
        val rdl = try { RuntimeDecisionLoop.decisionRuntimeSnapshot() } catch (_: Throwable) { return null }
        val gea = try { GestureExecutionAuthority.executionRuntimeSnapshot() } catch (_: Throwable) { return null }
        val decisions = (rdl["decisions"] as? Number)?.toLong() ?: 0L
        val routed = (rdl["routed"] as? Number)?.toLong() ?: 0L
        val accepted = (gea["accepted"] as? Number)?.toLong() ?: 0L
        val reasons = geaReasons(gea)
        val exits = rdlExits(rdl)
        if (prevDecisions < 0L) {
            prevDecisions = decisions; prevRouted = routed; prevAccepted = accepted
            prevGeaReasons = reasons; prevRdlExits = exits
            return null
        }
        val dDecisions = decisions - prevDecisions
        val dRouted = routed - prevRouted
        val dAccepted = accepted - prevAccepted
        val reasonDelta = largestDelta(prevGeaReasons, reasons)
        val exitDelta = largestDelta(prevRdlExits, exits)
        prevDecisions = decisions; prevRouted = routed; prevAccepted = accepted
        prevGeaReasons = reasons; prevRdlExits = exits
        val gateState = try { GamePlanGate.currentState().name } catch (_: Throwable) { "?" }
        val known = try { MatchStateEngine.current().known } catch (_: Throwable) { false }
        val armed = try { GamePlanGate.armedSince(MatchStateEngine.lastFulltimeMs()) } catch (_: Throwable) { false }
        val context = "gate=$gateState known=$known armed=$armed"
        val (cause, finding) = when {
            dDecisions > 0L && dRouted == 0L -> {
                val exit = exitDelta?.let { "${it.first} +${it.second}" } ?: "no-exit-delta"
                "rdl-exit:$exit" to "decisions +$dDecisions but routed +0 in this cycle; largest RDL exit delta: $exit. $context"
            }
            dRouted > 0L && dAccepted == 0L -> {
                val leg = reasonDelta?.let { "${it.first} +${it.second}" } ?: "no-reason-delta"
                "gea-leg:$leg" to "routed +$dRouted but accepted +0 in this cycle; largest GEA rejection delta: $leg. $context"
            }
            else -> return null
        }
        if (cause == lastAuditCause && decideCalls - lastAuditCycle < AUDIT_SUPPRESS_CYCLES) return null
        lastAuditCause = cause
        lastAuditCycle = decideCalls
        return AgentAction.AuditExecution(finding, dDecisions, dRouted, dAccepted)
    }

    private fun isDeadContributor(
        name: String,
        contributed: Map<String, Long>,
        failures: Map<String, Long>,
        registered: Set<String>,
        cycles: Long
    ): Boolean =
        cycles > DEAD_MIN_COLLECT_CYCLES &&
            registered.contains(name) &&
            (failures[name] ?: 0L) > 0L &&
            (contributed[name] ?: 0L) == 0L

    /**
     * Dead-contributor detection (AGENT PROMOTION piece 1): a registered
     * contributor that has thrown at least once and never produced a
     * valid contribution over 100+ collect cycles. Most failures wins.
     * Also self-cleans the attempts map: a contributor that recovered
     * (contributing again, or re-registered fresh with zero failures)
     * drops out so a future death starts at level 1 again.
     */
    private fun findDeadContributor(): String? {
        val cycles = try { GameplayEngineRegistry.collectCycleCount() } catch (_: Throwable) { return null }
        if (cycles <= DEAD_MIN_COLLECT_CYCLES) return null
        val registered = try { GameplayEngineRegistry.getRegisteredNames() } catch (_: Throwable) { return null }
        if (registered.isEmpty()) return null
        val contributed = GameplayEngineRegistry.contributedSnapshot()
        val failures = GameplayEngineRegistry.failuresSnapshot()
        repairAttempts.keys.toList().forEach { n ->
            if (!isDeadContributor(n, contributed, failures, registered, cycles)) {
                repairAttempts.remove(n)
                repairCooldownUntilMs.remove(n)
                repairExhausted.remove(n)
            }
        }
        return registered
            .filter { isDeadContributor(it, contributed, failures, registered, cycles) }
            .maxByOrNull { failures[it] ?: 0L }
    }

    fun decide(observation: RuntimeObservation): AgentDecision {
        decideCalls++
        val health = observation.health

        if (!health.accessibilityAlive) {
            return AgentDecision(
                action = AgentAction.ObserveOnly,
                priority = 0,
                reason =
                    "Accessibility runtime is not ready; " +
                    "agent must not attempt gameplay recovery."
            )
        }

        if (!health.overlayAlive || !health.frameAlive) {
            return AgentDecision(
                action = AgentAction.RunSelfHealCheck,
                priority = 100,
                reason = "Capture/overlay path is not healthy."
            )
        }

        if (!health.decisionAlive && health.frameAlive) {
            return AgentDecision(
                action = AgentAction.RunSelfHealCheck,
                priority = 90,
                reason = "Frames are flowing but RuntimeDecisionLoop is stale."
            )
        }

        // AGENT PROMOTION (piece 1): EXEC audit outranks contributor
        // repair — a counter disagreement is the cheapest diagnostic
        // signal available, and it names the exact exit counter / GEA
        // leg for the permanent fix.
        reconcileExecution()?.let { audit ->
            return AgentDecision(
                action = audit,
                priority = 80,
                reason = "EXEC counters disagree: ${audit.finding}"
            )
        }

        // AGENT PROMOTION (piece 1): a contributor that has thrown and
        // never produced a valid contribution gets a repair, cheapest
        // first (per-name reset), escalating to a full re-register.
        findDeadContributor()?.let { name ->
            val nowMs = System.currentTimeMillis()
            val attempts = repairAttempts[name] ?: 0
            if (attempts >= REPAIR_MAX_ATTEMPTS) {
                if (repairExhausted[name] != true) {
                    repairExhausted[name] = true
                    try { RuntimeLogger.log("AGENT REPAIR EXHAUSTED name=$name after $attempts attempts; permanent fix needed", "AGENT") } catch (_: Throwable) {}
                }
            } else if ((repairCooldownUntilMs[name] ?: 0L) <= nowMs) {
                val contributed = GameplayEngineRegistry.contributedSnapshot()[name] ?: 0L
                val failures = GameplayEngineRegistry.failuresSnapshot()[name] ?: 0L
                val level = if (attempts == 0) 1 else 2
                repairAttempts[name] = attempts + 1
                repairCooldownUntilMs[name] = nowMs + if (level == 1) REPAIR_GRACE_MS else REPAIR_FULL_COOLDOWN_MS
                return AgentDecision(
                    action = AgentAction.RepairContributor(name, contributed, failures, level),
                    priority = 70,
                    reason = "Contributor $name dead (failures=$failures, contributed=0 over ${GameplayEngineRegistry.collectCycleCount()} collect cycles); repair level $level."
                )
            }
        }

        // V6 PROMOTION: booster-not-ready now has a SAFE automated recovery
        // (re-ignite fleet) instead of permanent ObserveOnly.
        if (!health.boosterAlive) {
            return AgentDecision(
                action = AgentAction.ReigniteFleet,
                priority = 60,
                reason =
                    "Booster fleet not ready (no fresh adapter heartbeats); " +
                    "re-ignite adapter services."
            )
        }

        if (observation.loadShed == "HEAVY") {
            return AgentDecision(
                action = AgentAction.RefreshPerformance,
                priority = 50,
                reason =
                    "Runtime load-shed is HEAVY; " +
                    "refresh performance telemetry and state."
            )
        }

        // F37-D9: bus-idle / dispatch-stale / gameplay-idle /
        // emergency-rejected used to fall through to a terminal ObserveOnly
        // with no recovery action (400 cycles in the 2026-11-16 session).
        // Route them to the existing self-heal check instead; the P11
        // interleave already escalates repeated self-heal to ReigniteFleet.
        if (!health.busAlive || !health.gameplayAlive || !health.dispatchAlive ||
            health.degradedReasons.contains("emergency-rejected")) {
            return AgentDecision(
                action = AgentAction.RunSelfHealCheck,
                priority = 45,
                reason = "Bus/gameplay/dispatch degraded (${health.degradedReasons}); running self-heal check."
            )
        }

        return AgentDecision(
            action = AgentAction.ObserveOnly,
            priority = 10,
            reason =
                if (health.degradedReasons.isEmpty()) {
                    "Runtime healthy; gameplay contributors own execution; agent supervisory observation only."
                } else {
                    "Runtime degraded without a safe automated recovery action."
                }
        )
    }
}

