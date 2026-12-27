package com.assistant

import com.assistant.execution.ExecutionSource
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * External observable action-phase estimator & canonical [FootballWorldState] builder.
 *
 * Strictly uses public Android / screen-vision observations, user touch/intent signals,
 * and confirmed dispatch timestamps. Never claims access to eFootball or Unreal Engine
 * private animation-state machines, skeletons, or input queues.
 */
object ActionPhaseEstimator {
    const val RELIABLE_HEADING_MIN_SPEED_PX_PER_S = 15f
    const val HEADING_HOLD_MS = 250L
    const val MAX_CARRIER_FALLBACK_FRACTION = 0.22f
    const val CONTACT_WINDOW_FRACTION = 0.10f
    const val EXECUTION_WINDOW_MS = 140L
    const val FOLLOW_THROUGH_WINDOW_MS = 280L
    const val MIN_ACCEL_DT_MS = 8L
    const val MAX_ACCEL_DT_MS = 250L
    const val ESTIMATED_GAME_TICK_MS = 50f // 20 FPS eFootball baseline (50 ms/tick)
    private const val FALLBACK_GAME_FPS = 20f
    private const val KICK_INTENT_WINDOW_MS = 160L
    private const val APPROACH_CLOSING_SPEED_PX_PER_S = 25f
    private const val IMPULSE_ACCEL_THRESHOLD_PX_PER_S2 = 400f

    @Volatile private var latestWorldState: FootballWorldState? = null

    private val lock = Any()
    private var prevFrameMs: Long = 0L
    private var prevBallVx: Float = 0f
    private var prevBallVy: Float = 0f
    private var prevHasBall: Boolean = false
    private var prevCarrierId: Int? = null
    private var prevCarrierVx: Float = 0f
    private var prevCarrierVy: Float = 0f
    private var lastReliableHeadingRad: Float = 0f
    private var lastReliableHeadingMs: Long = 0L
    @Volatile private var lastDispatchMs: Long = 0L
    @Volatile private var lastDispatchActionClass: ActionClass? = null

    fun current(): FootballWorldState? = latestWorldState

    /** Stamps a confirmed OS dispatch so subsequent frames reflect EXECUTION / FOLLOW_THROUGH. */
    fun notifyDispatch(actionClass: ActionClass?, nowMs: Long = System.currentTimeMillis()) {
        lastDispatchMs = nowMs
        lastDispatchActionClass = actionClass
    }

    fun reset() {
        synchronized(lock) {
            prevFrameMs = 0L
            prevBallVx = 0f
            prevBallVy = 0f
            prevHasBall = false
            prevCarrierId = null
            prevCarrierVx = 0f
            prevCarrierVy = 0f
            lastReliableHeadingRad = 0f
            lastReliableHeadingMs = 0L
            lastDispatchMs = 0L
            lastDispatchActionClass = null
            latestWorldState = null
        }
    }

    /**
     * Stateful per-frame update called from [FrameAssembler.assemble].
     */
    fun update(
        frame: RuntimeFrame,
        scene: SceneSnapshot? = null,
        captureTargetFps: Int = MemoryCaptureGateEngine.targetFps
    ): FootballWorldState {
        synchronized(lock) {
            val nowMs = if (frame.timestampMs > 0L) frame.timestampMs else System.currentTimeMillis()
            val dtMs = if (prevFrameMs > 0L && nowMs > prevFrameMs) nowMs - prevFrameMs else 0L
            val validAccelDtSec = if (dtMs in MIN_ACCEL_DT_MS..MAX_ACCEL_DT_MS) dtMs / 1000f else 0f

            val ws = buildWorldState(
                frame = frame,
                scene = scene,
                nowMs = nowMs,
                measuredDeltaMs = dtMs,
                validAccelDtSec = validAccelDtSec,
                captureTargetFps = captureTargetFps,
                stateful = true
            )

            prevFrameMs = nowMs
            prevBallVx = ws.ball.vxPerSec
            prevBallVy = ws.ball.vyPerSec
            prevHasBall = frame.hasBall
            val cp = ws.controlledPlayer
            prevCarrierId = cp?.id
            prevCarrierVx = cp?.vxPerSec ?: 0f
            prevCarrierVy = cp?.vyPerSec ?: 0f
            if (cp != null && cp.hasReliableHeading && cp.speedPxPerSec >= RELIABLE_HEADING_MIN_SPEED_PX_PER_S) {
                lastReliableHeadingRad = cp.headingRad
                lastReliableHeadingMs = nowMs
            }
            latestWorldState = ws
            return ws
        }
    }

