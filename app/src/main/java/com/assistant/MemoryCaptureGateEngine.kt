package com.assistant

import com.assistant.diagnostic.AdapterSignalBus
import com.assistant.diagnostic.RuntimeLogger
import java.util.concurrent.atomic.AtomicInteger

object MemoryCaptureGateEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MemoryCaptureGateEngine")

    @Volatile var captureThrottle = 0; private set
    @Volatile var targetFps: Int = 60; private set
    @Volatile var thermalStatus: Int = 0; private set

    private val criticalFrameCounter = AtomicInteger(0)

    fun setTargetFps(fps: Int) {
        if (fps in setOf(10, 12, 15, 20, 25, 30, 45, 60)) { targetFps = fps; return }
        RuntimeLogger.log("MemoryCaptureGate: invalid targetFps=$fps, keeping 20", "MEMORY")
        targetFps = 20
    }

    /** Called from OsThermalAndPerformanceBridge (API 29+ PowerManager.addThermalStatusListener). */
    fun onOsThermalStatusChanged(status: Int) {
        thermalStatus = status.coerceAtLeast(0)
    }
    @Volatile private var lastTier = "UNKNOWN"

    /**
     * Called on memory tier transitions (App.onTrimMemory / DeathWatch recovery check).
     */
    fun onTierChange(tier: String, availMb: Long) {
        val newThrottle = when (tier) {
            "CRITICAL" -> 3
            "PRESSURE" -> 2
            "WATCH"    -> 1
            else       -> 0   // HEALTHY
        }

        val changed = newThrottle != captureThrottle || tier != lastTier
        captureThrottle = newThrottle
        lastTier = tier

        AdapterSignalBus.publishCaptureThrottle(newThrottle)

        if (changed && newThrottle > 0) {
            RuntimeLogger.log(
                "MemoryCaptureGate: tier=$tier avail=${availMb}MB -> " +
                    "captureThrottle=$newThrottle (effective interval " +
                    "${recommendedIntervalMs()}ms)",
                "MEMORY"
            )
        } else if (changed && newThrottle == 0) {
            RuntimeLogger.log(
                "MemoryCaptureGate: tier=HEALTHY avail=${availMb}MB -> " +
                    "captureThrottle=0 (effective interval " +
                    "${recommendedIntervalMs()}ms)",
                "MEMORY"
            )
        }
    }

    /**
     * Periodic recovery check (Android never sends an onTrimMemory recovery callback).
     * Steps captureThrottle back down cleanly once free RAM rises above safe margins
     * above the LMK threshold so normal 265-340MB in-match free RAM on 4GB devices
     * does not pin CRITICAL while still shedding proactively well ahead of 198MB LMK.
     */
    fun refreshMemoryRecovery(availBytes: Long, thresholdBytes: Long, lowMemory: Boolean) {
        if (availBytes <= 0L || thresholdBytes <= 0L) return
        val availMb = availBytes / (1024L * 1024L)
        val tier = when {
            lowMemory || availBytes <= (thresholdBytes * 1.15).toLong() -> "CRITICAL"
            availBytes <= (thresholdBytes * 1.40).toLong() -> "PRESSURE"
            availBytes <= (thresholdBytes * 1.75).toLong() -> "WATCH"
            else -> "HEALTHY"
        }
        onTierChange(tier, availMb)
    }

    /**
     * Returns the recommended capture frame interval in ms.
     * In-game: respects memory throttle, OS PowerManager thermal status (API 29+),
     * and the configured targetFps floor (20 FPS default on 4 GB Redmi 15C).
     * Off-match: relaxes to 66-150 ms to keep RAM & battery overhead near zero.
     */
    @JvmOverloads
    fun recommendedIntervalMs(inGameOverride: Boolean? = null): Long {
        val inGame = inGameOverride ?: try { VisionTrust.isGameForeground() } catch (_: Throwable) { false }
        if (inGame) {
            val coexistentInGameMs = when (captureThrottle) {
                3 -> 50L  // ~20 fps under genuine CRITICAL RAM pressure
                2 -> 33L  // ~30 fps under PRESSURE
                1 -> 22L  // ~45 fps under WATCH
                else -> 16L // 60 fps floor (1000/60 = 16ms admits a true 16.67ms stream)
            }
            val thermalFloorMs = when {
                thermalStatus >= 3 -> 100L // SEVERE+: cap to 10 FPS to protect Helio G81-Ultra
                thermalStatus == 2 -> 66L  // MODERATE: cap to 15 FPS
                else -> 0L
            }
            val userFloorMs = (1000L / targetFps.coerceIn(10, 60))
            return maxOf(coexistentInGameMs, thermalFloorMs, userFloorMs)
        }
        return when (captureThrottle) {
            3 -> 150L
            2 -> 120L
            1 -> 90L
            else -> 66L
        }
    }

    /**
     * Under CRITICAL memory pressure, alternate 1 full-vision frame with 1 ball-only
     * frame (50% full vision instead of 0% full vision) so player tracks, controlled
     * ring cursor, and passing lanes stay alive even on 4GB HyperOS 4.
     */
    fun shouldSkipFullVision(): Boolean {
        if (captureThrottle < 3) return false
        return (criticalFrameCounter.getAndIncrement() and 1) != 0
    }

    internal fun resetForTest() {
        captureThrottle = 0
        targetFps = 60
        thermalStatus = 0
        lastTier = "UNKNOWN"
        criticalFrameCounter.set(0)
    }
}
