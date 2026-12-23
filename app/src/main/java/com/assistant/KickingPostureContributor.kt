package com.assistant

import com.assistant.execution.DispatchBounds
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import kotlin.math.hypot

/**
 * KickingPostureContributor — upgraded to read real per-second carrier velocity
 * + live user joystick/button intent, emit a crisp carrier-relative posture-opening
 * joystick MOVE when the carrier's back is turned (requiresAdjustTouch) or while the
 * user is already tapping Pass/Shoot (instead of a 60 ms off-balance kick charge),
 * and keep moderate posture-corrected kicks crisp (24..30 ms).
 */
object KickingPostureContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "KickingPosture", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = false, emergencyExempt = false)
    override val engineName = "KickingPosture"
    override val capabilities = setOf(
        EngineCapability.PASSING,
        EngineCapability.ATTACK,
        EngineCapability.MOVEMENT
    )

    private val scratchOut = ThreadLocal.withInitial { FloatArray(4) }

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && NativeBridge.isNativeReady()

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        if (!NativeBridge.isNativeReady()) return null

        val carrierInfo = resolveCarrier(frame)
        val userX = carrierInfo.x
        val userY = carrierInfo.y
        val userVx = carrierInfo.vx
        val userVy = carrierInfo.vy

        val isShot = frame.goalDetected &&
            (frame.attackDirection == 0 || (frame.goalCenterX - frame.ballX) * frame.attackDirection > 0f)
        val targetX = if (isShot) frame.goalCenterX else if (frame.passTargetX > 0f) frame.passTargetX else frame.ballX
        val targetY = if (isShot) frame.goalCenterY else if (frame.passTargetY > 0f) frame.passTargetY else frame.ballY
        if (targetX == userX && targetY == userY) return null

        val captureW = if (frame.captureWidth > 0f) frame.captureWidth else CameraProfile.captureWidthOrFallback()
        val captureH = if (frame.captureHeight > 0f) frame.captureHeight else CameraProfile.captureHeightOrFallback()

        val kickingBuffer = scratchOut.get()!!
        kickingBuffer.fill(0f)
        if (!NativeBridge.nativeKickingPosture(userX, userY, userVx, userVy, targetX, targetY, captureW, captureH, kickingBuffer)) {
            return null
        }
        return buildContributionFromNative(
            frame = frame,
            carrierId = carrierInfo.id,
            carrierX = userX,
            carrierY = userY,
            targetX = targetX,
            targetY = targetY,
            isShot = isShot,
            kickingBuffer = kickingBuffer,
            captureW = captureW,
            captureH = captureH
        )
    }

    internal data class CarrierKinematics(
        val id: Int?,
        val x: Float,
        val y: Float,
        val vx: Float,
        val vy: Float
    )

    /**
     * Resolves carrier position + real facing velocity (px/s preferred over tiny
     * px/frame deltas, falling back to live user joystick direction when stationary
     * or pivoting so posture misalignment is never blind at low speed).
     */
    internal fun resolveCarrier(frame: RuntimeFrame): CarrierKinematics {
        var id: Int? = null
        var cx = frame.ballX
        var cy = frame.ballY
        var vx = 0f
        var vy = 0f
        var found = false

        val entities = frame.entities
        val preferredId = frame.ownerId ?: frame.cursorId
        if (preferredId != null) {
            for (i in 0 until entities.size) {
                val e = entities[i]
                if (e.id == preferredId && e.teammate && !e.isGoalkeeper) {
                    id = e.id; cx = e.x; cy = e.y
                    vx = if (hypot(e.velocityXPerSecond.toDouble(), e.velocityYPerSecond.toDouble()) > 1f) e.velocityXPerSecond else e.velocityX * 30f
                    vy = if (hypot(e.velocityXPerSecond.toDouble(), e.velocityYPerSecond.toDouble()) > 1f) e.velocityYPerSecond else e.velocityY * 30f
                    found = true
                    break
                }
            }
        }
        if (!found) {
            val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
            val players = scene?.trackedPlayers
            if (players != null && players.isNotEmpty()) {
                var minDist = Float.MAX_VALUE
                for (i in 0 until players.size) {
                    val p = players[i]
                    if (p.isUserTeam && !p.isGoalkeeper) {
                        val d = hypot((p.x - frame.ballX).toDouble(), (p.y - frame.ballY).toDouble()).toFloat()
                        if (d < minDist) {
                            minDist = d
                            id = p.id; cx = p.x; cy = p.y
                            val vps = hypot(p.velocityXPerSecond.toDouble(), p.velocityYPerSecond.toDouble())
                            vx = if (vps > 1f) p.velocityXPerSecond else p.velocityX * 30f
                            vy = if (vps > 1f) p.velocityYPerSecond else p.velocityY * 30f
                            found = true
                        }
                    }
                }
            }
        }
        // When carrier is stationary/pivoting, derive live facing from user's joystick direction.
        if (hypot(vx.toDouble(), vy.toDouble()) <= 1f) {
            val userDir = frame.userIntentDirection
            if (userDir != null &&
                userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
                userDir.dirX.isFinite() && userDir.dirY.isFinite()
            ) {
                vx = userDir.dirX * 100f
                vy = userDir.dirY * 100f
            }
        }
        return CarrierKinematics(id, cx, cy, vx, vy)
    }

    /**
     * Pure-Kotlin post-JNI posture decision stage (directly JVM-testable without .so).
     */
    internal fun buildContributionFromNative(
        frame: RuntimeFrame,
        carrierId: Int?,
        carrierX: Float,
        carrierY: Float,
        targetX: Float,
        targetY: Float,
        isShot: Boolean,
        kickingBuffer: FloatArray,
        captureW: Float = if (frame.captureWidth > 0f) frame.captureWidth else CameraProfile.captureWidthOrFallback(),
        captureH: Float = if (frame.captureHeight > 0f) frame.captureHeight else CameraProfile.captureHeightOrFallback()
    ): EngineContribution? {
        if (kickingBuffer.size < 4) return null
        if (!kickingBuffer[0].isFinite() || !kickingBuffer[1].isFinite() ||
            !kickingBuffer[2].isFinite() || !kickingBuffer[3].isFinite()
        ) return null
        if (kickingBuffer[0] == 0f && kickingBuffer[1] == 0f && kickingBuffer[2] == 0f && kickingBuffer[3] == 0f) return null

        val result = PostureCorrectionResult(
            correctedX = kickingBuffer[0],
            correctedY = kickingBuffer[1],
            balanceScore = kickingBuffer[2],
            requiresAdjustTouch = kickingBuffer[3] > 0.5f
        )
        if (result.correctedX == targetX && result.correctedY == targetY) return null

        val userPressingKick = (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)) != 0 ||
            (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_SHOOT)) != 0 ||
            UserIntentVision.isPassJustRequested(160L) ||
            UserIntentVision.isShootJustRequested(160L)

        // When back is turned (requiresAdjustTouch) OR user is already pressing Pass/Shoot,
        // snap the carrier's hips open with a crisp carrier-relative joystick MOVE instead of
        // issuing a sluggish 60 ms off-balance PASS/SHOT button press.
        if (result.requiresAdjustTouch || userPressingKick) {
            val dx = result.correctedX - carrierX
            val dy = result.correctedY - carrierY
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (!len.isFinite() || len <= 1f) return null
            val stickCeiling = DispatchBounds.maxDragPx ?: (minOf(captureW, captureH) * 0.08f)
            val pushDist = (stickCeiling * 0.72f).coerceAtLeast(8f)
            val moveX = (carrierX + (dx / len) * pushDist).coerceIn(0f, captureW)
            val moveY = (carrierY + (dy / len) * pushDist).coerceIn(0f, captureH)
            // Keep authority bounded <= 0.72 so Agility V5 EVADE/BURST always leads under heavy tackle threat.
            val postureMoveAuth = (1f - result.balanceScore).coerceIn(0.35f, 0.72f)
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.MOVE,
                targetX = moveX,
                targetY = moveY,
                authority = postureMoveAuth,
                confidence = frame.confidence,
                durationHintMs = 30L,
                aimOriginX = carrierX,
                aimOriginY = carrierY,
                aimEntityId = carrierId,
                targetEntityId = carrierId
            )
        }

        if (!isShot && SmartAssistRepository.assistMode() == AssistMode.REACTIVE_ASSIST) {
            return null
        }
        val action = if (isShot) ActionClass.SHOT else ActionClass.PASS
        val authority = (1f - result.balanceScore).coerceIn(0.3f, 0.85f)
        val outX = if (isShot) result.correctedX.coerceIn(frame.goalLeftX, frame.goalRightX) else result.correctedX
        val outY = if (isShot) result.correctedY.coerceIn(frame.goalTopY, frame.goalBottomY) else result.correctedY

        return EngineContribution(
            engine = engineName,
            actionClass = action,
            targetX = outX,
            targetY = outY,
            authority = authority,
            confidence = frame.confidence,
            durationHintMs = if (isShot) 30L else 24L,
            aimOriginX = carrierX,
            aimOriginY = carrierY,
            aimEntityId = carrierId
        )
    }
}
