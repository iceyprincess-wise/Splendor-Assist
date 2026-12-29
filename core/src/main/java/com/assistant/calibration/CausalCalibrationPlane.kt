package com.assistant.calibration

import com.assistant.runtime.ActionClass
import kotlin.math.abs
import kotlin.math.min

/**
 * Attribution verdict separating autonomous causal effects from user-assisted
 * transitions and untrusted sensor windows.
 *
 * - [AUTONOMOUS_CONFIRMED]: dispatched gesture produced verified causal evidence
 *   without conflicting user hold on the action's control slot.
 * - [AUTONOMOUS_FAILED]: dispatched gesture failed causal verification on trusted
 *   post-dispatch frames without user hold confounding the window.
 * - [USER_ASSISTED]: post-dispatch observation overlapped a user-held control
 *   slot ([com.assistant.runtime.RuntimeFrame.userIntentMask]); excluded from
 *   autonomous credit/parameter learning to prevent credit leakage.
 * - [UNTRUSTED_DROPPED]: post-dispatch window ended on untrusted frames (sensor
 *   drop, pause, or non-match); zero parameter update.
 */
enum class CausalAttribution {
    AUTONOMOUS_CONFIRMED,
    AUTONOMOUS_FAILED,
    USER_ASSISTED,
    UNTRUSTED_DROPPED
}

/**
 * Explicit causal evidence record for one verified dispatched action.
 * Retains observation, dispatch, effect, attribution, and reversible parameter
 * deltas in a bounded ring buffer.
 */
data class CausalCalibrationRecord(
    val actionId: String,
    val actionClass: ActionClass,
    val engine: String,
    val preFrameId: Long,
    val postFrameId: Long,
    val perceptionConfidence: Float,
    val dispatchLatencyMs: Float,
    val timeToEffectMs: Float,
    val attribution: CausalAttribution,
    val causeReason: String,
    val arrivalConfirmed: Boolean?,
    val preConfidenceScale: Float,
    val postConfidenceScale: Float,
    val preDurationOffsetMs: Float,
    val postDurationOffsetMs: Float,
    val recordedAtMs: Long
)

/**
 * Snapshot of one [ActionClass]'s empirical calibration state.
 */
data class ActionClassCalibrationSnapshot(
    val actionClass: ActionClass,
    val autonomousConfirmed: Long,
    val autonomousFailed: Long,
    val userAssisted: Long,
    val untrustedDropped: Long,
    val arrivalConfirmed: Long,
    val arrivalFailed: Long,
    val effectRateEma: Float,
    val meanPerceptionConfidenceEma: Float,
    val calibrationErrorEma: Float,
    val effectLatencyEmaMs: Float,
    val dispatchLatencyEmaMs: Float,
    val confidenceScale: Float,
    val durationOffsetMs: Float
)

/**
 * Unified Closed-Loop Causal Calibration Plane (pure JVM, zero hot-path allocations
 * on reads).
 *
 * Bridges:
 *   perception confidence -> decision/arbitration -> dispatch timing ->
 *   pre/post visual effect -> user-intent causal attribution ->
 *   bounded, reversible parameter & confidence calibration.
 *
 * Safety invariants:
 * - Never weakens PerSourceTouchPolicy, G2 over-finger, UiExecutionGate, or
 *   EngineAntiLatency duration safety floors (62L / 90L).
 * - Discrete button taps (PASS, SHOT, CROSS, THROUGH, TACKLE, SWITCH, PRESSURE_CALL)
 *   ALWAYS keep durationOffsetMs == 0L so taps never over-charge power bars.
 * - Non-discrete joystick holds (MOVE, EVADE, DEFEND, KEEPER) have bounded
 *   duration offsets in [-6, +10] ms applied before downstream safety clamps.
 * - Confidence scaling is bounded in [0.75, 1.15] with sample maturity ramp so
 *   1-2 noisy frames never cause unstable swings and no class is ever silenced.
 * - Every autonomous update stores a reversible undo snapshot per ActionClass.
 */
object CausalCalibrationPlane {
    private val ACTION_COUNT = ActionClass.values().size

    const val RING_CAPACITY = 64
    const val CONFIDENCE_SCALE_MIN = 0.75f
    const val CONFIDENCE_SCALE_MAX = 1.15f
    const val DURATION_OFFSET_MIN_MS = -6f
    const val DURATION_OFFSET_MAX_MS = 10f

