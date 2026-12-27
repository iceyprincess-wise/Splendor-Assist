package com.assistant

import com.assistant.vision.CameraProfile

/**
 * External Smart Assist correction helper wrapping native_sa_corrector.c.
 *
 * Uses ThreadLocal zero-filled output buffers and finite checks so concurrent calls
 * can never leak stale results or race across threads.
 */
object SmartAssistUltimateCorrectorEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "SmartAssistUltimateCorrectorEngine")

    private val outPass = ThreadLocal.withInitial { FloatArray(3) }
    private val outShot = ThreadLocal.withInitial { FloatArray(4) }
    private val outCross = ThreadLocal.withInitial { FloatArray(4) }
    private val outKeeper = ThreadLocal.withInitial { FloatArray(3) }

    fun correctPass(
        ballX: Float,
        ballY: Float,
        intendedX: Float,
        intendedY: Float,
        receiverVx: Float,
        receiverVy: Float,
        nearestOpponentX: Float,
        nearestOpponentY: Float,
        pressure: Float
    ): SmartAssistCorrectionResult {
        val buf = outPass.get()!!
        buf.fill(0f)
        val applied = NativeBridge.nativeComputeSACorrectPass(
            ballX, ballY, intendedX, intendedY, receiverVx, receiverVy,
            nearestOpponentX, nearestOpponentY, pressure,
            CameraProfile.captureWidthOrFallback(), CameraProfile.captureHeightOrFallback(),
            buf
        )
        val valid = applied && buf[0].isFinite() && buf[1].isFinite() && buf[2].isFinite() &&
            !(buf[0] == 0f && buf[1] == 0f && buf[2] == 0f)
        return if (valid) SmartAssistCorrectionResult(buf[0], buf[1], buf[2], true)
        else SmartAssistCorrectionResult(intendedX, intendedY, 0f, false)
    }

    fun correctShot(
        ballX: Float,
        ballY: Float,
        goalLeftX: Float,
        goalRightX: Float,
        goalTopY: Float,
        goalBottomY: Float,
        goalkeeperX: Float,
        goalkeeperVisible: Boolean,
        goalDetected: Boolean
    ): SmartAssistCorrectionResult {
        val buf = outShot.get()!!
        buf.fill(0f)
        val applied = NativeBridge.nativeComputeSACorrectShot(
            ballX, ballY, goalLeftX, goalRightX, goalTopY, goalBottomY,
            goalkeeperX, goalkeeperVisible, goalDetected,
            CameraProfile.captureWidthOrFallback(), CameraProfile.captureHeightOrFallback(),
            buf
        )
        val valid = applied && buf[0].isFinite() && buf[1].isFinite() && buf[2].isFinite() &&
            !(buf[0] == 0f && buf[1] == 0f && buf[2] == 0f)
        return if (valid) SmartAssistCorrectionResult(buf[0], buf[1], buf[2], true)
        else SmartAssistCorrectionResult(ballX, ballY, 0f, false)
    }

    fun correctCross(
        ballX: Float,
        ballY: Float,
        receiverX: Float,
        receiverY: Float,
        receiverVx: Float,
        receiverVy: Float,
        goalCenterX: Float,
        goalCenterY: Float,
        laneScore: Float
    ): SmartAssistCorrectionResult {
        val buf = outCross.get()!!
        buf.fill(0f)
        val applied = NativeBridge.nativeComputeSACorrectCross(
            ballX, ballY, receiverX, receiverY, receiverVx, receiverVy,
            goalCenterX, goalCenterY, laneScore,
            CameraProfile.captureWidthOrFallback(), CameraProfile.captureHeightOrFallback(),
            buf
        )
        val valid = applied && buf[0].isFinite() && buf[1].isFinite() && buf[2].isFinite() &&
            !(buf[0] == 0f && buf[1] == 0f && buf[2] == 0f)
        return if (valid) SmartAssistCorrectionResult(buf[0], buf[1], buf[2], true)
        else SmartAssistCorrectionResult(receiverX, receiverY, 0f, false)
    }

    fun correctKeeper(
        ballX: Float,
        ballY: Float,
        goalLeftX: Float,
        goalRightX: Float,
        goalTopY: Float,
        goalBottomY: Float,
        goalConfidence: Float = 0f
    ): SmartAssistCorrectionResult {
        val buf = outKeeper.get()!!
        buf.fill(0f)
        val applied = NativeBridge.nativeComputeSACorrectKeeper(
            ballX, ballY, goalLeftX, goalRightX, goalTopY, goalBottomY,
            CameraProfile.captureWidthOrFallback(), CameraProfile.captureHeightOrFallback(),
            buf
        )
        val valid = applied && buf[0].isFinite() && buf[1].isFinite() &&
            !(buf[0] == 0f && buf[1] == 0f && buf[2] == 0f)
        return if (valid) SmartAssistCorrectionResult(buf[0], buf[1], goalConfidence.coerceIn(0f, 1f), true)
        else SmartAssistCorrectionResult(ballX, ballY, 0f, false)
    }
}
