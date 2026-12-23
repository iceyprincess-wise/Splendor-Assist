package com.assistant

import com.assistant.diagnostic.AdapterSignalBus
import com.assistant.diagnostic.RuntimeLogger
import java.util.Locale

object GestureTimingFeedbackEngine {

    // 120ms is ~2 frames at 15fps. Anything older is unusable in fast-paced eFootball.
    private const val TIMEOUT_MS = 120L
    private const val EWMA_ALPHA = 0.4f
    private const val LOG_EVERY_N = 50
    // G2 (item 20): pending submissions are keyed by the request actionId —
    // the one identifier that travels with the request through
    // CentralExecutionBus (its ring holds up to 1024 entries and copy()
    // in consumeFrom() preserves actionId). The old single-slot seq design
    // could not survive a second submit before the first dispatch, and no
    // seq field exists on ExecutionRequest to carry one. Cap mirrors
    // ActionOutcomeVerifier's pending map (64, oldest evicted).
    private const val MAX_PENDING = 64

    @Volatile var avgDispatchMs = 0f; private set
    @Volatile var expiredCount = 0L; private set
    @Volatile var measuredCount = 0L; private set
    @Volatile var lastDispatchMs = 0L; private set

    // G2: actionId -> submit wall-clock ms. @Synchronized: submitters run on
    // the decision/OCR/zero-latency threads while the bus thread dispatches
    // and expires; the old single AtomicLong slot was also racy across
    // concurrent submits (a second submit overwrote the first's timestamp).
    private val pendingSubmitMs = LinkedHashMap<String, Long>()

    /**
     * Called at every app-module submit site, ONLY when the bus accepts the
     * request: RuntimeDecisionLoop, LatencyDefeatingInputEngine,
     * ActiveGestureController (legacy injectWinningVector) and the OverlayService
     * OCR pipe — each right after HybridExecutionTerminal.route() returns true.
     * The route() choke point itself lives in :core and cannot call this
     * app-module engine (app depends on :core, never the reverse), so the
     * four app call sites are the channel; the :core emergency lane
     * (ContributionRegistry) and BurstForensics re-asserts submit without a
     * record and their dispatches below are a deliberate no-op, never a
     * fabricated sample.
     */
    @Synchronized
    fun recordSubmission(actionId: String) {
        if (pendingSubmitMs.size >= MAX_PENDING) {
            pendingSubmitMs.remove(pendingSubmitMs.keys.first())
        }
        pendingSubmitMs[actionId] = System.currentTimeMillis()
    }

    /**
     * Called at gesture execution start in SmartAssistAccessibilityEngine:
     * the busRunnable, right after CentralExecutionBus.consume() returns a
     * request. That consume site covers every dispatch path (RDL, keeper
     * emergency, AGC legacy, OCR pipe, zero-latency), so each measured
     * gesture records exactly once. An actionId with no submission (core
     * emergency lane / BurstForensics re-assert) returns without measuring.
     */
    @Synchronized
    fun recordDispatch(actionId: String) {
        val submitMs = pendingSubmitMs.remove(actionId) ?: return
        val elapsed = System.currentTimeMillis() - submitMs
        val clampedMs = elapsed.coerceIn(0L, 5000L).toFloat()
        avgDispatchMs = if (avgDispatchMs == 0f) clampedMs
                        else avgDispatchMs * (1 - EWMA_ALPHA) + clampedMs * EWMA_ALPHA
        lastDispatchMs = elapsed
        measuredCount++

        val cls = when {
            avgDispatchMs < 33f  -> "GESTURE_FAST"
            avgDispatchMs < 66f  -> "GESTURE_OK"
            avgDispatchMs < 120f -> "GESTURE_SLOW"
            else                 -> "LAGGING"
        }

        AdapterSignalBus.publishInput(cls, avgDispatchMs.toLong())

        if (measuredCount % LOG_EVERY_N == 0L) {
            RuntimeLogger.log(
                "GestureDispatch avg=${String.format(Locale.US, "%.1f", avgDispatchMs)}ms " +
                    "last=${elapsed}ms expired=$expiredCount measured=$measuredCount",
                "INPUT"
            )
        }
    }

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "GestureTimingFeedbackEngine",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 2f
    )

    @Volatile private var lastExpiryLogMs = 0L

    @Synchronized
    fun cancelSubmission(actionId: String) {
        pendingSubmitMs.remove(actionId)
    }

    @Synchronized
    fun checkExpiry() {
        if (pendingSubmitMs.isEmpty()) return
        val now = System.currentTimeMillis()
        var expiredNow = 0
        var maxLate = 0L
        val it = pendingSubmitMs.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val lateMs = now - entry.value
            if (lateMs > TIMEOUT_MS) {
                it.remove()
                expiredCount++
                expiredNow++
                if (lateMs > maxLate) maxLate = lateMs
            }
        }
        if (expiredNow > 0) {
            AdapterSignalBus.publishInput("BUS_STALE_PURGE", maxLate)
            if (now - lastExpiryLogMs >= 5_000L) {
                lastExpiryLogMs = now
                RuntimeLogger.log(
                    "GestureDispatch EXPIRED batch=$expiredNow after ${TIMEOUT_MS}ms — bus queue pressure " +
                        "(total expired=$expiredCount).",
                    "INPUT"
                )
            }
        }
    }

    @Synchronized
    fun reset() {
        avgDispatchMs = 0f; expiredCount = 0L; measuredCount = 0L
        lastDispatchMs = 0L; lastExpiryLogMs = 0L; pendingSubmitMs.clear()
    }
}


/* ========
InputLatencyEngine
======== */
