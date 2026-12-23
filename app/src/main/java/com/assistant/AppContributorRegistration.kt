package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.GameplayEngineRegistry
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class RegistrationState { IDLE, REGISTERING, READY, PARTIAL, FAILED }

object AppContributorRegistration {

    // Unified 5-Domain Architecture (v396): 34 verified contributors
    // (+restored V5 AgilityContributor, -3 pure stat/physics illusions:
    // PhysicalBarge, BodyWeightPress, DreadnoughtBumper).
    const val EXPECTED_CONTRIBUTOR_COUNT = 34

    /**
     * Focused 5-domain set active in AssistMode.REACTIVE_ASSIST:
     * eliminates 34-60 engine contention inside ConAIEngine while preserving
     * Passing, Shooting, Ball Control & Agility, Defending & Interception,
     * and honest Goalkeeper coverage.
     */
    val REACTIVE_5_DOMAIN_ENGINES: Set<String> = setOf(
        // Domain 1: Passing & Through-Ball
        "Passing", "TruePass", "TrueThroughPass", "Cross", "TrueCross",
        // Domain 2: Shooting & Posture
        "Shot", "TrueShot", "KickingPosture",
        // Domain 3: Ball Control & Agility (close-control micro-deflections)
        "MagneticFeet", "MAGNETIC_FEET", "Agility",
        // Domain 4: Defending & Interception (single controlled-defender vector)
        "OurInterception", "InstantIntercept", "LegGapBlocker", "PlayerSwitch"
        // Domain 5 (Goalkeeper): handled cleanly by genuine Slot 4 GK Rush Out
        // (phase=100, 1800ms cooldown) in OmnipotentGoalkeeperEngine — zero joystick hijack.
    )

    // HIGH: Completeness invariant - explicit set of expected names
    private val EXPECTED_CONTRIBUTOR_NAMES = setOf(
        // Pass / Switch Hub (Slot 3)
        "Passing", "TruePass", "LASER_PASS_DIRECTOR", "Cross", "TrueCross",
        "CrossDelivery", "CombinationPlay", "PlayerSwitch",
        // Through / Match-up Hub (Slot 1)
        "TrueThroughPass", "WingBlock", "LegGapBlocker", "OurInterception",
        "InstantIntercept", "Anticipation",
        // Shoot / Tackle Hub (Slot 2)
        "Shot", "TrueShot", "TrueShotPass", "APEX_FINISHER", "ShotOpportunity",
        "KickingPosture", "Clearance", "BeastTackle",
        // Dash / Dash & Pressure + Ball Control Hub (Slot 4)
        "SharpTouchTiming", "Agility", "DashPressure", "BallPress", "MagneticFeet",
        "MAGNETIC_FEET", "SecondBall",
        // Manual Overlay GK Trigger Button Hub (strict zero auto-fire)
        "ThreatPriority", "PanicSave", "CrossClaim", "KeeperBias", "KeeperDistribution"
    )

    private val state = AtomicReference(RegistrationState.IDLE)
    @Volatile private var lastRetryMs = 0L
    private val generation = AtomicLong(0L)
    
    // Thread-safe lists for runtime proof telemetry
    private val initFailures = CopyOnWriteArrayList<String>()
    private val warmFailures = CopyOnWriteArrayList<String>()
    private val omittedContributors = CopyOnWriteArrayList<String>()
    
    // MEDIUM: Store actual Future for hard cancellation
    @Volatile private var currentFuture: Future<*>? = null

    private val warmupExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Splendor-ContributorWarmup").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    fun ensureRegistered() {
        val currentState = state.get()
        // HIGH: Recovery semantics - allow retry from PARTIAL or FAILED
        if (currentState == RegistrationState.READY) {
            // SPLENDOR_V18_READY_DRIFT_BEGIN
            // GER-D5: use the registry's own health check instead of
            // duplicating its logic inline (isExpectedRegistered had no callers).
            if (GameplayEngineRegistry.isExpectedRegistered(EXPECTED_CONTRIBUTOR_COUNT)) return
            state.set(RegistrationState.IDLE)
            // SPLENDOR_V18_READY_DRIFT_END
        }
        if (currentState == RegistrationState.REGISTERING) return

