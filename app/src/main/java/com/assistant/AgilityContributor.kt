package com.assistant

import com.assistant.execution.DispatchBounds
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import java.util.Locale
import kotlin.math.*

// No58 -> V5 (30 fps Lead Upgrade): AgilityContributor is registered
// (AppContributorRegistration, 65 contributors) and reached through
// GameplayEngineRegistry.collect(), which is called once per assembled frame by
// RuntimeDecisionLoop.onFrame() on the OverlayService capture coroutine. It does
// NOT override fastGate so a possession flip (hasBall true -> false) resets the
// burst latch and logs the transition immediately instead of carrying a stale
// latch into the next possession; subsequent off-ball frames short-circuit in O(1).
//
// V5 LIVE-EFFECT + DELAY FIXES:
// 1. Two-tier ConAI action class: emits ActionClass.EVADE under real pressing /
//    closing threat (threatLevel >= EVADE_THREAT_THRESHOLD or bursting) and
//    ActionClass.MOVE for calm ambient shielding. Previously emitting MOVE on
//    every frame let ConAIEngine's hasBall tactical override (authority >= 0.30)
//    unconditionally discard Agility whenever EvadeContributor / PassingContributor
//    was active, AND forced RuntimeDecisionLoop's 45 deg/frame settled slew clamp
//    instead of EVADE's 90 deg/frame urgent clamp (2x faster stick turn at 30 fps).
// 2. Capture-calibrated 640x288 geometry + realistic sprint velocity ceiling
//    (referenceSpeed * 0.35 ≈ 245.6 px/s vs old 701.8 px/s diagonal) and 30 fps
//    lead time (0.10 s = 3 frames on top of FrameAssembler's 50-100 ms lead).
// 3. Real velocity heading into C kinematics (observed.headingDegrees when moving)
//    so playerVx/playerVy never invert along a rearward pass target.
// 4. Sets targetEntityId = observed.carrierId alongside aimEntityId = observed.carrierId
//    so RuntimeDecisionLoop's AimMotion computes relativeV = 0 instead of subtracting
//    carrierVelocity * dt and twisting/reversing Agility's direction at bus consume.
// 5. Real analog deflection: pushDist scales within stickCeiling (58%..92% via
//    turnAssist during tight shielding; 115% full-stick on burst exit) instead of
//    always saturating at 75..120 px >> 23 px ceiling (turnAssist now visibly acts).
// 6. 30 fps tick-aligned durations: crisp 28..38 ms (~1 tick) burst flick so the
//    accessibility dispatch latch releases before the next 30 fps frame, and
//    40..66 ms (~1.2..2 ticks) shield hold (never clipped at RDL's 85 ms ceiling).
// 7. User-intent alignment (avoids dot < 0 idle-intent-opposed drops in RDL) and
//    touchline-safe vector redirection (avoids distance < 2 px chooseNull drops).
// 8. Permissive non-silent diagnostics + real reset() override.
object AgilityContributor : GameplayContributor {
    override val engineName = "Agility"
    override val capabilities = setOf(EngineCapability.MOVEMENT, EngineCapability.SUPPORT)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "Agility",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 3f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.hasBall || lastShieldActive || burstLatch.isLatched

    // Caller-supplied native model configuration (SPLENDOR_AGILITY_UNITS_V5).
    // Calibrated to the live 640x288 / 288x640 capture geometry (minDim = 288 px,
    // scale = 0.4 of 1600x720) — aligned with DribbleEngine tackle radius (23 px),
    // MagneticFeet PRESS band (45 px), and AutoEvade press radius (24..34 px).
    // Public: single Kotlin source of truth — ActiveGestureController reads these.
    // Keep LEAD_TIME_SEC (0.10f) and AGGRESSION_FACTOR (1.35f) in sync with the
    // sanitize_finite fallbacks in native_agility_physics.c.
    const val NEAR_UNITS = 48.0f
    const val PROX_UNITS = 110.0f
    const val SOFT_UNITS = 240.0f
    const val FAR_UNITS = 640.0f
    const val SHIELD_BASE = 4.0f
    const val SHIELD_PROX = 6.0f
    const val SHIELD_SPEED = 3.0f
    const val SHIELD_CONF = 2.0f
    const val DURATION_BASE = 45.0f
    const val CONF_FLOOR = 0.3f
    const val DIST_GUARD = 0.5f

