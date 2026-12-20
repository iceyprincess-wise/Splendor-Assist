package com.assistant.latency

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * High-level latency regime published by [AntiLatencyHub].
 * Kept immutable and allocation-free on read paths so every engine can
 * inspect live latency pressure on each frame without acquiring any lock.
 */
enum class LatencyRegime {
    FAST,
    ELEVATED,
    CONGESTED,
    LOCAL_BOUND,
    MEMORY_BOUND
}

/**
 * Immutable snapshot of end-to-end pipeline latency, display cadence,
 * memory pressure, and de-stacked compensation budgets.
 *
 * Swapped atomically via a single @Volatile reference in [AntiLatencyHub].
 */
data class LatencySnapshot(
    val queueMs: Float = 0f,
    val visionMs: Float = 0f,
    val decideMs: Float = 0f,
    val dispatchMs: Float = 0f,
    /** Fast pixel/motion onset latency (dispatch -> first visible change), decoupled from 800ms macro outcome timeouts. */
    val visualEffectMs: Float = 0f,
    /** Macro game-event latency (e.g. possession transfer / shot release), tracked strictly for telemetry. */
    val macroOutcomeMs: Float = 0f,
    /** Local pipeline latency: capture -> dispatch (queue + vision + decide + dispatch). */
    val localE2eMs: Float = 0f,
    /** Display panel refresh rate in Hz (default 60 Hz until DisplayManager reports panel Hz). */
    val displayHz: Float = 60f,
    /** One display frame period in milliseconds (1000 / displayHz). */
    val displayFrameMs: Float = 16.67f,
    /** Total forward lead budget (ms) calibrated strictly to true local + visual effect latency (capped <= 135ms). */
    val forwardLeadMs: Float = 24f,
    /** Lead already baked into RuntimeFrame entity/ball coordinates by FrameAssembler (ms). */
    val frameLeadAppliedMs: Float = 0f,
    /** Residual forward lead (ms) left for AimMotion/terminal so forward lead is NEVER double- or triple-stacked. */
    val residualLeadMs: Float = 24f,
    /** Mild bounded hold stretch (ms) for continuous joystick drags ONLY (discrete taps always get 0ms stretch). */
    val holdStretchMs: Long = 0L,
    /** 0..1 congestion signal derived strictly from true visual-effect / local latency (never poisoned by 800ms timeouts). */
    val congestionFactor: Float = 0f,
    /** Real OS memory tier: 0 = NORMAL, 1 = PRESSURE, 2 = CRITICAL. */
    val memoryTier: Int = 0,
    /** Android PowerManager thermal status (0 = NONE .. 6 = SHUTDOWN). */
    val thermalStatus: Int = 0,
    val regime: LatencyRegime = LatencyRegime.FAST,
    val updatedAtNanos: Long = 0L
)

/**
 * Reusable anti-latency object/data class embedded in every engine, detector,
 * contributor, and dispatch stage across the repository.
 *
 * Cleanses each engine's work and dispatch from stale-frame waste,
 * double-stacked lead overshoot, and bloated gesture durations while reporting
 * execution cost back to [AntiLatencyHub].
 */