        synchronized(this) {
            val current = state.get()
            if (current == RegistrationState.READY || current == RegistrationState.REGISTERING) return
            // ROOT-CAUSE FIX (field logs 2026-08-25): PARTIAL state re-triggered
            // resetAll()+warmAll() on EVERY capture frame (sessionEpoch storm,
            // engines wiped ~1/s, contributions starved). Bound retries to 30s.
            val retryNowMs = System.currentTimeMillis()
            if ((current == RegistrationState.PARTIAL || current == RegistrationState.FAILED) &&
                retryNowMs - lastRetryMs < 30_000L) return
            lastRetryMs = retryNowMs
            
            state.set(RegistrationState.REGISTERING)
            val myGeneration = generation.incrementAndGet()
            initFailures.clear()
            warmFailures.clear()
            omittedContributors.clear()
            
            // MEDIUM: Restart behavior - if retrying from PARTIAL/FAILED, clear registry for clean slate
            if (current == RegistrationState.PARTIAL || current == RegistrationState.FAILED) {
                GameplayEngineRegistry.resetAll()
            }
            
            currentFuture = warmupExecutor.submit {
                if (generation.get() != myGeneration) return@submit
                
                try {
                    val allContributors = listOf<GameplayContributor>(
                        // Pass / Switch Hub (Slot 3)
                        com.assistant.PassingContributor,
                        com.assistant.TruePassContributor,
                        com.assistant.gameplay.LaserPassDirectorEngine(),
                        com.assistant.CrossContributor,
                        com.assistant.TrueCrossContributor,
                        com.assistant.contributors.CrossDeliveryContributor,
                        com.assistant.contributors.CombinationPlayContributor,
                        com.assistant.contributors.PlayerSwitchContributor,
                        // Through / Match-up Hub (Slot 1)
                        com.assistant.TrueThroughPassContributor,
                        com.assistant.WingBlockContributor,
                        com.assistant.contributors.LegGapBlockerContributor,
                        com.assistant.contributors.OurInterceptionContributor,
                        com.assistant.InstantInterceptContributor,
                        com.assistant.contributors.AnticipationContributor,
                        // Shoot / Tackle Hub (Slot 2)
                        com.assistant.contributors.ShotContributor,
                        com.assistant.TrueShotContributor,
                        com.assistant.TrueShotPassContributor,
                        com.assistant.gameplay.ApexFinisherEngine(),
                        com.assistant.ShotOpportunityContributor,
                        com.assistant.KickingPostureContributor,
                        com.assistant.contributors.ClearanceContributor,
                        com.assistant.contributors.BeastTackleContributor,
                        // Dash / Dash & Pressure + Ball Control Hub (Slot 4)
                        com.assistant.SharpTouchTimingContributor,
                        com.assistant.AgilityContributor,
                        com.assistant.DashPressureContributor,
                        com.assistant.contributors.BallPressContributor,
                        com.assistant.MagneticFeetContributor,
                        com.assistant.gameplay.AbsoluteMagneticFeetEngine(),
                        com.assistant.contributors.SecondBallContributor,
                        // Manual Overlay GK Trigger Button Hub (strict zero auto-fire)
                        com.assistant.contributors.ThreatPriorityContributor,
                        com.assistant.contributors.PanicSaveContributor,
                        com.assistant.contributors.CrossClaimContributor,
                        com.assistant.contributors.KeeperBiasContributor,
                        com.assistant.contributors.KeeperDistributionContributor
                    )

                    // MEDIUM: Runtime assertion for 34-contributor contract
                    check(allContributors.size == EXPECTED_CONTRIBUTOR_COUNT) {
                        "CRITICAL: Hardcoded contributor list size (${allContributors.size}) != expected ($EXPECTED_CONTRIBUTOR_COUNT)"
                    }
                    
                    for (c in allContributors) {
                        if (generation.get() != myGeneration) return@submit
                        val success = GameplayEngineRegistry.register(c)
                        if (!success) initFailures.add(c.engineName)
                    }
                    
                    if (generation.get() != myGeneration) return@submit
                    
                    val warmFails = GameplayEngineRegistry.warmAll()
                    warmFailures.addAll(warmFails)
                    
                    if (generation.get() != myGeneration) return@submit
                    
                    // HIGH: Distinguish omission from failure
                    val actualNames = GameplayEngineRegistry.getRegisteredNames()
                    val missing = EXPECTED_CONTRIBUTOR_NAMES - actualNames
                    omittedContributors.addAll(missing)
                    
                    val finalState = when {
                        missing.isNotEmpty() || initFailures.isNotEmpty() || warmFailures.isNotEmpty() -> RegistrationState.PARTIAL
                        else -> RegistrationState.READY
                    }
                    
                    state.set(finalState)
                    RuntimeLogger.log(dumpRuntimeProof(myGeneration), "RUNTIME")
                    
                } catch (e: Throwable) {
                    if (generation.get() == myGeneration) {
                        state.set(RegistrationState.FAILED)
                        RuntimeLogger.log("AppContributorRegistration [Gen $myGeneration] FAILED: ${e.message}", "RUNTIME")
                    }
                }
            }
        }
    }

    fun reset() {
        generation.incrementAndGet()
        currentFuture?.cancel(true) // MEDIUM: Hard cancellation via Future interrupt
        currentFuture = null
        state.set(RegistrationState.IDLE)
        GameplayEngineRegistry.resetAll()
    }
    
    // MEDIUM: Explicit restart behavior for PARTIAL/FAILED
    fun retry() {
        if (state.get() == RegistrationState.PARTIAL || state.get() == RegistrationState.FAILED) {
            state.set(RegistrationState.IDLE)
            ensureRegistered()
        }
    }
    
    // LOW: Live runtime proof
    fun dumpRuntimeProof(gen: Long = generation.get()): String {
        val actualCount = GameplayEngineRegistry.getRegisteredNames().size
        return """
            |=== REGISTRATION DIAGNOSTICS [Gen $gen] ===
            |State: ${state.get()}
            |Expected Count: $EXPECTED_CONTRIBUTOR_COUNT | Actual Count: $actualCount
            |Init Failures: ${initFailures.size} ${if(initFailures.isNotEmpty()) "[${initFailures.joinToString()}]" else ""}
            |Warm Failures: ${warmFailures.size} ${if(warmFailures.isNotEmpty()) "[${warmFailures.joinToString()}]" else ""}
            |Omitted/Missing: ${omittedContributors.size} ${if(omittedContributors.isNotEmpty()) "[${omittedContributors.joinToString()}]" else ""}
            |Registry Snapshot: ${GameplayEngineRegistry.registryRuntimeSnapshot()}
            |Bus acceptance/dispatch: ${SmartAssistMetrics.busExecutionRuntimeSnapshot()}
            |Visual correlation (not causal proof): ${ActionOutcomeVerifier.diagnostics()}
            |=============================================
        """.trimMargin()
    }
    
    fun registrationState(): RegistrationState = state.get()
}