    // V5 30 fps predictive-kinematics defaults.
    // FrameAssembler already projects every entity forward by frameAge + 50 ms
    // (65..100 ms); LEAD_TIME_SEC = 0.10 s (3 frames @ 30 fps = 33.33 ms/frame)
    // covers decision -> bus wakeup -> gesture start -> next game tick without
    // double-prediction crossover. Must match native_agility_physics.c fallback.
    const val LEAD_TIME_SEC = 0.10f
    const val AGGRESSION_FACTOR = 1.35f

    // Kinematic scaling anchors (used by AgilityContributor and ActiveGestureController).
    const val REFERENCE_MIN_DIM_PX = 288.0f
    const val SPRINT_VELOCITY_FRACTION = 0.35f

    // Two-tier ConAI harmony threshold: threat >= 0.35 or active burst elevates to
    // ActionClass.EVADE (competes in ConAI tactical pool & unlocks 90 deg/frame urgent slew).
    const val EVADE_THREAT_THRESHOLD = 0.35f

    // 30 fps tick-aligned gesture durations (1 eFootball tick @ 30 fps = 33.33 ms).
    const val BURST_MIN_DURATION_MS = 28L
    const val BURST_MAX_DURATION_MS = 38L
    const val SHIELD_MIN_DURATION_MS = 40L
    const val SHIELD_MAX_DURATION_MS = 66L

    // Diagnostic throttles (plain append-only .log via RuntimeLogger, never per-frame spam).
    private const val IDLE_LOG_THROTTLE_MS = 5_000L
    private const val SUMMARY_INTERVAL_CALLS = 300L

    // ZERO-ALLOCATION JNI BUFFER: 10 floats produced by native C ABI (V5, unchanged ABI)
    // [0]=stabilityBoost, [1]=controlRetentionBoost, [2]=turnAssist, [3]=shieldAngle,
    // [4]=shieldDuration, [5]=shieldActive, [6]=escapeAngle, [7]=burstIntensity,
    // [8]=threatLevel, [9]=predictedDist
    // Threading: shared because collect() runs inside @Synchronized RuntimeDecisionLoop.onFrame().
    private val nativeAgilityOut = FloatArray(10)

    private val burstLatch = AgilityBurstLatch()

    private var lastShieldActive: Boolean = false
    private var lastIdleReason: String = ""
    private var lastIdleLogMs: Long = 0L

    // Zero-allocation primitive telemetry counters for match-log proof.
    private var totalCalls: Long = 0L
    private var emittedCount: Long = 0L
    private var evadeCount: Long = 0L
    private var moveCount: Long = 0L
    private var burstCount: Long = 0L
    private var idleObserveCount: Long = 0L
    private var idleNativeCount: Long = 0L
    private var idleInactiveCount: Long = 0L
    private var idleNonFiniteCount: Long = 0L
    private var cursorFallbackCount: Long = 0L
    private var intentAlignedCount: Long = 0L
    private var boundaryGuidedCount: Long = 0L

    // Replaceable log sink (defaults to RuntimeLogger, overridable in JVM unit tests).
    internal var logSink: (message: String, tag: String) -> Unit = { message, tag ->
        try {
            com.assistant.diagnostic.RuntimeLogger.log(message, tag)
        } catch (_: Throwable) { }
    }

    /** Realistic sprint ceiling (px/s) for the given capture dimensions (~245.6 px/s at 640x288). */
    @JvmStatic
    fun sprintVelocityCeiling(captureWidth: Float, captureHeight: Float): Float {
        val diag = hypot(captureWidth.coerceAtLeast(1f), captureHeight.coerceAtLeast(1f))
        return (diag * SPRINT_VELOCITY_FRACTION).coerceAtLeast(1f)
    }

    private fun logShieldTransition(nowActive: Boolean, reason: String) {
        if (lastShieldActive == nowActive) return
        lastShieldActive = nowActive
        logSink(
            if (nowActive) "Agility ACTIVE ($reason)" else "Agility IDLE ($reason)",
            "Agility"
        )
    }

