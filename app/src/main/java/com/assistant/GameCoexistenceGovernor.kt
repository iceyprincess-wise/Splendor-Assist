package com.assistant

import android.os.SystemClock
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.diagnostic.registry.PerformanceTelemetryRegistry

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
            // Primary signal: the panel gap, measured in :survival by
            // FramePacingEngine and delivered through the registry — the
            // governor runs in main and cannot read the :survival volatile
            // directly (same process-boundary trap as #116's brake).
            val (panelGap, panelBudget) = try {
                PerformanceTelemetryRegistry.currentPanelGap()
            } catch (_: Throwable) { Pair(-1f, -1f) }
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
        val batteryForcesYellow = try {
            val s = PerformanceTelemetryRegistry.currentDeviceState()
            val fresh = System.currentTimeMillis() - s.updatedMs < 15_000L
            fresh && s.batteryLevel in 0..14 && !s.batteryCharging
        } catch (_: Throwable) { false }
        if (batteryForcesYellow && currentPressure == PressureLevel.GREEN) {
            currentPressure = PressureLevel.YELLOW
            lastPressureSource = "battery"
        }
        // #123 (gap 7 — stutter): OSCILLATION / HICCUP are true dead-ends.
        // BurstForensicsEngine.record() publishes them into the device
        // snapshot (stutterState) but wires no mitigation to them — only
        // SEIZURE gets a brake (execution brake 2 + fast-brake latch).
        // Their only other consumers are a log line and the FilterEngine
        // report string ("UNDER STRAIN"). A repeated burst pattern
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
        try {
            val dev = PerformanceTelemetryRegistry.currentDeviceState()
            val fresh = System.currentTimeMillis() - dev.updatedMs < 15_000L
            if (fresh && (dev.stutterState == "OSCILLATION" || dev.stutterState == "HICCUP") &&
                currentPressure == PressureLevel.GREEN
            ) {
                currentPressure = PressureLevel.YELLOW
                lastPressureSource = "stutter"
            }
        } catch (_: Throwable) { }
        // #126 (gap 7): input DELAYED is the next dead-end verdict band.
        // DELAYED (main-thread latency 33-66 ms, InputLatencyEngine.kt:180)
        // has NO mitigation: the classification is published (bus +
        // registry publishDeviceInput, :190) and read by NOBODY for a
        // decision — "DELAYED" appears nowhere else repo-wide; it is not
        // in LagVerdict's starvedInputClassifications (VSYNC_STARVATION /
        // THERMAL_THROTTLE_ACTIVE / LAGGING / TOUCH_IRQ_STALL) and not in
        // AdapterSignalBus.inputIsLagging (LAGGING / TOUCH_IRQ_STALL), so
        // it feeds nothing. The >= 33L block is entered in the DELAYED
        // band but does nothing there: the main-thread priority boost is
        // guarded by latencyMs >= 66L (:203), the LAGGING band. LAGGING
        // already feeds CHOKING -> brake, so only DELAYED needs hands.
        // The snapshot already carries the field (inputClassification,
        // 9th pipe field, published on every ~200 ms measurement), so no
        // new channel is needed — the governor reads it here, same pattern
        // as #120/#123. DELAYED is discriminating: the signal is
        // re-measured every ~200 ms and the next measurement overwrites
        // the classification, so the override self-clears within ~200 ms
        // of the main thread recovering — it cannot pin the governor at
        // YELLOW. Effect: while the main thread is congested the governor
        // raises pressure to at least YELLOW, so the #118 gates throttle
        // OCR to every 4th frame and analytics to every 2nd — non-gameplay
        // work sheds while the dispatch path is struggling; the game path
        // is untouched. The override never lowers pressure (RED stays
        // RED), never fires on a stale snapshot (same 15 s rule as
        // #115/#116/#118/#120/#123) or on the unknown sentinel. Sits
        // outside the classification block so it also applies on the first
        // frame, same anchor as #120/#123. The "PURGE TRIGGERED" log line
        // in InputLatencyEngine (:214) is corrected in this piece: no
        // purge call exists anywhere in that file — the line claimed a
        // purge that never happens (false text of the same class as #113's
        // "severely throttled"); it now says what actually happened (the
        // main-thread priority boost was posted).
        val delayedForcesYellow = try {
            val s = PerformanceTelemetryRegistry.currentDeviceState()
            val fresh = System.currentTimeMillis() - s.updatedMs < 15_000L
            fresh && s.inputClassification == "DELAYED"
        } catch (_: Throwable) { false }
        if (delayedForcesYellow && currentPressure == PressureLevel.GREEN) {
            currentPressure = PressureLevel.YELLOW
            lastPressureSource = "input"
        }
        lastFrameTimeMs = now
        frameCounter.incrementAndGet()
    }

    fun getPressure(): PressureLevel = currentPressure

    fun shouldRunOcr(): Boolean {
        if (getPressure() == PressureLevel.RED) return false
        if (getPressure() == PressureLevel.YELLOW) {
            return frameCounter.get() % 4 == 0
        }
        return true
    }

    fun shouldRunAnalytics(): Boolean {
        if (getPressure() == PressureLevel.RED) return false
        if (getPressure() == PressureLevel.YELLOW) {
            return frameCounter.get() % 2 == 0
        }
        return true
    }

    fun shouldRunDiagnostics(): Boolean {
        return getPressure() != PressureLevel.RED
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
