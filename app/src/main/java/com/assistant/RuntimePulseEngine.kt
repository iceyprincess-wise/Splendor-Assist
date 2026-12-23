package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import kotlin.math.max
import kotlin.math.min

// RuntimePulseEngine — Phase 1, MEASUREMENT ONLY (Splendor-Assist, 2026-12-09).
//
// The one cheap service engine Ed asked for: a zero-overhead end-to-end
// timing instrument that separates "my Redmi 15C 4G is slow" from "Konami's
// server/game is reacting slowly", using ONLY timestamps the pipeline
// already produces. It is NOT a performance engine and NOT a gameplay
// engine: it never blocks, cancels, throttles or slows any decision.
// It only RECORDS and CLASSIFIES.
//
// Cost in (per frame / per gesture):
//   * 0 extra threads, 0 sockets, 0 file I/O on the hot path.
//   * 0 heap allocations per frame/per gesture (primitive fields +
//     pre-allocated 64-slot ring + pre-allocated 11-bucket histogram).
//   * System.nanoTime() only (monotonic, immune to NTP/wall-clock jumps).
//   * At most ONE log line per 30 s (PULSE_LATENCY) + one line per regime
//     transition (PULSE_REGIME). Never per frame, never per gesture.
//
// The five legs (all nanos, all already existing at the hook sites):
//   [T0] capturedAtNanos    frame acquired (OverlayService)
//   [T1] visionStartedNanos vision coroutine starts (OverlayService)
//   [T2] assembleEndNanos   FrameAssembler.assemble returns (OverlayService)
//   [T3] submitNanos        bus accepts the gesture (RDL/AGC/LDIE/OCR)
//   [T4] dispatchedNanos    bus consumes + OS/shell accepts (SAAE busRunnable)
//   [T5] verifiedNanos      ActionOutcomeVerifier confirms the visual effect
//   Leg 1 queueMs   = T1 - T0   (LOCAL OS / CPU contention)
//   Leg 2 visionMs  = T2 - T1   (LOCAL vision / native cost)
//   Leg 3 decideMs  = T3 - T2   (LOCAL contributors + ConAI)
//   Leg 4 dispatchMs= T4 - T3   (LOCAL bus queue + Accessibility/Shizuku)
//   Leg 5 effectMs  = T5 - T4   (GAME + KONAMI SERVER congestion proxy)
//   localE2eMs = T4 - T0 (legs 1-4). responseMs = effectMs (leg 5).
//
// Honest nomenclature: effectMs is NEVER called "network ping" or
// "Konami RTT". It is the observed dispatch->confirmed-visual-effect
// delay. Only when localE2e is fast AND effect is slow (or effects
// expire unconfirmed) is the regime SERVER_CONGESTED — a classification,
// not a packet measurement. This app cannot ping Konami's match server.
//
// Phase 1 wires RECORDING ONLY. EngineLatencyProfile.snapshot() is a data
// model only — no engine reads it yet (Phase 2 wires the feeds, bounded
// and toggleable, after on-device Phase 1 logs prove the baselines).
// Every per-engine latency parameter named in the Gemini plan
// (VisionCore.networkRttMs, AGC.networkRttMs, LatencyDefeatingInputEngine
// .latencyCompensationMs, RuntimeDecisionLoop.forwardLatencyNanos) stays
// at its live default in Phase 1 — UNCHANGED, zero writers added.

enum class BottleneckRegime {
    NOMINAL,
    SERVER_CONGESTED,
    LOCAL_CPU_VISION,
    LOCAL_MEMORY,
    COMBINED
}

/**
 * Per-engine embedded latency/congestion profile (data model ONLY in
 * Phase 1 — computed from live measurements, read by nobody yet).
 */
data class EngineLatencyProfile(
    val forwardLeadMs: Long = 0L,
    val holdStretchMs: Float = 0f,
    val localDispatchMs: Long = 0L,
    val congestionFactor: Float = 0f,
    val shedNonGameplay: Boolean = false
)

object RuntimePulseEngine {

