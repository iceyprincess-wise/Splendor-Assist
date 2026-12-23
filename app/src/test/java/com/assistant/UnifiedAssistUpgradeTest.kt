package com.assistant

import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.GestureBudgetGate
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.execution.UiExecutionGate
import com.assistant.hub.ButtonHubCoordinator
import com.assistant.hub.TacticalHudCueBuilder
import com.assistant.hub.VisionSurroundingsAnalyzer
import com.assistant.overlay.interceptor.GoalMouthGeometry
import com.assistant.runtime.ActionClass
import com.assistant.runtime.GameplayEngineRegistry
import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import com.assistant.runtime.ZoneDistribution
import com.assistant.vision.CameraProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 5 verification suite covering the Unified 5-Domain Assist & Android API Upgrade:
 *  - Phase 1: ML Kit OCR retirement & GameCoexistenceGovernor thermal gating
 *  - Phase 2: AssistMode switching, 5-Domain Reactive filter, restored V5 AgilityContributor
 *  - Phase 3: API 26+ ContinuousJoystickStrokeController, API 29+ OS thermal FPS step-down
 *  - Phase 4: Landscape OffsideRiskEstimationEngine (+/-1), Landscape GoalMouthGeometry,
 *             and Read-Only TacticalHudCueBuilder with Radar/Top-HUD exclusion invariants
 */
class UnifiedAssistUpgradeTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        CameraProfile.setCaptureScale(480, 216, 1600, 720)
        MemoryCaptureGateEngine.resetForTest()
        GameCoexistenceGovernor.onOsThermalStatusChanged(0)
        SmartAssistRepository.setEnabledForTest(true)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        ButtonHubCoordinator.reset()
        GestureBudgetGate.reset()
        HybridExecutionTerminal.resetDedupForTest()
        UiExecutionGate.reset()
        CentralExecutionBus.start()
        CentralExecutionBus.clearPending()
        GameplayEngineRegistry.resetAll()
    }

    @After
    fun tearDown() {
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        AgilityContributor.nativeComputeOverride = null
        AgilityContributor.reset()
        MemoryCaptureGateEngine.resetForTest()
        GameCoexistenceGovernor.onOsThermalStatusChanged(0)
        SmartAssistRepository.setEnabledForTest(true)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        ButtonHubCoordinator.reset()
        CentralExecutionBus.clearPending()
        CentralExecutionBus.stop("unified-test-teardown")
        GameplayEngineRegistry.resetAll()
    }

    // ---- Phase 1: OCR retirement & thermal governor ----

    @Test
    fun ocrIsPermanentlyRetiredInGovernor() {
        assertFalse(GameCoexistenceGovernor.shouldRunOcr())
        assertEquals(Long.MAX_VALUE, GameCoexistenceGovernor.recommendedOcrIntervalMs())
    }

    // ---- Phase 2: AssistMode & 5-Domain Reactive Assist ----

    @Test
    fun assistModeUpdatesCoordinatorAndHudFlags() {
        SmartAssistRepository.setAssistModeForTest(AssistMode.BUTTON_HUB)
        assertTrue(ButtonHubCoordinator.strictButtonHubOnly)
        assertTrue(ButtonHubCoordinator.overlayPadsEnabled)

        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        assertFalse(ButtonHubCoordinator.strictButtonHubOnly)
        assertFalse(ButtonHubCoordinator.overlayPadsEnabled)

        SmartAssistRepository.setAssistModeForTest(AssistMode.VISUAL_HUD_ONLY)
        assertFalse(ButtonHubCoordinator.strictButtonHubOnly)
        assertFalse(ButtonHubCoordinator.overlayPadsEnabled)
        assertTrue(SmartAssistRepository.visualHudOverlayEnabled())
    }

    @Test
    fun visualHudOnlyModeDispatchesZeroActions() {
        AppContributorRegistration.ensureRegistered()
        SmartAssistRepository.setAssistModeForTest(AssistMode.VISUAL_HUD_ONLY)
        CentralExecutionBus.clearPending()
        RuntimeDecisionLoop.onFrame(sampleLandscapeAttackingFrame())
        assertNull(CentralExecutionBus.consume())
    }

    @Test
    fun reactive5DomainSetContainsCoreDomainsAndExcludesStatIllusions() {
        val core = AppContributorRegistration.REACTIVE_5_DOMAIN_ENGINES
        assertTrue("Agility" in core)
        assertTrue("MagneticFeet" in core)
        assertTrue("Passing" in core)
        assertTrue("Shot" in core)
        assertTrue("OurInterception" in core)
        assertTrue("ThreatPriority" in core)
        assertFalse("PhysicalBarge" in core)
        assertFalse("BodyWeightPress" in core)
        assertFalse("DREADNOUGHT_BUMPER" in core)
    }

    // ---- Phase 2: Restored V5 AgilityContributor ----

    @Test
    fun agilityContributorScalesUnitsAcrossCaptureResolutionsAndEmitsMoveVsEvade() {
        var seenNear480 = 0f
        var seenNear640 = 0f

        // 1. Normal close-control micro-shield -> MOVE at 480x216 (0.30x scale)
        AgilityContributor.reset()
        AgilityContributor.nativeComputeOverride = { _, nearUnits, _, _, _, out ->
            seenNear480 = nearUnits
            out[0] = 11.0f  // stabilityBoost
            out[1] = 0.86f  // controlRetentionBoost (confidence)
            out[2] = 0.45f  // turnAssist
            out[3] = 20.0f  // shieldAngleDeg
            out[4] = 80.0f  // shieldDurationMs
            out[5] = 1.0f   // activeFlag (>= 0.1f)
            out[6] = -35.0f // escapeAngleDeg
            out[7] = 0.20f  // burstScore (below latch threshold -> MOVE)
            out[8] = 0.55f  // threatLevel
            out[9] = 18.0f  // predictedDist
            true
        }
        val moveContrib = AgilityContributor.contribute(sampleLandscapeAttackingFrame(capW = 480f, capH = 216f))
        assertNotNull(moveContrib)
        assertEquals(ActionClass.MOVE, moveContrib!!.actionClass)
        assertEquals("Agility", moveContrib.engine)
        assertTrue(moveContrib.confidence >= 0.80f)

        // 2. Burst-latched explosive exit -> EVADE at 640x288 (0.40x scale)
        AgilityContributor.reset()
        AgilityContributor.nativeComputeOverride = { _, nearUnits, _, _, _, out ->
            seenNear640 = nearUnits
            out[0] = 13.5f  // stabilityBoost
            out[1] = 0.91f  // controlRetentionBoost
            out[2] = 0.85f  // turnAssist
            out[3] = 20.0f  // shieldAngleDeg
            out[4] = 95.0f  // shieldDurationMs
            out[5] = 1.0f   // activeFlag
            out[6] = -40.0f // escapeAngleDeg
            out[7] = 0.92f  // burstScore (triggers AgilityBurstLatch -> EVADE)
            out[8] = 0.90f  // threatLevel
            out[9] = 10.0f  // predictedDist
            true
        }
        val evadeContrib = AgilityContributor.contribute(sampleLandscapeAttackingFrame(capW = 640f, capH = 288f))
        assertNotNull(evadeContrib)
        assertEquals(ActionClass.EVADE, evadeContrib!!.actionClass)

        // Resolution invariance: 480 / 640 == 0.75
        assertEquals(0.75f, seenNear480 / seenNear640, 0.02f)

        // 3. No possession -> returns null cleanly
        val noBall = AgilityContributor.contribute(sampleLandscapeAttackingFrame().copy(hasBall = false))
        assertNull(noBall)
    }

    // ---- Phase 3: API 26+ ContinuousJoystickStrokeController ----

    @Test
    fun continuousJoystickStrokeChainsAndResetsCleanly() {
        val ctrl = ContinuousJoystickStrokeController(
            maxChainIdleMs = 150L,
            maxContinuousSteps = 3,
            maxJumpPx = 120f
        )

        val p1 = ctrl.planNext(ActionClass.MOVE, 160f, 520f, 200f, 510f, nowMs = 1000L)
        assertEquals(ContinuousJoystickStrokeController.StrokePlanKind.START_CONTINUED, p1.kind)
        assertTrue(p1.willContinue)
        assertTrue(ctrl.chainActive)

        val p2 = ctrl.planNext(ActionClass.EVADE, 160f, 520f, 225f, 495f, nowMs = 1050L)
        assertEquals(ContinuousJoystickStrokeController.StrokePlanKind.CONTINUE_CHAIN, p2.kind)
        assertEquals(200f, p2.fromX, 0.01f)
        assertEquals(510f, p2.fromY, 0.01f)
        assertTrue(p2.willContinue)

        // Step 3 reaches maxContinuousSteps -> FINISH_CHAIN (willContinue = false)
        val p3 = ctrl.planNext(ActionClass.MOVE, 160f, 520f, 240f, 490f, nowMs = 1100L)
        assertEquals(ContinuousJoystickStrokeController.StrokePlanKind.FINISH_CHAIN, p3.kind)
        assertFalse(p3.willContinue)
        assertFalse(ctrl.chainActive)

        // Discrete PASS forces ONE_SHOT and resets any active chain
        ctrl.planNext(ActionClass.MOVE, 160f, 520f, 200f, 510f, nowMs = 2000L)
        assertTrue(ctrl.chainActive)
        val pPass = ctrl.planNext(ActionClass.PASS, 1320f, 580f, 1320f, 580f, nowMs = 2040L)
        assertEquals(ContinuousJoystickStrokeController.StrokePlanKind.ONE_SHOT, pPass.kind)
        assertFalse(pPass.willContinue)
        assertFalse(ctrl.chainActive)

        // Idle expiry starts a fresh chain instead of continuing a stale pointer
        ctrl.planNext(ActionClass.MOVE, 160f, 520f, 200f, 510f, nowMs = 3000L)
        val pExpired = ctrl.planNext(ActionClass.MOVE, 160f, 520f, 210f, 510f, nowMs = 3500L)
        assertEquals(ContinuousJoystickStrokeController.StrokePlanKind.START_CONTINUED, pExpired.kind)
    }

    // ---- Phase 3: API 29+ Thermal + FPS presets ----

    @Test
    fun memoryCaptureGateSupportsLowFpsPresetsAndOsThermalStepDown() {
        MemoryCaptureGateEngine.setTargetFps(20)
        assertEquals(20, MemoryCaptureGateEngine.targetFps)
        assertEquals(50L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))

        MemoryCaptureGateEngine.setTargetFps(12)
        assertEquals(12, MemoryCaptureGateEngine.targetFps)
        assertEquals(83L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))

        MemoryCaptureGateEngine.setTargetFps(10)
        assertEquals(10, MemoryCaptureGateEngine.targetFps)
        assertEquals(100L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))

        // Thermal step-down overrides even a 60 FPS target
        MemoryCaptureGateEngine.setTargetFps(60)
        assertEquals(16L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))

        MemoryCaptureGateEngine.onOsThermalStatusChanged(2) // THERMAL_STATUS_MODERATE
        assertEquals(66L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))

        MemoryCaptureGateEngine.onOsThermalStatusChanged(3) // THERMAL_STATUS_SEVERE
        assertEquals(100L, MemoryCaptureGateEngine.recommendedIntervalMs(inGameOverride = true))
    }

    // ---- Phase 4: Symmetric Landscape Offside ----

    @Test
    fun offsideRiskWorksSymmetricallyForRightAndLeftAttacks() {
        val passerR = trackedPlayer(id = 1, x = 260f, y = 110f, isUser = true)
        val onsideR = trackedPlayer(id = 2, x = 360f, y = 100f, isUser = true)
        val offsideR = trackedPlayer(id = 3, x = 425f, y = 120f, isUser = true)
        val graphR = PassingLaneGraph(
            listOf(
                PassingLane(passerR, onsideR, distance = 100f, pressure = 0.1f, blocked = false, score = 0.9f),
                PassingLane(passerR, offsideR, distance = 165f, pressure = 0.1f, blocked = false, score = 0.9f)
            )
        )
        val resR = OffsideRiskEstimationEngine.analyze(graphR, lastDefenderX = 400f, attackDirection = +1)
        val onsideVerdictR = resR.lanes.first { it.lane.receiver.id == 2 }
        val offsideVerdictR = resR.lanes.first { it.lane.receiver.id == 3 }
        assertTrue(onsideVerdictR.safe)
        assertFalse(offsideVerdictR.safe)
        assertTrue(offsideVerdictR.risk >= 0.70f)

        // Now attacking LEFT (-1): goal is at x = 0, last defender at x = 100
        val passerL = trackedPlayer(id = 11, x = 240f, y = 110f, isUser = true)
        val onsideL = trackedPlayer(id = 12, x = 135f, y = 100f, isUser = true)
        val offsideL = trackedPlayer(id = 13, x = 75f, y = 120f, isUser = true)
        val graphL = PassingLaneGraph(
            listOf(
                PassingLane(passerL, onsideL, distance = 105f, pressure = 0.1f, blocked = false, score = 0.9f),
                PassingLane(passerL, offsideL, distance = 165f, pressure = 0.1f, blocked = false, score = 0.9f)
            )
        )
        val resL = OffsideRiskEstimationEngine.analyze(graphL, lastDefenderX = 100f, attackDirection = -1)
        val onsideVerdictL = resL.lanes.first { it.lane.receiver.id == 12 }
        val offsideVerdictL = resL.lanes.first { it.lane.receiver.id == 13 }
        assertTrue(onsideVerdictL.safe)
        assertFalse(offsideVerdictL.safe)
        assertTrue(offsideVerdictL.risk >= 0.70f)
    }

    // ---- Phase 4: Landscape GoalMouthGeometry ----

    @Test
    fun goalMouthGeometryHandlesLandscapeGoalsAndOpenCornerTargeting() {
        val rightMouth = GoalMouthGeometry.fromBox(
            goalDetected = true,
            goalLeftX = 444f,
            goalRightX = 472f,
            goalTopY = 74f,
            goalBottomY = 142f,
            captureWidth = 480f,
            captureHeight = 216f
        )
        assertTrue(rightMouth.valid)
        assertTrue(rightMouth.isLandscape)
        assertFalse(rightMouth.goalOnLeft)
        assertTrue(rightMouth.isInsideMouth(456f, 108f))
        assertFalse(rightMouth.isInsideMouth(420f, 108f))

        // Keeper leaning lower (y = 124 > center 108) -> open corner is UPPER post
        val upperCorner = rightMouth.openCornerTarget(keeperX = 450f, keeperY = 124f)
        assertNotNull(upperCorner)
        assertEquals(444f, upperCorner!!.first, 0.01f)
        assertTrue(upperCorner.second < 108f)

        // Left goal with keeper leaning upper (y = 90 < center 108) -> open corner is LOWER post
        val leftMouth = GoalMouthGeometry.fromBox(
            goalDetected = true,
            goalLeftX = 8f,
            goalRightX = 36f,
            goalTopY = 74f,
            goalBottomY = 142f,
            captureWidth = 480f,
            captureHeight = 216f
        )
        assertTrue(leftMouth.valid)
        assertTrue(leftMouth.isLandscape)
        assertTrue(leftMouth.goalOnLeft)
        val lowerCorner = leftMouth.openCornerTarget(keeperX = 28f, keeperY = 90f)
        assertNotNull(lowerCorner)
        assertEquals(36f, lowerCorner!!.first, 0.01f)
        assertTrue(lowerCorner.second > 108f)
    }

    // ---- Phase 4: Read-Only TacticalHudCueBuilder & Protected Zone Invariant ----

    @Test
    fun tacticalHudCueBuilderBuildsAttackingAndDefendingCuesWithoutTouchingRadarOrTopHud() {
        // Verify clampSafePoint across extreme protected coordinates
        val testPoints = listOf(
            0.50f to 0.02f, // top HUD center
            0.10f to 0.08f, // top HUD left
            0.50f to 0.86f, // dead center of Radar minimap
            0.35f to 0.78f, // left side of Radar
            0.68f to 0.92f  // right bottom of Radar
        )
        for ((x, y) in testPoints) {
            val (sx, sy) = TacticalHudCueBuilder.clampSafePoint(x, y)
            assertFalse(
                "Clamped point ($sx, $sy) from ($x, $y) must stay outside protected capture zones",
                TacticalHudCueBuilder.isInProtectedCaptureZone(sx, sy)
            )
        }

        // Attacking frame: pass lane + press escape + offside line + open goal corner
        val attackHud = TacticalHudCueBuilder.build(sampleLandscapeAttackingFrame())
        assertTrue(attackHud.active)
        assertNotNull(attackHud.passLane)
        assertNotNull(attackHud.pressEscape)
        assertNotNull(attackHud.offsideLineNormX)
        assertNotNull(attackHud.goalCue)
        assertFalse(attackHud.goalCue!!.isGkRushAlert)
        assertFalse(
            TacticalHudCueBuilder.isInProtectedCaptureZone(
                attackHud.passLane!!.endNormX,
                attackHud.passLane!!.endNormY
            )
        )

        // Defending frame in own box: cutback threat + 1v1 GK rush alert
        val defendFrame = sampleLandscapeAttackingFrame().copy(
            hasBall = false,
            ownerId = 20,
            ballX = 52f,
            ballY = 108f,
            entities = listOf(
                RuntimeEntity(id = 1, x = 76f, y = 114f, velocityX = 0f, velocityY = 0f, confidence = 0.95f, teammate = true, isControlled = true),
                RuntimeEntity(id = 20, x = 50f, y = 108f, velocityX = -1f, velocityY = 0f, confidence = 0.95f, teammate = false),
                RuntimeEntity(id = 21, x = 68f, y = 84f, velocityX = -1f, velocityY = 0f, confidence = 0.92f, teammate = false)
            ),
            goalDetected = false
        )
        val defendHud = TacticalHudCueBuilder.build(defendFrame)
        assertTrue(defendHud.active)
        assertNotNull(defendHud.cutbackThreat)
        assertNotNull(defendHud.goalCue)
        assertTrue(defendHud.goalCue!!.isGkRushAlert)
    }

    // ---- Helpers ----

    private fun trackedPlayer(id: Int, x: Float, y: Float, isUser: Boolean) = TrackedPlayer(
        id = id,
        x = x,
        y = y,
        velocityX = 0f,
        velocityY = 0f,
        confidence = 0.95f,
        isUserTeam = isUser,
        lastSeenFrame = 1L
    )

    private fun sampleLandscapeAttackingFrame(capW: Float = 480f, capH: Float = 216f): RuntimeFrame {
        val sx = capW / 480f
        val sy = capH / 216f
        return RuntimeFrame(
            frameId = 100L,
            timestampMs = System.currentTimeMillis(),
            hasBall = true,
            ballX = 244f * sx,
            ballY = 108f * sy,
            ballVelocityX = 2f,
            ballVelocityY = 0f,
            playerCount = 3,
            opponentCount = 2,
            laneCount = 1,
            viableLaneCount = 1,
            passTargetX = 350f * sx,
            passTargetY = 92f * sy,
            bestLaneConfidence = 0.92f,
            defenderDensity = 0.40f,
            zones = ZoneDistribution(),
            confidence = 0.95f,
            enabled = true,
            panic = false,
            goalDetected = true,
            goalLeftX = 446f * sx,
            goalRightX = 472f * sx,
            goalTopY = 74f * sy,
            goalBottomY = 142f * sy,
            goalConfidence = 0.90f,
            goalkeeperVisible = true,
            goalkeeperX = 452f * sx,
            goalkeeperY = 122f * sy,
            entities = listOf(
                RuntimeEntity(id = 1, x = 240f * sx, y = 108f * sy, velocityX = 2f, velocityY = 0f, confidence = 0.96f, teammate = true, velocityXPerSecond = 40f, isControlled = true),
                RuntimeEntity(id = 2, x = 350f * sx, y = 92f * sy, velocityX = 3f, velocityY = 0f, confidence = 0.94f, teammate = true, velocityXPerSecond = 60f),
                RuntimeEntity(id = 20, x = 262f * sx, y = 106f * sy, velocityX = -1f, velocityY = 0f, confidence = 0.94f, teammate = false, velocityXPerSecond = -90f),
                RuntimeEntity(id = 21, x = 385f * sx, y = 116f * sy, velocityX = 0f, velocityY = 0f, confidence = 0.92f, teammate = false)
            ),
            ownerId = 1,
            attackDirection = 1,
            captureWidth = capW,
            captureHeight = capH,
            capturedAtNanos = System.nanoTime(),
            cursorId = 1
        )
    }
}