    /**
     * Pure stateless derivation for unit tests or direct callers that construct a
     * synthetic [RuntimeFrame] without running [FrameAssembler.assemble].
     */
    fun deriveStateless(
        frame: RuntimeFrame,
        captureTargetFps: Int = MemoryCaptureGateEngine.targetFps
    ): FootballWorldState {
        val nowMs = if (frame.timestampMs > 0L) frame.timestampMs else System.currentTimeMillis()
        return buildWorldState(
            frame = frame,
            scene = null,
            nowMs = nowMs,
            measuredDeltaMs = 0L,
            validAccelDtSec = 0f,
            captureTargetFps = captureTargetFps,
            stateful = false
        )
    }

    private fun buildWorldState(
        frame: RuntimeFrame,
        scene: SceneSnapshot?,
        nowMs: Long,
        measuredDeltaMs: Long,
        validAccelDtSec: Float,
        captureTargetFps: Int,
        stateful: Boolean
    ): FootballWorldState {
        val capW = if (frame.captureWidth > 0f && frame.captureWidth.isFinite()) {
            frame.captureWidth
        } else {
            CameraProfile.captureWidthOrFallback()
        }
        val capH = if (frame.captureHeight > 0f && frame.captureHeight.isFinite()) {
            frame.captureHeight
        } else {
            CameraProfile.captureHeightOrFallback()
        }
        val minDim = minOf(capW, capH).coerceAtLeast(1f)

        val ballVxRaw = if (hypot(frame.ballVelocityXPerSecond.toDouble(), frame.ballVelocityYPerSecond.toDouble()) > 0.5) {
            frame.ballVelocityXPerSecond
        } else {
            frame.ballVelocityX * FALLBACK_GAME_FPS
        }
        val ballVyRaw = if (hypot(frame.ballVelocityXPerSecond.toDouble(), frame.ballVelocityYPerSecond.toDouble()) > 0.5) {
            frame.ballVelocityYPerSecond
        } else {
            frame.ballVelocityY * FALLBACK_GAME_FPS
        }
        val ballVx = if (ballVxRaw.isFinite()) ballVxRaw else 0f
        val ballVy = if (ballVyRaw.isFinite()) ballVyRaw else 0f
        val ballSpeed = hypot(ballVx.toDouble(), ballVy.toDouble()).toFloat()
        val ballAx = if (stateful && validAccelDtSec > 0f) (ballVx - prevBallVx) / validAccelDtSec else 0f
        val ballAy = if (stateful && validAccelDtSec > 0f) (ballVy - prevBallVy) / validAccelDtSec else 0f
        val ballAccelMag = hypot(ballAx.toDouble(), ballAy.toDouble()).toFloat()

        val ballState = BallWorldState(
            x = frame.ballX,
            y = frame.ballY,
            vxPerSec = ballVx,
            vyPerSec = ballVy,
            speedPxPerSec = ballSpeed,
            axPerSecSq = ballAx,
            ayPerSecSq = ballAy,
            visible = frame.trusted && frame.ballX.isFinite() && frame.ballY.isFinite(),
            confidence = frame.confidence.coerceIn(0f, 1f)
        )

        val userPressingPass = (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_PASS)) != 0
        val userPressingShoot = (frame.userIntentMask and UserIntentVision.slotBit(UserIntentVision.SLOT_SHOOT)) != 0
        val passJustReq = try { UserIntentVision.isPassJustRequested(KICK_INTENT_WINDOW_MS) } catch (_: Throwable) { false }
        val shootJustReq = try { UserIntentVision.isShootJustRequested(KICK_INTENT_WINDOW_MS) } catch (_: Throwable) { false }
        val authLeg = try { PerSourceTouchPolicy.authorizationLeg(ExecutionSource.SMART_ASSIST) } catch (_: Throwable) { "none" }
        val fingerDown = try { PhysicalTouchState.isDown(nowMs) } catch (_: Throwable) { false }
        val assistEnabled = try { SmartAssistRepository.enabled() } catch (_: Throwable) { frame.enabled }
        val modeName = try { SmartAssistRepository.assistMode().name } catch (_: Throwable) { AssistMode.REACTIVE_ASSIST.name }

