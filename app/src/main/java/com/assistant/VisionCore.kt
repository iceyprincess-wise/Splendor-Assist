package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
import java.util.Locale

object VisionCore {

    // LIGHTWEIGHT-2C: per-engine ping parameter (Splendor's design — no
    // separate latency/net engine). NetProbeEngine is deleted in 2C; VisionCore
    // carries its own RTT value. Default 0f = never measured, so
    // effectivePingMs() falls back to DEFAULT_PING_MS (15.0f) exactly as
    // before the first probe.
    @Volatile var networkRttMs: Float = 0f

    // LIGHTWEIGHT-2E2 (2d): the measured offside line in original frame
    // coords (last defender x along the attack axis; 0f = unset).
    // VisionCore sets it every frame in the offside block below;
    // FrameAssembler copies it onto RuntimeFrame so the through-pass
    // gate can fire. Written on the vision thread, read on the frame
    // thread — @Volatile like the other cross-thread params.
    @Volatile var offsideLineX: Float = 0f

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "VisionCore",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 20f
    )

    @Volatile private var hudFrameCounter: Long = 0L
    @Volatile private var cachedPitchModel: com.assistant.vision.PitchColorModel.PitchModel? = null
    @Volatile private var cachedRadarState: com.assistant.vision.RadarDetector.RadarState? = null
    @Volatile private var goalFrameCounter: Long = 0L
    @Volatile private var lastGoalReaderMs: Long = 0L
    @Volatile private var cachedReaderGoal: GoalDetectionResult? = null

    fun resetCaches() {
        hudFrameCounter = 0L
        cachedPitchModel = null
        cachedRadarState = null
        goalFrameCounter = 0L
        lastGoalReaderMs = 0L
        cachedReaderGoal = null
    }

    fun process(
        frame: FrameNormalizer.NormalizedFrame
    ): GameStateSnapshot {

        // B7: real frame-time measurement — the vision latency producer.
        // process() IS the frame processing; its wall time is the latency
        // VisionLatencyMonitor.update() was waiting for (Q68-57: measure,
        // never derive from FPS). Reported on both exits below.
        val processStartedNanos = System.nanoTime()

        // Pure-heuristic scene understanding (<0.2ms, zero ML/TFLite, zero OCR):
        // adaptive pitch colour model, bottom-center radar, and live-match screen state.
        // At 60 FPS capture, once LIVE_MATCH is locked, run every 2nd frame (30 Hz)
        // and immediately on frame 0 or any non-LIVE_MATCH frame to trim CPU contention.
        val tPitchHud = System.nanoTime()
        val hudTick = hudFrameCounter++
        val lockedLive = try { com.assistant.vision.MatchScreenClassifier.isLiveMatch() } catch (_: Throwable) { false }
        val prevPitch = cachedPitchModel
        val pitchModel = if (lockedLive && prevPitch != null && (hudTick and 1L) == 1L) {
            prevPitch
        } else {
            val analyzed = try {
                com.assistant.vision.PitchColorModel.analyze(
                    frame.buffer, frame.width, frame.height, frame.rowStride, frame.pixelStride
                )
            } catch (_: Throwable) { com.assistant.vision.PitchColorModel.PitchModel() }
            val radar = try {
                com.assistant.vision.RadarDetector.detect(
                    frame.buffer, frame.width, frame.height, frame.rowStride, frame.pixelStride, analyzed
                )
            } catch (_: Throwable) { com.assistant.vision.RadarDetector.RadarState() }
            try {
                com.assistant.vision.MatchScreenClassifier.classify(
                    frame.buffer, frame.width, frame.height, frame.rowStride, frame.pixelStride, analyzed, radar
                )
            } catch (_: Throwable) { }
            cachedPitchModel = analyzed
            cachedRadarState = radar
            analyzed
        }
        recordReader("pitchHud", tPitchHud)

        // Phase 0 (all-round upgrade plan): per-reader timing. Each
        // reader/engine group below is timed into VisionStageProfiler
        // (recordReader, beside reportVisionLatency) — no new logging
        // system, no behaviour change.
        val tPreprocess = System.nanoTime()
        val blobs =
            VisionPreprocessor.process(frame)
        recordReader("preprocess", tPreprocess)

        val tFilter = System.nanoTime()
        val filteredBlobs =
            NoiseFilter.filter(blobs)
        recordReader("filter", tFilter)

val tBallCandidate = System.nanoTime()
val lastPred = try { BallTrajectoryPredictor.current() } catch (_: Throwable) { null }
val lastVel = if (lastPred != null && lastPred.valid) Pair(lastPred.velocityX, lastPred.velocityY) else null
val heuristicCandidate =
    BallCandidateEngine.select(
        filteredBlobs,
        // Batch 6b: temporal prior from the detector's last lock-on + velocity extrapolation.
        BallDetector.lastKnownPosition(),
        lastVel
    )
recordReader("ballCandidate", tBallCandidate)

val ballCandidate = heuristicCandidate

val tBallDetect = System.nanoTime()
val ball =
    BallDetector.detect(
        ballCandidate
    )
recordReader("ballDetect", tBallDetect)

// Batch 6e (carried from 6d File 438): ConfidenceHeatmap.update() had
// zero callers, so the `confidence` field in the heatmap state was
// permanently 0f while RuntimePerformanceCoordinator reads it into the
// live performance state. Feed it the ball detection confidence of
// this frame — the per-frame detection confidence. Full-vision path
// only; under CRITICAL memory the ball-only path runs instead and the
// field keeps its last value.
ConfidenceHeatmap.update(ball.confidence)

// L1 (batch 1): CRITICAL memory — the ball-only path. This is the first
// live caller of MemoryCaptureGateEngine.shouldSkipFullVision() (zero
// callers before this round). Full VisionCore is skipped: only the ball
// (+ goal in BALL_GOAL mode, + players in BALL_PLAYERS mode) is
// detected, the ball is published so the keeper scan + FrameAssembler
// trust path stay live, and the world store keeps its last full-vision
// values (stale possession under CRITICAL is the documented trade-off —
// better than dropping vision entirely). D1: capture is NOT slowed;
// this path is strictly cheaper than full vision.
if (MemoryCaptureGateEngine.shouldSkipFullVision()) {
    val tBallOnly = System.nanoTime()
    val ballOnlyState = processBallOnly(filteredBlobs, ball, frame.width.toFloat(), frame.height.toFloat(), frame)
    recordReader("ballOnly", tBallOnly)
    reportVisionLatency(processStartedNanos)
    return ballOnlyState
}

val tGoal = System.nanoTime()
val goal = detectGoal(frame, filteredBlobs, ball)
recordReader("goal", tGoal)

// L2 (batch 1): anchor the detected goal to its posts. The calibration
// is stored in GoalPostCalibrationEngine.latest() for the keeper router.
// Item 12 (C10): the blobs are in FRAME coordinates, so the
// calibration must be checked against the frame's own size — the
// 1650x720 fallback made a real frame's posts read outside-frame.
GoalPostCalibrationEngine.calibrate(
    goal,
    frame.width.toFloat(),
    frame.height.toFloat()
)

val tField = System.nanoTime()
val field =
    FieldLineDetector.detect(
        filteredBlobs
    )
recordReader("field", tField)

val tMotion = System.nanoTime()
val motion =
    MotionTracker.update(
        ball
    )
recordReader("motion", tMotion)

// LIGHTWEIGHT-2E3: bridge deleted — the trust stamps live here now,
// beside MotionTracker.update, guarded by the same detection check
// publish() used to do. Without the stamp, ballTrust() decays to zero
// and the trusted gate locks the contributor stack out.
if (ball.detected && ball.observed) {
    try { VisionTrust.stampBall(ball.confidence.coerceIn(0f, 1f)) } catch (_: Throwable) {}
    try { VisionTrust.pushMotion(motion.velocityX, motion.velocityY) } catch (_: Throwable) {}
}

// Read controlled-player ring BEFORE PlayerDetector so JerseyColorSegmentation
// can anchor USER kit colour directly from the controlled player's torso blob
// on any strip (white, red, black, yellow, navy, etc.) with zero ML/TFLite.
val tRing = System.nanoTime()
val ringRead: ControlledRingReader.RingRead? = try {
    ControlledRingReader.read(frame.buffer, frame.width, frame.height, frame.rowStride, frame.pixelStride)
} catch (_: Throwable) { null }
recordReader("ring", tRing)
try {
    JerseyColorSegmentation.observePitchFrameBlobs(
        filteredBlobs, ringRead, frame.width, frame.height, pitchModel
    )
} catch (_: Throwable) { }

val tPlayers = System.nanoTime()
val heuristicPlayers =
    PlayerDetector.detect(filteredBlobs)
recordReader("players", tPlayers)

val isDashing = ringRead?.state == ControlledRingReader.RingState.CYAN
val heuristicPlayersWithRing = try {
    ControlledRingReader.mergeInto(
        heuristicPlayers,
        ringRead,
        frame.height.toFloat()
    )
} catch (_: Throwable) { heuristicPlayers }

val players = heuristicPlayersWithRing

val tKeeper = System.nanoTime()
val heuristicGoalkeeper =
    GoalkeeperDetector.detect(
        filteredBlobs
    )
recordReader("keeper", tKeeper)

val goalkeeper = heuristicGoalkeeper

val tFusion = System.nanoTime()
val state =
    GameStateFusion.fuse(
        ball,
        motion,
        players,
        goalkeeper,
        goal,
        field
    )
recordReader("fusion", tFusion)

val tSceneTracker = System.nanoTime()
SceneTracker.update(
    state,
    players
)
recordReader("sceneTracker", tSceneTracker)

  val scene =
      SceneTracker.current()


  val tEnginesDef = System.nanoTime()
  val ownership =
      BallOwnershipEngine.compute(
          ball,
          scene
      )

  val possession =
      BallPossessionEngine.compute(
          ownership
      )

  val attacker =
      ActiveAttackerEngine.compute(
          scene,
          possession
      )

  // The possession attacker is ours; defense needs the observed opponent owner.
  val defensiveAttacker = if (ownership.hasOwner && ownership.owner?.isUserTeam == false)
      ActiveAttackerResult(true, ownership.owner, ownership.ownerIndex)
      else attacker
  val defender = ActiveDefenderEngine.compute(scene, defensiveAttacker)
  AttackAxisModel.observe(scene, possession.hasPossession, frame.width.toFloat())

  val formation =
      FormationEngine.estimate(
          scene
      )

  val teamShape =
      TeamShapeEngine.compute(
          scene
      )

  val defensiveLine =
      DefensiveLineEngine.compute(
          scene
      )

  // L13 (batch 1): the user line + the tight defensive stance. This is
  // computeUserLine's first live caller (zero callers before this round).
  // The stance is stored on the world state for FrameAssembler; the
  // D14 tight-line/tight-midfield clamps live in DefensiveStanceProducer.
  val userLine =
      DefensiveLineEngine.computeUserLine(
          scene
      )

  val defensiveStance =
      DefensiveStanceProducer.compute(
          userLine,
          ball.x,
          com.assistant.vision.CameraProfile.captureWidthOrFallback()
      )

  // B4: the low-block wiring — the FIRST live caller of
  // LowBlockContainmentEngine (zero callers before this round). The
  // defenders are our tracked players; the movements are published to
  // the world store (frame → DefenseContributor). Queue item 9 (L2)
  // resolved QD-3: the engine is X-axis now, and its own active flag
  // (not list non-emptiness) drives the frame gate.
  // Our goal on the X axis — MarkingEngine convention: the detected
  // goal centre when a goal is detected, else the attack-direction
  // edge (attacking left puts our goal at the right edge). Neither
  // available → ownGoalKnown=false → the engine holds position
  // rather than shaping a line at a guessed side.
  val ownGoalX: Float
  val ownGoalKnown: Boolean
  run {
      val attackDir = AttackAxisModel.directionIfConfident()
      when {
          scene.goalDetected -> {
              ownGoalX = (scene.goalLeftX + scene.goalRightX) * 0.5f
              ownGoalKnown = true
          }
          attackDir < 0 -> {
              ownGoalX = com.assistant.vision.CameraProfile.captureWidthOrFallback()
              ownGoalKnown = true
          }
          attackDir > 0 -> {
              ownGoalX = 0f
              ownGoalKnown = true
          }
          else -> {
              ownGoalX = 0f
              ownGoalKnown = false
          }
      }
  }
  val lowBlockDefenders = scene.trackedPlayers.filter { it.isUserTeam }
  val lowBlockResult = if (lowBlockDefenders.isEmpty()) {
      DefensiveContainmentResult(emptyList(), active = false)
  } else {
      LowBlockContainmentEngine.applyLowBlockContainment(
          ball.x,
          ball.y,
          com.assistant.vision.CameraProfile.captureWidthOrFallback(),
          com.assistant.vision.CameraProfile.captureHeightOrFallback(),
          lowBlockDefenders.map { Pair(it.x, it.y) },
          ownGoalX = ownGoalX,
          ownGoalKnown = ownGoalKnown
      )
  }
  val lowBlockMovements =
      lowBlockResult.movements.mapIndexed { index, target ->
          com.assistant.runtime.LowBlockMovement(
              defenderId = lowBlockDefenders[index].id,
              targetX = target.first,
              targetY = target.second
          )
      }

  // L14 (batch 1): the tracked defender's home on the tight line. The
  // stopper anchor in DefenseContributor reads it off the frame.
  val defenderHome =
      run {
          val trackedDef = defender.defender
          if (defender.found && trackedDef != null) {
              HomePositionProducer.homePosition(
                  trackedDef.y,
                  userLine,
                  com.assistant.vision.CameraProfile.captureWidthOrFallback(),
                  com.assistant.vision.CameraProfile.captureHeightOrFallback()
              )
          } else HomePosition(false)
      }
  recordReader("enginesDef", tEnginesDef)

  val tEnginesLanes = System.nanoTime()
  val offensiveLine =
      OffensiveLineEngine.compute(
          scene
      )

  val occupancy =
      SpaceOccupancyEngine.compute(
          scene,
          frame.width.toFloat(),
          frame.height.toFloat()
      )

  val pressure =
      PressureFieldEngine.compute(
          scene,
          frame.width.toFloat(),
          frame.height.toFloat()
      )

  val tacticalMapResult =
      TacticalMapGenerationEngine.compute(
          scene,
          occupancy,
          pressure,
          teamShape
      )

  val defensiveCompactnessResult =
      DefensiveCompactnessEngine.compute(
          scene,
          defensiveLine,
          teamShape
      )

  // Midfield (queue item 5, batch midfield): the measured midfield
  // line (middle band of user players, between the user line's back
  // edge and the offensive mean) + its compactness over the band
  // players only. Both edges exist by here (userLine above,
  // offensiveLine above); the compactness call sits next to the
  // defensive one, same cadence (every frame, unconditional).
  val midfieldLine =
      MidfieldLineEngine.compute(
          scene,
          userLine,
          offensiveLine
      )

  val midfieldCompactnessResult =
      MidfieldCompactnessEngine.compute(
          scene,
          midfieldLine,
          TeamShapeEngine.computeFor(
              MidfieldLineEngine.bandPlayers(scene, userLine, offensiveLine)
          )
      )

  val wingOverloadDetectionResult =
      WingOverloadDetectionEngine.compute(
          scene
      )

  val centralOverloadDetectionResult =
      CentralOverloadDetectionEngine.compute(
          scene
      )

  val passingGraph =
      PassingLaneGraphEngine.build(
          scene,
          pressure
      )

  val throughBallAnalysis =
      if (!InterceptionRuntimeRegistry.armed) ThroughBallLaneAnalysis() else ThroughBallLaneAnalysisEngine.analyze(
          passingGraph
      )

  val crossingLaneAnalysis =
      if (!InterceptionRuntimeRegistry.armed) {
          // No67-D24: publish the empty result so the snapshot does not
          // keep reporting the last armed period's lanes.
          CrossingLaneAnalysisEngine.reset()
          CrossingLaneAnalysis()
      } else CrossingLaneAnalysisEngine.analyze(
          passingGraph
      )

  val shootingLaneAnalysis =
      if (!InterceptionRuntimeRegistry.armed) ShootingLaneAnalysis() else ShootingLaneAnalysisEngine.analyze(
          scene,
          passingGraph
      )

  val blockedLanePredictionAnalysis =
      if (!InterceptionRuntimeRegistry.armed) BlockedLanePredictionAnalysis() else BlockedLanePredictionEngine.analyze(
          passingGraph
      )

  val defenderInterceptionPredictionAnalysis =
      if (!InterceptionRuntimeRegistry.armed) DefenderInterceptionPredictionAnalysis() else DefenderInterceptionPredictionEngine.analyze(
          scene,
          passingGraph
      )

  val openSpaceDetectionResult =
      if (!InterceptionRuntimeRegistry.armed) OpenSpaceDetectionResult() else OpenSpaceDetectionEngine.analyze(
          occupancy,
          pressure,
          frame.width.toFloat(),
          frame.height.toFloat()
      )

  val receiverRankingResult =
      if (!InterceptionRuntimeRegistry.armed) ReceiverRankingResult() else ReceiverRankingEngine.analyze(
          passingGraph
      )

  val runPredictionResult =
      if (!InterceptionRuntimeRegistry.armed) RunPredictionResult() else RunPredictionEngine.analyze(
          scene
      )

  val overlapDetectionResult =
      if (!InterceptionRuntimeRegistry.armed) OverlapDetectionResult() else OverlapDetectionEngine.analyze(
          runPredictionResult
      )

  val counterattackDetectionResult =
      if (!InterceptionRuntimeRegistry.armed) CounterattackDetectionResult() else CounterattackDetectionEngine.analyze(
          scene,
          teamShape,
          offensiveLine
      )

  val fastBreakDetectionResult =
      FastBreakDetectionEngine.analyze(
          scene
      )

  val pressingRecognitionResult =
      PressingRecognitionEngine.analyze(
          pressure,
          defensiveCompactnessResult,
          formation,
          // No68-I-D24: pressing is judged at the ball, not by the mean of
          // the whole field (the mean is inverted — see the engine).
          ballX = scene.trackedBallX,
          ballY = scene.trackedBallY,
          frameWidth = frame.width.toFloat(),
          frameHeight = frame.height.toFloat(),
          ballVisible = scene.trackedBallVisible
      )

  val counterPressRecognitionResult =
      CounterPressRecognitionEngine.analyze(
          scene,
          possession,
          pressure,
          frameWidth = frame.width.toFloat(),
          frameHeight = frame.height.toFloat()
      )

  val buildUpRecognitionResult =
      BuildUpRecognitionEngine.analyze(
          formation,
          teamShape,
          passingGraph
      )

  val possessionStyleRecognitionResult =
      PossessionStyleRecognitionEngine.analyze(
          possession,
          passingGraph,
          pressure
      )
  recordReader("enginesLanes", tEnginesLanes)

  val tEnginesTactical = System.nanoTime()
  val pulseProfile = try { RuntimePulseEngine.snapshot() } catch (_: Throwable) { EngineLatencyProfile() }
  val runAnalytics = GameCoexistenceGovernor.shouldRunAnalytics() && !pulseProfile.shedNonGameplay
  val prevWorld = Phase3WorldStateStore.current()
  val tacticalAnalyticsResult =
      if (runAnalytics) {
          TacticalAnalyticsEngine.analyze(
              tacticalMapResult,
              defensiveCompactnessResult,
              wingOverloadDetectionResult,
              centralOverloadDetectionResult,
              pressingRecognitionResult,
              counterPressRecognitionResult,
              buildUpRecognitionResult,
              possessionStyleRecognitionResult
          )
      } else {
          // Under RED / CPU / memory pressure skip non-critical analytics pass;
          // retain previous learning snapshot cleanly so eFootball keeps the cores.
          TacticalAnalyticsResult()
      }

  val tacticalBehaviorRecognitionResult =
      if (runAnalytics) {
          TacticalBehaviorRecognitionEngine.analyze(
              tacticalAnalyticsResult,
              formation,
              teamShape
          )
      } else TacticalBehaviorRecognitionResult()

      val previousTemporalMemory = prevWorld.temporalMemoryState

      val temporalMemoryState =
          if (runAnalytics) {
              TemporalMemoryEngine.update(
                  previousTemporalMemory,
                  tacticalBehaviorRecognitionResult.confidence
              )
          } else previousTemporalMemory

  val tacticalIntelligenceResult =
      if (runAnalytics) {
          TacticalIntelligenceEngine.analyze(
              tacticalAnalyticsResult,
              tacticalBehaviorRecognitionResult,
              state,
              temporalMemoryState,
              tacticalMapResult
          )
      } else prevWorld.tacticalIntelligenceResult

      val opponentBehaviourLearningResult =
          if (runAnalytics) {
              OpponentBehaviourLearningEngine.analyze(
                  tacticalIntelligenceResult,
                  state,
                  temporalMemoryState
              )
          } else prevWorld.opponentBehaviourLearningResult

      val playerTendencyLearningResult =
          if (runAnalytics) {
              PlayerTendencyLearningEngine.analyze(
                  tacticalIntelligenceResult,
                  state,
                  temporalMemoryState
              )
          } else prevWorld.playerTendencyLearningResult

      val preferredPassingLaneLearningResult =
          if (runAnalytics) {
              PreferredPassingLaneLearningEngine.analyze(
                  passingGraph,
                  tacticalIntelligenceResult,
                  temporalMemoryState
              )
          } else prevWorld.preferredPassingLaneLearningResult

      val shootingHabitLearningResult =
          if (runAnalytics) {
              ShootingHabitLearningEngine.analyze(
                  shootingLaneAnalysis,
                  tacticalIntelligenceResult,
                  temporalMemoryState
              )
          } else prevWorld.shootingHabitLearningResult

      val formationAdaptationResult =
          if (runAnalytics) {
              FormationAdaptationEngine.analyze(
                  tacticalIntelligenceResult,
                  opponentBehaviourLearningResult,
                  playerTendencyLearningResult,
                  temporalMemoryState
              )
          } else prevWorld.formationAdaptationResult

      val runtimeConfidenceCalibrationResult =
          if (runAnalytics) {
              RuntimeConfidenceCalibrationEngine.analyze(
                  tacticalIntelligenceResult,
                  formationAdaptationResult,
                  preferredPassingLaneLearningResult,
                  shootingHabitLearningResult,
                  temporalMemoryState
              )
          } else prevWorld.runtimeConfidenceCalibrationResult

      // Embedded per-engine congestion feed (no separate performance engine):
      // prefer explicit networkRttMs when measured, else live RuntimePulseEngine
      // observed effect-delay excess (holdStretchMs).
      val effectiveCongestionMs = if (networkRttMs > 0f) networkRttMs else pulseProfile.holdStretchMs
      val onlineParameterAdaptationResult =
          OnlineParameterAdaptationEngine.analyze(
              runtimeConfidenceCalibrationResult,
              state,
              temporalMemoryState,
              networkPingMs = OnlineParameterAdaptationEngine.effectivePingMs(effectiveCongestionMs)
          )

val offsideRiskEstimationResult = run {
    val attackSign = AttackAxisModel.directionIfConfident().toFloat()
    val opponents = scene.trackedPlayers.filter { p ->
        !p.isUserTeam && !p.isGoalkeeper &&
            p.lastSeenFrame == scene.frameNumber &&
            p.x.isFinite() && p.y.isFinite()
    }
    val lastDefender = opponents.maxByOrNull { it.x * attackSign }
    if (attackSign == 0f || lastDefender == null) {
        offsideLineX = 0f
        OffsideRiskEstimationEngine.analyze(passingGraph)
    } else if (attackSign > 0f) {
        offsideLineX = lastDefender.x
        OffsideRiskEstimationEngine.analyze(passingGraph, lastDefender.x)
    } else {
        val w = frame.width.toFloat()
        val mirrored = passingGraph.lanes.map { lane ->
            PassingLane(
                passer = lane.passer.copy(
                    x = w - lane.passer.x,
                    velocityX = -lane.passer.velocityX,
                    velocityXPerSecond = -lane.passer.velocityXPerSecond
                ),
                receiver = lane.receiver.copy(
                    x = w - lane.receiver.x,
                    velocityX = -lane.receiver.velocityX,
                    velocityXPerSecond = -lane.receiver.velocityXPerSecond
                ),
                distance = lane.distance,
                pressure = lane.pressure,
                blocked = lane.blocked,
                score = lane.score
            )
        }
        offsideLineX = lastDefender.x // original coords; the mirror is analysis-only
        val scored = OffsideRiskEstimationEngine.analyze(
            PassingLaneGraph(mirrored), w - lastDefender.x
        )
        val byReceiver = scored.lanes.associateBy { it.lane.receiver.id }
        OffsideRiskEstimationResult(
            passingGraph.lanes.mapNotNull { lane ->
                val verdict = byReceiver[lane.receiver.id] ?: return@mapNotNull null
                OffsideRisk(lane, verdict.risk, verdict.safe)
            }
        )
    }
}
recordReader("enginesTactical", tEnginesTactical)

    val tWorldStore = System.nanoTime()
    Phase3WorldStateStore.update(
        Phase3WorldState(
            ownership = ownership,
            possession = possession,
            defender = defender,
            defensiveStance = defensiveStance,
            // RING STATE -> DASH PROXY (#45): from the ring read above.
            isDashing = isDashing,
            // B5: the user line itself, as a store field (first publish).
            userLine = userLine,
            // B4: the low-block movement list (computed above) + its
            // engaged flag (queue item 9, L2).
            lowBlockMovements = lowBlockMovements,
            lowBlockActive = lowBlockResult.active,
            defenderHome = defenderHome,
            pressure = pressure,
            // Midfield (queue item 5, batch midfield).
            midfieldLine = midfieldLine,
            midfieldCompactnessResult = midfieldCompactnessResult,
            wingOverloadDetectionResult = wingOverloadDetectionResult,
            centralOverloadDetectionResult = centralOverloadDetectionResult,
            passingGraph = passingGraph,
            throughBallAnalysis = throughBallAnalysis,
            crossingLaneAnalysis = crossingLaneAnalysis,
            shootingLaneAnalysis = shootingLaneAnalysis,
            blockedLanePredictionAnalysis = blockedLanePredictionAnalysis,
            defenderInterceptionPredictionAnalysis = defenderInterceptionPredictionAnalysis,
            openSpaceDetectionResult = openSpaceDetectionResult,
            receiverRankingResult = receiverRankingResult,
            runPredictionResult = runPredictionResult,
            overlapDetectionResult = overlapDetectionResult,
            counterattackDetectionResult = counterattackDetectionResult,
            fastBreakDetectionResult = fastBreakDetectionResult,
            offsideRiskEstimationResult = offsideRiskEstimationResult,
            buildUpRecognitionResult = buildUpRecognitionResult,
            possessionStyleRecognitionResult = possessionStyleRecognitionResult,
            tacticalAnalyticsResult = tacticalAnalyticsResult,
            tacticalIntelligenceResult = tacticalIntelligenceResult,
            opponentBehaviourLearningResult = opponentBehaviourLearningResult,
            playerTendencyLearningResult = playerTendencyLearningResult,
            preferredPassingLaneLearningResult = preferredPassingLaneLearningResult,
            shootingHabitLearningResult = shootingHabitLearningResult,
            formationAdaptationResult = formationAdaptationResult,
            runtimeConfidenceCalibrationResult = runtimeConfidenceCalibrationResult,
            onlineParameterAdaptationResult = onlineParameterAdaptationResult,
            temporalMemoryState = temporalMemoryState
)
    )
    recordReader("worldStore", tWorldStore)

reportVisionLatency(processStartedNanos)
return state
    }

    // Phase 0 (all-round upgrade plan): per-reader timing. Records one
    // reader/engine-group span into VisionStageProfiler, whose
    // VISION_STAGE summary lines (every 30 s) are the existing output
    // path — no new logging system. Stage names carry the "reader:"
    // prefix so they can never collide with the OverlayService
    // coroutine stages (dedup, normalize, visionCore, assemble, ...).
    // Always on: there is no diagnostics flag in the repo, and the
    // cost is one nanoTime pair + one profiler record per group per
    // frame (~2-4 us total). Fail-open: a profiler throw can never
    // break a frame.
    private fun recordReader(stage: String, startNanos: Long) {
        val dtMs = (System.nanoTime() - startNanos) / 1_000_000L
        try { VisionStageProfiler.record("reader:$stage", dtMs) } catch (_: Throwable) { }
        // #115: the vision-cost feed — the goal reader is the proven cost
        // driver (max 859 ms/frame in v300) and its timings lived only in
        // the field log, read by nobody. Publish the latest goal-reader
        // ms through the registry file channel (same pattern as F47FPS)
        // so the :survival governor can grade the choke from vision cost.
        // The file write is throttled to 1/s inside publishVisionCost;
        // this call itself is one volatile write per frame, never blocking.
        // LIGHTWEIGHT-2C: publishVisionCost removed — the :survival governor
        // it fed (LagVerdictEngine) is deleted in 2A; the write is dead.
    }

    // B7: the vision-latency producer — reports this process() call's
    // measured wall time (ms) to VisionLatencyMonitor. A non-positive
    // or absurd reading is never reported (the monitor guards anyway).
    private fun reportVisionLatency(processStartedNanos: Long) {
        val elapsedNs = (System.nanoTime() - processStartedNanos).coerceAtLeast(0L)
        val elapsedMs = elapsedNs / 1_000_000f
        if (elapsedMs.isFinite() && elapsedMs >= 0f) {
            try { VisionLatencyMonitor.update(elapsedMs) } catch (_: Throwable) { }
            try { com.assistant.latency.AntiLatencyHub.recordVisionDuration(elapsedMs) } catch (_: Throwable) { }
            antiLatency.recordWork(elapsedNs)
        }
    }

    // L1 (batch 1): the CRITICAL-memory ball-only path — the cheap half of
    // process(). Only the ball is always detected; the goal is detected
    // only in BALL_GOAL mode, players only in BALL_PLAYERS mode (D3
    // zone-conditional). Field lines, keeper, formation, lanes and all
    // learning/tactical engines are skipped; the fused state carries
    // undetected defaults for them and SceneTracker still updates, so
    // the keeper scan + FrameAssembler trust path keep a live ball. The
    // Phase3 world store is NOT rewritten here — it keeps its last
    // full-vision values. The keeper telemetry slot is published 0,0,0
    // (no keeper was detected on this path) so confidence collapses
    // instead of holding a stale keeper position.
    @Volatile private var lastBallOnlyLogMs: Long = 0L

    /**
     * Reader-first goal detection, shared by the full-vision and
     * ball-only paths (single derivation site): the direct post-pair
     * reader measures the posts off this frame's pixels; the blob box
     * is the fallback. Fail-open: a null pair or a throw falls through
     * to GoalDetector.detect — never a guessed post. On the
     * CRITICAL-memory ball-only path the reader runs only in BALL_GOAL
     * mode, not on every ball-only frame.
     */
    private fun detectGoal(
        frame: FrameNormalizer.NormalizedFrame,
        filteredBlobs: List<ConnectedComponentEngine.Blob>,
        ball: BallDetectionResult? = null
    ): GoalDetectionResult {
        // #115: the goal-reader degrade (gap 1) — under brake, skip the
        // full-frame PostPairReader pixel scan (BooleanArray(w*h), every
        // pixel tested; the proven cost driver at up to 859 ms/frame) and
        // take the blob fallback below, which iterates only the
        // already-computed blob list. Goal detection stays live at blob
        // grade; the caller's calibrate() still runs on the result, so
        // the 500 ms calibration coast stays honest. Fail-open: any read
        // failure, or a stale brake snapshot, runs the full reader (see
        // isVisionDegraded). Gesture shortening is untouched — the shed
        // cuts vision work, never gameplay execution.
        if (isVisionDegraded()) return GoalDetector.detect(filteredBlobs)
        // At 60 FPS capture (vs 20 FPS game rendering), run full PostPairReader
        // immediately whenever the ball is in either final third (x < 30% or > 70%),
        // on every 3rd frame (20 Hz), or when the cached read is >= 120ms old.
        // Between scheduled scans, reuse the fresh reader goal or blob fallback
        // so reader:goal tail spikes do not stall the 60 FPS pipeline.
        val nowMs = System.currentTimeMillis()
        val tick = goalFrameCounter++
        val ballInFinalThird = ball != null && ball.detected &&
            (ball.x < frame.width * 0.30f || ball.x > frame.width * 0.70f)
        val cacheAgeMs = nowMs - lastGoalReaderMs
        val shouldScanReader = ballInFinalThird || (tick % 3L == 0L) || lastGoalReaderMs == 0L || cacheAgeMs >= 120L
        if (!shouldScanReader) {
            val cached = cachedReaderGoal
            if (cached != null && cacheAgeMs in 0L..180L) return cached
            return GoalDetector.detect(filteredBlobs)
        }
        try {
            val pair = PostPairReader.read(
                frame.buffer, frame.width, frame.height,
                frame.rowStride, frame.pixelStride
            )
            lastGoalReaderMs = nowMs
            if (pair != null) {
                // LIGHTWEIGHT-2E3: calibrate the px->m scale from the
                // detected goal span (real goal width 7.32 m). Only a real
                // reader detection calibrates; the span is the reader's
                // own measurement in frame px.
                val spanPx = pair.span
                if (spanPx in 25f..520f) {
                    BallTrajectoryPredictor.pxToMetreScale = 7.32f / spanPx
                }
                val res = GoalDetectionResult(
                    detected = true,
                    leftX = pair.left.centreX,
                    rightX = pair.right.centreX,
                    topY = minOf(pair.left.top, pair.right.top).toFloat(),
                    bottomY = maxOf(pair.left.bottom, pair.right.bottom).toFloat(),
                    confidence = pair.confidence,
                    source = GoalDetectionSource.READER,
                    barWidthLeftPx = pair.left.thickness,
                    barWidthRightPx = pair.right.thickness
                )
                cachedReaderGoal = res
                return res
            } else {
                cachedReaderGoal = null
            }
        } catch (_: Throwable) {
            cachedReaderGoal = null
        }
        return GoalDetector.detect(filteredBlobs)
    }

    /**
     * #115: true when the shed brake is live (executionBrake >= 1) on a
     * FRESH device snapshot. The brake engine (:survival) publishes every
     * 500 ms into the registry device snapshot; a snapshot older than
     * 15 s means the shed is dead, and the degrade stays off (fail-open
     * to full vision — a dead shed must never permanently degrade
     * vision). Ungated: no touch, gate, or shell-bound precondition —
     * VisionCore.process runs every admitted frame, so the degrade
     * engages within one frame of the brake. Brake >= 1 covers LIGHT
     * (1) and HEAVY (2); governor HEAVY always implies brake 2, so no
     * separate HEAVY check is needed.
     *
     * #160 (manual boost): also true while the user-armed boost is
     * active (ManualBoost.isBoostActive()). The boost is a manual brake
     * — the user said the game is choking — so it drives the same #115
     * degrade instead of building a second skip: the PostPairReader
     * pixel scan (the proven 859 ms/frame cost driver) is skipped and
     * the blob fallback runs. No second degrade exists anywhere; the
     * transition is logged once, naming the driver.
     */
    @Volatile private var boostDegradeLogged = false

    private fun isVisionDegraded(): Boolean {
        // LIGHTWEIGHT-2C: no execution brake exists anymore
        // (LoadShedCaptureBrakeEngine deleted in 2A) — never brake-degraded.
        val brakeDegraded = false
        // LIGHTWEIGHT-2D: ManualBoost rewired — the boost degraded the
        // goal reader to the blob fallback; the goal reader stays on the
        // full PostPairReader scan always (KEEP decision).
        val boostDegraded = false
        if (boostDegraded != boostDegradeLogged) {
            boostDegradeLogged = boostDegraded
            try {
                RuntimeLogger.log(
                    "MANUAL_BOOST goal-reader degrade " +
                        (if (boostDegraded) "ON — PostPairReader pixel scan skipped, blob fallback live"
                        else "OFF — full PostPairReader scan restored") +
                        " (brakeDegraded=$brakeDegraded)",
                    "MANUAL_BOOST"
                )
            } catch (_: Throwable) { }
        }
        return brakeDegraded || boostDegraded
    }

    private fun processBallOnly(
        filteredBlobs: List<ConnectedComponentEngine.Blob>,
        ball: BallDetectionResult,
        // Item 12 (C10): the frame's own size — the ball-only path used
        // the 1650x720 fallbacks, so the ball mode and the goal
        // calibration were computed against a frame that does not exist.
        frameWidth: Float,
        frameHeight: Float,
        // Post-pair reader (v3): the ball-only path had no frame buffer,
        // so it could only run the blob detect. The frame is threaded
        // through (single caller) so BALL_GOAL mode reads the posts too.
        frame: FrameNormalizer.NormalizedFrame
    ): GameStateSnapshot {
        val width = frameWidth
        val height = frameHeight
        val mode = BallOnlyDetector.modeFor(
            ball.x, width, AttackAxisModel.directionIfConfident()
        )
        val goal = if (mode == BallOnlyMode.BALL_GOAL) {
            val detected = detectGoal(frame, filteredBlobs, ball)
            GoalPostCalibrationEngine.calibrate(detected, width, height)
            detected
        } else {
            // Queue item 13: the ball-only path never called calibrate()
            // outside BALL_GOAL mode, so latest() kept the previous
            // calibration indefinitely (unbounded, not the 500 ms coast).
            // Calibrate the not-detected result so the coast clock runs
            // honestly: within 500 ms the last valid is still coasted,
            // beyond it latest() goes invalid like the full-vision path.
            val notDetected = GoalDetectionResult(false, 0f, 0f, 0f, 0f, 0f)
            GoalPostCalibrationEngine.calibrate(notDetected, width, height)
            notDetected
        }
        val players = if (mode == BallOnlyMode.BALL_PLAYERS) {
            PlayerDetector.detect(filteredBlobs)
        } else {
            PlayerDetectionResult(false, 0f, emptyList())
        }
        val motion = MotionTracker.update(ball)
        // LIGHTWEIGHT-2E3: bridge deleted — trust stamps re-homed here
        // (same detection guard publish() used to do).
        if (ball.detected && ball.observed) {
            try { VisionTrust.stampBall(ball.confidence.coerceIn(0f, 1f)) } catch (_: Throwable) {}
            try { VisionTrust.pushMotion(motion.velocityX, motion.velocityY) } catch (_: Throwable) {}
        }
        val state = GameStateFusion.fuse(
            ball,
            motion,
            players,
            GoalkeeperDetectionResult(false, 0f, 0f, 0f),
            goal,
            FieldLineDetectionResult(false, false, false, false, 0f)
        )
        SceneTracker.update(state, players)
        try {
            val now = System.currentTimeMillis()
            if (now - lastBallOnlyLogMs >= 1000L) {
                lastBallOnlyLogMs = now
                com.assistant.diagnostic.RuntimeLogger.log(
                    "BALL_ONLY mode=${mode} ball=(${String.format(Locale.US, "%.1f", ball.x)}," +
                        "${String.format(Locale.US, "%.1f", ball.y)}) goal=${mode == BallOnlyMode.BALL_GOAL && goal.detected} " +
                        "players=${if (mode == BallOnlyMode.BALL_PLAYERS) players.detections.size else 0}",
                    "VISION"
                )
            }
        } catch (_: Throwable) { }
        return state
    }

    // PHASE8 CLOSED-LOOP TEMPORAL HOOK
}
