package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * L5 — Frame-Effect Verifier (FrameEffectVerifier).
 *
 * Gap (Q63-2 PARTIAL / Q-N5-3): dispatches were fire-and-forget — the
 * outcome verifier reported 0 confirmed successful gestures and one
 * accepted dispatch was never observed executing.
 *
 * Contract: in = dispatched actionId + pre/post frames; out =
 * `effectConfirmed=<bool>` per actionId; caller = ActionOutcomeVerifier
 * (its verify() pass, beside the OutcomePolicy macro-state verdict);
 * consumer = GestureExecutionAuthority.recordEffectObserved (the effect
 * record the loop's cooling reads) + the log.
 *
 * This is a small-region frame compare in the literal sense: it compares
 * the ball's pre/post displacement (and ownership/hasBall flips) between
 * the frame the dispatch was recorded on and the frame the verifier is
 * judging. Thresholds are per action class, because a MOVE only has to
 * move the ball while a PASS has to change who has it:
 *   PASS/SHOT/CROSS: owner changed, hasBall flipped, or ball moved > 8px
 *   MOVE/EVADE:      ball moved > 2px (the carrier moved)
 *   KEEPER/DEFEND:   ball moved > 4px or hasBall flipped (the threat moved)
 *   NONE/null:       ball moved > 2px or owner changed (no class to judge)
 * A non-finite ball coordinate on either side reads as no effect, never
 * as a confirmed one. The policy verdict is NOT replaced: the verifier
 * reports `effectConfirmed` AND the policy verdict side by side, and the
 * effect record takes the conjunction — a dispatch counts as observed
 * only when both the macro state and the frame delta agree it moved.
 * When they disagree the FRAME_EFFECT line names the split, so the next
 * log-proof round can tell a policy miss from a frame miss.
 *
 * Pure Kotlin (no Android): pinned in the batch-1 harness (group 20).
 */
object FrameEffectVerifier {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "FrameEffectVerifier")

    /**
     * Honest separated telemetry verdict:
     * - [visualMotionObserved]: ambient ball/state delta (diagnostic only; NEVER causal proof).
     * - [causalEffectConfirmed]: action-specific directional/entity/cursor/possession evidence
     *   consistent with the dispatched gesture.
     */
    data class EffectEvidence(
        val visualMotionObserved: Boolean,
        val causalEffectConfirmed: Boolean,
        val reason: String
    )

    fun effectConfirmed(pre: RuntimeFrame, post: RuntimeFrame, actionClass: ActionClass?): Boolean {
        if (!pre.ballX.isFinite() || !pre.ballY.isFinite() ||
            !post.ballX.isFinite() || !post.ballY.isFinite()
        ) return false
        val moved = hypot(
            (post.ballX - pre.ballX).toDouble(),
            (post.ballY - pre.ballY).toDouble()
        ).toFloat()
        val ownerChanged = pre.ownerId != post.ownerId
        val possessionFlipped = pre.hasBall != post.hasBall
        return when (actionClass) {
            ActionClass.PASS, ActionClass.SHOT, ActionClass.CROSS, ActionClass.THROUGH ->
                ownerChanged || possessionFlipped || moved > 8f
            ActionClass.MOVE, ActionClass.EVADE ->
                moved > 2f
            ActionClass.KEEPER, ActionClass.DEFEND,
            ActionClass.TACKLE, ActionClass.PRESSURE_CALL -> moved > 4f || possessionFlipped
            ActionClass.NONE, ActionClass.SWITCH, null -> moved > 2f || ownerChanged
        }
    }

    /**
     * Evaluates both raw visual motion AND action-specific causal evidence against the
     * actual dispatched [request]. Ambient 2-8px ball drift alone is NEVER promoted to
     * [EffectEvidence.causalEffectConfirmed].
     */
    fun evaluate(
        pre: RuntimeFrame,
        post: RuntimeFrame,
        request: com.assistant.execution.ExecutionRequest?,
        actionClass: ActionClass? = request?.actionClass
    ): EffectEvidence {
        val visualMotion = effectConfirmed(pre, post, actionClass)
        if (!pre.ballX.isFinite() || !pre.ballY.isFinite() ||
            !post.ballX.isFinite() || !post.ballY.isFinite()
        ) {
            return EffectEvidence(visualMotionObserved = false, causalEffectConfirmed = false, reason = "non-finite-ball")
        }

        val ownerChanged = pre.ownerId != post.ownerId
        val possessionFlipped = pre.hasBall != post.hasBall
        val wonBall = !pre.hasBall && post.hasBall

        // Intended unit vector from stroke or aimMotion target
        val rawDx = if (request != null) {
            val aim = request.aimMotion
            if (aim != null && aim.targetX.isFinite() && aim.targetY.isFinite() && aim.originX.isFinite() && aim.originY.isFinite()) {
                aim.targetX - aim.originX
            } else {
                request.endX - request.startX
            }
        } else 0f
        val rawDy = if (request != null) {
            val aim = request.aimMotion
            if (aim != null && aim.targetX.isFinite() && aim.targetY.isFinite() && aim.originX.isFinite() && aim.originY.isFinite()) {
                aim.targetY - aim.originY
            } else {
                request.endY - request.startY
            }
        } else 0f
        val intentLen = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat()
        val hasIntentDir = intentLen.isFinite() && intentLen > 1f
        val intentUx = if (hasIntentDir) rawDx / intentLen else 0f
        val intentUy = if (hasIntentDir) rawDy / intentLen else 0f

        return when (actionClass) {
            ActionClass.PASS, ActionClass.SHOT, ActionClass.CROSS, ActionClass.THROUGH -> {
                if (ownerChanged || possessionFlipped) {
                    return EffectEvidence(visualMotion, true, "possession-or-owner-change")
                }
                val dvx = post.ballVelocityXPerSecond - pre.ballVelocityXPerSecond
                val dvy = post.ballVelocityYPerSecond - pre.ballVelocityYPerSecond
                val impulse = hypot(dvx.toDouble(), dvy.toDouble()).toFloat()
                val postSpeed = hypot(post.ballVelocityXPerSecond.toDouble(), post.ballVelocityYPerSecond.toDouble()).toFloat()
                if (impulse.isFinite() && postSpeed.isFinite() && impulse >= 45f && postSpeed >= 65f) {
                    val aligned = if (hasIntentDir) {
                        ((post.ballVelocityXPerSecond / postSpeed) * intentUx +
                            (post.ballVelocityYPerSecond / postSpeed) * intentUy) >= 0.45f
                    } else true
                    if (aligned) {
                        return EffectEvidence(visualMotion, true, "ball-impulse-aligned")
                    }
                }
                EffectEvidence(visualMotion, false, if (visualMotion) "ambient-ball-drift-only" else "no-ball-release")
            }

            ActionClass.MOVE, ActionClass.EVADE -> {
                val actorId = pre.ownerId.takeIf { pre.hasBall && it != null } ?: pre.cursorId ?: pre.defenderId
                val preActor = if (actorId != null) pre.entities.firstOrNull { it.id == actorId } else null
                val postActor = if (preActor != null) {
                    resolvePostEntity(
                        post, preActor, actorId,
                        listOf(post.ownerId.takeIf { post.hasBall }, post.cursorId, post.defenderId)
                    )
                } else null
                if (preActor != null && postActor != null) {
                    val mdx = postActor.x - preActor.x
                    val mdy = postActor.y - preActor.y
                    val mdist = hypot(mdx.toDouble(), mdy.toDouble()).toFloat()
                    if (mdist.isFinite() && mdist >= 3.5f) {
                        val aligned = if (hasIntentDir) {
                            ((mdx / mdist) * intentUx + (mdy / mdist) * intentUy) >= 0.40f
                        } else true
                        if (aligned) {
                            return EffectEvidence(visualMotion, true, "carrier-moved-aligned")
                        }
                    }
                }
                EffectEvidence(visualMotion, false, if (visualMotion) "ball-drift-without-aligned-carrier-move" else "no-carrier-move")
            }

            ActionClass.KEEPER -> {
                if (wonBall) {
                    return EffectEvidence(visualMotion, true, "keeper-won-possession")
                }
                val preGk = pre.entities.firstOrNull { it.teammate && it.isGoalkeeper }
                val postGk = post.entities.firstOrNull { it.teammate && it.isGoalkeeper }
                if (preGk != null && postGk != null) {
                    val gdx = postGk.x - preGk.x
                    val gdy = postGk.y - preGk.y
                    val gdist = hypot(gdx.toDouble(), gdy.toDouble()).toFloat()
                    if (gdist.isFinite() && gdist >= 3.0f) {
                        val aligned = if (hasIntentDir) {
                            ((gdx / gdist) * intentUx + (gdy / gdist) * intentUy) >= 0.30f
                        } else true
                        if (aligned) {
                            return EffectEvidence(visualMotion, true, "keeper-lunge-observed")
                        }
                    }
                }
                val preSpeed = hypot(pre.ballVelocityXPerSecond.toDouble(), pre.ballVelocityYPerSecond.toDouble()).toFloat()
                val postSpeed = hypot(post.ballVelocityXPerSecond.toDouble(), post.ballVelocityYPerSecond.toDouble()).toFloat()
                if (preSpeed >= 60f && postSpeed >= 40f) {
                    val dvx = post.ballVelocityXPerSecond - pre.ballVelocityXPerSecond
                    val dvy = post.ballVelocityYPerSecond - pre.ballVelocityYPerSecond
                    val deltaV = hypot(dvx.toDouble(), dvy.toDouble()).toFloat()
                    val vDot = (pre.ballVelocityXPerSecond * post.ballVelocityXPerSecond +
                        pre.ballVelocityYPerSecond * post.ballVelocityYPerSecond) / (preSpeed * postSpeed)
                    if (deltaV >= 65f && vDot < 0.25f) {
                        return EffectEvidence(visualMotion, true, "shot-deflected")
                    }
                }
                EffectEvidence(visualMotion, false, if (visualMotion) "ambient-ball-motion-no-keeper-response" else "no-keeper-response")
            }

            ActionClass.DEFEND, ActionClass.TACKLE, ActionClass.PRESSURE_CALL -> {
                if (wonBall) {
                    return EffectEvidence(visualMotion, true, "possession-won")
                }
                val defId = pre.defenderId ?: pre.cursorId
                val preDef = if (defId != null) pre.entities.firstOrNull { it.id == defId } else null
                val postDef = if (preDef != null) {
                    resolvePostEntity(post, preDef, defId, listOf(post.defenderId, post.cursorId))
                } else null
                if (preDef != null && postDef != null) {
                    val preDist = hypot((pre.ballX - preDef.x).toDouble(), (pre.ballY - preDef.y).toDouble()).toFloat()
                    val postDist = hypot((post.ballX - postDef.x).toDouble(), (post.ballY - postDef.y).toDouble()).toFloat()
                    if (preDist - postDist >= 4.0f) {
                        return EffectEvidence(visualMotion, true, "defender-closed-gap")
                    }
                }
                EffectEvidence(visualMotion, false, if (visualMotion) "ambient-ball-drift-no-close" else "no-defensive-response")
            }

            ActionClass.SWITCH -> {
                val cursorSwitched = pre.cursorId != null && post.cursorId != null && pre.cursorId != post.cursorId
                EffectEvidence(visualMotion, cursorSwitched, if (cursorSwitched) "cursor-switched" else "cursor-unchanged")
            }

            ActionClass.NONE, null -> {
                val changed = ownerChanged || possessionFlipped
                EffectEvidence(visualMotion, changed, if (changed) "state-changed" else "unclassified-no-causal-proof")
            }
        }
    }

    private fun resolvePostEntity(
        post: RuntimeFrame,
        preEntity: com.assistant.runtime.RuntimeEntity,
        preferredId: Int?,
        fallbackIds: List<Int?>
    ): com.assistant.runtime.RuntimeEntity? {
        if (preferredId != null) {
            post.entities.firstOrNull { it.id == preferredId }?.let { return it }
        }
        for (fid in fallbackIds) {
            if (fid == null) continue
            val match = post.entities.firstOrNull {
                it.id == fid && it.teammate == preEntity.teammate && !it.isGoalkeeper
            }
            if (match != null &&
                hypot((match.x - preEntity.x).toDouble(), (match.y - preEntity.y).toDouble()) <= 48.0
            ) {
                return match
            }
        }
        var nearest: com.assistant.runtime.RuntimeEntity? = null
        var bestDist = 36.0
        for (e in post.entities) {
            if (e.teammate != preEntity.teammate || e.isGoalkeeper) continue
            val d = hypot((e.x - preEntity.x).toDouble(), (e.y - preEntity.y).toDouble())
            if (d <= bestDist) {
                bestDist = d
                nearest = e
            }
        }
        return nearest
    }
}
