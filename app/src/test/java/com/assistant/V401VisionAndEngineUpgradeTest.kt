package com.assistant

import com.assistant.contributors.SecondBallContributor
import com.assistant.execution.AimMotion
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.UiExecutionGate
import com.assistant.overlay.interceptor.OmnipotentGoalkeeperEngine
import com.assistant.overlay.repository.GoalkeeperRuntimeState
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import com.assistant.vision.MatchScreenClassifier
import com.assistant.vision.PitchColorModel
import com.assistant.vision.RadarDetector
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

class V401VisionAndEngineUpgradeTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedAssistMode = AssistMode.REACTIVE_ASSIST
    private var savedGkEnabled = true
    private var savedGkForeground: (() -> Boolean)? = null

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedAssistMode = SmartAssistRepository.assistMode()
        savedGkEnabled = GoalkeeperRuntimeState.enabled
        savedGkForeground = OmnipotentGoalkeeperEngine.foregroundProvider

        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        PitchColorModel.reset()
        MatchScreenClassifier.reset()
        MatchStateEngine.resetForTest()
        EntityAssociationEngine.reset()
        SceneTracker.reset()
        ActionOutcomeVerifier.reset()
        UiExecutionGate.reset()
        UserIntentVision.reset()
        AgilityContributor.nativeComputeOverride = null
        AgilityContributor.reset()
        CentralExecutionBus.stop("v401-test-setup")
        CentralExecutionBus.start()
        SmartAssistRepository.setEnabledForTest(true)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        GoalkeeperRuntimeState.enabled = true
        OmnipotentGoalkeeperEngine.resetCooldownForTest()
        OmnipotentGoalkeeperEngine.foregroundProvider = { true }
    }

    @After
    fun tearDown() {
        AgilityContributor.nativeComputeOverride = null
        AgilityContributor.reset()
        savedGkForeground?.let { OmnipotentGoalkeeperEngine.foregroundProvider = it }
        GoalkeeperRuntimeState.enabled = savedGkEnabled
        SmartAssistRepository.setAssistModeForTest(savedAssistMode)
        OmnipotentGoalkeeperEngine.resetCooldownForTest()
        CentralExecutionBus.clearPending()
        CentralExecutionBus.stop("v401-test-teardown")
        PitchColorModel.reset()
        MatchScreenClassifier.reset()
        MatchStateEngine.resetForTest()
        EntityAssociationEngine.reset()
        SceneTracker.reset()
        ActionOutcomeVerifier.reset()
        UiExecutionGate.reset()
        UserIntentVision.reset()
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
    }

    private fun solidRgba(w: Int, h: Int, r: Int, g: Int, b: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (i in 0 until w * h) {
            buf.put(r.toByte())
            buf.put(g.toByte())
            buf.put(b.toByte())
            buf.put(255.toByte())
        }
        buf.flip()
        return buf
    }

    private fun frame(
        frameId: Long = 100L,
        hasBall: Boolean = true,
        ballX: Float = 300f,
        ballY: Float = 144f,
        ballVx: Float = 0f,
        ballVy: Float = 0f,
        ownerId: Int? = 7,
        cursorId: Int? = 7,
        defenderId: Int? = null,
        passTargetX: Float = 0f,
        passTargetY: Float = 0f,
        passTargetId: Int? = null,
        viableLaneCount: Int = 0,
        goalDetected: Boolean = false,
        goalLeftX: Float = 590f,
        goalRightX: Float = 620f,
        goalTopY: Float = 100f,
        goalBottomY: Float = 188f,
        goalConfidence: Float = 0f,
        userIntentMask: Int = 0,
        capturedAtNanos: Long = System.nanoTime(),
        entities: List<RuntimeEntity> = listOf(
            RuntimeEntity(7, 300f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true),
            RuntimeEntity(12, 340f, 144f, -2f, 0f, 0.9f, teammate = false, velocityXPerSecond = -40f)
        )
    ): RuntimeFrame = RuntimeFrame(
        frameId = frameId,
        timestampMs = System.currentTimeMillis(),
        hasBall = hasBall,
        ballX = ballX,
        ballY = ballY,
        ballVelocityX = ballVx,
        ballVelocityY = ballVy,
        ballVelocityXPerSecond = ballVx * 20f,
        ballVelocityYPerSecond = ballVy * 20f,
        playerCount = entities.count { it.teammate },
        opponentCount = entities.count { !it.teammate },
        laneCount = viableLaneCount,
        viableLaneCount = viableLaneCount,
        passTargetX = passTargetX,
        passTargetY = passTargetY,
        bestLaneConfidence = if (viableLaneCount > 0) 0.85f else 0f,
        defenderDensity = 0.5f,
        zones = ZoneDistribution(),
        confidence = 0.92f,
        enabled = true,
        panic = false,
        goalDetected = goalDetected,
        goalLeftX = goalLeftX,
        goalRightX = goalRightX,
        goalTopY = goalTopY,
        goalBottomY = goalBottomY,
        goalConfidence = goalConfidence,
        entities = entities,
        ownerId = ownerId,
        cursorId = cursorId,
        defenderId = defenderId,
        attackDirection = 1,
        captureWidth = 640f,
        captureHeight = 288f,
        capturedAtNanos = capturedAtNanos,
        passTargetId = passTargetId,
        userIntentMask = userIntentMask
    )

    @Test
    fun pitchColorModelChromaRejectsSunlitAndShadedGrassWhilePreservingKits() {
        val model = PitchColorModel.PitchModel(
            isPitchFrame = true,
            grassFraction = 0.65f,
            medianR = 96,
            medianG = 138,
            medianB = 62,
            tolR = 20,
            tolG = 22,
            tolB = 20,
            grassLum = 117
        )
        // Shaded and sunlit mowed grass bands with same green chroma
        assertTrue("Shaded grass band must classify as grass", model.isGrass(62, 92, 40))
        assertTrue("Sunlit grass band must classify as grass", model.isGrass(126, 174, 82))
        // White, red, dark/navy kits, and translucent sage-glass HUD buttons must NOT classify as grass
        assertFalse("White kit must be preserved", model.isGrass(235, 236, 238))
        assertFalse("Red kit must be preserved", model.isGrass(210, 38, 36))
        assertFalse("Dark kit must be preserved", model.isGrass(28, 30, 42))
        assertFalse("Translucent sage-glass HUD button must be preserved", model.isGrass(150, 180, 146))
    }

    @Test
    fun entityAssociationUsesGlobalNearestPanAndPreservesEstablishedIds() {
        // 1. Global nearest-pair prevents track-order stealing (15px apart stays 2 distinct tracks)
        val tA = TrackedPlayer(id = 1, x = 100f, y = 100f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, isUserTeam = true, lastSeenFrame = 1, consecutiveSeen = 5)
        val tB = TrackedPlayer(id = 2, x = 115f, y = 100f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, isUserTeam = true, lastSeenFrame = 1, consecutiveSeen = 5)
        val tracks = mutableListOf(tA, tB)
        val dets = listOf(
            PlayerDetection(101f, 100f, 0.9f, isUserTeam = true),
            PlayerDetection(116f, 100f, 0.9f, isUserTeam = true)
        )
        EntityAssociationEngine.associate(tracks, dets, 2L)
        assertEquals(2, tracks.size)
        assertEquals(101f, tracks.first { it.id == 1 }.x, 0.01f)
        assertEquals(116f, tracks.first { it.id == 2 }.x, 0.01f)

        // 2. Camera pan estimate from 4 matched tracks shifting +12px in X and -4px in Y
        //    plus pan-assisted coasting for an occluded stationary 5th track.
        EntityAssociationEngine.reset()
        val panTracks = (1..4).map { idx ->
            TrackedPlayer(id = idx, x = 100f * idx, y = 120f, velocityX = 0f, velocityY = 0f, confidence = 0.8f, isUserTeam = true, lastSeenFrame = 1, consecutiveSeen = 4)
        }.toMutableList()
        panTracks.add(
            TrackedPlayer(id = 5, x = 500f, y = 120f, velocityX = 0f, velocityY = 0f, confidence = 0.8f, isUserTeam = true, lastSeenFrame = 1, consecutiveSeen = 4)
        )
        val panDets = (1..4).map { idx ->
            PlayerDetection(100f * idx + 12f, 116f, 0.85f, isUserTeam = true)
        }
        EntityAssociationEngine.associate(panTracks, panDets, 2L)
        assertEquals(12f, EntityAssociationEngine.cameraPanX(), 0.01f)
        assertEquals(-4f, EntityAssociationEngine.cameraPanY(), 0.01f)
        val coasted = panTracks.first { it.id == 5 }
        assertEquals("Occluded stationary track must coast with camera pan X", 512f, coasted.x, 0.01f)
        assertEquals("Occluded stationary track must coast with camera pan Y", 116f, coasted.y, 0.01f)

        // 3. Duplicate merge (<12f) preserves established track ID over fresh higher-confidence duplicate
        EntityAssociationEngine.reset()
        val established = TrackedPlayer(id = 10, x = 200f, y = 140f, velocityX = 0f, velocityY = 0f, confidence = 0.55f, isUserTeam = true, lastSeenFrame = 5, consecutiveSeen = 8)
        val newcomer = TrackedPlayer(id = 99, x = 208f, y = 140f, velocityX = 0f, velocityY = 0f, confidence = 0.95f, isUserTeam = true, lastSeenFrame = 5, consecutiveSeen = 1, isControlled = true)
        val dupList = mutableListOf(established, newcomer)
        EntityAssociationEngine.associate(
            dupList,
            listOf(
                PlayerDetection(200f, 140f, 0.55f, isUserTeam = true, isControlled = false),
                PlayerDetection(208f, 140f, 0.95f, isUserTeam = true, isControlled = true)
            ),
            5L
        )
        assertEquals(1, dupList.size)
        assertEquals("Established track ID must survive merge", 10, dupList[0].id)
        assertTrue("Controlled flag must transfer from merged duplicate", dupList[0].isControlled)
        assertTrue("Survivor keeps max confidence", dupList[0].confidence >= 0.90f)
    }

    @Test
    fun sceneTrackerRetainsControlledAndEstablishedTracksOverOneFrameNoise() {
        // Seed controlled player + 15 established tracks across 3 frames
        val baseDets = (0 until 10).map { i ->
            PlayerDetection(60f + i * 50f, 120f, confidence = 0.70f, isUserTeam = true, isControlled = (i == 0))
        }
        repeat(4) {
            SceneTracker.update(GameStateSnapshot(), PlayerDetectionResult(true, 0.8f, baseDets))
        }
        val establishedIds = SceneTracker.current().trackedPlayers.map { it.id }.toSet()
        val controlledId = SceneTracker.current().trackedPlayers.first { it.isControlled }.id

        // Flood 28 fresh 1-frame noise detections in another area so total exceeds MAX_TRACKS (30)
        val noiseDets = (0 until 28).map { i ->
            PlayerDetection(40f + (i % 14) * 40f, 220f + (i / 14) * 30f, confidence = 0.95f, isUserTeam = false)
        }
        val after = SceneTracker.update(GameStateSnapshot(), PlayerDetectionResult(true, 0.8f, baseDets + noiseDets))
        assertTrue(after.trackedPlayers.size <= 30)
        val survivingIds = after.trackedPlayers.map { it.id }.toSet()
        assertTrue("Controlled track must not be evicted by noise blobs", controlledId in survivingIds)
        assertTrue("Established tracks must be retained over 1-frame noise", establishedIds.all { it in survivingIds })
    }

    @Test
    fun ballCandidateEngineRescuesFarTouchlineAndRejectsScoreboard() {
        val grass = solidRgba(640, 288, 96, 138, 62)
        PitchColorModel.analyze(grass, 640, 288, 640 * 4, 4)

        val scoreboard = ConnectedComponentEngine.Blob(50, 10, 90, 24, 320, 250f, 250f, 250f)
        assertNull("Top-left scoreboard must stay rejected", BallCandidateEngine.select(listOf(scoreboard)))

        val farTouchlineBall = ConnectedComponentEngine.Blob(318, 20, 322, 24, 18, 242f, 242f, 240f)
        val found = BallCandidateEngine.select(listOf(scoreboard, farTouchlineBall))
        assertNotNull("Far-touchline mid-pitch ball must be rescued", found)
        assertEquals(320f, found!!.centerX, 0.5f)
        assertEquals(22f, found.centerY, 0.5f)

        // Speed-scaled temporal prior reaches a fast-moving shot ball
        val bonus = BallCandidateEngine.temporalBonus(100f, 100f, Pair(100f, 180f), radiusPx = 100f)
        assertTrue("Expanded radius should grant positive bonus, got $bonus", bonus > 0f)
    }

    @Test
    fun frameEffectAndOutcomeVerifiersHandleIdChurnSpatially() {
        val pre = frame(
            hasBall = true,
            ballX = 300f, ballY = 144f,
            ownerId = 10, cursorId = 10,
            entities = listOf(RuntimeEntity(10, 300f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        // Post frame has same player rotated from ID 10 -> ID 999 moving +10px along +X
        val postMoved = frame(
            hasBall = true,
            ballX = 310f, ballY = 144f,
            ownerId = 999, cursorId = 999,
            entities = listOf(RuntimeEntity(999, 310f, 144f, 20f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        val moveReq = ExecutionRequest(
            source = ExecutionSource.SMART_ASSIST, phase = ActionClass.MOVE.ordinal,
            startX = 115f, startY = 212f, endX = 145f, endY = 212f, duration = 68L,
            actionClass = ActionClass.MOVE, engine = "Agility"
        )
        val res = FrameEffectVerifier.evaluate(pre, postMoved, moveReq, ActionClass.MOVE)
        assertTrue("Spatial fallback must confirm aligned displacement across ID churn", res.causalEffectConfirmed)

        // Stationary carrier rotated from ID 10 -> ID 999 must STILL reject ambient ball drift
        val postAmbient = frame(
            hasBall = true,
            ballX = 310f, ballY = 144f,
            ownerId = 999, cursorId = 999,
            entities = listOf(RuntimeEntity(999, 300f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        val amb = FrameEffectVerifier.evaluate(pre, postAmbient, moveReq, ActionClass.MOVE)
        assertFalse("Stationary carrier with rotated ID must not confirm ambient drift", amb.causalEffectConfirmed)

        // ActionOutcomeVerifier PASS arrival falls back spatially when receiver ID churned
        val passReq = ExecutionRequest(
            actionId = "ACT-PASS-CHURN",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.PASS.ordinal,
            startX = 500f, startY = 200f, endX = 515f, endY = 200f, duration = 64L,
            actionClass = ActionClass.PASS,
            engine = "Passing",
            targetEntityId = 42,
            aimMotion = AimMotion(500f, 200f, 410f, 144f, 0f, 0f, System.nanoTime(), 20f, 640f, 288f)
        )
        ActionOutcomeVerifier.recordDispatch(passReq, pre)
        ActionOutcomeVerifier.confirmDispatch("ACT-PASS-CHURN")
        val postPass = frame(
            frameId = 101L,
            hasBall = true,
            ballX = 415f, ballY = 144f,
            ownerId = 777, cursorId = 777,
            capturedAtNanos = System.nanoTime() + 120_000_000L,
            entities = listOf(RuntimeEntity(777, 412f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        ActionOutcomeVerifier.verify(postPass)
        assertEquals(1L, ActionOutcomeVerifier.diagnostics()["passArrived"])
        assertEquals(0L, ActionOutcomeVerifier.diagnostics()["passNotArrived"])
    }

    @Test
    fun omnipotentGoalkeeperEngineRespectsLiveMatchScreenGate() {
        val w = 160; val h = 80
        val darkBuf = solidRgba(w, h, 8, 8, 8)
        MatchScreenClassifier.classify(
            darkBuf, w, h, w * 4, 4,
            PitchColorModel.PitchModel(isPitchFrame = false, grassFraction = 0f),
            RadarDetector.RadarState(present = false)
        )
        assertFalse(MatchScreenClassifier.isLiveMatch())

        val blocked = OmnipotentGoalkeeperEngine.processGoalkeeperDefensiveLayer(
            ballX = 95f, ballY = 108f, gkX = 40f, gkY = 108f,
            nearestAttackerX = 92f, nearestAttackerY = 108f,
            pressureButtonX = 434f, pressureButtonY = 179f,
            joystickX = 87f, joystickY = 155f,
            screenWidth = 480f, screenHeight = 216f,
            isBallInDangerZone = true, isGkDetected = true,
            manualOverlayOverride = false
        )
        assertFalse("Autonomous GK must block on MENU screen", blocked)
        assertNull(CentralExecutionBus.consume())

        OmnipotentGoalkeeperEngine.resetCooldownForTest()
        val manual = OmnipotentGoalkeeperEngine.processGoalkeeperDefensiveLayer(
            ballX = 95f, ballY = 108f, gkX = 40f, gkY = 108f,
            nearestAttackerX = 92f, nearestAttackerY = 108f,
            pressureButtonX = 434f, pressureButtonY = 179f,
            joystickX = 87f, joystickY = 155f,
            screenWidth = 480f, screenHeight = 216f,
            isBallInDangerZone = true, isGkDetected = true,
            manualOverlayOverride = true
        )
        assertTrue("Manual overlay GK override must still fire", manual)
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }
    }

    @Test
    fun conAiUnstarvesPassingAndShotWithoutLettingLowPassOverrideMove() {
        val f = frame(hasBall = true)
        val routineMove = EngineContribution("Agility", ActionClass.MOVE, 320f, 144f, authority = 0.76f, confidence = 0.90f, durationHintMs = 70L)
        val passing = EngineContribution("Passing", ActionClass.PASS, 420f, 144f, authority = 0.79f, confidence = 0.95f, durationHintMs = 64L)
        val shot = EngineContribution("Shot", ActionClass.SHOT, 600f, 144f, authority = 0.75f, confidence = 0.90f, durationHintMs = 92L)
        val lowPass = EngineContribution("Passing", ActionClass.PASS, 420f, 144f, authority = 0.65f, confidence = 0.90f, durationHintMs = 64L)
        val evade = EngineContribution("Agility", ActionClass.EVADE, 280f, 110f, authority = 0.85f, confidence = 0.92f, durationHintMs = 82L)

        assertEquals("Passing", ConAIEngine.arbitrate(f, listOf(routineMove, passing), false)!!.engine)
        assertEquals("Shot", ConAIEngine.arbitrate(f, listOf(routineMove, shot), false)!!.engine)
        assertEquals("Agility", ConAIEngine.arbitrate(f, listOf(routineMove, lowPass), false)!!.engine)
        assertEquals("Agility", ConAIEngine.arbitrate(f, listOf(routineMove, passing, evade), false)!!.engine)
    }

    @Test
    fun agilitySharpTouchAndSecondBallUpgradesBehaveAsDesigned() {
        // 1. AgilityContributor MOVE (64..78ms, auth <= 0.76) vs EVADE (72..90ms, auth <= 0.95)
        AgilityContributor.nativeComputeOverride = { _, _, _, _, _, out ->
            out[0] = 14f; out[1] = 0.92f; out[2] = 0.5f; out[3] = 20f; out[4] = 110f
            out[5] = 1f; out[6] = 85f; out[7] = 0.1f; out[8] = 0.4f; out[9] = 40f
            true
        }
        val moveOut = AgilityContributor.contribute(frame(hasBall = true))!!
        assertEquals(ActionClass.MOVE, moveOut.actionClass)
        assertTrue("Routine MOVE authority must cap <= 0.76, got ${moveOut.authority}", moveOut.authority <= 0.76f)
        assertTrue("Routine MOVE duration must be 64..78ms, got ${moveOut.durationHintMs}", moveOut.durationHintMs in 64L..78L)

        AgilityContributor.reset()
        AgilityContributor.nativeComputeOverride = { _, _, _, _, _, out ->
            out[0] = 15f; out[1] = 0.95f; out[2] = 0.8f; out[3] = 20f; out[4] = 120f
            out[5] = 1f; out[6] = 85f; out[7] = 0.95f; out[8] = 0.9f; out[9] = 10f
            true
        }
        val evadeOut = AgilityContributor.contribute(frame(hasBall = true))!!
        assertEquals(ActionClass.EVADE, evadeOut.actionClass)
        assertTrue("EVADE duration must be 72..90ms, got ${evadeOut.durationHintMs}", evadeOut.durationHintMs in 72L..90L)

        // 2. SharpTouchTimingContributor falls back to frame.entities, emits 20-FPS hints, guards user Pass
        SceneTracker.reset()
        val stFrame = frame(
            hasBall = true,
            ballX = 300f, ballY = 144f,
            passTargetX = 430f, passTargetY = 144f,
            passTargetId = 9, viableLaneCount = 2,
            entities = listOf(
                RuntimeEntity(7, 308f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true),
                RuntimeEntity(9, 430f, 144f, 0f, 0f, 0.9f, teammate = true)
            )
        )
        val stPass = SharpTouchTimingContributor.contribute(stFrame)
        assertNotNull("SharpTouchTiming should fall back to frame.entities", stPass)
        assertEquals(ActionClass.PASS, stPass!!.actionClass)
        assertTrue("20-FPS discrete hint must be >= 62ms, got ${stPass.durationHintMs}", stPass.durationHintMs >= 62L)
        assertEquals(7, stPass.aimEntityId)
        val blockedByUser = SharpTouchTimingContributor.contribute(
            stFrame.copy(userIntentMask = UserIntentVision.slotBit(UserIntentVision.SLOT_PASS))
        )
        assertNull("SharpTouchTiming must not double-fire on user Pass", blockedByUser)

        // 3. SecondBallContributor prefers outfield teammate over closer goalkeeper
        val sbFrame = frame(
            hasBall = false,
            ballX = 200f, ballY = 144f,
            ballVx = 1f, ballVy = 0f,
            entities = listOf(
                RuntimeEntity(1, 130f, 144f, 0f, 0f, 0.9f, teammate = true, isGoalkeeper = true),
                RuntimeEntity(8, 110f, 144f, 0f, 0f, 0.9f, teammate = true, isGoalkeeper = false)
            )
        )
        val sbOut = SecondBallContributor.contribute(sbFrame)
        assertNotNull(sbOut)
        assertEquals("SecondBall must prefer outfield teammate over goalkeeper", 8, sbOut!!.targetEntityId)
    }
}
