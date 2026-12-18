package com.assistant.execution

object HybridExecutionTerminal {

    /*
     * Execution Bus Priority Scale (single home for these numbers):
     * - GOALKEEPER / INTERCEPTION = PRIORITY_HIGH (100, High ring)
     * - SMART_ASSIST = PRIORITY_MEDIUM (90, Med ring)
     * - STUTTER = PRIORITY_LOW (80, Low ring)
     * The bus orders by ring, not by these numbers; priority() is only
     * used to compare sources (drain arbitration, preemption).
     *
     * Note: these 80/90/100 values are NOT threat priority scores.
     * Threat priority is a separate, open-ended sum (base score +
     * distance/zone bonuses + slider and adaptive bonuses); 150 is the
     * PANIC threshold (PanicSaveEngine, OneVsOnePanicEngine,
     * ShotAnticipationEngine, NativePorts.panic) and the authority
     * normalisation divisor (NativePorts.keeper, CrossClaimContributor,
     * PanicSaveContributor: priority / 150f, clamped to 0..1) - not the
     * top of the threat scale. Threat priority can exceed 150 (the SAVE
     * band is [100,150), PANIC is >= 150). No MAX_THREAT_PRIORITY
     * constant exists; do not clamp a bus priority to 150.
     */
    // Bus priority levels. Single home for the 80/90/100 scale; the bus
    // comment in CentralExecutionBus restates it - keep it pointing here.
    const val PRIORITY_HIGH = 100
    const val PRIORITY_MEDIUM = 90
    const val PRIORITY_LOW = 80

    fun priority(
        source: ExecutionSource
    ): Int {

        return when(source) {
            ExecutionSource.GOALKEEPER -> PRIORITY_HIGH
            ExecutionSource.INTERCEPTION -> PRIORITY_HIGH
            ExecutionSource.SMART_ASSIST -> PRIORITY_MEDIUM
            ExecutionSource.STUTTER -> PRIORITY_LOW
        }
    }

    /*
     * GHOST-TOUCH (batch G, 2026-11-19): a MOVE/EVADE request is a
     * joystick hold / escape drag. Issued while the user is not touching
     * a control it is the app moving the phone on its own: with Smart
     * Assist ON the decision loop routes a MOVE hold on nearly every
     * frame (MOVE is never cooled, ConAI returns a best whenever any
     * candidate has weight > 0), the bus reservation alternately
     * rejects/accepts the resubmits, and with the touch-gate bypass ON
     * every accepted dispatch lands on screen untouched. The production
     * sites therefore gate movement holds on UserTouchState.isTouching()
     * and this predicate is the single definition of "movement hold",
     * pinned in the harness (group 19): it must NOT silently widen to
     * DEFEND/KEEPER/PASS/SHOT/CROSS — discrete and event actions keep
     * the existing bypass behaviour (a keeper save must fire while the
     * user is not touching). A null actionClass is NOT a hold (the
     * zero-latency phase-100 through-pass swipe is user-initiated).
     */
    fun isMovementHold(request: ExecutionRequest): Boolean =
        request.actionClass == com.assistant.runtime.ActionClass.MOVE ||
            request.actionClass == com.assistant.runtime.ActionClass.EVADE

    /*
     * no59 ITEM 1 — PER-ENGINE DISPATCH LOGGING. route() is the single
     * choke point every dispatch flows through (RuntimeDecisionLoop
     * onFrame, the ContributionRegistry emergency lane, the legacy
     * injectWinningVector, BurstForensics re-asserts, the zero-latency
     * injector, the OCR pipe), so one log line here covers all 55
     * engines at once — no per-engine edits. Each line answers, for
     * that dispatch: WHICH engine (request.engine, "?" when none claimed
     * it), WHAT was dispatched (actionClass + phase + start/end slot
     * coordinates + duration), and WHETHER the bus took it (accepted).
     * The line is built by dispatchLine() (pure, pinned in the no59
     * harness) and written through RuntimeLogger, so it lands in
     * Splendor_Field_Logs.txt in the item-2 grouped format. Lock order is safe: route() is called under the
     * ContributionRegistry monitor from offer(), and RuntimeLogger never
     * takes that monitor, so no cycle.
     */
    // DEDUP state: the last routed vector (source + start/end +
    // duration) and when it was routed. Guarded by dedupLock; route()
    // is called from several threads (RDL, emergency lane, OCR pipe).
    // The dedup lock is a leaf: only the key compare/update happens
    // inside it, never logging or bus calls, so it cannot cycle with
    // the ContributionRegistry monitor.
    // Action-aware dedup windows (30 fps calibrated):
    // - Discrete actions (PASS/SHOT/THROUGH/CROSS/TACKLE/SWITCH/PRESSURE_CALL): 90 ms
    //   prevents same-frame double-submit while allowing rapid one-two tiki-taka passes.
    // - Continuous holds (MOVE/EVADE/DEFEND/KEEPER): 140 ms (~4 frames @ 30 fps)
    //   prevents identical static spam without freezing adjustments for 500 ms.
    internal const val DISCRETE_DEDUP_WINDOW_MS = 90L
    internal const val HOLD_DEDUP_WINDOW_MS = 140L
    private val dedupLock = Any()
    @Volatile private var lastVectorKey: String? = null
    @Volatile private var lastVectorMs: Long = 0L

