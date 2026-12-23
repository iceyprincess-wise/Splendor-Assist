package com.assistant

import com.assistant.runtime.ActionClass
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

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.passTargetX > 0f && frame.passTargetY > 0f

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val rx = frame.passTargetX
        val ry = frame.passTargetY
        if (rx <= 0f || ry <= 0f) return null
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
                val d = hypot((e.x - frame.ballX).toDouble(), (e.y - frame.ballY).toDouble()).toFloat()
                if (d < nearestDef) nearestDef = d
            }
        }
        val passDist = hypot((rx - frame.ballX).toDouble(), (ry - frame.ballY).toDouble()).toFloat()
        // Crisp eFootball pass release: short tap (20..26 ms) releases immediately instead of
        // charging the power bar for 45+ ms while getting tackled/dispossessed.
        val durationMs = when {
            nearestDef <= CLOSE_PRESS_RADIUS_PX -> 20L
            passDist <= 180f -> 26L
            else -> 36L
        }

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.PASS,
            targetX = rx,
            targetY = ry,
            authority = frame.bestLaneConfidence.coerceIn(0f, 1f),
            confidence = frame.confidence,
            durationHintMs = durationMs,
            targetEntityId = frame.passTargetId
        )
    }
}
