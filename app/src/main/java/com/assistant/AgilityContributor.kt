package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import com.assistant.vision.CameraProfile
import kotlin.math.cos
import kotlin.math.sin

/**
 * V5 Agility Contributor — wired directly to v394's V5 `native_agility_physics.c`,
 * `AgilityObservation` (carrier velocity heading + cursor recovery + live capture dims),
 * and `AgilityBurstLatch` (hysteresis shield -> burst exit transition).
 *
 * Produces tight, carrier-relative close-control shielding and burst-evade micro-deflections
 * when the user has the ball (`hasBall == true`) under incoming defender pressure.
 * Resolution-invariant scaling keeps identical pitch-distance thresholds across 0.25x,
 * 0.30x, and 0.40x capture scales on 4 GB Redmi 15C hardware.
 */
object AgilityContributor : GameplayContributor {
    override val engineName = "Agility"
    override val capabilities = setOf(EngineCapability.MOVEMENT, EngineCapability.SUPPORT)

    // Reference calibration at 640px capture width (scaled dynamically to live captureWidth).
    private const val REFERENCE_CAPTURE_WIDTH = 640f
    private const val BASE_NEAR_UNITS = 100.0f
    private const val BASE_PROX_UNITS = 220.0f
    private const val BASE_SOFT_UNITS = 500.0f
    private const val BASE_FAR_UNITS = 1200.0f

    private const val SHIELD_BASE = 4.0f
    private const val SHIELD_PROX = 6.0f
    private const val SHIELD_SPEED = 3.0f
    private const val SHIELD_CONF = 2.0f
    private const val DURATION_BASE = 45.0f
    private const val CONF_FLOOR = 0.3f
    private const val DIST_GUARD = 0.5f

    // Matches V5 native_agility_physics.c fallback (3 frames @ 30 fps = 0.10s).
    const val LEAD_TIME_SEC = 0.10f
    const val AGGRESSION_FACTOR = 1.35f

    // Zero-allocation 10-float JNI output buffer (single-threaded inside @Synchronized onFrame).
    // [0]=stabilityBoost, [1]=controlRetentionBoost, [2]=turnAssist, [3]=shieldAngle,
    // [4]=shieldDuration, [5]=shieldActive, [6]=escapeAngle, [7]=burstIntensity,
    // [8]=threatLevel, [9]=predictedDist
    private val nativeAgilityOut = FloatArray(10)

    private val burstLatch = AgilityBurstLatch()

    // Test seam so JVM unit tests can exercise V5 shielding + burst latch without libsplendor_native.so.
    internal var nativeComputeOverride: ((
        observed: AgilityObservation,
        nearUnits: Float,
        proxUnits: Float,
        softUnits: Float,
        farUnits: Float,
        out: FloatArray
    ) -> Boolean)? = null

    override fun reset() {
        burstLatch.reset()
        nativeAgilityOut.fill(0f)
    }

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val observed = observeAgility(frame) ?: run {
            burstLatch.reset()
            return null
        }

        val capW = if (world.captureWidth > 0f) world.captureWidth else if (observed.captureWidth > 0f) observed.captureWidth else CameraProfile.captureWidthOrFallback()
        val capH = if (world.captureHeight > 0f) world.captureHeight else if (observed.captureHeight > 0f) observed.captureHeight else CameraProfile.captureHeightOrFallback()
        val unitScale = (capW / REFERENCE_CAPTURE_WIDTH).coerceIn(0.45f, 2.5f)
        val nearUnits = BASE_NEAR_UNITS * unitScale
        val proxUnits = BASE_PROX_UNITS * unitScale
        val softUnits = BASE_SOFT_UNITS * unitScale
        val farUnits = BASE_FAR_UNITS * unitScale

        val ballX = observed.x
        val ballY = observed.y

        val override = nativeComputeOverride
        val success = if (override != null) {
            override(observed, nearUnits, proxUnits, softUnits, farUnits, nativeAgilityOut)
        } else {
            NativeBridge.nativeComputeAgilityPhysics(
                observed.speed, observed.distance, observed.headingDegrees, observed.confidence, observed.turnIntensity,
                ballX, ballY, observed.opponentX, observed.opponentY,
                observed.oppVelocityXPerSecond, observed.oppVelocityYPerSecond,
                LEAD_TIME_SEC, AGGRESSION_FACTOR,
                nativeAgilityOut,
                nearUnits, proxUnits, softUnits, farUnits,
                observed.referenceSpeed, SHIELD_BASE, SHIELD_PROX, SHIELD_SPEED, SHIELD_CONF,
                DURATION_BASE, CONF_FLOOR, DIST_GUARD
            )
        }

        if (!success || nativeAgilityOut[5] < 0.1f) {
            burstLatch.reset()
            return null
        }

        val stabilityBoost = nativeAgilityOut[0]
        val controlRetentionBoost = nativeAgilityOut[1]
        val turnAssist = nativeAgilityOut[2].coerceIn(0f, 1f)
        val shieldDuration = nativeAgilityOut[4]
        val threatLevel = nativeAgilityOut[8].coerceIn(0f, 1f)
        val predictedDist = nativeAgilityOut[9]

        val latched = burstLatch.update(nativeAgilityOut[7])
        val bursting = latched && observed.closingSpeed > 0f
        val angleDegrees = if (bursting) nativeAgilityOut[6] else nativeAgilityOut[3]
        val angleRad = Math.toRadians(angleDegrees.toDouble())
        val pushDist = (75.0f + turnAssist * 45.0f) * unitScale
        val calculatedTargetX = (ballX + cos(angleRad) * pushDist).toFloat().coerceIn(0f, capW)
        val calculatedTargetY = (ballY + sin(angleRad) * pushDist).toFloat().coerceIn(0f, capH)

        val rawAuth = (stabilityBoost / 15.0f) * (0.75f + 0.25f * threatLevel)
        val authority = if (bursting) rawAuth.coerceIn(0.45f, 0.95f) else rawAuth.coerceIn(0.1f, 0.76f)
        val confidence = controlRetentionBoost.coerceIn(0.1f, 1f)
        val durationHintMs = if (bursting) {
            (72L + (threatLevel * 18f).toLong()).coerceIn(72L, 90L)
        } else {
            (64L + (turnAssist * 14f).toLong()).coerceIn(64L, 78L)
        }

        if (bursting && !burstLatch.wasLatchedBeforeUpdate) {
            com.assistant.diagnostic.RuntimeLogger.log(
                "Agility V5 BURST exit threat=$threatLevel predictedDist=$predictedDist escapeAngle=$angleDegrees",
                "Agility"
            )
        }

        val actionClass = if (bursting) ActionClass.EVADE else ActionClass.MOVE
        val intentType = if (bursting) com.assistant.runtime.ActionIntentType.PROTECT_BALL else com.assistant.runtime.ActionIntentType.DRIBBLE
        return com.assistant.runtime.ActionIntent(
            intent = intentType,
            actionClass = actionClass,
            sourceEngine = engineName,
            confidence = confidence,
            urgency = authority,
            authority = authority,
            targetX = calculatedTargetX,
            targetY = calculatedTargetY,
            durationHintMs = durationHintMs,
            aimOriginX = observed.x,
            aimOriginY = observed.y,
            aimEntityId = observed.carrierId,
            actionPhase = world.controlledPlayer?.actionPhase ?: com.assistant.runtime.ActionPhase.UNKNOWN,
            expectedEffect = if (bursting) "agility-burst-evade" else "agility-shield-dribble"
        ).toContribution()
    }
}
