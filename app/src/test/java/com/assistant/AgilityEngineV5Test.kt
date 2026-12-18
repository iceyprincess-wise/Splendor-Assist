package com.assistant

import com.assistant.execution.AimMotion
import com.assistant.execution.DispatchBounds
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlin.math.hypot

/**
 * V5 fail-first regression & harmony test suite for AgilityContributor.
 *
 * Covers:
 * 1. Capture-calibrated 640x288 geometry & 30 fps lead time constants.
 * 2. Two-tier EVADE / MOVE ConAI arbitration lead over blind EvadeContributor
 *    and clean harmony with open SHOT/PASS and MagneticFeet first-touch traps.
 * 3. Carrier-relative targetEntityId == carrierId preventing AimMotion carrier-velocity
 *    corruption at CentralExecutionBus.consume().
 * 4. Real turnAssist analog stick deflection (no longer saturated above stickCeiling)
 *    plus 30 fps tick-aligned burst (28..38 ms) and shield (40..66 ms) durations.
 * 5. User-intent alignment (dot >= 0 avoids RDL idle-intent-opposed drops) and
 *    touchline-safe vector redirection (avoids RDL chooseNull < 2 px drops).
 * 6. Reset isolation and non-silent CANNOT_ACT diagnostic logging.
 */
class AgilityEngineV5Test {

    private val logs = mutableListOf<Pair<String, String>>()
    private var savedCapW = 0
    private var savedCapH = 0
    private var savedSrcW = 0
    private var savedSrcH = 0
    private var savedMaxDrag: Float? = null

    @Before
    fun setUp() {
        savedCapW = CameraProfile.captureWidth
        savedCapH = CameraProfile.captureHeight
        savedSrcW = CameraProfile.sourceWidth
        savedSrcH = CameraProfile.sourceHeight
        savedMaxDrag = DispatchBounds.maxDragPx
        CameraProfile.setCaptureScale(640, 288, 1600, 720)
        DispatchBounds.setMaxDrag(null)
        logs.clear()
        AgilityContributor.reset()
        AgilityContributor.logSink = { msg, tag -> logs.add(tag to msg) }
    }

    @After
    fun tearDown() {
        AgilityContributor.reset()
        AgilityContributor.logSink = { msg, tag ->
            try { com.assistant.diagnostic.RuntimeLogger.log(msg, tag) } catch (_: Throwable) { }
        }
        CameraProfile.setCaptureScale(savedCapW, savedCapH, savedSrcW, savedSrcH)
        DispatchBounds.setMaxDrag(savedMaxDrag)
    }

    private fun testFrame(
        carrierX: Float = 320f,
        carrierY: Float = 144f,
        carrierVx: Float = 140f,
        carrierVy: Float = 0f,
        oppX: Float = 350f,
        oppY: Float = 144f,
        oppVx: Float = -120f,
        oppVy: Float = 0f,
        defenderDensity: Float = 0.50f,
        userIntentDirection: UserIntentDirection? = null
    ): RuntimeFrame = RuntimeFrame(
        frameId = 42L,
        timestampMs = 10_000L,
        hasBall = true,
        ballX = carrierX,
        ballY = carrierY,
        playerCount = 10,
        opponentCount = 5,
        laneCount = 1,
        viableLaneCount = 1,
        passTargetX = 420f,
        passTargetY = 144f,
        bestLaneConfidence = 0.45f,
        defenderDensity = defenderDensity,
        zones = ZoneDistribution(),
        confidence = 0.90f,
        enabled = true,
        panic = false,
        entities = listOf(
            RuntimeEntity(
                id = 1, x = carrierX, y = carrierY, velocityX = 4f, velocityY = 0f,
                confidence = 0.90f, teammate = true,
                velocityXPerSecond = carrierVx, velocityYPerSecond = carrierVy, isControlled = true
            ),
            RuntimeEntity(
                id = 2, x = oppX, y = oppY, velocityX = -4f, velocityY = 0f,
                confidence = 0.90f, teammate = false,
                velocityXPerSecond = oppVx, velocityYPerSecond = oppVy
            )
        ),
        ownerId = 1,
        captureWidth = 640f,
        captureHeight = 288f,
        capturedAtNanos = System.nanoTime() - 15_000_000L,
        predictedAtNanos = System.nanoTime(),
        userIntentDirection = userIntentDirection
    )