    // ---- Tunable thresholds (initial conservative defaults; log-tuned
    // on device in Phase 2 — never silently re-tuned) ----
    const val BASELINE_LOCAL_EFFECT_MS = 85f
    const val SERVER_CONGESTED_ON_MS = 180f
    const val SERVER_CONGESTED_OFF_MS = 130f
    const val LOCAL_CPU_ON_MS = 110f
    const val LOCAL_CPU_OFF_MS = 75f
    const val VISION_SLOW_ON_MS = 75f
    const val VISION_SLOW_OFF_MS = 50f
    const val MIN_EFFECT_SAMPLES = 4
    const val EXPIRED_STREAK_FLOOR = 3
    const val STALE_DECAY_MS = 10_000L
    const val LOG_INTERVAL_NANOS = 30_000_000_000L
    const val EFFECT_EXPIRE_NANOS = 800_000_000L // matches AOV 800 ms window
    const val RING_SIZE = 64
    const val RING_MASK = 63 // RING_SIZE - 1 (power of two)

    // Histogram bucket upper edges (ms). 11 buckets: <=10, <=20, <=30,
    // <=40, <=50, <=60, <=80, <=100, <=150, <=250, >250.
    val HISTOGRAM_EDGES_MS = longArrayOf(10L, 20L, 30L, 40L, 50L, 60L, 80L, 100L, 150L, 250L)

    // Memory tiers from ComponentCallbacks2 levels (raw ints, no Android
    // import — keeps the core unit-testable on the JVM).
    const val MEMORY_NORMAL = 0
    const val MEMORY_PRESSURE = 1
    const val MEMORY_CRITICAL = 2

    // ---- Live state: primitive fields only, no allocations ----
    @Volatile var queueEmaMs: Float = 0f; private set
    @Volatile var visionEmaMs: Float = 0f; private set
    @Volatile var decideEmaMs: Float = 0f; private set
    @Volatile var dispatchEmaMs: Float = 0f; private set
    @Volatile var effectEmaMs: Float = 0f; private set
    @Volatile var localE2eEmaMs: Float = 0f; private set
    @Volatile var congestionFactor: Float = 0f; private set
    @Volatile var regime: BottleneckRegime = BottleneckRegime.NOMINAL; private set
    @Volatile var memoryTier: Int = MEMORY_NORMAL; private set
    @Volatile var thermalStatus: Int = 0; private set // PowerManager THERMAL_STATUS_* (0 = NONE)

    @Volatile var effectSamples: Long = 0L; private set
    @Volatile var confirmedCount: Long = 0L; private set
    @Volatile var expiredCount: Long = 0L; private set
    @Volatile var expiredStreak: Long = 0L; private set
    @Volatile var busySkipCount: Long = 0L; private set
    @Volatile var staleSkipCount: Long = 0L; private set
    @Volatile var submitExpiredCount: Long = 0L; private set
    @Volatile var saturatedAssembleCount: Long = 0L; private set
    @Volatile var assembleCount: Long = 0L; private set
    @Volatile var captureAcquiredFps: Float = 0f; private set
    @Volatile var captureAdmittedFps: Float = 0f; private set
    @Volatile var captureProcessedFps: Float = 0f; private set

    @Volatile private var lastAssembleEndNanos: Long = 0L
    @Volatile private var lastEffectNanos: Long = 0L
    @Volatile private var lastLogNanos: Long = 0L
    // Frames between the pre-effect frame and the confirming frame of
    // the most recent confirmed effect (PULSE-FIX P2-7c).
    @Volatile var lastEffectFrames: Long = 0L; private set

    // 64-slot pending ring: submit -> dispatch matching without any
    // HashMap/String allocation on the hot path. Slots are keyed by
    // actionId.hashCode() (Int); a hash collision can misattribute one
    // gesture's legs — measurement-only, never a decision input.
    // submitNanos == 0L marks an empty slot (nanoTime is never 0 live).
    private val ringHash = IntArray(RING_SIZE)
    private val ringCaptured = LongArray(RING_SIZE)
    private val ringSubmit = LongArray(RING_SIZE)
    @Volatile private var ringCursor: Int = 0
    private val ringLock = Any()
    // PULSE-FIX P1-5: single lock guarding every counter increment plus
    // updateRegime/maybeLog check-then-act. The engine is called from
    // 5 thread families; @Volatile var ++ was a non-atomic
    // read-modify-write. No new threads, no hot-path allocation
    // (a monitor enter, re-entrant for nested updateRegime/maybeLog).
    private val stateLock = Any()

