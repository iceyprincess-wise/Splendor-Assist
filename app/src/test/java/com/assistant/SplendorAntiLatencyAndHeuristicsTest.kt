package com.assistant

import com.assistant.diagnostic.LogFormat
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.GestureBudgetGate
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.latency.AntiLatencyHub
import com.assistant.latency.EngineAntiLatency
import com.assistant.latency.LatencyRegime
import com.assistant.overlay.interceptor.AdaptiveGaugeClassifier
import com.assistant.overlay.interceptor.GoalkeeperAction
import com.assistant.overlay.interceptor.GoalkeeperExecutionEngine
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.overlay.interceptor.ThreatType
import com.assistant.runtime.ActionClass
import com.assistant.vision.CameraProfile
import com.assistant.vision.MatchScreenClassifier
import com.assistant.vision.PitchColorModel
import com.assistant.vision.RadarDetector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.hypot

class SplendorAntiLatencyAndHeuristicsTest {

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
        AntiLatencyHub.reset()
        GestureBudgetGate.reset()
        HybridExecutionTerminal.resetDedupForTest()
        RuntimePulseEngine.resetForTests()
        MemoryCaptureGateEngine.resetForTest()
        PitchColorModel.reset()
        RadarDetector.reset()
        MatchScreenClassifier.reset()
        ControlMappingTrainer.reset()
        ButtonMappingEngine.resetProbe()
        JerseyColorSegmentation.resetAdaptiveKits()
        BallDetector.reset()
        GoalkeeperDetector.reset()
        SceneTracker.reset()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        GestureExecutionAuthority.reset()
        GestureExecutionAuthority.ensureBudgetGateWired()
    }

    @After
    fun tearDown() {
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        AntiLatencyHub.onActionCancelled = null
        AntiLatencyHub.reset()
        GestureBudgetGate.reset()
        PitchColorModel.reset()
        RadarDetector.reset()
        MatchScreenClassifier.reset()
        ControlMappingTrainer.reset()
        ButtonMappingEngine.resetProbe()
        JerseyColorSegmentation.resetAdaptiveKits()
        PhysicalTouchState.reset()
        UserTouchState.resetForTest()
        TouchSourceDiscriminator.reset()
        GestureExecutionAuthority.reset()
        GestureExecutionAuthority.ensureBudgetGateWired()
        CentralExecutionBus.clearPending()
        CentralExecutionBus.stop("test-teardown")
    }

    private fun makeRgbaBuffer(w: Int, h: Int, r: Int, g: Int, b: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(w * h * 4)
        val rb = r.toByte(); val gb = g.toByte(); val bb = b.toByte(); val ab = 255.toByte()
        for (i in 0 until w * h) {
            val o = i * 4
            buf.put(o, rb); buf.put(o + 1, gb); buf.put(o + 2, bb); buf.put(o + 3, ab)
        }
        return buf
    }

    private fun fillRect(buf: ByteBuffer, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, r: Int, g: Int, b: Int) {
        val stride = w * 4
        for (y in y0.coerceAtLeast(0)..y1.coerceAtMost(h - 1)) {
            val row = y * stride
            for (x in x0.coerceAtLeast(0)..x1.coerceAtMost(w - 1)) {
                val o = row + x * 4
                buf.put(o, r.toByte()); buf.put(o + 1, g.toByte()); buf.put(o + 2, b.toByte()); buf.put(o + 3, 255.toByte())
            }
        }
    }

    private fun fillDisc(buf: ByteBuffer, w: Int, h: Int, cx: Float, cy: Float, radius: Float, r: Int, g: Int, b: Int) {
        val r2 = radius * radius
        val stride = w * 4
        val y0 = (cy - radius).toInt().coerceAtLeast(0)
        val y1 = (cy + radius).toInt().coerceAtMost(h - 1)
        val x0 = (cx - radius).toInt().coerceAtLeast(0)
        val x1 = (cx + radius).toInt().coerceAtMost(w - 1)
        for (y in y0..y1) {
            val dy = y - cy
            val row = y * stride
            for (x in x0..x1) {
                val dx = x - cx
                if (dx * dx + dy * dy <= r2) {
                    val o = row + x * 4
                    buf.put(o, r.toByte()); buf.put(o + 1, g.toByte()); buf.put(o + 2, b.toByte()); buf.put(o + 3, 255.toByte())
                }
            }
        }
    }

    @Test
    fun antiLatencyHubDeStacksLeadCleansesDurationAndCachesEngineProfiles() {
        val now = System.nanoTime()
        AntiLatencyHub.recordDisplayRefreshHz(90f, now)
        AntiLatencyHub.recordVisionStage(10f, 18f, now)
        AntiLatencyHub.recordDecideStage(4f, now)
        AntiLatencyHub.recordDispatchStage(6f, now)
        repeat(4) { AntiLatencyHub.recordVisualEffect(95f, now + it * 1_000_000L) }
        AntiLatencyHub.recordFrameLeadApplied(55f, now)

        val snap = AntiLatencyHub.current()
        assertEquals(90f, snap.displayHz, 0.01f)
        assertTrue("forwardLeadMs should stay bounded <= 135ms, got ${snap.forwardLeadMs}", snap.forwardLeadMs in 16f..135f)
        assertEquals((snap.forwardLeadMs - 55f).coerceAtLeast(0f), snap.residualLeadMs, 0.5f)

        val engine = EngineAntiLatency("TestPassEngine", maxFrameAgeMs = 100L, allowDurationStretch = false)
        // Discrete tap is never stretched by congestion and stays crisp [14, 34] ms
        assertEquals(22L, engine.cleanseDuration(22L, isDiscreteTap = true))
        assertEquals(34L, engine.cleanseDuration(95L, isDiscreteTap = true))
        // Stale frame (> 100ms old) is culled early
        assertTrue(engine.shouldSkipForLatency(now - 150_000_000L, now))
        assertFalse(engine.shouldSkipForLatency(now - 30_000_000L, now))
        // Zero-alloc cached profile lookup
        assertSame(AntiLatencyHub.forEngine("CachedEngine"), AntiLatencyHub.forEngine("CachedEngine"))

        // Memory tier 2 transitions regime to MEMORY_BOUND
        AntiLatencyHub.recordMemoryState(2, 0, now)
        assertEquals(LatencyRegime.MEMORY_BOUND, AntiLatencyHub.current().regime)
    }

    @Test
    fun gestureBudgetGateEliminatesOverFingerFloodAndDrainsBestIntentAfterLift() {
        var fingerDown = true
        var lastLiftMs = 0L
        GestureBudgetGate.fingerDownProvider = { fingerDown }
        GestureBudgetGate.lastLiftMsProvider = { lastLiftMs }
        GestureBudgetGate.postLiftHoldOffMs = 18L

        val cancelled = mutableListOf<String>()
        AntiLatencyHub.onActionCancelled = { id, _ -> cancelled.add(id) }

        val t0 = 10_000L
        // Routine MOVE while finger down -> dropped at source, NOT deferred
        val moveReq = ExecutionRequest(ExecutionSource.SMART_ASSIST, ActionClass.MOVE.ordinal, 115f, 200f, 140f, 200f, 30L, actionClass = ActionClass.MOVE, engine = "Move")
        assertEquals(GestureBudgetGate.Decision.DEFERRED_FINGER_DOWN, GestureBudgetGate.evaluate(moveReq, t0))
        assertFalse(GestureBudgetGate.isDeferred(moveReq.actionId))
        assertTrue(cancelled.contains(moveReq.actionId))

        // High-value PASS while finger down -> deferred (not cancelled)
        val passReq = ExecutionRequest(ExecutionSource.SMART_ASSIST, ActionClass.PASS.ordinal, 500f, 250f, 515f, 250f, 20L, actionClass = ActionClass.PASS, engine = "Passing")
        assertEquals(GestureBudgetGate.Decision.DEFERRED_FINGER_DOWN, GestureBudgetGate.evaluate(passReq, t0 + 10L))
        assertTrue(GestureBudgetGate.isDeferred(passReq.actionId))

        // Higher-value SHOT replaces deferred PASS and cancels the superseded PASS
        val shotReq = ExecutionRequest(ExecutionSource.SMART_ASSIST, ActionClass.SHOT.ordinal, 585f, 158f, 600f, 158f, 24L, actionClass = ActionClass.SHOT, engine = "Shot")
        assertEquals(GestureBudgetGate.Decision.DEFERRED_FINGER_DOWN, GestureBudgetGate.evaluate(shotReq, t0 + 25L))
        assertTrue(GestureBudgetGate.isDeferred(shotReq.actionId))
        assertTrue(cancelled.contains(passReq.actionId))

        // Lift finger -> still blocked during 18ms hold-off, then drains SHOT cleanly
        fingerDown = false
        lastLiftMs = t0 + 40L
        assertNull(GestureBudgetGate.drainReadyIntent(t0 + 50L))
        val ready = GestureBudgetGate.drainReadyIntent(t0 + 62L)
        assertNotNull(ready)
        assertEquals(shotReq.actionId, ready!!.actionId)
    }

    @Test
    fun realMemorySensingTriggersBeforeLmkAndCancelsPendingPulseSubmissions() {
        val thresholdBytes = 216L * 1024L * 1024L
        // Healthy: 600MB free -> tier 0
        RuntimePulseEngine.onMemoryReading(600L * 1024L * 1024L, thresholdBytes, lowMemory = false)
        assertEquals(0, RuntimePulseEngine.memoryTier)

        // Pressure: 330MB free (<= 1.65 * 216MB = 356MB) -> tier 1
        RuntimePulseEngine.onMemoryReading(330L * 1024L * 1024L, thresholdBytes, lowMemory = false)
        assertEquals(1, RuntimePulseEngine.memoryTier)

        // Critical: 260MB free (<= 1.35 * 216MB = 291MB, well ahead of 198MB LMK kill) -> tier 2
        RuntimePulseEngine.onMemoryReading(260L * 1024L * 1024L, thresholdBytes, lowMemory = false)
        assertEquals(2, RuntimePulseEngine.memoryTier)

        // Recovery above 2x threshold -> back to tier 0
        RuntimePulseEngine.onMemoryReading(500L * 1024L * 1024L, thresholdBytes, lowMemory = false)
        assertEquals(0, RuntimePulseEngine.memoryTier)

        // Submitting then cancelling removes pending entry cleanly without expiring
        val t0 = System.nanoTime()
        RuntimePulseEngine.recordSubmit(4242, t0, t0)
        RuntimePulseEngine.recordCancel(4242)
        RuntimePulseEngine.recordDispatch(4242, t0 + 5_000_000L)
        assertEquals(0L, RuntimePulseEngine.submitExpiredCount)
    }

    @Test
    fun adaptiveGaugeClassifierRejectsPitchGrassAndRequiresCluster() {
        // Real measured eFootball grass RGB (101, 138, 66) must NEVER trigger GREEN shot gauge
        assertEquals(ThreatType.NONE, AdaptiveGaugeClassifier.classify(101, 138, 66))
        // Bright neon power bar green MUST trigger GREEN
        assertEquals(ThreatType.GREEN, AdaptiveGaugeClassifier.classify(30, 235, 35))

        // Single stray neon pixel fails horizontal bar-cluster check; contiguous bar passes
        val w = 40; val h = 20; val stride = w * 4
        val buf = makeRgbaBuffer(w, h, 101, 138, 66)
        fillRect(buf, w, h, 10, 10, 10, 10, 30, 235, 35)
        assertFalse(AdaptiveGaugeClassifier.isGaugeBarCluster(buf, 10, 10, w, stride, ThreatType.GREEN))
        fillRect(buf, w, h, 20, 10, 28, 10, 30, 235, 35)
        assertTrue(AdaptiveGaugeClassifier.isGaugeBarCluster(buf, 24, 10, w, stride, ThreatType.GREEN))
    }

    @Test
    fun pitchRadarAndMatchScreenClassifierDistinguishLiveMatchFromReplayAndMenu() {
        val w = 640; val h = 288; val stride = w * 4
        // 1. Live match frame: grass + top-left scoreboard + top-right gray pills + bottom radar
        val live = makeRgbaBuffer(w, h, 101, 138, 66)
        // Top-left scoreboard (dark badge + bright text)
        fillRect(live, w, h, 16, 8, 145, 28, 25, 28, 34)
        fillRect(live, w, h, 35, 13, 80, 22, 240, 240, 240)
        // Top-right 3 translucent neutral gray pills
        fillRect(live, w, h, 520, 8, 622, 26, 155, 155, 155)
        // Bottom-center dark-green translucent radar + crisp bright player/ball dots
        fillRect(live, w, h, 270, 230, 370, 272, 42, 62, 34)
        for (i in 0 until 8) {
            fillRect(live, w, h, 280 + i * 10, 240 + (i % 3) * 8, 283 + i * 10, 243 + (i % 3) * 8, 235, 60, 50)
        }
        fillRect(live, w, h, 320, 250, 323, 253, 245, 245, 245)

        val pitch = PitchColorModel.analyze(live, w, h, stride, 4)
        assertTrue("Expected grass pitch frame, frac=${pitch.grassFraction}", pitch.isPitchFrame)
        val radar = RadarDetector.detect(live, w, h, stride, 4, pitch)
        assertTrue("Expected bottom-center radar detected, dots=${radar.dotCount}", radar.present)

        // 3 frames satisfy LIVE_ENTER_STREAK hysteresis
        var cls = MatchScreenClassifier.Classification()
        repeat(3) { cls = MatchScreenClassifier.classify(live, w, h, stride, 4, pitch, radar) }
        assertEquals(MatchScreenClassifier.ScreenState.LIVE_MATCH, cls.state)
        assertEquals(true, GestureExecutionAuthority.visualLiveMatchProvider?.invoke())

        // 2. Dark menu / pause screen immediately exits LIVE_MATCH
        val menu = makeRgbaBuffer(w, h, 18, 20, 26)
        val menuPitch = PitchColorModel.analyze(menu, w, h, stride, 4)
        val menuRadar = RadarDetector.detect(menu, w, h, stride, 4, menuPitch)
        val menuCls = MatchScreenClassifier.classify(menu, w, h, stride, 4, menuPitch, menuRadar)
        assertFalse(menuCls.state == MatchScreenClassifier.ScreenState.LIVE_MATCH)
        assertEquals(false, GestureExecutionAuthority.visualLiveMatchProvider?.invoke())
    }

    @Test
    fun positionFreeButtonDetectorAndRangeAgnosticJoystickAdaptToCustomLayouts() {
        val w = 640; val h = 288; val stride = w * 4
        val frame = makeRgbaBuffer(w, h, 101, 138, 66)
        PitchColorModel.analyze(frame, w, h, stride, 4)

        // Place all 4 translucent sage-glass buttons at RELOCATED custom coordinates (shifted left/up)
        val customThroughX = 435f; val customThroughY = 128f
        val customShootX = 515f; val customShootY = 108f
        val customPassX = 425f; val customPassY = 205f
        val customDashX = 505f; val customDashY = 195f // Larger radius = DASH

        fillDisc(frame, w, h, customThroughX, customThroughY, 24f, 150, 180, 146)
        fillDisc(frame, w, h, customShootX, customShootY, 24f, 150, 180, 146)
        fillDisc(frame, w, h, customPassX, customPassY, 24f, 150, 180, 146)
        fillDisc(frame, w, h, customDashX, customDashY, 31f, 150, 180, 146)

        assertTrue(ControlMappingTrainer.scanButtonsPositionFree(frame, w, h, stride, 4, isSettings = false))

        val (dashNx, dashNy) = ButtonMappingEngine.center(ButtonMappingEngine.Button.DASH, ButtonMappingEngine.Orientation.LANDSCAPE)
        val (shootNx, shootNy) = ButtonMappingEngine.center(ButtonMappingEngine.Button.TACKLE_SHOOT, ButtonMappingEngine.Orientation.LANDSCAPE)
        val (throughNx, throughNy) = ButtonMappingEngine.center(ButtonMappingEngine.Button.MATCHUP_THROUGH, ButtonMappingEngine.Orientation.LANDSCAPE)
        val (passNx, passNy) = ButtonMappingEngine.center(ButtonMappingEngine.Button.SWITCH_PASS, ButtonMappingEngine.Orientation.LANDSCAPE)

        assertTrue("DASH moved to custom pos, got (${dashNx * w}, ${dashNy * h})", hypot(dashNx * w - customDashX, dashNy * h - customDashY) < 8f)
        assertTrue("SHOOT moved to custom pos", hypot(shootNx * w - customShootX, shootNy * h - customShootY) < 8f)
        assertTrue("THROUGH moved to custom pos", hypot(throughNx * w - customThroughX, throughNy * h - customThroughY) < 8f)
        assertTrue("PASS moved to custom pos", hypot(passNx * w - customPassX, passNy * h - customPassY) < 8f)

        // Range-agnostic joystick: compare Narrow outer halo (r=30) vs Wide outer halo (r=54) at relocated centre
        val narrowBuf = makeRgbaBuffer(w, h, 101, 138, 66)
        fillDisc(narrowBuf, w, h, 145f, 185f, 32f, 48, 64, 34)   // narrow dark halo
        fillDisc(narrowBuf, w, h, 145f, 185f, 21f, 210, 210, 208) // bright inner knob
        val narrowGeom = JoystickKnobReader.detectJoystickGeometry(narrowBuf, w, h, stride, 4)
        assertNotNull(narrowGeom)
        assertTrue(hypot(narrowGeom!!.centerX - 145f, narrowGeom.centerY - 185f) < 6f)

        val wideBuf = makeRgbaBuffer(w, h, 101, 138, 66)
        fillDisc(wideBuf, w, h, 175f, 170f, 56f, 48, 64, 34)     // wide dark halo
        fillDisc(wideBuf, w, h, 175f, 170f, 21f, 210, 210, 208)  // bright inner knob
        val wideGeom = JoystickKnobReader.detectJoystickGeometry(wideBuf, w, h, stride, 4)
        assertNotNull(wideGeom)
        assertTrue(hypot(wideGeom!!.centerX - 175f, wideGeom.centerY - 170f) < 6f)
        assertTrue(
            "Wide joystick halo (${wideGeom.outerHaloRadiusPx}) must exceed narrow halo (${narrowGeom.outerHaloRadiusPx})",
            wideGeom.outerHaloRadiusPx > narrowGeom.outerHaloRadiusPx + 14f
        )
    }

    @Test
    fun upgradedPureHeuristicsDetectBallPitchLinesAdaptiveKitsAndAnisotropicRingMerge() {
        val w = 640; val h = 288; val stride = w * 4
        val grass = makeRgbaBuffer(w, h, 101, 138, 66)
        val pitch = PitchColorModel.analyze(grass, w, h, stride, 4)

        // 1. BallCandidateEngine prefers real compact ~24px ball over huge white banner/HUD blob
        val realBallBlob = ConnectedComponentEngine.Blob(300, 150, 305, 155, 25, 242f, 242f, 240f)
        val hudWhiteBlob = ConnectedComponentEngine.Blob(50, 10, 90, 24, 320, 250f, 250f, 250f)
        val hugeWhiteJersey = ConnectedComponentEngine.Blob(220, 150, 236, 176, 360, 245f, 245f, 245f)
        val chosen = BallCandidateEngine.select(listOf(hudWhiteBlob, hugeWhiteJersey, realBallBlob))
        assertNotNull(chosen)
        assertEquals(302.5f, chosen!!.centerX, 0.5f)

        // 2. FieldLineDetector detects elongated touchline & halfway line while rejecting square white jersey
        val touchLine = ConnectedComponentEngine.Blob(80, 48, 240, 51, 220, 235f, 235f, 235f)
        val halfLine = ConnectedComponentEngine.Blob(318, 70, 321, 210, 280, 235f, 235f, 235f)
        val lines = FieldLineDetector.detect(listOf(touchLine, halfLine))
        assertTrue(lines.touchLinesDetected)
        assertTrue(lines.centerCircleDetected)

        // 3. Adaptive kit clustering learns RED user kit from controlled ring torso and WHITE opponent kit
        val ring = ControlledRingReader.RingRead(200f, 170f, ControlledRingReader.RingState.CYAN, 0.85f, 40f, 14f, 0.35f, 0.25f, 60)
        val redUserTorso = ConnectedComponentEngine.Blob(195, 146, 205, 160, 95, 210f, 35f, 35f)
        val whiteOpp1 = ConnectedComponentEngine.Blob(340, 130, 350, 144, 95, 235f, 235f, 235f)
        val whiteOpp2 = ConnectedComponentEngine.Blob(390, 150, 400, 164, 95, 230f, 232f, 236f)
        val blobs = listOf(redUserTorso, whiteOpp1, whiteOpp2)
        repeat(3) { JerseyColorSegmentation.observePitchFrameBlobs(blobs, ring, w, h, pitch) }
        assertTrue(JerseyColorSegmentation.hasLearnedUserKit())
        assertTrue(JerseyColorSegmentation.hasLearnedOpponentKit())
        assertEquals(JerseyColorSegmentation.Team.USER, JerseyColorSegmentation.classifyAdaptive(210f, 35f, 35f, true).team)
        assertEquals(JerseyColorSegmentation.Team.OPPONENT, JerseyColorSegmentation.classifyAdaptive(232f, 233f, 235f, true).team)

        // 4. Anisotropic ControlledRingReader.mergeInto merges torso 17px ABOVE feet ring without spawning duplicate
        val detections = PlayerDetectionResult(
            detected = true,
            confidence = 0.85f,
            detections = listOf(PlayerDetection(200f, 153f, 0.85f, isUserTeam = true, isControlled = false))
        )
        val merged = ControlledRingReader.mergeInto(detections, ring, h.toFloat())
        assertEquals(1, merged.detections.size)
        assertTrue(merged.detections[0].isControlled)

        // 5. GoalkeeperExecutionEngine keeps dive vector cleanly bounded at joystick radius
        val vec = GoalkeeperExecutionEngine.vectorFor(GoalkeeperAction.DIVE_RIGHT, 640f, 288f)
        val len = hypot(vec[2] - vec[0], vec[3] - vec[1])
        assertTrue("GK vector must stay crisp inside joystick radius (16..42px), got $len", len in 16f..42f)

        // 6. ThroughPassSanitizer emits compact directional flick instead of huge 160px drag
        CentralExecutionBus.start()
        CentralExecutionBus.clearPending()
        val sanitizer = ThroughPassSanitizer(LatencyDefeatingInputEngine())
        val sent = sanitizer.sanitizeAndInjectThroughPass(
            passButtonX = 514f, passButtonY = 177f,
            joystickX = 115f, joystickY = 212f,
            receiverX = 480f, receiverY = 100f,
            nearestDefenderX = 400f, nearestDefenderY = 120f,
            carrierX = 280f, carrierY = 144f
        )
        assertTrue(sent)
        val req = CentralExecutionBus.consume()
        assertNotNull(req)
        val capturedDur = req!!.duration
        val capturedLen = hypot(req.endX - req.startX, req.endY - req.startY)
        assertTrue("ThroughPassSanitizer duration must be snappy <= 34ms, got $capturedDur", capturedDur in 14L..34L)
        assertTrue("ThroughPassSanitizer flick length must be compact <= 36px, got $capturedLen", capturedLen in 16f..36f)
        CentralExecutionBus.complete(req.actionId)
    }

    @Test
    fun logFormatKeepsPerEventTimestampsAcrossSameLocationBurst() {
        val grouper = LogFormat.Grouper()
        val a = grouper.format("12:00:00.100", "app/Bus.kt:42", "first")
        val b = grouper.format("12:00:00.125", "app/Bus.kt:42", "second")
        val c = grouper.format("12:00:00.150", "app/Other.kt:9", "third")
        assertTrue(a.startsWith("12:00:00.100: app/Bus.kt:42:\n12:00:00.100 first"))
        assertEquals("12:00:00.125 second", b)
        assertTrue(c.startsWith("12:00:00.150: app/Other.kt:9:\n12:00:00.150 third"))
    }
}
