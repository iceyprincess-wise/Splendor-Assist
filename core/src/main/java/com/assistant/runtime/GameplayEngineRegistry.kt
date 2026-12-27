package com.assistant.runtime

import com.assistant.diagnostic.RuntimeLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

// ContributionResult global singleton replaced with thread-confined ArrayList snapshot return in collect() to eliminate data races and torn reads.

object GameplayEngineRegistry {
    private val contributors = CopyOnWriteArrayList<GameplayContributor>()
    private val registeredNames = ConcurrentHashMap<String, Boolean>()
    private val lastContribution = ConcurrentHashMap<String, EngineContribution>()
    private val contributed = ConcurrentHashMap<String, AtomicLong>()
    private val lastContributedMs = ConcurrentHashMap<String, AtomicLong>()
    private val failures = ConcurrentHashMap<String, AtomicLong>()
    private val collectCycles = AtomicLong(0L)
    // SPLENDOR_F31_TRUST_VISIBILITY: count frames rejected before contributors ever run.
    private val untrustedSkipped = AtomicLong(0L)

    private val registrationGeneration = AtomicLong(0L)
    private val collisions = AtomicLong(0L)
    private val sessionEpoch = AtomicLong(0L)
    @Volatile private var warmUpCompletionTimestamp: Long = 0L
    private val registrationLock = Any()

    fun getRegisteredNames(): Set<String> = registeredNames.keys.toSet()

    /**
     * Records a live emission from a contributor that routes directly to the
     * emergency lane (ContributionRegistry.offer) without returning a duplicate
     * ConAI EngineContribution. Keeps registry health metrics AND lastContribution
     * accurate so engine.log reports direct contributors as ACTIVE.
     */
    fun recordDirectContribution(engineName: String, contribution: EngineContribution? = null) {
        if (!registeredNames.containsKey(engineName)) return
        val nowMs = System.currentTimeMillis()
        contributed.computeIfAbsent(engineName) { AtomicLong(0L) }.incrementAndGet()
        lastContributedMs.computeIfAbsent(engineName) { AtomicLong(0L) }.set(nowMs)
        EngineExecutionTelemetry.recordContributed(engineName, nowMs)
        if (contribution != null) {
            lastContribution[engineName] = contribution
        }
    }

    // GER-D6 (batch 5): lastContribution was write-only — collect() stored
    // the latest accepted contribution per engine and nothing ever read it.
    // Read-only snapshot for the dashboard (DashboardInjector renders it);
    // a copy, so callers can never mutate the registry's live map.
    fun lastContributionSnapshot(): Map<String, EngineContribution> = HashMap(lastContribution)

    fun register(contributor: GameplayContributor): Boolean {
        synchronized(registrationLock) {
            if (registeredNames.putIfAbsent(contributor.engineName, true) != null) {
                collisions.incrementAndGet()
                RuntimeLogger.log("REGISTRY COLLISION: ${contributor.engineName} rejected", "RUNTIME")
                return false
            }
            var initSuccess = true
            try {
                contributor.initialize()
            } catch (t: Throwable) {
                initSuccess = false
                RuntimeLogger.log("Engine init failed ${contributor.engineName}: ${t.message}", "RUNTIME")
            }
            if (initSuccess) {
                contributors.add(contributor)
                registrationGeneration.incrementAndGet()
            } else {
                registeredNames.remove(contributor.engineName)
            }
            return initSuccess
        }
    }

    fun warmAll(): List<String> {
        // MEDIUM FIX: Removed full-lock around warmUp(). CopyOnWriteArrayList allows safe iteration.
        // This prevents serializing the lifecycle activity for the entire warm-up duration on Helio G81.
        // GER-D4: warmAll runs lock-free by design, so a concurrent resetAll()
        // can clear the registry mid-warm. sessionEpoch is bumped by resetAll()
        // only; if it moved, the warm-up this call performed belongs to a dead
        // session, so the completion timestamp must not be published for the
        // (now empty) registry.
        val epochAtStart = sessionEpoch.get()
        val failed = mutableListOf<String>()
        val snapshot = contributors.toList()
        for (c in snapshot) {
            try {
                c.warmUp()
            } catch (t: Throwable) {
                failed.add(c.engineName)
                RuntimeLogger.log("Engine warmUp failed ${c.engineName}: ${t.message}", "RUNTIME")
            }
        }
        if (sessionEpoch.get() == epochAtStart) {
            warmUpCompletionTimestamp = System.currentTimeMillis()
            RuntimeLogger.log("REGISTRY WARM COMPLETE: ${snapshot.size} engines. Failures: ${failed.size}", "RUNTIME")
        } else {
            RuntimeLogger.log("REGISTRY WARM SUPERSEDED: reset during warm-up; timestamp not published (${snapshot.size} engines attempted, ${failed.size} failures)", "RUNTIME")
        }
        return failed
    }

