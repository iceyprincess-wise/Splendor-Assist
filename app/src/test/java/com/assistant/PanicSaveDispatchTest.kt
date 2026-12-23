package com.assistant

import com.assistant.runtime.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Fix 3 (2026-12-06) — PanicSave dispatch routing.
 *
 * Fault reproduced from the v347 HyperOS 3 vs 4 round: PanicSave
 * contributed saturated (authority 1.0) on 168 + 305 frames (hos3-1 /
 * hos4-2) yet dispatched 0 times in 15,128 [Dispatch] lines.
 * Root cause: PanicSave / KeeperBias / ThreatPriority all saturate at
 * authority 1.0 on the same ThreatDecision (authority is priority/150,
 * fluid 1.0 off-ball) with the same frame confidence and all credits
 * 1.0 live, so the arbitration score is decided only by per-class
 * reliability — and any exact tie breaks by registration order
 * (ThreatPriority 136, KeeperBias 138, PanicSave 139), against
 * PanicSave. Pre-fix, arbitrate() returned ThreatPriority (or
 * KeeperBias) for every fixture below; post-fix it returns PanicSave.
 *
 * The carve-out is off-ball only (panic saves happen off-ball) and
 * fires only on a saturated KEEPER (authority >= 1.0); non-panic
 * frames are unchanged (see noCarveOutBelowPanic).
 */
class PanicSaveDispatchTest {

    private fun frame() = RuntimeFrame(
        frameId = 1, timestampMs = 1, hasBall = false, ballX = 100f, ballY = 50f,
        ballVelocityX = 6f, ballVelocityY = 0f, playerCount = 2, opponentCount = 1,
        laneCount = 0, viableLaneCount = 0, passTargetX = 0f, passTargetY = 0f,
        bestLaneConfidence = 0f, defenderDensity = 0.5f, zones = ZoneDistribution(),
        confidence = 0.9f, enabled = true, panic = false,
        entities = listOf(
            RuntimeEntity(id = 1, x = 110f, y = 50f, velocityX = 0f, velocityY = 0f, confidence = 0.9f, teammate = true),
            RuntimeEntity(id = 2, x = 100f, y = 50f, velocityX = 1f, velocityY = 0f, confidence = 0.9f, teammate = false)),
        ownerId = 2, defenderId = 1, attackDirection = 1, captureWidth = 640f, captureHeight = 288f)

    // Live v347 values: same authority (1.0), same confidence (0.9),
    // durations as shipped (PanicSave 26 ms, KeeperBias 28 ms,
    // ThreatPriority 30 ms), registration order (ThreatPriority first).
    private fun panicSave(conf: Float = 0.9f, auth: Float = 1.0f) =
        EngineContribution("PanicSave", ActionClass.KEEPER, 100f, 50f, auth, conf, 26L)
    private fun keeperBias(conf: Float = 0.9f, auth: Float = 1.0f) =
        EngineContribution("KeeperBias", ActionClass.KEEPER, 100f, 55f, auth, conf, 28L)
    private fun threatPriority(conf: Float = 0.9f, auth: Float = 1.0f) =
        EngineContribution("ThreatPriority", ActionClass.DEFEND, 100f, 50f, auth, conf, 30L)

    @Test fun saturatedPanicBeatsTiedRivals() {
        val best = ConAIEngine.arbitrate(
            frame(), listOf(threatPriority(), keeperBias(), panicSave()), false)
        assertNotNull(best)
        assertEquals("PanicSave", best!!.engine)
        assertEquals(ActionClass.KEEPER, best.actionClass)
    }

    @Test fun saturatedPanicBeatsHigherScoringDefend() {
        // DEFEND out-scores the KEEPER outright (higher confidence, so a
        // higher weight*authority) — the carve-out must still return the
        // saturated KEEPER: a save in progress outranks a press.
        val best = ConAIEngine.arbitrate(
            frame(), listOf(threatPriority(conf = 0.95f), panicSave(conf = 0.5f)), false)
        assertNotNull(best)
        assertEquals("PanicSave", best!!.engine)
    }

    @Test fun noCarveOutBelowPanic() {
        // No KEEPER is saturated (authority 0.5): plain score wins, so
        // the higher-scoring DEFEND must win — non-panic frames unchanged.
        val best = ConAIEngine.arbitrate(
            frame(),
            listOf(
                threatPriority(conf = 0.9f, auth = 0.8f),
                keeperBias(conf = 0.9f, auth = 0.5f),
                panicSave(conf = 0.9f, auth = 0.5f)
            ),
            false)
        assertNotNull(best)
        assertEquals("ThreatPriority", best!!.engine)
    }
}