    private const val PRIOR_EFFECT_RATE = 0.75f
    private const val EFFECT_EWMA_ALPHA = 0.15f
    private const val PERCEPTION_EWMA_ALPHA = 0.15f
    private const val CALIBRATION_ERR_ALPHA = 0.15f
    private const val EFFECT_LATENCY_ALPHA = 0.25f
    private const val DISPATCH_LATENCY_ALPHA = 0.30f
    private const val MATURITY_SAMPLES = 8f
    private const val GLOBAL_MATURITY_SAMPLES = 12f
    private const val GLOBAL_EMPIRICAL_MAX_WEIGHT = 0.45f
    private const val FAST_EFFECT_MS = 110f

    private val autonomousConfirmed = LongArray(ACTION_COUNT)
    private val autonomousFailed = LongArray(ACTION_COUNT)
    private val userAssisted = LongArray(ACTION_COUNT)
    private val untrustedDropped = LongArray(ACTION_COUNT)
    private val arrivalConfirmed = LongArray(ACTION_COUNT)
    private val arrivalFailed = LongArray(ACTION_COUNT)

    private val effectRateEma = FloatArray(ACTION_COUNT) { PRIOR_EFFECT_RATE }
    private val perceptionConfEma = FloatArray(ACTION_COUNT) { PRIOR_EFFECT_RATE }
    private val calibrationErrorEma = FloatArray(ACTION_COUNT) { 0f }
    private val effectLatencyEmaMs = FloatArray(ACTION_COUNT) { 0f }
    private val dispatchLatencyEmaMs = FloatArray(ACTION_COUNT) { 0f }
    private val confidenceScaleArr = FloatArray(ACTION_COUNT) { 1.0f }
    private val durationOffsetMsArr = FloatArray(ACTION_COUNT) { 0f }

    // Reversible per-class previous parameter snapshot (undo 1-step rollback).
    private val prevConfidenceScale = FloatArray(ACTION_COUNT) { 1.0f }
    private val prevDurationOffsetMs = FloatArray(ACTION_COUNT) { 0f }
    private val prevEffectRateEma = FloatArray(ACTION_COUNT) { PRIOR_EFFECT_RATE }
    private val hasRollback = BooleanArray(ACTION_COUNT) { false }

    // Global empirical aggregates (lock-free volatile snapshots for VisionCore hot loop).
    @Volatile private var globalAutonomousSamples: Long = 0L
    @Volatile private var globalEffectRateEma: Float = PRIOR_EFFECT_RATE
    @Volatile private var globalCalibrationErrorEma: Float = 0f

    // Bounded causal record ring buffer.
    private val recordRing = arrayOfNulls<CausalCalibrationRecord>(RING_CAPACITY)
    private var ringCursor: Int = 0
    private var ringCount: Int = 0

    /**
     * Maps an [ActionClass] to the corresponding [com.assistant.UserIntentVision]
     * control slot bit index (0 = joystick, 1 = Through, 2 = Shoot/Tackle,
     * 3 = Pass/Cross/Switch, 4 = Dash/Pressure, -1 = none).
     */
    fun controlSlotForAction(actionClass: ActionClass?): Int = when (actionClass) {
        ActionClass.THROUGH -> 1
        ActionClass.PRESSURE_CALL -> 4
        ActionClass.SHOT, ActionClass.TACKLE -> 2
        ActionClass.PASS, ActionClass.CROSS, ActionClass.SWITCH -> 3
        ActionClass.MOVE, ActionClass.EVADE, ActionClass.DEFEND, ActionClass.KEEPER -> 0
        else -> -1
    }

    /**
     * Returns true when [preUserIntentMask] or [postUserIntentMask] indicates the
     * user held the matching control slot for [actionClass] during the verification window.
     */
    fun isUserHoldingActionSlot(
        actionClass: ActionClass?,
        preUserIntentMask: Int,
        postUserIntentMask: Int
    ): Boolean {
        val slot = controlSlotForAction(actionClass)
        if (slot < 0) return false
        val bit = 1 shl slot
        return (preUserIntentMask and bit) != 0 || (postUserIntentMask and bit) != 0
    }

    /**
     * True for non-discrete joystick/hold classes that may receive bounded
     * empirical duration calibration. Discrete button taps ALWAYS return false.
     */
    fun allowsDurationCalibration(actionClass: ActionClass): Boolean = when (actionClass) {
        ActionClass.MOVE, ActionClass.EVADE, ActionClass.DEFEND, ActionClass.KEEPER -> true
        else -> false
    }