        val smartAssist = SmartAssistContext(
            enabled = assistEnabled,
            assistModeName = modeName,
            touchAuthorized = authLeg != "none",
            authorizationLeg = authLeg,
            physicalFingerDown = fingerDown,
            userIntentMask = frame.userIntentMask,
            userIntentDirection = frame.userIntentDirection,
            userPressingPass = userPressingPass,
            userPressingShoot = userPressingShoot,
            passJustRequested = passJustReq,
            shootJustRequested = shootJustReq
        )

        val goalWidth = frame.goalWidth
        val goalInAttackDir = frame.attackDirection == 0 ||
            (frame.goalCenterX - frame.ballX) * frame.attackDirection > 0f
        val goalState = GoalWorldState(
            detected = frame.goalDetected,
            leftX = frame.goalLeftX,
            rightX = frame.goalRightX,
            topY = frame.goalTopY,
            bottomY = frame.goalBottomY,
            centerX = frame.goalCenterX,
            centerY = frame.goalCenterY,
            width = goalWidth,
            confidence = frame.goalConfidence.coerceIn(0f, 1f),
            goalkeeperVisible = frame.goalkeeperVisible,
            goalkeeperX = frame.goalkeeperX,
            goalkeeperY = frame.goalkeeperY,
            inAttackDirection = goalInAttackDir
        )

        // Atomic pass target validity: BOTH coordinates must be finite and inside capture bounds,
        // supported by receiverId / viableLaneCount / non-origin coordinates, and distinct from the ball.
        val coordsFiniteAndInBounds = frame.passTargetX.isFinite() && frame.passTargetY.isFinite() &&
            frame.passTargetX in 0f..capW && frame.passTargetY in 0f..capH
        val targetDeclared = frame.passTargetId != null ||
            frame.viableLaneCount > 0 ||
            frame.passTargetX != 0f ||
            frame.passTargetY != 0f
        val distinctFromBall = frame.passTargetX != frame.ballX || frame.passTargetY != frame.ballY
        val passValid = coordsFiniteAndInBounds && targetDeclared && distinctFromBall
        val passTarget = PassTargetWorldState(
            valid = passValid,
            targetX = if (passValid) frame.passTargetX else 0f,
            targetY = if (passValid) frame.passTargetY else 0f,
            receiverId = if (passValid) frame.passTargetId else null,
            viableLaneCount = frame.viableLaneCount,
            bestLaneConfidence = frame.bestLaneConfidence.coerceIn(0f, 1f)
        )

        // Canonical controlled player resolution (bounded fallback prevents distant teammate hijack).
        val maxCarrierDist = minDim * MAX_CARRIER_FALLBACK_FRACTION
        var carrierId: Int? = null
        var cx = 0f
        var cy = 0f
        var cvx = 0f
        var cvy = 0f
        var carrierFound = false

