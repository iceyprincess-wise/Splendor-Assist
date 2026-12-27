package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*




























object DashPressureContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "DashPressure", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)
    override val engineName = "DashPressure"
    override val capabilities = setOf(EngineCapability.DEFENSE, EngineCapability.MOVEMENT)

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || frame.hasBall) return null
        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)

        // Resolve real outfield defender (defenderId -> cursorId -> nearest non-keeper
        // teammate to the ball) instead of misusing the goalkeeper's coordinates.
        val defender = frame.defenderId?.let { id ->
            frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper }
        } ?: frame.cursorId?.let { id ->
            frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper }
        } ?: frame.entities
            .filter { it.teammate && !it.isGoalkeeper }
            .minByOrNull { hypot(it.x - world.ball.x, it.y - world.ball.y) }
        val defX = defender?.x ?: (world.ball.x - 100f).coerceAtLeast(0f)
        val defY = defender?.y ?: world.ball.y

        // Opponent ball carrier = ball position (they have the ball)
        val oppX = world.ball.x
        val oppY = world.ball.y

        val screenW = if (world.captureWidth > 0f) world.captureWidth else com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val screenH = if (world.captureHeight > 0f) world.captureHeight else com.assistant.vision.CameraProfile.captureHeightOrFallback()
        val packed = OmnipotentDashPressureMatrix.computeHighAuthorityDefensiveVector(
            ballX  = world.ball.x,
            ballY  = world.ball.y,
            defX   = defX,
            defY   = defY,
            defHomeX = if (frame.homeFound) frame.homeX else screenW * 0.5f,
            defHomeY = if (frame.homeFound) frame.homeY else screenH * 0.5f,
            oppX   = oppX,
            oppY   = oppY,
            isPlayerHoldingPressure = (world.smartAssist.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_DASH)) != 0,
            joystickX = screenW * ControlMappingTrainer.joystickCenterX(),
            joystickY = screenH * ControlMappingTrainer.joystickCenterY(),
            offerEmergency = false,
            dragOutHeld = frame.dragOutHeld
        )

        val tx = OmnipotentDashPressureMatrix.unpackX(packed)
        val ty = OmnipotentDashPressureMatrix.unpackY(packed)
        if (!tx.isFinite() || !ty.isFinite()) return null
        if (tx <= 0f && ty <= 0f) return null
        if (OmnipotentDashPressureMatrix.lastDirectOfferAccepted) return null
        val authority = (world.defenderDensity.coerceIn(0f, 1f) *
            com.assistant.StaminaEngine.pressScale(frame)).coerceIn(0f, 1f)

        return ActionIntent(
            intent = ActionIntentType.PRESS,
            actionClass = ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = authority,
            authority = authority,
            targetX = tx.coerceAtLeast(0f),
            targetY = ty.coerceAtLeast(0f),
            durationHintMs = 42L,
            targetEntityId = defender?.id,
            actionPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = "dash-pressure-close-down"
        ).toContribution()
    }
}

/* ========
DefenseAuthorityContributor
======== */