    private fun logIdleReasonThrottled(reasonKey: String, nowMs: Long, detail: String = "") {
        val reasonChanged = reasonKey != lastIdleReason
        if (!reasonChanged && nowMs - lastIdleLogMs < IDLE_LOG_THROTTLE_MS) return
        lastIdleReason = reasonKey
        lastIdleLogMs = nowMs
        val suffix = if (detail.isEmpty()) "" else " $detail"
        logSink(
            "Agility CANNOT_ACT reason=$reasonKey$suffix calls=$totalCalls emitted=$emittedCount " +
                "idleObs=$idleObserveCount idleNative=$idleNativeCount idleFar=$idleInactiveCount",
            "Agility"
        )
    }

    private fun maybeLogSummary(frameAgeMs: Long) {
        if (totalCalls % SUMMARY_INTERVAL_CALLS != 0L) return
        logSink(
            "Agility EXEC_SUMMARY calls=$totalCalls emitted=$emittedCount evade=$evadeCount " +
                "move=$moveCount bursts=$burstCount idleObs=$idleObserveCount " +
                "idleNative=$idleNativeCount idleFar=$idleInactiveCount nonFinite=$idleNonFiniteCount " +
                "cursorFb=$cursorFallbackCount intentAlign=$intentAlignedCount edgeGuide=$boundaryGuidedCount " +
                "frameAgeMs=$frameAgeMs",
            "Agility"
        )
    }

    private fun computeFrameAgeMs(frame: RuntimeFrame): Long {
        if (frame.capturedAtNanos <= 0L) return -1L
        val delta = System.nanoTime() - frame.capturedAtNanos
        return if (delta in 0L..60_000_000_000L) delta / 1_000_000L else -1L
    }

    override fun reset() {
        burstLatch.reset()
        nativeAgilityOut.fill(0f)
        lastShieldActive = false
        lastIdleReason = ""
        lastIdleLogMs = 0L
        totalCalls = 0L
        emittedCount = 0L
        evadeCount = 0L
        moveCount = 0L
        burstCount = 0L
        idleObserveCount = 0L
        idleNativeCount = 0L
        idleInactiveCount = 0L
        idleNonFiniteCount = 0L
        cursorFallbackCount = 0L
        intentAlignedCount = 0L
        boundaryGuidedCount = 0L
    }

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // Fast O(1) off-ball exit: resets any active shield/latch on the first off-ball frame
        // so stale burst state never leaks across possessions, then costs <5 ns thereafter.
        if (!frame.hasBall) {
            if (lastShieldActive || burstLatch.isLatched) {
                logShieldTransition(false, "no-possession")
                burstLatch.reset()
            }
            return null
        }

        totalCalls++
        val frameAgeMs = computeFrameAgeMs(frame)
        val observed = observeAgility(frame)
        if (observed == null) {
            idleObserveCount++
            val reason = explainAgilityObservationMiss(frame)
            logShieldTransition(false, reason)
            logIdleReasonThrottled(reason, System.currentTimeMillis())
            burstLatch.reset()
            maybeLogSummary(frameAgeMs)
            return null
        }
        if (observed.usedCursorFallback) cursorFallbackCount++

        val captureW = if (observed.captureWidth > 0f) observed.captureWidth else CameraProfile.captureWidthOrFallback()
        val captureH = if (observed.captureHeight > 0f) observed.captureHeight else CameraProfile.captureHeightOrFallback()
        val minDim = minOf(captureW, captureH).coerceAtLeast(1f)
        val geomScale = (minDim / REFERENCE_MIN_DIM_PX).coerceIn(0.5f, 4.0f)
        val sprintCeiling = sprintVelocityCeiling(captureW, captureH)

        // Feed real carrier velocity heading when moving so C reconstructs true (playerVx, playerVy);
        // when stationary, bias escape side toward user's live joystick direction (if any), else desired.
        val kinematicsAngleDeg = when {
            observed.speed > 1f -> observed.headingDegrees
            frame.userIntentDirection != null &&
                frame.userIntentDirection!!.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
                frame.userIntentDirection!!.dirX.isFinite() && frame.userIntentDirection!!.dirY.isFinite() ->
                Math.toDegrees(
                    atan2(
                        frame.userIntentDirection!!.dirY.toDouble(),
                        frame.userIntentDirection!!.dirX.toDouble()
                    )
                ).toFloat()
            else -> observed.directionDegrees
        }