        val preferredId = frame.ownerId ?: frame.cursorId
        val entities = frame.entities
        if (preferredId != null) {
            for (i in 0 until entities.size) {
                val e = entities[i]
                if (e.id == preferredId && e.teammate && !e.isGoalkeeper) {
                    carrierId = e.id
                    cx = e.x
                    cy = e.y
                    val vps = hypot(e.velocityXPerSecond.toDouble(), e.velocityYPerSecond.toDouble())
                    cvx = if (vps > 1.0) e.velocityXPerSecond else e.velocityX * FALLBACK_GAME_FPS
                    cvy = if (vps > 1.0) e.velocityYPerSecond else e.velocityY * FALLBACK_GAME_FPS
                    carrierFound = true
                    break
                }
            }
        }
        if (!carrierFound) {
            var bestDist = maxCarrierDist
            for (i in 0 until entities.size) {
                val e = entities[i]
                if (e.teammate && !e.isGoalkeeper) {
                    val d = hypot((e.x - frame.ballX).toDouble(), (e.y - frame.ballY).toDouble()).toFloat()
                    if (d.isFinite() && d <= bestDist) {
                        bestDist = d
                        carrierId = e.id
                        cx = e.x
                        cy = e.y
                        val vps = hypot(e.velocityXPerSecond.toDouble(), e.velocityYPerSecond.toDouble())
                        cvx = if (vps > 1.0) e.velocityXPerSecond else e.velocityX * FALLBACK_GAME_FPS
                        cvy = if (vps > 1.0) e.velocityYPerSecond else e.velocityY * FALLBACK_GAME_FPS
                        carrierFound = true
                    }
                }
            }
        }
        if (!carrierFound && scene != null) {
            val players = scene.trackedPlayers
            var bestDist = maxCarrierDist
            for (i in 0 until players.size) {
                val p = players[i]
                if (p.isUserTeam && !p.isGoalkeeper && p.lastSeenFrame == scene.frameNumber) {
                    val d = hypot((p.x - frame.ballX).toDouble(), (p.y - frame.ballY).toDouble()).toFloat()
                    if (d.isFinite() && d <= bestDist) {
                        bestDist = d
                        carrierId = p.id
                        cx = p.x
                        cy = p.y
                        val vps = hypot(p.velocityXPerSecond.toDouble(), p.velocityYPerSecond.toDouble())
                        cvx = if (vps > 1.0) p.velocityXPerSecond else p.velocityX * FALLBACK_GAME_FPS
                        cvy = if (vps > 1.0) p.velocityYPerSecond else p.velocityY * FALLBACK_GAME_FPS
                        carrierFound = true
                    }
                }
            }
        }