data class EngineAntiLatency(
    val engineName: String,
    val maxFrameAgeMs: Long = 95L,
    val maxComputeBudgetMs: Float = 8f,
    val allowDurationStretch: Boolean = false,
    val maxLeadMs: Float = 110f,
    val leadMultiplier: Float = 1.0f,
    val emergencyExempt: Boolean = false
) {
    fun snapshot(): LatencySnapshot = AntiLatencyHub.current()

    fun frameAgeMs(capturedAtNanos: Long, nowNanos: Long = System.nanoTime()): Long {
        if (capturedAtNanos <= 0L) return 0L
        return ((nowNanos - capturedAtNanos) / 1_000_000L).coerceAtLeast(0L)
    }

    /**
     * Returns true when a captured frame is still fresh enough for this engine
     * to produce snappy, on-time decisions. Frames with capturedAtNanos == 0L
     * (synthetic/test frames) are treated as fresh.
     */
    fun isFresh(capturedAtNanos: Long, nowNanos: Long = System.nanoTime()): Boolean {
        if (capturedAtNanos <= 0L) return true
        val snap = AntiLatencyHub.current()
        val adaptiveLimitMs = when {
            emergencyExempt -> maxFrameAgeMs + 45L
            snap.memoryTier >= 2 -> (maxFrameAgeMs - 20L).coerceAtLeast(50L)
            snap.regime == LatencyRegime.LOCAL_BOUND -> (maxFrameAgeMs - 15L).coerceAtLeast(55L)
            else -> maxFrameAgeMs
        }
        return frameAgeMs(capturedAtNanos, nowNanos) <= adaptiveLimitMs
    }

    /**
     * Early stale-work cull: skips non-critical work when the input frame is
     * already too old to land before the game state changes.
     */
    fun shouldSkipForLatency(
        capturedAtNanos: Long,
        nowNanos: Long = System.nanoTime(),
        isEmergency: Boolean = emergencyExempt
    ): Boolean {
        if (isEmergency) return false
        if (capturedAtNanos <= 0L) return false
        val skip = !isFresh(capturedAtNanos, nowNanos)
        if (skip) AntiLatencyHub.recordEngineWork(engineName, 0L, maxComputeBudgetMs, skipped = true)
        return skip
    }

    /**
     * Computes clean forward lead (ms) for this engine without stacking on top
     * of lead already applied by FrameAssembler.
     *
     * Pass [alreadyAppliedMs] >= 0f if the caller knows exact prior lead;
     * otherwise reads [LatencySnapshot.frameLeadAppliedMs].
     */
    fun computeLeadMs(alreadyAppliedMs: Float = -1f): Float {
        val snap = AntiLatencyHub.current()
        val prior = if (alreadyAppliedMs >= 0f) alreadyAppliedMs else snap.frameLeadAppliedMs
        val desiredTotal = (snap.forwardLeadMs * leadMultiplier).coerceIn(0f, maxLeadMs)
        return (desiredTotal - prior).coerceIn(0f, maxLeadMs)
    }

    fun computeLeadSeconds(alreadyAppliedMs: Float = -1f): Float =
        computeLeadMs(alreadyAppliedMs) / 1000f

    /**
     * Projects (x, y) forward by clean de-stacked lead time, clamped to frame bounds.
     */
    fun projectPoint(
        x: Float,
        y: Float,
        vxPerSec: Float,
        vyPerSec: Float,
        width: Float,
        height: Float,
        alreadyAppliedMs: Float = -1f
    ): Pair<Float, Float> {
        if (!x.isFinite() || !y.isFinite()) return 0f to 0f
        val dt = computeLeadSeconds(alreadyAppliedMs)
        val vx = if (vxPerSec.isFinite()) vxPerSec else 0f
        val vy = if (vyPerSec.isFinite()) vyPerSec else 0f
        val maxX = if (width.isFinite() && width > 1f) width - 1f else Float.MAX_VALUE
        val maxY = if (height.isFinite() && height > 1f) height - 1f else Float.MAX_VALUE
        val px = (x + vx * dt).coerceIn(0f, maxX)
        val py = (y + vy * dt).coerceIn(0f, maxY)
        return px to py
    }

    /**
     * Cleanses a gesture duration from bloat while guaranteeing multi-tick visibility
     * on eFootball at 20-30 FPS (33-50 ms per game input tick):
     * - Discrete taps (PASS/THROUGH/SWITCH/TACKLE/PRESSURE_CALL): kept crisp inside
     *   [62, 125] ms so ACTION_DOWN + ACTION_UP reliably cross 1.5-2.5 game ticks.
     * - Authoritative joystick drags & charged actions (MOVE/EVADE/DEFEND/KEEPER/SHOT/CROSS):
     *   kept inside [90, 185] ms with bounded holdStretchMs when [allowDurationStretch] is true.
     */
    fun cleanseDuration(
        baseDurationMs: Long,
        isDiscreteTap: Boolean = !allowDurationStretch
    ): Long {
        if (isDiscreteTap) {
            return baseDurationMs.coerceIn(62L, 125L)
        }
        val stretch = if (allowDurationStretch) AntiLatencyHub.current().holdStretchMs else 0L
        return (baseDurationMs + stretch).coerceIn(90L, 185L)
    }

    /** Measures and records a block of engine work against [maxComputeBudgetMs]. */
    inline fun <T> measure(block: () -> T): T {
        val t0 = System.nanoTime()
        return try {
            block()
        } finally {
            AntiLatencyHub.recordEngineWork(engineName, System.nanoTime() - t0, maxComputeBudgetMs, skipped = false)
        }
    }

    fun recordWork(elapsedNanos: Long, skipped: Boolean = false) {
        AntiLatencyHub.recordEngineWork(engineName, elapsedNanos, maxComputeBudgetMs, skipped)
    }
}

