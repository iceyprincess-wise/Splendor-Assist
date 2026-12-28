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

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val widthScale = (world.captureWidth / 640f).coerceIn(0.6f, 2.0f)
        val maxRangePx = 75f * widthScale

        var playerId: Int? = null
        var playerX = 0f
        var playerY = 0f
        var playerVx = 0f
        var playerVy = 0f
        var minDist = Float.MAX_VALUE

        val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
        val sceneFresh = scene != null && (System.currentTimeMillis() - scene.timestamp) in 0L..250L
        if (sceneFresh) {
            val players = scene!!.trackedPlayers
            for (i in 0 until players.size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper) {
                    val d = hypot((p.x - world.ball.x).toDouble(), (p.y - world.ball.y).toDouble()).toFloat()
                    if (d < minDist) {
                        minDist = d
                        playerId = p.id
                        playerX = p.x
                        playerY = p.y
                        playerVx = p.velocityX
                        playerVy = p.velocityY
                    }
                }
            }
        }

        // Fall back to frame.entities when SceneTracker is stale/empty or has no player in range.
        if (playerId == null || minDist > maxRangePx) {
            val entities = frame.entities
            val preferredId = frame.ownerId.takeIf { frame.hasBall } ?: frame.cursorId
            val preferred = if (preferredId != null) {
                entities.firstOrNull { it.id == preferredId && it.teammate && !it.isGoalkeeper }
            } else null
            val chosen = preferred?.takeIf {
                hypot((it.x - world.ball.x).toDouble(), (it.y - world.ball.y).toDouble()) <= maxRangePx
            } ?: entities
                .filter { it.teammate && !it.isGoalkeeper }
                .minByOrNull { hypot((it.x - world.ball.x).toDouble(), (it.y - world.ball.y).toDouble()) }
            if (chosen != null) {
                val d = hypot((chosen.x - world.ball.x).toDouble(), (chosen.y - world.ball.y).toDouble()).toFloat()
                if (d < minDist || playerId == null) {
                    minDist = d
                    playerId = chosen.id
                    playerX = chosen.x
                    playerY = chosen.y
                    playerVx = chosen.velocityX
                    playerVy = chosen.velocityY
                }
            }
        }

        if (playerId == null || minDist > maxRangePx) return null

        val result = SharpTouchTimingEngine.evaluateTiming(
            ballX = world.ball.x,
            ballY = world.ball.y,
            ballVx = frame.ballVelocityX,
            ballVy = frame.ballVelocityY,
            playerX = playerX,
            playerY = playerY,
            playerVx = playerVx,
            playerVy = playerVy
        )

        if (!result.executeNow && result.optimalFrameOffset != 1) {
            return null
        }

        val goalAhead = world.goal.detected && world.goal.inAttackDirection
        val action = when {
            frame.hasBall && goalAhead -> ActionClass.SHOT
            frame.hasBall -> {
                if (world.passTarget.viableLaneCount <= 0 || !world.passTarget.valid) return null
                ActionClass.PASS
            }
            else -> ActionClass.DEFEND
        }

        // Never double-fire on top of the user's own active Pass/Shoot request.
        if (action == ActionClass.PASS && (
                (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)) != 0 ||
                    UserIntentVision.isPassJustRequested(140L)
                )
        ) return null
        if (action == ActionClass.SHOT && (
                (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_SHOOT)) != 0 ||
                    UserIntentVision.isShootJustRequested(140L)
                )
        ) return null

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
        val durationHintMs = when {
            isDiscrete && result.executeNow -> antiLatency.cleanseDuration(62L, isDiscreteTap = true)
            isDiscrete -> antiLatency.cleanseDuration(66L, isDiscreteTap = true)
            else -> 68L
        }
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
            durationHintMs = durationHintMs,
            aimOriginX = playerX,
            aimOriginY = playerY,
            aimEntityId = playerId,
            targetEntityId = if (action == ActionClass.DEFEND) playerId else null,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "sharp-touch-${action.name.lowercase()}"
        ).toContribution()
    }
}

// Q68-49 (batch 5b): the trailing "FrameDropStabilizer" marker KDoc that
// used to sit here named a deleted class — removed, not moved. The class
// is gone; a KDoc naming it would send the next reader hunting for it.
