package com.assistant

import com.assistant.execution.DispatchBounds
import com.assistant.execution.ExecutionSource
import com.assistant.overlay.interceptor.JoystickKnobReader
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.runtime.*
import com.assistant.vision.CameraProfile
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Attacking ball-retention, first-touch trap, and dash knock-on chase contributor
 * calibrated to the 60 fps deduplicated capture / 20 fps eFootball baseline (50 ms/tick)
 * using canonical FootballWorldState + ActionIntent and harmonized with Agility V5 (LEAD engine).
 *
 * Key guarantees:
 * 1. Correct closing-speed sign: `-(ballVel · (ball - owner)/dist)` so incoming
 *    passes moving TOWARD the carrier classify as CLOSING (and balls kicked away
 *    classify as LEAVING for the Chase Arm).
 * 2. Capture-calibrated 640x288 geometry (`geomScale = minDim / 288f`) and true
 *    analog deflection within `stickCeiling` (`DispatchBounds.maxDragPx ?: minDim * 0.08f`)
 *    instead of saturating to full stick on every gentle touch.
 * 3. Carrier-relative targeting (`targetEntityId = ownerId`, `aimEntityId = ownerId`)
 *    so `RuntimeDecisionLoop`'s `AimMotion` computes `relativeV = 0` and never bends
 *    or reverses magnetic pull over bus latency.
 * 4. Two-tier ConAI action class + strict Agility V5 lead harmony:
 *    - Urgent CLOSING trap under HOT/PRESS (`ttcF in 0..6`) or active CHASE knock-on:
 *      emits `ActionClass.EVADE` capped at `<= 0.76f` (`<= 0.74f` for CHASE), so it
 *      survives ConAI's hasBall tactical override and unlocks urgent slew while ALWAYS
 *      yielding to Agility V5 BURST (`0.78..0.95`).
 *    - SETTLED / calm ball glue: emits `ActionClass.MOVE` capped at `<= 0.76f` (wins
 *      calm ball control over calm Agility MOVE `0.18..0.52` while never starving open
 *      shots/passes or Agility burst).
 * 5. 30 fps contact lead (`min(ttcF, 2.0)` frames for closing traps, `1.5` frames for
 *    chase), touchline-safe vector redirection, user-intent harmony (blend tangentially
 *    instead of dropping via `idle-intent-opposed`, yield if user pulls straight away
 *    or just tapped Pass/Shoot), zero hot-path allocations, and throttled diagnostics.
 */
object MagneticFeetContributor : GameplayContributor {
    override val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MagneticFeetContributor", maxFrameAgeMs = 115L, maxComputeBudgetMs = 2f, allowDurationStretch = true, emergencyExempt = false)

    override val engineName: String = "MagneticFeet"

    override val capabilities: Set<EngineCapability> = setOf(
        EngineCapability.MOVEMENT,
        EngineCapability.ATTACK
    )

    const val REFERENCE_MIN_DIM_PX = 288.0f
    const val BASE_MAGNETIC_RADIUS = 115.0f
    const val BASE_SWEET_SPOT = 18.0f
    const val BASE_HOT_DIST = 15.0f
    const val BASE_PRESS_DIST = 45.0f
    const val BASE_CHASE_MIN_DISTANCE = 16.0f
    const val BASE_CHASE_MAX_DISTANCE = 120.0f
    const val BASE_CHASE_PRESS_DISTANCE = 45.0f

    // 30 fps closing/leaving speed threshold (px/frame). Calibrated below old 5.0
    // so crisp moderate ground passes register as CLOSING traps instead of SETTLED.
    const val CLOSING_SPEED_FLOOR = 3.5f

    // Strict authority ceilings so Agility V5 BURST (0.78..0.95) ALWAYS leads.
    const val URGENT_AUTHORITY_CAP = 0.76f
    const val CHASE_AUTHORITY_CAP = 0.74f
    const val SETTLED_AUTHORITY_CAP = 0.76f

    private const val MIN_DISTANCE = 1.0f
    private const val POSSESSION_MIN_CONFIDENCE = 0.20f
    private const val IDLE_LOG_THROTTLE_MS = 5_000L
    private const val SUMMARY_INTERVAL_CALLS = 300L

    // SPLENDOR_P10_TRAP_STATE: last trap window, for window-enter TRAP log.
    @Volatile
    private var prevTrapWindow = "none"