/**
 * Central Anti-Latency Hub connecting :core and :app engines.
 *
 * Responsibilities:
 *  1. Maintains a lock-free @Volatile [LatencySnapshot] computed from true
 *     pipeline timings (queue, vision, decide, dispatch, fast visual-effect
 *     latency) completely decoupled from 800ms macro-outcome verification timeouts.
 *  2. Tracks single-budget forward lead (`frameLeadAppliedMs` -> `residualLeadMs`)
 *     so FrameAssembler, contributors, and AimMotion never double- or triple-lead.
 *  3. Bridges action cancellation/drop notifications from :core (`CentralExecutionBus`,
 *     `HybridExecutionTerminal`, `GestureBudgetGate`) back to :app verifiers
 *     (`ActionOutcomeVerifier`, `RuntimePulseEngine`, `GestureTimingFeedbackEngine`)
 *     so dropped/rejected work expires immediately instead of lingering 800ms.
 *  4. Tracks lightweight per-engine latency & skip telemetry.
 */
object AntiLatencyHub {

    private const val ALPHA_FAST = 0.22f
    private const val ALPHA_EFFECT = 0.20f
    private const val MAX_FORWARD_LEAD_MS = 135f
    private const val MAX_HOLD_STRETCH_MS = 32L
    private const val BASE_DISPLAY_HZ = 60f
    private const val MAX_TELEMETRY_ENGINES = 512

    @Volatile
    private var snapshotRef: LatencySnapshot = LatencySnapshot()

    /**
     * Hook installed by :app (e.g. SmartAssistAccessibilityEngine / RuntimeCoordinator)
     * so every dropped/cancelled action in :core cancels pending verifiers immediately.
     */
    @Volatile
    var onActionCancelled: ((actionId: String, reason: String) -> Unit)? = null

    private val updateLock = Any()

    private var queueEmaMs = 0f
    private var visionEmaMs = 0f
    private var decideEmaMs = 0f
    private var dispatchEmaMs = 0f
    private var visualEffectEmaMs = 0f
    private var macroOutcomeEmaMs = 0f
    private var displayHz = BASE_DISPLAY_HZ
    private var frameLeadAppliedMs = 0f
    private var memoryTier = 0
    private var thermalStatus = 0
    private var visualEffectSamples = 0L

    private val totalDropped = AtomicLong(0L)
    private val totalStaleCulled = AtomicLong(0L)
    private val totalCancelled = AtomicLong(0L)

    class EngineLatencyStats {
        val calls = AtomicLong(0L)
        val skips = AtomicLong(0L)
        val overBudget = AtomicLong(0L)
        val totalNanos = AtomicLong(0L)
        val maxNanos = AtomicLong(0L)
    }

    private val engineStats = ConcurrentHashMap<String, EngineLatencyStats>()
    private val engineProfiles = ConcurrentHashMap<String, EngineAntiLatency>()

    /** Returns a cached per-engine [EngineAntiLatency] instance (zero allocation after first lookup). */
    fun forEngine(engineName: String): EngineAntiLatency =
        engineProfiles.computeIfAbsent(engineName) { EngineAntiLatency(engineName = it) }

    fun current(): LatencySnapshot = snapshotRef

