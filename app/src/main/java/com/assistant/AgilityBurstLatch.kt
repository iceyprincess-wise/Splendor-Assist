package com.assistant

// No58 V4 -> V5 (30 fps calibrated): hysteresis latch for the shield -> burst transition.
//
// The native engine reports burstIntensity every frame (0..1); the contributor returns
// one contribution per frame, so the shield -> burst exit is a temporal transition, not
// a single-frame decision. A bare "> 0.75" gate would flip the gesture direction on one
// noisy frame and flip it back on the next. The latch turns on above BURST_ON and stays
// on until the intensity falls below BURST_OFF — or until MAX_BURST_HOLD_FRAMES (9 frames
// ~ 300 ms at 30 fps) elapses inside the hysteresis band without a fresh > BURST_ON peak,
// preventing a lingering 0.55..0.75 reading from locking the carrier in sideways escape.
//
// Pure Kotlin, no Android / NativeBridge dependency, so it is directly unit-testable.
// Single-threaded use only: AgilityContributor calls it from contribute(), which runs
// inside RuntimeDecisionLoop.onFrame() (@Synchronized, single caller) — plain vars are
// correct there. Do not share one latch across threads.
class AgilityBurstLatch {
    companion object {
        // On strictly above 0.75 (shared with ActiveGestureController), off strictly below 0.5.
        // The 0.25 gap is the hysteresis band: values inside it hold the previous state
        // instead of chattering.
        const val BURST_ON = 0.75f
        const val BURST_OFF = 0.5f

        // 30 fps max burst hold (~300 ms = 9 frames at 33.33 ms/frame) while intensity sits
        // inside [BURST_OFF, BURST_ON]. A fresh spike > BURST_ON refreshes the hold counter
        // so genuinely escalating pressure stays latched; lingering mid-band telemetry
        // releases cleanly back to shield instead of getting stuck.
        const val MAX_BURST_HOLD_FRAMES = 9
    }

    // State before the most recent update() call. The contributor reads this after update()
    // to log the burst trigger exactly once, on the frame the latch turns on.
    var wasLatchedBeforeUpdate: Boolean = false
        private set

    var isLatched: Boolean = false
        private set

    // Consecutive frames latched without a fresh > BURST_ON re-trigger (0 when unlatched).
    var framesLatched: Int = 0
        private set

    // Non-finite telemetry (NaN, +Infinity, -Infinity) leaves the state unchanged:
    // corrupted telemetry is neither evidence a burst began nor evidence it ended.
    fun update(burstIntensity: Float): Boolean {
        wasLatchedBeforeUpdate = isLatched
        if (!burstIntensity.isFinite()) return isLatched
        if (!isLatched) {
            if (burstIntensity > BURST_ON) {
                isLatched = true
                framesLatched = 1
            }
        } else {
            if (burstIntensity < BURST_OFF) {
                isLatched = false
                framesLatched = 0
            } else if (burstIntensity > BURST_ON) {
                // Active peak above BURST_ON keeps the burst live and refreshes the hold cap.
                framesLatched = 1
            } else {
                // Inside hysteresis band [BURST_OFF, BURST_ON]: hold up to MAX_BURST_HOLD_FRAMES
                // (9 frames ~ 300 ms at 30 fps), then release cleanly back to shield.
                if (framesLatched >= MAX_BURST_HOLD_FRAMES) {
                    isLatched = false
                    framesLatched = 0
                } else {
                    framesLatched++
                }
            }
        }
        return isLatched
    }

    fun reset() {
        wasLatchedBeforeUpdate = false
        isLatched = false
        framesLatched = 0
    }
}
