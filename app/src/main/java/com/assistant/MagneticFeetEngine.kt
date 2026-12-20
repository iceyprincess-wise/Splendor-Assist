package com.assistant

import java.util.concurrent.atomic.AtomicLong

object MagneticFeetEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MagneticFeetEngine")

    private const val MAX_SIGNAL = 100.0f
    private const val MAX_TOUCH = 12.0f
    private const val MAX_INTERCEPTION = 12.0f
    private const val MAX_POSSESSION = 12.0f
    private const val MAX_AMPLIFICATION = 1.2f

    private val calls = AtomicLong(0L)

    @Volatile
    private var lastPressure = 0

    @Volatile
    private var lastStrength = 0

    @Volatile
    private var hasStabilized = false

    // SPLENDOR_P10_TRAP_DIAG_FIELD: last trap window seen by contribute().
    @Volatile
    private var lastTrapWindow = "none"

    @Volatile
    private var lastClosingSpeed = 0.0f

    @Volatile
    private var lastUpdatedMs = 0L

    @Volatile
    private var lastAmplification = 1.0f

    @Volatile
    private var lastResult = MagneticFeetResult()

    data class MagneticFeetResult(
        val touchRetention: Float = 0.0f,
        val interceptionResistance: Float = 0.0f,
        val possessionControl: Float = 0.0f
    )

    data class MagneticFeetState(
        val sequence: Long = 0L,
        val amplification: Float = 1.0f,
        val result: MagneticFeetResult = MagneticFeetResult()
    )

    // SPLENDOR_P10_TRAP_DIAG_CLASS: lastTrapWindow surfaced here.
    data class MagneticFeetDiagnostics(
        val calls: Long = 0L,
        val lastPressure: Int = 0,
        val lastStrength: Int = 0,
        val lastReason: String = "none",
        val lastTrapWindow: String = "none",
        val lastUpdatedMs: Long = 0L
    )

    /**
     * Converts bounded 0..100 proximity and strength signals into continuously
     * varying specialist outputs. Hot path avoids per-call String formatting
     * (Redmi 15C zero-GC rule); diagnostic strings are formatted lazily in
     * [magneticFeetActivationDiagnostics].
     */
    @Synchronized
    fun stabilize(
        proximity: Int,
        strength: Int
    ): MagneticFeetResult = stabilizeInternal(proximity, strength, closingSpeedPxPerFrame = 0f, pressed = false)

    /**
     * Closing-aware magnetic stabilization for 30 fps first-touch traps:
     * adds bounded closing-momentum cushioning when a live pass is arriving
     * onto the carrier's feet under defender pressure, while keeping all
     * outputs strictly within [0..12.0f].
     */
    @Synchronized
    fun stabilizeWithClosing(
        proximity: Int,
        strength: Int,
        closingSpeedPxPerFrame: Float,
        pressed: Boolean
    ): MagneticFeetResult = stabilizeInternal(proximity, strength, closingSpeedPxPerFrame, pressed)

    private fun stabilizeInternal(
        proximity: Int,
        strength: Int,
        closingSpeedPxPerFrame: Float,
        pressed: Boolean
    ): MagneticFeetResult {
        val safeProximity = proximity.coerceIn(0, 100)
        val safeStrength = strength.coerceIn(0, 100)
        val safeClosing = if (closingSpeedPxPerFrame.isFinite() && closingSpeedPxPerFrame > 0f) {
            closingSpeedPxPerFrame.coerceAtMost(25f)
        } else {
            0f
        }

        calls.incrementAndGet()
        lastPressure = safeProximity
        lastStrength = safeStrength
        lastClosingSpeed = safeClosing
        hasStabilized = true
        lastUpdatedMs = System.currentTimeMillis()

        val proximityNorm = safeProximity / MAX_SIGNAL
        val strengthNorm = safeStrength / MAX_SIGNAL
        val synergy = (proximityNorm * strengthNorm).coerceIn(0.0f, 1.0f)

        val amplification = (1.0f + (0.2f * synergy)).coerceIn(1.0f, MAX_AMPLIFICATION)

        // Closing-speed cushion: incoming balls (3..15 px/frame @ 30 fps) under press
        // add up to +1.4 touch cushion before clamping so first-touch traps stay responsive
        // even when proximity is still mid-range (ball 25..55 px away).
        val closingNorm = (safeClosing / 12.0f).coerceIn(0.0f, 1.0f)
        val closingBonus = if (safeProximity > 0 && safeStrength > 0) {
            closingNorm * (if (pressed) 1.4f else 0.7f)
        } else {
            0.0f
        }

        val calculatedTouch = (
            (safeProximity * 0.05f) +
                (safeStrength * 0.05f) +
                closingBonus
            ).coerceIn(0.0f, 10.0f)

        val interceptBonus = if (pressed && safeProximity > 0) closingNorm * 1.2f else 0.0f

        val result = MagneticFeetResult(
            touchRetention = (calculatedTouch * amplification).coerceIn(0.0f, MAX_TOUCH),
            interceptionResistance = (safeProximity * 0.12f + interceptBonus).coerceIn(0.0f, MAX_INTERCEPTION),
            possessionControl = (safeStrength * 0.12f).coerceIn(0.0f, MAX_POSSESSION)
        )

        lastAmplification = amplification
        lastResult = result
        return result
    }

    @Synchronized
    fun recordTrapWindow(window: String) {
        if (window == "CLOSING" || window == "SETTLED" || window == "LEAVING") {
            lastTrapWindow = window
        }
    }

    @Synchronized
    fun reset() {
        calls.set(0L)
        lastPressure = 0
        lastStrength = 0
        hasStabilized = false
        lastTrapWindow = "none"
        lastClosingSpeed = 0.0f
        lastUpdatedMs = 0L
        lastAmplification = 1.0f
        lastResult = MagneticFeetResult()
    }

    @Synchronized
    fun magneticFeetSnapshot(): MagneticFeetState {
        return MagneticFeetState(
            sequence = calls.get(),
            amplification = lastAmplification,
            result = lastResult
        )
    }

    @Synchronized
    fun magneticFeetActivationDiagnostics(): MagneticFeetDiagnostics {
        val reason = if (hasStabilized) "stabilized p=$lastPressure s=$lastStrength" else "none"
        return MagneticFeetDiagnostics(
            calls = calls.get(),
            lastPressure = lastPressure,
            lastStrength = lastStrength,
            lastReason = reason,
            lastTrapWindow = lastTrapWindow,
            lastUpdatedMs = lastUpdatedMs
        )
    }
}
