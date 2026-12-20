package com.assistant

import java.util.concurrent.ConcurrentHashMap

/**
 * TouchSourceDiscriminator (Phase 0 #1) — ghost root-cause fix.
 *
 * PROBLEM (verified at 208c4a86): the app has no discrimination between a
 * user touch and its own injected touch. UserTouchState.setTouching is
 * written ONLY from onAccessibilityEvent TYPE_TOUCH_INTERACTION_START/END
 * (SmartAssistAccessibilityEngine.kt:651-656) with zero source
 * discrimination. If an injected gesture raises START, the app treats its
 * own output as a user touch (GHOST-3 self-authorizing loop: app dispatches
 * → touch event → setTouching(true) → MOVE gate passes → app dispatches
 * again) and invalidates its own in-flight gesture envelope (A2:
 * onAccessibilityEvent START calls invalidateGestureEnvelopeOnManualTouch).
 * Separately, UserIntentVision infers holds from occluded control pixels —
 * an injected drag renders the joystick/buttons pressed identically to a
 * real finger, so the app suppresses its own MOVE (A3 autopilot
 * self-suppression).
 *
 * This engine registers every dispatch window (actionId, start, end) from
 * GestureExecutionAuthority — the single dispatch point — and exposes
 * isAppGestureActive(now), which the touch-state writer and the
 * hold-inference engine consult before believing a touch.
 *
 * TRADE-OFF (documented, fail-closed): a genuine user touch that lands
 * during our own stroke is ignored for authorization. That is the correct
 * direction — an ignored genuine touch costs one missed authorization,
 * while a believed injected touch sustains a ghost loop.
 *
 * SCOPE: this piece does NOT change UserTouchState.isTouching() semantics
 * (that is the Split-boolean piece), does NOT change the 2500 ms retention
 * (TouchQualityEngine depends on it — A4), and does NOT change
 * bypassTouchGate (that is the PerSourceTouchPolicy piece).
 */
object TouchSourceDiscriminator {

    // Physical-touch / general guard margin (20 ms) so hardware evdev resyncs
    // rapidly after a stroke completes.
    private const val GESTURE_END_GUARD_MS = 20L

    // Accessibility TYPE_TOUCH_INTERACTION_START echo guard (65 ms): HyperOS 4
    // delivers accessibility echoes of our own injected gestures 30-80 ms after
    // completion, so a11y events use this wider guard to kill self-sustaining ghost loops.
    private const val A11Y_ECHO_GUARD_MS = 65L

    private const val STALE_WINDOW_MS = 5000L
    private const val MAX_WINDOWS = 64

    private data class DispatchWindow(
        val actionId: String,
        val startMs: Long,
        @Volatile var endMs: Long = -1L
    )

    private val windows = ConcurrentHashMap<String, DispatchWindow>()

    fun registerDispatch(actionId: String, startMs: Long) {
        prune(startMs)
        if (windows.size >= MAX_WINDOWS) {
            windows.entries.minByOrNull { it.value.startMs }?.let { windows.remove(it.key) }
        }
        windows[actionId] = DispatchWindow(actionId, startMs)
    }

    /**
     * Close a dispatch window when the gesture completes or is cancelled.
     * Never shortens an already-scheduled timer endMs (Backend 2/3 fire
     * onCompleted synchronously right after registerDispatchWithTimer).
     */
    fun completeDispatch(actionId: String, endMs: Long) {
        windows[actionId]?.let { w ->
            val existing = w.endMs
            w.endMs = if (existing < 0L) endMs else maxOf(existing, endMs)
        }
    }

    private val timerExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "TouchSourceDiscriminator-Timer").apply { isDaemon = true }
    }

    fun registerDispatchWithTimer(actionId: String, startMs: Long, durationMs: Long) {
        registerDispatch(actionId, startMs)
        val endMs = startMs + durationMs.coerceAtLeast(0L)
        windows[actionId]?.let { it.endMs = endMs }
        val delayMs = (durationMs + A11Y_ECHO_GUARD_MS).coerceAtLeast(0L)
        try {
            timerExecutor.schedule(
                { try { completeDispatch(actionId, endMs) } catch (_: Throwable) {} },
                delayMs,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
        } catch (_: Throwable) {
            completeDispatch(actionId, endMs)
        }
    }

    fun isAppGestureActive(now: Long): Boolean {
        prune(now)
        return windows.values.any { w ->
            now >= w.startMs && (w.endMs < 0 || now <= w.endMs + GESTURE_END_GUARD_MS)
        }
    }

    /** Wider 65 ms guard specifically for Accessibility touch-interaction echo filtering. */
    fun isA11yEchoActive(now: Long): Boolean {
        prune(now)
        return windows.values.any { w ->
            now >= w.startMs && (w.endMs < 0 || now <= w.endMs + A11Y_ECHO_GUARD_MS)
        }
    }

    private fun prune(now: Long) {
        val it = windows.entries.iterator()
        while (it.hasNext()) {
            val w = it.next().value
            val expired = (w.endMs >= 0 && now > w.endMs + A11Y_ECHO_GUARD_MS) ||
                (w.endMs < 0 && now - w.startMs > STALE_WINDOW_MS)
            if (expired) it.remove()
        }
    }

    fun reset() {
        windows.clear()
    }
}
