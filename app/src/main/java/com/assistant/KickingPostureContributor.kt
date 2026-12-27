package com.assistant

import com.assistant.execution.DispatchBounds
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * KickingPostureContributor — external inferred kicking-readiness and posture-opening
 * estimator for eFootball 2027 Smart Assist users.
 *
 * IMPORTANT: This is an inferred Splendor-Assist external control abstraction derived
 * from screen-tracked kinematics, target geometry, and user intent — NOT a private
 * eFootball or Unreal Engine animation-state variable.
 *
 * Timing baseline: 60 FPS deduplicated capture + 20 FPS eFootball (50 ms/game tick).
 * Duration hints are aligned with the physical 20 FPS visibility floor (>= 62 ms) so
 * requested hints honestly reflect what RuntimeDecisionLoop delivers on screen.
 */
object KickingPostureContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "KickingPosture",
        maxFrameAgeMs = 115L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = false,
        emergencyExempt = false
    )
    override val engineName = "KickingPosture"
    override val capabilities = setOf(
        EngineCapability.PASSING,
        EngineCapability.ATTACK,
        EngineCapability.MOVEMENT
    )

    private const val FALLBACK_GAME_FPS = 20f
    private const val MIN_FACING_SPEED_PX_PER_S = 15f
    private const val MAX_CARRIER_FALLBACK_FRACTION = 0.22f
    private const val MIN_GOAL_CONFIDENCE = 0.30f
    private const val MAX_SHOT_RANGE_FRACTION_OF_WIDTH = 620f / 1080f
    private const val MIN_TARGET_DIST_PX = 8f
    private const val OPPOSITE_INTENT_YIELD_DOT = -0.85f
    private const val POSTURE_OPEN_MOVE_DURATION_MS = 64L
    private const val POSTURE_SHOT_DURATION_MS = 68L
    private const val POSTURE_PASS_DURATION_MS = 62L

    private val scratchOut = ThreadLocal.withInitial { FloatArray(4) }

    /** Test seam allowing JVM unit tests to exercise the full contribute() path without libsplendor_native.so. */
    internal var nativeComputeOverride: ((
        carrierX: Float,
        carrierY: Float,
        carrierVx: Float,
        carrierVy: Float,
        targetX: Float,
        targetY: Float,
        captureW: Float,
        captureH: Float,
        out: FloatArray
    ) -> Boolean)? = null

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && frame.hasBall && (nativeComputeOverride != null || NativeBridge.isNativeReady())

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted || !frame.hasBall) return null
        val override = nativeComputeOverride
        if (override == null && !NativeBridge.isNativeReady()) return null

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val currentPhase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN
        if (currentPhase == ActionPhase.FOLLOW_THROUGH || currentPhase == ActionPhase.RECOVERY) {
            return null
        }

        val captureW = if (frame.captureWidth > 0f && frame.captureWidth.isFinite()) {
            frame.captureWidth
        } else {
            CameraProfile.captureWidthOrFallback()
        }
        val captureH = if (frame.captureHeight > 0f && frame.captureHeight.isFinite()) {
            frame.captureHeight
        } else {
            CameraProfile.captureHeightOrFallback()
        }

        val carrierInfo = resolveCarrier(frame)
        val userX = carrierInfo.x
        val userY = carrierInfo.y
        val userVx = carrierInfo.vx
        val userVy = carrierInfo.vy
        if (!userX.isFinite() || !userY.isFinite() || !userVx.isFinite() || !userVy.isFinite()) {
            return null
        }

        val shotGoalDist = hypot((frame.goalCenterX - userX).toDouble(), (frame.goalCenterY - userY).toDouble()).toFloat()
        val maxShotRange = captureW * MAX_SHOT_RANGE_FRACTION_OF_WIDTH
        val isShot = frame.goalDetected &&
            frame.goalConfidence >= MIN_GOAL_CONFIDENCE &&
            frame.goalWidth > 1f &&
            (frame.attackDirection == 0 || (frame.goalCenterX - frame.ballX) * frame.attackDirection > 0f) &&
            shotGoalDist.isFinite() &&
            shotGoalDist <= maxShotRange

        val hasValidPassTarget = world.passTarget.valid &&
            hypot((world.passTarget.targetX - userX).toDouble(), (world.passTarget.targetY - userY).toDouble()) > MIN_TARGET_DIST_PX

        // Eliminate P0 ball-position fallback: without a real shot target or valid pass target,
        // emit nothing instead of posturing toward the ball or inventing a stray PASS.
        if (!isShot && !hasValidPassTarget) return null

        val targetX = if (isShot) frame.goalCenterX else world.passTarget.targetX
        val targetY = if (isShot) frame.goalCenterY else world.passTarget.targetY
        if (!targetX.isFinite() || !targetY.isFinite()) return null
        if (hypot((targetX - userX).toDouble(), (targetY - userY).toDouble()) <= MIN_TARGET_DIST_PX) return null

        val kickingBuffer = scratchOut.get()!!
        kickingBuffer.fill(0f)
        val nativeOk = if (override != null) {
            override(userX, userY, userVx, userVy, targetX, targetY, captureW, captureH, kickingBuffer)
        } else {
            NativeBridge.nativeKickingPosture(userX, userY, userVx, userVy, targetX, targetY, captureW, captureH, kickingBuffer)
        }
        if (!nativeOk) return null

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
     * Resolves carrier position + movement-derived heading proxy (px/s preferred over
     * 20 FPS per-frame fallback deltas). Bounded by frame freshness and ball proximity,
     * with a 15 px/s noise floor falling back to user joystick intent or held reliable heading.
     */
    internal fun resolveCarrier(frame: RuntimeFrame): CarrierKinematics {
        val captureW = if (frame.captureWidth > 0f && frame.captureWidth.isFinite()) {
            frame.captureWidth
        } else {
            CameraProfile.captureWidthOrFallback()
        }
        val captureH = if (frame.captureHeight > 0f && frame.captureHeight.isFinite()) {
            frame.captureHeight
        } else {
            CameraProfile.captureHeightOrFallback()
        }
        val maxFallbackDist = minOf(captureW, captureH) * MAX_CARRIER_FALLBACK_FRACTION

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
                    id = e.id
                    cx = e.x
                    cy = e.y
                    val vps = hypot(e.velocityXPerSecond.toDouble(), e.velocityYPerSecond.toDouble())
                    vx = if (vps > 1.0) e.velocityXPerSecond else e.velocityX * FALLBACK_GAME_FPS
                    vy = if (vps > 1.0) e.velocityYPerSecond else e.velocityY * FALLBACK_GAME_FPS
                    found = true
                    break
                }
            }
        }
        if (!found) {
            val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
            val players = scene?.trackedPlayers
            if (scene != null && players != null && players.isNotEmpty()) {
                var minDist = maxFallbackDist
                for (i in 0 until players.size) {
                    val p = players[i]
                    if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber) {
                        val d = hypot((p.x - frame.ballX).toDouble(), (p.y - frame.ballY).toDouble()).toFloat()
                        if (d.isFinite() && d <= minDist) {
                            minDist = d
                            id = p.id
                            cx = p.x
                            cy = p.y
                            val vps = hypot(p.velocityXPerSecond.toDouble(), p.velocityYPerSecond.toDouble())
                            vx = if (vps > 1.0) p.velocityXPerSecond else p.velocityX * FALLBACK_GAME_FPS
                            vy = if (vps > 1.0) p.velocityYPerSecond else p.velocityY * FALLBACK_GAME_FPS
                            found = true
                        }
                    }
                }
            }
        }

        // Reject sub-15 px/s tracking jitter; prefer live user joystick direction,
        // then last reliable heading from canonical FootballWorldState.
        if (hypot(vx.toDouble(), vy.toDouble()) < MIN_FACING_SPEED_PX_PER_S) {
            val userDir = frame.userIntentDirection
            val worldCp = frame.worldState?.controlledPlayer
            when {
                userDir != null &&
                    userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
                    userDir.dirX.isFinite() && userDir.dirY.isFinite() -> {
                    vx = userDir.dirX * 100f
                    vy = userDir.dirY * 100f
                }
                worldCp != null && worldCp.hasReliableHeading && worldCp.headingRad.isFinite() -> {
                    vx = cos(worldCp.headingRad.toDouble()).toFloat() * 100f
                    vy = sin(worldCp.headingRad.toDouble()).toFloat() * 100f
                }
                else -> {
                    vx = 0f
                    vy = 0f
                }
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

        val currentPhase = frame.worldState?.controlledPlayer?.actionPhase
            ?: if (userPressingKick) ActionPhase.PREPARATION else ActionPhase.CONTACT_WINDOW

        // Severe directional mismatch (requiresAdjustTouch) OR active kick intent:
        // emit a carrier-relative posture-opening joystick MOVE harmonized with user intent
        // so RDL's intent-opposed check never discards valid angled turns.
        if (result.requiresAdjustTouch || userPressingKick) {
            val dx = result.correctedX - carrierX
            val dy = result.correctedY - carrierY
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (!len.isFinite() || len <= 1f) return null

            var dirX = dx / len
            var dirY = dy / len

            val userDir = frame.userIntentDirection
            if (userDir != null &&
                userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
                userDir.dirX.isFinite() && userDir.dirY.isFinite()
            ) {
                val dot = dirX * userDir.dirX + dirY * userDir.dirY
                if (dot <= OPPOSITE_INTENT_YIELD_DOT) {
                    return null
                }
                if (dot < 0f) {
                    val tangX = (dirX - dot * userDir.dirX) + userDir.dirX * 0.15f
                    val tangY = (dirY - dot * userDir.dirY) + userDir.dirY * 0.15f
                    val tLen = hypot(tangX.toDouble(), tangY.toDouble()).toFloat()
                    if (!tLen.isFinite() || tLen <= 0.001f) return null
                    dirX = tangX / tLen
                    dirY = tangY / tLen
                }
            }

            val stickCeiling = DispatchBounds.maxDragPx ?: (minOf(captureW, captureH) * 0.08f)
            val pushDist = (stickCeiling * 0.72f).coerceAtLeast(8f)
            val moveX = (carrierX + dirX * pushDist).coerceIn(0f, captureW)
            val moveY = (carrierY + dirY * pushDist).coerceIn(0f, captureH)
            // Keep authority bounded <= 0.72f so Agility V5 EVADE/BURST always leads under heavy tackle threat.
            val postureMoveAuth = (1f - result.balanceScore).coerceIn(0.40f, 0.72f)
            return ActionIntent(
                intent = ActionIntentType.POSTURE_OPEN,
                actionClass = ActionClass.MOVE,
                sourceEngine = engineName,
                confidence = frame.confidence,
                urgency = postureMoveAuth,
                authority = postureMoveAuth,
                targetX = moveX,
                targetY = moveY,
                durationHintMs = POSTURE_OPEN_MOVE_DURATION_MS,
                aimOriginX = carrierX,
                aimOriginY = carrierY,
                aimEntityId = carrierId,
                targetEntityId = carrierId,
                actionPhase = currentPhase,
                expectedEffect = "carrier-posture-open"
            ).toContribution()
        }

        if (!isShot && SmartAssistRepository.assistMode() == AssistMode.REACTIVE_ASSIST) {
            return null
        }
        val action = if (isShot) ActionClass.SHOT else ActionClass.PASS
        // Normalize moderate misalignment (60..110 deg -> balanceScore ~0.889..0.519, so 1-balance ~0.111..0.481)
        // into a reachable, honestly bounded authority band (0.35..0.68) below primary SHOT/PASS/Agility burst.
        val severity = ((1f - result.balanceScore) / 0.4815f).coerceIn(0f, 1f)
        val authority = (0.35f + severity * 0.33f).coerceIn(0.35f, 0.68f)
        val outX = if (isShot) result.correctedX.coerceIn(frame.goalLeftX, frame.goalRightX) else result.correctedX
        val outY = if (isShot) result.correctedY.coerceIn(frame.goalTopY, frame.goalBottomY) else result.correctedY

        return ActionIntent(
            intent = if (isShot) ActionIntentType.SHOT else ActionIntentType.PASS,
            actionClass = action,
            sourceEngine = engineName,
            confidence = frame.confidence,
            urgency = authority,
            authority = authority,
            targetX = outX,
            targetY = outY,
            durationHintMs = if (isShot) POSTURE_SHOT_DURATION_MS else POSTURE_PASS_DURATION_MS,
            aimOriginX = carrierX,
            aimOriginY = carrierY,
            aimEntityId = carrierId,
            actionPhase = currentPhase,
            expectedEffect = if (isShot) "posture-refined-shot" else "posture-refined-pass"
        ).toContribution()
    }
}
