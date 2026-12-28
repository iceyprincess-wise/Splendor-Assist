package com.assistant






































import com.assistant.diagnostic.CrashBundleAssembler
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.runtime.*
import com.assistant.storage.SplendorStorageRoot


























import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*




























object AgentDecisionPolicy {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "AgentDecisionPolicy")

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

    // AGENT PROMOTION (piece 2): crash-bundle investigation runs in
    // the first 3 decide() calls only (first ~6 s after App start),
    // once per session, and only when DeathWatch reported a previous
    // death at THIS restart. The 15 min freshness window stops a
    // stale block (e.g. a death reported at an earlier restart hours
    // ago) from being re-investigated on a later clean start.
    // crashInvestigated is set BEFORE assembly: a failed assembly
    // must not re-fire the branch on the next cycle.
    @Volatile private var crashInvestigated: Boolean = false
    private const val CRASH_INVESTIGATION_CYCLES = 3L
    private const val CRASH_FRESHNESS_MS = 15 * 60 * 1000L

    private fun geaReasons(snap: Map<String, Any>): Map<String, Long> {
        @Suppress("UNCHECKED_CAST")
        val raw = snap["rejectedByReason"] as? Map<String, Any> ?: return emptyMap()
        return raw.mapValues { (it.value as? Number)?.toLong() ?: 0L }
    }

    private fun rdlExits(snap: Map<String, Any>): Map<String, Long> {
        val keys = listOf(
            "idleUntrusted", "idleUntrustedFg", "idleFgOwnUi", "idleFgForceOff",
            "idleFgNotGame", "idleFgDisabled", "idleUntrustedFrame", "idleUntrustedVariance",
            "idleNoContribution", "idleNonMatchScreen", "gateBlocked", "staleFrame", "settingsExit",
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
                val exitName = exitDelta?.first ?: "no-exit-delta"
                val exit = exitDelta?.let { "${it.first} +${it.second}" } ?: "no-exit-delta"
                "rdl-exit:$exitName" to "decisions +$dDecisions but routed +0 in this cycle; largest RDL exit delta: $exit. $context"
            }
            dRouted > 0L && dAccepted == 0L -> {
                val legName = reasonDelta?.first ?: "no-reason-delta"
                val leg = reasonDelta?.let { "${it.first} +${it.second}" } ?: "no-reason-delta"
                "gea-leg:$legName" to "routed +$dRouted but accepted +0 in this cycle; largest GEA rejection delta: $leg. $context"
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

    /**
     * AGENT PROMOTION (piece 2): assemble the crash bundle from the
     * post-mortem files DeathWatch / GlobalCrashHandler / the native
     * logger / the field log / the HealLog wrote before the death.
     * Returns null when there is no previous death, when the death
     * block is stale (not from this restart), or when any read fails
     * — a null never blocks the rest of decide(). Every read is
     * bounded (tails / heads / capped blocks); nothing here writes
     * an engine parameter or touches the gameplay path. The bundle
     * itself is the investigation record: the temp mitigation is the
     * standing policy branch named per trigger condition (registry
     * empty -> RepairContributor L2, capture wedged -> RunSelfHealCheck
     * restart), which re-applies automatically whenever its condition
     * recurs on a later cycle — this function invents no new fix.
     */
    private fun assembleCrashBundle(
        observation: RuntimeObservation
    ): CrashBundleAssembler.CrashBundle? {
        val lastDeath = try {
            DeathWatch.readLastDeath()
        } catch (_: Throwable) {
            return null
        } ?: return null
        if (lastDeath.detectedMs <= 0L) return null
        val ageMs = (System.currentTimeMillis() - lastDeath.detectedMs).coerceAtLeast(0L)
        if (ageMs > CRASH_FRESHNESS_MS) return null

        val fieldTail = try {
            CrashBundleAssembler.readTail(
                SplendorStorageRoot.file("Splendor_Field_Logs.txt"),
                CrashBundleAssembler.MAX_FIELD_LOG_TAIL_BYTES
            )
        } catch (_: Throwable) {
            ""
        }
        val healTail = try {
            CrashBundleAssembler.readTail(
                SplendorStorageRoot.file("SplendorHealLog.txt"),
                CrashBundleAssembler.MAX_HEAL_LOG_TAIL_BYTES
            )
        } catch (_: Throwable) {
            ""
        }
        val newestCrashLog = try {
            val dir = SplendorStorageRoot.directory()
            val files = dir.listFiles()
                ?.filter { it.name.startsWith("crash_log_") && it.name.endsWith(".txt") }
                ?.map { it.name to it.lastModified() }
                ?: emptyList()
            CrashBundleAssembler.newestCrashLog(files)?.let { name ->
                val head = try {
                    CrashBundleAssembler.readHead(
                        SplendorStorageRoot.file(name),
                        CrashBundleAssembler.MAX_CRASH_FILE_CHARS
                    )
                } catch (_: Throwable) {
                    ""
                }
                name to head
            }
        } catch (_: Throwable) {
            null
        }
        // Native crash file: filesDir/native_sig_crash.txt, path set in
        // App.onCreate. appContext() is null until OverlayService starts
        // RuntimeSelfHealEngine — null means "unreadable this cycle",
        // NOT "no native crash" (the assembler prints the distinction).
        val nativeHead: String? = try {
            val ctx = RuntimeSelfHealEngine.appContext()
            if (ctx == null) {
                null
            } else {
                val f = java.io.File(ctx.filesDir, "native_sig_crash.txt")
                if (!f.exists()) "" else CrashBundleAssembler.readHead(
                    f,
                    CrashBundleAssembler.MAX_CRASH_FILE_CHARS
                )
            }
        } catch (_: Throwable) {
            null
        }
        val registryEmpty = try {
            GameplayEngineRegistry.getRegisteredNames().isEmpty()
        } catch (_: Throwable) {
            false
        }
        val captureWedged = !observation.health.frameAlive || !observation.health.decisionAlive
        val pulseLine = try {
            val s = RuntimePulseEngine.snapshot()
            "congestionFactor=${s.congestionFactor} shedNonGameplay=${s.shedNonGameplay} " +
                "forwardLeadMs=${s.forwardLeadMs} localDispatchMs=${s.localDispatchMs}"
        } catch (_: Throwable) {
            "unavailable"
        }
        val agentLine = try {
            val s = InAppAgentCore.snapshot()
            "running=${s.running} cycles=${s.cycles} lastAction=${s.lastAction} " +
                "lastReason=${s.lastReason} lastVerification=${s.lastVerification} " +
                "lastVerified=${s.lastVerified}"
        } catch (_: Throwable) {
            "unavailable"
        }
        return CrashBundleAssembler.assemble(
            CrashBundleAssembler.BundleInputs(
                death = lastDeath,
                javaCrashMarkerPresent = try {
                    DeathWatch.javaCrashMarkerExists()
                } catch (_: Throwable) {
                    false
                },
                nativeCrashHead = nativeHead,
                newestCrashLog = newestCrashLog,
                lastPulseLatency = CrashBundleAssembler.extractLastPulseLine(fieldTail, "PULSE_LATENCY"),
                lastPulseRegime = CrashBundleAssembler.extractLastPulseLine(fieldTail, "PULSE_REGIME"),
                pulseSnapshotLine = pulseLine,
                agentSnapshotLine = agentLine,
                lastAgentHealBlock = CrashBundleAssembler.lastAgentHealBlock(healTail),
                registryEmpty = registryEmpty,
                captureWedged = captureWedged
            )
        )
    }

    fun decide(observation: RuntimeObservation): AgentDecision {
        decideCalls++
        val health = observation.health

        // AGENT PROMOTION (piece 2): crash-bundle investigation is
        // checked FIRST, before the accessibility guard — it only
        // reads files and writes the HealLog, so it needs no
        // accessibility runtime, and it must run before the self-heal
        // check overwrites the restart state. Priority label 110
        // keeps the descending-label invariant (checked first).
        if (decideCalls <= CRASH_INVESTIGATION_CYCLES && !crashInvestigated) {
            crashInvestigated = true
            assembleCrashBundle(observation)?.let { bundle ->
                return AgentDecision(
                    action = AgentAction.InvestigateLastDeath(bundle),
                    priority = 110,
                    reason = "Previous process death at restart (signature=${bundle.signature}, recurrence=${bundle.recurrenceCount}); crash bundle assembled."
                )
            }
        }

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

