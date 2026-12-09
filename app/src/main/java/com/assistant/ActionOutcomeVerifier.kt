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
    private data class Pending(val request: ExecutionRequest, val frame: RuntimeFrame, val at: Long = System.nanoTime())
    private val pending = linkedMapOf<String, Pending>()
    // L5 (batch 1): confirmed dispatches keep their pre-frame so verify()
    // can run the frame-effect compare (pre vs post). Bounded at 64 and
    // swept with the 800 ms window below; a missing pre-frame means the
    // policy verdict stands alone (see verify()).
    // Queue item 7 (F5): the third element is the dispatch time
    // (Pending.at, recordDispatch time) so verify() can measure the
    // dispatch→effect-observed latency — the dispatch→on-screen proxy.
    private val confirmedPreFrames = linkedMapOf<String, Triple<RuntimeFrame, ActionClass?, Long>>()
    // Slice C (target-arrival check, observation only): the target
    // identity + target point of each confirmed dispatch, so verify()
    // can check whether the ball reached the named receiver. Bounded
    // at 64 with the same FIFO eviction as confirmedPreFrames.
    private data class TargetRecord(val targetEntityId: Int, val targetX: Float, val targetY: Float, val actionClass: ActionClass?)
    private val confirmedTargets = linkedMapOf<String, TargetRecord>()
    private var passArrivedCount = 0L; private var passNotArrivedCount = 0L
    // DEFECT 3 — DEFEND arrival counters (same pattern as PASS_ARRIVED
    // above): a dispatched DEFEND counts as arrived when its defender
    // reaches the dispatched target, or when the ball is won back.
    // Observation only — no behaviour change, no learning loop.
    // DEFEND_ARRIVAL_RADIUS_PX is the bar, in px: 70, the PASS_ARRIVED
    // bar reused deliberately so both arrival signals mean the same
    // "on the point" in the diagnostics.
    private const val DEFEND_ARRIVAL_RADIUS_PX = 70f
    private var defendArrivedCount = 0L; private var defendNotArrivedCount = 0L
    // PerEngineCredit: actionId -> engine name, so verify() can attribute
    // each judged outcome to the engine that produced it. Bounded at 64,
    // same cap as confirmedPreFrames; "" is never stored ("no engine
    // claimed it"). Cleared on cancel/reset; the credit itself persists
    // in EngineCreditStore and survives resets.
    private val actionEngines = linkedMapOf<String, String>()
    private val policy = com.assistant.execution.OutcomePolicy()
    private var dispatched = 0L; private var macroObserved = 0L; private var heuristicFailure = 0L
    private var effectConfirmedCount = 0L; private var effectFailedCount = 0L
    // NEXT-FIX (2026-11-29): expired-but-never-confirmed dispatches.
    // The 800 ms sweep below used to drop them silently — in v331 the
    // bus carried zero outfield actions, so every direct DEFEND aged
    // out here with no trace. Count them by action class (observation
    // only, no verdict changed): the next session's dump shows whether
    // direct dispatches confirm or expire.
    private val expiredUnconfirmed = mutableMapOf<String, Long>()
    private var expiredUnconfirmedCount = 0L
    @Volatile private var lastExpiredLogMs = 0L
    @Synchronized fun recordDispatch(request: ExecutionRequest, frame: RuntimeFrame) {
        if (pending.size >= 64) cancelDispatch(pending.keys.first())
        if (!pending.containsKey(request.actionId)) pending[request.actionId] = Pending(request, frame)
    }
    // D-27-STUTTER: the re-assert source for BurstForensicsEngine.
    // Returns the most recently recorded still-unconfirmed MOVE
    // request whose dispatch is at most maxAgeNanos old, or null.
    // MOVE-only: a MOVE stroke is a joystick hold — re-issuing it
    // extends the hold in the same direction. PASS / SHOT / CROSS /
    // KEEPER / DEFEND must never be re-fired (a second shot, pass or
    // save from one decision), and OutcomePolicy never cools or
    // judges MOVE, so a re-asserted MOVE cannot double-count an
    // outcome. The caller bounds maxAgeNanos by the bus STUTTER
    // budget (350ms), so the re-asserted direction is never older
    // than a request the bus itself would still accept.
    // A request recorded by RuntimeDecisionLoop before route() can be
    // returned in the microsecond window before a bus rejection
    // cancels it; its coordinates are still a genuine decision, and
    // the re-assert carries its own fresh actionId.
    @Synchronized fun lastFreshMove(maxAgeNanos: Long): ExecutionRequest? {
        val now = System.nanoTime()
        return pending.values.lastOrNull {
            it.request.actionClass == ActionClass.MOVE && now - it.at <= maxAgeNanos
        }?.request
    }
    @Synchronized fun confirmDispatch(actionId: String) {
        val item = pending.remove(actionId) ?: return
        // SPLENDOR_P11_D09: a null actionClass used to drop the confirmation
        // silently — all 4 accepted INTERCEPTION gestures in the 2026-11-12
        // session were never verified. Fall back by source (INTERCEPTION
        // builders now also set DEFEND at the source); anything still
        // unclassifiable is logged, never silently dropped.
        val phase = item.request.actionClass
            ?: if (item.request.source == ExecutionSource.GOALKEEPER) ActionClass.KEEPER
            else if (item.request.source == ExecutionSource.INTERCEPTION) ActionClass.DEFEND
            else {
                RuntimeLogger.log("ActionOutcomeVerifier confirmDispatch dropped: no actionClass source=${item.request.source} phase=${item.request.phase} actionId=$actionId", "FEEDBACK")
                return
            }
        policy.dispatched(actionId, phase, item.frame.ownerId, item.frame.hasBall, System.nanoTime())
        // PerEngineCredit: remember which engine produced this dispatch so
        // verify() can record the judged outcome against it.
        if (item.request.engine.isNotBlank()) {
            if (actionEngines.size >= 64) actionEngines.remove(actionEngines.keys.first())
            actionEngines[actionId] = item.request.engine
        }
        // L5 (batch 1): keep the pre-frame for the frame-effect compare,
        // plus the dispatch time for the F5 latency measurement.
        if (confirmedPreFrames.size >= 64) confirmedPreFrames.remove(confirmedPreFrames.keys.first())
        confirmedPreFrames[actionId] = Triple(item.frame, phase, item.at)
        // Slice C: record the request's target identity + target point
        // for the arrival check in verify(). The point is the
        // AimMotion target (the contribution's target point); endX/endY
        // are only the direction-scaled lead, not the target. Observation only.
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
    @Synchronized fun cancelDispatch(actionId: String) { pending.remove(actionId); actionEngines.remove(actionId); policy.cancel(actionId) }
    // PerEngineCredit: take-and-remove the engine for a judged actionId.
    @Synchronized private fun takeEngine(actionId: String): String? = actionEngines.remove(actionId)
    fun cooling(phase: ActionClass) = policy.cooling(phase, System.nanoTime())
    fun confidenceFactor(phase: ActionClass) = policy.confidenceFactor(phase)
    @Synchronized fun verify(currentFrame: RuntimeFrame) {
        // SPLENDOR_P11_D07: a blocked frame used to wipe both the pre-confirm
        // pending map and the policy's confirmed entries, destroying
        // legitimately-dispatched verifications inside their 800ms window.
        // Skip verification for this frame instead; entries stay for the next
        // unblocked verify, and the 800ms sweep below ages them out.
        if (com.assistant.execution.UiExecutionGate.blocked()) {
            return
        }
        val now = System.nanoTime()
        // 800ms matches the OutcomePolicy observe window: dropping at 500ms
        // discarded entries the policy could still judge, so confirmDispatch
        // after the drop never reached the policy (no cooling / no update).
        // NEXT-FIX (2026-11-29): count the sweep's victims by action
        // class before dropping them (see the expiredUnconfirmed note
        // at the counters above). Observation only.
        val expired = pending.entries.filter { now - it.value.at > 800_000_000L }
        if (expired.isNotEmpty()) {
            for ((_, item) in expired) {
                // PULSE-5b: expired effect (measurement only). Pass the
                // sweep's `now`, not the dispatch time — the stale-decay
                // clock must track the last observed activity, not a
                // dispatch already >800 ms old (PULSE-FIX P2-7c).
                try { com.assistant.RuntimePulseEngine.recordEffectExpired(now) } catch (_: Throwable) { }
                val key = (item.request.actionClass ?: item.request.source).toString()
                expiredUnconfirmed[key] = (expiredUnconfirmed[key] ?: 0L) + 1L
            }
            expiredUnconfirmedCount += expired.size
            // PULSE-FIX P1-6: `now` is System.nanoTime() (proven by the
            // 800_000_000L expiry above), so the 5 s throttle is
            // 5_000_000_000L nanos — the old 5_000L was 5 microseconds
            // and the AOV-EXPIRED line was effectively unthrottled.
            if (now - lastExpiredLogMs >= 5_000_000_000L) {
                lastExpiredLogMs = now
                try {
                    RuntimeLogger.log("AOV-EXPIRED unconfirmed=${expired.size} total=$expiredUnconfirmedCount byClass=${expiredUnconfirmed.entries.joinToString(",") { "${it.key}=${it.value}" }}", "FEEDBACK")
                } catch (_: Throwable) { }
            }
        }
        pending.entries.removeAll { now - it.value.at > 800_000_000L }
        // L5 (batch 1): confirmed pre-frames are consumed by the loop
        // below; leftovers the policy never observes are evicted FIFO at
        // the 64-entry cap in confirmDispatch() (no age sweep — the map
        // stores no timestamps, and a stale pre-frame is only ever read
        // through the 800 ms policy window above).
        for ((id, observed) in policy.observe(currentFrame.ownerId, currentFrame.hasBall, currentFrame.trusted, now, currentFrame.capturedAtNanos)) {
            if (observed) macroObserved++ else heuristicFailure++
            // L5 (batch 1): the frame-effect verdict beside the policy
            // verdict. A dispatch counts as observed only when BOTH agree
            // it moved; without a pre-frame the policy verdict stands
            // alone (recorded as-is, never faked from a missing frame).
            val pre = confirmedPreFrames.remove(id)
            val effectConfirmed = if (pre != null) {
                FrameEffectVerifier.effectConfirmed(pre.first, currentFrame, pre.second)
            } else null
            // Without a pre-frame the policy verdict stands alone and the
            // effect counters are untouched (a policy-only verdict is not
            // a frame-effect verdict in either direction).
            val effect = effectConfirmed ?: observed
            if (effectConfirmed != null) {
                if (effectConfirmed) effectConfirmedCount++ else effectFailedCount++
                // Queue item 7 (F5): dispatch→effect-observed latency —
                // the dispatch→on-screen proxy. pre.third is the dispatch
                // time (Pending.at); only confirmed effects sample.
                // PULSE-5a: dispatch->confirmed-effect leg (measurement
                // only; pre.first is the pre-frame, currentFrame the post).
                if (effectConfirmed) pre?.let { p -> try { com.assistant.RuntimePulseEngine.recordEffectConfirmed(p.third, now, p.first.frameId, currentFrame.frameId) } catch (_: Throwable) { } }
            }
            GestureExecutionAuthority.recordEffectObserved(id, effect)
            // Slice C (target-arrival check, observation only — no
            // re-dispatch, no learning loop): for PASS/CROSS/THROUGH
            // entries with a recorded target id, check whether the ball
            // has reached the named target entity in this frame.
            val targetRec = confirmedTargets.remove(id)
            if (targetRec != null && (targetRec.actionClass == ActionClass.PASS ||
                    targetRec.actionClass == ActionClass.CROSS ||
                    targetRec.actionClass == ActionClass.THROUGH)) {
                val targetEntity = currentFrame.entities.firstOrNull { it.id == targetRec.targetEntityId }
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
            // DEFECT 3 (DEFEND arrival, observation only — same pattern
            // as PASS_ARRIVED above, no re-dispatch, no learning loop):
            // for DEFEND entries with a recorded target defender, the
            // dispatch counts as DEFEND_ARRIVED when the defender is
            // within DEFEND_ARRIVAL_RADIUS_PX of the dispatched target
            // point, OR when the ball was won back (pre-frame we did
            // not have it, this frame we do — possession change). The
            // radius is 70 px, the same bar as PASS_ARRIVED: a defender
            // on the dispatched point, not a defender somewhere near it.
            // targetRec is null when the dispatch named no target
            // entity (then nothing is observed, same as a pass with no
            // target). A missing defender entity counts NOT_ARRIVED.
            if (targetRec != null && targetRec.actionClass == ActionClass.DEFEND) {
                val ballWonBack = (pre?.first?.hasBall == false) && currentFrame.hasBall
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
            // PerEngineCredit: attribute the judged outcome to the engine
            // that produced it. Uses `observed` (the policy macro verdict)
            // — the same signal that updates per-class reliability — not
            // the frame-effect verdict, so the two stay consistent.
            takeEngine(id)?.let { engine -> EngineCreditStore.recordOutcome(engine, observed) }
            RuntimeLogger.log(
                "FRAME_EFFECT actionId=$id effectConfirmed=$effect policyObserved=$observed " +
                    "preFrame=${if (pre != null) "present" else "missing"}",
                "FEEDBACK"
            )
            RuntimeLogger.log("${if (observed) "Macro_State_Correlation" else "Heuristic_Gesture_Failure"} actionId=$id", "FEEDBACK")
        }
    }
    // D3 rebase merge (live 8e550c43): reset() clears BOTH live's
    // actionEngines (PerEngineCredit) AND the hybrid's confirmedTargets
    // + arrival counters — neither reset is lost.
    @Synchronized fun reset() { pending.clear(); confirmedPreFrames.clear(); confirmedTargets.clear(); actionEngines.clear(); policy.reset(); dispatched = 0; macroObserved = 0; heuristicFailure = 0; effectConfirmedCount = 0; effectFailedCount = 0; passArrivedCount = 0; passNotArrivedCount = 0; defendArrivedCount = 0; defendNotArrivedCount = 0; expiredUnconfirmed.clear(); expiredUnconfirmedCount = 0 }
    @Synchronized fun diagnostics(): Map<String, Any> = mapOf("dispatched" to dispatched,
        "macroObserved" to macroObserved, "heuristicFailure" to heuristicFailure,
        "effectConfirmed" to effectConfirmedCount, "effectFailed" to effectFailedCount,
        "passArrived" to passArrivedCount, "passNotArrived" to passNotArrivedCount,
        "defendArrived" to defendArrivedCount, "defendNotArrived" to defendNotArrivedCount,
        // NEXT-FIX (2026-11-29): trainedSlots (item 4 — the RDL
        // snapshot already had it, the periodic AOV dump did not) +
        // trainingDone + the expired-unconfirmed counts (item 5).
        "trainedSlots" to ControlMappingTrainer.trainedSlots(),
        "trainingDone" to ControlMappingTrainer.isTrainingDone(),
        "expiredUnconfirmed" to expiredUnconfirmedCount,
        "expiredByClass" to expiredUnconfirmed.toMap(),
        "pending" to pending.size, "evidenceKind" to "macro-state-correlation-not-internal-success")
}
