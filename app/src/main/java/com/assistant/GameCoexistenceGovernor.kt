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
