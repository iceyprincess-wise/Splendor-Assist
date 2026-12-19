package com.assistant

import com.assistant.contributors.TransitionContributor
import com.assistant.diagnostic.LogFormat
import com.assistant.execution.ContributionRegistry
import com.assistant.overlay.interceptor.GoalBoundBallEngine
import com.assistant.overlay.interceptor.GoalkeeperAction
import com.assistant.overlay.interceptor.GoalkeeperExecutionEngine
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
import com.assistant.overlay.interceptor.OwnGoalAvoidanceEngine
import com.assistant.overlay.interceptor.OwnGoalSafety
import com.assistant.overlay.interceptor.ShotDirection
import com.assistant.overlay.interceptor.ThreatZone
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.MatchPhase
import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import com.assistant.runtime.ZoneDistribution
import com.assistant.vision.CameraProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.hypot

class SplendorRoundFixesTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedIntEnabled = false
    private var savedIntAuto = false

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedIntEnabled = InterceptionRuntimeRegistry.enabled
        savedIntAuto = InterceptionRuntimeRegistry.autoIntercept
        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        MatchStateEngine.resetForTest()
        GamePlanGate.reset()
        MemoryCaptureGateEngine.resetForTest()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        ControlMappingTrainer.reset()
        TransitionContributor.reset()
        ContributionRegistry.clear()
        RuntimePulseEngine.resetForTests()
    }

    @After
    fun tearDown() {
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        InterceptionRuntimeRegistry.enabled = savedIntEnabled
        InterceptionRuntimeRegistry.autoIntercept = savedIntAuto
        MatchStateEngine.resetForTest()
        GamePlanGate.reset()
        MemoryCaptureGateEngine.resetForTest()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        TransitionContributor.reset()
        ContributionRegistry.clear()
        RuntimePulseEngine.resetForTests()
    }

    private fun liveFrame(
        hasBall: Boolean = false,
        attackDirection: Int = 1,
        captureWidth: Float = 640f,
        captureHeight: Float = 288f,
        ballX: Float = 320f,
        ballY: Float = 144f,
        entities: List<RuntimeEntity> = listOf(
            RuntimeEntity(1, 300f, 144f, 1f, 0f, 0.9f, teammate = true, isControlled = true),
            RuntimeEntity(2, 340f, 144f, -1f, 0f, 0.9f, teammate = false)
        )
    ): RuntimeFrame = RuntimeFrame(
        frameId = 10L,
        timestampMs = System.currentTimeMillis(),
        hasBall = hasBall,
        ballX = ballX,
        ballY = ballY,
        ballVelocityX = 2f,
        ballVelocityY = 0f,
        playerCount = entities.count { it.teammate },
        opponentCount = entities.count { !it.teammate },
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = 360f,
        passTargetY = 144f,
        bestLaneConfidence = 0.85f,
        defenderDensity = 0.25f,
        zones = ZoneDistribution(),
        confidence = 0.9f,
        enabled = true,
        panic = false,
        entities = entities,
        ownerId = if (hasBall) 1 else 2,
        captureWidth = captureWidth,
        captureHeight = captureHeight,
        attackDirection = attackDirection
    )

    // ==================== PILLAR 1: GATES ====================

    @Test
    fun matchStateParsesEFootballV62JoinedScoreAndStoppageTimeAndMatch2Restart() {
        val t0 = 1_000_000L
        // Joined score OCR from live eFootball v6.2.0 logs ("BAR 0 0 RMA 12:34")
        val s1 = MatchStateEngine.observe("BAR 0 0 RMA 12:34 Dash & Pressure Through Pass", t0)
        assertTrue(s1.known)
        assertEquals(12, s1.minute)
        assertEquals(0, s1.scoreFor)
        assertEquals(0, s1.scoreAgainst)
        assertEquals(MatchPhase.EARLY, s1.phase)

        // Stoppage time ("90+3'") must parse as minute 90+ (LATE), not drop
        val sStop = MatchStateEngine.observe("BAR 2 1 RMA 90+3'", t0 + 10_000L)
        assertEquals(90, sStop.minute)
        assertEquals(2, sStop.scoreFor)
        assertEquals(1, sStop.scoreAgainst)
        assertEquals(MatchPhase.LATE, sStop.phase)

        // Fulltime requires 2-streak confirmation so a single stray word cannot freeze a live match
        val sFt1 = MatchStateEngine.observe("FULL TIME", t0 + 20_000L)
        assertNotEquals(MatchPhase.FULLTIME, sFt1.phase)
        val sFt2 = MatchStateEngine.observe("FULL TIME", t0 + 21_000L)
        assertEquals(MatchPhase.FULLTIME, sFt2.phase)

        // Match 2 restart: 0-0 with live HUD clock at 01:12 must break out of FULLTIME
        val sM2 = MatchStateEngine.observe("ARS 0 0 LIV 01:12 Match-up Dash & Pressure", t0 + 40_000L)
        assertTrue(sM2.known)
        assertEquals(1, sM2.minute)
        assertEquals(MatchPhase.EARLY, sM2.phase)
    }

    @Test
    fun gamePlanGateClosesOnLiveHudAndAllowsWhenArmedOrClosed() {
        val now = 2_000_000L
        // Armed via MatchState live-HUD evidence transitions to CLOSED
        MatchStateEngine.observe("BAR 1 0 RMA 05:20 Dash & Pressure Through Pass", now)
        assertNull(GamePlanGate.denyReason(MatchStateEngine.lastFulltimeMs()))

        // Entering Game Plan menu blocks gestures until dismissed
        val menuBlocks = listOf(
            GamePlanGate.GateBlock("Game Plan", 0.5f, 0.1f),
            GamePlanGate.GateBlock("To Match", 0.85f, 0.9f),
            GamePlanGate.GateBlock("Auto-pick", 0.2f, 0.8f)
        )
        GamePlanGate.observe("Game Plan To Match Auto-pick", menuBlocks, now + 1_000L)
        assertNotNull(GamePlanGate.denyReason(MatchStateEngine.lastFulltimeMs()))
    }

    // ==================== PILLAR 2: COEXISTENCE & LOGGING ====================

    @Test
    fun memoryCaptureGateCoexistsInGameAndRecoversWhenRamFrees() {
        MemoryCaptureGateEngine.onTierChange("CRITICAL", 180L)
        // Must never starve vision to 250ms+; capped at ~15 fps (66ms) in-game, 150ms off-match
        assertEquals(66L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))
        assertEquals(150L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = false))
        // Alternating 50% full-vision under CRITICAL (not 100% blind)
        val skips = (0 until 4).map { MemoryCaptureGateEngine.shouldSkipFullVision() }
        assertEquals(listOf(false, true, false, true), skips)

        // Recovery step-down when RAM rises above 2x LMK threshold
        val lmkBytes = 200L * 1024L * 1024L
        MemoryCaptureGateEngine.refreshMemoryRecovery(500L * 1024L * 1024L, lmkBytes, lowMemory = false)
        assertEquals(33L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))
        assertEquals(66L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = false))
    }

    @Test
    fun logFormatGrouperGroupsSameHeaderAndResetsCleanly() {
        val grouper = LogFormat.Grouper()
        val first = grouper.format("00:00:01.000", "app/Foo.kt:10", "hello")
        val second = grouper.format("00:00:01.050", "app/Foo.kt:10", "world")
        assertTrue(first.contains("app/Foo.kt:10:"))
        assertTrue(first.contains("00:00:01.000 hello"))
        assertFalse(second.contains("app/Foo.kt:10:"))
        assertEquals("00:00:01.050 world", second)
        grouper.reset()
        val third = grouper.format("00:00:02.000", "app/Foo.kt:10", "again")
        assertTrue(third.contains("app/Foo.kt:10:"))
        assertTrue(third.contains("00:00:02.000 again"))
    }

    // ==================== PILLAR 3: GAMEPLAY ENGINES ====================

    @Test
    fun physicalTouchUpdatesUserTouchStateOnlyWhenNoAppGestureActive() {
        val now = 5_000_000L
        // Self-touch during active app gesture must be ignored
        TouchSourceDiscriminator.registerDispatch("act-1", now)
        UserTouchState.onPhysicalTouch(true, now + 10L)
        assertFalse(UserTouchState.isUserTouchAuthorizing(now + 10L))
        TouchSourceDiscriminator.completeDispatch("act-1", now + 20L)

        // Real physical finger press outside app gesture guard window must register
        UserTouchState.onPhysicalTouch(true, now + 200L)
        assertTrue(UserTouchState.isUserTouchAuthorizing(now + 210L))
        UserTouchState.onPhysicalTouch(false, now + 250L)
        // Within short post-lift retention window -> still authorizing
        assertTrue(UserTouchState.isUserTouchAuthorizing(now + 300L))
        // Well past post-lift window -> no longer authorizing
        assertFalse(UserTouchState.isUserTouchAuthorizing(now + 1_200L))
    }

    @Test
    fun conAiAllowsSwitchUnderNetHoldAndOffBallArbitration() {
        val frame = liveFrame(hasBall = false)
        val switchOffer = EngineContribution(
            engine = "PlayerSwitchContributor",
            actionClass = ActionClass.SWITCH,
            targetX = 500f,
            targetY = 200f,
            authority = 0.78f,
            confidence = 0.9f,
            durationHintMs = 20L,
            controlSlot = 3
        )
        val winner = ConAIEngine.arbitrate(frame, listOf(switchOffer), netHold = true)
        assertNotNull(winner)
        assertEquals(ActionClass.SWITCH, winner!!.actionClass)
    }

    @Test
    fun goalkeeperExecutionTranslatesEndpointWithTrainedJoystickOrigin() {
        val vec = GoalkeeperExecutionEngine.vectorFor(GoalkeeperAction.DIVE_LEFT, 640f, 288f)
        assertEquals(4, vec.size)
        val dx = vec[2] - vec[0]
        val dy = vec[3] - vec[1]
        // Dive vector must retain real displacement (never collapsed to zero-length or raw off-origin anchor)
        assertTrue("Expected non-trivial dive displacement, got dx=$dx dy=$dy", hypot(dx, dy) > 15f)
        assertTrue(vec[0] in 0f..640f && vec[2] in 0f..640f)
        assertTrue(vec[1] in 0f..288f && vec[3] in 0f..288f)
    }

    @Test
    fun ownGoalAvoidanceAllowsKeeperClearanceOnCentralGoalArea() {
        val outfieldVerdict = OwnGoalAvoidanceEngine.evaluate(ShotDirection.CENTER, ThreatZone.GOAL_AREA, isKeeper = false)
        val keeperVerdict = OwnGoalAvoidanceEngine.evaluate(ShotDirection.CENTER, ThreatZone.GOAL_AREA, isKeeper = true)
        assertEquals(OwnGoalSafety.BLOCKED, outfieldVerdict)
        assertEquals(OwnGoalSafety.RISKY, keeperVerdict)
    }

    @Test
    fun goalBoundBallEngineSupportsLandscapeXAxisGoalLine() {
        // Landscape 640x288, user attacks +1 -> defended goal at LEFT (X = 0..goalLeftX)
        val res = GoalBoundBallEngine.goalBoundToLine(
            currentX = 120f,
            currentY = 144f,
            velocityX = -20f,
            velocityY = 0f,
            predictionValid = true,
            goalLeftX = 20f,
            goalRightX = 35f,
            goalDetected = true,
            goalBottomY = 190f,
            captureWidth = 640f,
            captureHeight = 288f,
            goalTopY = 98f,
            attackDirection = 1
        )
        assertTrue("Expected landscape shot toward left goal to be goal-bound: ${res.blockReason}", res.goalBound)
        assertTrue(res.predictedXAtLine in 98f..190f)
    }

    @Test
    fun dashPressureAndHybridMatrixEmitBoundedJoystickEndpoints() {
        InterceptionRuntimeRegistry.enabled = true
        InterceptionRuntimeRegistry.autoIntercept = true
        com.assistant.execution.CentralExecutionBus.start()
        com.assistant.execution.CentralExecutionBus.clearPending()
        try {
            val joyX = 640f * 0.182f
            val joyY = 288f * 0.648f

            OmnipotentDashPressureMatrix.computeHighAuthorityDefensiveVector(
                ballX = 500f, ballY = 50f,
                defX = 200f, defY = 200f,
                defHomeX = 150f, defHomeY = 144f,
                oppX = 510f, oppY = 50f,
                isPlayerHoldingPressure = true,
                joystickX = joyX, joystickY = joyY,
                offerEmergency = true,
                screenWidth = 640f, screenHeight = 288f
            )
            val dashReq = com.assistant.execution.CentralExecutionBus.consume()
            assertNotNull("Expected DashPressureMatrix to submit an emergency offer to CentralExecutionBus", dashReq)
            val dashLen = hypot(dashReq!!.endX - dashReq.startX, dashReq.endY - dashReq.startY)
            assertTrue("Dash joystick deflection should be bounded <= 110px, got $dashLen", dashLen in 10f..110f)
            com.assistant.execution.CentralExecutionBus.complete(dashReq.actionId)

            com.assistant.execution.CentralExecutionBus.clearPending()
            HybridOmnipotentMatrixEngine.computeGodspeedInterceptVector(
                myPlayerX = 200f, myPlayerY = 200f,
                oppPlayerX = 520f, oppPlayerY = 40f,
                oppVx = 2f, oppVy = 0f,
                ballX = 510f, ballY = 40f,
                ballVx = 2f, ballVy = 0f,
                isOpponentExecutingSkill = true,
                joystickX = joyX, joystickY = joyY,
                offerEmergency = true,
                screenWidth = 640f, screenHeight = 288f
            )
            val hybReq = com.assistant.execution.CentralExecutionBus.consume()
            assertNotNull("Expected HybridOmnipotentMatrixEngine to submit an emergency offer to CentralExecutionBus", hybReq)
            val hybLen = hypot(hybReq!!.endX - hybReq.startX, hybReq.endY - hybReq.startY)
            assertTrue("Hybrid joystick deflection should be bounded <= 110px, got $hybLen", hybLen in 10f..110f)
            com.assistant.execution.CentralExecutionBus.complete(hybReq.actionId)
        } finally {
            com.assistant.execution.CentralExecutionBus.clearPending()
            com.assistant.execution.CentralExecutionBus.stop("test-teardown")
        }
    }

    @Test
    fun transitionContributorEmitsMoveWithOwnerIdOnPossession() {
        // Seed off-ball frame first, then flip to possession (REGAIN branch 2) with midfield known
        TransitionContributor.contribute(liveFrame(hasBall = false, attackDirection = 1))
        val regainFrame = liveFrame(hasBall = true, attackDirection = 1).copy(
            midfieldFound = true,
            midfieldLineX = 280f,
            midfieldMinX = 200f,
            midfieldMaxX = 360f
        )
        val c = TransitionContributor.contribute(regainFrame)
        assertNotNull(c)
        assertEquals(ActionClass.MOVE, c!!.actionClass)
        assertEquals(1, c.targetEntityId)
    }

    @Test
    fun offsideRiskUsesVelocityPerSecondNotPerFrame() {
        val passer = TrackedPlayer(1, 200f, 144f, 0f, 0f, confidence = 0.9f, isUserTeam = true, lastSeenFrame = 1)
        // Receiver on defender's shoulder at x=310 (lastDefenderX=320):
        // Sprinting at +10 px/frame = +200 px/s -> in 0.12s moves +24px -> 334 > 320 -> elevated break risk 0.45f.
        // Stationary receiver stays at 310 <= 320 -> lower risk 0.25f.
        val sprinting = TrackedPlayer(
            id = 2, x = 310f, y = 144f,
            velocityX = 10f, velocityY = 0f,
            confidence = 0.9f, isUserTeam = true, lastSeenFrame = 1,
            velocityXPerSecond = 200f, velocityYPerSecond = 0f
        )
        val stationary = sprinting.copy(velocityX = 0f, velocityXPerSecond = 0f)
        val sprintOut = OffsideRiskEstimationEngine.analyze(
            PassingLaneGraph(listOf(PassingLane(passer, sprinting, 110f, 0.1f, false, 0.9f))),
            lastDefenderX = 320f
        )
        val statOut = OffsideRiskEstimationEngine.analyze(
            PassingLaneGraph(listOf(PassingLane(passer, stationary, 110f, 0.1f, false, 0.9f))),
            lastDefenderX = 320f
        )
        assertEquals(0.45f, sprintOut.lanes[0].risk, 0.001f)
        assertEquals(0.25f, statOut.lanes[0].risk, 0.001f)
    }

    @Test
    fun opponentPassLaneEngineScalesSpeedsToCaptureWidth() {
        val receiver = RuntimeEntity(2, 420f, 144f, 0f, 0f, 0.9f, teammate = false)
        val defender = RuntimeEntity(1, 340f, 159f, 0f, 0f, 0.9f, teammate = true, isControlled = true)
        val scaledLanes = OpponentPassLaneEngine.analyze(
            carrierX = 200f, carrierY = 144f,
            receivers = listOf(receiver),
            defender = defender,
            carrierHeadingRadians = 0f,
            captureWidth = 640f
        )
        val unscaledLanes = OpponentPassLaneEngine.analyze(
            carrierX = 200f, carrierY = 144f,
            receivers = listOf(receiver),
            defender = defender,
            carrierHeadingRadians = 0f,
            captureWidth = 1600f
        )
        assertEquals(1, scaledLanes.size)
        assertTrue("Scaled 640px lane should be reachable (risk=${scaledLanes[0].risk})", scaledLanes[0].reachable)
        assertEquals(unscaledLanes[0].ballTimeSec * 2.5f, scaledLanes[0].ballTimeSec, 0.002f)
        assertTrue(
            "Scaled 640px pass should carry higher intercept risk than 2.5x-inflated 1600px speeds",
            scaledLanes[0].risk > unscaledLanes[0].risk
        )
    }

    @Test
    fun shotTargetMathPreventsInsetInversionOnNarrowGoalsWhilePreservingWide35Px() {
        // Wide goal (width 120 >= 78): exact Ed 35px inset preserved
        val wide = ShotTargetMath.farCornerTarget(
            gkX = 200f, gkY = 144f,
            goalLeftPostX = 140f, goalLeftPostY = 100f,
            goalRightPostX = 260f, goalRightPostY = 188f,
            aimY = 170f
        )
        assertEquals(175f, wide.x, 0.001f)

        // Narrow far goal (width 40 < 70): inset must stay inside mouth (left < mid < right)
        val narrow = ShotTargetMath.farCornerTarget(
            gkX = 300f, gkY = 144f,
            goalLeftPostX = 280f, goalLeftPostY = 120f,
            goalRightPostX = 320f, goalRightPostY = 160f,
            aimY = 154f
        )
        assertTrue("Narrow far-goal aimX=${narrow.x} must stay inside [280, 300]", narrow.x in 280f..300f)
    }
}
