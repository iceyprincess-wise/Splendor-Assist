package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlinx.coroutines.cancel

object ActionOutcomeVerifier {
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ActionOutcomeVerifier",
        maxFrameAgeMs = 180L,
        maxComputeBudgetMs = 3f
    )

    private data class Pending(val request: ExecutionRequest, val frame: RuntimeFrame, val at: Long = System.nanoTime())
    private data class ConfirmedPreFrame(
        val request: ExecutionRequest,
        val frame: RuntimeFrame,
        val actionClass: ActionClass?,
        val confirmAtNanos: Long,
        var visualMotionSeen: Boolean = false,
        var causalConfirmed: Boolean = false,
        var causalReason: String = "pending"
    )
    private val pending = linkedMapOf<String, Pending>()
    private val confirmedPreFrames = linkedMapOf<String, ConfirmedPreFrame>()
    private data class TargetRecord(val targetEntityId: Int, val targetX: Float, val targetY: Float, val actionClass: ActionClass?)
    private val confirmedTargets = linkedMapOf<String, TargetRecord>()
    private var passArrivedCount = 0L; private var passNotArrivedCount = 0L
    private const val DEFEND_ARRIVAL_RADIUS_PX = 70f
    private var defendArrivedCount = 0L; private var defendNotArrivedCount = 0L
    private val actionEngines = linkedMapOf<String, String>()
    private val policy = com.assistant.execution.OutcomePolicy()
    private var dispatched = 0L; private var macroObserved = 0L; private var heuristicFailure = 0L
    private var visualMotionCount = 0L
    private var effectConfirmedCount = 0L; private var effectFailedCount = 0L
    private val expiredUnconfirmed = mutableMapOf<String, Long>()
    private var expiredUnconfirmedCount = 0L
    @Volatile private var lastExpiredLogMs = 0L

    @Synchronized fun recordDispatch(request: ExecutionRequest, frame: RuntimeFrame) {
        if (pending.size >= 64) cancelDispatch(pending.keys.first())
        if (!pending.containsKey(request.actionId)) pending[request.actionId] = Pending(request, frame)
    }

    @Synchronized fun lastFreshMove(maxAgeNanos: Long): ExecutionRequest? {
        val now = System.nanoTime()
        return pending.values.lastOrNull {
            it.request.actionClass == ActionClass.MOVE && now - it.at <= maxAgeNanos
        }?.request
    }

    @Synchronized fun confirmDispatch(actionId: String) {
        val item = pending.remove(actionId) ?: return
        val phase = item.request.actionClass
            ?: if (item.request.source == ExecutionSource.GOALKEEPER) ActionClass.KEEPER
            else if (item.request.source == ExecutionSource.INTERCEPTION) ActionClass.DEFEND
            else {
                RuntimeLogger.log("ActionOutcomeVerifier confirmDispatch dropped: no actionClass source=${item.request.source} phase=${item.request.phase} actionId=$actionId", "FEEDBACK")
                return
            }
        val confirmNow = System.nanoTime()
        policy.dispatched(actionId, phase, item.frame.ownerId, item.frame.hasBall, confirmNow)
        if (item.request.engine.isNotBlank()) {
            if (actionEngines.size >= 64) actionEngines.remove(actionEngines.keys.first())
            actionEngines[actionId] = item.request.engine
        }
        if (confirmedPreFrames.size >= 64) confirmedPreFrames.remove(confirmedPreFrames.keys.first())
        // Anchor effect latency strictly to T4 (confirmNow), NOT T3 (Pending.at).
        confirmedPreFrames[actionId] = ConfirmedPreFrame(item.request, item.frame, phase, confirmNow)
        val reqTargetId = item.request.targetEntityId
        if (reqTargetId != null) {
            if (confirmedTargets.size >= 64) confirmedTargets.remove(confirmedTargets.keys.first())
            val motion = item.request.aimMotion
            confirmedTargets[actionId] = TargetRecord(
                reqTargetId,
                motion?.targetX ?: item.request.endX,
                motion?.targetY ?: item.request.endY,
                phase
            )
        }
        dispatched++
    }

    @Synchronized fun cancelDispatch(actionId: String) {
        pending.remove(actionId)
        confirmedPreFrames.remove(actionId)
        confirmedTargets.remove(actionId)
        actionEngines.remove(actionId)
        policy.cancel(actionId)
    }

    @Synchronized private fun takeEngine(actionId: String): String? = actionEngines.remove(actionId)
    fun cooling(phase: ActionClass) = policy.cooling(phase, System.nanoTime())
    fun confidenceFactor(phase: ActionClass) = policy.confidenceFactor(phase)

    @Synchronized fun verify(currentFrame: RuntimeFrame) {
        if (com.assistant.execution.UiExecutionGate.blocked()) {
            return
        }
        val now = System.nanoTime()

        // 1. Zero-allocation sweep of unconfirmed pending entries past 800 ms.
        if (pending.isNotEmpty()) {
            var expiredBatch = 0
            val pIt = pending.entries.iterator()
            while (pIt.hasNext()) {
                val entry = pIt.next()
                if (now - entry.value.at > 800_000_000L) {
                    pIt.remove()
                    expiredBatch++
                    try { com.assistant.RuntimePulseEngine.recordEffectExpired(now) } catch (_: Throwable) { }
                    val key = (entry.value.request.actionClass ?: entry.value.request.source).toString()
                    expiredUnconfirmed[key] = (expiredUnconfirmed[key] ?: 0L) + 1L
                }
            }
            if (expiredBatch > 0) {
                expiredUnconfirmedCount += expiredBatch
                if (now - lastExpiredLogMs >= 5_000_000_000L) {
                    lastExpiredLogMs = now
                    try {
                        RuntimeLogger.log("AOV-EXPIRED unconfirmed=$expiredBatch total=$expiredUnconfirmedCount byClass=${expiredUnconfirmed.entries.joinToString(",") { "${it.key}=${it.value}" }}", "FEEDBACK")
                    } catch (_: Throwable) { }
                }
            }
        }

        // 2. HONEST CAUSAL EFFECT CHECK:
        //    Only counts as causalEffectConfirmed when action-specific directional, entity,
        //    cursor, or possession evidence matches the dispatched gesture. Ambient 2-8px
        //    ball drift is tracked separately as visualMotionObserved and NEVER inflates
        //    confirmed effects or RuntimePulseEngine effect latency!
        val frameObsNanos = if (currentFrame.capturedAtNanos > 0L) currentFrame.capturedAtNanos else now
        if (currentFrame.trusted && confirmedPreFrames.isNotEmpty()) {
            val cIt = confirmedPreFrames.entries.iterator()
            while (cIt.hasNext()) {
                val (id, pre) = cIt.next()
                if (now - pre.confirmAtNanos > 900_000_000L) {
                    // Clean up orphaned MOVE/EVADE entries not tracked by OutcomePolicy.
                    if (!pre.causalConfirmed && (pre.actionClass == ActionClass.MOVE || pre.actionClass == ActionClass.EVADE)) {
                        effectFailedCount++
                        com.assistant.runtime.EngineExecutionTelemetry.recordOutcome(pre.request.engine, false)
                        val strokePx = hypot((pre.request.endX - pre.request.startX).toDouble(), (pre.request.endY - pre.request.startY).toDouble()).toInt()
                        RuntimeLogger.log(
                            "FRAME_EFFECT actionId=$id dispatchAccepted=true visualMotionObserved=${pre.visualMotionSeen} " +
                                "macroOutcomeObserved=false causalEffectConfirmed=false effectConfirmed=false policyObserved=false " +
                                "cause=${pre.causalReason} durMs=${pre.request.duration} strokePx=$strokePx " +
                                "actionClass=${pre.actionClass} engine=${pre.request.engine.ifBlank { "?" }} preFrame=present",
                            "FEEDBACK"
                        )
                    }
                    cIt.remove()
                    continue
                }
                if (pre.causalConfirmed) continue
                if (currentFrame.frameId <= pre.frame.frameId) continue
                val obsNanos = if (frameObsNanos > pre.confirmAtNanos) frameObsNanos else now
                val ageSinceConfirmMs = (obsNanos - pre.confirmAtNanos) / 1_000_000L
                if (ageSinceConfirmMs < 32L) continue // Require >= 1 game tick after dispatch start
                val evidence = FrameEffectVerifier.evaluate(pre.frame, currentFrame, pre.request, pre.actionClass)
                if (evidence.visualMotionObserved && !pre.visualMotionSeen) {
                    pre.visualMotionSeen = true
                    visualMotionCount++
                }
                pre.causalReason = evidence.reason
                if (evidence.causalEffectConfirmed) {
                    pre.causalConfirmed = true
                    effectConfirmedCount++
                    com.assistant.runtime.EngineExecutionTelemetry.recordOutcome(pre.request.engine, true)
                    try {
                        com.assistant.RuntimePulseEngine.recordEffectConfirmed(
                            pre.confirmAtNanos, obsNanos, pre.frame.frameId, currentFrame.frameId
                        )
                    } catch (_: Throwable) { }
                    GestureExecutionAuthority.recordEffectObserved(id, true)
                    if (pre.actionClass == ActionClass.MOVE || pre.actionClass == ActionClass.EVADE) {
                        val strokePx = hypot((pre.request.endX - pre.request.startX).toDouble(), (pre.request.endY - pre.request.startY).toDouble()).toInt()
                        RuntimeLogger.log(
                            "FRAME_EFFECT actionId=$id dispatchAccepted=true visualMotionObserved=${pre.visualMotionSeen} " +
                                "macroOutcomeObserved=true causalEffectConfirmed=true effectConfirmed=true policyObserved=true " +
                                "cause=${pre.causalReason} durMs=${pre.request.duration} strokePx=$strokePx " +
                                "actionClass=${pre.actionClass} engine=${pre.request.engine.ifBlank { "?" }} preFrame=present",
                            "FEEDBACK"
                        )
                        cIt.remove()
                    }
                }
            }
        }

        // 3. Macro game-outcome verification (possession transfer, shot release, credit updates).
        for ((id, observed) in policy.observe(currentFrame.ownerId, currentFrame.hasBall, currentFrame.trusted, now, currentFrame.capturedAtNanos)) {
            if (observed) macroObserved++ else heuristicFailure++
            val pre = confirmedPreFrames.remove(id)
            val finalEval = if (pre != null) {
                if (pre.causalConfirmed) {
                    FrameEffectVerifier.EffectEvidence(pre.visualMotionSeen, true, pre.causalReason)
                } else {
                    FrameEffectVerifier.evaluate(pre.frame, currentFrame, pre.request, pre.actionClass)
                }
            } else null
            val visualMotion = (pre?.visualMotionSeen == true) || (finalEval?.visualMotionObserved == true)
            if (visualMotion && pre != null && !pre.visualMotionSeen) {
                visualMotionCount++
            }
            val causal = when {
                pre == null -> observed
                pre.causalConfirmed -> true
                finalEval != null && finalEval.causalEffectConfirmed -> true
                else -> observed
            }
            val causeLabel = when {
                finalEval != null && finalEval.causalEffectConfirmed -> finalEval.reason
                observed -> "macro-policy-observed"
                finalEval != null -> finalEval.reason
                else -> "no-preframe"
            }
            if (pre != null) {
                val macroMs = ((now - pre.confirmAtNanos) / 1_000_000L).toFloat()
                if (macroMs > 0f && observed) com.assistant.latency.AntiLatencyHub.recordMacroOutcome(macroMs, now)
                if (!pre.causalConfirmed) {
                    if (causal) {
                        effectConfirmedCount++
                        val obsNanos = if (frameObsNanos > pre.confirmAtNanos) frameObsNanos else now
                        if ((obsNanos - pre.confirmAtNanos) < 550_000_000L) {
                            try {
                                com.assistant.RuntimePulseEngine.recordEffectConfirmed(
                                    pre.confirmAtNanos, obsNanos, pre.frame.frameId, currentFrame.frameId
                                )
                            } catch (_: Throwable) { }
                        }
                    } else {
                        effectFailedCount++
                    }
                }
            }
            GestureExecutionAuthority.recordEffectObserved(id, causal)
            val targetRec = confirmedTargets.remove(id)
            if (targetRec != null && (targetRec.actionClass == ActionClass.PASS ||
                    targetRec.actionClass == ActionClass.CROSS ||
                    targetRec.actionClass == ActionClass.THROUGH)) {
                val targetEntity = currentFrame.entities.firstOrNull { it.id == targetRec.targetEntityId }
                    ?: currentFrame.entities
                        .filter { it.teammate && !it.isGoalkeeper }
                        .minByOrNull { e ->
                            val dx = e.x - targetRec.targetX
                            val dy = e.y - targetRec.targetY
                            dx * dx + dy * dy
                        }
                        ?.takeIf { e -> hypot((e.x - targetRec.targetX).toDouble(), (e.y - targetRec.targetY).toDouble()) <= 75.0 }
                if (targetEntity != null) {
                    val d = hypot(
                        (currentFrame.ballX - targetEntity.x).toDouble(),
                        (currentFrame.ballY - targetEntity.y).toDouble()
                    ).toFloat()
                    if (d <= 70f) {
                        passArrivedCount++
                        RuntimeLogger.log("PASS_ARRIVED actionId=$id targetId=${targetRec.targetEntityId} dist=$d", "FEEDBACK")
                    } else {
                        passNotArrivedCount++
                        RuntimeLogger.log("PASS_NOT_ARRIVED actionId=$id targetId=${targetRec.targetEntityId} dist=$d", "FEEDBACK")
                    }
                } else {
                    passNotArrivedCount++
                    RuntimeLogger.log("PASS_NOT_ARRIVED actionId=$id targetId=${targetRec.targetEntityId} targetMissing", "FEEDBACK")
                }
            }
            if (targetRec != null && targetRec.actionClass == ActionClass.DEFEND) {
                val ballWonBack = (pre?.frame?.hasBall == false) && currentFrame.hasBall
                val defenderEntity = currentFrame.entities.firstOrNull { it.id == targetRec.targetEntityId }
                val arrived = if (ballWonBack) {
                    true
                } else if (defenderEntity != null) {
                    val d = hypot(
                        (targetRec.targetX - defenderEntity.x).toDouble(),
                        (targetRec.targetY - defenderEntity.y).toDouble()
                    ).toFloat()
                    d <= DEFEND_ARRIVAL_RADIUS_PX
                } else false
                if (arrived) {
                    defendArrivedCount++
                    RuntimeLogger.log("DEFEND_ARRIVED actionId=$id targetId=${targetRec.targetEntityId} ballWonBack=$ballWonBack", "FEEDBACK")
                } else {
                    defendNotArrivedCount++
                    RuntimeLogger.log("DEFEND_NOT_ARRIVED actionId=$id targetId=${targetRec.targetEntityId} targetMissing=${defenderEntity == null}", "FEEDBACK")
                }
            }
            val engineName = takeEngine(id)
            engineName?.let { engine ->
                EngineCreditStore.recordOutcome(engine, observed)
                if (pre == null || !pre.causalConfirmed) {
                    com.assistant.runtime.EngineExecutionTelemetry.recordOutcome(engine, causal)
                }
            }
            val strokePx = if (pre != null) {
                hypot((pre.request.endX - pre.request.startX).toDouble(), (pre.request.endY - pre.request.startY).toDouble()).toInt()
            } else -1
            RuntimeLogger.log(
                "FRAME_EFFECT actionId=$id dispatchAccepted=true visualMotionObserved=$visualMotion " +
                    "macroOutcomeObserved=$observed causalEffectConfirmed=$causal " +
                    "effectConfirmed=$causal policyObserved=$observed cause=$causeLabel " +
                    "durMs=${pre?.request?.duration ?: -1L} strokePx=$strokePx " +
                    "actionClass=${pre?.actionClass ?: "NONE"} engine=${engineName ?: pre?.request?.engine?.ifBlank { "?" } ?: "?"} " +
                    "preFrame=${if (pre != null) "present" else "missing"}",
                "FEEDBACK"
            )
            RuntimeLogger.log("${if (observed) "Macro_State_Correlation" else "Heuristic_Gesture_Failure"} actionId=$id", "FEEDBACK")
        }
    }

    @Synchronized fun reset() { pending.clear(); confirmedPreFrames.clear(); confirmedTargets.clear(); actionEngines.clear(); policy.reset(); dispatched = 0; macroObserved = 0; heuristicFailure = 0; visualMotionCount = 0; effectConfirmedCount = 0; effectFailedCount = 0; passArrivedCount = 0; passNotArrivedCount = 0; defendArrivedCount = 0; defendNotArrivedCount = 0; expiredUnconfirmed.clear(); expiredUnconfirmedCount = 0 }
    @Synchronized fun diagnostics(): Map<String, Any> = mapOf("dispatched" to dispatched,
        "macroObserved" to macroObserved, "heuristicFailure" to heuristicFailure,
        "visualMotionObserved" to visualMotionCount,
        "causalEffectConfirmed" to effectConfirmedCount,
        "effectConfirmed" to effectConfirmedCount, "effectFailed" to effectFailedCount,
        "passArrived" to passArrivedCount, "passNotArrived" to passNotArrivedCount,
        "defendArrived" to defendArrivedCount, "defendNotArrived" to defendNotArrivedCount,
        "trainedSlots" to ControlMappingTrainer.trainedSlots(),
        "trainingDone" to ControlMappingTrainer.isTrainingDone(),
        "expiredUnconfirmed" to expiredUnconfirmedCount,
        "expiredByClass" to expiredUnconfirmed.toMap(),
        "pending" to pending.size, "evidenceKind" to "separated-dispatch-motion-macro-causal")
}
