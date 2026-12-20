package com.assistant

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * RuntimePulseEngine — Phase 1 measurement-only tests (2026-12-09).
 *
 * The engine is pure Kotlin decision math + primitive state; the only
 * Android touch is the log sink, which tests replace with a recorder
 * (no RuntimeLogger / android.util.Log under test). Every test pins a
 * behaviour the on-device Phase 1 logs depend on: the five regimes,
 * hysteresis ON/OFF bands, the min-sample guard, stale decay, the
 * 64-slot ring wrap-around, negative/out-of-order nanos guards, and
 * the allocation-free p50/p95 histogram math.
 */
class RuntimePulseEngineTest {

    private val logged = mutableListOf<String>()

    @Before fun setUp() {
        RuntimePulseEngine.resetForTests()
        logged.clear()
        RuntimePulseEngine.logSink = { message, _ -> logged.add(message) }
    }

    private fun t(ms: Long): Long = ms * 1_000_000L

    // Feed one full gesture: capture -> vision -> assemble -> submit ->
    // dispatch -> confirmed effect, with the given leg durations.
    private fun gesture(
        idHash: Int,
        queueMs: Long = 5,
        visionMs: Long = 30,
        decideMs: Long = 10,
        dispatchMs: Long = 5,
        effectMs: Long = 100,
        baseMs: Long = 1_000_000
    ) {
        val t0 = t(baseMs)
        val t1 = t0 + t(queueMs)
        val t2 = t1 + t(visionMs)
        val t3 = t2 + t(decideMs)
        val t4 = t3 + t(dispatchMs)
        val t5 = t4 + t(effectMs)
        RuntimePulseEngine.recordVision(t0, t1, t2)
        RuntimePulseEngine.recordSubmit(idHash, t0, t3)
        RuntimePulseEngine.recordDispatch(idHash, t4)
        RuntimePulseEngine.recordEffectConfirmed(t4, t5, 1L, 2L)
    }

