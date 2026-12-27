package com.assistant.contributors
import com.assistant.NativePorts
import com.assistant.SmartAssistRepository


import com.assistant.overlay.interceptor.*
import com.assistant.runtime.*

object PanicSaveContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "PanicSave", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = true)
    override val engineName = "PanicSave"
    override val capabilities = setOf(EngineCapability.KEEPER, EngineCapability.DEFENSE)

    private const val IMMINENT_SHOT_PRIORITY = 145
    private val scratchOut = ThreadLocal.withInitial { FloatArray(1) }

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.confidence >= 0.05f &&
            (SmartAssistRepository.panicUserEnabled() || SmartAssistRepository.panicActive() ||
                (InterceptionRuntimeRegistry.enabled && InterceptionRuntimeRegistry.keeperAutonomyEnabled))

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        val explicitPanic = SmartAssistRepository.panicUserEnabled() || SmartAssistRepository.panicActive()
        val keeperAuto = InterceptionRuntimeRegistry.enabled && InterceptionRuntimeRegistry.keeperAutonomyEnabled
        if (!explicitPanic && !keeperAuto) return null
        if (frame.confidence < 0.05f) return null
        val possessionWeight = if (!frame.hasBall) 1.0f else 0.2f
        val fluidMultiplier = possessionWeight
        val decision = ThreatPriorityContributor.decisionOf(frame) ?: return null
        // Without explicit Panic toggle, fire only on saturated imminent goal threats
        // while the user has autonomous keeper saves enabled.
        if (!explicitPanic && (frame.hasBall || decision.priority < IMMINENT_SHOT_PRIORITY)) return null

        val outBuffer = scratchOut.get()!!
        outBuffer[0] = 0f
        NativePorts.panic(
            decision.direction.ordinal,
            decision.priority,
            outBuffer
        )

        val actionOrdinal = outBuffer[0].toInt()
        if (actionOrdinal == 0) return null // HOLD

        val safeToExecute = try {
            OwnGoalAvoidanceEngine.allowExecution(
                OwnGoalAvoidanceEngine.evaluate(decision.direction, decision.zone, isKeeper = true)
            )
        } catch (_: Throwable) { false }
        if (!safeToExecute) return null

        val pulse = try { com.assistant.RuntimePulseEngine.snapshot() } catch (_: Throwable) { null }
        val trimMs = ((pulse?.localDispatchMs ?: 0L) / 25L).coerceIn(0L, 6L)
        val durationMs = (26L - trimMs).coerceIn(20L, 26L)

        val world = frame.worldState ?: com.assistant.ActionPhaseEstimator.deriveStateless(frame)
        val authority = ((decision.priority / 150f) * fluidMultiplier).coerceIn(0f, 1f)
        return ActionIntent(
            intent = ActionIntentType.GK_ACTION,
            actionClass = ActionClass.KEEPER,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = world.ball.x.coerceAtLeast(0f),
            targetY = world.ball.y.coerceAtLeast(0f),
            durationHintMs = durationMs,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "gk-panic-save"
        ).toContribution()
    }
}
