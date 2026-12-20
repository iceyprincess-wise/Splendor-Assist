package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object BallTrajectoryPredictor {

    data class Prediction(
        val currentX:Float=0f,
        val currentY:Float=0f,
        val velocityX:Float=0f,
        val velocityY:Float=0f,
        val predictedX:Float=0f,
        val predictedY:Float=0f,
        val speed:Float=0f,
        // Batch-trajectory (A): validity. False on the frame a bounce /
        // deflection is detected (the displacement straddles the impact,
        // so the velocity mixes pre- and post-bounce motion) and whenever
        // the ball is not observed. Readers that ignore it see the same
        // conservative values as before (velocity / speed zeroed on the
        // invalid frame, predicted = current). Readers that check it know
        // when the prediction is fresh vs stale.
        val valid:Boolean=false,
        // Item 15 (Letter B): the old deflection flag is gone.
        // It carried no information beyond valid=false on the same
        // frame, and no reader ever needed to distinguish "deflected"
        // from "unobserved" — both mean "don't trust this prediction".
        // MotionTracker's LOCAL deflection decision (zero the velocity,
        // re-anchor) is untouched.
        // Curve fix (R2/curved-shot keeper fix, 2026-11-24):
        // lateral acceleration, px/frame^2, averaged over two frames
        // by MotionTracker (see its field note). RAW value: not
        // clamped and not deadbanded here — every consumer must read
        // it through GoalBoundBallEngine.curvedXAt, the single choke
        // point for the deadband + clamp. 0 when the history is short,
        // on a deflection frame, or when the ball is not observed.
        // The linear predictedX/predictedY are untouched: no existing
        // reader's numbers move.
        val accelerationX:Float=0f,
        val accelerationY:Float=0f,
        // LIGHTWEIGHT-2E (vision upgrade 1a): physical ball speed.
        // speed is px/frame; speedPxPerSec uses the MEASURED
        // inter-frame gap (MotionTracker, B6 pattern) — never a guessed
        // fps. speedMetresPerSec needs pxToMetreScale (0 = unknown,
        // calibrated from a detected goal span in a later stage — until
        // then it stays 0 and only px/s is live). lastKickSpeedMs is
        // the m/s speed at the last detected kick (sudden velocity
        // jump, MotionTracker) — 0 until a kick is seen AND the scale
        // is known. All default 0 = today's behaviour.
        val speedPxPerSec:Float=0f,
        val speedMetresPerSec:Float=0f,
        val lastKickSpeedMs:Float=0f
    )

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "BallTrajectoryPredictor",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 0.5f
    )

    @Volatile private var latest=Prediction()

    // LIGHTWEIGHT-2E (1a): px -> metre scale, set by VisionCore from a
    // detected goal span (real goal width 7.32 m / span px). 0f =
    // unknown — m/s fields stay 0 until calibrated. Volatile: written
    // by the vision thread, read by keeper/passing threads.
    @Volatile var pxToMetreScale:Float = 0f

    fun update(
        currentX:Float,
        currentY:Float,
        velocityX:Float,
        velocityY:Float,
        predictedX:Float,
        predictedY:Float,
        speed:Float,
        valid:Boolean=false,
        accelerationX:Float=0f,
        accelerationY:Float=0f,
        speedPxPerSec:Float=0f,
        speedMetresPerSec:Float=0f,
        lastKickSpeedMs:Float=0f
    ){
        latest=Prediction(
            currentX,
            currentY,
            velocityX,
            velocityY,
            predictedX,
            predictedY,
            speed,
            valid,
            accelerationX,
            accelerationY,
            speedPxPerSec,
            speedMetresPerSec,
            lastKickSpeedMs
        )
    }

    fun current():Prediction=latest
}

/* ========
BlockedLanePredictionEngine
======== */