    @Test fun nominalWhenEverythingFast() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 100) }
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
        assertTrue(RuntimePulseEngine.effectEmaMs in 90f..110f)
        assertTrue(RuntimePulseEngine.localE2eEmaMs < 90f)
        assertEquals(1f, RuntimePulseEngine.confirmRatio(), 0.001f)
    }

    @Test fun serverCongestedWhenEffectSlowButLocalFast() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 250) }
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        assertTrue(RuntimePulseEngine.congestionFactor > 0f)
        assertTrue(RuntimePulseEngine.congestionFactor <= 1f)
    }

    @Test fun localCpuVisionWhenVisionSlow() {
        repeat(6) { gesture(idHash = it + 1, visionMs = 90, effectMs = 100) }
        assertEquals(BottleneckRegime.LOCAL_CPU_VISION, RuntimePulseEngine.regime)
    }

    @Test fun localMemoryOnCriticalTrim() {
        RuntimePulseEngine.onMemoryTrim(15) // TRIM_MEMORY_RUNNING_CRITICAL
        assertEquals(BottleneckRegime.LOCAL_MEMORY, RuntimePulseEngine.regime)
        assertTrue(RuntimePulseEngine.snapshot().shedNonGameplay)
        RuntimePulseEngine.onMemoryTrim(5) // RUNNING_MODERATE -> back to normal
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    @Test fun combinedWhenBothSlow() {
        RuntimePulseEngine.onMemoryTrim(15)
        repeat(6) { gesture(idHash = it + 1, effectMs = 250) }
        assertEquals(BottleneckRegime.COMBINED, RuntimePulseEngine.regime)
    }

    @Test fun minSampleGateBlocksCongestionBeforeFourEffects() {
        repeat(3) { gesture(idHash = it + 1, effectMs = 400) }
        // 3 samples at 400 ms: min-sample gate holds NOMINAL.
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
        gesture(idHash = 99, effectMs = 400)
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
    }

    @Test fun expiredStreakForcesCongestionFloor() {
        // 3 consecutive expired effects while local is fast.
        repeat(3) { RuntimePulseEngine.recordEffectExpired(t(1_000_000L + it)) }
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        assertTrue(RuntimePulseEngine.congestionFactor >= 0.5f)
    }

    @Test fun hysteresisHoldsCongestionUntilOffBand() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 250) }
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        // One 150 ms effect: below ON (180) but above OFF (130) — holds.
        gesture(idHash = 77, effectMs = 150)
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        // 100 ms effects: EWMA (alpha 0.15) needs ~8 samples to decay
        // from ~235 ms below OFF (130) — exits only then.
        repeat(10) { gesture(idHash = 100 + it, effectMs = 100) }
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    @Test fun staleDecayClearsLatchedCongestionAfterTenSeconds() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 250, baseMs = 1_000_000) }
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        // Next frame 11 s after the last effect: decay clears the latch.
        RuntimePulseEngine.recordVision(t(1_011_000), t(1_011_005), t(1_011_035))
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    @Test fun ringWrapsAroundAfterSixtyFourSubmits() {
        // 70 submits, then dispatch the LAST one: the ring must still
        // find it after wrapping past slot 64.
        val base = 1_000_000L
        for (i in 0 until 70) {
            RuntimePulseEngine.recordSubmit(1000 + i, t(base + i), t(base + i) + t(10))
        }
        RuntimePulseEngine.recordDispatch(1069, t(base + 69) + t(15))
        assertTrue(RuntimePulseEngine.dispatchEmaMs > 0f)
        // The oldest slots were overwritten; dispatching a stale hash
        // is a no-op, not a crash.
        RuntimePulseEngine.recordDispatch(1000, t(base + 69) + t(20))
    }

    @Test fun negativeAndOutOfOrderNanosAreIgnored() {
        RuntimePulseEngine.recordVision(t(100), t(90), t(80)) // backwards
        RuntimePulseEngine.recordSubmit(1, t(100), t(50)) // submit before capture
        RuntimePulseEngine.recordDispatch(1, -5L)
        RuntimePulseEngine.recordEffectConfirmed(t(100), t(50), 1L, 2L)
        assertEquals(0f, RuntimePulseEngine.queueEmaMs)
        assertEquals(0f, RuntimePulseEngine.visionEmaMs)
        assertEquals(0f, RuntimePulseEngine.effectEmaMs)
        assertEquals(0L, RuntimePulseEngine.effectSamples)
    }

    @Test fun histogramP50P95Math() {
        // 10 E2E samples: eight at 35 ms (10 ms submit + 25 ms dispatch
        // leg), two at 210 ms. p50 lands in the <=40 bucket; p95 (9th of
        // 10) lands in the <=250 bucket.
        for (i in 0 until 10) {
            val e2e = if (i < 8) 25L else 200L
            val t0 = t(1_000_000L + i * 1000)
            RuntimePulseEngine.recordSubmit(2000 + i, t0, t0 + t(10))
            RuntimePulseEngine.recordDispatch(2000 + i, t0 + t(10 + e2e))
        }
        assertEquals(40L, RuntimePulseEngine.e2eP50Ms())
        assertEquals(250L, RuntimePulseEngine.e2eP95Ms())
    }

    @Test fun emptyHistogramReturnsZero() {
        assertEquals(0L, RuntimePulseEngine.e2eP50Ms())
        assertEquals(0L, RuntimePulseEngine.e2eP95Ms())
    }

    @Test fun recordAssembleCountsSaturation() {
        RuntimePulseEngine.recordAssemble(t(1000), t(1010), 100f)
        RuntimePulseEngine.recordAssemble(t(2000), t(2010), 50f)
        assertEquals(2L, RuntimePulseEngine.assembleCount)
        assertEquals(1L, RuntimePulseEngine.saturatedAssembleCount)
    }

    @Test fun skipCountersIncrement() {
        RuntimePulseEngine.recordBusySkip()
        RuntimePulseEngine.recordBusySkip()
        RuntimePulseEngine.recordStaleSkip()
        assertEquals(2L, RuntimePulseEngine.busySkipCount)
        assertEquals(1L, RuntimePulseEngine.staleSkipCount)
    }

    @Test fun snapshotIsDataModelOnlyWithBoundedValues() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 400) }
        val snap = RuntimePulseEngine.snapshot()
        assertTrue(snap.forwardLeadMs in 0L..180L)
        assertTrue(snap.localDispatchMs in 0L..250L)
        assertTrue(snap.congestionFactor in 0f..1f)
        assertFalse(snap.shedNonGameplay) // SERVER_CONGESTED never sheds gameplay
    }

    @Test fun pulseLogAtMostEveryThirtySeconds() {
        gesture(idHash = 1, baseMs = 1_000_000)
        gesture(idHash = 2, baseMs = 1_000_001)
        // <30 s elapsed: no PULSE_LATENCY line yet.
        assertTrue(logged.none { it.startsWith("PULSE_LATENCY") })
        // A frame 31 s later: exactly one summary line appears.
        RuntimePulseEngine.recordVision(t(1_031_000), t(1_031_005), t(1_031_035))
        assertEquals(1, logged.count { it.startsWith("PULSE_LATENCY") })
    }

    @Test fun regimeTransitionLogsOnce() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 250) }
        assertEquals(1, logged.count { it.startsWith("PULSE_REGIME") })
        assertTrue(logged.any { it.contains("NOMINAL -> SERVER_CONGESTED") })
    }

    @Test fun thermalSevereDoesNotChangeRegimeAlone() {
        RuntimePulseEngine.onThermalStatus(3) // SEVERE
        assertEquals(3, RuntimePulseEngine.thermalStatus)
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    // PULSE-FIX P0-1: UI_HIDDEN (20) and the background levels (40/60/80)
    // are NOT memory pressure — they must not move the tier or regime.
    @Test fun uiHiddenTrimIsIgnored() {
        for (level in intArrayOf(20, 40, 60, 80)) {
            RuntimePulseEngine.onMemoryTrim(level)
            assertEquals(RuntimePulseEngine.MEMORY_NORMAL, RuntimePulseEngine.memoryTier)
            assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
        }
        assertTrue(logged.none { it.startsWith("PULSE_REGIME") })
    }

    // PULSE-FIX P0-1: RUNNING_MODERATE (5) after CRITICAL (15) restores
    // the NORMAL tier (and the regime), so the latch can never stick.
    @Test fun moderateTrimUnlatchesCriticalTier() {
        RuntimePulseEngine.onMemoryTrim(15) // RUNNING_CRITICAL
        assertEquals(RuntimePulseEngine.MEMORY_CRITICAL, RuntimePulseEngine.memoryTier)
        assertEquals(BottleneckRegime.LOCAL_MEMORY, RuntimePulseEngine.regime)
        RuntimePulseEngine.onMemoryTrim(5) // RUNNING_MODERATE
        assertEquals(RuntimePulseEngine.MEMORY_NORMAL, RuntimePulseEngine.memoryTier)
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    // PULSE-FIX P0-2: after 10 s idle the stale measurements themselves
    // reset, and the next dispatch does NOT re-latch congestion from
    // the old effectEmaMs/samples.
    @Test fun staleDecayResetsMeasurementsAndDoesNotRelatch() {
        repeat(6) { gesture(idHash = it + 1, effectMs = 250, baseMs = 1_000_000) }
        assertEquals(BottleneckRegime.SERVER_CONGESTED, RuntimePulseEngine.regime)
        RuntimePulseEngine.recordVision(t(1_011_000), t(1_011_005), t(1_011_035))
        assertEquals(0f, RuntimePulseEngine.effectEmaMs)
        assertEquals(0f, RuntimePulseEngine.congestionFactor)
        assertEquals(0L, RuntimePulseEngine.effectSamples)
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
        // One fresh slow effect after the decay: 1 sample < 4, no re-latch.
        gesture(idHash = 99, effectMs = 250, baseMs = 1_011_100)
        assertEquals(1L, RuntimePulseEngine.effectSamples)
        assertEquals(BottleneckRegime.NOMINAL, RuntimePulseEngine.regime)
    }

    // PULSE-FIX P1-3: slow vision alone enters LOCAL_CPU_VISION, with
    // no gesture dispatched at all.
    @Test fun slowVisionEntersLocalCpuVisionWithoutDispatch() {
        for (i in 0 until 3) {
            val t0 = t(1_000_000L + i * 1000)
            RuntimePulseEngine.recordVision(t0, t0 + t(5), t0 + t(95))
        }
        assertTrue(RuntimePulseEngine.visionEmaMs >= 75f)
        assertEquals(BottleneckRegime.LOCAL_CPU_VISION, RuntimePulseEngine.regime)
    }

    // PULSE-FIX P1-4: a submit with unknown capture (0L) must not move
    // decideEmaMs, but its dispatch leg still records.
    @Test fun submitWithUnknownCaptureDoesNotMoveDecideEma() {
        RuntimePulseEngine.recordVision(t(1_000_000), t(1_000_005), t(1_000_035))
        RuntimePulseEngine.recordSubmit(1, 0L, t(1_004_035)) // 4 s later, no frame
        assertEquals(0f, RuntimePulseEngine.decideEmaMs)
        RuntimePulseEngine.recordDispatch(1, t(1_004_040))
        assertTrue(RuntimePulseEngine.dispatchEmaMs > 0f)
    }
}
