package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame

object TrueShotContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "TrueShot", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "TrueShot"
    override val capabilities = setOf(EngineCapability.ATTACK)
    // No68-F-D10: trusted implies enabled (RuntimeFrame.trusted requires
    // enabled), so the +0.18 boost is unconditional, not conditional. The
    // value itself is unchanged (a tactical number, not re-tuned); only
    // the dead else-branch is gone.
    private const val ENABLED_BOOST = 0.18f

    private val scratchOut = ThreadLocal.withInitial { FloatArray(5) }

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && frame.goalDetected

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        if (!frame.goalDetected) return null
        if (frame.attackDirection != 0 && (frame.goalCenterX - frame.ballX) * frame.attackDirection <= 0f) return null
        val outBuffer = scratchOut.get()!!
        outBuffer.fill(0f)

        com.assistant.NativeBridge.nativeTrueShotCompute(
            frame.ballX, frame.ballY,
            frame.goalLeftX, frame.goalRightX,
            frame.goalTopY, frame.goalBottomY,
            frame.goalkeeperX, frame.goalkeeperVisible, frame.goalDetected,
            frame.defenderDensity,
            com.assistant.vision.CameraProfile.captureWidthOrFallback(),
            com.assistant.vision.CameraProfile.captureHeightOrFallback(),
            outBuffer
        )
        
        if (outBuffer[0] < 0.5f) return null // Invalid gate
        // Slice C: read the native onTarget signal — outBuffer[4] is
        // the native goalDetMask. If the native says no goal was
        // detected, the shot is invalid even if outBuffer[0] passed.
        if (outBuffer[4] < 0.5f) return null

        val boost = ENABLED_BOOST
        // B2-1 (item 23): align the duration hint to ShotTypeEngine — the
        // same rule ShotContributor already uses. The 30L literal matched
        // FINESSE only: close-range POWER wants 35L (this fired 5ms soft)
        // and keeper-stranded CHIP wants 25L (this fired 5ms long). Aim
        // stays the native outBuffer aim (B1's domain); duration only.
        val durationHintMs = ShotTypeEngine.select(frame, outBuffer[1], outBuffer[2])?.durationHintMs ?: 30L
        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.SHOT,
            targetX = outBuffer[1],
            targetY = outBuffer[2],
            authority = (outBuffer[3] + boost).coerceIn(0f, 1f),
            // No68-F-D19: same weakest-link rule as ShotContributor after
            // Q67-18 (D13) — a weak goal sighting must discount the shot,
            // not be trusted at full frame confidence.
            confidence = minOf(frame.confidence, frame.goalConfidence).coerceIn(0f, 1f),
            durationHintMs = durationHintMs
        )
    }
}