        val controlledPlayer: ControlledPlayerState? = if (!carrierFound) {
            null
        } else {
            val speed = hypot(cvx.toDouble(), cvy.toDouble()).toFloat()
            val cAx = if (stateful && validAccelDtSec > 0f && prevCarrierId == carrierId) (cvx - prevCarrierVx) / validAccelDtSec else 0f
            val cAy = if (stateful && validAccelDtSec > 0f && prevCarrierId == carrierId) (cvy - prevCarrierVy) / validAccelDtSec else 0f

            val userDir = frame.userIntentDirection
            val hasUserDir = userDir != null &&
                userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
                userDir.dirX.isFinite() && userDir.dirY.isFinite()

            val headingRad: Float
            val hasReliableHeading: Boolean
            when {
                speed >= RELIABLE_HEADING_MIN_SPEED_PX_PER_S -> {
                    headingRad = atan2(cvy.toDouble(), cvx.toDouble()).toFloat()
                    hasReliableHeading = true
                }
                hasUserDir -> {
                    headingRad = atan2(userDir!!.dirY.toDouble(), userDir.dirX.toDouble()).toFloat()
                    hasReliableHeading = true
                }
                stateful && prevCarrierId == carrierId && lastReliableHeadingMs > 0L &&
                    (nowMs - lastReliableHeadingMs) in 0L..HEADING_HOLD_MS -> {
                    headingRad = lastReliableHeadingRad
                    hasReliableHeading = true
                }
                else -> {
                    headingRad = 0f
                    hasReliableHeading = false
                }
            }

            val bdx = frame.ballX - cx
            val bdy = frame.ballY - cy
            val ballDist = hypot(bdx.toDouble(), bdy.toDouble()).toFloat()
            val ballClosingSpeed = if (ballDist > 0.5f) {
                -((ballVx * bdx + ballVy * bdy) / ballDist)
            } else {
                0f
            }

            var nearestOppDist = Float.POSITIVE_INFINITY
            var nearestOppId: Int? = null
            var nearestMateDist = Float.POSITIVE_INFINITY
            var nearestMateId: Int? = null
            for (i in 0 until entities.size) {
                val e = entities[i]
                if (e.id == carrierId) continue
                val d = hypot((e.x - cx).toDouble(), (e.y - cy).toDouble()).toFloat()
                if (!d.isFinite()) continue
                if (!e.teammate) {
                    if (d < nearestOppDist) {
                        nearestOppDist = d
                        nearestOppId = e.id
                    }
                } else if (!e.isGoalkeeper) {
                    if (d < nearestMateDist) {
                        nearestMateDist = d
                        nearestMateId = e.id
                    }
                }
            }

            val pressRadius = (minDim * 0.25f).coerceAtLeast(1f)
            val pressure = if (nearestOppDist.isFinite()) {
                (1f - (nearestOppDist / pressRadius)).coerceIn(0f, 1f)
            } else {
                0f
            }

            val sinceDispatchMs = if (lastDispatchMs > 0L && nowMs >= lastDispatchMs) nowMs - lastDispatchMs else Long.MAX_VALUE
            val possessionFlippedLost = stateful && prevHasBall && !frame.hasBall
            val sharpBallImpulse = possessionFlippedLost && ballAccelMag >= IMPULSE_ACCEL_THRESHOLD_PX_PER_S2

            val (phase, phaseConf) = when {
                !frame.trusted -> ActionPhase.UNKNOWN to 0f
                sinceDispatchMs in 0L..EXECUTION_WINDOW_MS || sharpBallImpulse ->
                    ActionPhase.EXECUTION to 0.85f
                sinceDispatchMs in (EXECUTION_WINDOW_MS + 1L)..FOLLOW_THROUGH_WINDOW_MS ->
                    ActionPhase.FOLLOW_THROUGH to 0.72f
                possessionFlippedLost ->
                    ActionPhase.RECOVERY to 0.75f
                frame.hasBall && (userPressingPass || userPressingShoot || passJustReq || shootJustReq) ->
                    ActionPhase.PREPARATION to 0.85f
                frame.hasBall && ballDist <= minDim * CONTACT_WINDOW_FRACTION ->
                    ActionPhase.CONTACT_WINDOW to 0.78f
                !frame.hasBall && ballClosingSpeed > APPROACH_CLOSING_SPEED_PX_PER_S ->
                    ActionPhase.APPROACH to 0.70f
                else -> ActionPhase.READY to frame.confidence.coerceIn(0.3f, 0.9f)
            }

            ControlledPlayerState(
                id = carrierId,
                x = cx,
                y = cy,
                vxPerSec = cvx,
                vyPerSec = cvy,
                speedPxPerSec = speed,
                axPerSecSq = cAx,
                ayPerSecSq = cAy,
                headingRad = headingRad,
                hasReliableHeading = hasReliableHeading,
                ballDistancePx = ballDist,
                ballClosingSpeedPxPerSec = ballClosingSpeed,
                possessionConfidence = if (frame.hasBall) frame.confidence.coerceIn(0f, 1f) else 0f,
                pressure = pressure,
                nearestOpponentDistPx = if (nearestOppDist.isFinite()) nearestOppDist else Float.MAX_VALUE,
                nearestOpponentId = nearestOppId,
                nearestTeammateDistPx = if (nearestMateDist.isFinite()) nearestMateDist else Float.MAX_VALUE,
                nearestTeammateId = nearestMateId,
                actionPhase = phase,
                actionPhaseConfidence = phaseConf
            )
        }

        val frameAgeMs = if (frame.capturedAtNanos > 0L) {
            ((System.nanoTime() - frame.capturedAtNanos) / 1_000_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val timing = TimingDomainSnapshot(
            capturedAtNanos = frame.capturedAtNanos,
            assembledAtMs = nowMs,
            frameAgeMs = frameAgeMs,
            measuredDeltaMs = measuredDeltaMs,
            captureTargetFps = captureTargetFps,
            estimatedGameTickMs = ESTIMATED_GAME_TICK_MS,
            displayRefreshHz = frame.latency.displayHz
        )

        return FootballWorldState(
            frameId = frame.frameId,
            trusted = frame.trusted,
            hasBall = frame.hasBall,
            attackDirection = frame.attackDirection,
            captureWidth = capW,
            captureHeight = capH,
            ball = ballState,
            controlledPlayer = controlledPlayer,
            goal = goalState,
            passTarget = passTarget,
            smartAssist = smartAssist,
            timing = timing,
            confidence = frame.confidence.coerceIn(0f, 1f),
            defenderDensity = frame.defenderDensity.coerceIn(0f, 1f),
            isDashing = frame.isDashing
        )
    }
}
