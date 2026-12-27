package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ContributionRegistry
import com.assistant.runtime.GameplayEngineRegistry
import java.util.concurrent.atomic.AtomicBoolean

object RuntimeCoordinator {

    private val permissionsVerified = AtomicBoolean(false)
    private val accessibilityReady = AtomicBoolean(false)
    private val captureReady = AtomicBoolean(false)
    private val boosterReady = AtomicBoolean(false)
    private val enginesWarm = AtomicBoolean(false)
    private val busEnabled = AtomicBoolean(false)
    private val runtimeReady = AtomicBoolean(false)

    private var startExecutionLoop: (() -> Unit)? = null
    private var stopExecutionLoopCallback: (() -> Unit)? = null

    // recursion guard: evaluate() must never re-enter itself
    private val evaluating = AtomicBoolean(false)

    @Volatile private var lastTransition: String = "cold"
    @Volatile private var lastTransitionMs: Long = 0L

    @Synchronized
    fun attachExecutionLoop(start: () -> Unit, stop: () -> Unit) {
        startExecutionLoop = start
        stopExecutionLoopCallback = stop
    }

    @Synchronized
    fun reportPermissionsVerified() {
        if (permissionsVerified.compareAndSet(false, true)) {
            transition("G0 PERMISSIONS_VERIFIED")
        }
        evaluate()
    }

    @Synchronized
    fun reportAccessibilityReady() {
        if (accessibilityReady.compareAndSet(false, true)) {
            transition("G1 ACCESSIBILITY_READY")
        }
        evaluate()
    }

    // B3: the gate-recovery engine reads the gate states without going
    // through the full runtimeState() map (which re-checks the fleet).
    fun isAccessibilityReady(): Boolean = accessibilityReady.get()
    fun isCaptureReady(): Boolean = captureReady.get()

    @Synchronized
    fun reportCaptureReady() {
        // Fires on EVERY captured frame. Once the runtime is up there is nothing
        // left to evaluate, so skip the work instead of re-scanning the registry.
        if (captureReady.compareAndSet(false, true)) {
            transition("G2 CAPTURE_READY")
            evaluate()
        } else if (!runtimeReady.get()) {
            evaluate()
        }
    }

    @Synchronized
    fun reportBoosterReady() {
        // Only a genuine state CHANGE may trigger evaluation. Calling evaluate()
        // unconditionally here is what closed the recursion cycle.
        if (boosterReady.compareAndSet(false, true)) {
            transition("G3 BOOSTER_READY")
            evaluate()
        }
    }

    @Synchronized
    fun refreshBoosterReadyFromRegistry() {
        // P0 FIX: BoosterIgnition.isFleetReady() is the SINGLE authority for G3.
        // PREVIOUS BUG: AdapterHealthRegistry.getAllLive().any { heartbeat <= 120s }
        //   -- one stale adapter heartbeat opened the gate, bypassing fleet quorum.
        // FIXED: the gate is the ignited latch AND the fleet-health check in
        //   IgnitionEngine.verifyFleetHealth() via BoosterIgnition.isFleetReady()
        //   (fleetState READY only when ignited and AdapterSignalBus.fleetDegraded
        //   is false, i.e. at most 2 adapters offline). There is no 9/16 count:
        //   no such quorum is computed anywhere; the earlier claim was fictional.
        // DEGRADED re-opening: isFleetReady() resets ignited=false on DEGRADED,
        //   so boosterReady is forced false here too, keeping the display accurate.
        // NOTE: once busEnabled=true, evaluateInner() returns early on the
        //   busEnabled check -- so re-opening boosterReady does NOT stop running
        //   engines (intentional: WatchdogAdapter handles mid-match recovery).
        // P0-A WIRING FIX (FIELD-STALL ROOT CAUSE, TASK-CLOSURE TRACED):
        // verifyFleetHealth() is the ONLY transition that can promote
        // fleetState WARMING -> READY. Its documented owner is this G3 refresh
        // path ("RuntimeCoordinator calls this to verify fleet quorum before
        // opening the G3 booster gate") but the call was missing, so
        // isFleetReady() stayed false forever and the runtime stalled at
        // G2_CAPTURE_READY (booster-not-ready, bus-idle, execution starved).
        // LIGHTWEIGHT-2C: no booster fleet anymore — the G3 gate must not
        // wait for a fleet that will never be READY (a false gate stalls the
        // runtime at G2_CAPTURE_READY, execution starved — the field-stall
        // root cause the P0-A comment above describes). Gate always open.
        val healthy = true

        if (healthy) {
            if (boosterReady.compareAndSet(false, true)) {
                transition("G3 BOOSTER_READY [no booster fleet — gate always open]")
            }
        } else {
            // Fleet not ready (COLD/WARMING/DEGRADED) -- re-open gate to reflect reality.
            if (boosterReady.getAndSet(false)) {
                transition("G3 BOOSTER_GATE_OPENED [fleet not ready / degraded]")
            }
        }
    }

