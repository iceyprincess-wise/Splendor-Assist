package com.assistant

import com.assistant.hub.ButtonHubCoordinator
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.GameplayEngineRegistry
import com.assistant.runtime.RuntimeFrame
import com.assistant.runtime.ZoneDistribution
import com.assistant.vision.CaptureLetterboxGuard
import com.assistant.vision.MatchScreenClassifier
import com.assistant.vision.PitchColorModel
import com.assistant.vision.RadarDetector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for the V401 stuck-portrait MediaProjection VirtualDisplay root cause:
 * 1. Exact 480x216 landscape buffer reproducing the V401 stuck 216x480 portrait crop
 *    (lit pixels only in x in [0..216], y in [191..216], 94.9% solid black elsewhere)
 *    triggers CaptureLetterboxGuard after TRIGGER_STREAK frames and respects cooldown/cap.
 * 2. Healthy landscape frames, pure-black loading frames, and portrait frames never
 *    false-trigger CaptureLetterboxGuard.
 * 3. MatchScreenClassifier.isExplicitNonMatch() fails open on UNKNOWN, blocks MENU,
 *    and RuntimeDecisionLoop increments dedicated idleNonMatchScreen (not idleNoContribution).
 */
class CaptureLetterboxAndScreenGateTest {

    private var savedAssistMode = AssistMode.REACTIVE_ASSIST
    private var savedStrictHub = true
    private var savedForegroundProvider: (() -> Boolean)? = null
    private var savedElapsedProvider: (() -> Long)? = null
    private var savedAssistEnabled = true

    @Before
    fun setUp() {
        savedAssistMode = SmartAssistRepository.assistMode()
        savedStrictHub = ButtonHubCoordinator.strictButtonHubOnly
        savedForegroundProvider = RuntimeDecisionLoop.foregroundProvider
        savedElapsedProvider = RuntimeDecisionLoop.elapsedRealtimeProvider
        savedAssistEnabled = SmartAssistRepository.enabled()

        CaptureLetterboxGuard.reset()
        MatchScreenClassifier.reset()
        PitchColorModel.reset()
        RadarDetector.reset()
        RuntimeDecisionLoop.reset()
        RuntimeDecisionLoop.foregroundProvider = { true }
        RuntimeDecisionLoop.elapsedRealtimeProvider = { System.currentTimeMillis() }
        GameplayEngineRegistry.resetAll()
        MatchStateEngine.resetForTest()
        ControlMappingTrainer.reset()
        ButtonHubCoordinator.strictButtonHubOnly = false
        SmartAssistRepository.setEnabledForTest(true)
        SmartAssistRepository.setAssistModeForTest(AssistMode.REACTIVE_ASSIST)
        SmartAssistRepository.clearPanic()
    }

    @After
    fun tearDown() {
        savedForegroundProvider?.let { RuntimeDecisionLoop.foregroundProvider = it }
        savedElapsedProvider?.let { RuntimeDecisionLoop.elapsedRealtimeProvider = it }
        SmartAssistRepository.setEnabledForTest(savedAssistEnabled)
        SmartAssistRepository.setAssistModeForTest(savedAssistMode)
        ButtonHubCoordinator.strictButtonHubOnly = savedStrictHub
        SmartAssistRepository.clearPanic()
        CaptureLetterboxGuard.reset()
        MatchScreenClassifier.reset()
        PitchColorModel.reset()
        RadarDetector.reset()
        RuntimeDecisionLoop.reset()
        GameplayEngineRegistry.resetAll()
        MatchStateEngine.resetForTest()
        ControlMappingTrainer.reset()
    }