    /**
     * Records one measured queue->dispatch latency sample for [actionClass].
     * Called from GestureTimingFeedbackEngine when a gesture begins execution.
     */
    @Synchronized
    fun recordDispatchTiming(actionClass: ActionClass, dispatchMs: Float) {
        if (!dispatchMs.isFinite() || dispatchMs < 0f || dispatchMs > 5000f) return
        val i = actionClass.ordinal
        val prev = dispatchLatencyEmaMs[i]
        dispatchLatencyEmaMs[i] = if (prev <= 0f) {
            dispatchMs
        } else {
            prev + DISPATCH_LATENCY_ALPHA * (dispatchMs - prev)
        }
    }

    /**
     * Records one verified causal outcome into the calibration plane and returns
     * the immutable [CausalCalibrationRecord] stored in the ring buffer.
     *
     * Only [CausalAttribution.AUTONOMOUS_CONFIRMED] and
     * [CausalAttribution.AUTONOMOUS_FAILED] update calibration parameters.
     * [CausalAttribution.USER_ASSISTED] and [CausalAttribution.UNTRUSTED_DROPPED]
     * are recorded for observability with zero parameter mutation.
     */
    @Synchronized
    fun recordOutcome(
        actionId: String,
        actionClass: ActionClass,
        engine: String,
        preFrameId: Long,
        postFrameId: Long,
        perceptionConfidence: Float,
        dispatchLatencyMs: Float,
        timeToEffectMs: Float,
        attribution: CausalAttribution,
        causeReason: String,
        arrivalConfirmed: Boolean? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CausalCalibrationRecord {
        val i = actionClass.ordinal
        val cleanPerception = if (perceptionConfidence.isFinite()) {
            perceptionConfidence.coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val cleanDispatchMs = if (dispatchLatencyMs.isFinite() && dispatchLatencyMs >= 0f) {
            dispatchLatencyMs.coerceAtMost(5000f)
        } else {
            -1f
        }
        val cleanEffectMs = if (timeToEffectMs.isFinite() && timeToEffectMs >= 0f) {
            timeToEffectMs.coerceAtMost(5000f)
        } else {
            -1f
        }

        val preScale = confidenceScaleArr[i]
        val preDur = durationOffsetMsArr[i]

        when (attribution) {
            CausalAttribution.AUTONOMOUS_CONFIRMED -> {
                saveRollbackLocked(i)
                autonomousConfirmed[i]++
                updateEmpiricalLocked(
                    idx = i,
                    actionClass = actionClass,
                    succeeded = true,
                    perceptionConfidence = cleanPerception,
                    timeToEffectMs = cleanEffectMs,
                    causeReason = causeReason,
                    arrivalConfirmed = arrivalConfirmed
                )
            }

            CausalAttribution.AUTONOMOUS_FAILED -> {
                saveRollbackLocked(i)
                autonomousFailed[i]++
                updateEmpiricalLocked(
                    idx = i,
                    actionClass = actionClass,
                    succeeded = false,
                    perceptionConfidence = cleanPerception,
                    timeToEffectMs = -1f,
                    causeReason = causeReason,
                    arrivalConfirmed = arrivalConfirmed
                )
            }

            CausalAttribution.USER_ASSISTED -> {
                userAssisted[i]++
            }

            CausalAttribution.UNTRUSTED_DROPPED -> {
                untrustedDropped[i]++
            }
        }

        if (arrivalConfirmed != null &&
            (attribution == CausalAttribution.AUTONOMOUS_CONFIRMED ||
                attribution == CausalAttribution.AUTONOMOUS_FAILED)
        ) {
            if (arrivalConfirmed) this.arrivalConfirmed[i]++ else this.arrivalFailed[i]++
        }

        val record = CausalCalibrationRecord(
            actionId = actionId,
            actionClass = actionClass,
            engine = engine,
            preFrameId = preFrameId,
            postFrameId = postFrameId,
            perceptionConfidence = cleanPerception,
            dispatchLatencyMs = cleanDispatchMs,
            timeToEffectMs = cleanEffectMs,
            attribution = attribution,
            causeReason = causeReason,
            arrivalConfirmed = arrivalConfirmed,
            preConfidenceScale = preScale,
            postConfidenceScale = confidenceScaleArr[i],
            preDurationOffsetMs = preDur,
            postDurationOffsetMs = durationOffsetMsArr[i],
            recordedAtMs = nowMs
        )
        recordRing[ringCursor] = record
        ringCursor = (ringCursor + 1) % RING_CAPACITY
        if (ringCount < RING_CAPACITY) ringCount++
        return record
    }

    private fun saveRollbackLocked(i: Int) {
        prevConfidenceScale[i] = confidenceScaleArr[i]
        prevDurationOffsetMs[i] = durationOffsetMsArr[i]
        prevEffectRateEma[i] = effectRateEma[i]
        hasRollback[i] = true
    }

    private fun updateEmpiricalLocked(
        idx: Int,
        actionClass: ActionClass,
        succeeded: Boolean,
        perceptionConfidence: Float,
        timeToEffectMs: Float,
        causeReason: String,
        arrivalConfirmed: Boolean?
    ) {
        val observed = if (succeeded) 1f else 0f
        // If spatial arrival was measured and failed despite initial ball motion,
        // weight the empirical quality target partially (0.55f) instead of full 1.0f
        // so pass/defend precision feeds calibration honestly without erasing dispatch proof.
        val qualityTarget = when {
            !succeeded -> 0f
            arrivalConfirmed == false -> 0.55f
            else -> 1f
        }

        val samples = autonomousConfirmed[idx] + autonomousFailed[idx]
        effectRateEma[idx] = if (samples == 1L) {
            PRIOR_EFFECT_RATE + EFFECT_EWMA_ALPHA * (qualityTarget - PRIOR_EFFECT_RATE)
        } else {
            effectRateEma[idx] + EFFECT_EWMA_ALPHA * (qualityTarget - effectRateEma[idx])
        }
        perceptionConfEma[idx] = if (samples == 1L) {
            perceptionConfidence
        } else {
            perceptionConfEma[idx] + PERCEPTION_EWMA_ALPHA * (perceptionConfidence - perceptionConfEma[idx])
        }

        val absErr = abs(perceptionConfidence - observed)
        calibrationErrorEma[idx] = if (samples == 1L) {
            absErr
        } else {
            calibrationErrorEma[idx] + CALIBRATION_ERR_ALPHA * (absErr - calibrationErrorEma[idx])
        }

        if (succeeded && timeToEffectMs > 0f) {
            val prevLat = effectLatencyEmaMs[idx]
            effectLatencyEmaMs[idx] = if (prevLat <= 0f) {
                timeToEffectMs
            } else {
                prevLat + EFFECT_LATENCY_ALPHA * (timeToEffectMs - prevLat)
            }
        }

        // Bounded per-class confidence scale anchored at 1.0, ramped smoothly by sample maturity.
        val maturity = min(samples.toFloat(), MATURITY_SAMPLES) / MATURITY_SAMPLES
        val rateDelta = effectRateEma[idx] - PRIOR_EFFECT_RATE
        // Positive rate lifts gently (+0.60x delta -> up to +0.15 at 1.0),
        // negative rate pulls down gently (+0.50x delta -> down to -0.25 -> floor 0.75).
        val targetScale = if (rateDelta >= 0f) {
            1.0f + rateDelta * 0.60f * maturity
        } else {
            1.0f + rateDelta * 0.50f * maturity
        }
        confidenceScaleArr[idx] = targetScale.coerceIn(CONFIDENCE_SCALE_MIN, CONFIDENCE_SCALE_MAX)

        // Bounded duration calibration ONLY for non-discrete hold classes.
        if (allowsDurationCalibration(actionClass)) {
            val curOffset = durationOffsetMsArr[idx]
            val nextOffset = when {
                !succeeded && isNoResponseFailure(causeReason) -> curOffset + 2f
                succeeded && timeToEffectMs in 1f..FAST_EFFECT_MS -> {
                    // Gently relax stretch back toward neutral/slightly crisp when response is fast.
                    if (curOffset > 0f) (curOffset - 1f).coerceAtLeast(0f) else curOffset - 0.5f
                }
                else -> curOffset
            }
            durationOffsetMsArr[idx] = nextOffset.coerceIn(DURATION_OFFSET_MIN_MS, DURATION_OFFSET_MAX_MS)
        } else {
            durationOffsetMsArr[idx] = 0f
        }

        // Global empirical aggregates for VisionCore -> RuntimeConfidenceCalibrationResult.
        val newGlobalN = globalAutonomousSamples + 1L
        val nextGlobalRate = if (newGlobalN == 1L) {
            PRIOR_EFFECT_RATE + EFFECT_EWMA_ALPHA * (qualityTarget - PRIOR_EFFECT_RATE)
        } else {
            globalEffectRateEma + EFFECT_EWMA_ALPHA * (qualityTarget - globalEffectRateEma)
        }
        val nextGlobalErr = if (newGlobalN == 1L) {
            absErr
        } else {
            globalCalibrationErrorEma + CALIBRATION_ERR_ALPHA * (absErr - globalCalibrationErrorEma)
        }
        globalEffectRateEma = nextGlobalRate.coerceIn(0f, 1f)
        globalCalibrationErrorEma = nextGlobalErr.coerceIn(0f, 1f)
        globalAutonomousSamples = newGlobalN
    }

    private fun isNoResponseFailure(reason: String): Boolean =
        reason == "no-carrier-move" ||
            reason == "ball-drift-without-aligned-carrier-move" ||
            reason == "no-defensive-response" ||
            reason == "ambient-ball-drift-no-close" ||
            reason == "no-keeper-response" ||
            reason == "ambient-ball-motion-no-keeper-response"

    /**
     * Reverts the most recent autonomous parameter update for [actionClass].
     * Returns true if a previous snapshot existed and was restored.
     */
    @Synchronized
    fun rollbackClass(actionClass: ActionClass): Boolean {
        val i = actionClass.ordinal
        if (!hasRollback[i]) return false
        confidenceScaleArr[i] = prevConfidenceScale[i]
        durationOffsetMsArr[i] = prevDurationOffsetMs[i]
        effectRateEma[i] = prevEffectRateEma[i]
        hasRollback[i] = false
        return true
    }

    /**
     * Lock-free read of per-class empirical confidence scale in [0.75, 1.15].
     * Returns 1.0 (neutral) before autonomous observations accumulate.
     */
    fun confidenceScale(actionClass: ActionClass): Float = confidenceScaleArr[actionClass.ordinal]

    /**
     * Lock-free read of per-class empirical duration offset in ms.
     * Always 0L for discrete button actions; bounded in [-6L, +10L] for non-discrete holds.
     */
    fun durationOffsetMs(actionClass: ActionClass): Long =
        if (allowsDurationCalibration(actionClass)) {
            durationOffsetMsArr[actionClass.ordinal].toLong()
        } else {
            0L
        }

    /**
     * Allocation-free empirical calibrated confidence for VisionCore / Phase3WorldState.
     *
     * Before any autonomous causal outcomes exist, returns [perceptionConfidence] directly
     * (never fabricating a stale 0f). Once autonomous outcomes accumulate, smoothly blends
     * live perception confidence with observed causal effect reliability.
     */
    fun calibratedConfidence(perceptionConfidence: Float): Float {
        val clean = if (perceptionConfidence.isFinite()) perceptionConfidence.coerceIn(0f, 1f) else 0f
        val samples = globalAutonomousSamples
        if (samples <= 0L) return clean
        val maturity = min(samples.toFloat(), GLOBAL_MATURITY_SAMPLES) / GLOBAL_MATURITY_SAMPLES
        val empiricalWeight = maturity * GLOBAL_EMPIRICAL_MAX_WEIGHT
        return (clean * (1f - empiricalWeight) + globalEffectRateEma * empiricalWeight).coerceIn(0f, 1f)
    }

    /**
     * Allocation-free calibration stability signal in [0, 1] (`1 - globalCalibrationErrorEma`).
     * Returns 1.0 until calibration error is measured.
     */
    fun calibrationStability(): Float =
        if (globalAutonomousSamples <= 0L) 1f else (1f - globalCalibrationErrorEma).coerceIn(0f, 1f)

    /** Lock-free read of observed global causal calibration error EMA in [0, 1]. */
    fun globalCalibrationError(): Float = globalCalibrationErrorEma

    /** Lock-free read of total autonomous outcomes incorporated into calibration. */
    fun totalAutonomousSamples(): Long = globalAutonomousSamples

    /** Snapshot of recent causal calibration records (oldest to newest, at most [limit]). */
    @Synchronized
    fun recentRecords(limit: Int = RING_CAPACITY): List<CausalCalibrationRecord> {
        if (ringCount == 0 || limit <= 0) return emptyList()
        val take = min(limit, ringCount)
        val out = ArrayList<CausalCalibrationRecord>(take)
        val start = (ringCursor - take + RING_CAPACITY) % RING_CAPACITY
        for (k in 0 until take) {
            recordRing[(start + k) % RING_CAPACITY]?.let { out.add(it) }
        }
        return out
    }

    /** Snapshot of one [ActionClass]'s calibration metrics. */
    @Synchronized
    fun snapshotFor(actionClass: ActionClass): ActionClassCalibrationSnapshot {
        val i = actionClass.ordinal
        return ActionClassCalibrationSnapshot(
            actionClass = actionClass,
            autonomousConfirmed = autonomousConfirmed[i],
            autonomousFailed = autonomousFailed[i],
            userAssisted = userAssisted[i],
            untrustedDropped = untrustedDropped[i],
            arrivalConfirmed = arrivalConfirmed[i],
            arrivalFailed = arrivalFailed[i],
            effectRateEma = effectRateEma[i],
            meanPerceptionConfidenceEma = perceptionConfEma[i],
            calibrationErrorEma = calibrationErrorEma[i],
            effectLatencyEmaMs = effectLatencyEmaMs[i],
            dispatchLatencyEmaMs = dispatchLatencyEmaMs[i],
            confidenceScale = confidenceScaleArr[i],
            durationOffsetMs = durationOffsetMsArr[i]
        )
    }

    /** Diagnostic summary map (safe for logging and tests). */
    @Synchronized
    fun diagnostics(): Map<String, Any> {
        var totalConfirmed = 0L
        var totalFailed = 0L
        var totalUserAssisted = 0L
        var totalUntrusted = 0L
        var totalArrOk = 0L
        var totalArrMiss = 0L
        val activeClasses = linkedMapOf<String, Map<String, Any>>()
        val values = ActionClass.values()
        for (i in values.indices) {
            totalConfirmed += autonomousConfirmed[i]
            totalFailed += autonomousFailed[i]
            totalUserAssisted += userAssisted[i]
            totalUntrusted += untrustedDropped[i]
            totalArrOk += arrivalConfirmed[i]
            totalArrMiss += arrivalFailed[i]
            val seen = autonomousConfirmed[i] + autonomousFailed[i] + userAssisted[i] + untrustedDropped[i]
            if (seen > 0L || dispatchLatencyEmaMs[i] > 0f) {
                activeClasses[values[i].name] = mapOf(
                    "ok" to autonomousConfirmed[i],
                    "fail" to autonomousFailed[i],
                    "userAssisted" to userAssisted[i],
                    "untrusted" to untrustedDropped[i],
                    "arrOk" to arrivalConfirmed[i],
                    "arrMiss" to arrivalFailed[i],
                    "effectRate" to effectRateEma[i],
                    "calErr" to calibrationErrorEma[i],
                    "confScale" to confidenceScaleArr[i],
                    "durOffsetMs" to durationOffsetMsArr[i],
                    "effectMs" to effectLatencyEmaMs[i],
                    "dispatchMs" to dispatchLatencyEmaMs[i]
                )
            }
        }
        return mapOf(
            "autonomousConfirmed" to totalConfirmed,
            "autonomousFailed" to totalFailed,
            "userAssisted" to totalUserAssisted,
            "untrustedDropped" to totalUntrusted,
            "arrivalConfirmed" to totalArrOk,
            "arrivalFailed" to totalArrMiss,
            "globalEffectRateEma" to globalEffectRateEma,
            "globalCalibrationErrorEma" to globalCalibrationErrorEma,
            "recordCount" to ringCount,
            "byClass" to activeClasses
        )
    }

    /** Resets all calibration state and clears the record ring. */
    @Synchronized
    fun reset() {
        for (i in 0 until ACTION_COUNT) {
            autonomousConfirmed[i] = 0L
            autonomousFailed[i] = 0L
            userAssisted[i] = 0L
            untrustedDropped[i] = 0L
            arrivalConfirmed[i] = 0L
            arrivalFailed[i] = 0L
            effectRateEma[i] = PRIOR_EFFECT_RATE
            perceptionConfEma[i] = PRIOR_EFFECT_RATE
            calibrationErrorEma[i] = 0f
            effectLatencyEmaMs[i] = 0f
            dispatchLatencyEmaMs[i] = 0f
            confidenceScaleArr[i] = 1.0f
            durationOffsetMsArr[i] = 0f
            prevConfidenceScale[i] = 1.0f
            prevDurationOffsetMs[i] = 0f
            prevEffectRateEma[i] = PRIOR_EFFECT_RATE
            hasRollback[i] = false
        }
        globalAutonomousSamples = 0L
        globalEffectRateEma = PRIOR_EFFECT_RATE
        globalCalibrationErrorEma = 0f
        recordRing.fill(null)
        ringCursor = 0
        ringCount = 0
    }
}
