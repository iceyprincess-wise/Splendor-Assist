package com.assistant.execution

import com.assistant.latency.AntiLatencyHub
import com.assistant.runtime.ActionClass
import java.util.concurrent.atomic.AtomicLong

/**
 * Source-level Gesture Budget & Value-Priority Gate.
 *
 * Eliminates the 4,884 over-finger rejection flood at the source:
 *  1. Checks real physical finger-down state (installed by :app from PhysicalTouchState)
 *     BEFORE requests enter CentralExecutionBus — so upstream producers never flood
 *     GestureExecutionAuthority with guaranteed over-finger rejects.
 *  2. Retains at most ONE fresh, highest-value discrete/emergency pending intent
 *     (TTL 110ms) while the user's finger is down, so the moment the finger lifts
 *     (after [postLiftHoldOffMs]) the single best action fires cleanly instead of
 *     being lost or flooding.
 *  3. Paces each action class by value priority so high-frequency producers
 *     (GOALKEEPER 8ms, AutoEngage 50ms, MOVE every frame) never saturate the
 *     single-finger injection budget.
 */
object GestureBudgetGate {

    enum class Decision {
        ALLOW,
        DEFERRED_FINGER_DOWN,
        PACED_SOURCE,
        LOWER_VALUE_SUPPRESSED
    }

    /** Installed by :app (GestureExecutionAuthority / RuntimeCoordinator) to read live evdev finger state. */
    @Volatile
    var fingerDownProvider: ((nowMs: Long) -> Boolean)? = null

    /** Installed by :app to read timestamp (ms) of the most recent physical finger lift. */
    @Volatile
    var lastLiftMsProvider: (() -> Long)? = null

    /** Minimum quiet hold-off after physical finger lift before releasing a deferred/new gesture. */
    @Volatile
    var postLiftHoldOffMs: Long = 18L

    /** Maximum age (ms) a deferred high-value intent may wait while user finger is down. */
    const val DEFERRED_INTENT_TTL_MS = 115L

    /** Global floor between ANY two non-panic dispatches so injection never overlaps itself. */
    const val GLOBAL_MIN_GAP_MS = 45L

    private val lock = Any()
    private val lastAllowedByBucket = LongArray(16)
    private var lastGlobalAllowedMs = 0L
    private var lastGlobalValue = 0

    @Volatile private var deferredRequest: ExecutionRequest? = null
    private var deferredValue: Int = 0
    private var deferredAtMs: Long = 0L

    fun isDeferred(actionId: String): Boolean = deferredRequest?.actionId == actionId

    private val allowedCount = AtomicLong(0L)
    private val fingerDeferredCount = AtomicLong(0L)
    private val pacedCount = AtomicLong(0L)
    private val deferredDrainedCount = AtomicLong(0L)

    /**
     * Value-priority rank (higher = more valuable on the pitch).
     * Ensures saves, shots, through-balls, and passes always outrank routine movement holds.
     */
    fun valueRank(request: ExecutionRequest): Int {
        if (request.source == ExecutionSource.GOALKEEPER) return 100
        return when (request.actionClass) {
            ActionClass.KEEPER -> 100
            ActionClass.SHOT -> 92
            ActionClass.THROUGH -> 86
            ActionClass.CROSS -> 85
            ActionClass.PASS -> 82
            ActionClass.TACKLE -> 80
            ActionClass.SWITCH -> 76
            ActionClass.PRESSURE_CALL -> 74
            ActionClass.DEFEND -> if (request.source == ExecutionSource.INTERCEPTION) 78 else 64
            ActionClass.EVADE -> 50
            ActionClass.MOVE -> 42
            else -> when (request.source) {
                ExecutionSource.INTERCEPTION -> 78
                ExecutionSource.SMART_ASSIST -> 60
                ExecutionSource.STUTTER -> 30
                ExecutionSource.GOALKEEPER -> 100
            }
        }
    }

