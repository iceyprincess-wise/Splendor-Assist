package com.assistant

import com.assistant.runtime.PassMode
import kotlin.math.*
import kotlin.math.hypot

object TrueCrossEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "TrueCrossEngine")
    private const val CROSS_BALL_SPEED_PX_S=720f; private const val ARRIVAL_BUFFER_S=0.06f
    private const val MAX_CROSS_DIST=900f; private const val BOX_PROXIMITY_PX=230f
    // 6f: receiver velocity arrives in px/s (measured, SceneTracker via
    // PlayerMotionProducer.perSecond) — no guessed frame-rate factor.
    // The old code multiplied a px/frame velocity by a guessed 60,
    // over-leading the receiver 3x at the 20 fps processed rate.
    fun compute(ballX:Float,ballY:Float,receiverX:Float,receiverY:Float,receiverVxPerSecond:Float,receiverVyPerSecond:Float,goalCenterX:Float,goalCenterY:Float,laneScore:Float):TrueCrossResult?{
        val dist=hypot((receiverX-ballX).toDouble(),(receiverY-ballY).toDouble()).toFloat()
        if(dist>MAX_CROSS_DIST||laneScore<0.04f) return null
        // Hybrid PassMode (slice B): travel clamp 0.60f -> 1.40f. Real
        // travel at 900 px is 900/720 + 0.06 = 1.31 s; the old 0.60f
        // clamp cut the lead short on every long cross. Speed (720 px/s)
        // and buffer (0.06 s) unchanged.
        val travelS=(dist/CROSS_BALL_SPEED_PX_S+ARRIVAL_BUFFER_S).coerceIn(0f,1.40f)
        val predX=(receiverX+receiverVxPerSecond*travelS).coerceIn(0f, com.assistant.vision.CameraProfile.captureWidthOrFallback())
        val predY=(receiverY+receiverVyPerSecond*travelS).coerceIn(0f, com.assistant.vision.CameraProfile.captureHeightOrFallback())
        val dPred=hypot((predX-goalCenterX).toDouble(),(predY-goalCenterY).toDouble()).toFloat()
        val tx:Float; val ty:Float; val mode:PassMode
        // DIRECT_TO_TARGET: predicted point used as-is (inside the box,
        // dPred < 230). INTO_SPACE: blended toward the goal point — the
        // ball is delivered into space in front of goal, not onto the
        // receiver's predicted spot.
        if(dPred<BOX_PROXIMITY_PX){tx=predX;ty=predY;mode=PassMode.DIRECT_TO_TARGET}
        else{val sw=com.assistant.vision.CameraProfile.captureWidthOrFallback();val sh=com.assistant.vision.CameraProfile.captureHeightOrFallback();val fpx=(goalCenterX-170f).coerceIn(0f,sw);tx=(predX*0.58f+fpx*0.42f).coerceIn(0f,sw);ty=(predY*0.58f+goalCenterY*0.42f).coerceIn(0f,sh);mode=PassMode.INTO_SPACE}
        return TrueCrossResult(tx,ty,(laneScore*0.78f+(1f-dist/MAX_CROSS_DIST)*0.22f).coerceIn(0f,1f),mode)
    }
}
