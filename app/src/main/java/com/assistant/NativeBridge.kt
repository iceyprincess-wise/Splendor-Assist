package com.assistant
import java.nio.ByteBuffer

import com.assistant.diagnostic.RuntimeLogger
import java.util.concurrent.atomic.AtomicBoolean

object NativeBridge {
    private const val LIBRARY = "splendor_native"
    private val nativeReady = AtomicBoolean(false)
    
    @Volatile
    private var nativeFailure = ""
    
    @Volatile
    private var failureLogged = false

    // SPLENDOR_V25_NATIVE_TRUTH_BEGIN
    @Volatile
    var nativeLoaded: Boolean = false
        private set

    @Volatile
    var nativePreprocessAvailable: Boolean = true
        private set

    @Volatile
    var nativeAuthorityAvailable: Boolean = true
        private set

    @Volatile
    private var nativeLastError: String? = null

    @Volatile
    private var nativePreprocessProofLogged: Boolean = false

    @Volatile
    private var nativeTruthLogged: Boolean = false

    @JvmStatic
    fun markNativeLoaded() {
        nativeLoaded = true
    }

    @JvmStatic
    fun markNativePreprocessUnavailable(t: Throwable? = null) {
        nativePreprocessAvailable = false
        nativeLoaded = false
        nativeLastError = t?.toString()
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "PREPROCESS_NATIVE_UNAVAILABLE " + (t?.toString() ?: "unknown"),
                "NATIVE_VISION"
            )
        } catch (e: Throwable) {
            android.util.Log.w("NativeBridge", "RuntimeLogger failed", e)
        }
    }

    @JvmStatic
    fun markNativeAuthorityUnavailable(t: Throwable? = null) {
        nativeAuthorityAvailable = false
        nativeLoaded = false
        nativeLastError = t?.toString()
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "AUTHORITY_NATIVE_UNAVAILABLE " + (t?.toString() ?: "unknown"),
                "NATIVE_ARBITRATION"
            )
        } catch (e: Throwable) {
            android.util.Log.w("NativeBridge", "RuntimeLogger failed", e)
        }
    }

    @JvmStatic
    fun logNativePreprocessProofOnce() {
        if (!nativePreprocessProofLogged) {
            nativePreprocessProofLogged = true
            try {
                com.assistant.diagnostic.RuntimeLogger.log("NATIVE_VISION_PREPROCESS_ACTIVE", "NATIVE_VISION")
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic
    fun nativeTruthSnapshot(): String {
        return "nativeLoaded=" + nativeLoaded +
            " preprocessAvailable=" + nativePreprocessAvailable +
            " authorityAvailable=" + nativeAuthorityAvailable +
            " lastError=" + (nativeLastError ?: "none") +
            " camera=" + com.assistant.vision.CameraProfile.diagnostics()
    }

    @JvmStatic
    fun logNativeTruthOnce() {
        if (!nativeTruthLogged) {
            nativeTruthLogged = true
            try {
                com.assistant.diagnostic.RuntimeLogger.log("NATIVE_TRUTH " + nativeTruthSnapshot(), "NATIVE_TRUTH")
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic
    external fun nativePreprocessFrame(
        src: ByteBuffer,
        dst: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        inputSize: Int,
        cameraProfileId: Int
    ): Int

    @JvmStatic
    external fun nativeAuthorityArbitrate(
        mode: Int,
        passX: Float,
        passY: Float,
        crossX: Float,
        crossY: Float,
        predictiveX: Float,
        predictiveY: Float,
        receiver: Float,
        forward: Float,
        recovery: Float,
        shot: Float,
        stability: Float
    ): Long

    @JvmStatic
    external fun nativeBallRetentionShieldCompute(
        hasBall: Boolean,
        trusted: Boolean,
        confidence: Float,
        ballX: Float,
        ballY: Float,
        viableLaneCount: Int,
        passTargetX: Float,
        passTargetY: Float,
        zonesLeftTheirs: Int,
        zonesMidTheirs: Int,
        zonesRightTheirs: Int,
        defenderDensity: Float,
        laneCount: Int,
        frameWidth: Float,
        frameHeight: Float,
        resultBuffer: FloatArray
    )

    @JvmStatic
    external fun nativeInstantInterceptCompute(
        hasBall: Boolean,
        trusted: Boolean,
        confidence: Float,
        ownerHasOwner: Boolean,
        ownerX: Float,
        ownerY: Float,
        ownerVx: Float,
        ownerVy: Float,
        ownerIsUserTeam: Boolean,
        ballX: Float,
        ballY: Float,
        // No68-I-D20: real capture dimensions (was guessed in C from the
        // coordinate magnitude). Kotlin and C parameter order must match.
        screenWidth: Float,
        screenHeight: Float,
        resultBuffer: FloatArray
    )

    @JvmStatic
    external fun nativeExtractBlobs(
        byteBuffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        threshold: Float,
        outputBlobs: IntArray
    ): Int

    // #122 (gap 8, first native piece): the goal reader's postlike mask
    // (PostPairReader step 1) in native C/NEON — one call per frame,
    // never per-pixel. Returns the postlike count (>= 0) or a negative
    // error code; on any negative code or throw the Kotlin scan runs
    // instead (fail-open). The mask is written into `out` in place.
    // NOT in the RegisterNatives table (name lookup, like 21 of 24
    // methods) — a signature mistake here must never fail the whole
    // library load (the no58 lesson).
    @JvmStatic
    external fun nativePostMask(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        out: BooleanArray
    ): Int

    // Full zero-alloc native PostPairReader (steps 1..3 in one JNI call).
    // Returns 1 if a post pair was found (16 floats written into outResult),
    // 0 if no pair qualified, or a negative error code (triggers Kotlin fallback).
    @JvmStatic
    external fun nativePostPairRead(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        outResult: FloatArray
    ): Int

    // Native C/NEON frame deduplication with packed capture-space self-mask
    // ignore rectangles [left, top, right, bottom]. Returns 1 if identical,
    // 0 if differing, or <0 on error (triggers Kotlin CaptureContent fallback).
    @JvmStatic
    external fun nativeFrameSame(
        bufA: java.nio.ByteBuffer,
        bufB: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        ignoreRects: IntArray?,
        rectCount: Int
    ): Int

    // #127 (gap 8, second native piece): the ring reader's scan
    // (ControlledRingReader.read step 1) in native C/NEON — one call
    // per frame, never per-pixel. Fills the per-row arrays in place
    // (min/max x, cyan/pale counts, counting flags) and returns the
    // counting-row count (>= 0) or a negative error code; on any
    // negative code or throw the Kotlin scan runs instead (fail-open).
    // NOT in the RegisterNatives table (name lookup, like 23 of 26
    // methods) — a signature mistake here must never fail the whole
    // library load (the no58 lesson).
    @JvmStatic
    external fun nativeRingScan(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rowMinX: IntArray,
        rowMaxX: IntArray,
        rowCyan: IntArray,
        rowPale: IntArray,
        rowCounting: BooleanArray
    ): Int

    // Phase 2 (detection stack #3, native_shot_scan): the full-res
    // zero-alloc gauge-pixel scan. C owns only the loop; the gaugeModel
    // (7 floats per rule: rLo, rHi, gLo, gHi, bLo, bHi, score) and the
    // score->threat decision live in AdaptiveGaugeClassifier (Kotlin).
    // buffer is already delimited to the ROI — w/h describe the ROI, and
    // out[1]/out[2] are ROI-relative. Returns pixels sampled (>= 0) or a
    // negative error code; out layout is documented in native_shot_scan.c.
    @JvmStatic
    external fun nativeShotScan(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        gaugeModel: FloatArray,
        scanStride: Int,
        out: FloatArray
    ): Int

    // NATIVE-CRASH-LOGGER (Dec 10 crash round): points the in-process
    // signal handler (native_crash_logger.c) at the app filesDir path as
    // the preferred crash-record location. JNI export lives in
    // native_crash_logger.c (name lookup, not RegisterNatives). Called
    // once from App.onCreate, guarded — a missing symbol on an old .so
    // throws UnsatisfiedLinkError, caught there, never blocking boot.
    @JvmStatic
    external fun nativeSetCrashLogPath(path: String)

    // SPLENDOR_V25_NATIVE_TRUTH_END
init {
        try {
            System.loadLibrary(LIBRARY)
            nativeReady.set(true)
            markNativeLoaded()
            RuntimeLogger.log("splendor_native loaded; explicit JNI registration available.", "NativeBridge")
        } catch (e: Throwable) {
            nativeLoaded = false
            nativePreprocessAvailable = false
            nativeAuthorityAvailable = false
            nativeLastError = e.toString()
            nativeFailure = e.message ?: "Unknown load error"
            nativeReady.set(false)
            android.util.Log.e("NativeBridge", "CRITICAL: Failed to load $LIBRARY", e)
        }
    }

    @JvmStatic
    fun isNativeReady(): Boolean = nativeReady.get()

    private fun logFailureOnce() {
        if (!failureLogged) {
            failureLogged = true
            RuntimeLogger.log("Native library unavailable - $nativeFailure", "NativeBridge")
        }
    }

    @JvmStatic
    fun nativeKickingPosture(
        carrierX: Float, carrierY: Float,
        carrierVx: Float, carrierVy: Float,
        targetX: Float, targetY: Float,
        pitchWidth: Float, pitchHeight: Float,
        outBuffer: FloatArray
    ): Boolean {
        if (!nativeReady.get()) {
            logFailureOnce()
            return false
        }
        nativeKickingPostureImpl(
            carrierX, carrierY, carrierVx, carrierVy,
            targetX, targetY, pitchWidth, pitchHeight, outBuffer
        )
        return true
    }

    @JvmStatic
    fun nativeAgilityPhysics(
        playerVelocity: Float, opponentDistance: Float,
        movementAngleDegrees: Float, possessionConfidence: Float,
        turnIntensity: Float, playerX: Float, playerY: Float,
        oppX: Float, oppY: Float, oppVx: Float, oppVy: Float,
        leadTimeSec: Float, aggressionFactor: Float, outBuffer: FloatArray,
        nearUnits: Float, proxUnits: Float, softUnits: Float, farUnits: Float,
        maxVelocity: Float, shieldBase: Float, shieldProx: Float,
        shieldSpeed: Float, shieldConf: Float, durationBase: Float,
        confFloor: Float, distGuard: Float
    ): Boolean {
        if (!nativeReady.get()) {
            logFailureOnce()
            return false
        }
        nativeAgilityPhysicsImpl(
            playerVelocity, opponentDistance, movementAngleDegrees, possessionConfidence,
            turnIntensity, playerX, playerY, oppX, oppY, oppVx, oppVy,
            leadTimeSec, aggressionFactor, outBuffer,
            nearUnits, proxUnits, softUnits, farUnits,
            maxVelocity, shieldBase, shieldProx, shieldSpeed,
            shieldConf, durationBase, confFloor, distGuard
        )
        return true
    }

    @JvmStatic
    private external fun nativeKickingPostureImpl(
        carrierX: Float, carrierY: Float,
        carrierVx: Float, carrierVy: Float,
        targetX: Float, targetY: Float,
        pitchWidth: Float, pitchHeight: Float,
        outBuffer: FloatArray
    )

    @JvmStatic
    private external fun nativeAgilityPhysicsImpl(
        playerVelocity: Float, opponentDistance: Float,
        movementAngleDegrees: Float, possessionConfidence: Float,
        turnIntensity: Float, playerX: Float, playerY: Float,
        oppX: Float, oppY: Float, oppVx: Float, oppVy: Float,
        leadTimeSec: Float, aggressionFactor: Float, outBuffer: FloatArray,
        nearUnits: Float, proxUnits: Float, softUnits: Float, farUnits: Float,
        maxVelocity: Float, shieldBase: Float, shieldProx: Float,
        shieldSpeed: Float, shieldConf: Float, durationBase: Float,
        confFloor: Float, distGuard: Float
    )





    @JvmStatic
    external fun nativeBuildUpPressCompute(
        hasBall: Boolean,
        trusted: Boolean,
        confidence: Float,
        ownerHasOwner: Boolean,
        ownerX: Float,
        ownerY: Float,
        ownerIsUserTeam: Boolean,
        ballX: Float,
        ballY: Float,
        // No68-I-D20: real capture dimensions (was hardcoded 1650x720 in C).
        // Kotlin and C parameter order must match.
        screenWidth: Float,
        screenHeight: Float,
        resultBuffer: FloatArray
    )


    // --- V43: Final Critical Core Additions ---

    @JvmStatic
    fun nativeDirectInputHookPrepare(
        xCoords: FloatArray, yCoords: FloatArray, eventTimes: FloatArray,
        pointCount: Int, screenW: Float, screenH: Float, outFlat: FloatArray
    ) {
        if (!nativeReady.get()) { logFailureOnce(); return }
        nativeDirectInputHookImpl(xCoords, yCoords, eventTimes, pointCount, screenW, screenH, outFlat)
    }
    @JvmStatic
    private external fun nativeDirectInputHookImpl(
        xCoords: FloatArray, yCoords: FloatArray, eventTimes: FloatArray,
        pointCount: Int, screenW: Float, screenH: Float, outFlat: FloatArray
    )


    // --- V44/V45: System Core & Dynamic Jitter ---

    // --- V46: Defensive Dominance Matrix ---
    // No68-H-D32: nativeComputeDominanceVectors deleted — its outputs were
    // 100% discarded by the only caller (DefenseContributor never read
    // outDominance); the C file and CMakeLists line go with it.
    // --- V47: Active Aggressive Stopper Matrix ---
    // No68-H-D33: restX/restY are the trained joystick centre (the C code
    // used to hardcode 250f/550f as the stick rest).
    @JvmStatic external fun nativeExecuteStopperMatrix(playerX: Float, playerY: Float, playerVx: Float, playerVy: Float, homeAnchorX: Float, homeAnchorY: Float, oppX: Float, oppY: Float, oppVx: Float, oppVy: Float, isHoldingPressure: Boolean, screenWidth: Float, screenHeight: Float, restX: Float, restY: Float, outBuffer: FloatArray)


    // --- V48: CrossClaim Native Migration ---


    // --- V49: KeeperBias Native Migration ---


    // --- V50: PanicSave Native Migration ---


    // --- V54: TrueShot Native Migration ---
    @JvmStatic external fun nativeTrueShotCompute(ballX: Float, ballY: Float, goalLeftX: Float, goalRightX: Float, goalTopY: Float, goalBottomY: Float, goalkeeperX: Float, goalkeeperVisible: Boolean, goalDetected: Boolean, defenderDensity: Float, screenW: Float, screenH: Float, outBuffer: FloatArray)
    // --- V55: Heavy Mutation Engines ---
    @JvmStatic external fun nativeComputeOpticalVariance(currentBuffer: java.nio.ByteBuffer, previousBuffer: java.nio.ByteBuffer, width: Int, height: Int, stride: Int, roiX: Int, roiY: Int, roiW: Int, roiH: Int): Float
// --- V56: SmartAssistUltimateCorrector Native Migration ---
    @JvmStatic external fun nativeSACorrectPass(ballX: Float, ballY: Float, intendedX: Float, intendedY: Float, receiverVx: Float, receiverVy: Float, nearestOppX: Float, nearestOppY: Float, pressure: Float, screenW: Float, screenH: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeSACorrectShot(ballX: Float, ballY: Float, glX: Float, grX: Float, gtY: Float, gbY: Float, gkX: Float, gkVis: Boolean, goalDet: Boolean, screenW: Float, screenH: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeSACorrectCross(ballX: Float, ballY: Float, rx: Float, ry: Float, rvx: Float, rvy: Float, gcx: Float, gcy: Float, laneScore: Float, screenW: Float, screenH: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeSACorrectKeeper(ballX: Float, ballY: Float, glX: Float, grX: Float, gtY: Float, gbY: Float, screenW: Float, screenH: Float, outBuffer: FloatArray)

    // Boolean wrappers (F1/F2 pattern): the bare externals above do not
    // check native readiness, so a call with the library unloaded throws
    // UnsatisfiedLinkError, and a C validation failure leaves the previous
    // frame's values in the buffer. Callers must use these wrappers.
    // NOTE: the externals keep their JNI names on purpose -- the C exports
    // are named after them, so they cannot be renamed to *Impl.
    @JvmStatic fun nativeComputeSACorrectPass(ballX: Float, ballY: Float, intendedX: Float, intendedY: Float, receiverVx: Float, receiverVy: Float, nearestOppX: Float, nearestOppY: Float, pressure: Float, screenW: Float, screenH: Float, outBuffer: FloatArray): Boolean {
        if (!nativeReady.get()) { logFailureOnce(); return false }
        nativeSACorrectPass(ballX, ballY, intendedX, intendedY, receiverVx, receiverVy, nearestOppX, nearestOppY, pressure, screenW, screenH, outBuffer)
        return true
    }
    @JvmStatic fun nativeComputeSACorrectShot(ballX: Float, ballY: Float, glX: Float, grX: Float, gtY: Float, gbY: Float, gkX: Float, gkVis: Boolean, goalDet: Boolean, screenW: Float, screenH: Float, outBuffer: FloatArray): Boolean {
        if (!nativeReady.get()) { logFailureOnce(); return false }
        nativeSACorrectShot(ballX, ballY, glX, grX, gtY, gbY, gkX, gkVis, goalDet, screenW, screenH, outBuffer)
        return true
    }
    @JvmStatic fun nativeComputeSACorrectCross(ballX: Float, ballY: Float, rx: Float, ry: Float, rvx: Float, rvy: Float, gcx: Float, gcy: Float, laneScore: Float, screenW: Float, screenH: Float, outBuffer: FloatArray): Boolean {
        if (!nativeReady.get()) { logFailureOnce(); return false }
        nativeSACorrectCross(ballX, ballY, rx, ry, rvx, rvy, gcx, gcy, laneScore, screenW, screenH, outBuffer)
        return true
    }
    @JvmStatic fun nativeComputeSACorrectKeeper(ballX: Float, ballY: Float, glX: Float, grX: Float, gtY: Float, gbY: Float, screenW: Float, screenH: Float, outBuffer: FloatArray): Boolean {
        if (!nativeReady.get()) { logFailureOnce(); return false }
        nativeSACorrectKeeper(ballX, ballY, glX, grX, gtY, gbY, screenW, screenH, outBuffer)
        return true
    }


    // --- V57: CriticalAttackingVector & CrossPrecision Native Migration ---
    @JvmStatic external fun nativeCriticalScoringVector(strikerX: Float, strikerY: Float, gkX: Float, gkY: Float, goalLeftPostX: Float, goalLeftPostY: Float, goalRightPostX: Float, goalRightPostY: Float, controlOriginX: Float, controlOriginY: Float, controlRadius: Float, aimY: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeCriticalTrueTargetPass(passButtonX: Float, passButtonY: Float, activeStrikerX: Float, activeStrikerY: Float, strikerVx: Float, strikerVy: Float, isLoftedContext: Boolean, screenWidth: Float, screenHeight: Float, outBuffer: FloatArray)


    // --- V58: Pure Math Engines Native Migration ---
// --- V59: Tactical & Compactness Pure Math Native Migration ---
    @JvmStatic external fun nativeTacticalAnalytics(tacticalMapConf: Float, compactnessConf: Float, compactnessVal: Float, wingConf: Float, wingOverloaded: Boolean, centralConf: Float, centralOverloaded: Boolean, pressingConf: Float, pressingDetected: Boolean, counterPressConf: Float, counterPressDetected: Boolean, buildUpConf: Float, buildUpDetected: Boolean, possessionConf: Float, possessionDetected: Boolean, outBuffer: FloatArray)
    @JvmStatic external fun nativeTacticalBehavior(analyticsConf: Float, formationConf: Float, formationFound: Boolean, teamShapeConf: Float, teamShapeCompactness: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeRuntimeConfidenceCalibration(tacticalConf: Float, formationConf: Float, passingConf: Float, shootingConf: Float, ema: Float, rollingMean: Float, temporalConf: Float, outBuffer: FloatArray)
    @JvmStatic external fun nativeDefensiveCompactness(fieldConf: Float, defLineConf: Float, teamShapeConf: Float, teamShapeWidth: Float, teamShapeDepth: Float, teamShapeCompactness: Float, screenW: Float, screenH: Float, outBuffer: FloatArray)


    /** Current native breadcrumb ring, oldest first; empty string when nothing recorded. */
    @JvmStatic external fun nativeBreadcrumbDump(): String
@JvmStatic
    fun nativeComputeAgilityPhysics(
        playerVelocity: Float,
        opponentDistance: Float,
        movementAngleDegrees: Float,
        possessionConfidence: Float,
        turnIntensity: Float,
        playerX: Float, playerY: Float,
        oppX: Float, oppY: Float,
        oppVx: Float, oppVy: Float,
        leadTimeSec: Float, aggressionFactor: Float,
        outBuffer: FloatArray,
        nearUnits: Float, proxUnits: Float, softUnits: Float, farUnits: Float,
        maxVelocity: Float, shieldBase: Float, shieldProx: Float,
        shieldSpeed: Float, shieldConf: Float, durationBase: Float,
        confFloor: Float, distGuard: Float
    ): Boolean {
        // No58: this wrapper was a byte-for-byte duplicate of
        // nativeAgilityPhysics() above (same readiness check, same impl
        // call, same return). One delegates to the other now, so the two
        // Kotlin callers (AgilityContributor uses this one,
        // ActiveGestureController uses nativeAgilityPhysics) can never
        // drift apart again. Behaviour is identical: the delegate does
        // the nativeReady check and the impl call.
        // SPLENDOR_AGILITY_LIVE_TELEMETRY_V1 - forward real telemetry; report native readiness.
        // V4: oppVx/oppVy (opponent velocity, px/s), leadTimeSec and
        // aggressionFactor are forwarded, not defaulted here — both
        // callers supply them (AgilityContributor: real entity velocities
        // + 0.18s / 1.35; ActiveGestureController: 0f/0f + 0.18s / 1.35,
        // documented there). outBuffer is 10 floats in V4.
        return nativeAgilityPhysics(
            playerVelocity, opponentDistance,
            movementAngleDegrees, possessionConfidence,
            turnIntensity, playerX, playerY, oppX, oppY, oppVx, oppVy,
            leadTimeSec, aggressionFactor, outBuffer,
            nearUnits, proxUnits, softUnits, farUnits,
            maxVelocity, shieldBase, shieldProx, shieldSpeed,
            shieldConf, durationBase, confFloor, distGuard
        )
    }

    @JvmStatic
    fun nativeComputeBallRetention(
        hasBall: Boolean,
        trusted: Boolean,
        confidence: Float,
        ballX: Float, ballY: Float,
        viableLaneCount: Int,
        laneCount: Int,
        passTargetX: Float, passTargetY: Float,
        zonesLeftTheirs: Int, zonesMidTheirs: Int, zonesRightTheirs: Int,
        defenderDensity: Float,
        resultBuffer: FloatArray
    ): Boolean {
        // SPLENDOR_BALL_RETENTION_REAL_TELEMETRY_V1 - forward real telemetry.
        // The previous wrapper hard-coded hasBall=true, trusted=true,
        // confidence=1.0f, viableLaneCount=3, laneCount=3 and zeroed every
        // zone, so the native layer ALWAYS returned res[0]=1.0f (active) and
        // fabricated a shield target from a zeroed zone vector. It also
        // returned true even when the library was not loaded.
        if (!nativeReady.get()) {
            logFailureOnce()
            return false
        }
        nativeBallRetentionShieldCompute(
            hasBall = hasBall, trusted = trusted, confidence = confidence,
            ballX = ballX, ballY = ballY,
            viableLaneCount = viableLaneCount, laneCount = laneCount,
            passTargetX = passTargetX, passTargetY = passTargetY,
            zonesLeftTheirs = zonesLeftTheirs, zonesMidTheirs = zonesMidTheirs,
            zonesRightTheirs = zonesRightTheirs,
            defenderDensity = defenderDensity,
            frameWidth = com.assistant.vision.CameraProfile.captureWidthOrFallback(),
            frameHeight = com.assistant.vision.CameraProfile.captureHeightOrFallback(),
            resultBuffer = resultBuffer
        )
        return true
    }

}
