package com.assistant.calibration

import com.assistant.execution.OutcomePolicy
import com.assistant.runtime.ActionClass
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CausalCalibrationPlaneTest {

    @Before
    fun setUp() {
        CausalCalibrationPlane.reset()
    }

    @After
    fun tearDown() {
        CausalCalibrationPlane.reset()
    }

    @Test
    fun outcomePolicyConfirmsThroughTacklePressureAndSwitchWithoutFalsePenalty() {
        val p = OutcomePolicy()
        // THROUGH: confirms on release into open space (!hasBall) or teammate transfer.
        p.dispatched("thr-space", ActionClass.THROUGH, ownerId = 1, hasBall = true, now = 1L)
        assertEquals(listOf("thr-space" to true), p.observe(ownerId = null, hasBall = false, fresh = true, now = 60_000_001L))
        assertEquals(1f, p.confidenceFactor(ActionClass.THROUGH), 0.001f)

        p.dispatched("thr-mate", ActionClass.THROUGH, ownerId = 1, hasBall = true, now = 100_000_000L)
        assertEquals(listOf("thr-mate" to true), p.observe(ownerId = 3, hasBall = true, fresh = true, now = 160_000_000L))
        assertEquals(1f, p.confidenceFactor(ActionClass.THROUGH), 0.001f)

        // TACKLE & PRESSURE_CALL: confirm when possession is won back.
        p.dispatched("tkl", ActionClass.TACKLE, ownerId = 9, hasBall = false, now = 1L)
        assertEquals(listOf("tkl" to true), p.observe(ownerId = 2, hasBall = true, fresh = true, now = 70_000_001L))
        assertEquals(1f, p.confidenceFactor(ActionClass.TACKLE), 0.001f)

        p.dispatched("prs", ActionClass.PRESSURE_CALL, ownerId = 9, hasBall = false, now = 1L)
        assertEquals(listOf("prs" to true), p.observe(ownerId = 2, hasBall = true, fresh = true, now = 70_000_001L))
        assertEquals(1f, p.confidenceFactor(ActionClass.PRESSURE_CALL), 0.001f)

        // SWITCH: stays pending while cursor unchanged, confirms on cursorId transition.
        p.dispatched("sw", ActionClass.SWITCH, ownerId = 9, hasBall = false, now = 1L, cursorId = 10)
        assertTrue(p.observe(ownerId = 9, hasBall = false, fresh = true, now = 50_000_001L, cursorId = 10).isEmpty())
        assertEquals(listOf("sw" to true), p.observe(ownerId = 9, hasBall = false, fresh = true, now = 80_000_001L, cursorId = 14))
        assertEquals(1f, p.confidenceFactor(ActionClass.SWITCH), 0.001f)
    }

    @Test
    fun outcomePolicyNoteCausalEvidencePreventsFalseTimeoutPenalty() {
        val p = OutcomePolicy()
        p.dispatched("def-close", ActionClass.DEFEND, ownerId = 9, hasBall = false, now = 1L)
        p.noteCausalEvidence("def-close")
        val resolved = p.observe(ownerId = 9, hasBall = false, fresh = true, now = 900_000_001L)
        assertEquals(listOf("def-close" to false), resolved)
        // Because causal evidence was confirmed (e.g. defender closed gap), reliability must not drop.
        assertEquals(1f, p.confidenceFactor(ActionClass.DEFEND), 0.001f)
    }

    @Test
    fun outcomePolicyDropAmbiguousAppliesZeroRewardAndZeroPenalty() {
        val p = OutcomePolicy()
        p.dispatched("pass-amb", ActionClass.PASS, ownerId = 1, hasBall = true, now = 1L)
        p.dropAmbiguous("pass-amb")
        assertTrue(p.observe(ownerId = 1, hasBall = true, fresh = true, now = 900_000_001L).isEmpty())
        assertEquals(1f, p.confidenceFactor(ActionClass.PASS), 0.001f)
    }

    @Test
    fun userAssistedAndUntrustedSamplesNeverMutateCalibrationParameters() {
        CausalCalibrationPlane.recordOutcome(
            actionId = "u1",
            actionClass = ActionClass.PASS,
            engine = "Passing",
            preFrameId = 10L,
            postFrameId = 12L,
            perceptionConfidence = 0.85f,
            dispatchLatencyMs = 12f,
            timeToEffectMs = -1f,
            attribution = CausalAttribution.USER_ASSISTED,
            causeReason = "user-slot-held"
        )
        CausalCalibrationPlane.recordOutcome(
            actionId = "t1",
            actionClass = ActionClass.MOVE,
            engine = "Agility",
            preFrameId = 13L,
            postFrameId = 18L,
            perceptionConfidence = 0.70f,
            dispatchLatencyMs = 10f,
            timeToEffectMs = -1f,
            attribution = CausalAttribution.UNTRUSTED_DROPPED,
            causeReason = "untrusted-age-out"
        )
        assertEquals(0L, CausalCalibrationPlane.totalAutonomousSamples())
        assertEquals(1.0f, CausalCalibrationPlane.confidenceScale(ActionClass.PASS), 0.0001f)
        assertEquals(1.0f, CausalCalibrationPlane.confidenceScale(ActionClass.MOVE), 0.0001f)
        assertEquals(0L, CausalCalibrationPlane.durationOffsetMs(ActionClass.MOVE))
        assertEquals(1L, CausalCalibrationPlane.snapshotFor(ActionClass.PASS).userAssisted)
        assertEquals(1L, CausalCalibrationPlane.snapshotFor(ActionClass.MOVE).untrustedDropped)
    }

    @Test
    fun boundedCalibrationAdaptationAndRollbackWorkCleanly() {
        // Discrete taps MUST NEVER receive non-zero duration offsets even after repeated failures.
        repeat(12) { i ->
            CausalCalibrationPlane.recordOutcome(
                actionId = "pf$i",
                actionClass = ActionClass.PASS,
                engine = "Passing",
                preFrameId = i.toLong(),
                postFrameId = i.toLong() + 2L,
                perceptionConfidence = 0.85f,
                dispatchLatencyMs = 14f,
                timeToEffectMs = -1f,
                attribution = CausalAttribution.AUTONOMOUS_FAILED,
                causeReason = "no-ball-release"
            )
        }
        val passScale = CausalCalibrationPlane.confidenceScale(ActionClass.PASS)
        assertTrue("PASS confidence scale must pull down on failures: $passScale", passScale < 1.0f)
        assertTrue("PASS confidence scale must respect floor: $passScale", passScale >= CausalCalibrationPlane.CONFIDENCE_SCALE_MIN)
        assertEquals("Discrete PASS must keep 0ms duration offset", 0L, CausalCalibrationPlane.durationOffsetMs(ActionClass.PASS))

        // Non-discrete MOVE no-response failures gently stretch hold within [+0, +10] ms.
        repeat(10) { i ->
            CausalCalibrationPlane.recordOutcome(
                actionId = "mf$i",
                actionClass = ActionClass.MOVE,
                engine = "Agility",
                preFrameId = 100L + i,
                postFrameId = 102L + i,
                perceptionConfidence = 0.80f,
                dispatchLatencyMs = 11f,
                timeToEffectMs = -1f,
                attribution = CausalAttribution.AUTONOMOUS_FAILED,
                causeReason = "no-carrier-move"
            )
        }
        val beforeRollbackScale = CausalCalibrationPlane.confidenceScale(ActionClass.MOVE)
        val beforeRollbackDur = CausalCalibrationPlane.durationOffsetMs(ActionClass.MOVE)
        assertEquals("MOVE duration offset must cap at +10ms", 10L, beforeRollbackDur)

        // One more confirmed fast sample changes parameters and can be cleanly rolled back.
        val rec = CausalCalibrationPlane.recordOutcome(
            actionId = "mok",
            actionClass = ActionClass.MOVE,
            engine = "Agility",
            preFrameId = 200L,
            postFrameId = 202L,
            perceptionConfidence = 0.80f,
            dispatchLatencyMs = 9f,
            timeToEffectMs = 65f,
            attribution = CausalAttribution.AUTONOMOUS_CONFIRMED,
            causeReason = "carrier-moved-aligned"
        )
        assertEquals(beforeRollbackScale, rec.preConfidenceScale, 0.0001f)
        assertEquals(beforeRollbackDur.toFloat(), rec.preDurationOffsetMs, 0.0001f)
        assertTrue("Fast confirmation should relax stretch toward 0", rec.postDurationOffsetMs < rec.preDurationOffsetMs)

        assertTrue(CausalCalibrationPlane.rollbackClass(ActionClass.MOVE))
        assertEquals(beforeRollbackScale, CausalCalibrationPlane.confidenceScale(ActionClass.MOVE), 0.0001f)
        assertEquals(beforeRollbackDur, CausalCalibrationPlane.durationOffsetMs(ActionClass.MOVE))
        assertFalse("Second rollback without new update returns false", CausalCalibrationPlane.rollbackClass(ActionClass.MOVE))
    }

    @Test
    fun calibratedConfidencePassesThroughBeforeSamplesAndBlendsEmpiricallyAfter() {
        assertEquals(0.84f, CausalCalibrationPlane.calibratedConfidence(0.84f), 0.0001f)
        assertEquals(1.0f, CausalCalibrationPlane.calibrationStability(), 0.0001f)

        repeat(15) { i ->
            CausalCalibrationPlane.recordOutcome(
                actionId = "f$i",
                actionClass = ActionClass.SHOT,
                engine = "Shot",
                preFrameId = i.toLong(),
                postFrameId = i.toLong() + 2L,
                perceptionConfidence = 0.90f,
                dispatchLatencyMs = 10f,
                timeToEffectMs = -1f,
                attribution = CausalAttribution.AUTONOMOUS_FAILED,
                causeReason = "no-ball-release"
            )
        }
        val calibrated = CausalCalibrationPlane.calibratedConfidence(0.90f)
        assertTrue("Repeated failures at 0.90 perception must pull calibratedConfidence down: $calibrated", calibrated < 0.70f)
        assertTrue("Calibration error must reflect perception-vs-outcome gap", CausalCalibrationPlane.globalCalibrationError() > 0.5f)
        assertTrue("Calibration stability must decrease when calibration error rises", CausalCalibrationPlane.calibrationStability() < 0.5f)
    }

    @Test
    fun ringBufferCapsAtCapacityAndPreservesChronologicalOrder() {
        repeat(80) { i ->
            CausalCalibrationPlane.recordOutcome(
                actionId = "act-$i",
                actionClass = ActionClass.PASS,
                engine = "Passing",
                preFrameId = i.toLong(),
                postFrameId = i.toLong() + 1L,
                perceptionConfidence = 0.8f,
                dispatchLatencyMs = 8f,
                timeToEffectMs = 55f,
                attribution = CausalAttribution.AUTONOMOUS_CONFIRMED,
                causeReason = "possession-or-owner-change",
                arrivalConfirmed = true
            )
        }
        val records = CausalCalibrationPlane.recentRecords()
        assertEquals(CausalCalibrationPlane.RING_CAPACITY, records.size)
        assertEquals("act-16", records.first().actionId)
        assertEquals("act-79", records.last().actionId)
        assertEquals(80L, CausalCalibrationPlane.snapshotFor(ActionClass.PASS).arrivalConfirmed)
    }
}