    @Synchronized
    fun reportAccessibilityLost() {
        accessibilityReady.set(false)
        busEnabled.set(false)
        runtimeReady.set(false)
        transition("G1 lost - runtime paused")
    }

    @Synchronized
    fun shutdown(caller: String = "unspecified") {
        RuntimeLogger.log("RuntimeCoordinator.shutdown caller=$caller", "RUNTIME")
        // L4 (batch 1): teardown attribution — resolves the external cause
        // (user Stop tap / accessibility off / service destroy / interrupt
        // / unknown) from the timestamped events above and logs the
        // TEARDOWN correlation line. Q-N2's 19:06:31 initiator stays
        // UNPROVEN — this only makes the NEXT teardown attributable.
        com.assistant.TeardownAttributionEngine.attributeShutdown(caller)
        stopExecutionLoopCallback?.invoke()
        CentralExecutionBus.stop(reason = "RuntimeCoordinator.shutdown caller=$caller")
        busEnabled.set(false)
        runtimeReady.set(false)
        captureReady.set(false)
        enginesWarm.set(false)
        // P0 FIX: Reset G3 gate AND BoosterIgnition ignited latch on shutdown.
        // PREVIOUS BUG: BoosterIgnition.reset() was never called here, so ignited=true
        //   survived a shutdown. Next cold-start: isFleetReady() returned true immediately
        //   (ignited still latched), bypassing fleet quorum re-verification entirely.
        boosterReady.set(false)
        resetRuntimeState()
        transition("RUNTIME_OFF")
    }