    private fun nativeOut(
        stabilityBoost: Float = 13.5f,
        controlRetention: Float = 0.88f,
        turnAssist: Float = 0.40f,
        shieldAngle: Float = 180f,
        shieldDuration: Float = 90f,
        shieldActive: Float = 1.0f,
        escapeAngle: Float = 85f,
        burstIntensity: Float = 0.50f,
        threatLevel: Float = 0.65f,
        predictedDist: Float = 18f
    ): FloatArray = floatArrayOf(
        stabilityBoost, controlRetention, turnAssist, shieldAngle,
        shieldDuration, shieldActive, escapeAngle, burstIntensity,
        threatLevel, predictedDist
    )

    @Test
    fun constantsAreCalibratedToLive640x288CaptureAnd30FpsLead() {
        // Old V4 constants (NEAR=100, PROX=220, LEAD=0.18) spanned 351 px (>288 px screen height)
        // and double-predicted 180 ms on top of FrameAssembler's 50..100 ms horizon.
        assertTrue("NEAR_UNITS must fit 640x288 pitch scale (<=60), got ${AgilityContributor.NEAR_UNITS}",
            AgilityContributor.NEAR_UNITS <= 60f)
        assertTrue("PROX_UNITS must fit 640x288 pitch scale (<=130), got ${AgilityContributor.PROX_UNITS}",
            AgilityContributor.PROX_UNITS <= 130f)
        assertTrue("LEAD_TIME_SEC must be calibrated to ~3 frames @ 30 fps (<=0.12s), got ${AgilityContributor.LEAD_TIME_SEC}",
            AgilityContributor.LEAD_TIME_SEC in 0.06f..0.12f)
        val sprintCeil = AgilityContributor.sprintVelocityCeiling(640f, 288f)
        assertTrue("Sprint ceiling should sit near measured 200..300 px/s, got $sprintCeil",
            sprintCeil in 200f..300f)
    }

    @Test
    fun threatAndBurstEmitEvadeAndBeatBlindEvadeContributorInConAi() {
        val frame = testFrame()
        val obs = observeAgility(frame)!!
        val evadeBlind = EvadeContributor.contribute(frame)!!

        // Under active threat (0.65), Agility must emit ActionClass.EVADE and beat blind EvadeContributor.
        val shieldContrib = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(threatLevel = 0.65f, burstIntensity = 0.55f), nativeReady = true
        )!!
        assertEquals("Threat shield must emit EVADE to enter ConAI tactical pool & unlock 90 deg urgent slew",
            ActionClass.EVADE, shieldContrib.actionClass)
        assertEquals(0, RuntimeDecisionLoop.requiredControlSlot(shieldContrib))

        val winner = ConAIEngine.arbitrate(frame, listOf(evadeBlind, shieldContrib), netHold = false)
        assertNotNull(winner)
        assertEquals("Agility must outrank blind EvadeContributor under real threat", "Agility", winner!!.engine)

