package com.assistant

import android.os.SystemClock
import com.assistant.diagnostic.RuntimeLogger

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * GameCoexistenceGovernor (Task 4)
 *
 * Smooths and budgets Splendor-Assist execution alongside 60-FPS eFootball (jp.konami.pesam).
 * Ensures critical Vision -> Decision -> Gesture Dispatch path is NEVER hibernated or blocked,
 * while non-critical workloads (OCR, heavy diagnostics, learning loops, disk logging) are
 * dynamically hibernated or throttled under system load.
 */
object GameCoexistenceGovernor {

    enum class PressureLevel {
        GREEN,   // Full headroom - all subsystems active
        YELLOW,  // Moderate load - throttle non-critical analytics
        RED      // Heavy load - hibernate OCR, learning, and non-critical logging
    }

    // #118 (gap 5): the old 22/30 ms lines classified a SINGLE admitted
    // vision-frame delta. Admitted deltas run ~50 ms at best and ~125 ms
    // average in a normal match (vision itself takes 100-859 ms a frame),
    // so the governor read RED at baseline and the gates were constant-off.
    // The classification below is driven by the PANEL gap instead — the
    // Choreographer vsync cadence, which stays ~1 vsync budget in a normal
    // match whatever vision costs, and grows only when the device cannot
    // keep up. Thresholds are multiples of the MEASURED vsync budget
    // (travels with the sample; the main-process copy of
    // DisplayProfileEngine is never updated). RED = a sustained 2+ missed
    // vsyncs (FrameDropPrevention GUARD_GAP_MULT = 2x precedent);
    // YELLOW = a sustained ~1.3x slip. The admitted-frame signal survives
    // only as a smoothed fallback for when no panel sample is fresh
    // (:survival dead): its lines are re-baselined to v300 admitted
    // cadence (~50 ms best, ~125 ms average), so a normal match reads
    // GREEN and only sustained slowness reads RED.
    private const val PANEL_RED_MULT = 2.0f
    private const val PANEL_YELLOW_MULT = 1.3f
    private const val ADMITTED_RED_MS = 300f
    private const val ADMITTED_YELLOW_MS = 150f
    private const val ADMITTED_ALPHA = 0.2f

    @Volatile
    private var currentPressure = PressureLevel.GREEN

    private val frameCounter = AtomicInteger(0)

    @Volatile
    private var lastFrameTimeMs = 0L

    @Volatile
    private var admittedEmaMs = 0f

    @Volatile
    private var lastPressureSource = "panel"

    @Volatile
    private var lastGapMs = -1f