    // 11-bucket local-E2E histogram (exact allocation-free p50/p95).
    private val e2eHistogram = LongArray(11)
    @Volatile private var e2eHistogramTotal: Long = 0L

    // Log sink: defaults to RuntimeLogger, replaceable in unit tests so
    // the engine never touches Android logging under test. The lambda
    // body only runs when a line is actually emitted.
    var logSink: (message: String, tag: String) -> Unit = { message, tag ->
        try { RuntimeLogger.log(message, tag) } catch (_: Throwable) { }
    }

    // ---- EWMA helper (pure) ----
    fun ewma(prev: Float, sample: Float, alpha: Float): Float =
        if (prev <= 0f) sample else prev + alpha * (sample - prev)

    private fun msBetween(startNanos: Long, endNanos: Long): Long {
        if (startNanos <= 0L || endNanos <= startNanos) return -1L
        val ms = (endNanos - startNanos) / 1_000_000L
        return if (ms > 60_000L) -1L else ms // >60 s is a stale/clock anomaly, not a leg
    }

    // ---- Hook 1: FrameAssembler.assemble — saturation leg ----
    // assembleNanos is the nanoTime() taken right after leadMs is computed.
    fun recordAssemble(capturedAtNanos: Long, assembleNanos: Long, leadMs: Float) {
        synchronized(stateLock) {
            val ageMs = msBetween(capturedAtNanos, assembleNanos)
            if (ageMs < 0L) return
            assembleCount++
            if (leadMs >= 100f) saturatedAssembleCount++
        }
    }

    // ---- Hook 2: OverlayService after FrameAssembler.assemble ----
    fun recordVision(capturedAtNanos: Long, visionStartedNanos: Long, assembleEndNanos: Long) {
        synchronized(stateLock) {
            maybeDecay(assembleEndNanos)
            val queueMs = msBetween(capturedAtNanos, visionStartedNanos)
            if (queueMs >= 0L) queueEmaMs = ewma(queueEmaMs, queueMs.toFloat(), 0.2f)
            val visionMs = msBetween(visionStartedNanos, assembleEndNanos)
            if (visionMs >= 0L) visionEmaMs = ewma(visionEmaMs, visionMs.toFloat(), 0.2f)
            if (queueMs >= 0L || visionMs >= 0L) {
                com.assistant.latency.AntiLatencyHub.recordVisionStage(
                    if (queueMs >= 0L) queueMs.toFloat() else queueEmaMs,
                    if (visionMs >= 0L) visionMs.toFloat() else visionEmaMs,
                    assembleEndNanos
                )
            }
            if (assembleEndNanos > 0L) lastAssembleEndNanos = assembleEndNanos
            updateRegime()
            maybeLog(assembleEndNanos)
        }
    }

    // ---- Hook 3: bus-accept sites (RDL / AGC / LDIE / OverlayService OCR) ----
    fun recordSubmit(actionIdHash: Int, capturedAtNanos: Long, submitNanos: Long) {
        if (submitNanos <= 0L) return
        synchronized(stateLock) {
            maybeDecay(submitNanos)
            val assembleEnd = lastAssembleEndNanos
            if (capturedAtNanos > 0L && assembleEnd > 0L) {
                val decideMs = msBetween(assembleEnd, submitNanos)
                if (decideMs in 0L..5000L) {
                    decideEmaMs = ewma(decideEmaMs, decideMs.toFloat(), 0.2f)
                    com.assistant.latency.AntiLatencyHub.recordDecideStage(decideMs.toFloat(), submitNanos)
                }
            }
            synchronized(ringLock) {
                val idx = ringCursor and RING_MASK
                ringCursor++
                ringHash[idx] = actionIdHash
                ringCaptured[idx] = capturedAtNanos
                ringSubmit[idx] = submitNanos
            }
            maybeLog(submitNanos)
        }
    }