        // Under moderate threat (0.50), a high-authority clear open SHOT still wins harmoniously.
        val moderateAgility = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(stabilityBoost = 11.5f, threatLevel = 0.50f, burstIntensity = 0.40f), nativeReady = true
        )!!
        val openShot = EngineContribution(
            engine = "TrueShot", actionClass = ActionClass.SHOT,
            targetX = 620f, targetY = 144f, authority = 0.92f, confidence = 0.92f, durationHintMs = 30L
        )
        val shotWinner = ConAIEngine.arbitrate(frame, listOf(moderateAgility, openShot), netHold = false)
        assertEquals("Clear open shot must still win under moderate press", "TrueShot", shotWinner!!.engine)

        // Under imminent closing burst (0.85 > 0.75), Agility bursts at high authority and leads.
        val burstContrib = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(threatLevel = 0.88f, burstIntensity = 0.85f), nativeReady = true
        )!!
        assertEquals(ActionClass.EVADE, burstContrib.actionClass)
        assertTrue("Burst authority must sit in lead range >= 0.85, got ${burstContrib.authority}",
            burstContrib.authority >= 0.85f)
        assertTrue("Burst duration must be crisp ~1 tick @ 30 fps (28..38 ms), got ${burstContrib.durationHintMs}",
            burstContrib.durationHintMs in 28L..38L)
    }

    @Test
    fun lowThreatAmbientShieldEmitsMoveAndYieldsToMagneticFeetTrap() {
        val frame = testFrame(oppX = 430f, oppVx = 0f, carrierVx = 20f)
        val obs = observeAgility(frame)!!
        val calmAgility = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(stabilityBoost = 8.5f, threatLevel = 0.20f, burstIntensity = 0.15f), nativeReady = true
        )!!
        assertEquals("Calm ambient shield must emit MOVE so tactical actions & MagneticFeet trap lead",
            ActionClass.MOVE, calmAgility.actionClass)

        val magneticTrap = EngineContribution(
            engine = "MagneticFeet", actionClass = ActionClass.MOVE,
            targetX = 330f, targetY = 144f, authority = 0.82f, confidence = 0.88f, durationHintMs = 16L
        )
        val winner = ConAIEngine.arbitrate(frame, listOf(calmAgility, magneticTrap), netHold = false)
        assertEquals("Hot MagneticFeet trap must beat calm low-threat Agility MOVE", "MagneticFeet", winner!!.engine)
    }

    @Test
    fun setsCarrierAsTargetEntityIdSoAimMotionPreservesDirectionWithoutVelocityDrift() {
        val frame = testFrame(carrierVx = 200f, carrierVy = 0f)
        val obs = observeAgility(frame)!!
        val contrib = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(escapeAngle = 270f, burstIntensity = 0.86f, threatLevel = 0.85f), nativeReady = true
        )!!
        assertEquals("aimEntityId must be carrierId", obs.carrierId, contrib.aimEntityId)
        assertEquals("targetEntityId must be carrierId so AimMotion relativeV == 0", obs.carrierId, contrib.targetEntityId)

        // Simulate RuntimeDecisionLoop AimMotion construction + CentralExecutionBus consume 150 ms later.
        val target = frame.entities.firstOrNull { it.id == contrib.targetEntityId }
        val origin = frame.entities.firstOrNull { it.id == contrib.aimEntityId }
        val relVx = (target?.velocityXPerSecond ?: 0f) - (origin?.velocityXPerSecond ?: 0f)
        val relVy = (target?.velocityYPerSecond ?: 0f) - (origin?.velocityYPerSecond ?: 0f)
        assertEquals(0f, relVx, 0.0001f)
        assertEquals(0f, relVy, 0.0001f)

        val motion = AimMotion(
            contrib.aimOriginX!!, contrib.aimOriginY!!, contrib.targetX, contrib.targetY,
            relVx, relVy, frame.predictedAtNanos, radius = 23f, width = 640f, height = 288f,
            forwardLatencyNanos = 100_000_000L
        )
        val end = motion.endpoint(100f, 200f, frame.predictedAtNanos + 50_000_000L)!!
        // Pure north (270 deg) must stay pure north (endX == startX = 100, endY < startY = 177).
        assertEquals(100f, end.first, 0.1f)
        assertEquals(177f, end.second, 0.1f)
    }

    @Test
    fun turnAssistModulatesRealAnalogDeflectionInsideStickCeilingAnd30FpsShieldDuration() {
        val frame = testFrame()
        val obs = observeAgility(frame)!!
        val stickCeiling = 288f * 0.08f // 23.04 px

        val lowTurn = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(turnAssist = 0.0f, shieldDuration = 45f, burstIntensity = 0.2f, threatLevel = 0.55f),
            nativeReady = true
        )!!
        val highTurn = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(turnAssist = 1.0f, shieldDuration = 120f, burstIntensity = 0.2f, threatLevel = 0.55f),
            nativeReady = true
        )!!

        val lowPush = hypot(lowTurn.targetX - lowTurn.aimOriginX!!, lowTurn.targetY - lowTurn.aimOriginY!!)
        val highPush = hypot(highTurn.targetX - highTurn.aimOriginX!!, highTurn.targetY - highTurn.aimOriginY!!)
        assertTrue("Low turnAssist push ($lowPush) must sit below stickCeiling ($stickCeiling) for fine control",
            lowPush < stickCeiling * 0.70f)
        assertTrue("High turnAssist push ($highPush) must increase visibly over low ($lowPush) while staying <= ceiling",
            highPush > lowPush + 4f && highPush <= stickCeiling)
        assertTrue("Shield duration must stay inside 30 fps 40..66 ms band and increase with native duration",
            lowTurn.durationHintMs in 40L..66L && highTurn.durationHintMs > lowTurn.durationHintMs && highTurn.durationHintMs <= 66L)
    }

    @Test
    fun alignsWithUserIntentDirectionAndAvoidsTouchlineCollapse() {
        // User pushing EAST (+1, 0), shieldAngle = 180 deg (WEST, dot = -1.0), escapeAngle = 85 deg (dot > 0).
        // Agility must pivot onto escapeAngle so RDL does not reject as idle-intent-opposed.
        val eastUser = UserIntentDirection(dirX = 1f, dirY = 0f, magnitude = 0.8f, confidence = 0.9f)
        val frameIntent = testFrame(userIntentDirection = eastUser)
        val obsIntent = observeAgility(frameIntent)!!
        val aligned = AgilityContributor.buildContributionFromNative(
            frameIntent, obsIntent,
            nativeOut(shieldAngle = 180f, escapeAngle = 85f, burstIntensity = 0.30f, threatLevel = 0.60f),
            nativeReady = true
        )!!
        val dx = aligned.targetX - aligned.aimOriginX!!
        val dy = aligned.targetY - aligned.aimOriginY!!
        val len = hypot(dx, dy)
        val dot = (dx / len) * eastUser.dirX + (dy / len) * eastUser.dirY
        assertTrue("Agility vector must not oppose userIntentDirection (dot=$dot >= 0)", dot >= 0f)

        // Touchline test: carrier pinned on left touchline (x=1, y=144) with shieldAngle=180 (pointing off-pitch).
        // Must redirect along touchline instead of collapsing distance to 1 px (RDL chooseNull drops < 2 px).
        val edgeFrame = testFrame(carrierX = 1f, carrierY = 144f, oppX = 25f, oppY = 144f)
        val edgeObs = observeAgility(edgeFrame)!!
        val edgeContrib = AgilityContributor.buildContributionFromNative(
            edgeFrame, edgeObs,
            nativeOut(shieldAngle = 180f, escapeAngle = 95f, burstIntensity = 0.30f, threatLevel = 0.60f),
            nativeReady = true
        )!!
        val edgeDist = hypot(edgeContrib.targetX - edgeContrib.aimOriginX!!, edgeContrib.targetY - edgeContrib.aimOriginY!!)
        assertTrue("Touchline target must stay >= 8 px from origin (never chooseNull), got $edgeDist", edgeDist >= 8f)
        assertTrue(edgeContrib.targetX in 0f..640f && edgeContrib.targetY in 0f..288f)
    }

    @Test
    fun logsNonSilentDiagnosticsWhenCannotActAndResetClearsLatchState() {
        val frame = testFrame()
        val obs = observeAgility(frame)!!

        // 1. Native unavailable must log explicit CANNOT_ACT reason (never fail silently).
        assertNull(AgilityContributor.buildContributionFromNative(frame, obs, FloatArray(10), nativeReady = false))
        assertTrue("Expected CANNOT_ACT native-not-ready log, got $logs",
            logs.any { it.first == "Agility" && it.second.contains("CANNOT_ACT") && it.second.contains("native-not-ready") })

        // 2. Burst latches, then reset() clears latch so next burst logs fresh BURST exit again.
        logs.clear()
        val b1 = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(burstIntensity = 0.88f, threatLevel = 0.88f), nativeReady = true
        )
        assertNotNull(b1)
        assertTrue(logs.any { it.second.contains("Agility BURST exit") })

        logs.clear()
        AgilityContributor.reset()
        val b2 = AgilityContributor.buildContributionFromNative(
            frame, obs, nativeOut(burstIntensity = 0.88f, threatLevel = 0.88f), nativeReady = true
        )
        assertNotNull(b2)
        assertTrue("After reset(), burst latch must be cleared so a fresh burst logs again",
            logs.any { it.second.contains("Agility BURST exit") })

        // 3. Repeated shield-inactive frames with changing distances must throttle to 1 CANNOT_ACT line.
        logs.clear()
        val fFar1 = testFrame(oppX = 520f, oppVx = 0f)
        val fFar2 = testFrame(oppX = 525f, oppVx = 0f)
        assertNull(AgilityContributor.buildContributionFromNative(fFar1, observeAgility(fFar1)!!, nativeOut(shieldActive = 0f), nativeReady = true))
        assertNull(AgilityContributor.buildContributionFromNative(fFar2, observeAgility(fFar2)!!, nativeOut(shieldActive = 0f), nativeReady = true))
        val inactiveLines = logs.count { it.second.contains("CANNOT_ACT reason=shield-inactive") }
        assertEquals("Changing distance must not defeat 5s idle throttle", 1, inactiveLines)
    }
}
