package com.assistant

// F49_PATCH_V1






































import com.assistant.runtime.*





import com.assistant.runtime.RuntimeFrame
import com.assistant.runtime.ZoneDistribution

















import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

import kotlin.math.*




























internal const val GAMEPLAY_DECISION_ENGINE_RAPID_EXECUTION_TAG = "GameplayDecisionEngine.rapidPrime"

internal const val GAMEPLAY_DECISION_ENGINE_PRIME_AUTHORITY_TAG = "GameplayDecisionEngine.prime"

internal const val MAX_TELEMETRY_AGE_MS = 250L

// No68-C-D15: prediction horizon (see assemble()). 50 ms ahead of the
// measured pipeline latency, capped at 100 ms total by the leadMs clamp.
internal const val PREDICTION_LEAD_MS = 50f

internal const val ADHESION_COEFFICIENT = 1.25f       // Magnetic retention pull factor


object FrameAssembler {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "FrameAssembler",
        maxFrameAgeMs = 140L,
        maxComputeBudgetMs = 4f
    )

    private val predictor = com.assistant.runtime.PredictiveState()
    private var predictionLayout: Pair<Float, Float>? = null
    private val frameCounter = AtomicLong(0L)

    @Volatile private var lastFrame: RuntimeFrame? = null
    @Volatile private var lastTrustRejectLogMs: Long = 0L
    // CURSOR-ID (Phase 5, step 1): 1 Hz throttle for the CURSOR log
    // below — same cadence guard as the N3 TRUST_REJECT log.
    @Volatile private var lastCursorLogMs: Long = 0L

    fun assemble(opticalVariance: Float = 0f, capturedAtNanos: Long = System.nanoTime()): RuntimeFrame {
        val id = frameCounter.incrementAndGet()

        val world = Phase3WorldStateStore.current()
        val scene = SceneTracker.current().takeIf {
            System.currentTimeMillis() - it.timestamp in 0L..MAX_TELEMETRY_AGE_MS
        }
        val lanes = if (scene != null) world.crossingLaneAnalysis.lanes else emptyList()
        val laneCount = lanes.size
        val viable = lanes.count { it.viable }
        // The crossing best lane is now the CROSSING target only (D8):
        // crossTarget below reads it. passTarget moved to the passing
        // graph (B8) — a pass aims at the receiver, not 40 px above them.
        val bestLane = lanes.firstOrNull { it.viable }
        val bestConf = bestLane?.confidence ?: 0f
        // B8: the pass target comes from the PASSING-lane analysis
        // (PassingLaneTargetProducer over world.passingGraph), not from
        // the crossing lanes. No −40 crossing lead is applied.
        val passingTarget = if (scene != null) PassingLaneTargetProducer.targetFor(world.passingGraph) else null
        val passTargetX = passingTarget?.targetX ?: 0f
        val passTargetY = passingTarget?.targetY ?: 0f

        // LIGHTWEIGHT-2E3: bridge deleted — ball state comes from the live
        // scene + predictor. Freshness reads the scene timestamp
        // (SceneTracker.update() rebuilds the snapshot per frame, so a dead
        // vision thread leaves a stale stamp); velocity is the predictor's
        // raw per-frame delta, the same px/frame convention the bridge used.
        val ballPred = try { com.assistant.BallTrajectoryPredictor.current() } catch (_: Throwable) { null }
        val ballAgeMs = if (scene != null) System.currentTimeMillis() - scene.timestamp else Long.MAX_VALUE
        val ballFresh = scene != null && ballAgeMs in 0L..MAX_TELEMETRY_AGE_MS
        val ballX = if (ballFresh) scene.trackedBallX else 0f
        val ballY = if (ballFresh) scene.trackedBallY else 0f
        val ballVx = if (ballFresh) (ballPred?.velocityX ?: 0f) else 0f
        val ballVy = if (ballFresh) (ballPred?.velocityY ?: 0f) else 0f
        val ballTrustNow = VisionTrust.ballTrust()
        val ballSeen = ballFresh && scene.confidence > 0f &&
            scene.trackedBallVisible && ballTrustNow > 0f && ballX.isFinite() && ballY.isFinite()

        /*
         * ROOT-CAUSE FIX (round 2): possession, not visibility.
         * BallPossessionEngine already computes true ownership every vision
         * cycle; the frame just never consumed it.
         */
        val possession = try {
            Phase3WorldStateStore.current().possession
        } catch (_: Throwable) { null }
        val possessionMinConf = 0.20f
        val hasBall =
            if (possession != null && possession.confidence >= possessionMinConf) {
                ballSeen && possession.hasPossession
            } else {
                false // Visibility alone does not establish possession.
            }

        val rawPlayers = scene?.trackedPlayers.orEmpty().filter {
            it.lastSeenFrame == scene?.frameNumber && it.x.isFinite() && it.y.isFinite() &&
                it.velocityX.isFinite() && it.velocityY.isFinite() &&
                it.confidence.isFinite() && it.confidence > 0f
        }

        // V6 VISION GUARD (field-proven over-count: players=30/opponents=30):
        // cap each side to 11 before zones/density/trust so downstream engines
        // never consume impossible head-counts.
        val assemblerPool = java.util.ArrayList<com.assistant.TrackedPlayer>(22)
        var oursCount = 0
        var theirsCount = 0
        for (p in rawPlayers) {
            if (p.isUserTeam) {
                if (oursCount < 11) { assemblerPool.add(p); oursCount++ }
            } else {
                if (theirsCount < 11) { assemblerPool.add(p); theirsCount++ }
            }
        }
        val players = assemblerPool
        val opponents = theirsCount

        // Real per-zone counts from tracked player positions (landscape thirds).
        val pitchH = com.assistant.vision.CameraProfile.captureHeightOrFallback()
        var lo = 0; var lt = 0; var mo = 0; var mt = 0; var ro = 0; var rt = 0
        for (pl in players) {
            val mine = pl.isUserTeam
            when {
                pl.y < pitchH * 0.33f -> if (mine) lo++ else lt++
                pl.y > pitchH * 0.67f -> if (mine) ro++ else rt++
                else -> if (mine) mo++ else mt++
            }
        }
        val zones = ZoneDistribution(lo, lt, mo, mt, ro, rt)

        val enabled = try { SmartAssistRepository.enabled() } catch (_: Throwable) { false }
        val panic = try { SmartAssistRepository.panicActive() } catch (_: Throwable) { false }

        // RecoveryTurnPush: the keeper's latest threat decision — the
        // long-ball signal + its priority, read ONCE per frame (the
        // registry var is @Volatile; written every keeper evaluation).
        // Option (a) over reading the registry from the contributor:
        // the contributor stays a pure frame reader (MidfieldHold
        // pattern), and every future frame reader gets the same
        // signal. LongBallCounterEngine.detected() is the repo's own
        // 13-line check (direction == LONG_BALL), reused, not copied.
        val keeperDecision = com.assistant.overlay.interceptor.GoalkeeperDecisionRegistry.latestDecision
        val longBall = keeperDecision?.let {
            com.assistant.overlay.interceptor.LongBallCounterEngine.detected(it)
        } ?: false
        val threatPriority = keeperDecision?.priority ?: 0

        // GAP3: lane spread = share of lanes that are actually viable
        VisionTrust.stampLaneSpread(
            if (laneCount > 0) viable.toFloat() / laneCount.toFloat() else 0f
        )

        // Confidence follows the fresh ball sighting; lanes can only raise it.
        val sceneConfidence = scene?.confidence?.takeIf { it.isFinite() } ?: 0f
        val rawConfidence = maxOf(bestConf, if (ballSeen) ballTrustNow else 0f,
            if (players.isNotEmpty()) sceneConfidence else 0f).coerceIn(0f, 1f)
        val automaticTrustedFrame = VisionTrust.frameTrusted(players.size, opponents)
        val isTrustedFrame = OverrideStore.resolve("TRUST", automaticTrustedFrame)
        val confidence = if (isTrustedFrame && ballSeen) rawConfidence else 0f

        // N3 (f58): the 2026-11-18 session exited 877/947 frames as idle-untrusted
        // with no record of which trust leg failed. Log the verdict
        // components, throttled to one line per second (same cadence guard as
        // VisionTrust.tickAndLog), so the next session names the leg:
        // ballSeen (telemetry/scene freshness, trackedBallVisible),
        // isTrustedFrame (frameTrusted + TRUST override), or confidence.
        // No gate changes: this is observation only.
        try {
            val nowTrustMs = System.currentTimeMillis()
            if (!isTrustedFrame || !ballSeen) {
                if (nowTrustMs - lastTrustRejectLogMs >= 1000L) {
                    lastTrustRejectLogMs = nowTrustMs
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "TRUST_REJECT ballSeen=$ballSeen trustedFrame=$isTrustedFrame " +
                            "ballTrust=${String.format(Locale.US, "%.3f", ballTrustNow)} " +
                            "players=${players.size} opponents=$opponents " +
                            "optVar=${String.format(Locale.US, "%.3f", opticalVariance)}",
                        "VISIONTRUST"
                    )
                }
            }
        } catch (_: Throwable) { }

        VisionTrust.tickAndLog()

        val goalDetected =
            (scene?.goalDetected ?: false) &&
                (scene?.goalConfidence ?: 0f) > 0f &&
                (scene?.goalRightX ?: 0f) > (scene?.goalLeftX ?: 0f) &&
                (scene?.goalBottomY ?: 0f) > (scene?.goalTopY ?: 0f)

        // L10 (batch 1): the learning-chain readout — the first read of
        // the learning/tactical results into the frame (repo map G2: the
        // assembler used to read only crossingLaneAnalysis + possession).
        val learning = try {
            LearningChainReader.read(world)
        } catch (_: Throwable) { LearningReadout() }

        // D8 (batch 1): the four cross types, each with its own target.
        // OPPONENT_PUNCH fires when we do NOT have the ball and it is
        // wide (an opponent cross the keeper punches; target = goal
        // centre). SHOT fires when we have the ball and a shooting lane
        // is viable (cross to a shooter; target = goal centre). HEAD
        // fires when the best crossing lane's receiver is inside the
        // goal span (cross to a header; target = the lane target). PASS
        // is the remaining viable crossing lane. NONE when no case holds.
        // passTarget is unchanged; crossTarget is the type's own target.
        val shootingViable = try {
            world.shootingLaneAnalysis.lanes.any { it.viable }
        } catch (_: Throwable) { false }
        val goalLeft = scene?.goalLeftX ?: 0f
        val goalRight = scene?.goalRightX ?: 0f
        val captureW = com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val ballWide = ballY < pitchH * 0.33f || ballY > pitchH * 0.67f
        val receiverX = bestLane?.lane?.receiver?.x ?: Float.NaN
        val receiverInBox = goalDetected && receiverX.isFinite() &&
            receiverX >= goalLeft - captureW * 0.12f &&
            receiverX <= goalRight + captureW * 0.12f
        // Letter F (item 19): crossTargetX/Y deleted — zero frame
        // readers (ActiveGestureController computes its own cross
        // target from the lanes). Only the type survives on the frame.
        val crossType: CrossType = when {
            !hasBall && ballWide -> CrossType.OPPONENT_PUNCH
            hasBall && shootingViable -> CrossType.SHOT
            hasBall && bestLane != null && receiverInBox -> CrossType.HEAD
            hasBall && bestLane != null -> CrossType.PASS
            else -> CrossType.NONE
        }

        // CURSOR-ID (Phase 5, step 1): the ring-marked controlled
        // player. Candidates are USER tracks carrying the ring flag
        // this frame (already fresh-only: rawPlayers required
        // lastSeenFrame == scene.frameNumber). Exactly one → it.
        // Several → the highest-confidence one; a tie at the top
        // (two fixed 0.55f ring marks) is ambiguous, so none — a
        // wrong cursor claim is worse than no claim. Null = no ring
        // seen (fail-open). Note the assembler pool caps each side
        // at 11: a ring player beyond the cap reads as no ring.
        val cursorCandidates = players.filter { it.isUserTeam && it.isControlled }
        val cursorTop = cursorCandidates.maxByOrNull { it.confidence }
        val cursorId: Int? = when {
            cursorTop == null -> null
            cursorCandidates.count { it.confidence == cursorTop.confidence } > 1 -> null
            else -> cursorTop.id
        }

        // LIGHTWEIGHT-2E6: carrier heading from MEASURED velocity.
        // The 2E5 stamp read the ring-marked carrier's headingRadians,
        // but that field is never written for field players (the only
        // writer is the keeper's, SceneTracker:117-121), so the stamp
        // was always 0f and the TruePassContributor facing term could
        // never fire (verifier-2e5, PROVEN). atan2 of the carrier's
        // per-second velocity — the same approach as 2E4's predictTarget
        // commit (OurInterceptionContributor:80-93); static carrier
        // (speed <= 1 px/s) → 0f = unset (RuntimeFrame convention).
        // Known edge: a carrier moving due east has heading exactly
        // 0f, indistinguishable from unset under the 0f convention —
        // the facing term then stays 1f for that frame.
        val carrier = players.firstOrNull { it.id == cursorId }
        val carrierSpeedPs = if (carrier != null) kotlin.math.hypot(
            carrier.velocityXPerSecond.toDouble(),
            carrier.velocityYPerSecond.toDouble()
        ).toFloat() else 0f
        val carrierHeading: Float = if (carrier != null && carrierSpeedPs > 1f) {
            kotlin.math.atan2(
                carrier.velocityYPerSecond.toDouble(),
                carrier.velocityXPerSecond.toDouble()
            ).toFloat()
        } else 0f

        val observedFrame = RuntimeFrame(
            frameId = scene?.frameNumber ?: id,
            timestampMs = System.currentTimeMillis(),
            hasBall = hasBall,
            ballX = ballX,
            ballY = ballY,
            ballVelocityX = ballVx,
            ballVelocityY = ballVy,
            playerCount = players.size,
            opponentCount = opponents,
            laneCount = laneCount,
            viableLaneCount = viable,
            passTargetX = passTargetX,
            passTargetY = passTargetY,
            bestLaneConfidence = bestConf,
            defenderDensity = if (players.isNotEmpty())
                opponents.toFloat() / players.size else 0f,
            zones = zones,
            confidence = confidence,
            enabled = enabled,
            panic = panic,
            goalDetected = goalDetected,
            goalLeftX = scene?.goalLeftX ?: 0f,
            goalRightX = scene?.goalRightX ?: 0f,
            goalTopY = scene?.goalTopY ?: 0f,
            goalBottomY = scene?.goalBottomY ?: 0f,
            goalConfidence = scene?.goalConfidence ?: 0f,
            goalkeeperVisible = scene?.goalkeeperVisible ?: false,
            goalkeeperX = scene?.goalkeeperX ?: 0f,
            goalkeeperY = scene?.goalkeeperY ?: 0f,
            // LIGHTWEIGHT-2E6: carrier heading at release — computed
            // from the ring-marked carrier's measured velocity just
            // above (2E5 read headingRadians, which field players
            // never get; see the 2E6 note). 0f = unset (RuntimeFrame
            // convention).
            carrierHeadingAtRelease = carrierHeading,
            opticalVariance = opticalVariance.coerceIn(0f, 1f),
            entities = players.map { com.assistant.runtime.RuntimeEntity(it.id, it.x, it.y,
                it.velocityX, it.velocityY, it.confidence, it.isUserTeam,
                // B6: per-player px/s (SceneTracker / PlayerMotionProducer).
                // CURSOR-ID: the ring mark rides the entity, parallel
                // to isGoalkeeper above.
                it.velocityXPerSecond, it.velocityYPerSecond, it.isGoalkeeper, it.isControlled) },
            ownerId = world.ownership.takeIf { scene != null && it.hasOwner && it.confidence >= 0.2f }?.owner?.id,
            defenderId = world.defender.takeIf { scene != null && it.found }?.defender?.id,
            // L10: the learning-chain readout (see above).
            opponentAggression = learning.opponentAggression,
            opponentPressFrequency = learning.opponentPressFrequency,
            opponentBehaviourConfidence = learning.opponentBehaviourConfidence,
            offsideRisk = learning.offsideRisk,
            // LIGHTWEIGHT-2E2 (2d): the measured line, set by VisionCore
            // every frame (0f = unset, gate passes).
            offsideLineX = VisionCore.offsideLineX,
            counterattackDetected = learning.counterattackDetected,
            temporalConfidence = learning.temporalConfidence,
            // D8: the cross type + its own target (see above).
            crossType = crossType,
            // L13: the tight defensive stance (VisionCore).
            defensiveLineX = world.defensiveStance.lineX,
            defensiveLineSpread = world.defensiveStance.lineSpread,
            stanceTight = world.defensiveStance.tight,
            dragOutHeld = world.defensiveStance.dragOutHeld,
            // Queue item 9 (L1): the vacated slot X (0f when no drag-out).
            dragOutGapX = world.defensiveStance.dragOutGapX,
            // RecoveryTurnPush: the long-ball signal + the keeper's
            // threat priority (locals above, read once per frame).
            longBall = longBall,
            threatPriority = threatPriority,
            // L14: the tracked defender's home on the tight line.
            homeX = world.defenderHome.x,
            homeY = world.defenderHome.y,
            homeFound = world.defenderHome.found,
            // B5: the raw user line (VisionCore → world store).
            // Letter F (item 19): userLineX/Spread/Found deleted —
            // zero frame readers; the derived stance above stays live.
            // Midfield (queue item 5, batch midfield): the measured line
            // + its compactness, and the stance-derived fallback.
            midfieldLineX = world.midfieldLine.averageX,
            midfieldMinX = world.midfieldLine.minX,
            midfieldMaxX = world.midfieldLine.maxX,
            midfieldSpread = (world.midfieldLine.maxX - world.midfieldLine.minX).coerceAtLeast(0f),
            midfieldFound = world.midfieldLine.found,
            midfieldCompactness = world.midfieldCompactnessResult.compactness,
            midfieldConfidence = world.midfieldCompactnessResult.confidence,
            stanceMidfieldX = world.defensiveStance.midfieldX,
            stanceMidfieldSpread = world.defensiveStance.midfieldSpread,
            stanceMidfieldFound = world.defensiveStance.found,
            // B4: the low-block movement list. Queue item 9 (L2) resolved
            // QD-3: the gate is the engine's own active flag (ball deep
            // on the X axis, own goal known), not list non-emptiness —
            // the list is non-empty even while inactive (hold positions),
            // so isNotEmpty() would have made the block "active" on
            // every frame with defenders tracked.
            lowBlockMovements = world.lowBlockMovements,
            lowBlockActive = LowBlockContainmentEngine.QD3_AXIS_RESOLVED && world.lowBlockActive,
            // D13: the user's through-press state + the B9 lead target.
            // throughPressed is a candidate, not a confirmed press.
            throughPressed = ControlMappingTrainer.throughPressCandidateFresh(),
            // UserIntentVision (Tier 2): per-slot hold mask, same
            // candidate semantics as throughPressed (0 = none held).
            userIntentMask = UserIntentVision.heldSlotMask(),
            // CURSOR-ID: the ring identity computed above.
            cursorId = cursorId,
            // RING STATE -> DASH PROXY (#45): the ring reader's colour
            // state from the world store (VisionCore) — CYAN = dashing
            // / in possession, PALE = not. A dash/possession proxy,
            // never "Dash pressed" as fact.
            isDashing = world.isDashing,
            // KNOB DIRECTION: the live deflection from UserIntentVision
            // (null = no direction known; same freshness as the mask).
            userIntentDirection = UserIntentVision.currentDirection(),
            throughReceiverX = world.throughBallAnalysis.lanes.firstOrNull { it.viable }?.lane?.receiver?.x ?: 0f,
            throughReceiverY = world.throughBallAnalysis.lanes.firstOrNull { it.viable }?.lane?.receiver?.y ?: 0f,
            throughLeadX = world.throughBallAnalysis.lanes.firstOrNull { it.viable }?.leadX ?: 0f,
            throughLeadY = world.throughBallAnalysis.lanes.firstOrNull { it.viable }?.leadY ?: 0f,
            throughLaneViable = world.throughBallAnalysis.lanes.any { it.viable },
            attackDirection = AttackAxisModel.directionIfConfident(),
            captureWidth = com.assistant.vision.CameraProfile.captureWidth.toFloat(),
            captureHeight = com.assistant.vision.CameraProfile.captureHeight.toFloat()
        )
        val now = System.nanoTime()
        // No68-C-D15: the +50 ms used to be a bare magic number on top of an
        // unmeasured latency (capturedAtNanos was the acquire time, not the
        // frame's own timestamp). It is the prediction horizon — where the
        // ball/players will be when the gesture lands — not a measured
        // delay. Named so it reads as a horizon, not a fudge factor; the
        // measured part now comes from Image.getTimestamp() (OverlayService
        // passes it, with an acquire-time fallback). The 100 ms cap is a
        // tactical bound: do not re-tune either number silently.
        val leadMs = ((now - capturedAtNanos).coerceAtLeast(0) / 1e6f + PREDICTION_LEAD_MS).coerceAtMost(100f)
        // PULSE-1: end-to-end saturation leg (measurement only — the cap
        // and PREDICTION_LEAD_MS above are unchanged).
        try { com.assistant.RuntimePulseEngine.recordAssemble(capturedAtNanos, now, leadMs) } catch (_: Throwable) { }
        try { com.assistant.latency.AntiLatencyHub.recordFrameLeadApplied(leadMs) } catch (_: Throwable) { }
        // Queue item 22 (leadMs loophole fix, Ed's decision 2026-11-21):
        // leadMs above stays the 100 ms-capped FRAME lead — it feeds
        // recordAssemble (so the PIPELINE_LATENCY sat rate keeps meaning
        // "age + 50 exceeded 100") and predictedAtNanos (ExecutionPolicy
        // clamps its dt to [0, 100 ms]). requestedLeadMs is the lead the
        // projector may actually use: the same age + 50 ms, capped at
        // 200. PredictiveState enforces the per-entity ceiling — a
        // straight-moving entity may use up to 200 ms on a late frame,
        // a turning entity is capped at 100 ms (today's behaviour).
        // PREDICTION_LEAD_MS and the 100 ms cap are NOT re-tuned here.
        val requestedLeadMs = ((now - capturedAtNanos).coerceAtLeast(0) / 1e6f + PREDICTION_LEAD_MS)
            .coerceAtMost(com.assistant.runtime.PredictiveState.EXTENDED_CAP_MS)
        // Queue item 7 (F5): end-to-end latency measurement — record the
        // age at assemble time + whether the 100 ms cap bound the lead.
        // Measurement only; the cap and PREDICTION_LEAD_MS are unchanged.
        val width = observedFrame.captureWidth; val height = observedFrame.captureHeight
        // PS-D3 (batch 5): the layout check + predictor reset + layout
        // assign used to be three unsynchronised steps on shared singleton
        // state, while overlapping visionScope launches run assemble()
        // concurrently — one frame could project against a predictor
        // another frame had just cleared for a new layout (velocity lost
        // for a frame). All three steps now run under the predictor's own
        // monitor (project/retain/reset are @Synchronized on it), so the
        // check-reset-assign is atomic against every project() call.
        synchronized(predictor) {
            if (predictionLayout != width to height) {
                predictor.reset(); predictionLayout = width to height
            }
        }
        val ball = if (ballSeen) predictor.project(Int.MIN_VALUE, ballX, ballY, capturedAtNanos, requestedLeadMs, width, height)
            else com.assistant.runtime.PredictedPoint(ballX, ballY, 0f, 0f)
        val ballFallbackVx = if (ballSeen && observedFrame.ballVelocityX.isFinite() && observedFrame.ballVelocityY.isFinite() &&
            hypot(observedFrame.ballVelocityX.toDouble(), observedFrame.ballVelocityY.toDouble()) > 0.25 &&
            ball.vxPerSecond == 0f && ball.vyPerSecond == 0f
        ) observedFrame.ballVelocityX * 20f else ball.vxPerSecond
        val ballFallbackVy = if (ballSeen && observedFrame.ballVelocityX.isFinite() && observedFrame.ballVelocityY.isFinite() &&
            hypot(observedFrame.ballVelocityX.toDouble(), observedFrame.ballVelocityY.toDouble()) > 0.25 &&
            ball.vxPerSecond == 0f && ball.vyPerSecond == 0f
        ) observedFrame.ballVelocityY * 20f else ball.vyPerSecond
        val projected = observedFrame.entities.map { entity ->
            val point = predictor.project(entity.id, entity.x, entity.y, capturedAtNanos, requestedLeadMs, width, height)
            val (fusedVx, fusedVy) = fuseKinematicsVelocity(
                entity.velocityXPerSecond, entity.velocityYPerSecond,
                point.vxPerSecond, point.vyPerSecond
            )
            entity.copy(x = point.x, y = point.y, velocityXPerSecond = fusedVx, velocityYPerSecond = fusedVy)
        }
        predictor.retain(projected.map { it.id }.toSet() + if (ballSeen) setOf(Int.MIN_VALUE) else emptySet())
        // B8: the projection shift follows the PASSING receiver now
        // (passingTarget), not the crossing lane's receiver.
        val receiver = passingTarget?.receiverId
        val before = observedFrame.entities.firstOrNull { it.id == receiver }
        val after = projected.firstOrNull { it.id == receiver }
        val frame = observedFrame.copy(ballX = ball.x, ballY = ball.y, entities = projected,
            ballVelocityXPerSecond = ballFallbackVx, ballVelocityYPerSecond = ballFallbackVy,
            capturedAtNanos = capturedAtNanos, predictedAtNanos = capturedAtNanos + (leadMs * 1e6f).toLong(),
            passTargetX = passTargetX + if (before != null && after != null) after.x - before.x else 0f,
            passTargetY = passTargetY + if (before != null && after != null) after.y - before.y else 0f,
            passTargetId = receiver)
        // G-C (batch 4, D12): copy the match state the OCR already
        // parsed (MatchStateEngine — one volatile read, no new load).
        // G-F / G-O (batch 4): publish the marking assignments + the
        // overload plan (primary + secondary) computed from the
        // projected entities. The secondary marker is PUBLISHED ONLY —
        // no second-player control exists to drive it.
        val matchState = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
        val marking = if (!frame.hasBall) {
            try { MarkingEngine.assign(frame) } catch (_: Throwable) { emptyList() }
        } else emptyList()
        val overload = if (!frame.hasBall) {
            try { OverloadMarkingEngine.plan(frame) } catch (_: Throwable) {
                OverloadPlan(null, null, null, 0f, 0f)
            }
        } else OverloadPlan(null, null, null, 0f, 0f)
        val markingWithOverload = if (overload.opponentId != null && overload.secondaryDefenderId != null) {
            val already = marking.any {
                it.opponentId == overload.opponentId && it.defenderId == overload.secondaryDefenderId
            }
            if (already) marking else marking + MarkingAssignment(
                defenderId = overload.secondaryDefenderId,
                opponentId = overload.opponentId,
                targetX = overload.targetX,
                targetY = overload.targetY
            )
        } else marking
        // DEFECT 22 — DROPPED on rebase (R2): live already writes
        // longBall/threatPriority above (keeperDecision at the top of
        // assemble(), same source: GoalkeeperDecisionRegistry +
        // LongBallCounterEngine.detected). Keeping this block would
        // duplicate the locals in this scope (compile error). The
        // enriched copy below still sets longBall/threatPriority —
        // now from live's locals.
        // DEFECT 5 — dragged-out identity (producer computes, assembler
        // publishes). Projected entities: the frame's own positions.
        // Keeper excluded: the keeper is never the dragged-out defender.
        val dragOut = try {
            DefensiveStanceProducer.identifyDraggedOut(
                defenders = frame.entities.filter { it.teammate && !it.isGoalkeeper },
                lineX = world.defensiveStance.lineX,
                lineFound = world.defensiveStance.found,
                homeX = world.defenderHome.x,
                homeY = world.defenderHome.y,
                homeFound = world.defenderHome.found,
                homeDefenderId = frame.defenderId,
                captureWidth = frame.captureWidth
            )
        } catch (_: Throwable) { DefensiveStanceProducer.DraggedOutResult() }
        // Midfield analogue of the drag-out pair, against the measured
        // midfield line (fallback: the stance midfield). 30% bound
        // (D14 midfield). -1/0f when no midfield line or no band man.
        val midfieldDragOut = try {
            val midLineX = when {
                world.midfieldLine.found -> world.midfieldLine.averageX
                world.defensiveStance.found -> world.defensiveStance.midfieldX
                else -> Float.NaN
            }
            if (!midLineX.isFinite()) DefensiveStanceProducer.DraggedOutResult()
            else {
                val band = frame.entities.filter { it.teammate && !it.isGoalkeeper &&
                    if (world.midfieldLine.found) it.x in world.midfieldLine.minX..world.midfieldLine.maxX
                    else kotlin.math.abs(it.x - midLineX) <= world.defensiveStance.midfieldSpread }
                DefensiveStanceProducer.identifyDraggedOut(
                    defenders = band,
                    lineX = midLineX,
                    lineFound = true,
                    homeX = 0f, homeY = 0f, homeFound = false, homeDefenderId = null,
                    captureWidth = frame.captureWidth,
                    dragOutFraction = DefensiveStanceProducer.MAX_MIDFIELD_SPREAD_FRACTION
                )
            }
        } catch (_: Throwable) { DefensiveStanceProducer.DraggedOutResult() }
        // Unmarked opponents: opponent entities with no marking
        // assignment this frame (marking plan computed just above).
        val markedOpponentIds = markingWithOverload.map { it.opponentId }.toSet()
        val unmarkedOpponentIds = frame.entities
            .filter { !it.teammate && it.id !in markedOpponentIds }
            .map { it.id }
        val latencySnap = try { com.assistant.latency.AntiLatencyHub.current() } catch (_: Throwable) { com.assistant.latency.LatencySnapshot() }
        val enriched = frame.copy(
            matchMinute = matchState.minute,
            matchScoreFor = matchState.scoreFor,
            matchScoreAgainst = matchState.scoreAgainst,
            matchPhase = matchState.phase,
            matchStateKnown = matchState.known,
            markingAssignments = markingWithOverload,
            overloadOpponentId = overload.opponentId,
            overloadSecondaryId = overload.secondaryDefenderId,
            // Q68-80 (batch 5b): the overload-balance fields the overload
            // engines already compute, copied from the world state so the
            // live frame names which side the overload favours.
            centralControl = world.centralOverloadDetectionResult.centralControl,
            leftWingAdvantage = world.wingOverloadDetectionResult.leftWingAdvantage,
            rightWingAdvantage = world.wingOverloadDetectionResult.rightWingAdvantage,
            // DEFECT 22: the long-ball signal + keeper threat priority.
            longBall = longBall,
            threatPriority = threatPriority,
            // DEFECT 5: the dragged-out defender's id + goalside gap Y.
            draggedOutDefenderId = dragOut.defenderId,
            dragOutGapY = dragOut.gapY,
            // Midfield drag-out pair + the unmarked-opponent list.
            // defenseMode stays the HOLD default: no producer sets it
            // in this slice (mode contributors own it). switchCandidateId
            // stays -1: BLOCKED, no arrow signal exists (see frame).
            midfieldDragOutDefenderId = midfieldDragOut.defenderId,
            midfieldDragOutGapX = midfieldDragOut.gapX,
            unmarkedOpponentIds = unmarkedOpponentIds,
            latency = latencySnap
        )
        val worldState = try {
            ActionPhaseEstimator.update(enriched, scene)
        } catch (_: Throwable) {
            null
        }
        val enrichedWithWorld = if (worldState != null) enriched.copy(worldState = worldState) else enriched
        lastFrame = enrichedWithWorld
        // CURSOR-ID (Phase 5): the first consumer hook is observation
        // only — log the ring identity against the defenderId the
        // frame carries, so a session proves whether the "controlled
        // defender" IS the cursor player. Throttled to one line per
        // second (same cadence guard as the N3 TRUST_REJECT log).
        // No consumer behaviour changes in this piece.
        try {
            val nowCursorMs = System.currentTimeMillis()
            if (enriched.cursorId != null && nowCursorMs - lastCursorLogMs >= 1000L) {
                lastCursorLogMs = nowCursorMs
                com.assistant.diagnostic.RuntimeLogger.log(
                    "CURSOR id=${enriched.cursorId} defenderId=${enriched.defenderId ?: -1} " +
                        "match=${enriched.cursorId == enriched.defenderId}",
                    "CURSOR"
                )
            }
        } catch (_: Throwable) { }
        return enrichedWithWorld
    }

    fun current(): RuntimeFrame? = lastFrame

    internal fun seedFrameForTest(frame: RuntimeFrame) {
        lastFrame = frame
    }

    /**
     * Fuses SceneTracker's EMA-smoothed per-second velocity with PredictiveState's
     * single-frame differentiation so resets/first frames never zero valid motion,
     * steady runs damp single-frame quantization spikes (70/30 tracked/projected),
     * and sharp turns react promptly (40/60 tracked/projected).
     */
    internal fun fuseKinematicsVelocity(
        trackedVx: Float,
        trackedVy: Float,
        projectedVx: Float,
        projectedVy: Float
    ): Pair<Float, Float> {
        val trackedValid = trackedVx.isFinite() && trackedVy.isFinite()
        val projValid = projectedVx.isFinite() && projectedVy.isFinite()
        val trackedSpeed = if (trackedValid) kotlin.math.hypot(trackedVx.toDouble(), trackedVy.toDouble()).toFloat() else 0f
        val projSpeed = if (projValid) kotlin.math.hypot(projectedVx.toDouble(), projectedVy.toDouble()).toFloat() else 0f
        return when {
            trackedSpeed > 1f && projSpeed > 1f -> {
                val cosAngle = (trackedVx * projectedVx + trackedVy * projectedVy) / (trackedSpeed * projSpeed)
                val sharpTurn = projSpeed >= 40f && cosAngle.isFinite() && cosAngle < 0.5f
                val wProj = if (sharpTurn) 0.60f else 0.30f
                val wTrack = 1f - wProj
                (trackedVx * wTrack + projectedVx * wProj) to (trackedVy * wTrack + projectedVy * wProj)
            }
            trackedSpeed > 1f -> trackedVx to trackedVy
            projValid && projSpeed > 1f -> projectedVx to projectedVy
            else -> 0f to 0f
        }
    }

    fun reset() {
        // PS-D3 (batch 5): same monitor as the layout check in assemble()
        // — the predictor reset and the layout clear must not interleave
        // with another frame's check-reset-assign.
        synchronized(predictor) {
            predictor.reset()
            predictionLayout = null
        }
        frameCounter.set(0L)
        lastFrame = null
        try { ActionPhaseEstimator.reset() } catch (_: Throwable) { }
    }

    fun frameRuntimeSnapshot(): Map<String, Any> {
        val f = lastFrame ?: return mapOf("frames" to frameCounter.get(), "state" to "cold")
        return mapOf(
            "frames" to frameCounter.get(),
            "frameId" to f.frameId,
            "hasBall" to f.hasBall,
            "players" to f.playerCount,
            "opponents" to f.opponentCount,
            "viableLanes" to f.viableLaneCount,
            "zones" to "L${f.zones.leftOurs}v${f.zones.leftTheirs} M${f.zones.midOurs}v${f.zones.midTheirs} R${f.zones.rightOurs}v${f.zones.rightTheirs}",
            "passTargetX" to f.passTargetX,
            "passTargetY" to f.passTargetY,
            "goalDetected" to f.goalDetected,
            "goalConfidence" to f.goalConfidence,
            "confidence" to f.confidence,
            "trusted" to f.trusted,
            // L10/D8/L13/L14 (batch 1): the learning readout, cross type,
            // stance and home, so a live frame state names them.
            "crossType" to f.crossType.name,
            "opponentAggression" to f.opponentAggression,
            "offsideRisk" to f.offsideRisk,
            "counterattack" to f.counterattackDetected,
            // Phase L (L-5): temporalConfidence was the one surviving
            // learning field with no reader anywhere and no snapshot
            // entry — the RuntimeFrame comment's "reach frameRuntimeSnapshot
            // (display)" claim was false for it. First live reader:
            // MainActivity's diagnostics dump iterates the whole map.
            "temporalConfidence" to f.temporalConfidence,
            "defensiveLineX" to f.defensiveLineX,
            "stanceTight" to f.stanceTight,
            "dragOutHeld" to f.dragOutHeld,
            "dragOutGapX" to f.dragOutGapX,
            // RecoveryTurnPush: the long-ball signal + threat priority.
            "longBall" to f.longBall,
            "threatPriority" to f.threatPriority,
            "homeFound" to f.homeFound,
            // Midfield (queue item 5, batch midfield): the measured line
            // + its compactness, and the stance-derived fallback X.
            "midfieldLineX" to f.midfieldLineX,
            "midfieldFound" to f.midfieldFound,
            "midfieldCompactness" to f.midfieldCompactness,
            "stanceMidfieldX" to f.stanceMidfieldX,
            // G-C/G-F/G-O (batch 4): match state + marking/overload plan.
            "matchMinute" to f.matchMinute,
            "matchScore" to "${f.matchScoreFor}-${f.matchScoreAgainst}",
            "matchPhase" to f.matchPhase.name,
            "markingAssignments" to f.markingAssignments.size,
            "overloadOpponent" to (f.overloadOpponentId ?: -1),
            "overloadSecondaryId" to (f.overloadSecondaryId ?: -1),
            // Q68-80 (batch 5b): overload balance — which side the
            // overload favours (0 = no measured advantage).
            "centralControl" to f.centralControl,
            "leftWingAdvantage" to f.leftWingAdvantage,
            "rightWingAdvantage" to f.rightWingAdvantage,
            // Defence contract: dragged-out identity (D5), frame mode,
            // switch candidate (BLOCKED, -1 until the arrow reader
            // exists). longBall/threatPriority are published above
            // (live writer, RecoveryTurnPush section) — not repeated.
            "draggedOutDefenderId" to f.draggedOutDefenderId,
            "dragOutGapY" to f.dragOutGapY,
            "defenseMode" to f.defenseMode.name,
            "midfieldDragOutDefenderId" to f.midfieldDragOutDefenderId,
            "unmarkedOpponents" to f.unmarkedOpponentIds.size,
            "switchCandidateId" to f.switchCandidateId,
            // CURSOR-ID (Phase 5, step 1, live): the ring identity on
            // the frame (-1 = no ring this frame) + whether the named
            // defender is the cursor player.
            "cursorId" to (f.cursorId ?: -1),
            "cursorIsDefender" to (f.cursorId != null && f.cursorId == f.defenderId)
        )
    }
}

/* ========
FrameDropCompensationEngine
======== */
