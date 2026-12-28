package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.ActionIntent
import com.assistant.runtime.ActionIntentType
import com.assistant.runtime.ActionPhase
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

object PassingContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "Passing", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "Passing"
    override val capabilities = setOf(EngineCapability.PASSING, EngineCapability.ATTACK)

    private const val CLOSE_PRESS_RADIUS_PX = 55f

    override fun fastGate(frame: RuntimeFrame): Boolean {
        if (!frame.trusted || !frame.hasBall) return false
        val ws = frame.worldState
        return if (ws != null) ws.passTarget.valid
        else (frame.passTargetX.isFinite() && frame.passTargetY.isFinite() &&
            (frame.passTargetId != null || frame.viableLaneCount > 0 || frame.passTargetX != 0f || frame.passTargetY != 0f) &&
            (frame.passTargetX != frame.ballX || frame.passTargetY != frame.ballY))
    }

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        if (!world.passTarget.valid) return null
        val rx = world.passTarget.targetX
        val ry = world.passTarget.targetY
        // Never double-fire on top of the user's own Pass press/tap.
        if ((frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)) != 0 ||
            UserIntentVision.isPassJustRequested(140L)
        ) return null

        // Zero-allocation nearest-defender check for instant one-touch release under press.
        var nearestDef = Float.MAX_VALUE
        val entities = frame.entities
        for (i in 0 until entities.size) {
            val e = entities[i]
            if (!e.teammate) {
                val d = hypot((e.x - world.ball.x).toDouble(), (e.y - world.ball.y).toDouble()).toFloat()
                if (d < nearestDef) nearestDef = d
            }
        }
        val widthScale = (world.captureWidth / 640f).coerceIn(0.6f, 2.0f)
        val closePressRadiusPx = CLOSE_PRESS_RADIUS_PX * widthScale
        val passDist = hypot((rx - world.ball.x).toDouble(), (ry - world.ball.y).toDouble()).toFloat()
        // Crisp eFootball pass release: short tap (20..26 ms) releases immediately instead of
        // charging the power bar for 45+ ms while getting tackled/dispossessed.
        val durationMs = when {
            nearestDef <= closePressRadiusPx -> 20L
            passDist <= 180f * widthScale -> 26L
            else -> 36L
        }
        val authority = world.passTarget.bestLaneConfidence.coerceIn(0f, 1f)

        return ActionIntent(
            intent = ActionIntentType.PASS,
            actionClass = ActionClass.PASS,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = rx,
            targetY = ry,
            durationHintMs = durationMs,
            targetEntityId = world.passTarget.receiverId,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "pass-to-receiver"
        ).toContribution()
    }
}
