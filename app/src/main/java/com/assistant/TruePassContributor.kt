package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.hypot

/**
 * TruePassContributor (moved here by Phase T, T-13 — it used to sit as
 * an orphan block at the end of TrueCrossContributor.kt).
 *
 * Upgraded zero-allocation GameplayContributor.
 * - Uses direct indexed array loop over tracked players to eliminate GC allocations.
 * - Leverages TrueTargetPassingEngine.optimizeWithAdvancedTactics for run prediction
 *   and defender density offset.
 */
object TruePassContributor : GameplayContributor {
    override val engineName = "TruePass"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)

    // LIGHTWEIGHT-2E5: consumer weights for the 2E vision fields.
    // All default to today's behaviour (0f = no effect):
    // - identityConfidenceMin: receivers below this identity
    //   confidence are not accepted as the pass target.
    // - staminaWeight: authority falls as the receiver tires.
    // - facingWeight: authority falls as the pass goes against the
    //   carrier's facing (frame.carrierHeadingAtRelease, 0f = unset).
    @Volatile var identityConfidenceMin: Float = 0f
    @Volatile var staminaWeight: Float = 0f
    @Volatile var facingWeight: Float = 0f

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall || frame.viableLaneCount <= 0) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null } ?: return null
        // No68-A-D12: no67-D12 added the per-player lastSeenFrame filter
        // but left the scene itself unchecked — SceneTracker retains
        // tracks for 15 frames, so a stalled vision pipeline could feed
        // this contributor a stale scene whose players still pass the
        // per-player filter (they were seen in that old frame). Mirror
        // FrameAssembler's 0–250 ms freshness gate exactly.
        if (System.currentTimeMillis() - scene.timestamp !in 0L..250L) return null
        val players = scene.trackedPlayers
        val size = players.size

        // No68-A-D12: prefer the ACTUAL best-lane receiver.
        // FrameAssembler sets frame.passTargetId to the receiver of the
        // best viable lane — the player the lane graph chose. The old
        // code ignored it and took the nearest teammate to the (crossing)
        // pass target instead, which can be a different player standing
        // within 120 px of that target. Fall back to nearest only when
        // the id player is absent, stale, or the keeper.
        var bestReceiver: TrackedPlayer? = null
        var minDistance = Float.MAX_VALUE
        val targetId = frame.passTargetId
        if (targetId != null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.id == targetId && p.isUserTeam && !p.isGoalkeeper &&
                    p.lastSeenFrame == scene.frameNumber &&
                    p.identityConfidence >= identityConfidenceMin
                ) {
                    bestReceiver = p
                    minDistance = hypot(
                        (p.x - frame.passTargetX).toDouble(),
                        (p.y - frame.passTargetY).toDouble()
                    ).toFloat()
                    break
                }
            }
        }

        // The id receiver is normally ~40 px from the pass target (the
        // crossing target is the receiver shifted −40 in Y), so it is
        // inside the 120 px advanced-branch radius. If it ever is not
        // (the receiver sprinted between assembly and contribution),
        // do NOT lock in a receiver the advanced branch will reject —
        // drop it and let the nearest scan below pick the near teammate
        // the old code would have picked.
        if (bestReceiver != null && minDistance >= 120f) {
            bestReceiver = null
            minDistance = Float.MAX_VALUE
        }

        // Zero-allocation indexed loop
        if (bestReceiver == null) {
            for (i in 0 until size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber &&
                    p.identityConfidence >= identityConfidenceMin) {
                    val d = hypot((p.x - frame.passTargetX).toDouble(), (p.y - frame.passTargetY).toDouble()).toFloat()
                    if (d < minDistance) {
                        minDistance = d
                        bestReceiver = p
                    }
                }
            }
        }

        // No68-A-D13: the nearest fresh opponent to the receiver, for
        // the defender-aware escape offset. Without a real defender
        // position the old offset dodged to a fixed side and could move
        // the target TOWARD the defender; null means "no defender
        // known" and the engine skips the offset.
        var nearestDefender: TrackedPlayer? = null
        if (bestReceiver != null) {
            var minDefDistance = Float.MAX_VALUE
            for (i in 0 until size) {
                val p = players[i]
                if (!p.isUserTeam && p.lastSeenFrame == scene.frameNumber) {
                    val d = hypot((p.x - bestReceiver.x).toDouble(), (p.y - bestReceiver.y).toDouble()).toFloat()
                    if (d < minDefDistance) {
                        minDefDistance = d
                        nearestDefender = p
                    }
                }
            }
        }

        // Hybrid PassMode (slice B) decider: receiver speed >= the
        // existing RUN_DIRECTION_MIN threshold (50 px/s — the repo's
        // "really moving" bar, ThroughBallLaneAnalysisEngine) means the
        // pass is led INTO_SPACE along his run; slower means the ball
        // goes DIRECT_TO_TARGET onto him. No receiver = DIRECT.
        val receiverSpeed = if (bestReceiver != null) hypot(
            bestReceiver.velocityXPerSecond.toDouble(),
            bestReceiver.velocityYPerSecond.toDouble()
        ).toFloat() else 0f
        val mode = if (receiverSpeed >= ThroughBallLaneAnalysisEngine.RUN_DIRECTION_MIN_PX_PER_S)
            PassMode.INTO_SPACE else PassMode.DIRECT_TO_TARGET

        val r = if (bestReceiver != null && minDistance < 120f) {
            TrueTargetPassingEngine.optimizeWithAdvancedTactics(
                frame.ballX, frame.ballY,
                bestReceiver.x, bestReceiver.y,
                bestReceiver.velocityXPerSecond, bestReceiver.velocityYPerSecond,
                frame.defenderDensity,
                nearestDefender?.x, nearestDefender?.y,
                mode = mode
            )
        } else {
            // No67-D11: retention 1.0f — the fallback target is the real
            // pass target, not a fraction of the way there (at low
            // confidence the old fraction was a noise target ~30 px from
            // the ball). Authority is still confidence-shaped.
            TrueTargetPassingEngine.optimize(
                frame.ballX, frame.ballY,
                frame.passTargetX, frame.passTargetY,
                1.0f,
                mode = mode
            )
        }

        // Hybrid PassMode (slice B) race veto: if the nearest defender
        // wins the race to the corrected point, the lane is dead — veto
        // it (return null) instead of letting the engine's 25 px dodge
        // move the target into a defender. The dodge stays for the
        // non-vetoed case.
        if (bestReceiver != null && nearestDefender != null &&
            TrueTargetPassingEngine.defenderWinsRace(
                frame.ballX, frame.ballY,
                r.correctedX, r.correctedY,
                nearestDefender.x, nearestDefender.y,
                nearestDefender.velocityXPerSecond, nearestDefender.velocityYPerSecond
            )
        ) return null

        // LIGHTWEIGHT-2E5: stamina + facing terms. At the 0f defaults
        // both factors are 1.0 — authority is exactly today's value.
        // Stamina: a tired receiver lowers authority (fresh legs
        // preferred). Facing: a pass against the carrier's facing
        // lowers authority; skipped when carrierHeadingAtRelease is
        // 0f (unset). Alignment is cos(heading - passAngle), mapped
        // 0..1; headingRadians is atan2(velocityY, velocityX), the
        // same convention as the pass angle here.
        val staminaFactor = if (bestReceiver != null && staminaWeight > 0f) {
            1f - staminaWeight * (1f - bestReceiver.staminaEstimate)
        } else 1f
        val facingFactor = if (facingWeight > 0f && frame.carrierHeadingAtRelease != 0f) {
            val passAngle = atan2(
                (r.correctedY - frame.ballY).toDouble(),
                (r.correctedX - frame.ballX).toDouble()
            ).toFloat()
            val alignment = ((cos((frame.carrierHeadingAtRelease - passAngle).toDouble()) + 1.0) / 2.0).toFloat()
            1f - facingWeight * (1f - alignment)
        } else 1f
        val authority = ((1f - r.interceptionRisk) * frame.bestLaneConfidence.coerceAtLeast(0.3f) * staminaFactor * facingFactor).coerceIn(0f, 1f)

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.PASS,
            targetX = r.correctedX,
            targetY = r.correctedY,
            authority = authority,
            confidence = frame.confidence,
            durationHintMs = 45L,
            targetEntityId = bestReceiver?.id,
            mode = mode
        )
    }
}