    /** True when the user's physical finger is currently touching or within [postLiftHoldOffMs] of lifting. */
    fun isFingerBlocking(nowMs: Long = System.currentTimeMillis()): Boolean {
        val downFn = fingerDownProvider ?: return false
        if (downFn(nowMs)) return true
        val liftFn = lastLiftMsProvider ?: return false
        val liftAt = liftFn()
        if (liftAt > 0L) {
            val sinceLift = nowMs - liftAt
            if (sinceLift in 0L until postLiftHoldOffMs) return true
        }
        return false
    }

    /** Per-class source pacing interval (ms) — paced cleanly for authoritative 70-165ms strokes. */
    fun minIntervalMs(request: ExecutionRequest): Long {
        if (request.source == ExecutionSource.GOALKEEPER) return 130L
        return when (request.actionClass) {
            ActionClass.KEEPER -> 130L
            ActionClass.SHOT -> 115L
            ActionClass.PASS -> 105L
            ActionClass.THROUGH -> 110L
            ActionClass.CROSS -> 120L
            ActionClass.SWITCH -> 115L
            ActionClass.TACKLE -> 130L
            ActionClass.PRESSURE_CALL -> 140L
            ActionClass.DEFEND -> if (request.source == ExecutionSource.INTERCEPTION) 140L else 145L
            ActionClass.EVADE -> 130L
            ActionClass.MOVE -> 110L
            else -> when (request.source) {
                ExecutionSource.INTERCEPTION -> 140L
                ExecutionSource.STUTTER -> 220L
                else -> 120L
            }
        }
    }

    private fun isDeferrableHighValue(request: ExecutionRequest): Boolean {
        if (request.source == ExecutionSource.GOALKEEPER) return true
        return when (request.actionClass) {
            ActionClass.KEEPER,
            ActionClass.SHOT,
            ActionClass.PASS,
            ActionClass.THROUGH,
            ActionClass.CROSS,
            ActionClass.TACKLE,
            ActionClass.SWITCH,
            ActionClass.PRESSURE_CALL -> true
            ActionClass.DEFEND -> request.source == ExecutionSource.INTERCEPTION
            else -> false
        }
    }

    private fun bucketFor(request: ExecutionRequest): Int {
        if (request.source == ExecutionSource.GOALKEEPER) return 0
        if (request.source == ExecutionSource.INTERCEPTION) return 1
        if (request.source == ExecutionSource.STUTTER) return 2
        val ac = request.actionClass ?: return 3
        return (4 + ac.ordinal).coerceIn(4, lastAllowedByBucket.lastIndex)
    }

    /**
     * Evaluates whether [request] may enter [CentralExecutionBus] right now.
     * Callers that receive anything other than [Decision.ALLOW] must NOT submit
     * to the bus; [AntiLatencyHub.notifyActionCancelled] is invoked automatically
     * for non-deferred drops so no verifier entry lingers.
     */
    fun evaluate(request: ExecutionRequest, nowMs: Long = System.currentTimeMillis()): Decision {
        val value = valueRank(request)

        // 1. Physical finger-down gate at source (eliminates over-finger rejections).
        // Explicit Overlay Button-Hub taps (`bypassOverFinger = true`) represent the user's own
        // direct button press on our touchable overlay pad and must fire immediately.
        if (!request.bypassOverFinger && isFingerBlocking(nowMs)) {
            fingerDeferredCount.incrementAndGet()
            if (isDeferrableHighValue(request)) {
                synchronized(lock) {
                    val existingExpired = deferredRequest == null ||
                        nowMs - deferredAtMs > DEFERRED_INTENT_TTL_MS
                    if (existingExpired || value >= deferredValue) {
                        val replaced = deferredRequest
                        deferredRequest = request
                        deferredValue = value
                        deferredAtMs = nowMs
                        if (replaced != null && replaced.actionId != request.actionId) {
                            AntiLatencyHub.notifyActionCancelled(replaced.actionId, "budget-superseded")
                        }
                    } else {
                        AntiLatencyHub.notifyActionCancelled(request.actionId, "finger-down-lower-value")
                    }
                }
            } else {
                AntiLatencyHub.notifyActionCancelled(request.actionId, "finger-down-source-gate")
            }
            return Decision.DEFERRED_FINGER_DOWN
        }

        // 2. Value-aware source pacing (stops floods while keeping explicit overlay pad taps snappy).
        val bucket = bucketFor(request)
        val bucketMinMs = if (request.bypassOverFinger) 35L else minIntervalMs(request)
        val globalGapMs = if (request.bypassOverFinger) 25L else GLOBAL_MIN_GAP_MS
        synchronized(lock) {
            val globalElapsed = nowMs - lastGlobalAllowedMs
            if (lastGlobalAllowedMs > 0L && globalElapsed in 0L until globalGapMs) {
                // Allow a strictly higher-value urgent action (e.g. SHOT/KEEPER preempting MOVE)
                if (value < lastGlobalValue + 18) {
                    pacedCount.incrementAndGet()
                    AntiLatencyHub.notifyActionCancelled(request.actionId, "budget-global-pace")
                    return Decision.LOWER_VALUE_SUPPRESSED
                }
            }
            val bucketElapsed = nowMs - lastAllowedByBucket[bucket]
            if (lastAllowedByBucket[bucket] > 0L && bucketElapsed in 0L until bucketMinMs) {
                pacedCount.incrementAndGet()
                AntiLatencyHub.notifyActionCancelled(request.actionId, "budget-class-pace")
                return Decision.PACED_SOURCE
            }
            lastAllowedByBucket[bucket] = nowMs
            lastGlobalAllowedMs = nowMs
            lastGlobalValue = value
        }
        allowedCount.incrementAndGet()
        return Decision.ALLOW
    }

