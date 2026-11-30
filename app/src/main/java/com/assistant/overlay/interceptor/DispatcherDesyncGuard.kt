package com.assistant.overlay.interceptor

/**
 * DispatcherDesyncGuard (#158) — stop feeding gestures into a desynced
 * InputDispatcher.
 *
 * MECHANISM (FINDING #157, PROVEN from the logs on disk): the phone's own
 * InputDispatcher loses track of whether a finger is down by one DOWN/UP
 * transition. After that it flags Ed's REAL touches "inconsistent", drops
 * them, and CANCELS the touch streams of every window — game included —
 * and of the app's own injected gestures. The proven case: gate unblocked
 * 01:47:30.444 → SMART_ASSIST dispatch 01:47:35.086 → CANCEL after 8 moves
 * → 184 "dropping inconsistent" lines. The dispatch went out ~4.6 s after
 * the unblock and STILL hit a desynced dispatcher, so a fixed delay after
 * unblock does NOT fix this — the guard is evidence-based, not a delay.
 *
 * SIGNALS (all observable in-app, no logger change):
 * - Gate UNBLOCK edge: GestureExecutionAuthority observes UiExecutionGate
 *   blocked() on every execute() call and feeds the edge here.
 * - Gesture CANCEL: dispatchGesture's GestureResultCallback.onCancelled
 *   (already wrapped in GestureExecutionAuthority) — a cancelled gesture
 *   is a desync signal.
 * - Clean real UP: the falling edge of UserTouchState.isTouching(),
 *   sampled by GestureExecutionAuthority on every execute() call.
 *
 * RULES:
 * 1. Any unblock edge or any gesture cancel arms the guard (suspect).
 *    While armed, mayDispatch() returns false — the dispatch is refused
 *    with reason "desync-guard" (fail-closed, counted, logged by the
 *    caller). Nothing is dispatched into a suspect dispatcher.
 * 2. The guard clears only on EVIDENCE: a full quiet interval (QUIET_MS)
 *    with no further cancel AND a clean real UP observed after the guard
 *    armed. The first dispatch the caller offers after that IS the retry
 *    (callers re-offer their highest-priority action every frame); if
 *    THAT gesture is cancelled, the guard re-arms and there is no second
 *    automatic retry — never blind-retry into the same desync.
 * 3. Backstop (BACKSTOP_MS): if the guard stays armed longer than this
 *    with no cancel in the last quiet interval, it clears anyway — the
 *    keeper must not be held hostage for a whole match because Ed holds
 *    the stick. This is a safety valve, NOT the clean signal: the clean
 *    signal is quiet + UP.
 *
 * HONEST LIMIT: a desync that happens SILENTLY (no cancel observed before
 * the next dispatch — the 01:47:29 case was visible only in the system
 * logcat's "Inconsistent event" lines, which only the GhostLogger reads)
 * cannot be caught by this guard before the first dispatch into it. That
 * catch needs a read-only tap on GhostLogCore.StormDetector, which this
 * round deliberately does not add (logger untouched). After the first
 * cancel the guard holds, so the storm cannot repeat.
 *
 * No Android imports: pure Kotlin + System time passed in by the caller,
 * so the state machine is unit-testable with a fake clock.
 */
object DispatcherDesyncGuard {

    /** Quiet interval with no cancel. Matches StormDetector's 2 s burst window. */
    const val QUIET_MS: Long = 2000L

    /** Backstop: longest the guard may hold dispatches. Safety valve only. */
    const val BACKSTOP_MS: Long = 10000L

    /** Reject reason the caller reports (BUS_DISPATCH reason field). */
    const val REJECT_REASON: String = "desync-guard"

    @Volatile
    private var suspectSinceMs: Long? = null

    @Volatile
    private var lastCancelMs: Long = 0L

    @Volatile
    private var lastGateBlocked: Boolean = false

    @Volatile
    private var lastTouching: Boolean = false

    @Volatile
    private var cleanUpAfterSuspectMs: Long = 0L

    @Volatile
    private var suppressedDispatches: Long = 0L

    /**
     * Feed the gate state on every execute() call. A blocked -> unblocked
     * edge arms the guard: the first gesture after an unblock must prove
     * the dispatcher clean before it goes out.
     */
    @Synchronized
    fun noteGateState(blocked: Boolean, nowMs: Long) {
        if (!blocked && lastGateBlocked) {
            if (suspectSinceMs == null) {
                suspectSinceMs = nowMs
            }
        }
        lastGateBlocked = blocked
    }

    /**
     * Feed a gesture cancel (dispatchGesture onCancelled). A cancelled
     * gesture is a desync signal: arm (or re-arm — the quiet window
     * restarts from the latest cancel).
     */
    @Synchronized
    fun noteGestureCancelled(nowMs: Long) {
        suspectSinceMs = nowMs
        lastCancelMs = nowMs
    }

    /**
     * Feed the live touch sample on every execute() call. A true -> false
     * edge while the guard is armed is the clean real UP: the dispatcher's
     * pointer state moved after the suspect was set.
     */
    @Synchronized
    fun noteTouchSample(isTouchingNow: Boolean, nowMs: Long) {
        if (lastTouching && !isTouchingNow && suspectSinceMs != null) {
            cleanUpAfterSuspectMs = nowMs
        }
        lastTouching = isTouchingNow
    }

    /**
     * Whether a dispatch may go out now. False while the guard is armed
     * and the clean signal (quiet + UP) has not arrived — and the backstop
     * has not expired. Clears the armed state on the first allowed call
     * after evidence, so the caller's next offer is the retry.
     */
    @Synchronized
    fun mayDispatch(nowMs: Long): Boolean {
        val since = suspectSinceMs ?: return true
        val quiet = nowMs - lastCancelMs >= QUIET_MS
        val upSeen = cleanUpAfterSuspectMs >= since
        val elapsed = nowMs - since
        val clean = elapsed >= QUIET_MS && quiet && upSeen
        val backstop = elapsed >= BACKSTOP_MS && quiet
        if (!clean && !backstop) {
            suppressedDispatches++
            return false
        }
        suspectSinceMs = null
        cleanUpAfterSuspectMs = 0L
        return true
    }

    /** Dispatches refused by this guard (for diagnostics / snapshots). */
    fun suppressedCount(): Long = suppressedDispatches

    /** Test / lifecycle reset. Clears all guard state. */
    @Synchronized
    fun reset() {
        suspectSinceMs = null
        lastCancelMs = 0L
        lastGateBlocked = false
        lastTouching = false
        cleanUpAfterSuspectMs = 0L
        suppressedDispatches = 0L
    }
}