    fun recordVisionStage(queueMs: Float, visionMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!queueMs.isFinite() || !visionMs.isFinite() || queueMs < 0f || visionMs < 0f) return
        val q = queueMs.coerceIn(0f, 300f)
        val v = visionMs.coerceIn(0f, 300f)
        synchronized(updateLock) {
            queueEmaMs = ema(queueEmaMs, q, ALPHA_FAST)
            visionEmaMs = ema(visionEmaMs, v, ALPHA_FAST)
            publishLocked(nowNanos)
        }
    }

    fun recordVisionDuration(visionMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!visionMs.isFinite() || visionMs < 0f) return
        val v = visionMs.coerceIn(0f, 300f)
        synchronized(updateLock) {
            visionEmaMs = ema(visionEmaMs, v, ALPHA_FAST)
            publishLocked(nowNanos)
        }
    }

    fun recordDecideStage(decideMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!decideMs.isFinite() || decideMs < 0f) return
        val d = decideMs.coerceIn(0f, 250f)
        synchronized(updateLock) {
            decideEmaMs = ema(decideEmaMs, d, ALPHA_FAST)
            publishLocked(nowNanos)
        }
    }

    fun recordDispatchStage(dispatchMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!dispatchMs.isFinite() || dispatchMs < 0f) return
        val d = dispatchMs.coerceIn(0f, 250f)
        synchronized(updateLock) {
            dispatchEmaMs = ema(dispatchEmaMs, d, ALPHA_FAST)
            publishLocked(nowNanos)
        }
    }

    /**
     * Records TRUE visual action-to-effect latency (dispatch -> first visible pixel/motion
     * response in a live frame). Outliers >= 450ms are clamped so a stalled replay/UI pause
     * cannot permanently poison forward lead.
     */
    fun recordVisualEffect(effectMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!effectMs.isFinite() || effectMs <= 0f) return
        val clamped = effectMs.coerceIn(10f, 420f)
        synchronized(updateLock) {
            visualEffectEmaMs = ema(visualEffectEmaMs, clamped, ALPHA_EFFECT)
            visualEffectSamples++
            publishLocked(nowNanos)
        }
    }

    /** Records macro game-outcome latency separately (never feeds congestion or lead). */
    fun recordMacroOutcome(macroMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!macroMs.isFinite() || macroMs <= 0f) return
        val clamped = macroMs.coerceIn(15f, 1200f)
        synchronized(updateLock) {
            macroOutcomeEmaMs = ema(macroOutcomeEmaMs, clamped, 0.15f)
            publishLocked(nowNanos)
        }
    }

    fun recordFrameLeadApplied(leadMs: Float, nowNanos: Long = System.nanoTime()) {
        if (!leadMs.isFinite()) return
        val clamped = leadMs.coerceIn(0f, MAX_FORWARD_LEAD_MS)
        if (abs(clamped - frameLeadAppliedMs) < 0.5f) return
        synchronized(updateLock) {
            frameLeadAppliedMs = clamped
            publishLocked(nowNanos)
        }
    }

    fun recordDisplayRefreshHz(hz: Float, nowNanos: Long = System.nanoTime()) {
        if (!hz.isFinite() || hz < 20f || hz > 240f) return
        synchronized(updateLock) {
            displayHz = hz
            publishLocked(nowNanos)
        }
    }

    fun recordMemoryState(tier: Int, thermal: Int = thermalStatus, nowNanos: Long = System.nanoTime()) {
        val t = tier.coerceIn(0, 2)
        val th = thermal.coerceIn(0, 6)
        synchronized(updateLock) {
            if (t == memoryTier && th == thermalStatus) return
            memoryTier = t
            thermalStatus = th
            publishLocked(nowNanos)
        }
    }

    fun notifyActionCancelled(actionId: String, reason: String) {
        if (actionId.isEmpty()) return
        totalCancelled.incrementAndGet()
        try {
            onActionCancelled?.invoke(actionId, reason)
        } catch (_: Throwable) {
        }
    }

    fun recordDropped(stale: Boolean = false) {
        totalDropped.incrementAndGet()
        if (stale) totalStaleCulled.incrementAndGet()
    }

    fun recordEngineWork(
        engineName: String,
        elapsedNanos: Long,
        budgetMs: Float,
        skipped: Boolean
    ) {
        if (engineName.isEmpty()) return
        var stats = engineStats[engineName]
        if (stats == null) {
            if (engineStats.size >= MAX_TELEMETRY_ENGINES) return
            stats = engineStats.computeIfAbsent(engineName) { EngineLatencyStats() }
        }
        if (skipped) {
            stats.skips.incrementAndGet()
            totalStaleCulled.incrementAndGet()
            return
        }
        stats.calls.incrementAndGet()
        if (elapsedNanos > 0L) {
            stats.totalNanos.addAndGet(elapsedNanos)
            val budgetNanos = (budgetMs * 1_000_000f).toLong()
            if (budgetNanos > 0L && elapsedNanos > budgetNanos) {
                stats.overBudget.incrementAndGet()
            }
            var prev = stats.maxNanos.get()
            while (elapsedNanos > prev && !stats.maxNanos.compareAndSet(prev, elapsedNanos)) {
                prev = stats.maxNanos.get()
            }
        }
    }

    fun engineTelemetry(engineName: String): EngineLatencyStats? = engineStats[engineName]

    fun totalDroppedCount(): Long = totalDropped.get()
    fun totalStaleCulledCount(): Long = totalStaleCulled.get()
    fun totalCancelledCount(): Long = totalCancelled.get()

    fun snapshotMap(): Map<String, Any> {
        val s = snapshotRef
        return mapOf(
            "regime" to s.regime.name,
            "queueMs" to s.queueMs,
            "visionMs" to s.visionMs,
            "decideMs" to s.decideMs,
            "dispatchMs" to s.dispatchMs,
            "visualEffectMs" to s.visualEffectMs,
            "macroOutcomeMs" to s.macroOutcomeMs,
            "localE2eMs" to s.localE2eMs,
            "displayHz" to s.displayHz,
            "forwardLeadMs" to s.forwardLeadMs,
            "frameLeadAppliedMs" to s.frameLeadAppliedMs,
            "residualLeadMs" to s.residualLeadMs,
            "holdStretchMs" to s.holdStretchMs,
            "congestionFactor" to s.congestionFactor,
            "memoryTier" to s.memoryTier,
            "thermalStatus" to s.thermalStatus,
            "dropped" to totalDropped.get(),
            "staleCulled" to totalStaleCulled.get(),
            "cancelled" to totalCancelled.get(),
            "trackedEngines" to engineStats.size
        )
    }

    fun reset() {
        synchronized(updateLock) {
            queueEmaMs = 0f
            visionEmaMs = 0f
            decideEmaMs = 0f
            dispatchEmaMs = 0f
            visualEffectEmaMs = 0f
            macroOutcomeEmaMs = 0f
            displayHz = BASE_DISPLAY_HZ
            frameLeadAppliedMs = 0f
            memoryTier = 0
            thermalStatus = 0
            visualEffectSamples = 0L
            snapshotRef = LatencySnapshot()
        }
        totalDropped.set(0L)
        totalStaleCulled.set(0L)
        totalCancelled.set(0L)
        engineStats.clear()
    }

    private fun ema(prev: Float, sample: Float, alpha: Float): Float =
        if (prev <= 0f) sample else prev * (1f - alpha) + sample * alpha

    private fun publishLocked(nowNanos: Long) {
        val frameMs = 1000f / displayHz.coerceIn(20f, 240f)
        val localE2e = queueEmaMs + visionEmaMs + decideEmaMs + dispatchEmaMs
        val effectiveEffect = if (visualEffectSamples >= 3L && visualEffectEmaMs > 0f) {
            visualEffectEmaMs
        } else {
            // Prior to 3 visual effect samples, use local pipeline + 1.5 display frames
            (localE2e * 0.5f + frameMs * 1.5f).coerceIn(20f, 80f)
        }
        val congestion = ((effectiveEffect - 110f) / 180f).coerceIn(0f, 1f)
        val regime = when {
            memoryTier >= 2 -> LatencyRegime.MEMORY_BOUND
            visionEmaMs >= 65f || localE2e >= 110f -> LatencyRegime.LOCAL_BOUND
            congestion >= 0.45f -> LatencyRegime.CONGESTED
            congestion >= 0.20f || memoryTier == 1 || localE2e >= 65f -> LatencyRegime.ELEVATED
            else -> LatencyRegime.FAST
        }
        // Single calibrated forward lead: covers local capture-to-dispatch + half display frame +
        // 55% of visual effect onset, strictly capped <= 135ms to prevent target overshoot.
        val rawLead = (localE2e * 0.65f + effectiveEffect * 0.45f + frameMs * 0.5f)
            .coerceIn(16f, MAX_FORWARD_LEAD_MS)
        val residual = (rawLead - frameLeadAppliedMs).coerceIn(0f, MAX_FORWARD_LEAD_MS)
        val holdStretch = (congestion * MAX_HOLD_STRETCH_MS.toFloat()).toLong().coerceIn(0L, MAX_HOLD_STRETCH_MS)

        snapshotRef = LatencySnapshot(
            queueMs = queueEmaMs,
            visionMs = visionEmaMs,
            decideMs = decideEmaMs,
            dispatchMs = dispatchEmaMs,
            visualEffectMs = visualEffectEmaMs,
            macroOutcomeMs = macroOutcomeEmaMs,
            localE2eMs = localE2e,
            displayHz = displayHz,
            displayFrameMs = frameMs,
            forwardLeadMs = rawLead,
            frameLeadAppliedMs = frameLeadAppliedMs,
            residualLeadMs = residual,
            holdStretchMs = holdStretch,
            congestionFactor = congestion,
            memoryTier = memoryTier,
            thermalStatus = thermalStatus,
            regime = regime,
            updatedAtNanos = nowNanos
        )
    }
}
