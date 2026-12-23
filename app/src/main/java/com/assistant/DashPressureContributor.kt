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

        // Resolve real outfield defender (defenderId -> cursorId -> nearest non-keeper
        // teammate to the ball) instead of misusing the goalkeeper's coordinates.
        val defender = frame.defenderId?.let { id ->
            frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper }
        } ?: frame.cursorId?.let { id ->
            frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper }
        } ?: frame.entities
            .filter { it.teammate && !it.isGoalkeeper }
            .minByOrNull { hypot(it.x - frame.ballX, it.y - frame.ballY) }
        val defX = defender?.x ?: (frame.ballX - 100f).coerceAtLeast(0f)
        val defY = defender?.y ?: frame.ballY

        // Opponent ball carrier = ball position (they have the ball)
        val oppX = frame.ballX
        val oppY = frame.ballY

        val screenW = com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val screenH = com.assistant.vision.CameraProfile.captureHeightOrFallback()
        val packed = OmnipotentDashPressureMatrix.computeHighAuthorityDefensiveVector(
            ballX  = frame.ballX,
            ballY  = frame.ballY,
            defX   = defX,
            defY   = defY,
            defHomeX = if (frame.homeFound) frame.homeX else screenW * 0.5f,
            defHomeY = if (frame.homeFound) frame.homeY else screenH * 0.5f,
            oppX   = oppX,
            oppY   = oppY,
            isPlayerHoldingPressure = (UserIntentVision.heldSlotMask() and UserIntentVision.slotBit(UserIntentVision.SLOT_DASH)) != 0,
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

        return EngineContribution(
            engine         = engineName,
            actionClass    = ActionClass.DEFEND,
            targetX        = tx.coerceAtLeast(0f),
            targetY        = ty.coerceAtLeast(0f),
            authority      = (frame.defenderDensity.coerceIn(0f, 1f) *
                com.assistant.StaminaEngine.pressScale(frame)).coerceIn(0f, 1f),
            confidence     = frame.confidence,
            durationHintMs = 42L,
            targetEntityId = defender?.id
        )
    }
}

/* ========
DefenseAuthorityContributor
======== */
