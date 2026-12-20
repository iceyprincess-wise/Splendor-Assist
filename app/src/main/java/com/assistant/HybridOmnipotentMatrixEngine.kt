package com.assistant




























import com.assistant.diagnostic.RuntimeLogger




import com.assistant.execution.ContributionRegistry
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource


import com.assistant.runtime.*


























import kotlin.math.*





import kotlin.math.hypot






















object HybridOmnipotentMatrixEngine {

    // No68-H-D14: physicsMatrix (FloatArray(8)) + BALL_X/BALL_Y/BALL_VX/
    // BALL_YV index consts removed — never written or read anywhere.
    @Volatile private var lastMatrixTimestamp = 0L

    // Queue item 11 (F1): the lead horizons, in SECONDS. The 2.8f/1.2f
    // they replace were FRAME counts from the per-frame era (the whole
    // repo was per-frame then); the lateness batch converted TruePass /
    // AutoEvade to per-second horizons the same way and left the matrix
    // behind. 2.8 frames at the 20 fps processed rate = 0.14 s, 1.2
    // frames = 0.06 s — a conversion, not a re-tune. The caller now
    // passes per-second ball velocity (frame.ballVelocityXPerSecond,
    // dt-measured by PredictiveState), so ball + v * horizon is the
    // lead in px. The AGC caller passes 0,0 velocity and is unaffected.
    private const val BALL_LEAD_HORIZON_SEC = 0.14f
    private const val SKILL_LEAD_HORIZON_SEC = 0.06f

    fun computeGodspeedInterceptVector(
        myPlayerX:Float, myPlayerY:Float,
        oppPlayerX:Float, oppPlayerY:Float,
        oppVx:Float, oppVy:Float,
        ballX:Float, ballY:Float,
        ballVx:Float, ballVy:Float,
        isOpponentExecutingSkill:Boolean,
        // No68-H-D16: the joystick rest is the TRAINED centre (0.182w,
        // 0.648h), not the stale 250f/550f landscape constants — the old
        // defaults put the emergency gesture's start ~500px off the live
        // joystick on screen (625,1375 vs 131,1037 at 720x1600).
        joystickX:Float=com.assistant.vision.CameraProfile.captureWidthOrFallback() * ControlMappingTrainer.joystickCenterX(),
        joystickY:Float=com.assistant.vision.CameraProfile.captureHeightOrFallback() * ControlMappingTrainer.joystickCenterY(),
        // No68-H-D15: contributors own the ConAI path — when false the
        // matrix is a pure function and offers nothing, so one decision
        // dispatches once instead of twice (emergency offer + contribution).
        offerEmergency:Boolean=true,
        screenWidth:Float=com.assistant.vision.CameraProfile.captureWidthOrFallback(),
        screenHeight:Float=com.assistant.vision.CameraProfile.captureHeightOrFallback()
    ): Long {
        val ballToOpp = hypot((ballX-oppPlayerX).toDouble(),(ballY-oppPlayerY).toDouble()).toFloat()
        // Queue item 11 (F1): lookAhead is a TIME horizon in seconds
        // (BALL_LEAD_HORIZON_SEC / SKILL_LEAD_HORIZON_SEC above) over the
        // per-second ball velocity — de-stacked via AntiLatencyHub so we never double-lead.
        val extraLeadSec = antiLatency.computeLeadSeconds()
        val lookAhead = (if (isOpponentExecutingSkill) SKILL_LEAD_HORIZON_SEC else BALL_LEAD_HORIZON_SEC) + extraLeadSec
        val loose     = screenWidth * 0.045f

        val targetX: Float; val targetY: Float
        if (ballToOpp > loose) {
            targetX = (ballX + ballVx*lookAhead).coerceIn(0f,screenWidth)
            targetY = (ballY + ballVy*lookAhead).coerceIn(0f,screenHeight)
        } else {
            val mag = hypot(oppVx.toDouble(),oppVy.toDouble()).toFloat()
            val fallbackDx = ballX - myPlayerX
            val fallbackDy = ballY - myPlayerY
            val fallbackMag = hypot(fallbackDx.toDouble(), fallbackDy.toDouble()).toFloat()
            val nvx = if (mag > 0.05f) oppVx / mag else if (fallbackMag > 0.05f) fallbackDx / fallbackMag else 0f
            val nvy = if (mag > 0.05f) oppVy / mag else if (fallbackMag > 0.05f) fallbackDy / fallbackMag else 0f
            val br  = screenHeight*0.03f
            targetX = (oppPlayerX + nvx*br).coerceIn(0f,screenWidth)
            targetY = (oppPlayerY + nvy*br).coerceIn(0f,screenHeight)
        }

        val now = System.currentTimeMillis()
        if (offerEmergency &&
            com.assistant.overlay.interceptor.InterceptionRuntimeRegistry.enabled &&
            com.assistant.overlay.interceptor.InterceptionRuntimeRegistry.autoIntercept &&
            !PhysicalTouchState.isDown(now) &&
            now - lastMatrixTimestamp >= 90L) {
            val ddx = targetX - myPlayerX
            val ddy = targetY - myPlayerY
            val ddist = hypot(ddx.toDouble(), ddy.toDouble()).toFloat()
            if (ddist.isFinite() && ddist > 1f) {
                val safeW = screenWidth.coerceAtLeast(1f)
                val safeH = screenHeight.coerceAtLeast(1f)
                val maxDrag = com.assistant.execution.DispatchBounds.maxDragPx
                    ?: (minOf(safeW, safeH) * 0.11f)
                val radius = ddist.coerceIn(0f, maxDrag)
                val endX = (joystickX + (ddx / ddist) * radius).coerceIn(0f, safeW - 1f)
                val endY = (joystickY + (ddy / ddist) * radius).coerceIn(0f, safeH - 1f)
                val durMs = antiLatency.cleanseDuration(115L, isDiscreteTap = false)
                val req = ExecutionRequest(
                    source=ExecutionSource.INTERCEPTION, phase=9,
                    actionClass=com.assistant.runtime.ActionClass.DEFEND,
                    engine="HybridOmnipotentMatrixEngine",
                    startX=joystickX, startY=joystickY,
                    endX=endX, endY=endY, duration=durMs)
                if (ContributionRegistry.offer(req)) {
                    lastMatrixTimestamp = now
                    RuntimeLogger.log("GODSPEED_INTERCEPT target=($targetX,$targetY) end=($endX,$endY) dur=${durMs}ms","DEFENSE")
                }
            }
        }
        val px = targetX.toBits().toLong(); val py = targetY.toBits().toLong()
        return (px shl 32) or (py and 0xFFFFFFFFL)
    }

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "HybridOmnipotentMatrixEngine",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    fun unpackX(packed:Long):Float = Float.fromBits((packed shr 32).toInt())
    fun unpackY(packed:Long):Float = Float.fromBits(packed.toInt())
}
