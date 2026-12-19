package com.assistant


import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.ExecutionSource
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.runtime.ActionClass
import android.accessibilityservice.AccessibilityService
import kotlin.math.atan2

data class ControllerEntryDiagnostics(
    val entryCalls: Long,
    val blockedCalls: Long,
    val lastReason: String,
    val lastStartX: Float,
    val lastStartY: Float,
    val lastEndX: Float,
    val lastEndY: Float,
    val lastDuration: Long,
    val lastUpdatedMs: Long
)

object ActiveGestureControllerDiagnostics {
    private var entryCalls: Long = 0L
    private var blockedCalls: Long = 0L
    private var lastReason: String = "not entered yet"
    private var lastStartX: Float = 0f
    private var lastStartY: Float = 0f
    private var lastEndX: Float = 0f
    private var lastEndY: Float = 0f
    private var lastDuration: Long = 0L
    private var lastUpdatedMs: Long = 0L

    @Synchronized
    fun reset() {
        entryCalls = 0L
        blockedCalls = 0L
        lastReason = "not entered yet"
        lastStartX = 0f
        lastStartY = 0f
        lastEndX = 0f
        lastEndY = 0f
        lastDuration = 0L
        lastUpdatedMs = 0L
    }

    @Synchronized
    fun snapshot(): ControllerEntryDiagnostics =
        ControllerEntryDiagnostics(
            entryCalls,
            blockedCalls,
            lastReason,
            lastStartX,
            lastStartY,
            lastEndX,
            lastEndY,
            lastDuration,
            lastUpdatedMs
        )

    @Synchronized
    fun entered(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long
    ) {
        entryCalls += 1L
        lastReason = "injectWinningVector entered"
        lastStartX = startX
        lastStartY = startY
        lastEndX = endX
        lastEndY = endY
        lastDuration = duration
        lastUpdatedMs = System.currentTimeMillis()
    }

    @Synchronized
    fun blocked(reason: String) {
        blockedCalls += 1L
        lastReason = reason
        lastUpdatedMs = System.currentTimeMillis()
    }
}

