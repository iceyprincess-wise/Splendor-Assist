package com.assistant

import com.assistant.contributors.OurInterceptionContributor
import com.assistant.contributors.PanicSaveContributor
import com.assistant.contributors.ShotContributor
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.GestureBudgetGate
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.gameplay.AbsoluteMagneticFeetEngine
import com.assistant.gameplay.ApexFinisherEngine
import com.assistant.gameplay.LaserPassDirectorEngine
import com.assistant.hub.ButtonHubCoordinator
import com.assistant.latency.AntiLatencyHub
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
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
import java.util.concurrent.atomic.AtomicInteger

class LiveLogFixesAndMigrationTest {

    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedRot = 0
    private var savedAssistMode = AssistMode.REACTIVE_ASSIST
    private var savedStrictHub = true
    private var savedFingerProvider: ((Long) -> Boolean)? = null
    private var savedCancelCb: ((String, String) -> Unit)? = null
    private var savedInterceptionEnabled = false
    private var savedKeeperAuto = false
    private var savedForegroundProvider: (() -> Boolean)? = null
    private var savedElapsedProvider: (() -> Long)? = null
    private var savedAssistEnabled = true

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedRot = CameraProfile.displayRotation
        savedAssistMode = SmartAssistRepository.assistMode()
        savedStrictHub = ButtonHubCoordinator.strictButtonHubOnly
        savedFingerProvider = GestureBudgetGate.fingerDownProvider
        savedCancelCb = AntiLatencyHub.onActionCancelled
        savedInterceptionEnabled = InterceptionRuntimeRegistry.enabled
        savedKeeperAuto = InterceptionRuntimeRegistry.keeperAutonomyEnabled
        savedForegroundProvider = RuntimeDecisionLoop.foregroundProvider
        savedElapsedProvider = RuntimeDecisionLoop.elapsedRealtimeProvider
        savedAssistEnabled = SmartAssistRepository.enabled()

        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        CameraProfile.setDisplayRotation(1)
        MatchScreenClassifier.reset()
        ControlMappingTrainer.reset()
        GestureBudgetGate.reset()
        HybridExecutionTerminal.resetDedupForTest()
        CentralExecutionBus.stop("test-setup")
        CentralExecutionBus.start()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        UserIntentVision.reset()
        MatchStateEngine.resetForTest()
        ActionPhaseEstimator.reset()
        RuntimeDecisionLoop.reset()
        RuntimeDecisionLoop.foregroundProvider = { true }
        RuntimeDecisionLoop.elapsedRealtimeProvider = { System.currentTimeMillis() }
        GameplayEngineRegistry.resetAll()
        EngineExecutionTelemetry.reset()
        ButtonHubCoordinator.strictButtonHubOnly = false
        SmartAssistRepository.setEnabledForTest(true)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        GestureBudgetGate.fingerDownProvider = { false }
        AntiLatencyHub.onActionCancelled = null
        InterceptionRuntimeRegistry.enabled = true
        InterceptionRuntimeRegistry.keeperAutonomyEnabled = true
        SmartAssistRepository.clearPanic()
    }

    @After
    fun tearDown() {
        savedForegroundProvider?.let { RuntimeDecisionLoop.foregroundProvider = it }
        savedElapsedProvider?.let { RuntimeDecisionLoop.elapsedRealtimeProvider = it }
        SmartAssistRepository.setEnabledForTest(savedAssistEnabled)
        GestureBudgetGate.fingerDownProvider = savedFingerProvider
        AntiLatencyHub.onActionCancelled = savedCancelCb
        ButtonHubCoordinator.strictButtonHubOnly = savedStrictHub
        SmartAssistRepository.setAssistModeForTest(savedAssistMode)
        InterceptionRuntimeRegistry.enabled = savedInterceptionEnabled
        InterceptionRuntimeRegistry.keeperAutonomyEnabled = savedKeeperAuto
        SmartAssistRepository.clearPanic()
        PhysicalTouchState.reset()
        MatchScreenClassifier.reset()
        ControlMappingTrainer.reset()
        GestureBudgetGate.reset()
        HybridExecutionTerminal.resetDedupForTest()
        CentralExecutionBus.stop("test-teardown")
        UserTouchState.resetForTest()
        UserIntentVision.reset()
        MatchStateEngine.resetForTest()
        ActionPhaseEstimator.reset()
        RuntimeDecisionLoop.reset()
        GameplayEngineRegistry.resetAll()
        EngineExecutionTelemetry.reset()
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        CameraProfile.setDisplayRotation(savedRot)
    }

    private fun testFrame(
        frameId: Long = 1_000L,
        hasBall: Boolean = true,
        ballX: Float = 260f,
        ballY: Float = 144f,
        ballVx: Float = 2f,
        ballVy: Float = 0f,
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
        defenderDensity: Float = 0.2f,
        entities: List<RuntimeEntity> = emptyList(),
        ownerId: Int? = null,
        worldState: FootballWorldState? = null
    ): RuntimeFrame = RuntimeFrame(
        frameId = frameId,
        timestampMs = System.currentTimeMillis(),
        hasBall = hasBall,
        ballX = ballX,
        ballY = ballY,
        ballVelocityX = ballVx,
        ballVelocityY = ballVy,
        playerCount = entities.count { it.teammate },
        opponentCount = entities.count { !it.teammate },
        laneCount = viableLaneCount,
        passTargetX = passTargetX,
        passTargetY = passTargetY,
        bestLaneConfidence = if (viableLaneCount > 0) 0.85f else 0f,
        defenderDensity = defenderDensity,
        zones = ZoneDistribution(),
        confidence = 0.90f,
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
        attackDirection = attackDirection,
        captureWidth = 640f,
        captureHeight = 288f,
        capturedAtNanos = System.nanoTime(),
        passTargetId = passTargetId,
        viableLaneCount = viableLaneCount,
        worldState = worldState
    )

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

    // ── P0-1: upstream PerSourceTouchPolicy blocks non-MOVE SMART_ASSIST requests ──

    @Test
    fun p0_1_rdlBlocksNonMoveSmartAssistWithoutTouchAuth() {
        val defender = object : GameplayContributor {
            override val engineName = "OurInterception"
            override val capabilities = setOf(EngineCapability.DEFENSE)
            override fun contribute(frame: RuntimeFrame): EngineContribution = EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = 320f,
                targetY = 144f,
                authority = 0.9f,
                confidence = 0.9f,
                durationHintMs = 70L
            )
        }
        GameplayEngineRegistry.register(defender)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        val frame = testFrame(
            hasBall = false,
            entities = listOf(
                RuntimeEntity(id = 3, x = 200f, y = 144f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, teammate = true, isControlled = true)
            )
        )

        val dispatched = RuntimeDecisionLoop.onFrame(frame)
        assertFalse("Must not route SMART_ASSIST DEFEND without touch authorization", dispatched)
        assertEquals("idle-no-touch-auth", RuntimeDecisionLoop.decisionRuntimeSnapshot()["lastAction"])
        assertNull("CentralExecutionBus must remain empty", CentralExecutionBus.consume())
        val snap = EngineExecutionTelemetry.snapshotFor("OurInterception")
        assertTrue("blockedNoTouch must increment", snap.blockedNoTouch >= 1L)
        assertEquals("no-touch-auth", snap.lastBlockedReason)
    }

    // ── P0-2: MatchScreenClassifier non-match-screen gate + tightened dark MENU exit ──

    @Test
    fun p0_2_nonMatchScreenSkipsRdlAndDarkMidMatchHolds() {
        val w = 160
        val h = 80
        val darkBuf = solidRgba(w, h, 8, 8, 8)
        val livePitch = PitchColorModel.PitchModel(isPitchFrame = true, grassFraction = 0.55f)
        val darkPitchZero = PitchColorModel.PitchModel(isPitchFrame = false, grassFraction = 0.0f)
        val radarPresent = RadarDetector.RadarState(present = true)
        val radarAbsent = RadarDetector.RadarState(present = false)

        // Enter LIVE_MATCH (2 frames)
        MatchScreenClassifier.classify(darkBuf, w, h, w * 4, 4, livePitch, radarPresent)
        val entered = MatchScreenClassifier.classify(darkBuf, w, h, w * 4, 4, livePitch, radarPresent)
        assertEquals(MatchScreenClassifier.ScreenState.LIVE_MATCH, entered.state)

        // Dark single frame WITH a HUD cue (radar present) must NOT 1-frame exit LIVE_MATCH
        val flicker = MatchScreenClassifier.classify(darkBuf, w, h, w * 4, 4, darkPitchZero, radarPresent)
        assertEquals("Dark flicker with HUD cue must hold LIVE_MATCH", MatchScreenClassifier.ScreenState.LIVE_MATCH, flicker.state)

        // Pure dark MENU (grassFraction == 0, darkOverlay, hudCues == 0) exits immediately in 1 frame
        val exited = MatchScreenClassifier.classify(darkBuf, w, h, w * 4, 4, darkPitchZero, radarAbsent)
        assertEquals(MatchScreenClassifier.ScreenState.MENU, exited.state)

        // RDL must short-circuit with idle-non-match-screen without calling contributors
        val calls = AtomicInteger(0)
        GameplayEngineRegistry.register(object : GameplayContributor {
            override val engineName = "Passing"
            override val capabilities = setOf(EngineCapability.ATTACK)
            override fun contribute(frame: RuntimeFrame): EngineContribution? {
                calls.incrementAndGet()
                return null
            }
        })
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        val routed = RuntimeDecisionLoop.onFrame(testFrame(hasBall = true))
        assertFalse(routed)
        assertEquals("idle-non-match-screen", RuntimeDecisionLoop.decisionRuntimeSnapshot()["lastAction"])
        assertEquals("Contributors must not execute on MENU screen", 0, calls.get())
    }

    // ── P0-3: ControlMappingTrainer 20-FPS MOVE baseline prevents +25% pin ──

    @Test
    fun p0_3_controlMappingTrainerMoveBaseline20Fps() {
        val spikeFrame = testFrame(ballVx = 12f, ballVy = 0f)
        repeat(6) {
            ControlMappingTrainer.recordDispatch(ActionClass.MOVE.ordinal, 64L)
            ControlMappingTrainer.observeOutcome(spikeFrame)
        }
        val tuned = ControlMappingTrainer.personalDuration(ActionClass.MOVE, 64L)
        assertTrue("MOVE duration at 64ms baseline should stay near 64ms, got $tuned", tuned in 60L..68L)
    }

    // ── P1-4: GestureBudgetGate expires stale deferred intent even while finger is down ──

    @Test
    fun p1_4_deferredIntentExpiresWhileFingerDown() {
        var fingerDown = true
        GestureBudgetGate.fingerDownProvider = { fingerDown }
        val cancelled = mutableListOf<Pair<String, String>>()
        AntiLatencyHub.onActionCancelled = { id, reason -> cancelled.add(id to reason) }

        val t0 = 50_000L
        val req = ExecutionRequest(
            actionId = "ACT-DEFER-1",
            source = ExecutionSource.SMART_ASSIST,
            startX = 480f,
            startY = 200f,
            endX = 480f,
            endY = 200f,
            duration = 64L,
            phase = 1,
            createdAtNanos = System.nanoTime(),
            actionClass = ActionClass.CROSS,
            engine = "Cross"
        )
        val decision = GestureBudgetGate.evaluate(req, nowMs = t0)
        assertEquals(GestureBudgetGate.Decision.DEFERRED_FINGER_DOWN, decision)
        assertTrue(GestureBudgetGate.isDeferred(req.actionId))

        // While finger stays down past TTL, drainReadyIntent must expire & notify cancel
        val drained = GestureBudgetGate.drainReadyIntent(nowMs = t0 + GestureBudgetGate.DEFERRED_INTENT_TTL_MS + 50L)
        assertNull(drained)
        assertFalse(GestureBudgetGate.isDeferred(req.actionId))
        assertTrue(
            "Expected deferred-expired callback, got $cancelled",
            cancelled.any { it.first == req.actionId && it.second == "deferred-expired" }
        )
        fingerDown = false
    }

    // ── P1-6: REACTIVE_ASSIST executes only REACTIVE_5_DOMAIN_ENGINES ──

    @Test
    fun p1_6_reactiveAssistRestrictsToFiveDomainEngines() {
        var excludedCalled = 0
        var includedCalled = 0
        GameplayEngineRegistry.register(object : GameplayContributor {
            override val engineName = "ThreatPriority"
            override val capabilities = setOf(EngineCapability.DEFENSE)
            override fun contribute(frame: RuntimeFrame): EngineContribution? {
                excludedCalled++
                return null
            }
        })
        GameplayEngineRegistry.register(object : GameplayContributor {
            override val engineName = "SharpTouchTiming"
            override val capabilities = setOf(EngineCapability.MOVEMENT)
            override fun contribute(frame: RuntimeFrame): EngineContribution? {
                excludedCalled++
                return null
            }
        })
        GameplayEngineRegistry.register(object : GameplayContributor {
            override val engineName = "Passing"
            override val capabilities = setOf(EngineCapability.PASSING)
            override fun contribute(frame: RuntimeFrame): EngineContribution? {
                includedCalled++
                return null
            }
        })

        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        RuntimeDecisionLoop.onFrame(testFrame(hasBall = true))

        assertEquals("Included engine in REACTIVE_5_DOMAIN_ENGINES should run", 1, includedCalled)
        assertEquals("Excluded engines must not run in REACTIVE_ASSIST", 0, excludedCalled)
        assertNull(EngineExecutionTelemetry.allSnapshots()["ThreatPriority"])
        assertNull(EngineExecutionTelemetry.allSnapshots()["SharpTouchTiming"])
    }

    // ── P2-8: HybridExecutionTerminal.lastRouteRejectReason() granular codes ──

    @Test
    fun p2_8_hybridTerminalReportsGranularRejectReasons() {
        var fingerDown = true
        GestureBudgetGate.fingerDownProvider = { fingerDown }

        val deferReq = ExecutionRequest(
            actionId = "R-DEF",
            source = ExecutionSource.SMART_ASSIST,
            startX = 400f,
            startY = 200f,
            endX = 400f,
            endY = 200f,
            duration = 64L,
            phase = 1,
            createdAtNanos = System.nanoTime(),
            actionClass = ActionClass.SHOT,
            engine = "Shot"
        )
        assertFalse(HybridExecutionTerminal.route(deferReq))
        assertEquals("budget-deferred", HybridExecutionTerminal.lastRouteRejectReason())

        val dropReq = deferReq.copy(actionId = "R-MOVE", actionClass = ActionClass.MOVE, engine = "Agility")
        assertFalse(HybridExecutionTerminal.route(dropReq))
        assertEquals("budget-finger-down", HybridExecutionTerminal.lastRouteRejectReason())

        fingerDown = false
        GestureBudgetGate.reset()
        val okReq = ExecutionRequest(
            actionId = "R-OK",
            source = ExecutionSource.SMART_ASSIST,
            startX = 120f,
            startY = 180f,
            endX = 150f,
            endY = 180f,
            duration = 64L,
            phase = 1,
            createdAtNanos = System.nanoTime(),
            actionClass = ActionClass.MOVE,
            engine = "Agility"
        )
        assertTrue(HybridExecutionTerminal.route(okReq))
        assertEquals("none", HybridExecutionTerminal.lastRouteRejectReason())

        // Immediate resubmit inside MOVE bucket interval -> budget-paced
        val pacedReq = okReq.copy(actionId = "R-PACE", endX = 165f)
        assertFalse(HybridExecutionTerminal.route(pacedReq))
        assertEquals("budget-paced", HybridExecutionTerminal.lastRouteRejectReason())

        // Reset pacing only (preserve dedup history) -> identical vector hits dedup-drop
        GestureBudgetGate.resetPacing()
        val dupReq = okReq.copy(actionId = "R-DUP")
        assertFalse(HybridExecutionTerminal.route(dupReq))
        assertEquals("dedup-drop", HybridExecutionTerminal.lastRouteRejectReason())
    }

    // ── Workstream B: FrameAssembler.fuseKinematicsVelocity ──

    @Test
    fun workstreamB_frameAssemblerFusesKinematicsVelocity() {
        // Zero projection preserves tracked kinematics
        val preserved = FrameAssembler.fuseKinematicsVelocity(100f, -20f, 0f, 0f)
        assertEquals(100f, preserved.first, 0.01f)
        assertEquals(-20f, preserved.second, 0.01f)

        // Steady motion blends 70% tracked / 30% projected
        val steady = FrameAssembler.fuseKinematicsVelocity(100f, 0f, 200f, 0f)
        assertEquals(130f, steady.first, 0.01f)
        assertEquals(0f, steady.second, 0.01f)

        // Sharp turn (90 deg, projSpeed >= 40 px/s) blends 40% tracked / 60% projected
        val turn = FrameAssembler.fuseKinematicsVelocity(100f, 0f, 0f, 100f)
        assertEquals(40f, turn.first, 0.01f)
        assertEquals(60f, turn.second, 0.01f)
    }

    // ── Workstream C: representative migrated contributors use FootballWorldState + ActionIntent ──

    @Test
    fun workstreamC_migratedContributorsReadWorldStateAndEmitIntent() {
        // PassingContributor honors atomic passTarget.valid even at boundary x = 0f
        val edgeFrame = testFrame(
            hasBall = true,
            ballX = 120f,
            ballY = 144f,
            passTargetX = 0f,
            passTargetY = 144f,
            passTargetId = 9,
            viableLaneCount = 2
        )
        assertTrue("PassingContributor fastGate must accept x=0f with valid receiverId", PassingContributor.fastGate(edgeFrame))
        val passOut = PassingContributor.contribute(edgeFrame)
        assertNotNull("PassingContributor must emit on valid atomic target", passOut)
        assertEquals(ActionClass.PASS, passOut!!.actionClass)
        assertEquals(0f, passOut.targetX, 0.01f)
        assertEquals(9, passOut.targetEntityId)

        // ShotContributor emits via worldState + ActionIntent
        val shotFrame = testFrame(
            hasBall = true,
            ballX = 520f,
            ballY = 144f,
            goalDetected = true,
            goalLeftX = 590f,
            goalRightX = 630f,
            goalTopY = 100f,
            goalBottomY = 188f,
            goalConfidence = 0.85f,
            entities = listOf(
                RuntimeEntity(id = 7, x = 515f, y = 144f, velocityX = 2f, velocityY = 0f, confidence = 0.9f, teammate = true, isControlled = true)
            )
        )
        val shotOut = ShotContributor.contribute(shotFrame)
        assertNotNull("ShotContributor must emit on clear goal", shotOut)
        assertEquals(ActionClass.SHOT, shotOut!!.actionClass)

        // LaserPassDirectorEngine, ApexFinisherEngine, AbsoluteMagneticFeetEngine compile & run cleanly
        val laser = LaserPassDirectorEngine()
        assertEquals("LASER_PASS_DIRECTOR", laser.engineName)
        val laserFrame = testFrame(
            hasBall = true,
            ballX = 200f,
            ballY = 144f,
            ownerId = 7,
            attackDirection = 1,
            entities = listOf(
                RuntimeEntity(id = 7, x = 200f, y = 144f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, teammate = true, isControlled = true),
                RuntimeEntity(id = 9, x = 360f, y = 144f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, teammate = true),
                RuntimeEntity(id = 20, x = 300f, y = 240f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, teammate = false)
            )
        )
        assertNotNull("LaserPassDirectorEngine should emit on valid pass lane", laser.contribute(laserFrame))

        val apex = ApexFinisherEngine()
        assertEquals("APEX_FINISHER", apex.engineName)
        val apexOut = apex.contribute(shotFrame)
        assertTrue("ApexFinisherEngine result must be valid or null", apexOut == null || apexOut.actionClass == ActionClass.SHOT)

        val absMag = AbsoluteMagneticFeetEngine()
        assertEquals("MAGNETIC_FEET", absMag.engineName)
        val absMagFrame = testFrame(
            hasBall = true,
            ballX = 200f,
            ballY = 144f,
            entities = listOf(
                RuntimeEntity(id = 7, x = 198f, y = 144f, velocityX = 2f, velocityY = 0f, confidence = 0.9f, teammate = true, isControlled = true)
            )
        )
        absMag.contribute(absMagFrame)

        // Defensive, midfield, and GK contributors execute without exceptions against FootballWorldState
        val defendFrame = testFrame(
            hasBall = false,
            ballX = 200f,
            ballY = 144f,
            ballVx = 8f,
            ballVy = 0f,
            defenderDensity = 0.95f,
            entities = listOf(
                RuntimeEntity(id = 3, x = 190f, y = 144f, velocityX = 1f, velocityY = 0f, confidence = 0.9f, teammate = true, isControlled = true),
                RuntimeEntity(id = 12, x = 204f, y = 144f, velocityX = -3f, velocityY = 0f, confidence = 0.9f, teammate = false)
            )
        )
        OurInterceptionContributor.contribute(defendFrame)
        DashPressureContributor.contribute(defendFrame)
        MagneticFeetContributor.contribute(absMagFrame)
        PanicSaveContributor.contribute(defendFrame)
    }
}