    /**
     * Removes a rejected, cancelled, or dropped submission from the 64-slot ring
     * immediately so it never lingers 800 ms and inflates [submitExpiredCount].
     */
    fun recordCancel(actionIdHash: Int) {
        synchronized(ringLock) {
            for (k in 0 until RING_SIZE) {
                val idx = (ringCursor - 1 - k) and RING_MASK
                if (ringSubmit[idx] != 0L && ringHash[idx] == actionIdHash) {
                    ringSubmit[idx] = 0L
                    ringCaptured[idx] = 0L
                    break
                }
            }
        }
    }

    // ---- Hook 4: SAAE busRunnable consume site (alongside GTFE) ----
    fun recordDispatch(actionIdHash: Int, dispatchNanos: Long) {
        if (dispatchNanos <= 0L) return
        synchronized(stateLock) {
        maybeDecay(dispatchNanos)
        var submitNanos = 0L
        var capturedAtNanos = 0L
        synchronized(ringLock) {
            for (i in 0 until RING_SIZE) {
                val s = ringSubmit[i]
                if (s != 0L && dispatchNanos - s > EFFECT_EXPIRE_NANOS) {
                    ringSubmit[i] = 0L
                    ringCaptured[i] = 0L
                    submitExpiredCount++
                }
            }
            for (k in 0 until RING_SIZE) {
                val idx = (ringCursor - 1 - k) and RING_MASK
                if (ringSubmit[idx] != 0L && ringHash[idx] == actionIdHash) {
                    submitNanos = ringSubmit[idx]
                    capturedAtNanos = ringCaptured[idx]
                    ringSubmit[idx] = 0L
                    ringCaptured[idx] = 0L
                    break
                }
            }
        }
        if (submitNanos <= 0L) return
        val dispatchMs = msBetween(submitNanos, dispatchNanos)
        if (dispatchMs >= 0L) {
            dispatchEmaMs = ewma(dispatchEmaMs, dispatchMs.toFloat(), 0.2f)
            com.assistant.latency.AntiLatencyHub.recordDispatchStage(dispatchMs.toFloat(), dispatchNanos)
        }
        if (capturedAtNanos > 0L) {
            val e2eMs = msBetween(capturedAtNanos, dispatchNanos)
            if (e2eMs >= 0L) {
                localE2eEmaMs = ewma(localE2eEmaMs, e2eMs.toFloat(), 0.2f)
                recordE2eHistogram(e2eMs)
            }
        }
        updateRegime()
        maybeLog(dispatchNanos)
        }
    }

    private fun recordE2eHistogram(e2eMs: Long) {
        var bucket = 0
        while (bucket < HISTOGRAM_EDGES_MS.size && e2eMs > HISTOGRAM_EDGES_MS[bucket]) bucket++
        synchronized(ringLock) {
            e2eHistogram[bucket]++
            e2eHistogramTotal++
        }
    }

