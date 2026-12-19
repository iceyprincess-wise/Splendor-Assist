package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*


import kotlin.math.atan2

import kotlin.math.cos







import kotlin.math.sin















object DefenseAuthorityContributor : GameplayContributor {
    override val engineName = "DefenseAuthority"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "DefenseAuthority",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && frame.defenderDensity > 0f

    /**
     * D12 CAP (2026-11-29): when no input is measured from this
     * frame, the authority can never exceed this — 0.54, deliberately
     * just below MarkingContributor's 0.55 — so invented numbers can
     * never outrank real marking. The contributor must never again
     * reach authority 1.0 on fabricated inputs.
     */
    const val AUTHORITY_CAP_UNMEASURED = 0.54f

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        // No68-D-D8: no presence gate. defenderDensity is the opponent
        // share (FrameAssembler: opponents / players), so 0 means no
        // opponent is visible at all — yet the old code still built a
        // DEFEND claim from vision confidence alone (authority up to
        // ~0.79 at confidence 0.9) that could outrank BallPress and win
        // arbitration with nothing to defend against.
        if (frame.defenderDensity <= 0f) return null

        // D12 — MEASURED INPUTS ONLY (2026-11-29). The old code
        // fabricated all four evaluate() inputs from defenderDensity
        // and vision confidence: distance = (1-density)*500, strength
        // = density*100, recovery = confidence*10. defenderDensity is
        // the opponent share (FrameAssembler: opponents / players) —
        // not a distance, not a strength, not a recovery — yet the
        // contributor could reach authority 1.0 on those numbers.
        // - distance: nearest teammate to the ball, measured from
        //   frame entities in px. Fallback is the tracked world-store
        //   defender distance (a tracked measurement, not a
        //   fabrication). Unknown only when neither exists.
        // - strength: local numbers near the ball — teammates vs
        //   opponents within 30% of capture height, as a 0..100 share.
        // - recovery: goal-side cover — the share of teammates
        //   goal-side of the ball (the recovery shape, measured from
        //   entities; attackSign mirrors BeastTackleEngine).
        // - retention: bestLaneConfidence*10 — already a measured
        //   lane confidence, kept.
        // When nothing is measured, the inputs go neutral (far
        // distance, 50/50 numbers, mid recovery) AND the authority is
        // capped at AUTHORITY_CAP_UNMEASURED (0.54, below marking).
        var defX: Float? = null
        var defY: Float? = null
        val attackSign = if (frame.attackDirection < 0) -1f else 1f
        val teammates = frame.entities.filter { it.teammate }
        val opponents = frame.entities.filter { !it.teammate }
        val nearestTeammateDist = teammates.minOfOrNull { t ->
            hypot(t.x - frame.ballX, t.y - frame.ballY)
        }?.coerceIn(0f, 1200f)
        var distance = nearestTeammateDist
        var worldStoreFound = false

        try {
            val defState = Phase3WorldStateStore.current().defender
            if (defState.found && defState.distanceToAttacker < Float.MAX_VALUE) {
                // Tracked defender position is real and always usable
                // for the containment target, whichever source supplied
                // the distance. The distance itself falls back to the
                // world store only when no teammate entity measured it.
                val trackedDef = defState.defender
                if (trackedDef != null) {
                    defX = trackedDef.x
                    defY = trackedDef.y
                }
                if (distance == null) {
                    distance = defState.distanceToAttacker.coerceIn(0f, 1200f)
                    worldStoreFound = true
                }
            }
        } catch (_: Throwable) {
            // World state store fallback
        }

        val measured = nearestTeammateDist != null || worldStoreFound
        val nearRadius = 0.30f * frame.captureHeight.coerceAtLeast(1f)
        val oursNear = teammates.count { t ->
            hypot(t.x - frame.ballX, t.y - frame.ballY) <= nearRadius
        }
        val theirsNear = opponents.count { e ->
            hypot(e.x - frame.ballX, e.y - frame.ballY) <= nearRadius
        }
        val nearTotal = oursNear + theirsNear
        val strength = if (nearTotal > 0) (100f * oursNear / nearTotal).toInt().coerceIn(0, 100) else 50
        val goalSide = teammates.count { t -> (t.x - frame.ballX) * attackSign < 0f }
        val recovery = if (teammates.isNotEmpty()) 10f * goalSide / teammates.size else 5f
        val retention = frame.bestLaneConfidence * 10f
        val effDistance = distance ?: 1200f

        val r = DefenseAuthorityEngine.evaluate(effDistance, strength, recovery, retention)

        // Rescaled authority math: maps 0..10 score spectrum cleanly to 0.0..1.0 range
        val normalizedContainment = r.containment / 10f
        val normalizedInterception = r.interception / 10f
        val rawAuthority = (normalizedContainment * 0.5f) + (normalizedInterception * 0.5f)
        // D12: unmeasured inputs can never outrank real marking (0.55).
        val authority = rawAuthority.coerceIn(0.10f, 1.0f)
            .let { if (measured) it else minOf(it, AUTHORITY_CAP_UNMEASURED) }

        val ballX = frame.ballX
        val ballY = frame.ballY

        val targetX: Float
        val targetY: Float

        if (r.containment > r.interception) {
            // Containment positioning: vector goal-side using defender coordinates when present
            // Positive user attack points right, so our own goal is the left edge.
            // Low-confidence inference preserves the historical left-edge target.
            val attackDirection = AttackAxisModel.directionIfConfident()
            val fallbackGoalX = 0f
            val goalX = if (attackDirection > 0) fallbackGoalX else if (attackDirection < 0) com.assistant.vision.CameraProfile.captureWidthOrFallback() else fallbackGoalX
            // No68-D-D9: was a hardcoded 540f. On the 720-high fallback
            // that is 0.75h; on the live 640-high capture it is 0.84h —
            // in neither space is it the goal line. Use the detected
            // goal's real centre (frame.goalCenterY, carried from the
            // goal detector via FrameAssembler) and fall back to the
            // vertical centre of the capture when no goal is detected.
            val goalY = if (frame.goalDetected) frame.goalCenterY
                else com.assistant.vision.CameraProfile.captureHeightOrFallback() * 0.5f
            val refX = defX ?: ballX
            val refY = defY ?: ballY

            val dx = (goalX - refX).toDouble()
            val dy = (goalY - refY).toDouble()
            val angle = atan2(dy, dx)
            val containOffset = 60f + ((1f - (effDistance / 1200f)) * 40f)

            targetX = (refX + cos(angle).toFloat() * containOffset).coerceIn(0f, com.assistant.vision.CameraProfile.captureWidthOrFallback())
            targetY = (refY + sin(angle).toFloat() * containOffset).coerceIn(0f, com.assistant.vision.CameraProfile.captureHeightOrFallback())
        } else {
            // Direct press / interception targeting
            targetX = ballX
            targetY = ballY
        }

        return EngineContribution(
            engineName,
            ActionClass.DEFEND,
            targetX,
            targetY,
            authority,
            frame.confidence,
            32L
        )
    }
}

/* ========
DefenseContributor
======== */
