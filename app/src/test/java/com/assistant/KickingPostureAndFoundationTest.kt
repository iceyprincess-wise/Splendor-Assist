package com.assistant

import com.assistant.diagnostic.EngineLogRow
import com.assistant.diagnostic.EngineState
import com.assistant.diagnostic.ObservedContribution
import com.assistant.execution.DispatchBounds
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class KickingPostureAndFoundationTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedRot = 0
    private var savedMaxDrag: Float? = null
    private var savedAssistMode = AssistMode.REACTIVE_ASSIST

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedRot = CameraProfile.displayRotation
        savedMaxDrag = DispatchBounds.maxDragPx
        savedAssistMode = SmartAssistRepository.assistMode()

        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        CameraProfile.setDisplayRotation(1)
        DispatchBounds.setMaxDrag(null)
        KickingPostureContributor.nativeComputeOverride = null
        ActionPhaseEstimator.reset()
        SceneTracker.reset()
        UserTouchState.resetForTest()
        UserIntentVision.reset()
        ControlMappingTrainer.reset()
        RuntimeDecisionLoop.reset()
        EngineExecutionTelemetry.reset()
        SmartAssistRepository.setAssistModeForTest(AssistMode.BUTTON_HUB)
    }

    @After
    fun tearDown() {
        KickingPostureContributor.nativeComputeOverride = null
        ActionPhaseEstimator.reset()
        SceneTracker.reset()
        UserTouchState.resetForTest()
        UserIntentVision.reset()
        ControlMappingTrainer.reset()
        RuntimeDecisionLoop.reset()
        EngineExecutionTelemetry.reset()
        SmartAssistRepository.setAssistModeForTest(savedAssistMode)
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        CameraProfile.setDisplayRotation(savedRot)
        DispatchBounds.setMaxDrag(savedMaxDrag)
    }

    private fun baseFrame(
        timestampMs: Long = 10_000L,
        hasBall: Boolean = true,
        ownerId: Int? = 7,
        ownerX: Float = 200f,
        ownerY: Float = 144f,
        ownerVx: Float = 120f,
        ownerVy: Float = 0f,
        ownerVxPerSec: Float = 120f,
        ownerVyPerSec: Float = 0f,
        ballX: Float = 206f,
        ballY: Float = 144f,
        ballVxPerSec: Float = 0f,
        ballVyPerSec: Float = 0f,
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
        attackDirection: Int = 1,
        userIntentMask: Int = 0,
        userDir: UserIntentDirection? = null,
        worldState: FootballWorldState? = null
    ): RuntimeFrame {
        val entities = if (ownerId != null) {
            listOf(
                RuntimeEntity(
                    id = ownerId,
                    x = ownerX,
                    y = ownerY,
                    velocityX = ownerVx / 20f,
                    velocityY = ownerVy / 20f,
                    confidence = 0.92f,
                    teammate = true,
                    velocityXPerSecond = ownerVxPerSec,
                    velocityYPerSecond = ownerVyPerSec,
                    isControlled = true
                )
            )
        } else emptyList()
        return RuntimeFrame(
            frameId = timestampMs,
            timestampMs = timestampMs,
            hasBall = hasBall,
            ballX = ballX,
            ballY = ballY,
            ballVelocityX = ballVxPerSec / 20f,
            ballVelocityY = ballVyPerSec / 20f,
            playerCount = entities.size,
            opponentCount = 0,
            laneCount = viableLaneCount,
            viableLaneCount = viableLaneCount,
            passTargetX = passTargetX,
            passTargetY = passTargetY,
            bestLaneConfidence = if (viableLaneCount > 0) 0.85f else 0f,
            defenderDensity = 0.2f,
            zones = ZoneDistribution(),
            confidence = 0.9f,
            enabled = true,
            panic = false,
            goalDetected = goalDetected,
            goalLeftX = goalLeftX,
            goalRightX = goalRightX,
            goalTopY = goalTopY,
            goalBottomY = goalBottomY,
            goalConfidence = goalConfidence,
            entities = entities,
            ownerId = if (hasBall) ownerId else null,
            cursorId = ownerId,
            attackDirection = attackDirection,
            captureWidth = 640f,
            captureHeight = 288f,
            capturedAtNanos = timestampMs * 1_000_000L,
            passTargetId = passTargetId,
            userIntentMask = userIntentMask,
            userIntentDirection = userDir,
            ballVelocityXPerSecond = ballVxPerSec,
            ballVelocityYPerSecond = ballVyPerSec,
            worldState = worldState
        )
    }

    @Test
    fun noShotAndNoPassTargetYieldsNullWithoutBallFallback() {
        var nativeCalled = false
        KickingPostureContributor.nativeComputeOverride = { _, _, _, _, _, _, _, _, out ->
            nativeCalled = true
            out[0] = 240f; out[1] = 120f; out[2] = 0.2f; out[3] = 1f
            true
        }
        val frame = baseFrame(passTargetX = 0f, passTargetY = 0f, passTargetId = null, goalDetected = false)
        assertNull(KickingPostureContributor.contribute(frame))
        assertFalse("Native compute must not run when neither shot nor pass target is valid", nativeCalled)
    }

    @Test
    fun atomicPassTargetAcceptsEdgeCoordinateZeroXAndRejectsInvalidOrBallEqual() {
        var lastTx = -1f
        var lastTy = -1f
        KickingPostureContributor.nativeComputeOverride = { _, _, _, _, tx, ty, _, _, out ->
            lastTx = tx; lastTy = ty
            out[0] = tx; out[1] = ty + 18f; out[2] = 0.6f; out[3] = 0f
            true
        }

        // Valid left-edge pass target: x = 0f, y = 140f
        val edgeFrame = baseFrame(passTargetX = 0f, passTargetY = 140f, passTargetId = 12, viableLaneCount = 1)
        val contrib = KickingPostureContributor.contribute(edgeFrame)
        assertNotNull(contrib)
        assertEquals(0f, lastTx, 0.001f)
        assertEquals(140f, lastTy, 0.001f)
        assertEquals(ActionClass.PASS, contrib!!.actionClass)
        assertEquals(62L, contrib.durationHintMs)

        // Reject NaN target
        val nanFrame = baseFrame(passTargetX = Float.NaN, passTargetY = 140f, passTargetId = 12, viableLaneCount = 1)
        assertNull(KickingPostureContributor.contribute(nanFrame))

        // Reject target equal to ball position
        val ballEqualFrame = baseFrame(ballX = 206f, ballY = 144f, passTargetX = 206f, passTargetY = 144f, passTargetId = 12, viableLaneCount = 1)
        assertNull(KickingPostureContributor.contribute(ballEqualFrame))

        // Reject hybrid out-of-bounds target
        val oobFrame = baseFrame(passTargetX = 999f, passTargetY = 140f, passTargetId = 12, viableLaneCount = 1)
        assertNull(KickingPostureContributor.contribute(oobFrame))
    }

    @Test
    fun distantOrLowConfidenceGoalRejectedForIsShot() {
        var nativeCalled = false
        KickingPostureContributor.nativeComputeOverride = { _, _, _, _, _, _, _, _, out ->
            nativeCalled = true
            out[0] = 580f; out[1] = 150f; out[2] = 0.6f; out[3] = 0f
            true
        }

        // Low confidence goal
        val lowConfGoal = baseFrame(
            ownerX = 500f, ownerY = 144f, ballX = 506f, ballY = 144f,
            goalDetected = true, goalLeftX = 590f, goalRightX = 620f, goalTopY = 100f, goalBottomY = 188f,
            goalConfidence = 0.15f
        )
        assertNull(KickingPostureContributor.contribute(lowConfGoal))
        assertFalse(nativeCalled)

        // Distant goal (> captureW * 620 / 1080 ~= 367 px)
        val distantGoal = baseFrame(
            ownerX = 120f, ownerY = 144f, ballX = 126f, ballY = 144f,
            goalDetected = true, goalLeftX = 590f, goalRightX = 620f, goalTopY = 100f, goalBottomY = 188f,
            goalConfidence = 0.9f
        )
        assertNull(KickingPostureContributor.contribute(distantGoal))
        assertFalse(nativeCalled)
    }

    @Test
    fun distantAndStaleSceneTrackerFallbackRejected() {
        SceneTracker.update(
            GameStateSnapshot(ballX = 206f, ballY = 144f, ballDetected = true, fieldConfidence = 0.9f),
            PlayerDetectionResult(
                detected = true,
                confidence = 0.9f,
                detections = listOf(
                    PlayerDetection(500f, 144f, 0.9f, true) // distant (> 0.22 * 288 = 63.36 px)
                )
            )
        )
        val frameNoEntities = baseFrame(ownerId = null, ballX = 206f, ballY = 144f)
        val resolvedDistant = KickingPostureContributor.resolveCarrier(frameNoEntities)
        assertNull("Distant teammate must not hijack carrier fallback", resolvedDistant.id)

        // Seed close player on frame 1, then advance SceneTracker without that player so it is stale
        SceneTracker.reset()
        SceneTracker.update(
            GameStateSnapshot(ballX = 206f, ballY = 144f, ballDetected = true, fieldConfidence = 0.9f),
            PlayerDetectionResult(
                detected = true,
                confidence = 0.9f,
                detections = listOf(PlayerDetection(210f, 144f, 0.9f, true))
            )
        )
        SceneTracker.update(
            GameStateSnapshot(ballX = 206f, ballY = 144f, ballDetected = true, fieldConfidence = 0.9f),
            PlayerDetectionResult(detected = false, confidence = 0f, detections = emptyList())
        )
        val resolvedStale = KickingPostureContributor.resolveCarrier(frameNoEntities)
        assertNull("Stale teammate (lastSeenFrame != scene.frameNumber) must be rejected", resolvedStale.id)
    }

    @Test
    fun subNoiseVelocityFallsBackToUserDirectionThenWorldHeading() {
        val frameNoiseWithUser = baseFrame(
            ownerVx = 5f, ownerVy = 0f, ownerVxPerSec = 5f, ownerVyPerSec = 0f,
            userDir = UserIntentDirection(dirX = 0f, dirY = -1f, magnitude = 0.8f, confidence = 1f)
        )
        val c1 = KickingPostureContributor.resolveCarrier(frameNoiseWithUser)
        assertEquals(0f, c1.vx, 0.01f)
        assertTrue("Noise velocity < 15 px/s should fall back to userIntentDirection", c1.vy < -50f)

        val ws = ActionPhaseEstimator.update(
            baseFrame(timestampMs = 1_000L, ownerVx = 80f, ownerVy = 0f, ownerVxPerSec = 80f, ownerVyPerSec = 0f)
        )
        assertTrue(ws.controlledPlayer!!.hasReliableHeading)

        // Frame 50 ms later with near-zero velocity and no joystick dir should inherit held heading
        val frameNoiseHeld = baseFrame(
            timestampMs = 1_050L,
            ownerVx = 2f, ownerVy = 0f, ownerVxPerSec = 2f, ownerVyPerSec = 0f,
            userDir = null
        )
        val wsHeld = ActionPhaseEstimator.update(frameNoiseHeld)
        assertTrue(wsHeld.controlledPlayer!!.hasReliableHeading)
        val c2 = KickingPostureContributor.resolveCarrier(frameNoiseHeld.copy(worldState = wsHeld))
        assertTrue("Should inherit held reliable heading (+x)", c2.vx > 50f)
    }

    @Test
    fun tangentialUserIntentHarmonyBlendsAngledTurnsAndYieldsOnOppositeIntent() {
        val userDir = UserIntentDirection(dirX = 1f, dirY = 0f, magnitude = 0.9f, confidence = 1f)
        val frame = baseFrame(userDir = userDir, passTargetX = 320f, passTargetY = 144f, passTargetId = 9, viableLaneCount = 1)

        // 120 deg offset from +x: dot = -0.5 -> blended onto tangent so final dot > 0
        val angle120 = Math.toRadians(120.0)
        val outBlended = floatArrayOf(
            200f + (cos(angle120) * 80.0).toFloat(),
            144f + (sin(angle120) * 80.0).toFloat(),
            0.25f,
            1f
        )
        val blended = KickingPostureContributor.buildContributionFromNative(
            frame = frame, carrierId = 7, carrierX = 200f, carrierY = 144f,
            targetX = 320f, targetY = 144f, isShot = false, kickingBuffer = outBlended
        )
        assertNotNull(blended)
        val vx = blended!!.targetX - 200f
        val vy = blended.targetY - 144f
        val dot = (vx * userDir.dirX + vy * userDir.dirY) / hypot(vx.toDouble(), vy.toDouble()).toFloat()
        assertTrue("Blended posture move must have positive dot with user intent, got $dot", dot > 0f)

        // Directly opposite (180 deg, dot = -1.0 <= -0.85) -> yields null
        val outOpposite = floatArrayOf(120f, 144f, 0.1f, 1f)
        val yielded = KickingPostureContributor.buildContributionFromNative(
            frame = frame, carrierId = 7, carrierX = 200f, carrierY = 144f,
            targetX = 320f, targetY = 144f, isShot = false, kickingBuffer = outOpposite
        )
        assertNull("Directly opposite posture correction must yield to user", yielded)
    }

    @Test
    fun runtimeDecisionLoopDeliversRequested64msMoveInsteadOfClampingTo82ms() {
        val frame = baseFrame(passTargetX = 320f, passTargetY = 144f, passTargetId = 9, viableLaneCount = 1)
        val moveContrib = EngineContribution(
            engine = "KickingPosture",
            actionClass = ActionClass.MOVE,
            targetX = 224f,
            targetY = 120f,
            authority = 0.65f,
            confidence = 0.9f,
            durationHintMs = 64L,
            aimOriginX = 200f,
            aimOriginY = 144f,
            aimEntityId = 7,
            targetEntityId = 7
        )
        val reqMove = RuntimeDecisionLoop.chooseRequest(moveContrib, null, frame)
        assertNotNull(reqMove)
        assertTrue("MOVE duration must stay inside 62..82ms and not be pinned at 82ms, got ${reqMove!!.duration}", reqMove.duration in 62L..81L)

        // Train slot 3 via 3 SETTINGS frames (tabGray + backBlue + 4 green buttons), then enter IN_MATCH
        val w = 640; val h = 288; val stride = w * 4
        val buf = ByteBuffer.allocate(stride * h)
        for (btn in listOf(
            ButtonMappingEngine.Button.MATCHUP_THROUGH,
            ButtonMappingEngine.Button.TACKLE_SHOOT,
            ButtonMappingEngine.Button.SWITCH_PASS,
            ButtonMappingEngine.Button.DASH
        )) {
            val (nx, ny) = ButtonMappingEngine.center(btn, ButtonMappingEngine.Orientation.LANDSCAPE)
            val off = (ny * h).toInt() * stride + (nx * w).toInt() * 4
            buf.put(off, 20.toByte()); buf.put(off + 1, 200.toByte()); buf.put(off + 2, 20.toByte())
        }
        val tabOff = (0.131f * h).toInt() * stride + (0.500f * w).toInt() * 4
        val backOff = (0.819f * h).toInt() * stride + (0.157f * w).toInt() * 4
        buf.put(tabOff, 160.toByte()); buf.put(tabOff + 1, 160.toByte()); buf.put(tabOff + 2, 160.toByte())
        buf.put(backOff, 20.toByte()); buf.put(backOff + 1, 40.toByte()); buf.put(backOff + 2, 220.toByte())
        repeat(3) { ControlMappingTrainer.observe(buf, w, h, stride, 4) }
        assertTrue("Slot 3 must be trained after 3 settings sightings", ControlMappingTrainer.isSlotTrained(3))
        buf.put(tabOff, 0); buf.put(tabOff + 1, 0); buf.put(tabOff + 2, 0)
        buf.put(backOff, 0); buf.put(backOff + 1, 0); buf.put(backOff + 2, 0)
        UserTouchState.onPhysicalTouch(true, System.currentTimeMillis())
        ControlMappingTrainer.observe(buf, w, h, stride, 4)
        UserIntentVision.reset()
        val passContrib = EngineContribution(
            engine = "KickingPosture",
            actionClass = ActionClass.PASS,
            targetX = 320f,
            targetY = 144f,
            authority = 0.55f,
            confidence = 0.9f,
            durationHintMs = 62L,
            aimOriginX = 200f,
            aimOriginY = 144f,
            aimEntityId = 7
        )
        val reqPass = RuntimeDecisionLoop.chooseRequest(passContrib, null, frame)
        assertNotNull(reqPass)
        assertTrue("PASS duration must be inside 62..78ms, got ${reqPass!!.duration}", reqPass.duration in 62L..78L)
    }

    @Test
    fun actionPhaseEstimatorTransitionsAcrossVariableIntervals() {
        // APPROACH: no ball, ball closing toward player
        val wsApproach = ActionPhaseEstimator.update(
            baseFrame(
                timestampMs = 1_000L, hasBall = false, ownerId = 7,
                ownerX = 200f, ownerY = 144f, ballX = 260f, ballY = 144f,
                ballVxPerSec = -120f, ballVyPerSec = 0f
            )
        )
        assertEquals(ActionPhase.APPROACH, wsApproach.controlledPlayer!!.actionPhase)

        // READY: no ball, ball moving away (+16 ms)
        val wsReady = ActionPhaseEstimator.update(
            baseFrame(
                timestampMs = 1_016L, hasBall = false, ownerId = 7,
                ownerX = 200f, ownerY = 144f, ballX = 260f, ballY = 144f,
                ballVxPerSec = 80f, ballVyPerSec = 0f
            )
        )
        assertEquals(ActionPhase.READY, wsReady.controlledPlayer!!.actionPhase)
        assertEquals(16L, wsReady.timing.measuredDeltaMs)

        // CONTACT_WINDOW: has ball within contact radius (+33 ms)
        val wsContact = ActionPhaseEstimator.update(
            baseFrame(
                timestampMs = 1_049L, hasBall = true, ownerId = 7,
                ownerX = 200f, ownerY = 144f, ballX = 208f, ballY = 144f
            )
        )
        assertEquals(ActionPhase.CONTACT_WINDOW, wsContact.controlledPlayer!!.actionPhase)
        assertEquals(33L, wsContact.timing.measuredDeltaMs)

        // PREPARATION: user holding pass button (+50 ms)
        val wsPrep = ActionPhaseEstimator.update(
            baseFrame(
                timestampMs = 1_099L, hasBall = true, ownerId = 7,
                ownerX = 200f, ownerY = 144f, ballX = 208f, ballY = 144f,
                userIntentMask = UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)
            )
        )
        assertEquals(ActionPhase.PREPARATION, wsPrep.controlledPlayer!!.actionPhase)
        assertEquals(50L, wsPrep.timing.measuredDeltaMs)

        // EXECUTION: immediately after dispatch notification
        ActionPhaseEstimator.notifyDispatch(ActionClass.PASS, nowMs = 1_120L)
        val wsExec = ActionPhaseEstimator.update(
            baseFrame(timestampMs = 1_150L, hasBall = true, ownerId = 7, ballX = 208f, ballY = 144f)
        )
        assertEquals(ActionPhase.EXECUTION, wsExec.controlledPlayer!!.actionPhase)

        // FOLLOW_THROUGH: after EXECUTION_WINDOW_MS (140 ms) within FOLLOW_THROUGH_WINDOW_MS (280 ms)
        val wsFollow = ActionPhaseEstimator.update(
            baseFrame(timestampMs = 1_320L, hasBall = true, ownerId = 7, ballX = 208f, ballY = 144f)
        )
        assertEquals(ActionPhase.FOLLOW_THROUGH, wsFollow.controlledPlayer!!.actionPhase)

        // RECOVERY: possession lost after follow-through window
        val wsRec = ActionPhaseEstimator.update(
            baseFrame(timestampMs = 1_500L, hasBall = false, ownerId = 7, ballX = 260f, ballY = 144f)
        )
        assertEquals(ActionPhase.RECOVERY, wsRec.controlledPlayer!!.actionPhase)
    }

    @Test
    fun engineLogRowFormatsRealCountsAndFiveStageFunnel() {
        val c = ObservedContribution(
            engine = "KickingPosture",
            action = "MOVE",
            authority = 0.65f,
            confidence = 0.9f,
            targetX = 224f,
            targetY = 120f,
            durationHintMs = 64L
        )
        val funnel = EngineFunnelSnapshot(
            engine = "KickingPosture",
            contributed = 12L,
            arbitrated = 9L,
            authorized = 5L,
            routed = 5L,
            dispatched = 4L,
            blocked = 4L,
            effectConfirmed = 2L,
            lastBlockedReason = "no-touch-move"
        )
        val row = EngineLogRow.format(
            ts = "12:00:00.123",
            name = "KickingPosture",
            state = EngineState.ACTIVE,
            lastActAgeMs = 45L,
            c = c,
            credit = "0.75",
            count = 12L,
            failures = 1L,
            funnel = funnel
        )
        assertTrue(row.contains("count=12"))
        assertTrue(row.contains("failures=1"))
        assertTrue(row.contains("arb=9"))
        assertTrue(row.contains("auth=5"))
        assertTrue(row.contains("disp=4"))
        assertTrue(row.contains("blk=4"))
        assertTrue(row.contains("eff=2"))
        assertTrue(row.contains("blkReason=no-touch-move"))
        assertFalse(row.contains("UNKNOWN"))
    }
}