    /**
     * Drains the retained highest-value deferred intent once the user's finger lifts
     * and the short hold-off window has cleared. Returns null if finger is still down,
     * no intent is buffered, or the buffered intent exceeded [DEFERRED_INTENT_TTL_MS].
     */
    fun drainReadyIntent(nowMs: Long = System.currentTimeMillis()): ExecutionRequest? {
        val fingerBlocking = isFingerBlocking(nowMs)
        var expiredActionId: String? = null
        val candidate: ExecutionRequest?
        synchronized(lock) {
            val pending = deferredRequest ?: return null
            val ageMs = nowMs - deferredAtMs
            if (ageMs < 0L || ageMs > DEFERRED_INTENT_TTL_MS) {
                deferredRequest = null
                deferredValue = 0
                deferredAtMs = 0L
                expiredActionId = pending.actionId
                candidate = null
            } else if (fingerBlocking) {
                candidate = null
            } else {
                deferredRequest = null
                deferredValue = 0
                deferredAtMs = 0L
                candidate = pending
            }
        }
        expiredActionId?.let { AntiLatencyHub.notifyActionCancelled(it, "deferred-expired") }
        if (candidate != null) {
            deferredDrainedCount.incrementAndGet()
        }
        return candidate
    }

    fun clearDeferred() {
        val old: ExecutionRequest?
        synchronized(lock) {
            old = deferredRequest
            deferredRequest = null
            deferredValue = 0
            deferredAtMs = 0L
        }
        if (old != null) {
            AntiLatencyHub.notifyActionCancelled(old.actionId, "deferred-cleared")
        }
    }

    fun snapshot(): Map<String, Any> = mapOf(
        "allowed" to allowedCount.get(),
        "fingerDeferred" to fingerDeferredCount.get(),
        "paced" to pacedCount.get(),
        "deferredDrained" to deferredDrainedCount.get(),
        "hasDeferred" to (deferredRequest != null)
    )

    fun resetPacing() {
        synchronized(lock) {
            lastAllowedByBucket.fill(0L)
            lastGlobalAllowedMs = 0L
            lastGlobalValue = 0
        }
    }

    fun reset() {
        synchronized(lock) {
            lastAllowedByBucket.fill(0L)
            lastGlobalAllowedMs = 0L
            lastGlobalValue = 0
            deferredRequest = null
            deferredValue = 0
            deferredAtMs = 0L
        }
        allowedCount.set(0L)
        fingerDeferredCount.set(0L)
        pacedCount.set(0L)
        deferredDrainedCount.set(0L)
    }
}
