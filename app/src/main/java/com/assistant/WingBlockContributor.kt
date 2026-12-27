package com.assistant

import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*

object WingBlockContributor : GameplayContributor {
    override val engineName = "WingBlock"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "WingBlock",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && frame.opponentCount > 0

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        if (frame.opponentCount <= 0) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val w = if (world.captureWidth > 0f) world.captureWidth else com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val h = if (world.captureHeight > 0f) world.captureHeight else com.assistant.vision.CameraProfile.captureHeightOrFallback()
        if (w <= 0f || h <= 0f) return null

        val carrier = frame.entities.filter { !it.teammate }
            .minByOrNull { e -> hypot(e.x - world.ball.x, e.y - world.ball.y) }
        val carrierDist = carrier?.let { e -> hypot(e.x - world.ball.x, e.y - world.ball.y) } ?: Float.MAX_VALUE
        val wx: Float
        val wy: Float
        val wvx: Float
        val wvy: Float
        if (carrier != null && carrierDist <= BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE) {
            wx = carrier.x
            wy = carrier.y
            wvx = carrier.velocityXPerSecond
            wvy = carrier.velocityYPerSecond
        } else {
            wx = world.ball.x
            wy = world.ball.y
            wvx = world.ball.vxPerSec
            wvy = world.ball.vyPerSec
        }

        val attackSign = if (world.attackDirection < 0) -1f else 1f
        val inOwnThird = if (attackSign > 0) wx < w / 3f else wx > 2f * w / 3f
        val inOwnHalf = if (attackSign > 0) wx < w / 2f else wx > w / 2f
        val flankAdvantage = when {
            wy < h * 0.15f -> frame.leftWingAdvantage
            wy > h * 0.85f -> frame.rightWingAdvantage
            else -> 0f
        }
        val overloadedFlank = flankAdvantage < 0f
        if (!inOwnThird && !(overloadedFlank && inOwnHalf)) return null

        val result = WingBlockEngine.calculateWingBlockVector(
            wingerX = wx,
            wingerY = wy,
            wingerVx = wvx,
            wingerVy = wvy,
            pitchHeight = h
        ) ?: return null

        return com.assistant.runtime.ActionIntent(
            intent = com.assistant.runtime.ActionIntentType.BLOCK,
            actionClass = ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = 1.0f,
            authority = 1.0f,
            targetX = result.targetX.coerceIn(0f, w),
            targetY = result.targetY.coerceIn(0f, h),
            durationHintMs = 30L,
            actionPhase = world.controlledPlayer?.actionPhase ?: com.assistant.runtime.ActionPhase.UNKNOWN,
            expectedEffect = "wing-block-cross-lane"
        ).toContribution()
    }
}