    // CHASE ARM: last chase-arm firing state, for chase-enter CHASE log.
    @Volatile
    private var prevChaseActive = false

    private var lastIdleReason = ""
    private var lastIdleLogMs = 0L

    // Zero-allocation telemetry counters for match-log verification.
    private var totalCalls = 0L
    private var emittedTrapCount = 0L
    private var emittedEvadeTrapCount = 0L
    private var emittedChaseCount = 0L
    private var entityFallbackCount = 0L
    private var intentAlignedCount = 0L
    private var intentYieldCount = 0L
    private var boundaryGuidedCount = 0L

    internal var logSink: (message: String, tag: String) -> Unit = { message, tag ->
        try {
            com.assistant.diagnostic.RuntimeLogger.log(message, tag)
        } catch (_: Throwable) { }
    }

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.panic && (frame.hasBall || isChaseCandidate(frame))

    private fun isChaseCandidate(frame: RuntimeFrame): Boolean {
        if (!frame.ballX.isFinite() || !frame.ballY.isFinite()) return false
        val geomScale = computeGeomScale(frame)
        val minD = BASE_CHASE_MIN_DISTANCE * geomScale
        val maxD = BASE_CHASE_MAX_DISTANCE * geomScale
        val minD2 = minD * minD
        val maxD2 = maxD * maxD
        val entities = frame.entities
        for (i in entities.indices) {
            val e = entities[i]
            if (!e.teammate || e.isGoalkeeper) continue
            val dx = e.x - frame.ballX
            val dy = e.y - frame.ballY
            val d2 = dx * dx + dy * dy
            if (d2 in minD2..maxD2) return true
        }
        return false
    }