    fun collect(frame: RuntimeFrame): List<EngineContribution> {
        collectCycles.incrementAndGet()
        val epochAtStart = sessionEpoch.get()
        if (!frame.trusted) {
            val skipped = untrustedSkipped.incrementAndGet()
            if (skipped == 1L || skipped % 100L == 0L) {
                RuntimeLogger.log(
                    "TRUST_SKIPPED x$skipped: untrusted frame returned empty before contributors "
                        + "(core/src/main/java/com/assistant/runtime/GameplayEngineRegistry.kt collect())",
                    "RUNTIME"
                )
            }
            return emptyList()
        }
        val collectStartNanos = System.nanoTime()
        val results = ArrayList<EngineContribution>(contributors.size)
        for (c in contributors) {
            try {
                // O(1) capability culling + per-engine AntiLatency stale-frame cleansing.
                if (!c.fastGate(frame)) continue
                val al = c.antiLatency
                if (frame.capturedAtNanos > 0L && al.shouldSkipForLatency(frame.capturedAtNanos, collectStartNanos)) {
                    continue
                }
                val t0 = System.nanoTime()
                c.update(frame)
                val rawContribution = c.contribute(frame)
                al.recordWork(System.nanoTime() - t0, skipped = false)
                val contribution = rawContribution ?: continue
                if (contribution.engine != c.engineName ||
                    contribution.actionClass == ActionClass.NONE ||
                    !contribution.targetX.isFinite() || !contribution.targetY.isFinite() ||
                    !contribution.authority.isFinite() || !contribution.confidence.isFinite() ||
                    contribution.weight <= 0f || contribution.durationHintMs <= 0L ||
                    contribution.controlSlot !in 0..4 ||
                    (contribution.aimOriginX == null) != (contribution.aimOriginY == null) ||
                    contribution.aimOriginX?.isFinite() == false ||
                    contribution.aimOriginY?.isFinite() == false) continue
                if (sessionEpoch.get() == epochAtStart) {
                    val nowMs = System.currentTimeMillis()
                    lastContribution[c.engineName] = contribution
                    contributed.computeIfAbsent(c.engineName) { AtomicLong(0L) }.incrementAndGet()
                    lastContributedMs.computeIfAbsent(c.engineName) { AtomicLong(0L) }.set(nowMs)
                    EngineExecutionTelemetry.recordContributed(c.engineName, nowMs)
                }
                results.add(contribution)
            } catch (t: Throwable) {
                val currentFailures = failures.computeIfAbsent(c.engineName) { AtomicLong(0L) }.incrementAndGet()
                if (currentFailures == 1L || currentFailures % 50L == 0L) {
                    RuntimeLogger.log("ENGINE FAILURE ${c.engineName} x$currentFailures: ${t.message ?: t.javaClass.simpleName}", "RUNTIME")
                }
            }
        }
        return results
    }

    /**
     * Button-Hub targeted collection: evaluates ONLY contributors belonging to [allowedEngineNames]
     * for the exact button the user just touched, avoiding background polling of unrelated engines.
     */
    fun collectForEngines(frame: RuntimeFrame, allowedEngineNames: Set<String>): List<EngineContribution> {
        if (allowedEngineNames.isEmpty()) return emptyList()
        collectCycles.incrementAndGet()
        val epochAtStart = sessionEpoch.get()
        if (!frame.trusted) {
            untrustedSkipped.incrementAndGet()
            return emptyList()
        }
        val collectStartNanos = System.nanoTime()
        val results = ArrayList<EngineContribution>(allowedEngineNames.size)
        for (c in contributors) {
            if (c.engineName !in allowedEngineNames) continue
            try {
                if (!c.fastGate(frame)) continue
                val al = c.antiLatency
                if (frame.capturedAtNanos > 0L && al.shouldSkipForLatency(frame.capturedAtNanos, collectStartNanos)) {
                    continue
                }
                val t0 = System.nanoTime()
                c.update(frame)
                val rawContribution = c.contribute(frame)
                al.recordWork(System.nanoTime() - t0, skipped = false)
                val contribution = rawContribution ?: continue
                if (contribution.engine != c.engineName ||
                    contribution.actionClass == ActionClass.NONE ||
                    !contribution.targetX.isFinite() || !contribution.targetY.isFinite() ||
                    !contribution.authority.isFinite() || !contribution.confidence.isFinite() ||
                    contribution.weight <= 0f || contribution.durationHintMs <= 0L ||
                    contribution.controlSlot !in 0..4 ||
                    (contribution.aimOriginX == null) != (contribution.aimOriginY == null) ||
                    contribution.aimOriginX?.isFinite() == false ||
                    contribution.aimOriginY?.isFinite() == false) continue
                if (sessionEpoch.get() == epochAtStart) {
                    val nowMs = System.currentTimeMillis()
                    lastContribution[c.engineName] = contribution
                    contributed.computeIfAbsent(c.engineName) { AtomicLong(0L) }.incrementAndGet()
                    lastContributedMs.computeIfAbsent(c.engineName) { AtomicLong(0L) }.set(nowMs)
                    EngineExecutionTelemetry.recordContributed(c.engineName, nowMs)
                }
                results.add(contribution)
            } catch (t: Throwable) {
                val currentFailures = failures.computeIfAbsent(c.engineName) { AtomicLong(0L) }.incrementAndGet()
                if (currentFailures == 1L || currentFailures % 50L == 0L) {
                    RuntimeLogger.log("ENGINE FAILURE ${c.engineName} x$currentFailures: ${t.message ?: t.javaClass.simpleName}", "RUNTIME")
                }
            }
        }
        return results
    }