class ActiveGestureController(
    private val service: AccessibilityService
) {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ActiveGestureController",
        maxFrameAgeMs = 135L,
        maxComputeBudgetMs = 6f,
        allowDurationStretch = true
    )

    private val memoryOptimizer = MemoryStabilityOptimizer(service)

    // LIGHTWEIGHT-2A: per-engine display parameter (Splendor's design).
    // DisplayProfileEngine is deleted; the controller carries its own panel
    // rate. Default 60f = DisplayProfileEngine's own default (and the 60 Hz
    // panel behaviour the old call documented: is120Hz stays false). Set to
    // 120f on a true 120 Hz panel.
    @Volatile var displayPanelHz: Float = 120f // LIGHTWEIGHT-2C: Splendor PROVEN 2026-12-06 — Redmi 15C panel is 120 Hz (was 60f)
    // LIGHTWEIGHT-2B: per-engine measured-RTT value (Splendor's design).
    // Default 0L = NetProbeEngine.rtt before the first probe (it starts 0f),
    // so no behaviour change before measurement exists. NetProbeEngine itself
    // is deleted in Piece 2C (live readers remain); this read is gone now.
    @Volatile var networkRttMs: Long = 0L

    init {
        // L8 (batch 1): register the optimizer with the liveness reporter
        // at controller creation — the startup `optimizer=` line fires
        // here, not behind the gesture gate (Q-N7-4: initialize() is
        // gesture-gated, so the reporter must not be).
        OptimizerLivenessReporter.noteRegistered(memoryOptimizer)
    }

    /**
     * L8 (batch 1): the controller teardown path (Q68-41: terminate()
     * was never called — no teardown hook existed). Called from
     * SmartAssistAccessibilityEngine.onDestroy. Terminates the optimizer
     * and reports it; safe to call twice (terminate() is idempotent).
     */
    fun shutdown() {
        try { memoryOptimizer.terminate() } catch (_: Throwable) { }
        OptimizerLivenessReporter.noteTerminated()
    }

    // D13: the controller owns the only LatencyDefeatingInputEngine, so
    // it binds it into the through-pass sanitizer gateway at creation —
    // the gateway (called from RuntimeDecisionLoop.onFrame) then has a
    // real engine to sanitize Ed's through presses with. Bound here with
    // .also (not in an init block): the init blocks above run before
    // this property is initialized, so a bind there would see null.
    private val latencyInputEngine = LatencyDefeatingInputEngine().also {
        ThroughPassSanitizerGateway.bind(it)
    }
    private val antiCutbackEngine = AntiCutbackSubEngine()
    private val autoEvadeEngine = AutoEvadeEngine()


    fun injectWinningVector(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        duration: Long
    ) {
        ActiveGestureControllerDiagnostics.entered(startX, startY, endX, endY, duration)

        if (!SmartAssistRepository.enabled()) {
            ActiveGestureControllerDiagnostics.blocked("SmartAssist disabled before controller execution")
            RuntimeLogger.log("SmartAssist disabled, ignoring vector", "SMART_ASSIST")
            return
        }

        if (!VisionTrust.isGameForeground()) {
            ActiveGestureControllerDiagnostics.blocked(
                "game foreground false before controller execution"
            )
            RuntimeLogger.log(
                "Game foreground false, ignoring legacy vector",
                "SMART_ASSIST"
            )
            return
        }

        // GHOST-TOUCH (batch G): injectWinningVector is a joystick drag
        // (joystick centre -> ball/target) fired by the parked-lane
        // trigger while the loop itself decided nothing (best == null).
        // Firing it while the user is not touching a control is the app
        // moving the phone on its own. Gate it on user touch, like the
        // onFrame MOVE hold.
        if (!PerSourceTouchPolicy.isAuthorizationSatisfied(ExecutionSource.SMART_ASSIST)) {
            ActiveGestureControllerDiagnostics.blocked(
                "no user touch before controller execution"
            )
            RuntimeLogger.log(
                "No user touch, ignoring legacy vector",
                "SMART_ASSIST"
            )
            return
        }

        memoryOptimizer.initialize()

        val earlyScene = SceneTracker.current()
        val earlyWorld = Phase3WorldStateStore.current()
        val earlyCarrier =
            (if (earlyWorld.ownership.hasOwner) earlyScene.trackedPlayers.getOrNull(earlyWorld.ownership.ownerIndex)?.takeIf { it.isUserTeam } else null)
                ?: earlyScene.trackedPlayers.firstOrNull { it.isUserTeam && it.isControlled }
        val carrierOriginX = (earlyCarrier?.x ?: earlyScene.trackedBallX).let { if (it.isFinite() && it > 0f) it else startX }
        val carrierOriginY = (earlyCarrier?.y ?: earlyScene.trackedBallY).let { if (it.isFinite() && it > 0f) it else startY }
        val nearestOppEarly = earlyScene.trackedPlayers
            .filter { !it.isUserTeam }
            .minByOrNull { p -> (p.x - carrierOriginX) * (p.x - carrierOriginX) + (p.y - carrierOriginY) * (p.y - carrierOriginY) }
        val earlyTraj = BallTrajectoryPredictor.current()

        val dynamicGoalLeftX = if (earlyScene.goalDetected) earlyScene.goalLeftX else 1620f
        val dynamicGoalLeftY = if (earlyScene.goalDetected) earlyScene.goalTopY else 280f
        val dynamicGoalRightX = if (earlyScene.goalDetected) earlyScene.goalRightX else 1620f
        val dynamicGoalRightY = if (earlyScene.goalDetected) earlyScene.goalBottomY else 440f
        val dynamicGkX = when {
            earlyScene.goalkeeperVisible -> earlyScene.goalkeeperX
            earlyScene.goalDetected -> (earlyScene.goalLeftX + earlyScene.goalRightX) / 2f
            else -> 0f
        }
        val dynamicGkY = when {
            earlyScene.goalkeeperVisible -> earlyScene.goalkeeperY
            earlyScene.goalDetected -> (earlyScene.goalTopY + earlyScene.goalBottomY) / 2f
            else -> 0f
        }

        val antiCutbackGain = if (antiCutbackEngine.blockCutbackPassingLanes(
            nearestOppEarly?.x ?: endX, nearestOppEarly?.y ?: endY,
            carrierOriginX, carrierOriginY, dynamicGkX, dynamicGkY, carrierOriginX, carrierOriginY)) 1.0f else 0.0f
        val evadeActive = if (autoEvadeEngine.monitorAttackingSpace(
            carrierOriginX, carrierOriginY, carrierOriginX, carrierOriginY,
            nearestOppEarly?.x ?: endX, nearestOppEarly?.y ?: endY,
            nearestOppEarly?.velocityXPerSecond ?: 0f, nearestOppEarly?.velocityYPerSecond ?: 0f)) 1.0f else 0.0f
        val scoreAim = CriticalAttackingVectorEngine.computeAbsoluteScoringVector(carrierOriginX, carrierOriginY, dynamicGkX, dynamicGkY, dynamicGoalLeftX, dynamicGoalLeftY, dynamicGoalRightX, dynamicGoalRightY)
        val defensiveVectorPacked = OmnipotentDashPressureMatrix.computeHighAuthorityDefensiveVector(endX, endY, carrierOriginX, carrierOriginY, carrierOriginX, carrierOriginY + 50f, endX, endY, UserTouchState.isTouching(), dragOutHeld = earlyWorld.defensiveStance.dragOutHeld)
        val godspeedVectorPacked = HybridOmnipotentMatrixEngine.computeGodspeedInterceptVector(carrierOriginX, carrierOriginY, endX, endY, 0f, 0f, endX, endY, 0f, 0f, false)
        val truePass = CriticalAttackingVectorEngine.computeTrueTargetPass(carrierOriginX, carrierOriginY, endX, endY, earlyTraj.velocityX, earlyTraj.velocityY, false)
        val deltaX = endX - startX
        val deltaY = endY - startY
        val distance = kotlin.math.hypot(deltaX, deltaY)

        val angle = Math.toDegrees(
            atan2(
                deltaY.toDouble(),
                deltaX.toDouble()
            )
        ).toFloat()

        val hasBall = run {
            val own = Phase3WorldStateStore.current().ownership
            own.hasOwner &&
                SceneTracker.current().trackedPlayers
                    .getOrNull(own.ownerIndex)?.isUserTeam == true
        }


        val worldState =
            Phase3WorldStateStore.current()

        val pressureMap =
            worldState.pressure

        val scenePlayers =
            SceneTracker.current().trackedPlayers

        val defenderCount =
            scenePlayers.count {
                !it.isUserTeam
            }

        val captureWidthSafe =
            com.assistant.vision.CameraProfile.captureWidthOrFallback().coerceAtLeast(1f)
        val captureHeightSafe =
            com.assistant.vision.CameraProfile.captureHeightOrFallback().coerceAtLeast(1f)
        val pressureColumnsSafe =
            pressureMap.columns.coerceAtLeast(1)
        val pressureRowsSafe =
            pressureMap.rows.coerceAtLeast(1)
        val pressureCellX =
            (
                (earlyScene.trackedBallX.coerceIn(0f, captureWidthSafe) / captureWidthSafe) *
                pressureColumnsSafe
            ).toInt().coerceIn(0, pressureColumnsSafe - 1)
        val pressureCellY =
            (
                (earlyScene.trackedBallY.coerceIn(0f, captureHeightSafe) / captureHeightSafe) *
                pressureRowsSafe
            ).toInt().coerceIn(0, pressureRowsSafe - 1)
        val visionPressure =
            pressureMap.pressure
                .getOrNull(pressureCellY)
                ?.getOrNull(pressureCellX)
                ?: 0f

        val defenderDensity =
            (defenderCount/11f)
                .coerceIn(0f,1f)

        val trajectory =
            BallTrajectoryPredictor.current()

        val scene =
            SceneTracker.current()

        val movementSpeed =
            scene.trackedBallSpeed
                .coerceAtLeast(0f)


        val decisionDistance =
            distance
        val goalFrameDetected =
            scene.goalDetected &&
            scene.goalConfidence > 0f

        val goalCenterX =
            (scene.goalLeftX + scene.goalRightX) * 0.5f

        val goalWidth =
            (scene.goalRightX - scene.goalLeftX)
                .coerceAtLeast(1f)

        val goalkeeperVisionBias =
            if(goalFrameDetected)
                (
                    kotlin.math.abs(
                        scene.goalkeeperX - goalCenterX
                    ) / goalWidth
                ).coerceIn(0f,2f)
            else
                0f


        val passingGraph =
            TrueTargetPassingEngine.currentPassingGraph()

        val bestPassingLane =
            passingGraph.lanes.firstOrNull()

        val passingGraphScore =
            (
                bestPassingLane?.score
                    ?: 0f
            ).coerceIn(0f,1f)

        val shootingLaneAnalysis =
            TrueTargetPassingEngine.currentShootingLaneAnalysis()

        val bestShootingLane =
            shootingLaneAnalysis.lanes
                .firstOrNull {
                    it.viable
                }

        val shootingLaneScore =
            (
                bestShootingLane?.confidence
                    ?: 0f
            ).coerceIn(0f,1f)

        val crossingLaneAnalysis =
            TrueTargetPassingEngine.currentCrossingLaneAnalysis()

        val bestCrossingLane =
            crossingLaneAnalysis.lanes
                .firstOrNull {
                    it.viable
                }

        val crossingLaneScore =
            (
                bestCrossingLane?.confidence
                    ?: 0f
            ).coerceIn(0f,1f)

        // The Pass/Shot/Cross sliders persist passThreshold/shotThreshold/
        // crossThreshold, but nothing read them, so changing a slider never
        // affected the on-screen decision. Use each value as a direct bias on
        // the matching authority: 50 is neutral, 0 halves, 100 saturates.
        val smartAssistConfig = com.assistant.SmartAssistRepository.configuration()
        val shotThresholdBias =
            (smartAssistConfig.shotThreshold.coerceIn(0, 100) / 50f)
        val passThresholdBias =
            (smartAssistConfig.passThreshold.coerceIn(0, 100) / 50f)
        val crossThresholdBias =
            (smartAssistConfig.crossThreshold.coerceIn(0, 100) / 50f)

        val shotAuthority =
            (
                (
                    shootingLaneScore +
                    worldState.tacticalIntelligenceResult.confidence +
                    worldState.runtimeConfidenceCalibrationResult.calibratedConfidence
                ) * shotThresholdBias
            ).coerceIn(0f,1f)

        val passAuthority =
            (
                (
                    passingGraphScore +
                    trajectory.speed.coerceIn(0f,1f) +
                    worldState.buildUpRecognitionResult.confidence +
                    worldState.possessionStyleRecognitionResult.confidence
                ) * passThresholdBias
            ).coerceIn(0f,1f)

        val crossAuthority =
            (
                (
                    crossingLaneScore +
                    worldState.wingOverloadDetectionResult.confidence +
                    worldState.runtimeConfidenceCalibrationResult.calibratedConfidence
                ) * crossThresholdBias
            ).coerceIn(0f,1f)

        val visionProximityConfidence =
            (
                visionPressure +
                scene.goalConfidence +
                scene.fieldConfidence +
                passingGraphScore +
                shootingLaneScore +
                crossingLaneScore +
                scene.confidence +
                (1f - (goalkeeperVisionBias * 0.5f).coerceIn(0f,1f))
            ).coerceIn(0f,8f) / 8f

        val decisionAuthority =
            (
                shotAuthority +
                passAuthority +
                crossAuthority +
                worldState.tacticalAnalyticsResult.confidence +
                worldState.temporalMemoryState.temporalConfidence +
                (decisionDistance / 2500f).coerceIn(0f,1f)
            ) / 6f

        val adaptiveModeAuthority =
            GameplayDecisionEngine.selectVisionAdaptiveMode(
                hasBall = hasBall,
                shotAuthority = shotAuthority,
                passAuthority = passAuthority,
                crossAuthority = crossAuthority,
                visionConfidence = visionProximityConfidence,
                tacticalConfidence =
                    worldState.tacticalAnalyticsResult.confidence,
                intelligenceConfidence =
                    worldState.tacticalIntelligenceResult.confidence,
                runtimeCalibration =
                    worldState.runtimeConfidenceCalibrationResult.calibratedConfidence,
                onlineAdaptation =
                    worldState.onlineParameterAdaptationResult.adaptationGain,
                temporal =
                    worldState.temporalMemoryState
            )

        val mode = adaptiveModeAuthority.mode

        val adaptiveDecisionAuthority =
            (
                decisionAuthority +
                shotAuthority +
                passAuthority +
                crossAuthority +
                worldState.runtimeConfidenceCalibrationResult.calibratedConfidence +
                worldState.onlineParameterAdaptationResult.adaptationGain +
                worldState.temporalMemoryState.temporalConfidence +
                worldState.tacticalAnalyticsResult.confidence +
                visionProximityConfidence
            ) / 9f

        val strength =
            (
                adaptiveDecisionAuthority
                    .coerceIn(0f,1f) * 100f
            ).toInt().coerceIn(0,100)

        val decision =
            GameplayDecisionEngine.decide(
                mode = mode,
                strength = strength,
                shotAuthority = shotAuthority,
                passAuthority = passAuthority,
                crossAuthority = crossAuthority,
                decisionAuthority = decisionAuthority,
                scene = SceneTracker.current(),
                temporal = worldState.temporalMemoryState
            )

        val compensation =
            HybridResponseCompensationEngine.compensate(
                startX,
                startY,
                endX,
                endY,
                strength
            )

        val predictiveX = compensation.endX
        val predictiveY = compensation.endY

        val speedComp =
            SpeedCompensationEngine.compensate(
                distance,
                angle,
                strength
            )

        val speedProtectionAuthority =
            (
                (speedComp.interceptionProtection * 0.20f) +
                (speedComp.pressureCompensation * 0.15f) +
                (speedComp.laneCompensation * 0.15f)
            ).coerceIn(0f, 8f)
        val speedContainmentOffset =
            speedComp.containmentAngle
                .coerceIn(-15f, 15f)

        val rawAngleDegrees = Math.toDegrees(
            atan2(
                 deltaY.toDouble(),
                 deltaX.toDouble()
            )
        ).toFloat()
        val movementAngleDegrees = if (rawAngleDegrees.isNaN() || rawAngleDegrees.isInfinite()) 0f else rawAngleDegrees
        val safeAngleRatio = if (angle.isNaN() || angle.isInfinite()) 0f else (kotlin.math.abs(angle) / 180f).coerceIn(0f, 1f)
        val safeConfidence = if (scene.confidence.isNaN() || scene.confidence.isInfinite()) 0.5f else scene.confidence.coerceIn(0f, 1f)

        // SPLENDOR_AGILITY_AGC_TELEMETRY_V5 - live carrier/opponent telemetry.
        // Select the highest-threat opponent relative to the CARRIER/BALL in pitch space
        // (nearestOppEarly at top of method measured distance from startX/startY, which is
        // the bottom-left HUD joystick pixel — wrong whenever the carrier is mid/right pitch).
        val agilityOwn = worldState.ownership
        val agilityCarrier =
            (if (agilityOwn.hasOwner) scene.trackedPlayers.getOrNull(agilityOwn.ownerIndex)?.takeIf { it.isUserTeam } else null)
                ?: scene.trackedPlayers.firstOrNull { it.isUserTeam && it.isControlled }
        val agilityPlayerX = (agilityCarrier?.x ?: scene.trackedBallX).let { if (it.isFinite()) it else 0f }
        val agilityPlayerY = (agilityCarrier?.y ?: scene.trackedBallY).let { if (it.isFinite()) it else 0f }
        val agilityCarrierVx = agilityCarrier?.velocityXPerSecond?.takeIf { it.isFinite() } ?: 0f
        val agilityCarrierVy = agilityCarrier?.velocityYPerSecond?.takeIf { it.isFinite() } ?: 0f

        var agilityOpponent: TrackedPlayer? = null
        var bestAgilityThreat = Float.POSITIVE_INFINITY
        var agilityOpponentDistance = 9999f
        var agilityClosingSpeed = 0f
        for (i in scene.trackedPlayers.indices) {
            val opp = scene.trackedPlayers[i]
            if (opp.isUserTeam || !opp.x.isFinite() || !opp.y.isFinite()) continue
            val odx = opp.x - agilityPlayerX
            val ody = opp.y - agilityPlayerY
            val rawDist = kotlin.math.hypot(odx.toDouble(), ody.toDouble()).toFloat()
            val ovx = if (opp.velocityXPerSecond.isFinite()) opp.velocityXPerSecond else 0f
            val ovy = if (opp.velocityYPerSecond.isFinite()) opp.velocityYPerSecond else 0f
            val closing = if (rawDist > 0f) {
                -(((ovx - agilityCarrierVx) * odx + (ovy - agilityCarrierVy) * ody) / rawDist)
            } else 0f
            val isoDist = kotlin.math.hypot(odx.toDouble(), (ody * DEFAULT_PERSPECTIVE_STRETCH_Y).toDouble()).toFloat()
            val threat = isoDist - closing * THREAT_LOOKAHEAD_SEC
            if (threat.isFinite() && threat < bestAgilityThreat) {
                bestAgilityThreat = threat
                agilityOpponent = opp
                agilityOpponentDistance = if (isoDist.isFinite()) isoDist else 9999f
                agilityClosingSpeed = if (closing.isFinite()) closing else 0f
            }
        }
        val agilityOppX = (agilityOpponent?.x ?: agilityPlayerX).let { if (it.isFinite()) it else 0f }
        val agilityOppY = (agilityOpponent?.y ?: agilityPlayerY).let { if (it.isFinite()) it else 0f }
        val agilityOppVx = agilityOpponent?.velocityXPerSecond?.takeIf { it.isFinite() } ?: 0f
        val agilityOppVy = agilityOpponent?.velocityYPerSecond?.takeIf { it.isFinite() } ?: 0f

        // V5 unified capture-px / px-per-second kinematics: matches AgilityContributor so
        // oppX + oppVx * leadTimeSec operates in consistent pixel units (previous 0..15
        // normalised velocities were 33.3x too small relative to 640x288 pixel positions).
        val agilityBuffer = FloatArray(10)
        val agilitySprintCeiling = AgilityContributor.sprintVelocityCeiling(captureWidthSafe, captureHeightSafe)
        val agilityGeomScale = (minOf(captureWidthSafe, captureHeightSafe) / AgilityContributor.REFERENCE_MIN_DIM_PX).coerceIn(0.5f, 4.0f)
        val safeExecutionBoost =
            if (speedComp.executionBoost.isFinite() && speedComp.executionBoost > 0f) {
                speedComp.executionBoost
            } else {
                1f
            }
        val carrierMeasuredSpeed = kotlin.math.hypot(agilityCarrierVx.toDouble(), agilityCarrierVy.toDouble()).toFloat()
        val agilityPlayerSpeedPxPerSec = if (carrierMeasuredSpeed.isFinite() && carrierMeasuredSpeed > 1f) {
            carrierMeasuredSpeed
        } else {
            (((safeExecutionBoost - 10f) / 25f).coerceIn(0f, 1f)) * agilitySprintCeiling
        }
        val agilityHeadingDeg = if (carrierMeasuredSpeed.isFinite() && carrierMeasuredSpeed > 1f) {
            Math.toDegrees(atan2(agilityCarrierVy.toDouble(), agilityCarrierVx.toDouble())).toFloat()
        } else {
            movementAngleDegrees
        }
        val agilityReady = NativeBridge.nativeAgilityPhysics(
            agilityPlayerSpeedPxPerSec, agilityOpponentDistance, agilityHeadingDeg,
            safeConfidence, safeAngleRatio,
            agilityPlayerX, agilityPlayerY, agilityOppX, agilityOppY,
            agilityOppVx, agilityOppVy,
            AgilityContributor.LEAD_TIME_SEC, AgilityContributor.AGGRESSION_FACTOR,
            agilityBuffer,
            AgilityContributor.NEAR_UNITS * agilityGeomScale,
            AgilityContributor.PROX_UNITS * agilityGeomScale,
            AgilityContributor.SOFT_UNITS * agilityGeomScale,
            AgilityContributor.FAR_UNITS * agilityGeomScale,
            agilitySprintCeiling,
            AgilityContributor.SHIELD_BASE, AgilityContributor.SHIELD_PROX,
            AgilityContributor.SHIELD_SPEED, AgilityContributor.SHIELD_CONF,
            AgilityContributor.DURATION_BASE, AgilityContributor.CONF_FLOOR,
            AgilityContributor.DIST_GUARD
        )
        val agility = if (agilityReady) AgilityResult(
            // SPLENDOR_AGILITY_VELOCITY_UNITS_V1 - align with the other caller
            // (AgilityContributor gates on < 0.1f). Two different thresholds on
            // the same native signal made the shield behave differently
            // depending on which path produced the frame.
            shieldActive = agilityBuffer[5] > 0.1f,
            stabilityBoost = agilityBuffer[0],
            controlRetentionBoost = agilityBuffer[1],
            turnAssist = agilityBuffer[2],
            shieldAngleDegrees = agilityBuffer[3],
            shieldDurationMs = agilityBuffer[4].toLong(),
            escapeAngleDegrees = agilityBuffer[6],
            burstIntensity = agilityBuffer[7],
            threatLevel = agilityBuffer[8],
            predictedDist = agilityBuffer[9],
            closingSpeed = agilityClosingSpeed
        ) else AgilityResult(
            shieldActive = false,
            stabilityBoost = 0f,
            controlRetentionBoost = 0f,
            turnAssist = 0f,
            shieldAngleDegrees = 0f,
            shieldDurationMs = 0L,
            escapeAngleDegrees = 0f,
            burstIntensity = 0f,
            threatLevel = 0f,
            predictedDist = 0f,
            closingSpeed = 0f
        )

        val agilityShieldRad =
            Math.toRadians(agility.shieldAngleDegrees.toDouble())
        val agilityShieldDirX =
            kotlin.math.cos(agilityShieldRad).toFloat().let { if (it.isFinite()) it else 0f }
        val agilityShieldDirY =
            kotlin.math.sin(agilityShieldRad).toFloat().let { if (it.isFinite()) it else 0f }
        // V4 escape direction: the tangential burst-dribble exit vector.
        // Same unit-vector construction as the shield direction, so the
        // burst routing below can swap one for the other without changing
        // the gesture magnitude.
        val agilityEscapeRad =
            Math.toRadians(agility.escapeAngleDegrees.toDouble())
        val agilityEscapeDirX =
            kotlin.math.cos(agilityEscapeRad).toFloat().let { if (it.isFinite()) it else 0f }
        val agilityEscapeDirY =
            kotlin.math.sin(agilityEscapeRad).toFloat().let { if (it.isFinite()) it else 0f }
        // Normalized shield-duration multiplier (V4 engine range 45..160 ms -> 1.00..1.60).
        val agilityDurationScale =
            (
                1.0f +
                (
                    (agility.shieldDurationMs.toFloat().coerceIn(45f, 160f) - 45f) / 115f
                ) * 0.6f
            ).coerceIn(1.0f, 1.6f)
        val shieldAuthority =
            agility.stabilityBoost

        // Q68-12 (batch 5b): MagneticFeetEngine.stabilize() takes a
        // PROXIMITY (close ball = large input, 0..100) — the contributor
        // passes (1 - distance/MAGNETIC_RADIUS)*100. AGC passed the raw
        // drag distance, i.e. the opposite sense (far = large input).
        // Pass the proximity-sense value instead (100 - distance, clamped).
        // TouchRecoveryEngine.recover() keeps the raw distance: its
        // parameter is pressure, and the contributor feeds it
        // defenderDensity — aligning THAT input needs a density value
        // this call site does not have, so it is left alone, not
        // silently re-sensed.
        val proximitySense = (100f - distance).toInt().coerceIn(0, 100)

        val touchRecovery =
            TouchRecoveryEngine.recover(
                (distance.toInt().coerceIn(0,100)),
                strength
            )

        val magneticFeet =
            MagneticFeetEngine.stabilize(
                proximitySense,
                strength
            )

        /*
         * Magnetic Feet contributes bounded specialist signals. Normalizing
         * here prevents it from overpowering the other arbitration engines.
         * Q68-12 (batch 5b): the true maxima are 12.0f (MAX_TOUCH /
         * MAX_INTERCEPTION / MAX_POSSESSION in MagneticFeetEngine) — the
         * old /10.0f saturated every value >= 10 to 1.0, so the top of
         * the range carried no information.
         */
        val magneticTouchAuthority =
            (magneticFeet.touchRetention / 12.0f)
                .coerceIn(0.0f, 1.0f)

        val magneticInterceptionAuthority =
            (magneticFeet.interceptionResistance / 12.0f)
                .coerceIn(0.0f, 1.0f)

        val magneticPossessionAuthority =
            (magneticFeet.possessionControl / 12.0f)
                .coerceIn(0.0f, 1.0f)

        val selectedPassingLane =
            passingGraph.lanes
                .firstOrNull {
                    !it.blocked
                }

        val receiverRankingResult =
            TrueTargetPassingEngine.currentReceiverRankingResult()

        val preferredReceiver =
            receiverRankingResult.receivers.firstOrNull()

        val runPredictionResult =
            TrueTargetPassingEngine.currentRunPredictionResult()

        val predictedRun =
            runPredictionResult.runs.firstOrNull{
                it.player.id==preferredReceiver?.player?.id
            }

        val overlapDetectionResult =
            TrueTargetPassingEngine.currentOverlapDetectionResult()

        val overlapRun =
            overlapDetectionResult.overlaps.firstOrNull{
                it.runner.id==preferredReceiver?.player?.id &&
                it.viable
            }

        val passTargetX =
            overlapRun?.supportX
                ?: predictedRun?.predictedX
                ?: preferredReceiver?.player?.x
                ?: selectedPassingLane
                    ?.receiver
                    ?.x
                ?: predictiveX

        val passTargetY =
            overlapRun?.supportY
                ?: predictedRun?.predictedY
                ?: preferredReceiver?.player?.y
                ?: selectedPassingLane
                    ?.receiver
                    ?.y
                ?: predictiveY

        val throughBallAnalysis =
            TrueTargetPassingEngine.currentThroughBallAnalysis()

        val selectedThroughLane =
            throughBallAnalysis.lanes
                .firstOrNull {
                    it.viable
                }

        val throughReceiverX =
            selectedThroughLane
                ?.lane
                ?.receiver
                ?.x
                ?: predictiveX

        val throughReceiverY =
            selectedThroughLane
                ?.lane
                ?.receiver
                ?.y
                ?: predictiveY

        val blockedLanePredictionAnalysis =
            TrueTargetPassingEngine.currentBlockedLanePredictionAnalysis()

        val predictedBlockedLane =
            blockedLanePredictionAnalysis.lanes
                .firstOrNull {
                    it.predictedBlocked
                }

        val effectivePassTargetX =
            if (
                predictedBlockedLane?.lane == selectedPassingLane
            ) predictiveX else passTargetX

        val effectivePassTargetY =
            if (
                predictedBlockedLane?.lane == selectedPassingLane
            ) predictiveY else passTargetY

        val defenderInterceptionPredictionAnalysis =
            TrueTargetPassingEngine.currentDefenderInterceptionPredictionAnalysis()

        val predictedInterception =
            defenderInterceptionPredictionAnalysis.lanes
                .firstOrNull {
                    it.predictedIntercept &&
                    it.lane == selectedPassingLane
                }

        val optimizedPassTargetX =
            predictedInterception
                ?.let {
                    effectivePassTargetX +
                    (
                        effectivePassTargetX -
                        it.predictedInterceptX
                    )*0.45f
                }
                ?: effectivePassTargetX

        val optimizedPassTargetY =
            predictedInterception
                ?.let {
                    effectivePassTargetY +
                    (
                        effectivePassTargetY -
                        it.predictedInterceptY
                    )*0.45f
                }
                ?: effectivePassTargetY

        val passAssist =
            TrueTargetPassingEngine.optimize(
                startX,
                startY,
                optimizedPassTargetX,
                optimizedPassTargetY,
                magneticFeet.touchRetention
            )

        // Direct unmonitored injection calls removed to prevent rogue autonomous touches

        val openSpaceDetectionResult =
            TrueTargetPassingEngine.currentOpenSpaceDetectionResult()

        val selectedOpenSpace =
            openSpaceDetectionResult.cells
                .firstOrNull {
                    it.viable
                }

        val selectedCrossLane =
            crossingLaneAnalysis.lanes
                .firstOrNull {
                    it.viable
                }

        val crossTargetX =
            selectedCrossLane
                ?.targetX
                ?: selectedOpenSpace
                    ?.centerX
                ?: passAssist.correctedX

        val crossTargetY =
            selectedCrossLane
                ?.targetY
                ?: selectedOpenSpace
                    ?.centerY
                ?: passAssist.correctedY

        // N5: record which arm supplied the cross target — the
        // 2026-11-18 off-screen endpoints were unattributable because
        // this was never logged (see the "SmartAssist queued" line).
        val crossSource = when {
            selectedCrossLane != null -> "LANE"
            selectedOpenSpace != null -> "OPEN_SPACE"
            else -> "PASS"
        }

        val crossAssist =
            CrossPrecisionEngine.calculate(
                crossTargetX,
                crossTargetY,
                strength
            )

        val counterattackDetectionResult =
            TrueTargetPassingEngine.currentCounterattackDetectionResult()

        val fastBreakDetectionResult =
            TrueTargetPassingEngine.currentFastBreakDetectionResult()

        val offsideRiskEstimationResult =
            TrueTargetPassingEngine.currentOffsideRiskEstimationResult()

        val safestLane =
            offsideRiskEstimationResult.lanes
                .firstOrNull{
                    it.safe
                }

        val receiverEngagement =
            ReceiverEngagementEngine.evaluate(
                distance,
                (
                    magneticFeet.touchRetention +
                        (magneticPossessionAuthority * 1.25f) +
                        (counterattackDetectionResult.confidence * 0.15f) +
                        (if (fastBreakDetectionResult.detected) fastBreakDetectionResult.confidence * 0.10f else 0f) -
                        ((safestLane?.risk ?: 0f) * 0.10f)
                ).coerceIn(0.0f, 10.0f)
            )

        val forwardRun =
            ForwardRunOpportunityEngine.evaluate(
                strength
            )

        val selectedShootingLane =
            shootingLaneAnalysis.lanes
                .firstOrNull {
                    it.viable
                }

        val shootingPressure =
            (
                1f -
                (
                    selectedShootingLane
                        ?.confidence
                        ?: 0.75f
                )
            ).coerceIn(0f,1f)

        val shotDistance =
            selectedShootingLane
                ?.distance
                ?: distance

        val shotAnalysis =
            ShotOpportunityAnalysisEngine.analyze(
                shotDistance,
                shootingPressure
            )

        val defenseAuthority =
            DefenseAuthorityEngine.evaluate(
                distance,
                strength,
                touchRecovery.recoveryBoost,
                (
                    magneticFeet.touchRetention +
                        (magneticInterceptionAuthority * 1.50f)
                ).coerceIn(0.0f, 10.0f)
            )

        val lowBlockAuthority = (defenseAuthority.containment * 10.0f)

        val wingBlockAuthority = (defenseAuthority.interception * 10.0f)

        val safeDurationBoost =
            if (speedComp.executionBoost.isFinite() && speedComp.executionBoost > 0f) {
                speedComp.executionBoost
            } else {
                1f
            }
        val safeBoostedBaseDuration =
            if (safeDurationBoost > 1f) {
                (duration / safeDurationBoost).toLong().coerceAtLeast(15L)
            } else {
                duration.coerceAtLeast(15L)
            }
        val latSnap = com.assistant.latency.AntiLatencyHub.current()
        val effectivePanelHz = if (latSnap.displayHz >= 45f) latSnap.displayHz else displayPanelHz
        val effectiveRttMs = if (networkRttMs > 0L) {
            networkRttMs
        } else {
            latSnap.visualEffectMs.toLong().coerceIn(0L, 180L)
        }
        val boostedDuration =
            FrameDropCompensationEngine.compensate(
                safeBoostedBaseDuration,
                strength,
                effectivePanelHz >= 120f,
                effectiveRttMs
            )
        val inputDiagnostics =
            InputAccumulationDiagnosticsEngine.analyze(
                boostedDuration
            )

        val telemetryAuthority =
            ((movementSpeed * 4f) +
            (
                (
                    visionPressure +
                    defenderDensity
                ).coerceIn(0f,1f) * 2f
            ))

        // SPLENDOR_THROUGH_PASS_ARBITRATION_V1
        val passArbitrationX =
            if (mode == 1 && selectedThroughLane != null) throughReceiverX + selectedThroughLane.leadX
            else if (passAssist.correctedX.isFinite()) passAssist.correctedX
            else truePass.x

        val passArbitrationY =
            if (mode == 1 && selectedThroughLane != null) throughReceiverY + selectedThroughLane.leadY
            else if (passAssist.correctedY.isFinite()) passAssist.correctedY
            else truePass.y

        val defensiveVectorBonus =
            if (defensiveVectorPacked == 0L) 0.0f else
                0.1f * (
                    kotlin.math.hypot(
                        (com.assistant.OmnipotentDashPressureMatrix.unpackX(defensiveVectorPacked) - carrierOriginX).toDouble(),
                        (com.assistant.OmnipotentDashPressureMatrix.unpackY(defensiveVectorPacked) - carrierOriginY).toDouble()
                    ).toFloat() / 100f
                ).coerceIn(0.0f, 1.0f)
        val godspeedVectorBonus =
            if (godspeedVectorPacked == 0L) 0.0f else
                0.1f * (
                    kotlin.math.hypot(
                        (com.assistant.HybridOmnipotentMatrixEngine.unpackX(godspeedVectorPacked) - carrierOriginX).toDouble(),
                        (com.assistant.HybridOmnipotentMatrixEngine.unpackY(godspeedVectorPacked) - carrierOriginY).toDouble()
                    ).toFloat() / 100f
                ).coerceIn(0.0f, 1.0f)

        val arbitration =
            AuthorityArbitrationEngine.arbitrate(
                mode = mode,
                passX = passArbitrationX + speedContainmentOffset,
                passY = passArbitrationY + speedProtectionAuthority,
                crossX = crossAssist.crossX + speedContainmentOffset,
                crossY = crossAssist.crossY + speedProtectionAuthority,
                predictiveX = scoreAim.x + speedContainmentOffset,
                predictiveY = scoreAim.y + speedProtectionAuthority,
                receiver = receiverEngagement.engagementBoost,
                forward = forwardRun.runBoost,
                recovery = touchRecovery.recoveryBoost,
                shot = (shotAnalysis.openSideScore / 4f).coerceIn(0f, 1f),
                stability =
                    inputDiagnostics.stabilityScore +
                    speedProtectionAuthority +
                    (magneticTouchAuthority * 0.75f) +
                    (magneticPossessionAuthority * 0.75f) +
                    (magneticInterceptionAuthority * 0.50f) +
                    (defenseAuthority.pressure * 8.0f) +
                    lowBlockAuthority +
                    wingBlockAuthority +
                    shieldAuthority +
                    (agility.controlRetentionBoost * 4.0f) +
                    (agility.turnAssist * 2.0f) +
                    (agility.threatLevel * 2.0f) +
                    telemetryAuthority +
                    (antiCutbackGain * 0.2f) +
                    (evadeActive * 0.2f) +
                    defensiveVectorBonus +
                    godspeedVectorBonus
            )

        val finalX = arbitration.finalX
        val finalY = arbitration.finalY

        val finalDeltaX = finalX - carrierOriginX
        val finalDeltaY = finalY - carrierOriginY
        val finalMagnitude =
            kotlin.math.hypot(finalDeltaX.toDouble(), finalDeltaY.toDouble()).toFloat()
        val burstActiveForTarget =
            agility.shieldActive && agility.burstIntensity > AgilityBurstLatch.BURST_ON &&
                agility.closingSpeed > 0f &&
                agilityEscapeDirX.isFinite() && agilityEscapeDirY.isFinite()
        val shieldActiveForTarget =
            agility.shieldActive && agilityShieldDirX.isFinite() && agilityShieldDirY.isFinite()
        val maxJoyRadius = com.assistant.execution.DispatchBounds.maxDragPx
            ?: (minOf(captureWidthSafe, captureHeightSafe) * 0.08f)
        val routedDirX: Float
        val routedDirY: Float
        when {
            burstActiveForTarget -> {
                routedDirX = agilityEscapeDirX
                routedDirY = agilityEscapeDirY
            }
            shieldActiveForTarget -> {
                routedDirX = agilityShieldDirX
                routedDirY = agilityShieldDirY
            }
            finalMagnitude > 0.001f && finalDeltaX.isFinite() && finalDeltaY.isFinite() -> {
                routedDirX = finalDeltaX / finalMagnitude
                routedDirY = finalDeltaY / finalMagnitude
            }
            else -> {
                val fdx = endX - carrierOriginX
                val fdy = endY - carrierOriginY
                val flen = kotlin.math.hypot(fdx.toDouble(), fdy.toDouble()).toFloat()
                if (flen > 0.001f && flen.isFinite()) {
                    routedDirX = fdx / flen
                    routedDirY = fdy / flen
                } else {
                    routedDirX = 0f
                    routedDirY = 0f
                }
            }
        }
        // Always project onto the bounded joystick deflection radius around (startX, startY)
        // so the legacy path NEVER drags across the pitch from HUD joystick to raw ball coords.
        val joyDeflection = if (finalMagnitude > 0.001f) finalMagnitude.coerceIn(12f, maxOf(12f, maxJoyRadius)) else maxJoyRadius
        val safeRoutedEndX = (startX + routedDirX * joyDeflection).coerceIn(0f, captureWidthSafe - 1f)
        val safeRoutedEndY = (startY + routedDirY * joyDeflection).coerceIn(0f, captureHeightSafe - 1f)

        val tickSyncMultiplier = worldState.onlineParameterAdaptationResult.tickSyncMultiplier
        val tickSyncStretch = OnlineParameterAdaptationEngine.tickSyncStretch(tickSyncMultiplier).coerceAtMost(1.35f)
        val routedDuration = antiLatency.cleanseDuration(
            (boostedDuration * agilityDurationScale * tickSyncStretch).toLong(),
            isDiscreteTap = false
        )
        val isPanic = SmartAssistRepository.panicActive()
        val safeRoutedDuration = if (isPanic) emergencyClearanceDuration() else routedDuration
        val request =
            ExecutionRequest(
                source = ExecutionSource.SMART_ASSIST,
                phase = decision.mode,
                actionClass = if (isPanic) ActionClass.DEFEND else when (mode) {
                    2 -> ActionClass.SHOT
                    1 -> ActionClass.PASS
                    else -> ActionClass.CROSS
                },
                engine = "ActiveGestureController",
                startX = startX,
                startY = startY,
                endX = safeRoutedEndX,
                endY = safeRoutedEndY,
                duration = safeRoutedDuration
            )
        val accepted =
            HybridExecutionTerminal.route(request)
        if (accepted) GestureTimingFeedbackEngine.recordSubmission(request.actionId)
        if (accepted) try { com.assistant.RuntimePulseEngine.recordSubmit(request.actionId.hashCode(), 0L, System.nanoTime()) } catch (_: Throwable) { }

        RuntimeLogger.log(
            "SmartAssist queued mode=$mode distance=${distance.toInt()} strength=$strength accepted=$accepted panic=${SmartAssistRepository.panicActive()} tickSync=$tickSyncMultiplier stretch=$tickSyncStretch cross=(${crossTargetX.toInt()},${crossTargetY.toInt()}) crossSrc=$crossSource",
            "SMART_ASSIST"
        )
        if (burstActiveForTarget) {
            RuntimeLogger.log(
                "Agility BURST exit threat=${agility.threatLevel} predictedDist=${agility.predictedDist} burst=${agility.burstIntensity}",
                "SMART_ASSIST"
            )
        }
    }

    fun emergencyClearanceVector(
        startX: Float,
        targetY: Float
    ): Pair<Float, Float> {

        return Pair(
            startX,
            targetY
        )
    }

    fun emergencyClearanceDuration(): Long {
        return 55L
    }

}