    override fun initialize() {
        MagneticFeetEngine.reset()
    }

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.enabled || !frame.trusted || frame.panic) {
            return null
        }

        val ballX = frame.ballX
        val ballY = frame.ballY
        if (!ballX.isFinite() || !ballY.isFinite()) {
            return null
        }

        totalCalls++

        val canonicalWorld = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val captureW = if (canonicalWorld.captureWidth > 0f) canonicalWorld.captureWidth else CameraProfile.captureWidthOrFallback()
        val captureH = if (canonicalWorld.captureHeight > 0f) canonicalWorld.captureHeight else CameraProfile.captureHeightOrFallback()
        val minDim = minOf(captureW, captureH).coerceAtLeast(1f)
        val geomScale = (minDim / REFERENCE_MIN_DIM_PX).coerceIn(0.5f, 4.0f)
        val magneticRadius = BASE_MAGNETIC_RADIUS * geomScale
        val sweetSpot = BASE_SWEET_SPOT * geomScale
        val hotDist = BASE_HOT_DIST * geomScale
        val pressDist = BASE_PRESS_DIST * geomScale
        val chaseMinDist = BASE_CHASE_MIN_DISTANCE * geomScale
        val chaseMaxDist = BASE_CHASE_MAX_DISTANCE * geomScale
        val chasePressDist = BASE_CHASE_PRESS_DISTANCE * geomScale

        val worldState = try {
            Phase3WorldStateStore.current()
        } catch (_: Throwable) {
            null
        }
        val possession = worldState?.possession
        val scene = try {
            SceneTracker.current()
        } catch (_: Throwable) {
            null
        }

        val possessionHeldFromStore = possession != null &&
            possession.hasPossession &&
            possession.confidence >= POSSESSION_MIN_CONFIDENCE &&
            possession.ownerIndex >= 0

        // Resolve owner/chaser primitives with zero allocations:
        // Primary: SceneTracker snapshot aligned with Phase3WorldStateStore.
        // Fallback: frame.entities (protects against transient SceneTracker staleness).
        var ownerId = -1
        var ownerX = Float.NaN
        var ownerY = Float.NaN
        var ownerConf = 0f
        var possessionHeld = possessionHeldFromStore
        var possessionConfidence = possession?.confidence ?: 0f

        if (possessionHeldFromStore && scene != null) {
            val tracked = scene.trackedPlayers.getOrNull(possession!!.ownerIndex)
            if (tracked != null && tracked.isUserTeam && !tracked.isGoalkeeper &&
                tracked.confidence > 0f && tracked.x.isFinite() && tracked.y.isFinite()
            ) {
                ownerId = tracked.id
                ownerX = tracked.x
                ownerY = tracked.y
                ownerConf = tracked.confidence
            }
        }

        if (ownerId < 0 && frame.hasBall) {
            // Fallback to frame.entities carrier (ownerId -> cursorId -> nearest teammate).
            val fallback = resolveCarrierFromEntities(frame, ballX, ballY, magneticRadius)
            if (fallback != null) {
                ownerId = fallback.id
                ownerX = fallback.x
                ownerY = fallback.y
                ownerConf = fallback.confidence.coerceIn(0.1f, 1.0f)
                possessionHeld = true
                if (possessionConfidence < POSSESSION_MIN_CONFIDENCE) {
                    possessionConfidence = frame.confidence.coerceIn(POSSESSION_MIN_CONFIDENCE, 0.85f)
                }
                entityFallbackCount++
            }
        }

        if (ownerId < 0 && !frame.hasBall) {
            // Chase arm candidate: nearest user-team outfield player.
            val trackedChaser = if (scene != null) nearestTrackedChaser(scene.trackedPlayers, ballX, ballY) else null
            if (trackedChaser != null && trackedChaser.x.isFinite() && trackedChaser.y.isFinite()) {
                ownerId = trackedChaser.id
                ownerX = trackedChaser.x
                ownerY = trackedChaser.y
                ownerConf = trackedChaser.confidence
            } else {
                val entityChaser = nearestEntityChaser(frame.entities, ballX, ballY, chaseMaxDist)
                if (entityChaser != null) {
                    ownerId = entityChaser.id
                    ownerX = entityChaser.x
                    ownerY = entityChaser.y
                    ownerConf = entityChaser.confidence.coerceIn(0.1f, 1.0f)
                    entityFallbackCount++
                }
            }
        }

        if (ownerId < 0 || !ownerX.isFinite() || !ownerY.isFinite() || ownerConf <= 0f) {
            logIdleThrottled("no-owner", System.currentTimeMillis())
            maybeLogSummary()
            return null
        }

        val deltaX = ballX - ownerX
        val deltaY = ballY - ownerY
        val distance = hypot(deltaX.toDouble(), deltaY.toDouble()).toFloat()
        val maxRange = if (frame.hasBall) magneticRadius else chaseMaxDist
        if (!distance.isFinite() || distance < MIN_DISTANCE || distance > maxRange) {
            logIdleThrottled("out-of-range", System.currentTimeMillis())
            maybeLogSummary()
            return null
        }

        val trapUx = deltaX / distance
        val trapUy = deltaY / distance
        val ballVx = if (frame.ballVelocityX.isFinite()) frame.ballVelocityX else 0f
        val ballVy = if (frame.ballVelocityY.isFinite()) frame.ballVelocityY else 0f

        // FIXED SIGN: trapU points owner -> ball (+delta/dist).
        // A ball moving TOWARD the owner has velocity opposite to trapU,
        // so true closing speed is -(ballVel · trapU).
        val closingSpeed = -(ballVx * trapUx + ballVy * trapUy)
        val trapBallSpeed = hypot(ballVx.toDouble(), ballVy.toDouble()).toFloat()

        // Zero-allocation nearest-defender distance to owner.
        val nearestDefenderDist = nearestOpponentDistance(frame.entities, ownerX, ownerY)
        val trapMargin = 5f * geomScale * (1f - frame.confidence.coerceIn(0f, 1f))
        val trapBand = when {
            nearestDefenderDist <= hotDist + trapMargin -> "HOT"
            nearestDefenderDist <= pressDist + trapMargin -> "PRESS"
            else -> "LOOSE"
        }
        val trapBandWeight = when (trapBand) {
            "HOT" -> 1.0f
            "PRESS" -> 0.6f
            else -> 0.25f
        }
        val trapWindow = when {
            closingSpeed >= CLOSING_SPEED_FLOOR -> "CLOSING"
            trapBallSpeed < CLOSING_SPEED_FLOOR -> "SETTLED"
            else -> "LEAVING"
        }

        val timeToContactF = if (closingSpeed > 0f) {
            maxOf(0f, (distance - sweetSpot) / closingSpeed)
        } else {
            Float.POSITIVE_INFINITY
        }
        val urgentClosing = closingSpeed >= CLOSING_SPEED_FLOOR &&
            timeToContactF in 0f..6f &&
            (trapBand == "HOT" || trapBand == "PRESS")
        val trapBoost = if (closingSpeed >= CLOSING_SPEED_FLOOR && timeToContactF in 0f..6f) {
            1.0f + 0.25f * trapBandWeight
        } else {
            1.0f
        }
        val prePosition = closingSpeed >= CLOSING_SPEED_FLOOR && timeToContactF > 6f
        val enteredTrapWindow = trapWindow == "CLOSING" && prevTrapWindow != "CLOSING"
        prevTrapWindow = trapWindow
        MagneticFeetEngine.recordTrapWindow(trapWindow)

        // CHASE ARM (#43): knock-on recovery when ball is moving AWAY from carrier.
        if (trapWindow == "LEAVING") {
            val chase = tryChaseArm(
                frame = frame,
                ownerId = ownerId,
                ownerX = ownerX,
                ownerY = ownerY,
                ownerConf = ownerConf,
                possessionConfidence = possessionConfidence,
                ballX = ballX,
                ballY = ballY,
                ballVx = ballVx,
                ballVy = ballVy,
                deltaX = deltaX,
                deltaY = deltaY,
                distance = distance,
                trapBallSpeed = trapBallSpeed,
                trapBand = trapBand,
                trapMargin = trapMargin,
                captureW = captureW,
                captureH = captureH,
                magneticRadius = magneticRadius,
                chaseMinDist = chaseMinDist,
                chaseMaxDist = chaseMaxDist,
                chasePressDist = chasePressDist
            )
            maybeLogSummary()
            return chase
        }
        prevChaseActive = false

        if (!possessionHeld || !frame.hasBall) {
            logIdleThrottled("no-possession", System.currentTimeMillis())
            maybeLogSummary()
            return null
        }

        // User-input channeling: if the user just tapped Pass or Shoot on a calm
        // SETTLED ball, step aside so their kick releases immediately without MOVE
        // contention. Urgent CLOSING traps still execute to secure the incoming pass.
        if (!urgentClosing &&
            (UserIntentVision.isPassJustRequested(120L) || UserIntentVision.isShootJustRequested(120L))
        ) {
            intentYieldCount++
            logIdleThrottled("user-kick-channel", System.currentTimeMillis())
            maybeLogSummary()
            return null
        }

        val proximity = (1.0f - (distance / magneticRadius)).coerceIn(0.0f, 1.0f)
        val proximitySignal = (proximity * 100.0f).toInt().coerceIn(0, 100)
        val normalizedStrength = ((ownerConf * 0.70f) + (frame.confidence * 0.30f)).coerceIn(0.0f, 1.0f)
        val strength = (normalizedStrength * 100.0f).toInt().coerceIn(0, 100)

        val result = MagneticFeetEngine.stabilizeWithClosing(
            proximity = proximitySignal,
            strength = strength,
            closingSpeedPxPerFrame = if (closingSpeed > 0f) closingSpeed else 0f,
            pressed = trapBand != "LOOSE"
        )

        val fluidMultiplier = (1.5f + 1.2f) / 2.0f
        val rawAuthority = (result.touchRetention / 5.0f) * 1.2f
        val weightedAuthority = rawAuthority * fluidMultiplier
        val shapedAuthority = weightedAuthority / (1.0f + weightedAuthority)

        val confidence = (
            (frame.confidence * 0.30f) +
                (possessionConfidence * 0.35f) +
                (ownerConf * 0.20f) +
                (proximity * 0.15f)
            ).coerceIn(0.0f, 1.0f)

        val actionClass = if (urgentClosing) ActionClass.EVADE else ActionClass.MOVE
        val authorityCap = if (urgentClosing) URGENT_AUTHORITY_CAP else SETTLED_AUTHORITY_CAP
        val authority = (shapedAuthority * trapBoost).coerceIn(0.0f, authorityCap)

        // 30 fps contact lead: on CLOSING balls, aim at the ball's predicted
        // arrival point up to 2 frames (66 ms) ahead so the carrier steps INTO
        // the trap instead of chasing behind the ball's stale position.
        var dirX = trapUx
        var dirY = trapUy
        if (trapWindow == "CLOSING") {
            val leadFrames = minOf(maxOf(0f, timeToContactF), 2.0f)
            val predBallX = (ballX + ballVx * leadFrames).coerceIn(0f, captureW)
            val predBallY = (ballY + ballVy * leadFrames).coerceIn(0f, captureH)
            val adx = predBallX - ownerX
            val ady = predBallY - ownerY
            val adist = hypot(adx.toDouble(), ady.toDouble()).toFloat()
            if (adist >= 1.0f && adist.isFinite()) {
                dirX = adx / adist
                dirY = ady / adist
            }
        }

        // User-intent harmony: never emit a slot-0 vector that RDL will discard
        // as idle-intent-opposed (dot < 0). If the user pulls straight opposite
        // (>= 135 deg), yield; if 90..135 deg, project onto the non-opposing tangent
        // so the magnetic trap cushions the ball INTO the user's exit direction.
        val userDir = frame.userIntentDirection
        if (userDir != null &&
            userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
            userDir.dirX.isFinite() && userDir.dirY.isFinite()
        ) {
            val dot = dirX * userDir.dirX + dirY * userDir.dirY
            if (dot < 0f) {
                if (dot <= -0.707f) {
                    intentYieldCount++
                    logIdleThrottled("intent-yield", System.currentTimeMillis())
                    maybeLogSummary()
                    return null
                }
                val tangX = (dirX - dot * userDir.dirX) + userDir.dirX * 0.15f
                val tangY = (dirY - dot * userDir.dirY) + userDir.dirY * 0.15f
                val tlen = hypot(tangX.toDouble(), tangY.toDouble()).toFloat()
                if (tlen > 0.001f) {
                    dirX = tangX / tlen
                    dirY = tangY / tlen
                    intentAlignedCount++
                }
            }
        }

        // Real analog stick deflection within stickCeiling (matches Agility V5):
        // Tight close-control ball -> gentle micro-deflection (42%..72% of ceiling).
        // Urgent HOT/PRESS closing trap -> firm step into the ball (85%..110% of ceiling).
        val stickCeiling = DispatchBounds.maxDragPx ?: (minDim * 0.08f)
        val pushFrac = when {
            urgentClosing -> (0.85f + 0.25f * trapBandWeight).coerceIn(0.85f, 1.10f)
            prePosition -> ((0.42f + (1.0f - proximity) * 0.44f) * 0.72f).coerceAtLeast(0.38f)
            else -> (0.42f + (1.0f - proximity) * 0.44f).coerceIn(0.42f, 0.86f)
        }
        val pushDist = (stickCeiling * pushFrac).coerceAtLeast(6.0f)

        val projected = projectTouchlineSafe(ownerX, ownerY, dirX, dirY, pushDist, captureW, captureH)
        val targetX = projected.first
        val targetY = projected.second

        // 30 fps tick-aligned durations (1 game tick = 33.33 ms):
        // Old 16/20/24 ms strokes vanished between 30 fps eFootball ticks.
        val duration = when {
            urgentClosing -> 32L
            proximity >= 0.75f -> 30L
            proximity >= 0.45f -> 34L
            else -> 38L
        }

        if (enteredTrapWindow) {
            logSink(
                "TRAP window=CLOSING action=$actionClass closingPxF=" + "%.1f".format(Locale.US, closingSpeed) +
                    " dist=" + "%.0f".format(Locale.US, distance) +
                    " defDist=" + "%.0f".format(Locale.US, nearestDefenderDist) +
                    " band=" + trapBand +
                    " ttcF=" + "%.1f".format(Locale.US, timeToContactF) +
                    " push=" + "%.1f".format(Locale.US, pushDist) +
                    " dur=${duration}ms" +
                    " auth=" + "%.2f".format(Locale.US, authority),
                "MagneticFeet"
            )
        }

        lastIdleReason = ""
        emittedTrapCount++
        if (actionClass == ActionClass.EVADE) emittedEvadeTrapCount++
        maybeLogSummary()

        // targetEntityId = ownerId (carrier-relative convention matching Agility V5):
        // ensures RDL AimMotion computes relativeV = 0 instead of subtracting carrier
        // velocity over bus latency and skewing the magnetic pull direction.
        return ActionIntent(
            intent = if (actionClass == ActionClass.EVADE) ActionIntentType.FIRST_TOUCH else ActionIntentType.DRIBBLE,
            actionClass = actionClass,
            sourceEngine = engineName,
            confidence = confidence,
            urgency = authority,
            authority = authority,
            targetX = targetX,
            targetY = targetY,
            durationHintMs = duration,
            aimOriginX = ownerX,
            aimOriginY = ownerY,
            aimEntityId = ownerId,
            targetEntityId = ownerId,
            actionPhase = canonicalWorld.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN,
            expectedEffect = if (actionClass == ActionClass.EVADE) "magnetic-first-touch-trap" else "magnetic-close-dribble"
        ).toContribution()
    }

    private fun tryChaseArm(
        frame: RuntimeFrame,
        ownerId: Int,
        ownerX: Float,
        ownerY: Float,
        ownerConf: Float,
        possessionConfidence: Float,
        ballX: Float,
        ballY: Float,
        ballVx: Float,
        ballVy: Float,
        deltaX: Float,
        deltaY: Float,
        distance: Float,
        trapBallSpeed: Float,
        trapBand: String,
        trapMargin: Float,
        captureW: Float,
        captureH: Float,
        magneticRadius: Float,
        chaseMinDist: Float,
        chaseMaxDist: Float,
        chasePressDist: Float
    ): EngineContribution? {
        val hwDash = PhysicalTouchState.isHardwareSlotHeld(UserIntentVision.SLOT_DASH)
        val visionDash = ControlMappingTrainer.dashHoldCandidateFresh()
        val dashOn = frame.isDashing || hwDash || visionDash
        if (!dashOn) {
            prevChaseActive = false
            return null
        }

        if (!distance.isFinite() || distance < chaseMinDist || distance > chaseMaxDist) {
            prevChaseActive = false
            return null
        }

        if (!trapBallSpeed.isFinite() || trapBallSpeed < CLOSING_SPEED_FLOOR) {
            prevChaseActive = false
            return null
        }

        // Zero-allocation nearest opponent distance to ball.
        val nearestDefenderToBallDist = nearestOpponentDistance(frame.entities, ballX, ballY)
        val defenderThreat = nearestDefenderToBallDist <= chasePressDist + trapMargin ||
            trapBand == "PRESS" || trapBand == "HOT"
        if (!defenderThreat) {
            prevChaseActive = false
            return null
        }

        if (!PerSourceTouchPolicy.isAuthorizationSatisfied(ExecutionSource.SMART_ASSIST)) {
            prevChaseActive = false
            return null
        }
        if (frame.userIntentMask and UserIntentVision.slotBit(0) != 0) {
            prevChaseActive = false
            return null
        }

        // Lead knocked-on ball forward by 1.5 frames (50 ms @ 30 fps) to cut across its path.
        val leadBallX = (ballX + ballVx * 1.5f).coerceIn(0f, captureW)
        val leadBallY = (ballY + ballVy * 1.5f).coerceIn(0f, captureH)
        val ldx = leadBallX - ownerX
        val ldy = leadBallY - ownerY
        val ldist = hypot(ldx.toDouble(), ldy.toDouble()).toFloat()
        var dirX = if (ldist >= 1.0f && ldist.isFinite()) ldx / ldist else deltaX / distance
        var dirY = if (ldist >= 1.0f && ldist.isFinite()) ldy / ldist else deltaY / distance

        val userDir = frame.userIntentDirection
        if (userDir != null &&
            userDir.magnitude >= JoystickKnobReader.MIN_DIRECTION_MAGNITUDE &&
            userDir.dirX.isFinite() && userDir.dirY.isFinite()
        ) {
            val dot = dirX * userDir.dirX + dirY * userDir.dirY
            if (dot < 0f) {
                if (dot <= -0.707f) {
                    prevChaseActive = false
                    intentYieldCount++
                    return null
                }
                val tangX = (dirX - dot * userDir.dirX) + userDir.dirX * 0.15f
                val tangY = (dirY - dot * userDir.dirY) + userDir.dirY * 0.15f
                val tlen = hypot(tangX.toDouble(), tangY.toDouble()).toFloat()
                if (tlen > 0.001f) {
                    dirX = tangX / tlen
                    dirY = tangY / tlen
                    intentAlignedCount++
                }
            }
        }

        val proximity = (1.0f - (distance / maxOf(magneticRadius, chaseMaxDist))).coerceIn(0.0f, 1.0f)
        val proximitySignal = (proximity * 100.0f).toInt().coerceIn(0, 100)
        val normalizedStrength = ((ownerConf * 0.70f) + (frame.confidence * 0.30f)).coerceIn(0.0f, 1.0f)
        val strength = (normalizedStrength * 100.0f).toInt().coerceIn(0, 100)

        val result = MagneticFeetEngine.stabilizeWithClosing(
            proximity = proximitySignal,
            strength = strength,
            closingSpeedPxPerFrame = 0f,
            pressed = true
        )
        val rawAuthority = (result.touchRetention / 5.0f) * 1.2f
        val weightedAuthority = rawAuthority * ((1.5f + 1.2f) / 2.0f)
        val shapedAuthority = weightedAuthority / (1.0f + weightedAuthority)
        val authority = shapedAuthority.coerceIn(0.0f, CHASE_AUTHORITY_CAP)

        val confidence = (
            (frame.confidence * 0.30f) +
                (possessionConfidence * 0.35f) +
                (ownerConf * 0.20f) +
                (proximity * 0.15f)
            ).coerceIn(0.0f, 1.0f)

        val stickCeiling = DispatchBounds.maxDragPx ?: (minOf(captureW, captureH).coerceAtLeast(1f) * 0.08f)
        val pushDist = (stickCeiling * 1.12f).coerceAtLeast(8.0f)
        val projected = projectTouchlineSafe(ownerX, ownerY, dirX, dirY, pushDist, captureW, captureH)

        val duration = when {
            proximity >= 0.65f -> 34L
            proximity >= 0.35f -> 38L
            else -> 44L
        }

        if (!prevChaseActive) {
            val dashSource = when {
                hwDash -> "hw"
                frame.isDashing -> "ring"
                else -> "vision"
            }
            logSink(
                "CHASE dist=" + "%.0f".format(Locale.US, distance) +
                    " defBall=" + "%.0f".format(Locale.US, nearestDefenderToBallDist) +
                    " band=" + trapBand +
                    " dash=" + dashSource +
                    " dur=${duration}ms" +
                    " auth=" + "%.2f".format(Locale.US, authority),
                "MagneticFeet"
            )
        }
        prevChaseActive = true
        emittedChaseCount++

        val chaseWorld = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        return ActionIntent(
            intent = ActionIntentType.RECEIVE,
            actionClass = ActionClass.EVADE,
            sourceEngine = engineName,
            confidence = confidence,
            urgency = authority,
            authority = authority,
            targetX = projected.first,
            targetY = projected.second,
            durationHintMs = duration,
            aimOriginX = ownerX,
            aimOriginY = ownerY,
            aimEntityId = ownerId,
            targetEntityId = ownerId,
            actionPhase = chaseWorld.controlledPlayer?.actionPhase ?: ActionPhase.APPROACH,
            expectedEffect = "magnetic-chase-knock-on"
        ).toContribution()
    }

    private fun projectTouchlineSafe(
        originX: Float,
        originY: Float,
        inDirX: Float,
        inDirY: Float,
        pushDist: Float,
        captureW: Float,
        captureH: Float
    ): Pair<Float, Float> {
        var dirX = inDirX
        var dirY = inDirY
        var targetX = (originX + dirX * pushDist).coerceIn(0f, captureW)
        var targetY = (originY + dirY * pushDist).coerceIn(0f, captureH)
        val clampedDist = hypot((targetX - originX).toDouble(), (targetY - originY).toDouble()).toFloat()
        if (clampedDist < pushDist * 0.5f) {
            val edgeMargin = pushDist * 0.5f
            if ((originX <= edgeMargin && dirX < 0f) || (originX >= captureW - edgeMargin && dirX > 0f)) {
                dirX = if (originX <= edgeMargin) 0.25f else -0.25f
                if (abs(dirY) < 0.1f) {
                    dirY = if (originY < captureH * 0.5f) 1f else -1f
                }
            }
            if ((originY <= edgeMargin && dirY < 0f) || (originY >= captureH - edgeMargin && dirY > 0f)) {
                dirY = if (originY <= edgeMargin) 0.25f else -0.25f
                if (abs(dirX) < 0.1f) {
                    dirX = if (originX < captureW * 0.5f) 1f else -1f
                }
            }
            val norm = hypot(dirX.toDouble(), dirY.toDouble()).toFloat()
            if (norm > 0.001f) {
                dirX /= norm
                dirY /= norm
                targetX = (originX + dirX * pushDist).coerceIn(0f, captureW)
                targetY = (originY + dirY * pushDist).coerceIn(0f, captureH)
                boundaryGuidedCount++
            }
        }
        return targetX to targetY
    }

    private fun computeGeomScale(frame: RuntimeFrame): Float {
        val captureW = if (frame.captureWidth > 0f) frame.captureWidth else CameraProfile.captureWidthOrFallback()
        val captureH = if (frame.captureHeight > 0f) frame.captureHeight else CameraProfile.captureHeightOrFallback()
        val minDim = minOf(captureW, captureH).coerceAtLeast(1f)
        return (minDim / REFERENCE_MIN_DIM_PX).coerceIn(0.5f, 4.0f)
    }

    private fun resolveCarrierFromEntities(
        frame: RuntimeFrame,
        ballX: Float,
        ballY: Float,
        maxDist: Float
    ): RuntimeEntity? {
        val entities = frame.entities
        val ownerId = frame.ownerId
        if (ownerId != null) {
            for (i in entities.indices) {
                val e = entities[i]
                if (e.id == ownerId && e.teammate && !e.isGoalkeeper && e.x.isFinite() && e.y.isFinite()) {
                    return e
                }
            }
        }
        val cursorId = frame.cursorId
        if (cursorId != null) {
            for (i in entities.indices) {
                val e = entities[i]
                if (e.id == cursorId && e.teammate && !e.isGoalkeeper && e.x.isFinite() && e.y.isFinite()) {
                    return e
                }
            }
        }
        return nearestEntityChaser(entities, ballX, ballY, maxDist)
    }

    private fun nearestTrackedChaser(
        players: List<TrackedPlayer>,
        ballX: Float,
        ballY: Float
    ): TrackedPlayer? {
        var best: TrackedPlayer? = null
        var bestD2 = Float.POSITIVE_INFINITY
        for (i in players.indices) {
            val p = players[i]
            if (!p.isUserTeam || p.isGoalkeeper || p.confidence <= 0.0f) continue
            val dx = p.x - ballX
            val dy = p.y - ballY
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                best = p
            }
        }
        return best
    }

    private fun nearestEntityChaser(
        entities: List<RuntimeEntity>,
        ballX: Float,
        ballY: Float,
        maxDist: Float
    ): RuntimeEntity? {
        var best: RuntimeEntity? = null
        var bestD2 = maxDist * maxDist
        for (i in entities.indices) {
            val e = entities[i]
            if (!e.teammate || e.isGoalkeeper || !e.x.isFinite() || !e.y.isFinite()) continue
            val dx = e.x - ballX
            val dy = e.y - ballY
            val d2 = dx * dx + dy * dy
            if (d2 <= bestD2) {
                bestD2 = d2
                best = e
            }
        }
        return best
    }

    private fun nearestOpponentDistance(
        entities: List<RuntimeEntity>,
        refX: Float,
        refY: Float
    ): Float {
        var bestD2 = Float.POSITIVE_INFINITY
        for (i in entities.indices) {
            val e = entities[i]
            if (e.teammate || !e.x.isFinite() || !e.y.isFinite()) continue
            val dx = e.x - refX
            val dy = e.y - refY
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) bestD2 = d2
        }
        return if (bestD2.isFinite()) kotlin.math.sqrt(bestD2) else Float.MAX_VALUE
    }

    private fun logIdleThrottled(reason: String, nowMs: Long) {
        val changed = reason != lastIdleReason
        if (!changed && nowMs - lastIdleLogMs < IDLE_LOG_THROTTLE_MS) return
        lastIdleReason = reason
        lastIdleLogMs = nowMs
        logSink(
            "MagneticFeet CANNOT_ACT reason=$reason calls=$totalCalls traps=$emittedTrapCount chase=$emittedChaseCount",
            "MagneticFeet"
        )
    }

    private fun maybeLogSummary() {
        if (totalCalls % SUMMARY_INTERVAL_CALLS != 0L) return
        logSink(
            "MagneticFeet EXEC_SUMMARY calls=$totalCalls traps=$emittedTrapCount evadeTraps=$emittedEvadeTrapCount " +
                "chase=$emittedChaseCount entityFb=$entityFallbackCount intentAlign=$intentAlignedCount " +
                "intentYield=$intentYieldCount edgeGuide=$boundaryGuidedCount",
            "MagneticFeet"
        )
    }

    override fun reset() {
        prevTrapWindow = "none"
        prevChaseActive = false
        lastIdleReason = ""
        lastIdleLogMs = 0L
        totalCalls = 0L
        emittedTrapCount = 0L
        emittedEvadeTrapCount = 0L
        emittedChaseCount = 0L
        entityFallbackCount = 0L
        intentAlignedCount = 0L
        intentYieldCount = 0L
        boundaryGuidedCount = 0L
        MagneticFeetEngine.reset()
    }
}