    private fun dedupWindowMs(request: ExecutionRequest): Long = when (request.actionClass) {
        com.assistant.runtime.ActionClass.PASS,
        com.assistant.runtime.ActionClass.SHOT,
        com.assistant.runtime.ActionClass.THROUGH,
        com.assistant.runtime.ActionClass.CROSS,
        com.assistant.runtime.ActionClass.TACKLE,
        com.assistant.runtime.ActionClass.SWITCH,
        com.assistant.runtime.ActionClass.PRESSURE_CALL -> DISCRETE_DEDUP_WINDOW_MS
        else -> HOLD_DEDUP_WINDOW_MS
    }

    fun resetDedupForTest() {
        synchronized(dedupLock) {
            lastVectorKey = null
            lastVectorMs = 0L
        }
    }

    private fun isDuplicateVector(request: ExecutionRequest): Boolean {
        val key = "${request.source}|${request.actionClass?.ordinal ?: -1}|${request.startX.toInt()},${request.startY.toInt()}->${request.endX.toInt()},${request.endY.toInt()}|${request.duration}"
        val now = System.currentTimeMillis()
        val windowMs = dedupWindowMs(request)
        return synchronized(dedupLock) {
            val dup = (key == lastVectorKey && now - lastVectorMs < windowMs)
            if (!dup) {
                lastVectorKey = key
                lastVectorMs = now
            }
            dup
        }
    }

    fun route(
        request: ExecutionRequest
    ): Boolean {
        // N5: clamp every request to the LIVE capture bounds before
        // submit, so the [Dispatch] line shows the clamped values and no
        // off-screen endpoint is ever accepted (4 accepted dispatches
        // with to.y 647-821 in a 640-tall capture, 2026-11-18 session).
        // Clamp, do not drop: a clamped endpoint still executes as an
        // edge swipe (the H-D5 physical-clamp behaviour, made visible).
        val bounded = clampToCapture(request)
        // DEDUP (lag fix, 2026-11-23): the identical swipe re-queued
        // every decision (~15x/s; 6,974 identical in the fresh logs) —
        // the AGC re-offers the same vector while the ball is anchored
        // at one point, and there was no dedup on the gesture itself.
        // route() is the single choke point every dispatch flows through
        // (RDL, ContributionRegistry emergency lane, AGC, OCR pipe,
        // zero-latency injector), so one dedup here covers every source.
        // An identical vector (same source, same start/end, same
        // duration) is dropped if one was routed within the window.
        // The decision loop keeps deciding; only the repeated identical
        // dispatch is suppressed. A different target, direction, source
        // or duration passes through unchanged.
        if (isDuplicateVector(bounded)) {
            try {
                com.assistant.diagnostic.RuntimeLogger.log("DEDUP_DROP source=${bounded.source} from=(${bounded.startX.toInt()},${bounded.startY.toInt()}) to=(${bounded.endX.toInt()},${bounded.endY.toInt()}) dur=${bounded.duration}ms id=${bounded.actionId}", "Dispatch")
            } catch (_: Throwable) {
                // A logging failure must never fail a dispatch.
            }
            return false
        }
        val accepted = CentralExecutionBus.submit(bounded)
        try {
            com.assistant.diagnostic.RuntimeLogger.log(dispatchLine(bounded, accepted), "Dispatch")
        } catch (_: Throwable) {
            // A logging failure must never fail a dispatch.
        }
        return accepted
    }

    // N5: first-clamp witness, once per session (later clamps are silent;
    // the [Dispatch] line shows the clamped values).
    @Volatile private var loggedClamp = false

    // N5: pure, pinned in the f58 harness. Clamps start/end to
    // [0, captureWidth] x [0, captureHeight] from DispatchBounds (live
    // bounds published by OverlayService on every recreate; 0x0 means
    // capture not yet established — pass through unchanged, never invent
    // bounds). Non-finite coordinates pass through untouched so
    // CentralExecutionBus.requestIsValid still rejects them as before.
    internal fun clampToCapture(request: ExecutionRequest): ExecutionRequest {
        val w = DispatchBounds.captureWidth
        val h = DispatchBounds.captureHeight
        if (!DispatchBounds.isSet()) return request
        if (!request.startX.isFinite() || !request.startY.isFinite() ||
            !request.endX.isFinite() || !request.endY.isFinite()) return request
        if (request.startX in 0f..w && request.startY in 0f..h &&
            request.endX in 0f..w && request.endY in 0f..h) return request
        if (!loggedClamp) {
            loggedClamp = true
            try { com.assistant.diagnostic.RuntimeLogger.log("CLAMPED_DISPATCH actionId=${request.actionId} origTo=(${request.endX},${request.endY}) clampedTo=(${request.endX.coerceIn(0f, w)},${request.endY.coerceIn(0f, h)}) bounds=${w.toInt()}x${h.toInt()}", "Dispatch") } catch (_: Throwable) {}
        }
        return request.copy(
            startX = request.startX.coerceIn(0f, w),
            startY = request.startY.coerceIn(0f, h),
            endX = request.endX.coerceIn(0f, w),
            endY = request.endY.coerceIn(0f, h)
        )
    }

    /**
     * One dispatch line. Pure (no Android, no I/O) so the harness pins
     * it exactly. Coordinates are truncated to integers: the log answers
     * "which slot/target", it is not a replay trace. An unclaimed engine
     * prints "?" — never a guessed name.
     */
    fun dispatchLine(request: ExecutionRequest, accepted: Boolean): String {
        val engine = request.engine.ifBlank { "?" }
        val action = request.actionClass?.name ?: "?"
        return "engine=$engine source=${request.source} action=$action phase=${request.phase} " +
            "from=(${request.startX.toInt()},${request.startY.toInt()}) " +
            "to=(${request.endX.toInt()},${request.endY.toInt()}) " +
            "dur=${request.duration}ms accepted=$accepted id=${request.actionId}"
    }
}
