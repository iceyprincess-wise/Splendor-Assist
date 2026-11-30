package com.assistant

import com.assistant.diagnostic.RuntimeLogger

/**
 * ManualBoost — user-guided performance boost (piece #160, user-guided round).
 *
 * The pattern (Ed, 2026-11-30): some engines are BLIND — they cannot tell
 * WHEN to work from sensors — so the user guides them with a manual tap,
 * like the Trainer. The tap is the trigger; the engines keep the HOW.
 * The performance engines are the first pick: the app can measure load
 * (loadshed HEAVY, PSS, frame-stale) but cannot feel choking, and cannot
 * know the user's tolerance. One tap syncs the performance levers in
 * together — device-level work only, never disturbing gameplay engines
 * (keeper / SmartAssist / Interception are never touched by this object
 * or by anything it arms).
 *
 * What one tap arms (all three apply at the next safe window, never
 * mid-frame, and release automatically when the window ends):
 *  1. Goal-reader degrade — VisionCore.isVisionDegraded() also returns
 *     true while the boost is active, so detectGoal() takes the blob
 *     fallback instead of the full-frame PostPairReader pixel scan
 *     (the proven 859 ms/frame cost driver; #115 built the degrade,
 *     this object only drives it). Applies on the next admitted frame.
 *  2. Capture interval 100 ms — OverlayService.captureFrameIntervalMs
 *     takes max(combined, 100 ms) while the boost is active (the
 *     HEAVY-equivalent rate). Applies on the next frame gate.
 *  3. Memory trim — the next RuntimeSelfHealEngine heal cycle (<= ~5 s)
 *     runs NonEssentialCacheEvictor, which frees the overlay's OWN
 *     retained caches (pooled OCR snapshots + queued routine log
 *     lines). This is the trim the old purge never delivered: the purge
 *     killed OTHER processes (empty set on this phone → 0 MB freed,
 *     v300, 3x) while the pressure is the overlay's own PSS. The
 *     evictor's freed total is small by design (the census found no
 *     large evictable in-app RAM cache) — it frees what honestly
 *     exists, and the log line says the number.
 *
 * Safety: the boost auto-expires after [BOOST_WINDOW_MS]; re-tapping
 * extends it. A stuck degraded state is impossible by construction —
 * no tap, no boost. Logging never throws (every log call is guarded).
 *
 * Contract: the Boost button (piece #161, Grace) calls exactly
 * [requestManualBoost]. Do not rename or move it.
 */
object ManualBoost {

    /** One tap's window. Re-tapping extends it from the tap. */
    const val BOOST_WINDOW_MS = 120_000L

    private const val TAG = "MANUAL_BOOST"

    @Volatile private var boostUntilMs = 0L
    @Volatile private var trimPending = false
    @Volatile private var boostsArmed = 0L
    @Volatile private var expiryLoggedForUntil = 0L

    /** Test hook: overrides the window. No production caller uses it. */
    @Volatile private var boostWindowMs = BOOST_WINDOW_MS
    fun setBoostWindowMsForTest(ms: Long) {
        boostWindowMs = ms
    }

    /**
     * Arms the boost. Called by the Boost button (piece #161).
     * Idempotent: re-tapping extends the window and re-arms the trim.
     */
    @JvmStatic
    fun requestManualBoost() {
        val now = System.currentTimeMillis()
        boostUntilMs = now + boostWindowMs
        trimPending = true
        boostsArmed++
        expiryLoggedForUntil = 0L
        try {
            RuntimeLogger.log(
                "MANUAL_BOOST armed by user (boost #$boostsArmed, window ${boostWindowMs / 1000}s): " +
                    "goal-reader degrade + 100 ms capture interval + one memory trim at the next heal cycle; " +
                    "gameplay engines untouched",
                TAG
            )
        } catch (_: Throwable) {
        }
    }

    /** True while a tap's window is live. Cheap: one volatile read. */
    @JvmStatic
    fun isBoostActive(): Boolean {
        val until = boostUntilMs
        val active = System.currentTimeMillis() < until
        if (!active && until != 0L && expiryLoggedForUntil != until) {
            expiryLoggedForUntil = until
            try {
                RuntimeLogger.log(
                    "MANUAL_BOOST window ended (boost #$boostsArmed): " +
                        "goal-reader degrade + 100 ms interval released",
                    TAG
                )
            } catch (_: Throwable) {
            }
        }
        return active
    }

    /**
     * Consumes one pending trim request (one per tap). The heal loop
     * calls this; true means "trim now, at this safe cycle".
     */
    @JvmStatic
    fun takeTrimRequest(): Boolean {
        if (!trimPending) return false
        trimPending = false
        return true
    }
}
