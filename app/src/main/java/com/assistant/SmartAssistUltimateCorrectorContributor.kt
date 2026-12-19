package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.hypot

object SmartAssistUltimateCorrectorContributor : GameplayContributor {
    override val engineName = "SAUltimateCorrector"
    override val capabilities = setOf(
        EngineCapability.ATTACK,
        EngineCapability.PASSING,
        EngineCapability.DEFENSE,
        EngineCapability.KEEPER
    )

    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "SAUltimateCorrector",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false
    )

    override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted) return null
        val scene = SceneTracker.current()

        // SHOT Evaluation (only when detected goal is ahead along attack axis)
        val goalAhead = frame.goalDetected &&
            (frame.attackDirection == 0 || (frame.goalCenterX - frame.ballX) * frame.attackDirection > 0f)
        if (frame.hasBall && goalAhead) {
            val goalCX = (frame.goalLeftX + frame.goalRightX) * 0.5f
            val goalCY = (frame.goalTopY + frame.goalBottomY) * 0.5f
            val dist = hypot(
                (frame.ballX - goalCX).toDouble(),
                (frame.ballY - goalCY).toDouble()
            ).toFloat()
            val maxShotDist = if (frame.captureWidth > 0f) frame.captureWidth * 0.65f else 720f
            if (dist <= maxShotDist) {
                val c = SmartAssistUltimateCorrectorEngine.correctShot(
                    frame.ballX, frame.ballY,
                    frame.goalLeftX, frame.goalRightX,
                    frame.goalTopY, frame.goalBottomY,
                    frame.goalkeeperX, frame.goalkeeperVisible,
                    frame.goalDetected
                )

                if (!c.applied) return null
                return EngineContribution(
                    engine = engineName,
                    actionClass = ActionClass.SHOT,
                    targetX = c.correctedX,
                    targetY = c.correctedY,
                    authority = c.correctionStrength.coerceIn(0f, 1f),
                    confidence = frame.confidence,
                    durationHintMs = 28L
                )
            }
        }

        // PASS Evaluation
        if (frame.hasBall && frame.viableLaneCount > 0 && frame.passTargetX > 0f) {
            val players = scene.trackedPlayers
            var receiver: TrackedPlayer? = null
            var opponent: TrackedPlayer? = null
            var minReceiverDist = Float.MAX_VALUE
            var minOpponentDist = Float.MAX_VALUE

            val size = players.size
            for (i in 0 until size) {
                val p = players[i]
                val d = hypot((p.x - frame.passTargetX).toDouble(), (p.y - frame.passTargetY).toDouble()).toFloat()
                
                if (p.isUserTeam && !p.isGoalkeeper) {
                    if (d < minReceiverDist) {
                        minReceiverDist = d
                        receiver = p
                    }
                } else if (!p.isUserTeam) {
                    if (d < minOpponentDist) {
                        minOpponentDist = d
                        opponent = p
                    }
                }
            }

            val c = SmartAssistUltimateCorrectorEngine.correctPass(
                frame.ballX, frame.ballY,
                receiver?.x ?: frame.passTargetX,
                receiver?.y ?: frame.passTargetY,
                receiver?.velocityX ?: 0f,
                receiver?.velocityY ?: 0f,
                opponent?.x ?: frame.passTargetX,
                opponent?.y ?: frame.passTargetY,
                frame.defenderDensity
            )
            
            if (!c.applied) return null
            val authority = (c.correctionStrength * frame.bestLaneConfidence.coerceAtLeast(0.4f)).coerceIn(0f, 1f)
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.PASS,
                targetX = c.correctedX,
                targetY = c.correctedY,
                authority = authority,
                confidence = frame.confidence,
                durationHintMs = 38L
            )
        }

        // CROSS Evaluation
        if (frame.hasBall && frame.viableLaneCount > 0 && frame.bestLaneConfidence > 0f) {
            val players = scene.trackedPlayers
            var receiver: TrackedPlayer? = null
            var minReceiverDist = Float.MAX_VALUE

            val size = players.size
            for (i in 0 until size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper) {
                    val d = hypot((p.x - frame.passTargetX).toDouble(), (p.y - frame.passTargetY).toDouble()).toFloat()
                    if (d < minReceiverDist) {
                        minReceiverDist = d
                        receiver = p
                    }
                }
            }

            val goalCX = if (frame.goalDetected) (frame.goalLeftX + frame.goalRightX) * 0.5f else com.assistant.vision.CameraProfile.captureWidthOrFallback()
            val goalCY = if (frame.goalDetected) (frame.goalTopY + frame.goalBottomY) * 0.5f else frame.ballY

            val c = SmartAssistUltimateCorrectorEngine.correctCross(
                frame.ballX, frame.ballY,
                receiver?.x ?: frame.passTargetX,
                receiver?.y ?: frame.passTargetY,
                receiver?.velocityX ?: 0f,
                receiver?.velocityY ?: 0f,
                goalCX, goalCY,
                frame.bestLaneConfidence
            )

            if (!c.applied) return null
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.CROSS,
                targetX = c.correctedX,
                targetY = c.correctedY,
                authority = c.correctionStrength.coerceIn(0f, 1f),
                confidence = frame.confidence,
                durationHintMs = 40L
            )
        }

        // KEEPER Evaluation
        if (!frame.hasBall && frame.goalkeeperVisible) {
            val c = SmartAssistUltimateCorrectorEngine.correctKeeper(
                frame.ballX, frame.ballY,
                frame.goalLeftX, frame.goalRightX,
                frame.goalTopY, frame.goalBottomY, frame.goalConfidence
            )
            if (!c.applied) return null
            // SPLENDOR_P9_KPR_AUTHORITY: authority was c.correctionStrength,
            // which correctKeeper() fills with goalConfidence -- 0 whenever
            // the goal is not detected -- so weight was 0 and this keeper
            // positioning contribution was filtered out of arbitration
            // entirely (Patch 5 regression). The native correction is pure
            // geometry; authority is frame trust when it applied. The old
            // 0.92f constant is NOT restored (it was fabrication).
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.KEEPER,
                targetX = c.correctedX,
                targetY = c.correctedY,
                authority = frame.confidence.coerceIn(0f, 1f),
                confidence = frame.confidence,
                durationHintMs = 24L
            )
        }

        return null
    }
}
