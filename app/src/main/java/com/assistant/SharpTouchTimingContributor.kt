package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.hypot

object SharpTouchTimingContributor : GameplayContributor {
    override val engineName = "SharpTouchTiming"
    override val capabilities = setOf(
        EngineCapability.ATTACK,
        EngineCapability.PASSING,
        EngineCapability.DEFENSE
    )
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "SharpTouchTiming",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.panic && frame.entities.isNotEmpty()

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!fastGate(frame)) return null

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null } ?: return null
        val players = scene.trackedPlayers
        val size = players.size

        var activePlayer: TrackedPlayer? = null
        var minDist = Float.MAX_VALUE

        for (i in 0 until size) {
            val p = players[i]
            // No68-I-D10: the keeper is not a sharp-touch actor — the old
            // scan took the nearest user-team player INCLUDING the keeper,
            // so a keeper-nearest frame emitted a PASS/SHOT/DEFEND from the
            // keeper's position. KickingPosture already excludes the keeper.
            if (p.isUserTeam && !p.isGoalkeeper) {
                val d = hypot((p.x - frame.ballX).toDouble(), (p.y - frame.ballY).toDouble()).toFloat()
                if (d < minDist) {
                    minDist = d
                    activePlayer = p
                }
            }
        }

        // Sharp-touch timing is only meaningful when the active player is actually
        // within striking/touch range of the ball (75 px at 640x288, not 180 px).
        if (activePlayer == null || minDist > 75f) return null

        val result = SharpTouchTimingEngine.evaluateTiming(
            ballX = frame.ballX,
            ballY = frame.ballY,
            ballVx = frame.ballVelocityX,
            ballVy = frame.ballVelocityY,
            playerX = activePlayer.x,
            playerY = activePlayer.y,
            playerVx = activePlayer.velocityX,
            playerVy = activePlayer.velocityY
        )

        // No68-I-D11: the old gate only returned null for optimalFrameOffset
        // > 1, so a frame the engine itself calls non-executable
        // (!executeNow, best frame NOW, ball beyond the sweet spot and
        // receding) still emitted a 0.3-authority contribution. Only two
        // cases may contribute: executeNow, or the touch is optimal next
        // frame (offset 1 — the 16 ms swipe lands on that frame).
        if (!result.executeNow && result.optimalFrameOffset != 1) {
            return null
        }

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val goalAhead = world.goal.detected && world.goal.inAttackDirection
        val action = when {
            frame.hasBall && goalAhead -> ActionClass.SHOT
            frame.hasBall -> {
                if (world.passTarget.viableLaneCount <= 0 || !world.passTarget.valid) return null
                ActionClass.PASS
            }
            else -> ActionClass.DEFEND
        }

        val targetX = when (action) {
            ActionClass.SHOT -> world.goal.centerX
            ActionClass.PASS -> world.passTarget.targetX
            else -> world.ball.x
        }
        val targetY = when (action) {
            ActionClass.SHOT -> world.goal.centerY
            ActionClass.PASS -> world.passTarget.targetY
            else -> world.ball.y
        }

        val isDiscrete = action == ActionClass.SHOT || action == ActionClass.PASS
        val cleanDur = antiLatency.cleanseDuration(
            (result.optimalFrameOffset * 16L).coerceAtLeast(16L),
            isDiscreteTap = isDiscrete
        )
        val authority = result.timingAuthority.coerceIn(0.45f, 0.78f)
        val intentType = when (action) {
            ActionClass.SHOT -> ActionIntentType.SHOT
            ActionClass.PASS -> ActionIntentType.PASS
            else -> ActionIntentType.FIRST_TOUCH
        }

        return ActionIntent(
            intent = intentType,
            actionClass = action,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = targetX,
            targetY = targetY,
            durationHintMs = cleanDur,
            targetEntityId = if (action == ActionClass.DEFEND) activePlayer.id else null,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "sharp-touch-${action.name.lowercase()}"
        ).toContribution()
    }
}

// Q68-49 (batch 5b): the trailing "FrameDropStabilizer" marker KDoc that
// used to sit here named a deleted class — removed, not moved. The class
// is gone; a KDoc naming it would send the next reader hunting for it.