    fun percentileFromHistogram(hist: LongArray, total: Long, p: Double): Long {
        if (total <= 0L) return 0L
        val target = max(1L, (total * p).toLong())
        var acc = 0L
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= target) {
                return if (i < HISTOGRAM_EDGES_MS.size) HISTOGRAM_EDGES_MS[i] else 251L
            }
        }
        return 251L
    }

    fun e2eP50Ms(): Long = synchronized(ringLock) {
        percentileFromHistogram(e2eHistogram.copyOf(), e2eHistogramTotal, 0.50)
    }

    fun e2eP95Ms(): Long = synchronized(ringLock) {
        percentileFromHistogram(e2eHistogram.copyOf(), e2eHistogramTotal, 0.95)
    }

    fun confirmRatio(): Float {
        val total = confirmedCount + expiredCount
        return if (total <= 0L) 1f else confirmedCount.toFloat() / total.toFloat()
    }

    // ---- Hook 5a: AOV verify() confirmed effect ----
    fun recordEffectConfirmed(dispatchAtNanos: Long, verifiedNanos: Long, preFrameId: Long, currentFrameId: Long) {
        val effectMs = msBetween(dispatchAtNanos, verifiedNanos)
        if (effectMs < 0L) return
        synchronized(stateLock) {
            effectEmaMs = ewma(effectEmaMs, effectMs.toFloat(), 0.15f)
            effectSamples++
            confirmedCount++
            expiredStreak = 0L
            val frames = currentFrameId - preFrameId
            if (frames >= 0L) lastEffectFrames = frames
            lastEffectNanos = verifiedNanos
            com.assistant.latency.AntiLatencyHub.recordVisualEffect(effectMs.toFloat(), verifiedNanos)
            updateRegime()
            maybeLog(verifiedNanos)
        }
    }

    // ---- Hook 5b: AOV verify() 800 ms expired sweep ----
    fun recordEffectExpired(atNanos: Long) {
        synchronized(stateLock) {
            expiredCount++
            expiredStreak++
            lastEffectNanos = if (atNanos > 0L) atNanos else lastEffectNanos
            updateRegime()
        }
    }

    // ---- Skip counters & capture FPS proof (OverlayService fed via pass-through) ----
    fun recordBusySkip() { synchronized(stateLock) { busySkipCount++ } }
    fun recordStaleSkip() { synchronized(stateLock) { staleSkipCount++ } }
    fun recordCaptureFps(acquiredFps: Float, admittedFps: Float, processedFps: Float) {
        if (acquiredFps.isFinite() && acquiredFps >= 0f) captureAcquiredFps = acquiredFps
        if (admittedFps.isFinite() && admittedFps >= 0f) captureAdmittedFps = admittedFps
        if (processedFps.isFinite() && processedFps >= 0f) captureProcessedFps = processedFps
    }

    // ---- Real OS memory reading (DeathWatch 10s probe — fixes Android 14/15/16 trim blindness) ----
    // Calibrated for 4GB HyperOS 4 (threshold ~216MB): CRITICAL <= 1.15x (~248MB, +50MB before 198MB LMK),
    // PRESSURE <= 1.40x (~302MB), avoiding false permanent Tier 2 during normal 265-340MB live match play.
    fun onMemoryReading(availBytes: Long, thresholdBytes: Long, lowMemory: Boolean): Int {
        if (availBytes <= 0L || thresholdBytes <= 0L) return memoryTier
        val newTier = when {
            lowMemory || availBytes <= (thresholdBytes * 1.15).toLong() -> MEMORY_CRITICAL
            availBytes <= (thresholdBytes * 1.40).toLong() -> MEMORY_PRESSURE
            else -> MEMORY_NORMAL
        }
        applyMemoryTier(newTier, availBytes / (1024L * 1024L), thresholdBytes / (1024L * 1024L))
        return newTier
    }

    private fun applyMemoryTier(newTier: Int, availMb: Long = -1L, thresholdMb: Long = -1L) {
        synchronized(stateLock) {
            val oldTier = memoryTier
            if (newTier == oldTier) return
            memoryTier = newTier
            com.assistant.latency.AntiLatencyHub.recordMemoryState(newTier, thermalStatus)
            val prevRegime = regime
            updateRegime()
            if (regime == prevRegime) {
                try {
                    val memNote = if (availMb >= 0L) " avail=${availMb}MB thresh=${thresholdMb}MB" else ""
                    logSink("PULSE_REGIME $prevRegime -> $regime memoryTier=$oldTier->$newTier$memNote", "PULSE")
                } catch (_: Throwable) { }
            }
        }
    }

    fun onMemoryTrim(level: Int) {
        val newTier = when (level) {
            5 -> MEMORY_NORMAL
            10 -> MEMORY_PRESSURE
            15 -> MEMORY_CRITICAL
            else -> return // 20 UI_HIDDEN, 40/60/80 background: not pressure
        }
        applyMemoryTier(newTier)
    }

    fun onLowMemory() {
        applyMemoryTier(MEMORY_CRITICAL)
    }

    fun onThermalStatus(status: Int) {
        thermalStatus = status
        com.assistant.latency.AntiLatencyHub.recordMemoryState(memoryTier, status)
    }

    // ---- Regime classifier (pure decision math, hysteresis) ----
    // serverCongested: effect slow with enough samples, OR 3+ consecutive
    // expired effects while local is fast (game swallowing inputs).
    // localCpu: local E2E slow, or vision alone slow. Memory: OS trim.
    // Hysteresis: a regime entered on its ON threshold only exits on its
    // OFF threshold, so one noisy frame never flaps the regime.
    fun decideRegime(
        effectEma: Float,
        localE2eEma: Float,
        visionEma: Float,
        samples: Long,
        expiredStreakNow: Long,
        memoryTierNow: Int,
        current: BottleneckRegime
    ): BottleneckRegime {
        val serverOn = (samples >= MIN_EFFECT_SAMPLES && effectEma >= SERVER_CONGESTED_ON_MS) ||
            (expiredStreakNow >= EXPIRED_STREAK_FLOOR && localE2eEma < 100f)
        val serverOff = effectEma < SERVER_CONGESTED_OFF_MS && expiredStreakNow < EXPIRED_STREAK_FLOOR
        val cpuOn = localE2eEma >= LOCAL_CPU_ON_MS || visionEma >= VISION_SLOW_ON_MS
        val cpuOff = localE2eEma < LOCAL_CPU_OFF_MS && visionEma < VISION_SLOW_OFF_MS
        val serverActive = when (current) {
            BottleneckRegime.SERVER_CONGESTED, BottleneckRegime.COMBINED -> !serverOff
            else -> serverOn
        }
        val cpuActive = when (current) {
            BottleneckRegime.LOCAL_CPU_VISION, BottleneckRegime.COMBINED -> !cpuOff
            else -> cpuOn
        }
        val memoryActive = memoryTierNow == MEMORY_CRITICAL
        return when {
            serverActive && (cpuActive || memoryActive) -> BottleneckRegime.COMBINED
            serverActive -> BottleneckRegime.SERVER_CONGESTED
            cpuActive && memoryActive -> BottleneckRegime.COMBINED
            cpuActive -> BottleneckRegime.LOCAL_CPU_VISION
            memoryActive -> BottleneckRegime.LOCAL_MEMORY
            else -> BottleneckRegime.NOMINAL
        }
    }

    private fun updateRegime() {
        synchronized(stateLock) {
        val next = decideRegime(
            effectEmaMs, localE2eEmaMs, visionEmaMs,
            effectSamples, expiredStreak, memoryTier, regime
        )
        if (next != regime) {
            val prev = regime
            regime = next
            congestionFactor = computeCongestionFactor()
            try {
                logSink(
                    "PULSE_REGIME $prev -> $next effectEmaMs=${effectEmaMs.toInt()} " +
                        "localE2eEmaMs=${localE2eEmaMs.toInt()} confirmRatio=${"%.2f".format(confirmRatio())} " +
                        "congestionFactor=${"%.2f".format(congestionFactor)}",
                    "PULSE"
                )
            } catch (_: Throwable) { }
        } else {
            congestionFactor = computeCongestionFactor()
        }
        }
    }

    // Smooth linear ramp 0.0 -> 1.0, reaching 1.0 at ~305 ms effect delay;
    // floor 0.5 when 3+ effects expired in a row while local is fast.
    fun computeCongestionFactor(): Float {
        var f = ((effectEmaMs - BASELINE_LOCAL_EFFECT_MS) / 220f).coerceIn(0f, 1f)
        if (expiredStreak >= EXPIRED_STREAK_FLOOR && localE2eEmaMs < 100f) f = max(f, 0.5f)
        return f
    }

    // Anti-stale decay: no confirmed/expired effect for >10 s (menu /
    // pause / cutscene) must never leave congestion latched into the
    // next kickoff.
    private fun maybeDecay(nowNanos: Long) {
        synchronized(stateLock) {
            val last = lastEffectNanos
            if (last > 0L && nowNanos - last > STALE_DECAY_MS * 1_000_000L) {
                // PULSE-FIX P0-2: reset the stale measurements themselves,
                // or the next dispatch re-latches SERVER_CONGESTED from
                // the old effectEmaMs/samples. Recompute the regime —
                // never force NOMINAL: a COMBINED regime must fall back
                // to its surviving local leg (CPU/memory). updateRegime
                // logs the PULSE_REGIME transition if it changed.
                effectEmaMs = 0f
                congestionFactor = 0f
                effectSamples = 0L
                expiredStreak = 0L
                lastEffectNanos = 0L
                updateRegime()
            }
        }
    }

    private fun maybeLog(nowNanos: Long) {
        synchronized(stateLock) {
        val last = lastLogNanos
        if (last == 0L) {
            lastLogNanos = nowNanos
            return // first stamp only; the first real line comes 30 s later
        }
        if (nowNanos - last < LOG_INTERVAL_NANOS) return
        lastLogNanos = nowNanos
        try {
            logSink(
                "PULSE_LATENCY queueEmaMs=${queueEmaMs.toInt()} visionEmaMs=${visionEmaMs.toInt()} " +
                    "decideEmaMs=${decideEmaMs.toInt()} dispatchEmaMs=${dispatchEmaMs.toInt()} " +
                    "effectEmaMs=${effectEmaMs.toInt()} localE2eEmaMs=${localE2eEmaMs.toInt()} " +
                    "e2eP50=${e2eP50Ms()} e2eP95=${e2eP95Ms()} " +
                    "capFps=${"%.1f".format(captureAcquiredFps)} admFps=${"%.1f".format(captureAdmittedFps)} " +
                    "procFps=${"%.1f".format(captureProcessedFps)} targetFps=${MemoryCaptureGateEngine.targetFps} " +
                    "confirmRatio=${"%.2f".format(confirmRatio())} confirmed=$confirmedCount expired=$expiredCount " +
                    "busySkips=$busySkipCount staleSkips=$staleSkipCount submitExpired=$submitExpiredCount effectFrames=$lastEffectFrames " +
                    "assemble=${assembleCount} saturated=${saturatedAssembleCount} " +
                    "regime=$regime congestionFactor=${"%.2f".format(congestionFactor)} " +
                    "memoryTier=$memoryTier thermal=$thermalStatus",
                "PULSE"
            )
        } catch (_: Throwable) { }
        // PULSE-FIX P2-7b: reset the histogram after each 30 s window so
        // e2eP50/e2eP95 track the current window, not a whole session.
        synchronized(ringLock) {
            e2eHistogram.fill(0L)
            e2eHistogramTotal = 0L
        }
        }
    }

    // Data model only in Phase 1 (no engine reads it yet).
    fun snapshot(): EngineLatencyProfile {
        val excess = max(0f, effectEmaMs - BASELINE_LOCAL_EFFECT_MS)
        return EngineLatencyProfile(
            forwardLeadMs = min(180L, excess.toLong()),
            holdStretchMs = excess,
            localDispatchMs = dispatchEmaMs.toLong().coerceIn(0L, 250L),
            congestionFactor = congestionFactor,
            shedNonGameplay = regime == BottleneckRegime.LOCAL_CPU_VISION ||
                regime == BottleneckRegime.LOCAL_MEMORY ||
                regime == BottleneckRegime.COMBINED
        )
    }

    // Test-only reset (never called from production paths).
    fun resetForTests() {
        queueEmaMs = 0f; visionEmaMs = 0f; decideEmaMs = 0f; dispatchEmaMs = 0f
        effectEmaMs = 0f; localE2eEmaMs = 0f; congestionFactor = 0f
        regime = BottleneckRegime.NOMINAL; memoryTier = MEMORY_NORMAL; thermalStatus = 0
        effectSamples = 0L; confirmedCount = 0L; expiredCount = 0L; expiredStreak = 0L
        busySkipCount = 0L; staleSkipCount = 0L; submitExpiredCount = 0L
        saturatedAssembleCount = 0L; assembleCount = 0L; lastEffectFrames = 0L
        captureAcquiredFps = 0f; captureAdmittedFps = 0f; captureProcessedFps = 0f
        lastAssembleEndNanos = 0L; lastEffectNanos = 0L; lastLogNanos = 0L
        synchronized(ringLock) {
            ringHash.fill(0); ringCaptured.fill(0L); ringSubmit.fill(0L)
            e2eHistogram.fill(0L); e2eHistogramTotal = 0L
        }
        ringCursor = 0
    }
}