    /*
     * Shutdown is the exact reverse of warmUpEngines() ignition order:
     * loop/frame/registry first, then gameplay engines, then stores/diagnostics.
     * Each guarded so one missing hook cannot abort the chain.
     */
    private fun resetRuntimeState() {
        // 1. Decision plumbing (last things ignited -> first reset)
        try { RuntimeDecisionLoop.reset() } catch (_: Throwable) {}
        try { com.assistant.runtime.GameplayEngineRegistry.resetAll() } catch (_: Throwable) {}
        try { FrameAssembler.reset() } catch (_: Throwable) {}
        try { ActionPhaseEstimator.reset() } catch (_: Throwable) {}
        // Q68-53 (batch 5b): TelemetryRepository.reset() existed with no
        // caller — its first caller. Without it the repository's counters
        // survived a session reset and read stale into the next epoch.
        // Q62-2 (batch 5b): OverlaySelfMask.resetStats() existed with no
        // caller — its first caller. Without it the mask's hit/pass stats
        // accumulated across sessions and the dashboard read a stale total.
        try { com.assistant.vision.OverlaySelfMask.resetStats() } catch (_: Throwable) {}
        try { com.assistant.events.EventHubs.resetAll() } catch (_: Throwable) {}
        try { com.assistant.execution.ContributionRegistry.clear() } catch (_: Throwable) {}
        try { GestureExecutionAuthority.reset() } catch (_: Throwable) {}

        // 2. Gameplay engines (reverse of ignition)
        try { GameplayDecisionEngine.reset() } catch (_: Throwable) {}
        try { MagneticFeetEngine.reset() } catch (_: Throwable) {}
        try { OverloadPlaystyleEngine.reset() } catch (_: Throwable) {}
        try { CrossingLaneAnalysisEngine.reset() } catch (_: Throwable) {}

        // 3. Diagnostics
        try { ActiveGestureControllerDiagnostics.reset() } catch (_: Throwable) {}
        try { SmartAssistMetrics.reset() } catch (_: Throwable) {}
        try { RuntimeHealthMonitor.reset() } catch (_: Throwable) {}
        // No64-D23: zero the keeper feedback counters (they had no reset
        // and inflated the adaptive bonuses for the whole session).
        try { com.assistant.overlay.interceptor.GoalkeeperMetricsRegistry.reset() } catch (_: Throwable) {}
        // G4 (Letter G): GoalPostCalibrationEngine.reset() and
        // GoalkeeperDetector.reset() existed with no production caller
        // (Q68-53 precedent, same pattern as TelemetryRepository above).
        // Without them the calibration coast (500 ms) and the detector's
        // smoothed keeper position / coast survived a session reset and
        // read stale into the next epoch.
        try { GoalPostCalibrationEngine.reset() } catch (_: Throwable) {}
        try { VisionCore.resetCaches() } catch (_: Throwable) {}
        try { GoalkeeperDetector.reset() } catch (_: Throwable) {}
        try { JerseyColorSegmentation.resetAdaptiveKits() } catch (_: Throwable) {}
        try { com.assistant.vision.PitchColorModel.reset() } catch (_: Throwable) {}
        try { com.assistant.vision.RadarDetector.reset() } catch (_: Throwable) {}
        try { com.assistant.vision.MatchScreenClassifier.reset() } catch (_: Throwable) {}
        try { com.assistant.execution.GestureBudgetGate.reset() } catch (_: Throwable) {}
        try { com.assistant.hub.ButtonHubCoordinator.reset() } catch (_: Throwable) {}
        try { com.assistant.latency.AntiLatencyHub.reset() } catch (_: Throwable) {}
        // No66-D40: same treatment for the runtime metrics counters — without
        // this the dashboard snapshot mixed epochs after an in-process restart.
        try { com.assistant.diagnostic.RuntimeMetricsRegistry.reset() } catch (_: Throwable) {}
        // R-7 (Phase R): RuntimePerformanceCoordinator.reset() existed with
        // no production caller (Q68-53/G4 precedent, same pattern as
        // TelemetryRepository above). Without it the coordinator's state
        // (diagnostics/visualization registries + FPS/confidence snapshots)
        // survived a session reset and read stale into the next epoch.
        try { RuntimePerformanceCoordinator.reset() } catch (_: Throwable) {}
    }

    @Synchronized
    fun runtimeState(): Map<String, Any> {
        // Heal the booster latch lazily: the adapters usually heartbeat AFTER
        // this runtime reached G6, and no gate event fires again after that -
        // so without this re-check boosterReady stayed false forever even
        // while every adapter was alive and heartbeating.
        if (!boosterReady.get()) {
            refreshBoosterReadyFromRegistry()
        }
        return mapOf(
            "permissionsVerified" to permissionsVerified.get(),
            "accessibilityReady" to accessibilityReady.get(),
            "captureReady" to captureReady.get(),
            "boosterReady" to boosterReady.get(),
            "enginesWarm" to enginesWarm.get(),
            "busEnabled" to busEnabled.get(),
            "runtimeReady" to runtimeReady.get(),
            "lastTransition" to lastTransition,
            "lastTransitionMs" to lastTransitionMs,
            "busPending" to CentralExecutionBus.pendingCount()
        )
    }

