package com.assistant

import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.DispatchBounds
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.gameplay.AbsoluteMagneticFeetEngine
import com.assistant.gameplay.LaserPassDirectorEngine
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.hypot

/**
 * Fail-first regression & upgrade verification suite for:
 * 1. Attacking MagneticFeetContributor + MagneticFeetEngine (30 fps + Agility V5 harmony)
 * 2. Defensive AbsoluteMagneticFeetEngine (MAGNETIC_FEET)
 * 3. Instant hardware evdev multi-touch awareness, post-lift latency, and ControlMappingTrainer IN_MATCH retention
 * 4. Crisp pass release under pressure, non-slewed discrete button aim, and rapid follow-up dedup window
 * 5. KickingPosture real velocity + carrier-relative posture MOVE without starving Agility V5
 */
class MagneticFeetAndInputUpgradeTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedRot = 0
    private var savedMaxDrag: Float? = null

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedRot = CameraProfile.displayRotation
        savedMaxDrag = DispatchBounds.maxDragPx
        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        CameraProfile.setDisplayRotation(1)
        DispatchBounds.setMaxDrag(null)
        SceneTracker.reset()
        MagneticFeetContributor.reset()
        MagneticFeetEngine.reset()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        UserIntentVision.reset()
        ControlMappingTrainer.reset()
        RuntimeDecisionLoop.reset()
        RuntimePulseEngine.resetForTests()
        HybridExecutionTerminal.resetDedupForTest()
        CentralExecutionBus.stop("test-setup")
        CentralExecutionBus.start()
    }

    @After
    fun tearDown() {
        CentralExecutionBus.stop("test-teardown")
        MagneticFeetContributor.reset()
        MagneticFeetEngine.reset()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        UserIntentVision.reset()
        ControlMappingTrainer.reset()
        RuntimeDecisionLoop.reset()
        HybridExecutionTerminal.resetDedupForTest()
        SceneTracker.reset()
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        CameraProfile.setDisplayRotation(savedRot)
        DispatchBounds.setMaxDrag(savedMaxDrag)
    }

    private fun seedPossessionScene(
        ownerX: Float = 200f,
        ownerY: Float = 144f,
        ballX: Float = 212f,
        ballY: Float = 144f,
        oppX: Float = 225f,
        oppY: Float = 144f,
        receiverX: Float = 320f,
        receiverY: Float = 144f,
        hasPossession: Boolean = true
    ): SceneSnapshot {
        val snap = SceneTracker.update(
            GameStateSnapshot(
                ballX = ballX, ballY = ballY, ballDetected = true,
                fieldConfidence = 0.9f
            ),
            PlayerDetectionResult(
                detected = true,
                confidence = 0.9f,
                detections = listOf(
                    PlayerDetection(ownerX, ownerY, 0.92f, true, isControlled = true),
                    PlayerDetection(receiverX, receiverY, 0.90f, true),
                    PlayerDetection(oppX, oppY, 0.90f, false)
                )
            )
        )
        val owner = snap.trackedPlayers.first { it.isUserTeam && it.isControlled }
        val ownerIdx = snap.trackedPlayers.indexOf(owner)
        val ownership = if (hasPossession) {
            BallOwnershipResult(true, owner, ownerIdx, 0.90f)
        } else {
            BallOwnershipResult(false, null, -1, 0f)
        }
        val possession = if (hasPossession) {
            BallPossessionResult(true, ownerIdx, 0.90f)
        } else {
            BallPossessionResult(false, -1, 0f)
        }
        Phase3WorldStateStore.update(
            Phase3WorldStateStore.current().copy(
                ownership = ownership,
                possession = possession
            )
        )
        return snap
    }

    private fun attackingFrame(
        ownerId: Int,
        ownerX: Float = 200f,
        ownerY: Float = 144f,
        ownerVx: Float = 140f,
        ballX: Float = 212f,
        ballY: Float = 144f,
        ballVx: Float = -6f,
        ballVy: Float = 0f,
        oppX: Float = 225f,
        oppY: Float = 144f,
        receiverId: Int = 99,
        receiverX: Float = 320f,
        receiverY: Float = 144f,
        hasBall: Boolean = true,
        isDashing: Boolean = false,
        userIntentMask: Int = 0,
        userDir: UserIntentDirection? = null
    ): RuntimeFrame = RuntimeFrame(
        frameId = 100L,
        timestampMs = System.currentTimeMillis(),
        hasBall = hasBall,
        ballX = ballX,
        ballY = ballY,
        ballVelocityX = ballVx,
        ballVelocityY = ballVy,
        playerCount = 2,
        opponentCount = 1,
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = receiverX,
        passTargetY = receiverY,
        bestLaneConfidence = 0.85f,
        defenderDensity = 0.35f,
        zones = ZoneDistribution(),
        confidence = 0.90f,
        enabled = true,
        panic = false,
        entities = listOf(
            RuntimeEntity(ownerId, ownerX, ownerY, ownerVx / 30f, 0f, 0.92f, teammate = true, velocityXPerSecond = ownerVx, velocityYPerSecond = 0f, isControlled = true),
            RuntimeEntity(receiverId, receiverX, receiverY, 0f, 0f, 0.90f, teammate = true),
            RuntimeEntity(500, oppX, oppY, -3f, 0f, 0.90f, teammate = false, velocityXPerSecond = -90f, velocityYPerSecond = 0f)
        ),
        ownerId = if (hasBall) ownerId else null,
        cursorId = ownerId,
        passTargetId = receiverId,
        attackDirection = 1,
        captureWidth = 640f,
        captureHeight = 288f,
        capturedAtNanos = System.nanoTime() - 10_000_000L,
        predictedAtNanos = System.nanoTime(),
        isDashing = isDashing,
        userIntentMask = userIntentMask,
        userIntentDirection = userDir
    )

    @Test
    fun t1_magneticFeetSetsCarrierTargetEntityIdAndUsesAnalogDeflectionAnd30FpsDuration() {
        val snap = seedPossessionScene(ownerX = 200f, ownerY = 144f, ballX = 212f, ballY = 144f, oppX = 270f)
        val owner = snap.trackedPlayers.first { it.isUserTeam && it.isControlled }
        val frame = attackingFrame(ownerId = owner.id, ballX = 212f, ballVx = 0f, oppX = 270f)
        val c = MagneticFeetContributor.contribute(frame)
        assertNotNull("MagneticFeet must contribute on live possession", c)
        assertEquals("targetEntityId must match owner.id so AimMotion relativeV == 0", owner.id, c!!.targetEntityId)
        val stickCeiling = 288f * 0.08f // 23.04 px
        val pushDist = hypot(c.targetX - c.aimOriginX!!, c.targetY - c.aimOriginY!!)
        assertTrue(
            "Tight 12px ball must produce real analog micro-deflection < ceiling ($stickCeiling), got $pushDist",
            pushDist < stickCeiling * 0.85f && pushDist >= 6f
        )
        assertTrue(
            "Duration must be >= 28 ms (at least ~1 30fps tick) so eFootball registers it, got ${c.durationHintMs}",
            c.durationHintMs in 28L..46L
        )
    }

    @Test
    fun t2_magneticFeetUrgentClosingTrapSurvivesConAiWhileYieldingToAgilityBurst() {
        val snap = seedPossessionScene(ownerX = 200f, ownerY = 144f, ballX = 224f, ballY = 144f, oppX = 212f)
        val owner = snap.trackedPlayers.first { it.isUserTeam && it.isControlled }
        val frame = attackingFrame(
            ownerId = owner.id,
            ownerX = 200f, ownerY = 144f,
            ballX = 224f, ballY = 144f,
            ballVx = -8f, ballVy = 0f, // Ball is RIGHT of owner (+24) and moving LEFT (-8) -> CLOSING toward owner!
            oppX = 212f, oppY = 144f   // HOT defender at 12 px!
        )
        val mf = MagneticFeetContributor.contribute(frame)
        assertNotNull("Ball moving TOWARD owner (ballX=224, ownerX=200, ballVx=-8) MUST be detected as CLOSING trap, not LEAVING!", mf)
        assertEquals(
            "Urgent HOT closing trap must emit EVADE so it enters ConAI tactical pool & unlocks urgent slew",
            ActionClass.EVADE, mf!!.actionClass
        )
        assertTrue("Urgent MagneticFeet authority must stay <= 0.76f so Agility burst (>=0.78) always leads, got ${mf.authority}", mf.authority <= 0.76f)

        val lowEvade = EngineContribution(
            engine = "LowEvade", actionClass = ActionClass.EVADE,
            targetX = 200f, targetY = 120f, authority = 0.55f, confidence = 0.70f, durationHintMs = 95L
        )
        val vsLow = ConAIEngine.arbitrate(frame, listOf(lowEvade, mf), netHold = false)
        assertEquals("Urgent MagneticFeet trap must beat lower-authority evade", "MagneticFeet", vsLow!!.engine)

        val higherPriority = EngineContribution(
            engine = "SharpTouchTiming", actionClass = ActionClass.EVADE,
            targetX = 200f, targetY = 120f, authority = 0.88f, confidence = 0.90f, durationHintMs = 95L
        )
        val vsHigh = ConAIEngine.arbitrate(frame, listOf(higherPriority, mf), netHold = false)
        assertEquals("Higher-authority hub action must outrank MagneticFeet", "SharpTouchTiming", vsHigh!!.engine)
    }

    @Test
    fun t3_defensiveAbsoluteMagneticFeetCatchesModerate30FpsPassWithCrispDuration() {
        val frame = RuntimeFrame(
            frameId = 2L, timestampMs = 1000L, hasBall = false,
            ballX = 100f, ballY = 144f, ballVelocityX = 3.5f, ballVelocityY = 0f,
            playerCount = 2, opponentCount = 1, laneCount = 0, viableLaneCount = 0,
            passTargetX = 0f, passTargetY = 0f, bestLaneConfidence = 0f, defenderDensity = 0.5f,
            zones = ZoneDistribution(), confidence = 0.9f, enabled = true, panic = false,
            entities = listOf(
                RuntimeEntity(1, 114f, 154f, 0f, 0f, 0.9f, teammate = true, isControlled = true),
                RuntimeEntity(2, 95f, 144f, 0f, 0f, 0.9f, teammate = false)
            ),
            ownerId = 2, defenderId = 1, attackDirection = 1, captureWidth = 640f, captureHeight = 288f
        )
        val c = AbsoluteMagneticFeetEngine().contribute(frame)
        assertNotNull("Defensive MAGNETIC_FEET must catch 3.5 px/frame ground pass", c)
        assertTrue("Defensive MAGNETIC_FEET duration must span 20fps frames (90..145ms), got ${c!!.durationHintMs}", c.durationHintMs in 90L..145L)
    }

    @Test
    fun t4_postLiftAuthorizationWindowOpensWithin35MsNot200Ms() {
        val now = System.currentTimeMillis()
        PhysicalTouchState.onGeteventDown(now - 90L)
        PhysicalTouchState.onGeteventUp(now - 50L)
        UserTouchState.resetForTest()
        val leg = PerSourceTouchPolicy.authorizationLeg(ExecutionSource.SMART_ASSIST)
        assertEquals("Post-lift authorization must open at 50ms after lift (not blocked until 200ms)", "post-lift", leg)
    }

    @Test
    fun t5_controlMappingTrainerStaysInMatchWhenJoystickDraggedOffCenter() {
        val w = 640
        val h = 288
        val stride = w * 4
        val buf = ByteBuffer.allocate(stride * h)
        for (btn in listOf(
            ButtonMappingEngine.Button.MATCHUP_THROUGH,
            ButtonMappingEngine.Button.TACKLE_SHOOT,
            ButtonMappingEngine.Button.SWITCH_PASS,
            ButtonMappingEngine.Button.DASH
        )) {
            val (nx, ny) = ButtonMappingEngine.center(btn, ButtonMappingEngine.Orientation.LANDSCAPE)
            val px = (nx * w).toInt()
            val py = (ny * h).toInt()
            val off = py * stride + px * 4
            buf.put(off, 20.toByte())
            buf.put(off + 1, 200.toByte())
            buf.put(off + 2, 20.toByte())
        }
        UserTouchState.onPhysicalTouch(true, System.currentTimeMillis())
        ControlMappingTrainer.observe(buf, w, h, stride, 4)
        assertEquals(
            "Dragging joystick off-centre while 4 buttons are green must stay IN_MATCH so UserIntentVision keeps running",
            ControlMappingTrainer.UiMode.IN_MATCH,
            ControlMappingTrainer.uiMode
        )
    }

    @Test
    fun t6_passEnginesEmitCrispReleaseUnderClosePressureAndHybridDedupAllowsRapidOneTwo() {
        val snap = seedPossessionScene(ownerX = 200f, ownerY = 144f, ballX = 204f, ballY = 144f, oppX = 224f, receiverX = 300f)
        val owner = snap.trackedPlayers.first { it.isUserTeam && it.isControlled }
        val receiver = snap.trackedPlayers.first { it.isUserTeam && !it.isControlled }
        val frame = attackingFrame(
            ownerId = owner.id, ownerX = 200f, ballX = 204f, oppX = 224f,
            receiverId = receiver.id, receiverX = 300f, receiverY = 144f
        )
        val passC = PassingContributor.contribute(frame)
        assertNotNull("PassingContributor must emit when user is not holding Pass", passC)
        assertTrue("PassingContributor must release crisply (<= 26ms) under close press, got ${passC!!.durationHintMs}", passC.durationHintMs <= 26L)

        val truePassC = TruePassContributor.contribute(frame)
        assertNotNull("TruePassContributor must emit when user is not holding Pass", truePassC)
        assertTrue("TruePassContributor must release crisply (<= 26ms) under close press, got ${truePassC!!.durationHintMs}", truePassC.durationHintMs <= 26L)

        val laserFrame = frame.copy(
            entities = listOf(
                RuntimeEntity(owner.id, 200f, 144f, 0f, 0f, 0.9f, teammate = true),
                RuntimeEntity(receiver.id, 300f, 144f, 0f, 0f, 0.9f, teammate = true),
                RuntimeEntity(500, 220f, 200f, 0f, 0f, 0.9f, teammate = false)
            )
        )
        val laserC = LaserPassDirectorEngine().contribute(laserFrame)
        assertNotNull(laserC)
        assertTrue("LaserPassDirector duration must register cleanly at 20fps without overcharging (62..115ms), got ${laserC!!.durationHintMs}", laserC.durationHintMs in 62L..115L)

        val r1 = ExecutionRequest(ExecutionSource.SMART_ASSIST, ActionClass.PASS.ordinal, 500f, 250f, 520f, 250f, 22L, actionClass = ActionClass.PASS, engine = "TruePass")
        assertTrue(HybridExecutionTerminal.route(r1))
        CentralExecutionBus.consume()?.let { CentralExecutionBus.complete(it.actionId) }
        Thread.sleep(110L)
        val r2 = ExecutionRequest(ExecutionSource.SMART_ASSIST, ActionClass.PASS.ordinal, 500f, 250f, 520f, 250f, 22L, actionClass = ActionClass.PASS, engine = "TruePass")
        assertTrue("Rapid follow-up PASS after 110ms must not be dropped by 500ms dedup", HybridExecutionTerminal.route(r2))
    }

    @Test
    fun t7_magneticFeetChaseArmRecoversDashKnockOnAndUserIntentAlignsOrYields() {
        // 1. Chase Arm on dash knock-on (ball moving AWAY right at +7 px/f, possession lost, defender near ball).
        val snap = seedPossessionScene(ownerX = 200f, ownerY = 144f, ballX = 248f, ballY = 144f, oppX = 270f, hasPossession = false)
        val chaser = snap.trackedPlayers.first { it.isUserTeam && it.isControlled }
        UserTouchState.onPhysicalTouch(true, System.currentTimeMillis())
        val chaseFrame = attackingFrame(
            ownerId = chaser.id,
            ownerX = 200f, ownerY = 144f,
            ballX = 248f, ballY = 144f,
            ballVx = 7f, ballVy = 0f,
            oppX = 270f, oppY = 144f,
            hasBall = false,
            isDashing = true
        )
        val chase = MagneticFeetContributor.contribute(chaseFrame)
        assertNotNull("Chase arm must recover dash knock-on when ball leaves under press", chase)
        assertEquals(ActionClass.EVADE, chase!!.actionClass)
        assertEquals(chaser.id, chase.targetEntityId)
        assertTrue("Chase authority must stay <= 0.74f so Agility burst always leads", chase.authority <= 0.74f)
        assertTrue("Chase duration must be 30fps tick aligned (34..44ms), got ${chase.durationHintMs}", chase.durationHintMs in 34L..44L)

        // 2. User-intent alignment: ball is to right (+1, 0); user pulls at ~110 deg (-0.34, +0.94) -> blend tangentially (dot >= 0).
        val snap2 = seedPossessionScene(ownerX = 200f, ownerY = 144f, ballX = 216f, ballY = 144f, oppX = 270f, hasPossession = true)
        val owner2 = snap2.trackedPlayers.first { it.isUserTeam && it.isControlled }
        val user110 = UserIntentDirection(dirX = -0.34f, dirY = 0.94f, magnitude = 0.8f, confidence = 1.0f)
        val alignedFrame = attackingFrame(ownerId = owner2.id, ballX = 216f, ballVx = 0f, oppX = 270f, userDir = user110)
        val aligned = MagneticFeetContributor.contribute(alignedFrame)
        assertNotNull("110-deg user stick should bend tangentially instead of dropping", aligned)
        val adx = aligned!!.targetX - aligned.aimOriginX!!
        val ady = aligned.targetY - aligned.aimOriginY!!
        val dot = (adx * user110.dirX + ady * user110.dirY) / hypot(adx, ady)
        assertTrue("Aligned magnetic vector must have non-negative dot with user stick, got $dot", dot >= 0f)

        // 3. Straight opposite user stick (180 deg -> dot = -1) must yield cleanly.
        val user180 = UserIntentDirection(dirX = -1f, dirY = 0f, magnitude = 0.9f, confidence = 1.0f)
        val yielded = MagneticFeetContributor.contribute(alignedFrame.copy(userIntentDirection = user180))
        assertNull("Straight opposite user stick (180 deg) must yield instead of fighting user", yielded)

        // 4. Fallback to frame.entities when SceneTracker is empty/stale.
        SceneTracker.reset()
        val fallback = MagneticFeetContributor.contribute(alignedFrame.copy(userIntentDirection = null))
        assertNotNull("MagneticFeet must fall back to frame.entities when SceneTracker is stale", fallback)
        assertEquals(owner2.id, fallback!!.targetEntityId)
    }

    @Test
    fun t8_evdevMultiTouchTrackerTracksSimultaneousJoystickAndPassButton() {
        val tracker = ShellUserService.EvdevTouchTracker()
        val prevX = IntArray(ShellUserService.MAX_MT_SLOTS)
        val prevY = IntArray(ShellUserService.MAX_MT_SLOTS)
        val prevActive = BooleanArray(ShellUserService.MAX_MT_SLOTS)
        val sb = StringBuilder()

        // Finger 0 touches left joystick in portrait raw coords (x=150, y=300)
        tracker.onEvent(3, 47, 0)    // ABS_MT_SLOT = 0
        tracker.onEvent(3, 57, 10)   // ABS_MT_TRACKING_ID = 10
        tracker.onEvent(3, 53, 150)  // ABS_MT_POSITION_X = 150
        tracker.onEvent(3, 54, 300)  // ABS_MT_POSITION_Y = 300
        tracker.onEvent(1, 330, 1)   // BTN_TOUCH = 1
        assertEquals(true, tracker.onEvent(0, 0, 0)) // SYN_REPORT
        assertEquals(1, tracker.activeSlotCount())
        assertEquals("150,300", tracker.formatActiveSlots(sb))
        tracker.copyNotifiedState(prevX, prevY, prevActive)

        // Finger 1 taps Pass button while Finger 0 stays held -> activeSlotCount becomes 2 & movedBeyond wakes poller!
        tracker.onEvent(3, 47, 1)    // ABS_MT_SLOT = 1
        tracker.onEvent(3, 57, 11)   // ABS_MT_TRACKING_ID = 11
        tracker.onEvent(3, 53, 102)  // ABS_MT_POSITION_X = 102
        tracker.onEvent(3, 54, 1288) // ABS_MT_POSITION_Y = 1288
        assertEquals(true, tracker.onEvent(0, 0, 0))
        assertEquals(2, tracker.activeSlotCount())
        assertTrue("Second-finger tap must wake watchTouch even while finger 0 stays DOWN", tracker.movedBeyond(prevX, prevY, prevActive, 18))
        assertEquals("150,300;102,1288", tracker.formatActiveSlots(sb))
        tracker.copyNotifiedState(prevX, prevY, prevActive)

        // Finger 1 lifts off Pass while Finger 0 stays DOWN on joystick
        tracker.onEvent(3, 47, 1)
        tracker.onEvent(3, 57, -1)   // lift slot 1
        assertEquals(true, tracker.onEvent(0, 0, 0))
        assertEquals(1, tracker.activeSlotCount())
        assertTrue("Lifting finger 1 must also wake watchTouch", tracker.movedBeyond(prevX, prevY, prevActive, 18))
        assertEquals("150,300", tracker.formatActiveSlots(sb))
        assertEquals("102,1288", tracker.formatLastEvent(sb))
    }

    @Test
    fun t9_geteventAxisParsingAndRotationMappingClassifyJoystickAndPassInstantly() {
        val geteventSample = """
            add device 1: /dev/input/event3
              name:     "fts_ts"
              events:
                ABS (0003): 002f  : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                            0035  : value 0, min 0, max 719, fuzz 0, flat 0, resolution 0
                            0036  : value 0, min 0, max 1599, fuzz 0, flat 0, resolution 0
                            0039  : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
        """.trimIndent()
        val bounds = PhysicalTouchGeteventPoller.parseTouchAxes(geteventSample, "/dev/input/event3")
        assertNotNull("Must parse 0035/0036 min/max axis bounds from getevent -p", bounds)
        assertEquals(719, bounds!!.maxX)
        assertEquals(1599, bounds.maxY)

        // In ROTATION_90 (standard landscape): nx = v = rawY/1599, ny = 1 - u = 1 - rawX/719.
        // Joystick centre is (0.189, 0.771); deflect RIGHT to (0.249, 0.771) -> rawY=398, rawX=165.
        // Pass button centre is (0.805, 0.858) -> rawY=1287, rawX=102.
        val now = System.currentTimeMillis()
        PhysicalTouchState.setGeteventAlive(true)
        val replyBoth = PhysicalTouchGeteventPoller.parseWatchReply("1 DOWN 1 0 2 165,398;102,1287 102,1287")!!
        PhysicalTouchGeteventPoller.applyWatchReply(replyBoth, -1L, -1L, now = now, bounds = bounds, displayRotation = 1, captureWidth = 640, captureHeight = 288)

        val mask = UserIntentVision.heldSlotMask(now)
        assertTrue("Joystick bit (0) must be set from evdev multi-touch", (mask and UserIntentVision.slotBit(0)) != 0)
        assertTrue("Pass bit (3) must be set simultaneously from evdev multi-touch", (mask and UserIntentVision.slotBit(3)) != 0)
        assertTrue("isPassJustRequested must immediately see hardware Pass touch", UserIntentVision.isPassJustRequested(160L, now))
        val dir = UserIntentVision.currentDirection(now)
        assertNotNull("Hardware joystick direction must be live in <2ms", dir)
        assertTrue("Right joystick deflection must produce positive dirX, got ${dir!!.dirX}", dir.dirX > 0.85f)

        // Lift right thumb off Pass while left thumb keeps holding joystick
        val replyJoyOnly = PhysicalTouchGeteventPoller.parseWatchReply("2 DOWN 1 0 1 165,398 102,1287")!!
        PhysicalTouchGeteventPoller.applyWatchReply(replyJoyOnly, 1L, 0L, now = now + 25L, bounds = bounds, displayRotation = 1, captureWidth = 640, captureHeight = 288)
        val maskAfterLift = UserIntentVision.heldSlotMask(now + 25L)
        assertTrue("Joystick bit stays held", (maskAfterLift and UserIntentVision.slotBit(0)) != 0)
        assertEquals("Pass bit must clear immediately on right-thumb lift", 0, maskAfterLift and UserIntentVision.slotBit(3))
        assertTrue("Recent Pass tap stays detectable for 160ms so Pass contributors yield instead of double-tapping", UserIntentVision.isPassJustRequested(160L, now + 40L))
    }

    @Test
    fun t10_kickingPostureUsesRealVelocityAndUserDirectionAndEmitsCrispPostureMove() {
        val frameStationary = attackingFrame(
            ownerId = 7, ownerX = 200f, ownerY = 144f, ownerVx = 0f,
            ballX = 204f, ballY = 144f,
            userDir = UserIntentDirection(dirX = 0f, dirY = -1f, magnitude = 0.8f, confidence = 1f)
        )
        val carrier = KickingPostureContributor.resolveCarrier(frameStationary)
        assertEquals(7, carrier.id)
        assertTrue("Stationary carrier must inherit facing velocity from userIntentDirection", carrier.vy < -50f)

        // Back-turned (requiresAdjustTouch = 1.0f) -> carrier-relative joystick MOVE, truthful 20 FPS 64ms, authority <= 0.72f
        val backTurnedOut = floatArrayOf(240f, 120f, 0.2f, 1.0f)
        val adjust = KickingPostureContributor.buildContributionFromNative(
            frame = frameStationary, carrierId = 7, carrierX = 200f, carrierY = 144f,
            targetX = 320f, targetY = 144f, isShot = false, kickingBuffer = backTurnedOut
        )
        assertNotNull(adjust)
        assertEquals(ActionClass.MOVE, adjust!!.actionClass)
        assertEquals(7, adjust.targetEntityId)
        assertEquals(64L, adjust.durationHintMs)
        assertTrue("Posture MOVE authority must stay <= 0.72f so Agility V5 leads, got ${adjust.authority}", adjust.authority <= 0.72f)

        // Moderate pass misalignment (requiresAdjustTouch = 0f, user not pressing kick):
        // - In REACTIVE_ASSIST: suppressed (null) to avoid unsolicited PASS taps.
        // - In BUTTON_HUB: truthful 20 FPS 62ms PASS.
        val moderateOut = floatArrayOf(310f, 138f, 0.55f, 0f)
        val prevMode = SmartAssistRepository.assistMode()
        try {
            SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
            assertNull(
                KickingPostureContributor.buildContributionFromNative(
                    frame = frameStationary, carrierId = 7, carrierX = 200f, carrierY = 144f,
                    targetX = 320f, targetY = 144f, isShot = false, kickingBuffer = moderateOut
                )
            )
            SmartAssistRepository.setAssistModeForTest(AssistMode.BUTTON_HUB)
            val kick = KickingPostureContributor.buildContributionFromNative(
                frame = frameStationary, carrierId = 7, carrierX = 200f, carrierY = 144f,
                targetX = 320f, targetY = 144f, isShot = false, kickingBuffer = moderateOut
            )
            assertNotNull(kick)
            assertEquals(ActionClass.PASS, kick!!.actionClass)
            assertEquals(62L, kick.durationHintMs)
        } finally {
            SmartAssistRepository.setAssistModeForTest(prevMode)
        }
    }

    @Test
    fun t11_runtimeDecisionLoopBypassesSlewOnDiscretePassAndSnappy30FpsSlew() {
        // Seed joystick slew pointing LEFT (-1, 0)
        RuntimeDecisionLoop.slewLimitDirection(-1f, 0f, hasBall = true, urgent = false)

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
        // Switch back to IN_MATCH (clear settings tab/back markers)
        buf.put(tabOff, 0); buf.put(tabOff + 1, 0); buf.put(tabOff + 2, 0)
        buf.put(backOff, 0); buf.put(backOff + 1, 0); buf.put(backOff + 2, 0)
        UserTouchState.onPhysicalTouch(true, System.currentTimeMillis())
        ControlMappingTrainer.observe(buf, w, h, stride, 4)
        UserIntentVision.reset()

        val frame = attackingFrame(ownerId = 1, ballX = 200f, ballY = 144f, receiverX = 360f, receiverY = 144f)
        val passBest = EngineContribution(
            engine = "Passing", actionClass = ActionClass.PASS,
            targetX = 360f, targetY = 144f, authority = 0.85f, confidence = 0.90f, durationHintMs = 20L,
            targetEntityId = 99
        )
        val req = RuntimeDecisionLoop.chooseRequest(passBest, null, frame)
        assertNotNull("chooseRequest must build PASS ExecutionRequest", req)
        assertTrue(
            "Discrete PASS aim must point strictly RIGHT (+X), NOT bent left by stale joystick slew (startX=${req!!.startX}, endX=${req.endX})",
            req.endX > req.startX + 5f
        )
        assertEquals("PASS duration must stay at 62ms discrete tap floor without congestion hold-stretch", 62L, req.duration)

        // Verify urgent joystick slew turns much faster than old 45 deg/0.5 EMA (180 deg -> >80 deg on first step)
        val step1 = RuntimeDecisionLoop.slewLimitDirection(1f, 0f, hasBall = true, urgent = true)
        assertTrue("Urgent 30fps slew must swing > 70 deg toward opposite direction on step 1, got x=${step1.first}", step1.first > -0.35f)
    }

    @Test
    fun t12_userTouchStateResyncsLiveFingerAfterAppGestureGuardCloses() {
        val t0 = System.currentTimeMillis()
        TouchSourceDiscriminator.registerDispatch("t12-act", t0)
        // Finger lands during app gesture: ignored while guard active (preserves SplendorRoundFixesTest)
        PhysicalTouchState.onGeteventDown(t0 + 5L)
        assertFalse("Touch during active app gesture must not falsely flip UserTouchState immediately", UserTouchState.isTouching())
        TouchSourceDiscriminator.completeDispatch("t12-act", t0 + 10L)
        // After 20ms guard closes (t0 + 35L), UserTouchState must resync the still-held physical finger!
        assertTrue(
            "Still-held physical finger must resync immediately after 20ms app-gesture guard closes",
            UserTouchState.isUserTouchAuthorizing(t0 + 35L)
        )
    }

    @Test
    fun t13_gestureHoldOffWindowMatches18MsPostLiftPolicy() {
        assertEquals(18L, GestureExecutionAuthority.HOLD_OFF_AFTER_LIFT_MS)
        assertEquals(18L, PerSourceTouchPolicy.POST_LIFT_MIN_MS)
    }
}