    fun resetAll() {
        synchronized(registrationLock) {
            sessionEpoch.incrementAndGet()
            // GER-D3: a throwing reset() used to vanish inside an empty catch.
            // Log it like warmUp/collect failures so a broken engine reset is visible.
            contributors.forEach { c -> try { c.reset() } catch (t: Throwable) { RuntimeLogger.log("Engine reset failed ${c.engineName}: ${t.message}", "RUNTIME") } }
            contributors.clear()
            registeredNames.clear()
            lastContribution.clear(); contributed.clear(); lastContributedMs.clear(); failures.clear()
            EngineExecutionTelemetry.reset()
            collectCycles.set(0L)
            untrustedSkipped.set(0L)
            registrationGeneration.set(0L)
            collisions.set(0L)
            warmUpCompletionTimestamp = 0L
        }
    }

    // SPLENDOR_V18_REGISTRY_HEALTH_BEGIN
    fun contributorCount(): Int = contributors.size

    fun collectCycleCount(): Long = collectCycles.get()

    // SPLENDOR_F31_TRUST_VISIBILITY
    fun untrustedSkippedCount(): Long = untrustedSkipped.get()

    fun isExpectedRegistered(expected: Int): Boolean = contributors.size == expected
    // SPLENDOR_V18_REGISTRY_HEALTH_END

    // AGENT PROMOTION (piece 1): per-name diagnostics + repair for
    // InAppAgentCore.RepairContributor. The snapshots are isolated copies
    // (backed by HashMap, never Collections.EmptyMap, so callers never hit
    // UnsupportedOperationException / ClassCastException and can never mutate
    // the live registry maps). reset(name) calls only that contributor's own
    // reset(); it does NOT clear the contributed / failures history (the
    // verifier reads before/after deltas) and does NOT bump the session epoch
    // (no registry-wide wipe). Returns false when the name is not registered.
    fun contributedSnapshot(): Map<String, Long> {
        val out = HashMap<String, Long>(contributed.size)
        for ((k, v) in contributed) out[k] = v.get()
        return out
    }

    fun lastContributedMsSnapshot(): Map<String, Long> {
        val out = HashMap<String, Long>(lastContributedMs.size)
        for ((k, v) in lastContributedMs) out[k] = v.get()
        return out
    }

    fun failuresSnapshot(): Map<String, Long> {
        val out = HashMap<String, Long>(failures.size)
        for ((k, v) in failures) out[k] = v.get()
        return out
    }

    fun reset(name: String): Boolean {
        val target = contributors.firstOrNull { it.engineName == name } ?: return false
        return try {
            target.reset()
            RuntimeLogger.log("REGISTRY RESET name=$name: contributor reset() completed", "RUNTIME")
            true
        } catch (t: Throwable) {
            RuntimeLogger.log("REGISTRY RESET name=$name failed: ${t.message ?: t.javaClass.simpleName}", "RUNTIME")
            false
        }
    }

    fun registryRuntimeSnapshot(): Map<String, Any> = mapOf(
        "engines" to contributors.size,
        "collectCycles" to collectCycles.get(),
        // GER-D1: "contributed" was maintained but never exposed, while
        // GlobalCrashHandler and SmartAssistControlRoomActivity both read
        // snap["contributed"] and printed null. Total accepted contributions
        // since the last reset.
        "contributed" to contributed.values.sumOf { it.get() },
        "names" to contributors.joinToString(",") { it.engineName },
        "generation" to registrationGeneration.get(),
        "collisions" to collisions.get(),
        "warmUpTimestamp" to warmUpCompletionTimestamp,
        "sessionEpoch" to sessionEpoch.get(),
        // Q68-75 (batch 5b): every contributor declares `capabilities`,
        // but nothing ever read them — the collect() comment claims "O(1)
        // capability culling" while actually gating on fastGate, not on
        // capabilities. First reader: per-capability contributor counts,
        // so the dashboard and the crash handler can see which capability
        // classes are actually registered (and which are empty).
        "capabilities" to contributors.flatMap { it.capabilities.toList() }
            .groupingBy { it }.eachCount()
    )

}
