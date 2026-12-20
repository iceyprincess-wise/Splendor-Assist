// Guard header removed under Ed's explicit override for this file only
// (2026-11-12, Patch 5): Ed overrode the guard lock so the fabricated
// goalkeeper fallbacks, the back-to-back recovery calls and the missing
// centre-recovery count in this file can be fixed truthfully.
package com.assistant.overlay.interceptor


import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.atan2
import kotlin.math.hypot

import com.assistant.overlay.interceptor.GoalkeeperMetricsRegistry
import com.assistant.overlay.interceptor.GoalkeeperStateMachine
import com.assistant.overlay.interceptor.GoalkeeperState


import com.assistant.overlay.interceptor.ThreatType
import com.assistant.overlay.interceptor.ThreatZone
import com.assistant.overlay.interceptor.ThreatDecision

import com.assistant.overlay.interceptor.GoalkeeperActionRouter
import com.assistant.overlay.interceptor.GoalkeeperExecutionEngine
import com.assistant.execution.ContributionRegistry
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.overlay.repository.GoalkeeperRuntimeState

object OmnipotentGoalkeeperEngine {
    // No65-D13: the ballTrajectory array + BALL_* consts are gone — the
    // array was written on every defensive-layer call and never read
    // anywhere, and the ball velocity params fed only that dead write.
    // LIGHTWEIGHT-2E (1b): shot-power rush boost. 0f = today's
    // behaviour (keeper urgency ignores shot power). Declared here so
    // the parameter exists with its default; WIRING into rush urgency
    // is a 2E-second-stage item (reads BallTrajectoryPredictor
    // .current().lastKickSpeedMs once the px->m scale is calibrated).
    // Until wired it is inert — do not mistake the declaration for
    // the effect.
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "OmnipotentGoalkeeperEngine",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 4f,
        emergencyExempt = true
    )

    @Volatile var shotPowerRushBoost: Float = 0.35f

    @Volatile private var lastGkLayerTimestamp = 0L
    @Volatile private var lastZoneScanLogMs = 0L

    @Volatile private var lastDefensiveAction = DefensiveAction.NONE
    private enum class DefensiveAction { NONE, RUSH, REFLEX }

    fun processGoalkeeperDefensiveLayer(
        ballX: Float, ballY: Float,
        gkX: Float, gkY: Float,
        nearestAttackerX: Float, nearestAttackerY: Float,
        pressureButtonX: Float, pressureButtonY: Float,
        joystickX: Float, joystickY: Float,
        screenWidth: Float = com.assistant.vision.CameraProfile.captureWidthOrFallback(),
        screenHeight: Float = com.assistant.vision.CameraProfile.captureHeightOrFallback(),
        isBallInDangerZone: Boolean = true,
        isGkDetected: Boolean = true,
        manualOverlayOverride: Boolean = false
    ): Boolean {
        // STRICT BUTTON-HUB GATE: GK never auto-fires without the user tapping/holding the Manual Overlay GK button.
        if (com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly &&
            !manualOverlayOverride &&
            !com.assistant.hub.ButtonHubCoordinator.isManualGkArmed()
        ) return false
        if (!com.assistant.VisionTrust.isGameForeground() || !com.assistant.SmartAssistRepository.enabled() || !GoalkeeperRuntimeState.enabled) return false
        if (!manualOverlayOverride && com.assistant.PhysicalTouchState.isDown()) return false
        val now = System.currentTimeMillis()
        if (now - lastGkLayerTimestamp < 90L) return false
        lastGkLayerTimestamp = now

        if (!isBallInDangerZone || !isGkDetected) return false

        val keeperVel = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
        val genuineOneVsOne = PreShotRushEngine.shouldRush(
            gkX, gkY,
            keeperVel?.velocityX ?: 0f, keeperVel?.velocityY ?: 0f,
            nearestAttackerX, nearestAttackerY, ballX, ballY
        )

        val (rushGkX, rushGkY) =
            com.assistant.KeeperTrajectoryPredictor.interceptPosition(gkX, gkY)
        val attackerToGkDistance = hypot((nearestAttackerX - rushGkX).toDouble(), (nearestAttackerY - rushGkY).toDouble())
        val kickSpeedMs = try { com.assistant.BallTrajectoryPredictor.current().lastKickSpeedMs } catch (_: Throwable) { 0f }
        val powerFactor = ((kickSpeedMs / 28f).coerceIn(0f, 1f) * shotPowerRushBoost.coerceIn(0f, 1f))
        val effectiveRushRange = 200.0 * (1.0 + 0.25 * powerFactor)

        if (genuineOneVsOne && attackerToGkDistance < effectiveRushRange) {
                val rushScale = (attackerToGkDistance / effectiveRushRange).toFloat().coerceIn(0f, 1f)
                val targetRushY = (pressureButtonY + (minOf(screenWidth, screenHeight) * 0.085f * rushScale).coerceIn(14f, 28f)).coerceIn(0f, screenHeight - 1f)
                val powerTrim = (powerFactor * 12f).toLong().coerceIn(0L, 12L)
                val rushDuration = antiLatency.cleanseDuration((125L + (40L * rushScale).toLong() - powerTrim), isDiscreteTap = false)

                val rushRequest = ExecutionRequest(
                    source = ExecutionSource.GOALKEEPER,
                    phase = 100,
                    actionClass = com.assistant.runtime.ActionClass.KEEPER,
                    engine = "OmnipotentGoalkeeperEngine",
                    startX = pressureButtonX,
                    startY = pressureButtonY,
                    endX = pressureButtonX,
                    endY = targetRushY,
                    duration = rushDuration,
                    buttonHubTriggered = manualOverlayOverride || com.assistant.hub.ButtonHubCoordinator.isManualGkArmed(),
                    bypassOverFinger = manualOverlayOverride
                )

                if (ContributionRegistry.offer(rushRequest)) {
                    com.assistant.SmartAssistMetrics.recordGoalkeeperShadow(
                        rushRequest,
                        "phase-100 goalkeeper rush submitted unchanged as shadow-observed emergency gesture"
                    )
                    lastGkLayerTimestamp = now
                    lastDefensiveAction = DefensiveAction.RUSH
                    com.assistant.diagnostic.RuntimeLogger.log("GK_LAYER 1v1 rush bus-enqueued actionId=${rushRequest.actionId} dist=${attackerToGkDistance.toInt()} predGk=(${rushGkX.toInt()},${rushGkY.toInt()}) kickMs=${kickSpeedMs.toInt()}", "GOALKEEPER")
                    return true
                }
        }

        // 2. MITIGATING SCENARIO 2: Close-Range Six-Yard Combination Play
        val isBallInSixYardBox = if (screenWidth > screenHeight) {
            val nearLeftGoal = ballX < screenWidth * 0.18f && gkX < screenWidth * 0.35f
            val nearRightGoal = ballX > screenWidth * 0.82f && gkX > screenWidth * 0.65f
            (nearLeftGoal || nearRightGoal) && ballY in (screenHeight * 0.25f)..(screenHeight * 0.75f)
        } else {
            val sixYardTop = screenHeight * 0.75f
            val goalAreaLeft = screenWidth * 0.32f
            val goalAreaRight = screenWidth * 0.68f
            ballY > sixYardTop && ballX in goalAreaLeft..goalAreaRight
        }
        if (genuineOneVsOne && isBallInSixYardBox) {
            val interceptAngle = atan2((ballY - gkY).toDouble(), (ballX - gkX).toDouble())
            val swipeRadius = (com.assistant.execution.DispatchBounds.maxDragPx ?: (minOf(screenWidth, screenHeight) * 0.08f)).coerceIn(18f, 32f)

            val joyTargetX = (joystickX + (cos(interceptAngle) * swipeRadius)).toFloat().coerceIn(0f, screenWidth - 1f)
            val joyTargetY = (joystickY + (sin(interceptAngle) * swipeRadius)).toFloat().coerceIn(0f, screenHeight - 1f)

            val reflexRequest = ExecutionRequest(
                source = ExecutionSource.GOALKEEPER,
                phase = 101,
                actionClass = com.assistant.runtime.ActionClass.KEEPER,
                engine = "OmnipotentGoalkeeperEngine",
                startX = joystickX,
                startY = joystickY,
                endX = joyTargetX,
                endY = joyTargetY,
                duration = antiLatency.cleanseDuration(115L, isDiscreteTap = false),
                buttonHubTriggered = manualOverlayOverride || com.assistant.hub.ButtonHubCoordinator.isManualGkArmed(),
                bypassOverFinger = manualOverlayOverride
            )

            if (ContributionRegistry.offer(reflexRequest)) {
                com.assistant.SmartAssistMetrics.recordGoalkeeperShadow(
                    reflexRequest,
                    "phase-101 goalkeeper reflex submitted unchanged as shadow-observed emergency gesture"
                )
                lastGkLayerTimestamp = now
                lastDefensiveAction = DefensiveAction.REFLEX
                com.assistant.diagnostic.RuntimeLogger.log("GK_LAYER close-range reflex pulse bus-enqueued actionId=${reflexRequest.actionId}", "GOALKEEPER")
                return true
            }
        }

        return false
    }

    private fun nearestAttackerToBall(
        ballX: Float,
        ballY: Float,
        scene: com.assistant.SceneSnapshot?
    ): com.assistant.TrackedPlayer? {
        if (scene == null) return null
        var best: com.assistant.TrackedPlayer? = null
        var bestDist = Float.MAX_VALUE
        for (p in scene.trackedPlayers) {
            if (p.isUserTeam || p.isGoalkeeper) continue
            if (p.lastSeenFrame != scene.frameNumber) continue
            val d = kotlin.math.hypot(p.x - ballX, p.y - ballY)
            if (d < bestDist) { bestDist = d; best = p }
        }
        return best
    }

    private fun runPreShotRushIfNeeded() {
        if (!GoalkeeperRuntimeState.enabled) return
        val scene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return
        val hasRealGk = scene.goalkeeperX != 0f && scene.goalkeeperY != 0f
        if (!hasRealGk) return
        if (scene.trackedBallX == 0f && scene.trackedBallY == 0f) return
        val attacker = nearestAttackerToBall(scene.trackedBallX, scene.trackedBallY, scene) ?: return
        val pred = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
        if (!PreShotRushEngine.shouldRush(
                scene.goalkeeperX, scene.goalkeeperY,
                pred?.velocityX ?: 0f, pred?.velocityY ?: 0f,
                attacker.x, attacker.y, scene.trackedBallX, scene.trackedBallY
            )
        ) return
        val pressureSlot = com.assistant.ControlMappingTrainer.slotCenter(4)
        processGoalkeeperDefensiveLayer(
            ballX = scene.trackedBallX,
            ballY = scene.trackedBallY,
            gkX = scene.goalkeeperX,
            gkY = scene.goalkeeperY,
            nearestAttackerX = attacker.x,
            nearestAttackerY = attacker.y,
            pressureButtonX = capturedWidth * pressureSlot.first,
            pressureButtonY = capturedHeight * pressureSlot.second,
            joystickX = capturedWidth * com.assistant.ControlMappingTrainer.joystickCenterX(),
            joystickY = capturedHeight * com.assistant.ControlMappingTrainer.joystickCenterY(),
            screenWidth = capturedWidth,
            screenHeight = capturedHeight,
            isBallInDangerZone = true,
            isGkDetected = true
        )
    }

    @Volatile private var capturedWidth = 0f
    @Volatile private var capturedHeight = 0f
    private val executionCoordinates = FloatArray(4)
    private val nativeShotScanOut = ThreadLocal.withInitial { FloatArray(6) }

    private fun scanGaugeNativeOrKotlin(
        buffer: ByteBuffer, width: Int, height: Int, rowStride: Int
    ): AdaptiveGaugeClassifier.GaugeHit {
        if (com.assistant.NativeBridge.isNativeReady()) {
            try {
                val roi = GaugeRegionTracker.currentRoi(width, height)
                val model = AdaptiveGaugeClassifier.exportRgbRules()
                if (model.isNotEmpty() && model.size % 7 == 0) {
                    val roiBuffer = sliceRoiBuffer(buffer, roi, rowStride)
                    if (roiBuffer != null) {
                        val out = nativeShotScanOut.get() ?: FloatArray(6)
                        out.fill(0f)
                        val rc = com.assistant.NativeBridge.nativeShotScan(
                            roiBuffer, roi.width, roi.height, rowStride, 4,
                            model, GaugeRegionTracker.SCAN_STRIDE_PX, out
                        )
                        if (rc >= 0 && out.size >= 6) {
                            if (out[0] == 1.0f) {
                                val hitX = roi.x + out[1].toInt()
                                val hitY = roi.y + out[2].toInt()
                                val hitIndex = hitY * rowStride + hitX * 4
                                if (hitIndex >= 0 && hitIndex + 2 < buffer.capacity()) {
                                    val r = buffer.get(hitIndex).toInt() and 0xFF
                                    val g = buffer.get(hitIndex + 1).toInt() and 0xFF
                                    val b = buffer.get(hitIndex + 2).toInt() and 0xFF
                                    val type = AdaptiveGaugeClassifier.classify(r, g, b)
                                    val score = AdaptiveGaugeClassifier.matchScore(r, g, b)
                                    if (type != ThreatType.NONE && score > 0f &&
                                        AdaptiveGaugeClassifier.isGaugeBarCluster(buffer, hitX, hitY, width, rowStride, type)
                                    ) {
                                        GaugeRegionTracker.confirmHit(hitX, hitY)
                                        return AdaptiveGaugeClassifier.GaugeHit(
                                            found = true, x = hitX, y = hitY,
                                            score = score,
                                            confidence = AdaptiveGaugeClassifier.confidence()
                                        )
                                    }
                                }
                            } else if (out[0] == 0.0f) {
                                GaugeRegionTracker.noteMiss()
                                return AdaptiveGaugeClassifier.GaugeHit(
                                    found = false, x = 0, y = 0, score = 0f,
                                    confidence = AdaptiveGaugeClassifier.confidence()
                                )
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return AdaptiveGaugeClassifier.scan(buffer, width, height, rowStride)
    }

    /**
     * A zero-copy view of the ROI inside the full-frame buffer: the
     * slice's base address is the ROI's first byte. Returns null when
     * the ROI start is outside the buffer (caller falls back to the
     * Kotlin scan). The frame buffer must be direct for the C side to
     * read it — a non-direct buffer yields C error -2, also a
     * fallback, not a crash.
     */
    private fun sliceRoiBuffer(
        buffer: ByteBuffer, roi: GaugeRegionTracker.GaugeRoi, rowStride: Int
    ): ByteBuffer? {
        return try {
            val offset = roi.y * rowStride + roi.x * 4
            if (offset < 0 || offset >= buffer.capacity()) return null
            val dup = buffer.duplicate()
            dup.position(offset)
            dup.slice()
        } catch (_: Throwable) {
            null
        }
    }

    // [ACTIVE TELEMETRY BRIDGE] - 1000% Capacity Hardware Heuristic Scanner
    fun scanFrameForOpponentAnimation(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int = width * 4) {
        // No63-D26: the keeper ENABLED toggle did not gate this path.
        // processGoalkeeperDefensiveLayer() checks
        // GoalkeeperRuntimeState.enabled (:57), but
        // evaluateOpponentShotTrajectory() — the save path — never did:
        // with the keeper switch OFF, a gauge-pixel anomaly still
        // produced a save dispatch. The scan is the single choke point
        // (sole caller OverlayService:406), so gate here; when disabled
        // the scan does nothing at all (no decision write, no
        // GK_ZONE_SCAN line). This is a different gate from the
        // accessibility-connectivity note below, which is about dispatch
        // availability, not the user's keeper switch.
        if (!GoalkeeperRuntimeState.enabled) return
        lastDefensiveAction = DefensiveAction.NONE
        capturedWidth = width.toFloat()
        capturedHeight = height.toFloat()
        // Wire pre-shot 1v1 rush BEFORE gauge scan so the keeper closes on a
        // breakaway before the shot gauge appears (was previously dead code).
        try { runPreShotRushIfNeeded() } catch (_: Throwable) { }

        var gaugeHit = AdaptiveGaugeClassifier.GaugeHit(
            found = false, x = 0, y = 0, score = 0f,
            confidence = AdaptiveGaugeClassifier.confidence()
        )
        var anomalyDetected = false
        var detectedThreat = ThreatType.NONE
        var detectedZone = ThreatZone.CENTER
        var detectedX = 0
        var detectedY = 0

        try {
            gaugeHit = scanGaugeNativeOrKotlin(buffer, width, height, rowStride)
            if (gaugeHit.found) {
                detectedX = gaugeHit.x
                detectedY = gaugeHit.y
                detectedZone = ThreatZoneEngine.detect(detectedX, detectedY, width, height)
                val hitIndex = (detectedY * rowStride) + (detectedX * 4)
                if (hitIndex + 2 < buffer.capacity()) {
                    val r = buffer.get(hitIndex).toInt() and 0xFF
                    val g = buffer.get(hitIndex + 1).toInt() and 0xFF
                    val b = buffer.get(hitIndex + 2).toInt() and 0xFF
                    detectedThreat = AdaptiveGaugeClassifier.classify(r, g, b)
                }
                anomalyDetected = true
            }
        } catch (t: Throwable) {
            android.util.Log.e("OmnipotentGoalkeeperEngine", "scan frame failed, anomaly detection skipped this frame", t)
            gaugeHit = AdaptiveGaugeClassifier.GaugeHit(
                found = false, x = 0, y = 0, score = 0f,
                confidence = AdaptiveGaugeClassifier.confidence()
            )
            anomalyDetected = false
            detectedThreat = ThreatType.NONE
            detectedX = 0
            detectedY = 0
            detectedZone = ThreatZone.CENTER
        }

        run {
            val sceneNow = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return@run false
            val hasRealGk = sceneNow.goalkeeperX != 0f && sceneNow.goalkeeperY != 0f
            if (!anomalyDetected || !hasRealGk || lastDefensiveAction == DefensiveAction.RUSH) {
                false
            } else {
                val pressureSlot = com.assistant.ControlMappingTrainer.slotCenter(4)
                var attackerX = detectedX.toFloat()
                var attackerY = detectedY.toFloat()
                var bestOppDist = Float.MAX_VALUE
                for (p in sceneNow.trackedPlayers) {
                    if (p.isUserTeam || p.isGoalkeeper) continue
                    if (p.lastSeenFrame != sceneNow.frameNumber) continue
                    val d = kotlin.math.hypot(p.x - sceneNow.trackedBallX, p.y - sceneNow.trackedBallY)
                    if (d < bestOppDist) { bestOppDist = d; attackerX = p.x; attackerY = p.y }
                }
                if (bestOppDist == Float.MAX_VALUE) return@run false
                val dangerZone = if (width > height) {
                    val nearFrac = if (GoalkeeperRuntimeState.aggressiveMode) 0.45f else 0.30f
                    sceneNow.trackedBallX < width * nearFrac || sceneNow.trackedBallX > width * (1f - nearFrac)
                } else {
                    sceneNow.trackedBallY > height * if (GoalkeeperRuntimeState.aggressiveMode) 0.55f else 0.7f
                }
                processGoalkeeperDefensiveLayer(
                    ballX = sceneNow.trackedBallX,
                    ballY = sceneNow.trackedBallY,
                    gkX = sceneNow.goalkeeperX,
                    gkY = sceneNow.goalkeeperY,
                    nearestAttackerX = attackerX,
                    nearestAttackerY = attackerY,
                    pressureButtonX = width * pressureSlot.first,
                    pressureButtonY = height * pressureSlot.second,
                    joystickX = width * com.assistant.ControlMappingTrainer.joystickCenterX(),
                    joystickY = height * com.assistant.ControlMappingTrainer.joystickCenterY(),
                    screenWidth = width.toFloat(),
                    screenHeight = height.toFloat(),
                    isBallInDangerZone = dangerZone,
                    isGkDetected = hasRealGk
                )
            }
        }

        val ballInFlightTowardGoal = run {
            val bp = try { com.assistant.BallTrajectoryPredictor.current() } catch (_: Throwable) { null }
            if (bp == null || !bp.valid || bp.speed < 2f) false
            else if (width > height) kotlin.math.abs(bp.velocityX) >= 2f
            else bp.velocityY > 0f
        }
        if (lastDefensiveAction != DefensiveAction.RUSH || ballInFlightTowardGoal) {
            val p10Scene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return
            val ballZone = ThreatZoneEngine.zoneOfBall(
                p10Scene.trackedBallX,
                p10Scene.trackedBallY,
                p10Scene.goalLeftX,
                p10Scene.goalRightX,
                p10Scene.goalDetected,
                width.toFloat(),
                height.toFloat()
            )
            val ballPrediction = com.assistant.BallTrajectoryPredictor.current()
            val rushAttacker = nearestAttackerToBall(p10Scene.trackedBallX, p10Scene.trackedBallY, p10Scene)
            val rushPred = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
            val isOneVsOne = rushAttacker != null && PreShotRushEngine.shouldRush(
                p10Scene.goalkeeperX, p10Scene.goalkeeperY,
                rushPred?.velocityX ?: 0f, rushPred?.velocityY ?: 0f,
                rushAttacker.x, rushAttacker.y, p10Scene.trackedBallX, p10Scene.trackedBallY
            )
            val decision = ThreatPriorityEngine.evaluate(
                detectedThreat,
                ballZone,
                p10Scene.trackedBallX.toInt(),
                p10Scene.trackedBallY.toInt(),
                width,
                height,
                ballPrediction.speed,
                ballPrediction.predictedX,
                ballPrediction.predictedY,
                ballPrediction.valid,
                isOneVsOne
            )

            GoalkeeperDecisionRegistry.latestDecision = decision

            var fused = DetectionFusionEngine.FusedShotHypothesis.NO_SHOT
            var mouth = GoalMouthGeometry.GoalMouth(valid = false, source = GoalMouthGeometry.GoalMouthSource.UNAVAILABLE)
            val attackDirNow = try { com.assistant.AttackAxisModel.directionIfConfident() } catch (_: Throwable) { 0 }
            val saveDecision: DetectionConfidenceEngine.SaveDecision = try {
                val liveFrame = try { com.assistant.FrameAssembler.current() } catch (_: Throwable) { null }
                mouth = if (liveFrame != null) {
                    GoalMouthGeometry.resolve(liveFrame, width.toFloat(), height.toFloat())
                } else {
                    GoalMouthGeometry.fromBox(
                        p10Scene.goalDetected,
                        p10Scene.goalLeftX, p10Scene.goalRightX,
                        p10Scene.goalTopY, p10Scene.goalBottomY,
                        width.toFloat(), height.toFloat()
                    )
                }
                val orientation = if (liveFrame != null) {
                    GoalOrientationResolver.resolveFromFrame(liveFrame)
                } else {
                    GoalOrientationResolver.resolveFromLatest(attackDirNow)
                }
                val trajectory = ShotTrajectoryDetector.evaluate(
                    com.assistant.BallTrajectoryPredictor.current(),
                    mouth, width.toFloat(), height.toFloat(),
                    attackDirection = liveFrame?.attackDirection ?: attackDirNow
                )
                val gaugeForFusion = if (gaugeHit.found) gaugeHit else null
                fused = DetectionFusionEngine.fuse(
                    trajectory, gaugeForFusion, liveFrame?.let { ShotIntentProxy.evaluate(com.assistant.BallTrajectoryPredictor.current(), it, mouth) }, mouth, orientation
                )
                DetectionConfidenceEngine.record(fused)
                if (DetectionFusionEngine.ShotSource.GAUGE in fused.sources) {
                    try {
                        val learnIndex = (gaugeHit.y * rowStride) + (gaugeHit.x * 4)
                        if (learnIndex + 2 < buffer.capacity()) {
                            AdaptiveGaugeClassifier.learn(
                                buffer.get(learnIndex).toInt() and 0xFF,
                                buffer.get(learnIndex + 1).toInt() and 0xFF,
                                buffer.get(learnIndex + 2).toInt() and 0xFF
                            )
                        }
                    } catch (_: Throwable) { }
                }
                DetectionConfidenceEngine.decide(fused, decision.priority)
            } catch (_: Throwable) {
                DetectionConfidenceEngine.SaveDecision.TRACK
            }

            val p10GoalDet = p10Scene.goalDetected
            val p10GoalCx = if (p10Scene.goalDetected) ((p10Scene.goalLeftX + p10Scene.goalRightX) * 0.5f).toString() else "n/a"
            val keeperGoalBoundScan = GoalBoundBallEngine.goalBoundToLine(
                ballPrediction.currentX, ballPrediction.currentY,
                ballPrediction.velocityX, ballPrediction.velocityY, ballPrediction.valid,
                p10Scene.goalLeftX, p10Scene.goalRightX,
                p10Scene.goalDetected,
                p10Scene.goalBottomY,
                width.toFloat(), height.toFloat(),
                ballPrediction.accelerationX, ballPrediction.accelerationY,
                goalTopY = p10Scene.goalTopY,
                attackDirection = attackDirNow
            )
            val nowScanLog = System.currentTimeMillis()
            val shouldLogScan = fused.isShot || keeperGoalBoundScan.goalBound ||
                saveDecision == DetectionConfidenceEngine.SaveDecision.SAVE ||
                (nowScanLog - lastZoneScanLogMs >= 1_000L)
            if (shouldLogScan) {
                lastZoneScanLogMs = nowScanLog
                com.assistant.diagnostic.RuntimeLogger.log(
                    "GK_ZONE_SCAN threat=" + detectedThreat + "(AdaptiveGaugeClassifier)" +
                        " zone=" + decision.zone + " dir=" + decision.direction + "(ShotDirectionEngine)" +
                        " pri=" + decision.priority + "(ThreatPriorityEngine)" + " band=" + decision.heightBand + " normX=" + decision.normX +
                        " px=(" + detectedX + "," + detectedY + ") stripZone=" + detectedZone + " cap=" + width + "x" + height +
                        " ball=(" + p10Scene.trackedBallX + "," + p10Scene.trackedBallY + ")" +
                        " goalDet=" + p10GoalDet + " goalCX=" + p10GoalCx +
                        " fused=" + fused.isShot + ":" + fused.confidence + " src=" + fused.sources + " save=" + saveDecision +
                        " goalBound=" + keeperGoalBoundScan.goalBound + " predY=" + ballPrediction.predictedY +
                        " lineY=" + keeperGoalBoundScan.goalLineY + " lineX=" + keeperGoalBoundScan.predictedXAtLine +
                        " ttlFrames=" + keeperGoalBoundScan.timeToLineFrames +
                        " ax=" + ballPrediction.accelerationX + " ay=" + ballPrediction.accelerationY +
                        " mouth=" + mouth.source +
                        (if (keeperGoalBoundScan.goalBound) "" else " block=" + keeperGoalBoundScan.blockReason),
                    "GOALKEEPER")
            }

            evaluateOpponentShotTrajectory(
                decision, saveDecision, fused, mouth,
                p10Scene.goalkeeperX, p10Scene.goalkeeperY
            )
        }
    }

    @Volatile private var lastShotEvaluationTimestamp = 0L
    @Volatile private var lastSaveTimestamp = 0L // Tracks the exact millisecond of the last successful save/parry for rebound logic

    // Item 12 (B5): whether the current recovery was entered from a
    // save (ends on the rebound window) or a rush (ends on its own
    // deadline — a rush has no save timestamp, so the old window check
    // finished a rush recovery at the very next evaluation).
    @Volatile private var recoveryFromSave = false
    @Volatile private var rushRecoveryUntilMs = 0L

    // Authoritative 20fps-visible keeper dive hold (~2.7 game ticks at 20fps = 135ms;
    // 15ms vanished between two 50ms game frames so the GK stood still).
    private const val SAVE_OFFER_DURATION_MS = 135L

    // Phase 3 REVIVE-DIVE: the MID mouth split — a fused impact in the
    // LOWER half of the goal mouth dives (end 0.38h, keeper to ground),
    // the UPPER half keeps the reach (end 0.55h, standing save).
    // impactFrac 0 = crossbar, 1 = goal line. 0.5 is the geometric
    // midpoint of the mouth itself — TUNABLE, not a proven tactical
    // boundary; phone logs (GK_DIVE impactFrac) validate or move it.
    private const val DIVE_MID_SPLIT_FRACTION = 0.5f

    // No65-D14: the dive-family set is hoisted — it used to be built with
    // setOf(...) inside `if (accepted)` on EVERY accepted save (a fresh
    // HashSet per save on the hot path, against this file's
    // zero-allocation claim). Membership is unchanged.
    // Item 12 (B4): REBOUND_SAVE is OUT of this set — it used to re-arm
    // its own rebound window (lastSaveTimestamp) and re-enter recovery
    // on every accept, so the window never expired while second balls
    // kept coming. A rebound save is the END of a rebound, not a new
    // save: it sets neither the timestamp nor recovery.
    private val DIVE_FAMILY_ACTIONS = setOf(
        GoalkeeperAction.DIVE_LEFT,
        GoalkeeperAction.DIVE_RIGHT,
        GoalkeeperAction.DIVE_BOTTOM_LEFT,
        GoalkeeperAction.DIVE_BOTTOM_RIGHT,
        GoalkeeperAction.BLOCK_LEFT,
        GoalkeeperAction.BLOCK_RIGHT,
        GoalkeeperAction.JUMP_TOP_CENTER,
        GoalkeeperAction.JUMP_TOP_LEFT,
        GoalkeeperAction.JUMP_TOP_RIGHT,
        GoalkeeperAction.REACH_LEFT_CENTER,
        GoalkeeperAction.REACH_RIGHT_CENTER,
        GoalkeeperAction.CATCH_CENTER,
        GoalkeeperAction.REFLEX_CENTER,
        GoalkeeperAction.PARRY_BOTTOM_CENTER
    )

    // No64-D22: per-episode tracker for the recovery counter. The
    // recovery count increments only when the recovery target changes.
    // (The router keeps its own lastRoutedAction. No66-D9: the
    // PUNCH/CLAIM interception classification that used to live here
    // is removed — it double-counted the router's episode increments
    // into the same counter; the router is now the single writer of
    // interceptions.)
    @Volatile private var lastRecoveryTarget: RecoveryTarget? = null

    // Phase 3 REVIVE-DIVE: the 8-condition dive trigger. Returns
    // DIVE_LEFT/DIVE_RIGHT when every condition holds, else the input
    // action unchanged. Fail open by construction — any false condition
    // or any fault returns the input action; the trigger never
    // produces TRACK and never suppresses a save. No travel number is
    // baked in here: `reachable` comes from GoalMouthGeometry's
    // diveReachPx (gesture travel, coarse filter only — live dive
    // travel is asymmetric per side and neither side equals it).
    private fun divePromotionFor(
        action: GoalkeeperAction,
        decision: ThreatDecision,
        saveDecision: DetectionConfidenceEngine.SaveDecision,
        fused: DetectionFusionEngine.FusedShotHypothesis,
        mouth: GoalMouthGeometry.GoalMouth,
        keeperX: Float,
        keeperY: Float,
        width: Float,
        height: Float,
        // Curve fix (item 1c): the curved impact X at the same
        // 6-frame horizon as fused.impact (null = no bend measured
        // — the fused point is used unchanged).
        curvedImpactX: Float? = null
    ): GoalkeeperAction {
        try {
            // (1) SAVE — the confidence arbiter has decided this fused shot saves.
            if (saveDecision != DetectionConfidenceEngine.SaveDecision.SAVE) return action
            // (2) MID — evaluated-point ny in [0.40, 0.90). TOP/BOTTOM keep their arms.
            if (decision.heightBand != HeightBand.MID) return action
            // (3) MID side REACH — the router already chose a side save.
            if (action != GoalkeeperAction.REACH_LEFT_CENTER &&
                action != GoalkeeperAction.REACH_RIGHT_CENTER) return action
            // (4) FRAME mouth — height is needed for the Y split (geometry contract).
            if (!mouth.valid || mouth.source != GoalMouthGeometry.GoalMouthSource.FRAME) return action
            // (5) Positional fused shot inside the mouth — INTENT-only fused
            // shots carry impact (0f, 0f), "save, no aim point", and never dive.
            val positional = DetectionFusionEngine.ShotSource.TRAJECTORY in fused.sources ||
                DetectionFusionEngine.ShotSource.GAUGE in fused.sources
            if (!fused.isShot || !positional) return action
            // Curve fix (item 1c): the impact point tested here is
            // the fused LINEAR 6-frame point. A curling ball's true
            // 6-frame point is further toward the far post — test
            // the curved X (passed in, null = no bend measured)
            // so the dive is not refused / mis-aimed on a bend.
            // impactY stays the fused one: the bend is lateral.
            val impactX = curvedImpactX ?: fused.impactX
            if (!mouth.isInsideMouth(impactX, fused.impactY)) return action
            // (6) G7 reach gate — the dive target must exist, be valid, and
            // be within gesture dive reach of the real tracked keeper.
            val target = mouth.diveTargetFor(
                impactX, fused.impactY, keeperX, keeperY, width, height
            ) ?: return action
            if (!target.valid || !target.reachable) return action
            // (7) Goal-relative side must match the router's side (the
            // router's normX 0.33/0.66 split is a rough full-frame test;
            // the mouth split at goalCenterX is the goal-relative one).
            val diveAction = when {
                action == GoalkeeperAction.REACH_LEFT_CENTER && target.side == GoalMouthGeometry.DiveSide.LEFT ->
                    GoalkeeperAction.DIVE_LEFT
                action == GoalkeeperAction.REACH_RIGHT_CENTER && target.side == GoalMouthGeometry.DiveSide.RIGHT ->
                    GoalkeeperAction.DIVE_RIGHT
                else -> return action
            }
            // (8) Lower half of the mouth — the dive (end 0.38h) is the
            // lower save, the reach (end 0.55h) the standing higher one.
            // impactFrac 0 = crossbar, 1 = goal line (bounded [0, 1] by
            // the isInsideMouth check at (5) above).
            val impactFrac = (fused.impactY - mouth.goalTopY) / mouth.goalHeightPx
            if (!impactFrac.isFinite() || impactFrac < DIVE_MID_SPLIT_FRACTION) return action
            com.assistant.diagnostic.RuntimeLogger.log(
                "GK_DIVE promote=" + action + "->" + diveAction +
                    " impactFrac=" + impactFrac +
                    " distancePx=" + target.distancePx +
                    " reachable=" + target.reachable +
                    " side=" + target.side,
                "GOALKEEPER")
            return diveAction
        } catch (_: Throwable) {
            return action
        }
    }

    private fun evaluateOpponentShotTrajectory(
        decision: ThreatDecision,
        saveDecision: DetectionConfidenceEngine.SaveDecision,
        fused: DetectionFusionEngine.FusedShotHypothesis,
        mouth: GoalMouthGeometry.GoalMouth,
        keeperX: Float,
        keeperY: Float
    ) {
        val now = System.currentTimeMillis()
        if (now - lastShotEvaluationTimestamp < 90L) return // paced >= 90ms to eliminate 30/s GK flood
        lastShotEvaluationTimestamp = now

        val reboundWindowMs =
            (500L - (GoalkeeperRuntimeState.reactions.coerceIn(0, 100) * 2.5f)).toLong()

        if (RecoveryPositionEngine.recovering()) {
            if (recoveryFromSave &&
                System.currentTimeMillis() - lastSaveTimestamp >= reboundWindowMs
            ) {
                RecoveryPositionEngine.finishRecovery()
            } else if (!recoveryFromSave &&
                System.currentTimeMillis() >= rushRecoveryUntilMs
            ) {
                RecoveryPositionEngine.finishRecovery()
            }
        }

        GoalkeeperMetricsRegistry.triggerCount.incrementAndGet()

        com.assistant.diagnostic.RuntimeMetricsRegistry.goalkeeperTriggers.incrementAndGet()

        try {
            val screenWidthBase = capturedWidth
            val screenHeightBase = capturedHeight
            val hasRealGk = keeperX != 0f && keeperY != 0f
            val fingerDown = com.assistant.PhysicalTouchState.isDown(now)

                val recoveryTarget = RecoveryPredictionEngine.predict(decision)
                RecoveryAuthorityRegistry.recordTarget(recoveryTarget)

                when (recoveryTarget) {
                    RecoveryTarget.CENTER -> {
                        RecoveryAuthorityRegistry.centerRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.LEFT -> {
                        RecoveryAuthorityRegistry.leftRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.RIGHT -> {
                        RecoveryAuthorityRegistry.rightRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.GOAL_AREA -> {
                        RecoveryAuthorityRegistry.goalAreaRecoveries.incrementAndGet()
                    }
                }

                if (recoveryTarget != lastRecoveryTarget) {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "GK_RECOVERY target=" + recoveryTarget + "(RecoveryPredictionEngine)",
                        "GOALKEEPER")
                }

                val action = GoalkeeperActionRouter.route(decision)

                val ballPred = com.assistant.BallTrajectoryPredictor.current()
                val goalScene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null }
                val attackDirEval = try {
                    com.assistant.FrameAssembler.current()?.attackDirection
                        ?: com.assistant.AttackAxisModel.directionIfConfident()
                } catch (_: Throwable) { 0 }
                val keeperGoalBoundResult = GoalBoundBallEngine.goalBoundToLine(
                    ballPred.currentX, ballPred.currentY,
                    ballPred.velocityX, ballPred.velocityY, ballPred.valid,
                    goalScene?.goalLeftX ?: 0f, goalScene?.goalRightX ?: 0f,
                    goalScene?.goalDetected ?: false,
                    goalScene?.goalBottomY ?: 0f,
                    screenWidthBase, screenHeightBase,
                    ballPred.accelerationX, ballPred.accelerationY,
                    goalTopY = goalScene?.goalTopY ?: 0f,
                    attackDirection = attackDirEval
                )
                val goalBound = keeperGoalBoundResult.goalBound
                val isLandscapeEval = screenWidthBase > screenHeightBase
                val towardGoalAxis = if (isLandscapeEval) {
                    if (attackDirEval >= 0) ballPred.velocityX < -2f else ballPred.velocityX > 2f
                } else {
                    ballPred.velocityY > 0f
                }
                val ballInFlightTowardGoal = ballPred.valid && towardGoalAxis && ballPred.speed >= 2f
                val promotedAction =
                    if (goalBound && (action == GoalkeeperAction.TRACK || action == GoalkeeperAction.CATCH_CENTER)) {
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    } else if (goalBound && action == GoalkeeperAction.RUSH_OUT &&
                        !decision.isOneVsOne && decision.direction == ShotDirection.LONG_BALL) {
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    } else if (goalBound && action == GoalkeeperAction.RUSH_OUT &&
                        decision.isOneVsOne && decision.direction == ShotDirection.CENTER &&
                        decision.zone == ThreatZone.GOAL_AREA && ballInFlightTowardGoal) {
                        GoalkeeperActionRouter.route(decision.copy(priority = 100, isOneVsOne = false))
                    } else {
                        action
                    }

                if (promotedAction != action) {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "GK_PROMOTE action=" + action + "->" + promotedAction +
                            " goalBound=" + goalBound +
                            " lineY=" + keeperGoalBoundResult.goalLineY +
                            " lineX=" + keeperGoalBoundResult.predictedXAtLine +
                            " ttlFrames=" + keeperGoalBoundResult.timeToLineFrames,
                        "GOALKEEPER")
                }

                val effectiveSaveDecision =
                    if (goalBound && promotedAction in DIVE_FAMILY_ACTIONS &&
                        (action == GoalkeeperAction.TRACK || action == GoalkeeperAction.CATCH_CENTER || action == GoalkeeperAction.RUSH_OUT)
                    ) {
                        DetectionConfidenceEngine.SaveDecision.SAVE
                    } else {
                        saveDecision
                    }

                val curvedImpactX = if (ballPred.valid) {
                    GoalBoundBallEngine.curvedXAt(
                        ballPred.currentX, ballPred.velocityX, ballPred.accelerationX, 6f
                    )
                } else null
                val diveAction = divePromotionFor(
                    promotedAction, decision, effectiveSaveDecision, fused, mouth,
                    keeperX, keeperY, screenWidthBase, screenHeightBase,
                    curvedImpactX
                )

                val confidenceAction = when {
                    effectiveSaveDecision == DetectionConfidenceEngine.SaveDecision.SAVE &&
                        diveAction == GoalkeeperAction.TRACK ->
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    effectiveSaveDecision != DetectionConfidenceEngine.SaveDecision.SAVE &&
                        diveAction in DIVE_FAMILY_ACTIONS ->
                        GoalkeeperAction.TRACK
                    else -> diveAction
                }

                val recoveryVector: FloatArray? =
                    if (hasRealGk && !fingerDown && confidenceAction == GoalkeeperAction.TRACK && RecoveryPositionEngine.recovering()) {
                        val joyX = screenWidthBase * com.assistant.ControlMappingTrainer.joystickCenterX()
                        val joyY = screenHeightBase * com.assistant.ControlMappingTrainer.joystickCenterY()
                        RecoveryVectorEngine.vectorForTarget(
                            recoveryTarget,
                            goalScene?.goalLeftX ?: 0f, goalScene?.goalRightX ?: 0f,
                            screenWidthBase, screenHeightBase, joyX, joyY
                        )
                    } else {
                        null
                    }

                // Only trigger REBOUND_SAVE when keeper is actually visible; never fire blind ghosts.
                val rawFinalAction =
                    if (hasRealGk && GoalkeeperRuntimeState.enabled && System.currentTimeMillis() - lastSaveTimestamp < reboundWindowMs) {
                        GoalkeeperAction.REBOUND_SAVE
                    } else if (recoveryVector != null) {
                        GoalkeeperAction.RECOVER
                    } else {
                        confidenceAction
                    }

                // GHOST-TOUCH ELIMINATION GATE (BEFORE ContributionRegistry.offer):
                // 1. Cross claims / punches / aerials / rebounds / recoveries ALWAYS require a visible keeper.
                // 2. Shot saves require either a visible keeper OR a detected goal + corroborated fused shot (>= 0.65).
                // 3. Never fire over an active user finger.
                val strongBlindShot = (goalScene?.goalDetected == true) && fused.isShot && fused.confidence >= 0.65f
                val gkEvidenceOk = when (rawFinalAction) {
                    GoalkeeperAction.TRACK -> false
                    GoalkeeperAction.CLAIM_CROSS,
                    GoalkeeperAction.PUNCH_CROSS,
                    GoalkeeperAction.AERIAL_CLAIM,
                    GoalkeeperAction.REBOUND_SAVE,
                    GoalkeeperAction.RECOVER,
                    GoalkeeperAction.RUSH_OUT -> hasRealGk
                    else -> hasRealGk || strongBlindShot
                }
                val strictGkBlocked = com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly &&
                    !com.assistant.hub.ButtonHubCoordinator.isManualGkArmed()
                val manualGkArmed = com.assistant.hub.ButtonHubCoordinator.isManualGkArmed()
                val finalAction = if (!strictGkBlocked && gkEvidenceOk && (!fingerDown || manualGkArmed)) rawFinalAction else GoalkeeperAction.TRACK

                when {
                    finalAction == GoalkeeperAction.BLOCK_LEFT || finalAction == GoalkeeperAction.BLOCK_RIGHT ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.PANIC)
                    finalAction in DIVE_FAMILY_ACTIONS || finalAction == GoalkeeperAction.REBOUND_SAVE ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.SAVE)
                    finalAction == GoalkeeperAction.PUNCH_CROSS || finalAction == GoalkeeperAction.CLAIM_CROSS ||
                        finalAction == GoalkeeperAction.AERIAL_CLAIM ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.CROSS)
                    finalAction == GoalkeeperAction.RECOVER ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.RECOVERY)
                    finalAction == GoalkeeperAction.RUSH_OUT ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.THREAT)
                    else ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.TRACKING)
                }

                val accepted = if (finalAction == GoalkeeperAction.TRACK) {
                    false
                } else {
                    val vector = if (finalAction == GoalkeeperAction.RECOVER) {
                        recoveryVector ?: GoalkeeperExecutionEngine.vectorFor(
                            finalAction,
                            screenWidthBase,
                            screenHeightBase
                        )
                    } else {
                        GoalkeeperExecutionEngine.vectorFor(
                            finalAction,
                            screenWidthBase,
                            screenHeightBase
                        )
                    }

                    val positioningBias =
                        if (finalAction == GoalkeeperAction.RECOVER) 0f
                        else ((GoalkeeperRuntimeState.positioning.coerceIn(0, 100) - 50) / 50f) *
                            (minOf(screenWidthBase, screenHeightBase) * 0.03f)

                    executionCoordinates[0] = vector[0]
                    executionCoordinates[1] = (vector[1] + positioningBias).coerceIn(0f, screenHeightBase)
                    executionCoordinates[2] = vector[2]
                    executionCoordinates[3] = (vector[3] + positioningBias).coerceIn(0f, screenHeightBase)

                    // Re-aim dive endpoint along the UNIT direction from keeper -> predicted crossing
                    // projected onto the compact joystick deflection radius (NEVER overwrite joystick
                    // coordinates with raw pitch goal-mouth coordinates!).
                    if (finalAction == GoalkeeperAction.DIVE_LEFT ||
                        finalAction == GoalkeeperAction.DIVE_RIGHT ||
                        finalAction == GoalkeeperAction.DIVE_BOTTOM_LEFT ||
                        finalAction == GoalkeeperAction.DIVE_BOTTOM_RIGHT
                    ) {
                        if (goalBound && ballPred.valid && hasRealGk) {
                            val joyMaxR = (com.assistant.execution.DispatchBounds.maxDragPx
                                ?: (minOf(screenWidthBase, screenHeightBase) * 0.095f)).coerceIn(20f, 36f)
                            val aimPitchX: Float
                            val aimPitchY: Float
                            if (isLandscapeEval) {
                                val spanTop =
                                    if (goalScene?.goalDetected == true && goalScene.goalBottomY > goalScene.goalTopY) goalScene.goalTopY
                                    else screenHeightBase * GoalBoundBallEngine.GOAL_AREA_LEFT_FRACTION
                                val spanBottom =
                                    if (goalScene?.goalDetected == true && goalScene.goalBottomY > goalScene.goalTopY) goalScene.goalBottomY
                                    else screenHeightBase * GoalBoundBallEngine.GOAL_AREA_RIGHT_FRACTION
                                aimPitchX = keeperGoalBoundResult.goalLineY
                                aimPitchY = keeperGoalBoundResult.predictedXAtLine.coerceIn(spanTop, spanBottom)
                            } else {
                                val spanLeft =
                                    if (goalScene?.goalDetected == true) goalScene.goalLeftX
                                    else screenWidthBase * GoalBoundBallEngine.GOAL_AREA_LEFT_FRACTION
                                val spanRight =
                                    if (goalScene?.goalDetected == true) goalScene.goalRightX
                                    else screenWidthBase * GoalBoundBallEngine.GOAL_AREA_RIGHT_FRACTION
                                aimPitchX = keeperGoalBoundResult.predictedXAtLine.coerceIn(spanLeft, spanRight)
                                aimPitchY = keeperGoalBoundResult.goalLineY
                            }
                            val adx = aimPitchX - keeperX
                            val ady = aimPitchY - keeperY
                            val alen = hypot(adx.toDouble(), ady.toDouble()).toFloat()
                            if (alen.isFinite() && alen > 2f) {
                                executionCoordinates[2] = (executionCoordinates[0] + (adx / alen) * joyMaxR).coerceIn(0f, screenWidthBase - 1f)
                                executionCoordinates[3] = (executionCoordinates[1] + (ady / alen) * joyMaxR).coerceIn(0f, screenHeightBase - 1f)
                            }
                        }
                    }

                    val saveDurationMs = antiLatency.cleanseDuration(SAVE_OFFER_DURATION_MS, isDiscreteTap = false)

                    ContributionRegistry.offer(
                        ExecutionRequest(
                            source = ExecutionSource.GOALKEEPER,
                            phase = finalAction.ordinal,
                            actionClass = com.assistant.runtime.ActionClass.KEEPER,
                            engine = GoalkeeperExecutionEngine.engineNameFor(finalAction),
                            startX = executionCoordinates[0],
                            startY = executionCoordinates[1],
                            endX = executionCoordinates[2],
                            endY = executionCoordinates[3],
                            duration = saveDurationMs,
                            buttonHubTriggered = manualGkArmed,
                            bypassOverFinger = manualGkArmed
                        )
                    )
                }

                if (accepted) {
                    // No64-D28: this counts bus-accepted OFFERS, not
                    // dispatched gestures — a cooling-dropped offer still
                    // counts here. The snapshot labels it SaveOffers.
                    // There is no dispatch-confirmation signal at this site,
                    // so no confirmed-dispatch count is invented.
                    GoalkeeperMetricsRegistry.saveAttempts.incrementAndGet()
                    // Item 12 (C5): the accept log names keeper
                    // visibility — a save offered while the keeper is
                    // not visible is a blind offer, and the log must
                    // say so instead of counting it silently.
                    val gkScene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null }
                    val keeperVisible = gkScene != null && gkScene.goalkeeperX != 0f && gkScene.goalkeeperY != 0f
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "GK_SAVE accepted action=" + finalAction + " keeperVisible=" + keeperVisible,
                        "GOALKEEPER")
                    if (finalAction in DIVE_FAMILY_ACTIONS) {
                        // LOGGAPS: GK_DIVE execution log — the v268 log pass
                        // proved dives ARE accepted (152 GK_SAVE DIVE_*) but
                        // the GK_DIVE marker never fires (the only GK_DIVE
                        // line is the promote log). DIVE_* only: BLOCK/JUMP/
                        // REACH/CATCH/REFLEX/PARRY share this family but are
                        // not dives. Logs the accepted offer, not a
                        // confirmed gesture — no dispatch-confirmation
                        // signal exists at this site (No64-D28).
                        if (finalAction.name.startsWith("DIVE")) {
                            com.assistant.diagnostic.RuntimeLogger.log(
                                "GK_DIVE accepted action=" + finalAction + " keeperVisible=" + keeperVisible,
                                "GOALKEEPER")
                        }
                        lastSaveTimestamp = System.currentTimeMillis()
                        recoveryFromSave = true
                        // No64-D16: an accepted dive-family save enters
                        // recovery — RECOVERY then spans the rebound window
                        // (finished at the top of the next evaluation, or
                        // when the next decision is TRACK). Q65-6 (batch 5b)
                        // fixed the torn-read caveat that used to sit here:
                        // begin/finish + the state transition are now one
                        // atomic step under the shared monitor.
                        RecoveryPositionEngine.beginRecovery()
                    } else if (finalAction == GoalkeeperAction.RUSH_OUT) {
                        // Item 12 (B5): a rush leaves the keeper high up
                        // the pitch — enter recovery so the RECOVER offer
                        // walks him back to the line. No save timestamp:
                        // a rush is not a save and must not arm the
                        // REBOUND_SAVE override. The recovery ends on
                        // rushRecoveryUntilMs (top of this function).
                        recoveryFromSave = false
                        rushRecoveryUntilMs = System.currentTimeMillis() + reboundWindowMs
                        RecoveryPositionEngine.beginRecovery()
                    }
                    // Item 12 (A14): BLOCK is only ever produced by the
                    // router's PANIC arm, so an accepted BLOCK is a panic
                    // save by construction — count it here, at accept,
                    // not at route (the router's increment counted
                    // cooling-dropped BLOCKs too).
                    if (finalAction == GoalkeeperAction.BLOCK_LEFT || finalAction == GoalkeeperAction.BLOCK_RIGHT) {
                        GoalkeeperMetricsRegistry.panicSaves.incrementAndGet()
                    }
                }

                // No66-D9: classify the accepted action for the panic-save
                // counter only. The PUNCH/CLAIM interception arm that used
                // to live here is removed: it wrote interceptions from a
                // second tracker (lastClassifiedAction) while the router
                // writes the same counter from lastRoutedAction, so one
                // PUNCH/CLAIM episode incremented Intercept twice — once
                // per tracker. The router is now the single writer of
                // interceptions (episode-gated, no64-D22); panicSaves is
                // not a feedback counter and stays per-accept, as before.
                if (accepted && finalAction == GoalkeeperAction.REBOUND_SAVE) {
                    if (com.assistant.SmartAssistRepository.panicActive()) {
                        GoalkeeperMetricsRegistry.panicSaves.incrementAndGet()
                    }
                }


            // No64-D22: recoveryCount counts recovery-target EPISODES, not
            // trajectory evaluations — it used to increment on every call.
            if (recoveryTarget != lastRecoveryTarget) {
                lastRecoveryTarget = recoveryTarget
                GoalkeeperMetricsRegistry.recoveryCount.incrementAndGet()
            }
        } finally {
            // No64-D16: do not clobber RECOVERY — the save path's finally
            // used to transition to IDLE unconditionally, which would undo
            // beginRecovery() in the same call. While recovering, the state
            // is restored to RECOVERY after each evaluation (the top of the
            // next evaluation transitions to SAVE, so without this the state
            // would read SAVE between evaluations instead of RECOVERY).
            // Q65-6 (batch 5b): the recovering() read + transition pair
            // runs under the shared GoalkeeperStateMachine monitor, so a
            // concurrent begin/finish cannot land between the read and the
            // transition and clobber the restore.
            synchronized(GoalkeeperStateMachine) {
                if (RecoveryPositionEngine.recovering()) {
                    GoalkeeperStateMachine.transition(GoalkeeperState.RECOVERY)
                } else {
                    GoalkeeperStateMachine.transition(GoalkeeperState.IDLE)
                }
            }
        }
    }
}
