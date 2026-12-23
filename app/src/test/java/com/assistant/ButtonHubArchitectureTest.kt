package com.assistant

import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionSource
import com.assistant.execution.GestureBudgetGate
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.execution.UiExecutionGate
import com.assistant.hub.ButtonHubCoordinator
import com.assistant.hub.ClassicControlCatalog
import com.assistant.hub.ClassicControlCatalog.ButtonGestureKind
import com.assistant.hub.ClassicControlCatalog.ButtonHubSlot
import com.assistant.hub.ClassicControlCatalog.ClassicCommand
import com.assistant.hub.ClassicControlCatalog.PitchPhase
import com.assistant.hub.VisionSurroundingsAnalyzer
import com.assistant.overlay.interceptor.OmnipotentGoalkeeperEngine
import com.assistant.overlay.repository.GoalkeeperRuntimeState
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
 * Comprehensive verification suite for the v394 Hybrid Button-Hub Architecture:
 *  1. Complete Konami eFootball Mobile Classic command classification (Attacking & Defending,
 *     TAP / HOLD / 4-way FLICK, purple Stunning Kicks, Call for Pressure, GK Rush Out).
 *  2. VisionSurroundingsAnalyzer: controlled player (blue cursor), nearest opponent & pressure tier,
 *     open pass / through lead targets, wing-cross & own-box zone detection.
 *  3. Strict Zero-Ghost-Touch invariant: ZERO dispatches when no button/overlay pad is touched,
 *     and ZERO autonomous GK dispatches unless Manual Overlay GK button is explicitly pressed/held.
 *  4. Hybrid Overlay Pad triggers (Pass/Switch, Through/Match-up, Shoot/Tackle, Manual GK) bypass
 *     over-finger deferral (so tapping Pass while holding the left joystick fires immediately)
 *     and produce authoritative 20 FPS strokes.
 *  5. Evdev Slot 4 (Dash / Dash & Pressure) Hub fires MagneticFeet / SharpTouch cleanly on lift
 *     and never while Slot 4 is untouched.
 *  6. Pruned contributor registry invariant (36 strictly button-wired contributors).
 */