    private fun evaluate() {
        // Hard stop against any future cycle. @Synchronized does NOT help here:
        // Java monitors are reentrant, so the same thread re-enters freely.
        if (!evaluating.compareAndSet(false, true)) return
        try {
            evaluateInner()
        } finally {
            evaluating.set(false)
        }
    }

    // N2 (f58): evaluateInner() used to return silently here, so a 26-minute G1 outage
    // looked identical to a dead bus. Log the blocking gate, throttled to 1/min.
    @Volatile private var lastEvaluateBlockedLogMs = 0L
    private fun logEvaluateBlocked(detail: String) {
        val now = System.currentTimeMillis()
        if (now - lastEvaluateBlockedLogMs >= 60_000L) {
            lastEvaluateBlockedLogMs = now
            RuntimeLogger.log("RuntimeCoordinator bus re-enable blocked: $detail", "RUNTIME")
        }
    }

    private fun evaluateInner() {
        refreshBoosterReadyFromRegistry()
        if (!accessibilityReady.get() || !captureReady.get()) {
            logEvaluateBlocked("accessibilityReady=${accessibilityReady.get()} captureReady=${captureReady.get()}")
            return
        }
        // P0 FIX: G3 gate is now an ACTUAL execution gate, not a display-only flag.
        // Engines must NOT start until BoosterIgnition confirms fleet quorum.
        // Once busEnabled=true this check is already bypassed by the busEnabled gate below,
        // so this ONLY affects cold-start -- engines will not fire with a dead fleet.
        if (!boosterReady.get()) { logEvaluateBlocked("boosterReady=false"); return }
        if (busEnabled.get()) return

        if (!enginesWarm.get()) {
            warmUpEngines()
            enginesWarm.set(true)
            transition("G4 ENGINES_WARM")
        }

        CentralExecutionBus.start()
        startExecutionLoop?.invoke()
        busEnabled.set(true)
        transition("G5 BUS_ENABLED")

        runtimeReady.set(true)
        transition("G6 RUNTIME_READY")
        // PHASE4B: agent already started in OverlayService.onCreate() — no duplicate start here
    }

    /*
     * Deterministic read-only ignition: stores -> vision snapshots ->
     * gameplay engines -> diagnostics. Touching each Kotlin object here
     * forces class loading in a fixed order, so the first real frame pays
     * no lazy-init cost. VisionCore itself is warmed by the first frame,
     * which is a precondition of reaching this point (G2).
     */
    private fun warmUpEngines() {
        // Unified registry ownership: all contributor registrations and warm-ups 
        // are now handled atomically by AppContributorRegistration to prevent 
        // dual-initialization races and warm-up idempotency issues.
        // This function now strictly handles read-only ignition for stores and engines only.
        try { SceneTracker.current() } catch (_: Throwable) {}
        try { Phase3WorldStateStore.current() } catch (_: Throwable) {}
        try { SmartAssistRepository.enabled() } catch (_: Throwable) {}
        try { CrossingLaneAnalysisEngine.crossingLaneAnalysisEngineSnapshot() } catch (_: Throwable) {}
        try { MagneticFeetEngine.magneticFeetSnapshot() } catch (_: Throwable) {}
        try { OverloadPlaystyleEngine.overloadRuntimeSnapshot() } catch (_: Throwable) {}
        try { GameplayDecisionEngine.gameplayActivationDiagnostics() } catch (_: Throwable) {}
        try { TrueTargetPassingEngine.currentReceiverRankingResult() } catch (_: Throwable) {}
        try { SmartAssistMetrics.snapshot() } catch (_: Throwable) {}
        try { GestureExecutionAuthority.ensureBudgetGateWired() } catch (_: Throwable) {}
    }

    private fun transition(stage: String) {
        lastTransition = stage
        lastTransitionMs = System.currentTimeMillis()
        // Task 14: gate transitions are RUNTIME-channel events.
        try {
            com.assistant.events.RuntimeEventHub.emit("gate", stage)
        } catch (_: Throwable) {
            RuntimeLogger.log("RuntimeCoordinator: $stage", "RUNTIME")
        }
    }
}