    private fun allocateBuffer(
        w: Int,
        h: Int,
        pixelFn: (x: Int, y: Int) -> Triple<Int, Int, Int>
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val (r, g, b) = pixelFn(x, y)
                val off = (y * w + x) * 4
                buf.put(off, r.toByte())
                buf.put(off + 1, g.toByte())
                buf.put(off + 2, b.toByte())
                buf.put(off + 3, 255.toByte())
            }
        }
        return buf
    }

    private fun sampleFrame(frameId: Long): RuntimeFrame = RuntimeFrame(
        frameId = frameId,
        timestampMs = System.currentTimeMillis(),
        hasBall = true,
        ballX = 240f,
        ballY = 108f,
        ballVelocityX = 2f,
        ballVelocityY = 0f,
        playerCount = 5,
        opponentCount = 5,
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = 320f,
        passTargetY = 108f,
        bestLaneConfidence = 0.85f,
        defenderDensity = 0.2f,
        zones = ZoneDistribution(),
        confidence = 0.90f,
        enabled = true,
        panic = false,
        opticalVariance = 0.25f,
        capturedAtNanos = System.nanoTime(),
        captureWidth = 480f,
        captureHeight = 216f
    )

    @Test
    fun stuckPortraitLetterboxIn480x216LandscapeTriggersHealWithCooldownAndCap() {
        val w = 480
        val h = 216
        // Exact V401 live-log geometry: x in [0..215] and y in [191..215] contain the top sliver
        // of a letterboxed landscape frame; the rest (94.9%) is solid black RGB(0,0,0).
        val stuckBuf = allocateBuffer(w, h) { x, y ->
            if (x < 216 && y >= 191) Triple(72, 134, 58) else Triple(0, 0, 0)
        }

        // First TRIGGER_STREAK - 1 frames accumulate streak without firing heal yet.
        var last = CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 1_000L)
        assertTrue(last.stuckFrame)
        assertFalse(last.shouldHeal)
        for (i in 2 until CaptureLetterboxGuard.TRIGGER_STREAK) {
            last = CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 1_000L + i * 50L)
            assertFalse("Must not trigger before streak=${CaptureLetterboxGuard.TRIGGER_STREAK}", last.shouldHeal)
        }

        // Frame #10 triggers heal #1.
        val trigger1 = CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 2_000L)
        assertTrue(trigger1.stuckFrame)
        assertTrue(trigger1.shouldHeal)
        assertEquals(1, trigger1.attempts)
        assertTrue(CaptureLetterboxGuard.isCurrentlyStuck())

        // Inside cooldown (2_500ms < 2_000ms + 4_000ms): must NOT re-trigger.
        val cooldown = CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 2_500L)
        assertFalse(cooldown.shouldHeal)

        // After cooldown: triggers attempts 2, 3, 4, then respects MAX_HEAL_ATTEMPTS cap.
        assertTrue(CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 7_000L).shouldHeal)
        assertTrue(CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 12_000L).shouldHeal)
        assertTrue(CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 17_000L).shouldHeal)
        assertFalse(
            "Must stop auto-healing after MAX_HEAL_ATTEMPTS",
            CaptureLetterboxGuard.inspect(stuckBuf, w, h, w * 4, 4, nowMs = 25_000L).shouldHeal
        )

        // Healthy landscape frame immediately clears stuck flag and streak.
        val healthyBuf = allocateBuffer(w, h) { _, _ -> Triple(72, 134, 58) }
        val cleared = CaptureLetterboxGuard.inspect(healthyBuf, w, h, w * 4, 4, nowMs = 26_000L)
        assertFalse(cleared.stuckFrame)
        assertFalse(cleared.shouldHeal)
        assertFalse(CaptureLetterboxGuard.isCurrentlyStuck())
    }

    @Test
    fun pureBlackLoadingScreenAndPortraitBuffersNeverFalseTriggerLetterboxGuard() {
        val w = 480
        val h = 216
        val pureBlack = allocateBuffer(w, h) { _, _ -> Triple(0, 0, 0) }
        repeat(20) { i ->
            val res = CaptureLetterboxGuard.inspect(pureBlack, w, h, w * 4, 4, nowMs = 1_000L + i * 100L)
            assertFalse("Pure black screen must never trigger letterbox heal", res.shouldHeal)
            assertFalse(res.stuckFrame)
        }

        // Portrait buffer (216x480) must be ignored.
        val portrait = allocateBuffer(216, 480) { x, y ->
            if (x < 100 && y > 400) Triple(120, 120, 120) else Triple(0, 0, 0)
        }
        repeat(20) { i ->
            val res = CaptureLetterboxGuard.inspect(portrait, 216, 480, 216 * 4, 4, nowMs = 5_000L + i * 100L)
            assertFalse("Portrait capture must not trigger landscape letterbox guard", res.shouldHeal)
        }
    }

    @Test
    fun rdlFailsOpenOnUnknownVisualStateAndAttributesMenuBlocksToIdleNonMatchScreen() {
        val w = 320
        val h = 160
        val calls = AtomicInteger(0)
        GameplayEngineRegistry.register(object : GameplayContributor {
            override val engineName = "Passing"
            override val capabilities = setOf(EngineCapability.ATTACK)
            override fun contribute(frame: RuntimeFrame): EngineContribution? {
                calls.incrementAndGet()
                return null
            }
        })

        // 1. Ambiguous non-dark frame with moderate grass (0.16f) -> UNKNOWN visual state.
        //    isExplicitNonMatch() must return false so RDL still invokes contributors.
        val midBuf = allocateBuffer(w, h) { _, _ -> Triple(110, 115, 110) }
        val unknownPitch = PitchColorModel.PitchModel(isPitchFrame = false, grassFraction = 0.16f)
        val unknownClass = MatchScreenClassifier.classify(
            midBuf, w, h, w * 4, 4, unknownPitch, RadarDetector.RadarState(present = false)
        )
        assertEquals(MatchScreenClassifier.ScreenState.UNKNOWN, unknownClass.state)
        assertFalse("UNKNOWN must fail open", MatchScreenClassifier.isExplicitNonMatch())

        RuntimeDecisionLoop.onFrame(sampleFrame(frameId = 10L))
        assertEquals("Contributors must run on UNKNOWN screen state", 1, calls.get())
        assertEquals(0L, RuntimeDecisionLoop.decisionRuntimeSnapshot()["idleNonMatchScreen"])

        // 2. Explicit dark MENU (0% grass, dark overlay, 0 HUD cues) -> MENU visual state.
        //    RDL must short-circuit with idleNonMatchScreen (NOT idleNoContribution).
        val darkBuf = allocateBuffer(w, h) { _, _ -> Triple(12, 12, 12) }
        val menuPitch = PitchColorModel.PitchModel(isPitchFrame = false, grassFraction = 0f)
        val menuClass = MatchScreenClassifier.classify(
            darkBuf, w, h, w * 4, 4, menuPitch, RadarDetector.RadarState(present = false)
        )
        assertEquals(MatchScreenClassifier.ScreenState.MENU, menuClass.state)
        assertTrue(MatchScreenClassifier.isExplicitNonMatch())

        val idleNoContribBefore = RuntimeDecisionLoop.decisionRuntimeSnapshot()["idleNoContribution"] as Long
        val routed = RuntimeDecisionLoop.onFrame(sampleFrame(frameId = 11L))
        assertFalse(routed)
        val snap = RuntimeDecisionLoop.decisionRuntimeSnapshot()
        assertEquals("idle-non-match-screen", snap["lastAction"])
        assertEquals(1L, snap["idleNonMatchScreen"])
        assertEquals("idleNoContribution must not absorb non-match screen exits", idleNoContribBefore, snap["idleNoContribution"])
        assertEquals("Contributors must not run on MENU screen", 1, calls.get())
    }
}