class ButtonHubArchitectureTest {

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
        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        ButtonHubCoordinator.reset()
        ButtonHubCoordinator.strictButtonHubOnly = true
        ButtonHubCoordinator.foregroundProvider = { true }
        GestureBudgetGate.reset()
        GestureExecutionAuthority.ensureBudgetGateWired()
        HybridExecutionTerminal.resetDedupForTest()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        ControlMappingTrainer.reset()
        ButtonMappingEngine.resetProbe()
        UiExecutionGate.reset()
        CentralExecutionBus.start()
        CentralExecutionBus.clearPending()
        GameplayEngineRegistry.resetAll()
    }

    @After
    fun tearDown() {
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        ButtonHubCoordinator.reset()
        ButtonHubCoordinator.strictButtonHubOnly = true
        ButtonHubCoordinator.foregroundProvider = { VisionTrust.isGameForeground() }
        GestureBudgetGate.reset()
        GestureExecutionAuthority.ensureBudgetGateWired()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        UiExecutionGate.reset()
        CentralExecutionBus.clearPending()
        CentralExecutionBus.stop("test-teardown")
        GameplayEngineRegistry.resetAll()
    }

    private fun attackingFrame(
        carrierX: Float = 260f,
        carrierY: Float = 144f,
        oppX: Float = 290f,
        oppY: Float = 144f,
        receiverX: Float = 420f,
        receiverY: Float = 120f
    ): RuntimeFrame = RuntimeFrame(
        frameId = 50L,
        timestampMs = System.currentTimeMillis(),
        hasBall = true,
        ballX = carrierX + 4f,
        ballY = carrierY,
        ballVelocityX = 2f,
        ballVelocityY = 0f,
        playerCount = 3,
        opponentCount = 2,
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = receiverX,
        passTargetY = receiverY,
        bestLaneConfidence = 0.90f,
        defenderDensity = 0.35f,
        zones = ZoneDistribution(),
        confidence = 0.92f,
        enabled = true,
        panic = false,
        entities = listOf(
            RuntimeEntity(10, carrierX, carrierY, 1f, 0f, 0.95f, teammate = true, isControlled = true),
            RuntimeEntity(11, receiverX, receiverY, 2f, 0f, 0.90f, teammate = true, isControlled = false, velocityXPerSecond = 80f),
            RuntimeEntity(20, oppX, oppY, -1f, 0f, 0.92f, teammate = false),
            RuntimeEntity(21, 500f, 160f, 0f, 0f, 0.90f, teammate = false)
        ),
        ownerId = 10,
        cursorId = 10,
        captureWidth = 640f,
        captureHeight = 288f,
        attackDirection = 1
    )

    private fun defendingFrame(
        oppCarrierX: Float = 360f,
        oppCarrierY: Float = 144f,
        defX: Float = 320f,
        defY: Float = 148f
    ): RuntimeFrame = RuntimeFrame(
        frameId = 60L,
        timestampMs = System.currentTimeMillis(),
        hasBall = false,
        ballX = oppCarrierX,
        ballY = oppCarrierY,
        ballVelocityX = -4f,
        ballVelocityY = 0f,
        playerCount = 3,
        opponentCount = 2,
        laneCount = 0,
        viableLaneCount = 0,
        passTargetX = 0f,
        passTargetY = 0f,
        bestLaneConfidence = 0f,
        defenderDensity = 0.50f,
        zones = ZoneDistribution(),
        confidence = 0.92f,
        enabled = true,
        panic = false,
        entities = listOf(
            RuntimeEntity(10, defX, defY, 0f, 0f, 0.95f, teammate = true, isControlled = true),
            RuntimeEntity(12, 345f, 146f, 0f, 0f, 0.92f, teammate = true, isControlled = false),
            RuntimeEntity(1, 52f, 144f, 0f, 0f, 0.92f, teammate = true, isGoalkeeper = true),
            RuntimeEntity(20, oppCarrierX, oppCarrierY, -3f, 0f, 0.94f, teammate = false)
        ),
        ownerId = 20,
        defenderId = 10,
        cursorId = 10,
        captureWidth = 640f,
        captureHeight = 288f,
        attackDirection = 1
    )

    @Test
    fun classicControlCatalogMapsAllAttackingAndDefendingButtonsAndPurpleStunningFlicks() {
        // Gesture classifier
        assertEquals(ButtonGestureKind.TAP, ClassicControlCatalog.classifyGesture(4f, 5f, 80L))
        assertEquals(ButtonGestureKind.HOLD, ClassicControlCatalog.classifyGesture(3f, 2f, 240L))
        assertEquals(ButtonGestureKind.FLICK_LEFT, ClassicControlCatalog.classifyGesture(-45f, 8f, 90L))
        assertEquals(ButtonGestureKind.FLICK_RIGHT, ClassicControlCatalog.classifyGesture(50f, -6f, 90L))
        assertEquals(ButtonGestureKind.FLICK_UP, ClassicControlCatalog.classifyGesture(4f, -40f, 90L))
        assertEquals(ButtonGestureKind.FLICK_DOWN, ClassicControlCatalog.classifyGesture(-5f, 44f, 90L))

        // Attacking: Pass Hub (Slot 3)
        assertEquals(ClassicCommand.GROUND_PASS, ClassicControlCatalog.resolveCommand(ButtonHubSlot.PASS_SWITCH, ButtonGestureKind.TAP, PitchPhase.ATTACKING))
        val stunningLow = ClassicControlCatalog.resolveCommand(ButtonHubSlot.PASS_SWITCH, ButtonGestureKind.FLICK_LEFT, PitchPhase.ATTACKING)
        assertEquals(ClassicCommand.STUNNING_LOW_PASS, stunningLow)
        assertTrue(stunningLow.isPurpleStunning)
        val stunningCross = ClassicControlCatalog.resolveCommand(ButtonHubSlot.PASS_SWITCH, ButtonGestureKind.FLICK_RIGHT, PitchPhase.ATTACKING, inWingCrossZone = true)
        assertEquals(ClassicCommand.STUNNING_CROSS, stunningCross)
        assertTrue(stunningCross.isPurpleStunning)

        // Attacking: Through Hub (Slot 1)
        assertEquals(ClassicCommand.LOW_THROUGH, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.TAP, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.CHIPPED_THROUGH, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.FLICK_UP, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.STUNNING_LOW_THROUGH, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.FLICK_LEFT, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.STUNNING_CHIPPED_THROUGH, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.FLICK_RIGHT, PitchPhase.ATTACKING))

        // Attacking: Shoot Hub (Slot 2)
        assertEquals(ClassicCommand.NORMAL_SHOT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.TAP, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.CLEARANCE, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.TAP, PitchPhase.ATTACKING, inOwnDefensiveBox = true))
        assertEquals(ClassicCommand.CHIP_SHOT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.FLICK_UP, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.FINESSE_SHOT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.FLICK_DOWN, PitchPhase.ATTACKING))
        assertEquals(ClassicCommand.STUNNING_SHOT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.FLICK_LEFT, PitchPhase.ATTACKING))

        // Defending: Switch / Match-up / Tackle / Dash & Pressure
        assertEquals(ClassicCommand.CURSOR_SWITCH, ClassicControlCatalog.resolveCommand(ButtonHubSlot.PASS_SWITCH, ButtonGestureKind.TAP, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.DIRECTIONAL_SWITCH_RIGHT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.PASS_SWITCH, ButtonGestureKind.FLICK_RIGHT, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.MATCH_UP, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.HOLD, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.CALL_FOR_PRESSURE, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.FLICK_UP, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.GK_RUSH_OUT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.THROUGH_MATCHUP, ButtonGestureKind.FLICK_DOWN, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.STANDING_TACKLE, ClassicControlCatalog.resolveCommand(ButtonHubSlot.SHOOT_TACKLE, ButtonGestureKind.TAP, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.DASH_AND_PRESSURE, ClassicControlCatalog.resolveCommand(ButtonHubSlot.DASH_PRESSURE, ButtonGestureKind.HOLD, PitchPhase.DEFENDING))
        assertEquals(ClassicCommand.GK_RUSH_OUT, ClassicControlCatalog.resolveCommand(ButtonHubSlot.DASH_PRESSURE, ButtonGestureKind.FLICK_DOWN, PitchPhase.DEFENDING))
    }

    @Test
    fun visionSurroundingsAnalyzerFindsControlledPlayerNearestOpponentAndBestTargets() {
        val atk = attackingFrame(carrierX = 260f, carrierY = 144f, oppX = 285f, oppY = 144f, receiverX = 420f, receiverY = 120f)
        val snap = VisionSurroundingsAnalyzer.analyze(atk)
        assertEquals(PitchPhase.ATTACKING, snap.phase)
        assertEquals(10, snap.controlledPlayer?.id)
        assertEquals(20, snap.nearestOpponent?.id)
        assertEquals(25f, snap.nearestOpponentDistPx, 0.5f)
        assertEquals(VisionSurroundingsAnalyzer.PressureTier.TIGHT, snap.pressureTier)
        assertEquals(11, snap.bestPassTarget?.entityId)
        assertNotNull(snap.bestThroughTarget)
        assertTrue("Through target must lead ahead of running receiver", snap.bestThroughTarget!!.x > 420f)

        val def = defendingFrame(oppCarrierX = 360f, oppCarrierY = 144f, defX = 320f, defY = 148f)
        val defSnap = VisionSurroundingsAnalyzer.analyze(def)
        assertEquals(PitchPhase.DEFENDING, defSnap.phase)
        assertEquals(10, defSnap.controlledPlayer?.id)
        assertEquals(20, defSnap.ballCarrier?.id)
        assertEquals(12, defSnap.bestSwitchDefender?.id)
    }

    @Test
    fun strictButtonHubBlocksAutonomousFireAndGatesGoalkeeperStrictlyOnOverlayButton() {
        // 1. With no button touched and no manual GK press, onVisionFrame MUST dispatch nothing!
        SmartAssistRepository.setEnabledForTest(true)
        val frame = defendingFrame()
        assertFalse("Strict mode must emit ZERO autonomous dispatches when untouched", ButtonHubCoordinator.onVisionFrame(frame))
        assertNull("Bus must remain completely empty with zero ghost touches", CentralExecutionBus.consume())

        // 2. OmnipotentGoalkeeperEngine must NOT auto-fire while Manual GK overlay button is untouched!
        GoalkeeperRuntimeState.enabled = true
        assertFalse(ButtonHubCoordinator.isManualGkArmed())
        val autoGk = OmnipotentGoalkeeperEngine.processGoalkeeperDefensiveLayer(
            ballX = 100f, ballY = 144f, gkX = 40f, gkY = 144f,
            nearestAttackerX = 95f, nearestAttackerY = 144f,
            pressureButtonX = 578f, pressureButtonY = 238f,
            joystickX = 115f, joystickY = 207f,
            screenWidth = 640f, screenHeight = 288f
        )
        assertFalse("GK must NEVER auto-fire without Manual Overlay GK button", autoGk)

        // 3. Pressing the Manual Overlay GK button arms GK immediately and dispatches GK Rush/Save!
        FrameAssembler.seedFrameForTest(frame)
        val gkOut = ButtonHubCoordinator.onManualGkButtonChanged(pressed = true)
        assertNotNull(gkOut)
        assertTrue(ButtonHubCoordinator.isManualGkArmed())
        assertTrue("Manual GK overlay press must dispatch immediately", gkOut!!.dispatched)
        assertEquals(ExecutionSource.GOALKEEPER, gkOut.request!!.source)
        assertTrue(gkOut.request!!.buttonHubTriggered)
        assertTrue(gkOut.request!!.bypassOverFinger)
        assertTrue("GK Rush stroke must flick downward (+Y)", gkOut.request!!.endY > gkOut.request!!.startY + 15f)
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }

        // 4. Releasing the Manual Overlay GK button disarms immediately -> zero lingering ghost touches!
        ButtonHubCoordinator.onManualGkButtonChanged(pressed = false)
        assertFalse("Releasing Manual GK button must disarm immediately", ButtonHubCoordinator.isManualGkArmed())
        FrameAssembler.reset()
    }

    @Test
    fun overlayButtonPadsDispatchImmediatelyEvenWhileLeftThumbHoldsJoystick() {
        // Simulate left thumb holding the left joystick (fingerDown = true!)
        GestureBudgetGate.fingerDownProvider = { true }
        val atk = attackingFrame()

        // Tap Pass pad -> MUST bypass over-finger deferral and submit crisp Ground Pass immediately!
        val passOut = ButtonHubCoordinator.onOverlayPadGesture(
            slot = ButtonHubSlot.PASS_SWITCH,
            gesture = ButtonGestureKind.TAP,
            holdDurationMs = 75L,
            frameOverride = atk
        )
        assertTrue("Overlay Pass tap must dispatch even while left stick is held", passOut.dispatched)
        assertEquals(ClassicCommand.GROUND_PASS, passOut.command)
        assertTrue(passOut.request!!.bypassOverFinger)
        assertTrue("Duration must be authoritative >= 62ms", passOut.request!!.duration >= 62L)
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }
        GestureBudgetGate.resetPacing()

        // Flick Pass pad LEFT -> Stunning Low Pass (purple) with leftward stroke!
        val stunOut = ButtonHubCoordinator.onOverlayPadGesture(
            slot = ButtonHubSlot.PASS_SWITCH,
            gesture = ButtonGestureKind.FLICK_LEFT,
            holdDurationMs = 95L,
            frameOverride = atk
        )
        assertTrue(stunOut.dispatched)
        assertEquals(ClassicCommand.STUNNING_LOW_PASS, stunOut.command)
        assertTrue("Stunning Low Pass must flick LEFT (-X)", stunOut.request!!.endX < stunOut.request!!.startX - 20f)
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }
        GestureBudgetGate.resetPacing()

        // Flick Shoot pad DOWN -> Finesse Shot with downward stroke!
        val finesseOut = ButtonHubCoordinator.onOverlayPadGesture(
            slot = ButtonHubSlot.SHOOT_TACKLE,
            gesture = ButtonGestureKind.FLICK_DOWN,
            holdDurationMs = 110L,
            frameOverride = atk
        )
        assertTrue(finesseOut.dispatched)
        assertEquals(ClassicCommand.FINESSE_SHOT, finesseOut.command)
        assertTrue("Finesse Shot must flick DOWN (+Y)", finesseOut.request!!.endY > finesseOut.request!!.startY + 18f)
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }
    }

    @Test
    fun evdevSlot4DashPressureHubFiresMagneticFeetOnReleaseAndNeverWhenUntouched() {
        GameplayEngineRegistry.register(com.assistant.gameplay.AbsoluteMagneticFeetEngine())
        SmartAssistRepository.setEnabledForTest(true)
        val def = defendingFrame()

        // Simulate real evdev Slot 4 (Dash & Pressure at ~0.9044, 0.8292) hold then lift
        val t0 = System.currentTimeMillis()
        PhysicalTouchState.onGeteventDown(t0)
        PhysicalTouchState.onHardwareTouchSnapshot(
            normXs = floatArrayOf(0.9044f),
            normYs = floatArrayOf(0.8292f),
            count = 1,
            isDown = true,
            now = t0
        )
        // While finger is still DOWN on native Dash & Pressure -> must NOT interrupt native hold
        assertFalse(ButtonHubCoordinator.onVisionFrame(def, nowMs = t0 + 80L))

        // Lift finger -> DashPressureHub fires MagneticFeet / DashPressure follow-up cleanly!
        PhysicalTouchState.onGeteventUp(t0 + 260L)
        assertTrue(
            "Dash & Pressure release must fire DashPressureHub (MagneticFeet)",
            ButtonHubCoordinator.onVisionFrame(def, nowMs = t0 + 290L)
        )
        val req = CentralExecutionBus.consume()
        assertNotNull(req)
        assertTrue(req!!.buttonHubTriggered)
        assertEquals(ActionClass.DEFEND, req.actionClass)
        assertTrue("Expected DASH_PRESSURE hub engine label, got ${req.engine}", req.engine.startsWith("DASH_PRESSURE:"))
        CentralExecutionBus.complete(req.actionId)
    }

    @Test
    fun expectedContributorCountMatches34ButtonWiredEngines() {
        assertEquals(34, AppContributorRegistration.EXPECTED_CONTRIBUTOR_COUNT)
        val allHubWired = ButtonHubCoordinator.PASS_SWITCH_ATTACK_ENGINES +
            ButtonHubCoordinator.PASS_SWITCH_DEFEND_ENGINES +
            ButtonHubCoordinator.THROUGH_MATCHUP_ATTACK_ENGINES +
            ButtonHubCoordinator.THROUGH_MATCHUP_DEFEND_ENGINES +
            ButtonHubCoordinator.SHOOT_TACKLE_ATTACK_ENGINES +
            ButtonHubCoordinator.SHOOT_TACKLE_DEFEND_ENGINES +
            ButtonHubCoordinator.DASH_PRESSURE_ATTACK_ENGINES +
            ButtonHubCoordinator.DASH_PRESSURE_DEFEND_ENGINES +
            ButtonHubCoordinator.MANUAL_GK_ENGINES
        assertEquals("Every retained contributor must be wired to a Button Hub", 34, allHubWired.size)
        assertTrue("Restored V5 Agility must be wired", "Agility" in allHubWired)
        assertFalse("PhysicalBarge stat illusion removed", "PhysicalBarge" in allHubWired)
        assertFalse("BodyWeightPress stat illusion removed", "BodyWeightPress" in allHubWired)
        assertFalse("DREADNOUGHT_BUMPER stat illusion removed", "DREADNOUGHT_BUMPER" in allHubWired)
    }
}
