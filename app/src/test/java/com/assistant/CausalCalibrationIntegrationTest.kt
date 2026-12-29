package com.assistant

import com.assistant.calibration.CausalAttribution
import com.assistant.calibration.CausalCalibrationPlane
import com.assistant.execution.AimMotion
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.UiExecutionGate
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.RuntimeEntity
import com.assistant.runtime.RuntimeFrame
import com.assistant.runtime.ZoneDistribution
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CausalCalibrationIntegrationTest {

    @Before
    fun setUp() {
        UiExecutionGate.reset()
        ActionOutcomeVerifier.reset()
        CausalCalibrationPlane.reset()
        EngineCreditStore.reset()
        GestureTimingFeedbackEngine.reset()
        RuntimeDecisionLoop.reset()
    }

    @After
    fun tearDown() {
        UiExecutionGate.reset()
        ActionOutcomeVerifier.reset()
        CausalCalibrationPlane.reset()
        EngineCreditStore.reset()
        GestureTimingFeedbackEngine.reset()
        RuntimeDecisionLoop.reset()
    }

    private fun testFrame(
        frameId: Long = 100L,
        hasBall: Boolean = true,
        ballX: Float = 300f,
        ballY: Float = 144f,
        ballVxPs: Float = 0f,
        ballVyPs: Float = 0f,
        ownerId: Int? = 10,
        cursorId: Int? = 10,
        confidence: Float = 0.85f,
        capturedAtNanos: Long = System.nanoTime(),
        userIntentMask: Int = 0,
        entities: List<RuntimeEntity> = listOf(
            RuntimeEntity(10, 300f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true),
            RuntimeEntity(11, 410f, 144f, 0f, 0f, 0.9f, teammate = true)
        )
    ): RuntimeFrame = RuntimeFrame(
        frameId = frameId,
        timestampMs = frameId * 50L,
        hasBall = hasBall,
        ballX = ballX,
        ballY = ballY,
        playerCount = entities.count { it.teammate },
        opponentCount = entities.count { !it.teammate },
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = 410f,
        passTargetY = 144f,
        bestLaneConfidence = 0.8f,
        defenderDensity = 0.2f,
        zones = ZoneDistribution(),
        confidence = confidence,
        enabled = true,
        panic = false,
        entities = entities,
        ownerId = ownerId,
        defenderId = if (!hasBall) cursorId else null,
        attackDirection = 1,
        captureWidth = 640f,
        captureHeight = 288f,
        capturedAtNanos = capturedAtNanos,
        predictedAtNanos = capturedAtNanos,
        ballVelocityXPerSecond = ballVxPs,
        ballVelocityYPerSecond = ballVyPs,
        passTargetId = 11,
        userIntentMask = userIntentMask,
        cursorId = cursorId
    )

    @Test
    fun actionOutcomeVerifierIsolatesUserHeldSlotWithoutCreditLeakage() {
        val pre = testFrame(frameId = 10L, hasBall = true, ownerId = 10, cursorId = 10, userIntentMask = 0)
        val passReq = ExecutionRequest(
            actionId = "PASS-USER-OVERLAP",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.PASS.ordinal,
            startX = 500f,
            startY = 200f,
            endX = 515f,
            endY = 200f,
            duration = 64L,
            actionClass = ActionClass.PASS,
            engine = "Passing",
            targetEntityId = 11
        )
        ActionOutcomeVerifier.recordDispatch(passReq, pre)
        ActionOutcomeVerifier.confirmDispatch("PASS-USER-OVERLAP")

        // Post-frame shows user holding PASS slot (slot 3) while possession transfers.
        val postUserHeld = testFrame(
            frameId = 11L,
            hasBall = true,
            ballX = 412f,
            ballY = 144f,
            ownerId = 11,
            cursorId = 11,
            capturedAtNanos = System.nanoTime() + 90_000_000L,
            userIntentMask = UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)
        )
        ActionOutcomeVerifier.verify(postUserHeld)

        val records = CausalCalibrationPlane.recentRecords()
        assertEquals(1, records.size)
        assertEquals(CausalAttribution.USER_ASSISTED, records.first().attribution)
        assertEquals("user-slot-held", records.first().causeReason)
        assertEquals(0L, CausalCalibrationPlane.totalAutonomousSamples())
        assertEquals(1.0f, EngineCreditStore.credit("Passing"), 0.0001f)
        assertEquals(1.0f, ActionOutcomeVerifier.confidenceFactor(ActionClass.PASS), 0.0001f)
    }

    @Test
    fun unrelatedUserSlotDoesNotSuppressAutonomousPassConfirmation() {
        val pre = testFrame(frameId = 20L, hasBall = true, ownerId = 10, cursorId = 10, userIntentMask = 0)
        val passReq = ExecutionRequest(
            actionId = "PASS-UNRELATED-SLOT",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.PASS.ordinal,
            startX = 500f,
            startY = 200f,
            endX = 515f,
            endY = 200f,
            duration = 64L,
            actionClass = ActionClass.PASS,
            engine = "Passing",
            targetEntityId = 11,
            aimMotion = AimMotion(300f, 144f, 410f, 144f, 0f, 0f, System.nanoTime(), 20f, 640f, 288f)
        )
        GestureTimingFeedbackEngine.recordSubmission("PASS-UNRELATED-SLOT", ActionClass.PASS)
        GestureTimingFeedbackEngine.recordDispatch("PASS-UNRELATED-SLOT", ActionClass.PASS)
        ActionOutcomeVerifier.recordDispatch(passReq, pre)
        ActionOutcomeVerifier.confirmDispatch("PASS-UNRELATED-SLOT")

        // User holds SHOOT (slot 2), NOT PASS (slot 3).
        val post = testFrame(
            frameId = 21L,
            hasBall = true,
            ballX = 412f,
            ballY = 144f,
            ownerId = 11,
            cursorId = 11,
            capturedAtNanos = System.nanoTime() + 100_000_000L,
            userIntentMask = UserIntentVision.slotBit(UserIntentVision.SLOT_SHOOT)
        )
        ActionOutcomeVerifier.verify(post)

        val records = CausalCalibrationPlane.recentRecords()
        assertEquals(1, records.size)
        assertEquals(CausalAttribution.AUTONOMOUS_CONFIRMED, records.first().attribution)
        assertEquals(true, records.first().arrivalConfirmed)
        assertTrue(records.first().dispatchLatencyMs >= 0f)
        assertTrue(records.first().timeToEffectMs >= 32f)
    }

    @Test
    fun moveCausalConfirmationUpdatesEngineCreditAndCalibrationPlane() {
        // Seed credit slightly below 1.0 so positive update is directly observable.
        EngineCreditStore.recordOutcome("Agility", false)
        val seededCredit = EngineCreditStore.credit("Agility")
        assertTrue(seededCredit < 1.0f)

        val pre = testFrame(
            frameId = 30L,
            hasBall = true,
            ballX = 300f,
            ballY = 144f,
            ownerId = 10,
            cursorId = 10,
            entities = listOf(RuntimeEntity(10, 300f, 144f, 0f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        val moveReq = ExecutionRequest(
            actionId = "MOVE-CAUSAL",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.MOVE.ordinal,
            startX = 115f,
            startY = 212f,
            endX = 145f,
            endY = 212f,
            duration = 68L,
            actionClass = ActionClass.MOVE,
            engine = "Agility"
        )
        ActionOutcomeVerifier.recordDispatch(moveReq, pre)
        ActionOutcomeVerifier.confirmDispatch("MOVE-CAUSAL")

        val post = testFrame(
            frameId = 31L,
            hasBall = true,
            ballX = 312f,
            ballY = 144f,
            ownerId = 10,
            cursorId = 10,
            capturedAtNanos = System.nanoTime() + 80_000_000L,
            entities = listOf(RuntimeEntity(10, 312f, 144f, 12f, 0f, 0.9f, teammate = true, isControlled = true))
        )
        ActionOutcomeVerifier.verify(post)

        assertTrue("MOVE causal confirmation must lift EngineCreditStore", EngineCreditStore.credit("Agility") > seededCredit)
        val snap = CausalCalibrationPlane.snapshotFor(ActionClass.MOVE)
        assertEquals(1L, snap.autonomousConfirmed)
        assertTrue(snap.effectLatencyEmaMs >= 32f)
    }

    @Test
    fun switchAndThroughConfirmWithoutFalsePenaltyAndPopulateCalibration() {
        // SWITCH: cursor transitions 10 -> 14
        val preSwitch = testFrame(frameId = 40L, hasBall = false, ownerId = 99, cursorId = 10)
        val swReq = ExecutionRequest(
            actionId = "SW-OK",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.SWITCH.ordinal,
            startX = 486f,
            startY = 213f,
            endX = 506f,
            endY = 213f,
            duration = 64L,
            actionClass = ActionClass.SWITCH,
            engine = "PlayerSwitch"
        )
        ActionOutcomeVerifier.recordDispatch(swReq, preSwitch)
        ActionOutcomeVerifier.confirmDispatch("SW-OK")
        val postSwitch = testFrame(
            frameId = 41L,
            hasBall = false,
            ownerId = 99,
            cursorId = 14,
            capturedAtNanos = System.nanoTime() + 75_000_000L
        )
        ActionOutcomeVerifier.verify(postSwitch)
        assertEquals(1.0f, ActionOutcomeVerifier.confidenceFactor(ActionClass.SWITCH), 0.0001f)
        assertEquals(1L, CausalCalibrationPlane.snapshotFor(ActionClass.SWITCH).autonomousConfirmed)

        // THROUGH: ball released into open space with aligned velocity
        val preThrough = testFrame(frameId = 50L, hasBall = true, ownerId = 10, cursorId = 10)
        val thrReq = ExecutionRequest(
            actionId = "THR-OK",
            source = ExecutionSource.SMART_ASSIST,
            phase = ActionClass.THROUGH.ordinal,
            startX = 502f,
            startY = 155f,
            endX = 524f,
            endY = 155f,
            duration = 64L,
            actionClass = ActionClass.THROUGH,
            engine = "ThroughBall",
            aimMotion = AimMotion(300f, 144f, 450f, 144f, 0f, 0f, System.nanoTime(), 20f, 640f, 288f)
        )
        ActionOutcomeVerifier.recordDispatch(thrReq, preThrough)
        ActionOutcomeVerifier.confirmDispatch("THR-OK")
        val postThrough = testFrame(
            frameId = 51L,
            hasBall = false,
            ballX = 360f,
            ballY = 144f,
            ballVxPs = 180f,
            ballVyPs = 0f,
            ownerId = null,
            cursorId = 10,
            capturedAtNanos = System.nanoTime() + 70_000_000L
        )
        ActionOutcomeVerifier.verify(postThrough)
        assertEquals(1.0f, ActionOutcomeVerifier.confidenceFactor(ActionClass.THROUGH), 0.0001f)
        assertEquals(1L, CausalCalibrationPlane.snapshotFor(ActionClass.THROUGH).autonomousConfirmed)
    }

    @Test
    fun onlineParameterAdaptationUsesLiveCalibratedConfidenceWhenTemporalUnpopulated() {
        val state = GameStateSnapshot(confidence = 0.85f, fieldConfidence = 0.90f)
        val cal = RuntimeConfidenceCalibrationResult(
            calibratedConfidence = CausalCalibrationPlane.calibratedConfidence(state.confidence)
        )
        val res = OnlineParameterAdaptationEngine.analyze(cal, state, TemporalMemoryState(sampleCount = 0))
        // 0.85*0.45 + 0.85*0.25 + 0.90*0.15 + 1.0*0.15 = 0.880
        assertEquals(0.88f, res.adaptationGain, 0.01f)

        // When temporal history IS populated, legacy 7-term formula still runs.
        val popTemporal = TemporalMemoryState(
            sampleCount = 5,
            exponentialMovingAverage = 0.80f,
            rollingMean = 0.80f,
            temporalConfidence = 0.80f,
            confidenceVariance = 0.10f
        )
        val resPop = OnlineParameterAdaptationEngine.analyze(cal, state, popTemporal)
        assertTrue(resPop.adaptationGain in 0.75f..0.90f)
    }

    @Test
    fun runtimeDecisionLoopAppliesCalibrationDurationOffsetWithinSafetyClamps() {
        // Drive MOVE duration offset to +6ms via 3 no-response failures.
        repeat(3) { i ->
            CausalCalibrationPlane.recordOutcome(
                actionId = "mf$i",
                actionClass = ActionClass.MOVE,
                engine = "Agility",
                preFrameId = i.toLong(),
                postFrameId = i.toLong() + 2L,
                perceptionConfidence = 0.8f,
                dispatchLatencyMs = 8f,
                timeToEffectMs = -1f,
                attribution = CausalAttribution.AUTONOMOUS_FAILED,
                causeReason = "no-carrier-move"
            )
        }
        assertEquals(6L, CausalCalibrationPlane.durationOffsetMs(ActionClass.MOVE))

        val frame = testFrame(frameId = 60L, hasBall = true, ownerId = 10, cursorId = 10)
        val moveContrib = EngineContribution(
            engine = "Agility",
            actionClass = ActionClass.MOVE,
            targetX = 420f,
            targetY = 144f,
            authority = 0.8f,
            confidence = 0.85f,
            durationHintMs = 68L,
            controlSlot = 0
        )
        val req = RuntimeDecisionLoop.chooseRequest(moveContrib, null, frame)
        assertNotNull(req)
        assertTrue("MOVE duration must include +6ms calibration offset within [62, 82]: ${req!!.duration}", req.duration in 74L..82L)
    }
}