    fun onFrameStart(nowMs: Long = SystemClock.elapsedRealtime()) {
        val now = nowMs
        if (lastFrameTimeMs > 0) {
            val deltaMs = now - lastFrameTimeMs
            // Fallback signal: EMA of admitted-frame deltas, smoothed so
            // one slow reader frame cannot flip the level (same alpha as
            // FramePacingEngine).
            admittedEmaMs = if (admittedEmaMs == 0f) deltaMs.toFloat()
            else admittedEmaMs * (1 - ADMITTED_ALPHA) + deltaMs * ADMITTED_ALPHA
            // LIGHTWEIGHT-2D: the panel-gap signal is gone with
            // PerformanceTelemetryRegistry (FramePacingEngine was deleted
            // in 2A). Pair(-1f, -1f) always falls through to the
            // admitted-frame EMA classification below — the only signal
            // left. Its lines are re-baselined so a normal match reads
            // GREEN and only sustained slowness reads RED/YELLOW.
            val (panelGap, panelBudget) = Pair(-1f, -1f)
            if (panelGap >= 0f && panelBudget > 0f) {
                currentPressure = when {
                    panelGap > PANEL_RED_MULT * panelBudget -> PressureLevel.RED
                    panelGap > PANEL_YELLOW_MULT * panelBudget -> PressureLevel.YELLOW
                    else -> PressureLevel.GREEN
                }
                lastPressureSource = "panel"
                lastGapMs = panelGap
            } else {
                currentPressure = when {
                    admittedEmaMs > ADMITTED_RED_MS -> PressureLevel.RED
                    admittedEmaMs > ADMITTED_YELLOW_MS -> PressureLevel.YELLOW
                    else -> PressureLevel.GREEN
                }
                lastPressureSource = "admitted"
                lastGapMs = admittedEmaMs
            }
        }
        // #120 (gap 7): battery is the one dead-end verdict family.
        // PerformanceScheduler publishes level + charging every 30 s
        // in-game, LagVerdict never reads battery, RuntimeSelfHealEngine
        // only logs a BATTERY_LOW warning, and battery's only live-path
        // effect before this piece was SpeedCompensationContributor
        // shortening gestures at 0..14% (gameplay-weakening, preserved
        // per #119 — this file does not touch it). Battery now gets its
        // own gameplay-neutral mitigation: at critical battery the
        // governor raises pressure to at least YELLOW, so the #118 gates
        // throttle OCR to every 4th frame and analytics to every 2nd —
        // non-gameplay work sheds while the game path is untouched.
        // The override never lowers pressure (RED stays RED), never
        // fires on a stale snapshot (same 15 s rule as #115/#116/#118 —
        // the merged snapshot's updatedMs refreshes on every publisher
        // write, so it stays fresh while :survival lives), and never
        // fires on the unknown sentinel (level -1) or while charging.
        // Threshold mirrors AdapterSignalBus.batteryCritical and the
        // contributor: level in 0..14 and not charging. Sits outside
        // the classification block so it also applies on the first
        // frame, and is read here (not via a new channel) because the
        // device snapshot already carries the battery field.
        // LIGHTWEIGHT-2D: disabled — the battery publisher (the
        // PerformanceScheduler registry mirror) is gone with the
        // registry, so no battery signal can ever arrive here.
        val batteryForcesYellow = false
        if (batteryForcesYellow && currentPressure == PressureLevel.GREEN) {
            currentPressure = PressureLevel.YELLOW
            lastPressureSource = "battery"
        }
        // #123 (gap 7 — stutter): OSCILLATION / HICCUP are true dead-ends.
        // BurstForensicsEngine.record() publishes them into the device
        // snapshot (stutterState) but wires no mitigation to them — only
        // SEIZURE gets a brake (execution brake 2 + fast-brake latch).
        // Their only other consumers are a log line and the deleted
        // FilterEngine's report string ("UNDER STRAIN"). A repeated burst pattern
        // (OSCILLATION: 2+ bursts in 10 s) or a single real burst
        // (HICCUP: >=3 frames >4x vsync budget in a 1 s slice) is the
        // earliest sign the device is stuttering; shed non-gameplay work
        // early so the next burst never becomes a SEIZURE. Same shape as
        // #120's battery override above: GREEN -> YELLOW only, never
        // lowers a worse pressure, stale snapshot ignored, UNKNOWN / CALM /
        // SEIZURE never fire here. The decay thread restores CALM 5 s
        // after the last burst, so the override self-clears. The two
        // blocks are independent (each reads the snapshot, each only
        // raises GREEN -> YELLOW); this block was re-based onto the
        // post-#120 file (4fd90cf) by the coordinator, so this stage
        // pushes cleanly on live HEAD.
        // LIGHTWEIGHT-2D: disabled — the stutter publishers
        // (BurstForensicsEngine, LagVerdictEngine) were deleted in 2A,
        // so no stutterState can ever arrive here anymore.
        // #129 (gap 7 — thermal LIGHT): status 1 is the last thermal band
        // with no mitigation. InputThermalEliminatorEngine treats LIGHT as
        // CLEAR (its else-branch publishes THERMAL_THROTTLE_CLEAR; only
        // MODERATE/SEVERE/CRITICAL/EMERGENCY/SHUTDOWN publish
        // THERMAL_THROTTLE_ACTIVE), LagVerdict maps neither LIGHT nor
        // MODERATE directly (severeThermalPeek starts at SEVERE), and the
        // only other LIGHT readers were the deleted FilterEngine's score
        // (-5 per status, a score input not a mitigation) and
        // report/death-report lines. MODERATE+ already feeds CHOKING via
        // THERMAL_THROTTLE_ACTIVE, which is stronger than a YELLOW shed,
        // so only status 1 needs hands. Same shape as #120/#123/#126:
        // GREEN -> YELLOW only, never lowers a worse pressure, stale
        // snapshot ignored, unknown sentinel (-1) never fires. The thermal
        // value is published every 60 s in-game (PerformanceScheduler), so
        // the override self-clears within ~60 s of the device cooling —
        // bounded, not pinned. The snapshot's updatedMs refreshes on every
        // publisher write, so freshness here is the snapshot's, not the
        // thermal value's own age.
        // LIGHTWEIGHT-2D: disabled — the thermal publisher (the
        // PerformanceScheduler registry mirror) is gone with the
        // registry, so no thermal signal can ever arrive here.
        val thermalForcesYellow = false
        if (thermalForcesYellow && currentPressure == PressureLevel.GREEN) {
            currentPressure = PressureLevel.YELLOW
            lastPressureSource = "thermal"
        }
        lastFrameTimeMs = now
        frameCounter.incrementAndGet()
    }

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "GameCoexistenceGovernor",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 2f
    )

    fun getPressure(): PressureLevel = currentPressure

    /**
     * Adaptive ML Kit OCR gating for 4 GB HyperOS 4 coexistence:
     * - Never run OCR when eFootball is not foregrounded.
     * - Under memory PRESSURE/CRITICAL (tier >= 1), disable ML Kit OCR completely
     *   so native TFLite memory stays released and never triggers HyperOS LMK.
     * - During confirmed visual/OCR live match play, skip OCR (or keep long 12s cadence)
     *   since pure-heuristic MatchScreenClassifier detects replays/menus/Game Plan in 2 frames
     *   with zero ML Kit RAM overhead.
     */
    fun shouldRunOcr(): Boolean {
        val inGame = try { VisionTrust.isGameForeground() } catch (_: Throwable) { false }
        if (!inGame) return false
        if (RuntimePulseEngine.memoryTier >= RuntimePulseEngine.MEMORY_PRESSURE ||
            MemoryCaptureGateEngine.captureThrottle >= 2) {
            return false
        }
        val gateState = try { GamePlanGate.currentState() } catch (_: Throwable) { GamePlanGate.GateState.IDLE }
        if (gateState == GamePlanGate.GateState.ARMING || gateState == GamePlanGate.GateState.ARMED) {
            return true
        }
        val ms = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
        val liveKnown = ms.known && ms.phase != com.assistant.runtime.MatchPhase.FULLTIME
        // Once live match is visually + OCR confirmed and RAM is in WATCH (throttle >= 1),
        // keep ML Kit OCR unloaded so its ~50MB native heap never churns mid-match.
        val visualLive = try { com.assistant.vision.MatchScreenClassifier.isLiveMatch() } catch (_: Throwable) { false }
        if (liveKnown && visualLive && MemoryCaptureGateEngine.captureThrottle >= 1) return false
        if (liveKnown && getPressure() != PressureLevel.GREEN) return false
        return true
    }

    /** Fast 1.8s OCR on menus / Game Plan; calm 15.0s cadence during confirmed live match. */
    fun recommendedOcrIntervalMs(): Long {
        val gateState = try { GamePlanGate.currentState() } catch (_: Throwable) { GamePlanGate.GateState.IDLE }
        if (gateState == GamePlanGate.GateState.ARMING || gateState == GamePlanGate.GateState.ARMED) {
            return 1_800L
        }
        val ms = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
        val liveKnown = ms.known && ms.phase != com.assistant.runtime.MatchPhase.FULLTIME
        return if (liveKnown) 15_000L else 2_500L
    }

    fun shouldRunAnalytics(): Boolean {
        if (getPressure() == PressureLevel.RED || RuntimePulseEngine.memoryTier >= RuntimePulseEngine.MEMORY_CRITICAL) return false
        if (getPressure() == PressureLevel.YELLOW || RuntimePulseEngine.memoryTier >= RuntimePulseEngine.MEMORY_PRESSURE) {
            return frameCounter.get() % 2 == 0
        }
        return true
    }

    fun shouldRunDiagnostics(): Boolean {
        return getPressure() != PressureLevel.RED && RuntimePulseEngine.memoryTier < RuntimePulseEngine.MEMORY_CRITICAL
    }

    fun logState() {
        RuntimeLogger.log(
            "CoexistenceGovernor pressure=" + currentPressure.name +
                    " frame=" + frameCounter.get() +
                    " src=" + lastPressureSource +
                    " gap=" + String.format(Locale.US, "%.1f", lastGapMs),
            "GOVERNOR"
        )
    }
}