        // F3: zero shared buffer before JNI call (cheap defense-in-depth).
        nativeAgilityOut.fill(0f)
        val success = com.assistant.NativeBridge.nativeComputeAgilityPhysics(
            observed.speed, observed.distance, kinematicsAngleDeg, observed.confidence, observed.turnIntensity,
            observed.x, observed.y, observed.opponentX, observed.opponentY,
            observed.oppVelocityXPerSecond, observed.oppVelocityYPerSecond,
            LEAD_TIME_SEC, AGGRESSION_FACTOR,
            nativeAgilityOut,
            NEAR_UNITS * geomScale, PROX_UNITS * geomScale, SOFT_UNITS * geomScale, FAR_UNITS * geomScale,
            sprintCeiling, SHIELD_BASE, SHIELD_PROX, SHIELD_SPEED, SHIELD_CONF,
            DURATION_BASE, CONF_FLOOR, DIST_GUARD
        )

        val result = buildContributionFromNative(frame, observed, nativeAgilityOut, success, frameAgeMs)
        maybeLogSummary(frameAgeMs)
        return result
    }

    /**
     * Pure-Kotlin post-JNI decision stage (called by [contribute] on every frame, and directly
     * testable in JVM unit tests without requiring the ARM64 .so library).
     */
    internal fun buildContributionFromNative(
        frame: RuntimeFrame,
        observed: AgilityObservation,
        nativeOut: FloatArray,
        nativeReady: Boolean,
        frameAgeMs: Long = computeFrameAgeMs(frame)
    ): EngineContribution? {
        if (!nativeReady || nativeOut.size < 10) {
            idleNativeCount++
            logShieldTransition(false, "native-not-ready")
            logIdleReasonThrottled("native-not-ready", System.currentTimeMillis())
            burstLatch.reset()
            return null
        }

        // F6 (defense-in-depth): scan every slot before gating so non-finite outputs never pass.
        for (i in 0 until 10) {
            if (!nativeOut[i].isFinite()) {
                idleNonFiniteCount++
                logShieldTransition(false, "native-non-finite")
                logIdleReasonThrottled("native-non-finite", System.currentTimeMillis())
                burstLatch.reset()
                return null
            }
        }

        if (nativeOut[5] < 0.1f) {
            idleInactiveCount++
            logShieldTransition(false, "shield-inactive")
            val nowMs = System.currentTimeMillis()
            if (lastIdleReason != "shield-inactive" || nowMs - lastIdleLogMs >= IDLE_LOG_THROTTLE_MS) {
                logIdleReasonThrottled(
                    "shield-inactive",
                    nowMs,
                    "dist=${"%.0f".format(Locale.US, observed.distance)} closing=${"%.0f".format(Locale.US, observed.closingSpeed)}"
                )
            }
            burstLatch.reset()
            return null
        }

        val stabilityBoost = nativeOut[0]
        val controlRetentionBoost = nativeOut[1]
        val turnAssist = nativeOut[2].coerceIn(0f, 1f)
        val shieldAngleDeg = nativeOut[3]
        val shieldDurationRaw = nativeOut[4]
        val escapeAngleDeg = nativeOut[6]
        val burstIntensity = nativeOut[7].coerceIn(0f, 1f)
        val threatLevel = nativeOut[8].coerceIn(0f, 1f)
        val predictedDist = nativeOut[9]

        // Burst hysteresis latch (30 fps max-hold cap inside [BURST_OFF, BURST_ON]):
        // closingSpeed > 0f keeps burst gated on an actively closing defender.
        val latched = burstLatch.update(burstIntensity)
        val bursting = latched && observed.closingSpeed > 0f
        val urgentEvade = bursting || threatLevel >= EVADE_THREAT_THRESHOLD
        val actionClass = if (urgentEvade) ActionClass.EVADE else ActionClass.MOVE

        var chosenAngleDeg = if (bursting) escapeAngleDeg else shieldAngleDeg

        // User-intent harmony: RuntimeDecisionLoop drops any slot-0 request whose direction
        // opposes frame.userIntentDirection (dot < 0 -> idle-intent-opposed). When the user
        // is actively steering, redirect an opposing shield angle onto the non-opposing
        // tangential escape vector so Agility protects the ball WITH the user's stick instead
        // of being silently discarded downstream.
        val userDir = frame.userIntentDirection
        if (userDir != null &&
            userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
            userDir.dirX.isFinite() && userDir.dirY.isFinite()
        ) {
            val candRad = Math.toRadians(chosenAngleDeg.toDouble())
            val candDot = cos(candRad).toFloat() * userDir.dirX + sin(candRad).toFloat() * userDir.dirY
            if (candDot < 0f) {
                val escRad = Math.toRadians(escapeAngleDeg.toDouble())
                val escDot = cos(escRad).toFloat() * userDir.dirX + sin(escRad).toFloat() * userDir.dirY
                if (escDot >= 0f) {
                    chosenAngleDeg = escapeAngleDeg
                    intentAlignedCount++
                } else {
                    // Pick the +-85 deg defender tangent that does not oppose the user's stick.
                    val defDeg = (shieldAngleDeg + 180f) % 360f
                    val tangA = (defDeg + 85f) % 360f
                    val tangB = (defDeg + 275f) % 360f
                    val radA = Math.toRadians(tangA.toDouble())
                    val radB = Math.toRadians(tangB.toDouble())
                    val dotA = cos(radA).toFloat() * userDir.dirX + sin(radA).toFloat() * userDir.dirY
                    val dotB = cos(radB).toFloat() * userDir.dirX + sin(radB).toFloat() * userDir.dirY
                    if (dotA >= dotB && dotA >= 0f) {
                        chosenAngleDeg = tangA
                        intentAlignedCount++
                    } else if (dotB >= 0f) {
                        chosenAngleDeg = tangB
                        intentAlignedCount++
                    }
                }
            }
        }

        val captureW = if (observed.captureWidth > 0f) observed.captureWidth else CameraProfile.captureWidthOrFallback()
        val captureH = if (observed.captureHeight > 0f) observed.captureHeight else CameraProfile.captureHeightOrFallback()
        val stickCeiling = DispatchBounds.maxDragPx ?: (minOf(captureW, captureH) * 0.08f)

        // Analog deflection calibration:
        // - Shielding: 58%..92% of stickCeiling modulated by turnAssist (visibly reaches the
        //   virtual stick instead of saturating past ceiling on every frame).
        // - Burst exit: 115% of stickCeiling (saturates to full stick for explosive separation).
        val pushDist = if (bursting) {
            (stickCeiling * 1.15f).coerceAtLeast(8f)
        } else {
            (stickCeiling * (0.58f + 0.34f * turnAssist)).coerceAtLeast(8f)
        }

        val angleRad = Math.toRadians(chosenAngleDeg.toDouble())
        var dirX = cos(angleRad).toFloat()
        var dirY = sin(angleRad).toFloat()

        // Touchline-safe target projection: avoid collapsing distance to <2 px (RDL chooseNull)
        // or steering directly over a pitch edge when carrier is pinned near a boundary.
        var targetX = (observed.x + dirX * pushDist).coerceIn(0f, captureW)
        var targetY = (observed.y + dirY * pushDist).coerceIn(0f, captureH)
        val clampedDist = hypot(targetX - observed.x, targetY - observed.y)
        if (clampedDist < pushDist * 0.5f) {
            val edgeMargin = pushDist * 0.5f
            if ((observed.x <= edgeMargin && dirX < 0f) || (observed.x >= captureW - edgeMargin && dirX > 0f)) {
                dirX = if (observed.x <= edgeMargin) 0.25f else -0.25f
                if (abs(dirY) < 0.1f) {
                    dirY = if (observed.y < captureH * 0.5f) 1f else -1f
                }
            }
            if ((observed.y <= edgeMargin && dirY < 0f) || (observed.y >= captureH - edgeMargin && dirY > 0f)) {
                dirY = if (observed.y <= edgeMargin) 0.25f else -0.25f
                if (abs(dirX) < 0.1f) {
                    dirX = if (observed.x < captureW * 0.5f) 1f else -1f
                }
            }
            val norm = hypot(dirX, dirY)
            if (norm > 0.001f) {
                dirX /= norm
                dirY /= norm
                targetX = (observed.x + dirX * pushDist).coerceIn(0f, captureW)
                targetY = (observed.y + dirY * pushDist).coerceIn(0f, captureH)
                boundaryGuidedCount++
            }
        }

        // Authority & confidence scaling (ConAI harmony):
        // - Burst exit (EVADE): 0.78..0.95 -> takes clear lead on imminent closing tackles.
        // - Threat shield (EVADE): 0.48..0.88 -> beats blind EvadeContributor (~0.45) while
        //   yielding to high-authority open SHOT/PASS (0.85..0.95) under moderate pressure.
        // - Calm ambient shield (MOVE): 0.18..0.52 -> yields to tactical actions and hot
        //   MagneticFeet first-touch traps (0.75..0.99).
        val baseAuth = (stabilityBoost / 15.0f).coerceIn(0.1f, 1.0f)
        val authority = when {
            bursting -> (0.78f + 0.17f * maxOf(threatLevel, burstIntensity)).coerceIn(0.78f, 0.95f)
            urgentEvade -> (baseAuth * (0.55f + 0.40f * threatLevel)).coerceIn(0.48f, 0.88f)
            else -> (baseAuth * (0.35f + 0.30f * threatLevel)).coerceIn(0.18f, 0.52f)
        }.coerceIn(0.1f, 0.95f)

        val confidence = maxOf(controlRetentionBoost, observed.confidence * 0.85f).coerceIn(0.1f, 1.0f)

        // 30 fps tick-aligned durations (1 game tick = 33.33 ms):
        // - Burst: crisp 28..38 ms (~1 tick) so accessibility latch clears before next frame.
        // - Shield: 40..66 ms (~1.2..2.0 ticks) mapped monotonically from C shieldDuration [45..160].
        val durationHintMs = if (bursting) {
            (BURST_MAX_DURATION_MS - (burstIntensity * (BURST_MAX_DURATION_MS - BURST_MIN_DURATION_MS)).toLong())
                .coerceIn(BURST_MIN_DURATION_MS, BURST_MAX_DURATION_MS)
        } else {
            val durFrac = ((shieldDurationRaw - 45f) / 115f).coerceIn(0f, 1f)
            (SHIELD_MIN_DURATION_MS + (durFrac * (SHIELD_MAX_DURATION_MS - SHIELD_MIN_DURATION_MS)).toLong())
                .coerceIn(SHIELD_MIN_DURATION_MS, SHIELD_MAX_DURATION_MS)
        }

        lastIdleReason = ""
        emittedCount++
        if (actionClass == ActionClass.EVADE) evadeCount++ else moveCount++

        if (!lastShieldActive) {
            logShieldTransition(
                true,
                "action=$actionClass threat=${"%.2f".format(Locale.US, threatLevel)} " +
                    "predDist=${"%.1f".format(Locale.US, predictedDist)} closing=${"%.0f".format(Locale.US, observed.closingSpeed)} " +
                    "dur=${durationHintMs}ms push=${"%.1f".format(Locale.US, pushDist)}px ageMs=$frameAgeMs"
            )
        }

        if (bursting && !burstLatch.wasLatchedBeforeUpdate) {
            burstCount++
            logSink(
                "Agility BURST exit action=$actionClass threat=${"%.2f".format(Locale.US, threatLevel)} " +
                    "burst=${"%.2f".format(Locale.US, burstIntensity)} predDist=${"%.1f".format(Locale.US, predictedDist)} " +
                    "closing=${"%.0f".format(Locale.US, observed.closingSpeed)} escapeAngle=${"%.1f".format(Locale.US, chosenAngleDeg)} " +
                    "dur=${durationHintMs}ms push=${"%.1f".format(Locale.US, pushDist)}px ageMs=$frameAgeMs",
                "Agility"
            )
        }

        // targetEntityId = observed.carrierId (same carrier-relative convention as
        // TransitionContributor): makes RuntimeDecisionLoop's AimMotion compute
        // relativeVx = carrierVx - carrierVx = 0 instead of subtracting carrierVelocity * dt
        // and bending/reversing Agility's shield/escape direction at bus consume time.
        return EngineContribution(
            engine = engineName,
            actionClass = actionClass,
            targetX = targetX,
            targetY = targetY,
            authority = authority,
            confidence = confidence,
            durationHintMs = durationHintMs,
            aimOriginX = observed.x,
            aimOriginY = observed.y,
            aimEntityId = observed.carrierId,
            targetEntityId = observed.carrierId
        )
    }
}
