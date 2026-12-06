// Guard header removed under Ed's explicit override for this file only
// (2026-11-12, Patch 5): Ed overrode the guard lock so the fabricated
// goalkeeper fallbacks, the back-to-back recovery calls and the missing
// centre-recovery count in this file can be fixed truthfully.
package com.assistant.overlay.interceptor


import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.atan2
import kotlin.math.hypot

import com.assistant.overlay.interceptor.GoalkeeperMetricsRegistry
import com.assistant.overlay.interceptor.GoalkeeperStateMachine
import com.assistant.overlay.interceptor.GoalkeeperState


import com.assistant.overlay.interceptor.ThreatType
import com.assistant.overlay.interceptor.ThreatZone
import com.assistant.overlay.interceptor.ThreatDecision

import com.assistant.overlay.interceptor.GoalkeeperActionRouter
import com.assistant.overlay.interceptor.GoalkeeperExecutionEngine
import com.assistant.execution.ContributionRegistry
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.overlay.repository.GoalkeeperRuntimeState

object OmnipotentGoalkeeperEngine {
    // No65-D13: the ballTrajectory array + BALL_* consts are gone — the
    // array was written on every defensive-layer call and never read
    // anywhere, and the ball velocity params fed only that dead write.
    // LIGHTWEIGHT-2E (1b): shot-power rush boost. 0f = today's
    // behaviour (keeper urgency ignores shot power). Declared here so
    // the parameter exists with its default; WIRING into rush urgency
    // is a 2E-second-stage item (reads BallTrajectoryPredictor
    // .current().lastKickSpeedMs once the px->m scale is calibrated).
    // Until wired it is inert — do not mistake the declaration for
    // the effect.
    @Volatile var shotPowerRushBoost: Float = 0f

    @Volatile private var lastGkLayerTimestamp = 0L

    // Item 12 (A10): which defensive-layer action fired last, so the
    // save evaluation is suppressed only after a committed RUSH — a
    // six-yard REFLEX micro-swipe must not swallow a shot evaluation
    // for the whole frame. Reset at the top of every scan.
    @Volatile private var lastDefensiveAction = DefensiveAction.NONE
    private enum class DefensiveAction { NONE, RUSH, REFLEX }




    fun processGoalkeeperDefensiveLayer(
        ballX: Float, ballY: Float,
        gkX: Float, gkY: Float,
        nearestAttackerX: Float, nearestAttackerY: Float,
        pressureButtonX: Float, pressureButtonY: Float,
        joystickX: Float, joystickY: Float,
        screenWidth: Float = com.assistant.vision.CameraProfile.captureWidthOrFallback(),
        screenHeight: Float = com.assistant.vision.CameraProfile.captureHeightOrFallback(),
        // Item 12 (A2): renamed — this was never an attacker check, it
        // is a ball-Y danger-zone check (ball below 0.70h, 0.55h in
        // aggressive mode). The name lied about what it gates.
        isBallInDangerZone: Boolean = true,
        isGkDetected: Boolean = true
    ): Boolean {
        if (!com.assistant.VisionTrust.isGameForeground() || !com.assistant.SmartAssistRepository.enabled() || !GoalkeeperRuntimeState.enabled) return false
        val now = System.currentTimeMillis()
        if (now - lastGkLayerTimestamp < 8L) return false // 8 ms minimum inter-call gap (~0.16 of a 50 ms processed frame at 20 fps; binds only on same-frame re-entry, not a display cadence)
        lastGkLayerTimestamp = now

        // FABRICATED-THREAT GATE: Require valid detected positions
        if (!isBallInDangerZone || !isGkDetected) return false

        // GHOST GATE (2026-11-25, v268 session PROVEN): the phase-100
        // rush and the phase-101 reflex below both fired on ANY nearest
        // attacker within range, with no possession check — 194
        // phase-100 + 24 phase-101 accepted dispatches in the 2m44s
        // bypass-ON window, the largest live ghost source. Both arms
        // now require the sanctioned 1v1 test (the same
        // PreShotRushEngine.shouldRush the pre-shot rush and the
        // SAVE-band router RUSH arm already use): the attacker must be
        // within 200 px of the keeper AND within 60 px of the ball
        // (the repo's possession rule) AND the keeper must not already
        // be closing on him fast. A nearby attacker without the ball
        // is not a 1v1 breakaway — no dispatch. The save evaluation
        // is untouched and still runs every frame; a gated-out rush
        // leaves lastDefensiveAction NONE, so nothing swallows it.
        val keeperVel = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
        val genuineOneVsOne = PreShotRushEngine.shouldRush(
            gkX, gkY,
            keeperVel?.velocityX ?: 0f, keeperVel?.velocityY ?: 0f,
            nearestAttackerX, nearestAttackerY, ballX, ballY
        )

        // 1. MITIGATING SCENARIOS 1 & 5: Through-Balls and Composed 1v1 Breakaways
        // GHOST GATE: distance alone no longer dispatches — genuineOneVsOne
        // (possession + 1v1) must also hold, see above.
        // Batch-trajectory (B): measure the rush from where the keeper
        // WILL be in 6 frames (~300 ms at the 20 fps processed rate),
        // not where he is. KeeperTrajectoryPredictor.interceptPosition
        // returns the predicted position when fresh and the current
        // position otherwise, so a stale prediction behaves exactly
        // like today. A keeper already moving toward the attacker
        // rushes on time instead of late; one moving away is not
        // rushed on a distance he will never close.
        val (rushGkX, rushGkY) =
            com.assistant.KeeperTrajectoryPredictor.interceptPosition(gkX, gkY)
        val attackerToGkDistance = hypot((nearestAttackerX - rushGkX).toDouble(), (nearestAttackerY - rushGkY).toDouble())

        if (genuineOneVsOne && attackerToGkDistance < 200.0) {
                // Route GK RUSH through ContributionRegistry.offer - the emergency lane (Downward swipe on Pressure Button)
                // SPLENDOR_P12_T3_RUSH: the rush was identical at distance 31
                // and 185 (fixed swipe + 55ms). Scale by the computed distance.
                val rushScale = (attackerToGkDistance / 200.0).toFloat().coerceIn(0f, 1f)
                val targetRushY = pressureButtonY + (screenHeight * 0.12f * rushScale)
                
                val rushRequest = ExecutionRequest(
                    source = ExecutionSource.GOALKEEPER,
                    // No64-D31: phase 100 — the defensive-layer rush used
                    // phase 5, which collides with RUSH_OUT.ordinal (5):
                    // a pending rush reservation-blocked a same-phase save
                    // offer (and vice versa) for up to 300 ms.
                    phase = 100,
                    // no59 ITEM 1: carry the engine name to the dispatch log.
                    engine = "OmnipotentGoalkeeperEngine",
                    startX = pressureButtonX,
                    startY = pressureButtonY,
                    endX = pressureButtonX,
                    endY = targetRushY,
                    duration = (30L + (25L * rushScale).toLong())
                )

                if (ContributionRegistry.offer(rushRequest)) {
                    com.assistant.SmartAssistMetrics.recordGoalkeeperShadow(
                        rushRequest,
                        "phase-100 goalkeeper rush submitted unchanged as shadow-observed emergency gesture"
                    )
                    lastGkLayerTimestamp = now
                    lastDefensiveAction = DefensiveAction.RUSH
                    com.assistant.diagnostic.RuntimeLogger.log("GK_LAYER 1v1 rush bus-enqueued actionId=${rushRequest.actionId} dist=${attackerToGkDistance.toInt()} predGk=(${rushGkX.toInt()},${rushGkY.toInt()})", "GOALKEEPER")
                    return true
                }
        }

        // 2. MITIGATING SCENARIO 2: Close-Range Six-Yard Combination Play
        val sixYardTop = screenHeight * 0.75f
        val goalAreaLeft = screenWidth * 0.32f
        val goalAreaRight = screenWidth * 0.68f

        val isBallInSixYardBox = ballY > sixYardTop && ballX in goalAreaLeft..goalAreaRight
        // GHOST GATE: box position alone no longer dispatches — a loose
        // ball in the box with no attacker in possession is not a
        // combination play. genuineOneVsOne (possession + 1v1) must hold.
        if (genuineOneVsOne && isBallInSixYardBox) {
            // FORCE REACTION REFLEX: Micro-tap on Directional Joystick toward incoming ball
            val interceptAngle = atan2((ballY - gkY).toDouble(), (ballX - gkX).toDouble())
            val swipeRadius = screenHeight * 0.08f
            
            val joyTargetX = (joystickX + (cos(interceptAngle) * swipeRadius)).toFloat().coerceIn(0f, screenWidth)
            val joyTargetY = (joystickY + (sin(interceptAngle) * swipeRadius)).toFloat().coerceIn(0f, screenHeight)

            val reflexRequest = ExecutionRequest(
                source = ExecutionSource.GOALKEEPER,
                // No64-D31: phase 101 — the defensive-layer reflex used
                // phase 6, which collides with BLOCK_LEFT.ordinal (6).
                phase = 101,
                // no59 ITEM 1: carry the engine name to the dispatch log.
                engine = "OmnipotentGoalkeeperEngine",
                startX = joystickX,
                startY = joystickY,
                endX = joyTargetX,
                endY = joyTargetY,
                duration = 20L
            )

            if (ContributionRegistry.offer(reflexRequest)) {
                com.assistant.SmartAssistMetrics.recordGoalkeeperShadow(
                    reflexRequest,
                    "phase-101 goalkeeper reflex submitted unchanged as shadow-observed emergency gesture"
                )
                lastGkLayerTimestamp = now
                lastDefensiveAction = DefensiveAction.REFLEX
                com.assistant.diagnostic.RuntimeLogger.log("GK_LAYER close-range reflex pulse bus-enqueued actionId=${reflexRequest.actionId}", "GOALKEEPER")
                return true
            }
        }

        return false
    }

    // Queue item 13: the nearest live opponent to the ball (same query
    // runPreShotRushIfNeeded uses) — shared by the pre-shot rush and
    // the SAVE-band router RUSH arm, so both read the same 1v1.
    private fun nearestAttackerToBall(
        ballX: Float,
        ballY: Float,
        scene: com.assistant.SceneSnapshot?
    ): com.assistant.TrackedPlayer? {
        if (scene == null) return null
        var best: com.assistant.TrackedPlayer? = null
        var bestDist = Float.MAX_VALUE
        for (p in scene.trackedPlayers) {
            if (p.isUserTeam || p.isGoalkeeper) continue
            if (p.lastSeenFrame != scene.frameNumber) continue
            val d = kotlin.math.hypot(p.x - ballX, p.y - ballY)
            if (d < bestDist) { bestDist = d; best = p }
        }
        return best
    }

    // Item 12 (12a) — PRE-SHOT 1v1 rush. Runs every frame on real
    // tracked positions (keeper + nearest opponent to the ball + ball),
    // with NO gauge input: the keeper must close on a 1v1 attacker
    // BEFORE the shot gauge appears, not after it. Offers through the
    // defensive layer with the real attacker (not the gauge pixel); the
    // layer records RUSH, so the anomaly path below skips its own rush
    // and the save evaluation still runs for a REFLEX-only frame.
    private fun runPreShotRushIfNeeded() {
        if (!GoalkeeperRuntimeState.enabled) return
        val scene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return
        val hasRealGk = scene.goalkeeperX != 0f && scene.goalkeeperY != 0f
        if (!hasRealGk) return
        if (scene.trackedBallX == 0f && scene.trackedBallY == 0f) return
        val attacker = nearestAttackerToBall(scene.trackedBallX, scene.trackedBallY, scene) ?: return
        // Keeper velocity is per-frame in the predictor — the same unit
        // PreShotRushEngine takes, so no fps is guessed.
        val pred = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
        if (!PreShotRushEngine.shouldRush(
                scene.goalkeeperX, scene.goalkeeperY,
                pred?.velocityX ?: 0f, pred?.velocityY ?: 0f,
                attacker.x, attacker.y, scene.trackedBallX, scene.trackedBallY
            )
        ) return
        val pressureSlot = com.assistant.ControlMappingTrainer.slotCenter(4)
        processGoalkeeperDefensiveLayer(
            ballX = scene.trackedBallX,
            ballY = scene.trackedBallY,
            gkX = scene.goalkeeperX,
            gkY = scene.goalkeeperY,
            nearestAttackerX = attacker.x,
            nearestAttackerY = attacker.y,
            pressureButtonX = capturedWidth * pressureSlot.first,
            pressureButtonY = capturedHeight * pressureSlot.second,
            joystickX = capturedWidth * com.assistant.ControlMappingTrainer.joystickCenterX(),
            joystickY = capturedHeight * com.assistant.ControlMappingTrainer.joystickCenterY(),
            screenWidth = capturedWidth,
            screenHeight = capturedHeight,
            isBallInDangerZone = true,
            isGkDetected = true
        )
    }

    // No65-D15: 0f, not the old 1650x720 landscape defaults — those values
    // were never observed (scanFrame always sets both from the frame before
    // any read) and contradicted the live 288x640 portrait capture.
    @Volatile private var capturedWidth = 0f
    @Volatile private var capturedHeight = 0f
    private val executionCoordinates = FloatArray(4)


    // W-Native (Phase 2): the native gauge scan. Tries
    // NativeBridge.nativeShotScan first when the library is ready, and
    // falls back to AdaptiveGaugeClassifier.scan() (Kotlin) on ANY
    // failure — native not ready, a non-direct frame buffer, a negative
    // C error code, a malformed out array, or a native hit the Kotlin
    // rule rejects. The Kotlin path stays the default: the native path
    // is an optimisation, never a hard requirement. The downstream
    // fusion/confidence path is unchanged — a native hit is returned
    // as the same GaugeHit shape the Kotlin path produces (frame-
    // relative x/y, Kotlin match score, model confidence).
    //
    // ROI BUFFER (zero-copy slice, no per-frame pixel copy): the C code
    // walks the buffer as if it IS the ROI (GetDirectBufferAddress, no
    // offsets), so the full-frame buffer cannot be passed directly.
    // Instead the ROI is exposed as a slice: duplicate the frame buffer,
    // set position to the ROI's first byte (roi.y * rowStride +
    // roi.x * 4), slice. The slice's base address IS the ROI start, so
    // C's (0,0) is the ROI's top-left and its rowStride walk lands on
    // the frame's rows (rowStride stays the FULL-frame rowStride, which
    // satisfies C's rowStride >= w * pixelStride check). Cost: two
    // small buffer-view objects per scan, zero pixel bytes copied, zero
    // heap allocation of pixel data. The alternative — copying the ROI
    // rows into a preallocated reusable direct ByteBuffer — would
    // memcpy up to 288x160x4 = 184,320 bytes per scan (3.7 MB/s at
    // 20 fps) for no benefit, so the slice is used.
    // Margin note: for the initial ROI at 288x640 the slice capacity
    // exceeds C's required byte count by exactly 1 byte (184,320 vs
    // 184,319); C's own -4 capacity check is the guard, and a -4 falls
    // back to the Kotlin scan. A non-direct frame buffer makes
    // GetDirectBufferAddress return null (-2) and also falls back.
    //
    // CORRECTNESS (why a native miss may skip the Kotlin scan, and why
    // a native hit is re-verified): exportRgbRules() returns RGB
    // bounding boxes that are SUPERSETS of the HSV tolerance boxes, so
    // a native miss is a true miss — no Kotlin pixel could match — and
    // the Kotlin scan is skipped outright. A native hit may be a false
    // positive of the superset (the WHITE box is the loosest), so the
    // single hit pixel is re-verified with
    // AdaptiveGaugeClassifier.matchScore(); only a pixel the Kotlin
    // rule accepts becomes a GaugeHit (and confirmHit()s the tracker,
    // exactly as the Kotlin scan does). A rejected hit falls through
    // to the full Kotlin scan, which finds the true first hit if any.
    private fun scanGaugeNativeOrKotlin(
        buffer: ByteBuffer, width: Int, height: Int, rowStride: Int
    ): AdaptiveGaugeClassifier.GaugeHit {
        if (com.assistant.NativeBridge.isNativeReady()) {
            try {
                val roi = GaugeRegionTracker.currentRoi(width, height)
                val model = AdaptiveGaugeClassifier.exportRgbRules()
                if (model.isNotEmpty() && model.size % 7 == 0) {
                    val roiBuffer = sliceRoiBuffer(buffer, roi, rowStride)
                    if (roiBuffer != null) {
                        val out = FloatArray(6)
                        val rc = com.assistant.NativeBridge.nativeShotScan(
                            roiBuffer, roi.width, roi.height, rowStride, 4,
                            model, GaugeRegionTracker.SCAN_STRIDE_PX, out
                        )
                        if (rc >= 0 && out.size >= 6) {
                            if (out[0] == 1.0f) {
                                // Native hit (ROI-relative): re-verify the
                                // single pixel with the Kotlin rule.
                                val hitX = roi.x + out[1].toInt()
                                val hitY = roi.y + out[2].toInt()
                                val hitIndex = hitY * rowStride + hitX * 4
                                if (hitIndex >= 0 && hitIndex + 2 < buffer.capacity()) {
                                    val r = buffer.get(hitIndex).toInt() and 0xFF
                                    val g = buffer.get(hitIndex + 1).toInt() and 0xFF
                                    val b = buffer.get(hitIndex + 2).toInt() and 0xFF
                                    val score = AdaptiveGaugeClassifier.matchScore(r, g, b)
                                    if (score > 0f) {
                                        GaugeRegionTracker.confirmHit(hitX, hitY)
                                        return AdaptiveGaugeClassifier.GaugeHit(
                                            found = true, x = hitX, y = hitY,
                                            score = score,
                                            confidence = AdaptiveGaugeClassifier.confidence()
                                        )
                                    }
                                    // Superset false positive: fall through
                                    // to the full Kotlin scan below.
                                }
                            } else if (out[0] == 0.0f) {
                                // True miss (superset argument above):
                                // skip the Kotlin scan for this frame.
                                GaugeRegionTracker.noteMiss()
                                return AdaptiveGaugeClassifier.GaugeHit(
                                    found = false, x = 0, y = 0, score = 0f,
                                    confidence = AdaptiveGaugeClassifier.confidence()
                                )
                            }
                        }
                        // rc < 0 or malformed out: fall through to Kotlin.
                    }
                }
            } catch (_: Throwable) {
                // Any fault in the native attempt: Kotlin scan below.
            }
        }
        return AdaptiveGaugeClassifier.scan(buffer, width, height, rowStride)
    }

    /**
     * A zero-copy view of the ROI inside the full-frame buffer: the
     * slice's base address is the ROI's first byte. Returns null when
     * the ROI start is outside the buffer (caller falls back to the
     * Kotlin scan). The frame buffer must be direct for the C side to
     * read it — a non-direct buffer yields C error -2, also a
     * fallback, not a crash.
     */
    private fun sliceRoiBuffer(
        buffer: ByteBuffer, roi: GaugeRegionTracker.GaugeRoi, rowStride: Int
    ): ByteBuffer? {
        return try {
            val offset = roi.y * rowStride + roi.x * 4
            if (offset < 0 || offset >= buffer.capacity()) return null
            val dup = buffer.duplicate()
            dup.position(offset)
            dup.slice()
        } catch (_: Throwable) {
            null
        }
    }

    // [ACTIVE TELEMETRY BRIDGE] - 1000% Capacity Hardware Heuristic Scanner
    fun scanFrameForOpponentAnimation(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int = width * 4) {
        // No63-D26: the keeper ENABLED toggle did not gate this path.
        // processGoalkeeperDefensiveLayer() checks
        // GoalkeeperRuntimeState.enabled (:57), but
        // evaluateOpponentShotTrajectory() — the save path — never did:
        // with the keeper switch OFF, a gauge-pixel anomaly still
        // produced a save dispatch. The scan is the single choke point
        // (sole caller OverlayService:406), so gate here; when disabled
        // the scan does nothing at all (no decision write, no
        // GK_ZONE_SCAN line). This is a different gate from the
        // accessibility-connectivity note below, which is about dispatch
        // availability, not the user's keeper switch.
        if (!GoalkeeperRuntimeState.enabled) return
        lastDefensiveAction = DefensiveAction.NONE
        capturedWidth = width.toFloat()
        capturedHeight = height.toFloat()
        // LIGHTWEIGHT-2E3: bridge + resync deleted — the scan below
        // reads the ball straight from SceneTracker (fresh per frame),
        // so there is no slot to resync and no frozen ball.
        // Detection and decision readiness proceed regardless of dispatch availability.
        // REMOVED: if (isProcessingFrame) return. Frame scanning MUST NEVER be blocked by execution queue!

        // W (Phase 2): the gauge scan is AdaptiveGaugeClassifier.scan()
        // — same RGBA layout, stride 8, first-match-wins as the old
        // hardcoded loop, but the region is owned by GaugeRegionTracker
        // (initial bottom 25%, narrows on confirmed hits, widens on
        // misses) and the pixel test is the learned HSV model, not the
        // hardcoded ratios. The old :270/:304/:307 loop is gone; the
        // threat TYPE for the legacy priority path is re-read from the
        // hit pixel below (one classify call, same drop-in signature).
        // SPLENDOR_P12_T2_SCAN_GEOMETRY, as before: the scan row
        // fraction and pixel offset are never published as player
        // velocity / opponent distance — those fields stay at honest
        // defaults until a real tracker writes them.
        var gaugeHit = AdaptiveGaugeClassifier.GaugeHit(
            found = false, x = 0, y = 0, score = 0f,
            confidence = AdaptiveGaugeClassifier.confidence()
        )
        var anomalyDetected = false
        var detectedThreat = ThreatType.NONE
        var detectedZone = ThreatZone.CENTER
        var detectedX = 0
        var detectedY = 0

        try {
            gaugeHit = scanGaugeNativeOrKotlin(buffer, width, height, rowStride)
            if (gaugeHit.found) {
                detectedX = gaugeHit.x
                detectedY = gaugeHit.y
                detectedZone = ThreatZoneEngine.detect(detectedX, detectedY, width, height)
                val hitIndex = (detectedY * rowStride) + (detectedX * 4)
                if (hitIndex + 2 < buffer.capacity()) {
                    val r = buffer.get(hitIndex).toInt() and 0xFF
                    val g = buffer.get(hitIndex + 1).toInt() and 0xFF
                    val b = buffer.get(hitIndex + 2).toInt() and 0xFF
                    detectedThreat = AdaptiveGaugeClassifier.classify(r, g, b)
                }
                // The anomaly is the classifier's verdict (a
                // gauge-coloured pixel found), not the re-read type:
                // the type above only feeds the legacy priority path.
                anomalyDetected = true
            }
        } catch (t: Throwable) {
            android.util.Log.e("OmnipotentGoalkeeperEngine", "scan frame failed, anomaly detection skipped this frame", t)
            gaugeHit = AdaptiveGaugeClassifier.GaugeHit(
                found = false, x = 0, y = 0, score = 0f,
                confidence = AdaptiveGaugeClassifier.confidence()
            )
            anomalyDetected = false
            detectedThreat = ThreatType.NONE
            detectedX = 0
            detectedY = 0
            detectedZone = ThreatZone.CENTER
        }

        // Item 12 (A10): the result is no longer read — the RUSH state
        // lives in lastDefensiveAction, so this is a bare run block.
        run {
            val sceneNow = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return@run false
            val hasRealGk = sceneNow.goalkeeperX != 0f && sceneNow.goalkeeperY != 0f
            // FABRICATED-THREAT GATE: previously this layer ran on every frame and
            // invented the attacker (width/2, height*0.7) and the keeper
            // (width/2, height*0.9) whenever real telemetry was absent, so the
            // 1v1 rush fired from made-up coordinates and auto-swiped the
            // pressure button (ghost swipe). Require a real detected opponent
            // animation AND a real tracked keeper position before acting.
            // Item 12 (A10): also skip when the pre-shot rush already
            // committed this frame — a second RUSH offer for the same
            // moment only adds a bus reservation the keeper never uses.
            if (!anomalyDetected || !hasRealGk || lastDefensiveAction == DefensiveAction.RUSH) {
                false
            } else {
                // SPLENDOR_GK_REAL_THREAT_V1 - the attacker and the pressure
                // button were both fabricated here: the attacker was forced to
                // (width/2, height*0.7) and the pressure button to
                // (width*0.9, height*0.7). processGoalkeeperDefensiveLayer()
                // then computed attackerToGkDistance from that invented point
                // and, whenever it fell under 200, auto-submitted a Down-swipe
                // onto the pressure button - a gesture the player never asked
                // for (the ghost swipe). Use the genuinely detected threat pixel
                // for the attacker and the trainer's live pressure-button cell
                // for the button.
                val pressureSlot = com.assistant.ControlMappingTrainer.slotCenter(4)
                // Item 12 (F3) — CLOSED (lag fix, 2026-11-23): the
                // "attacker" used to be the gauge pixel itself (UI, not
                // a player) — the rush distance was gauge-to-keeper, not
                // attacker-to-keeper. Use the nearest real tracked
                // opponent to the ball; if no real opponent is tracked
                // this frame, there is no rush at all (see the
                // bestOppDist guard below) — the gauge pixel is never
                // the rush target.
                var attackerX = detectedX.toFloat()
                var attackerY = detectedY.toFloat()
                var bestOppDist = Float.MAX_VALUE
                if (sceneNow != null) {
                    for (p in sceneNow.trackedPlayers) {
                        if (p.isUserTeam || p.isGoalkeeper) continue
                        if (p.lastSeenFrame != sceneNow.frameNumber) continue
                        val d = kotlin.math.hypot(p.x - sceneNow.trackedBallX, p.y - sceneNow.trackedBallY)
                        if (d < bestOppDist) { bestOppDist = d; attackerX = p.x; attackerY = p.y }
                    }
                }
                // DEDUP-GAUGE (lag fix, 2026-11-23): no real opponent
                // was tracked this frame, so there is no rush. The gauge
                // pixel (UI, not a player) must never be the rush target —
                // the old fallback fired the rush from a UI pixel and
                // auto-swiped the pressure button (ghost swipe). Skip the
                // defensive layer entirely instead of falling back to it.
                // return@run exits only this run block (its result is not
                // read); the save evaluation below still runs.
                if (bestOppDist == Float.MAX_VALUE) return@run false
                processGoalkeeperDefensiveLayer(
                    ballX = sceneNow.trackedBallX,
                    ballY = sceneNow.trackedBallY,
                    gkX = sceneNow.goalkeeperX,
                    gkY = sceneNow.goalkeeperY,
                    nearestAttackerX = attackerX,
                    nearestAttackerY = attackerY,
                    pressureButtonX = width * pressureSlot.first,
                    pressureButtonY = height * pressureSlot.second,
                    joystickX = width * com.assistant.ControlMappingTrainer.joystickCenterX(),
                    joystickY = height * com.assistant.ControlMappingTrainer.joystickCenterY(),
                    screenWidth = width.toFloat(),
                    screenHeight = height.toFloat(),
                    // Aggressive mode commits the keeper earlier: the danger-zone
                    // gate moves up the pitch instead of being a fixed 0.7.
                    // Item 12 (A2): renamed — this was never an attacker
                    // check, it is a ball-Y danger-zone check.
                    isBallInDangerZone = (sceneNow.trackedBallY > height * if (GoalkeeperRuntimeState.aggressiveMode) 0.55f else 0.7f),
                    isGkDetected = hasRealGk
                )
            }
        }

        // Item 12 (A10): only a committed RUSH swallows the save
        // evaluation for this frame — a six-yard REFLEX micro-swipe
        // (or no defensive action at all) must not.
        // Curve fix (item 2, 2026-11-24): the swallow is lifted when
        // the ball is already in flight toward goal (see
        // ballInFlightTowardGoal below) — the save path gets its look
        // on the shot frame instead of one frame late.
        // W (Phase 2): the gauge gate is GONE — `anomalyDetected`
        // no longer guards this block. The fusion trigger inside
        // fires unconditionally every frame; the gauge is one source
        // among three, never the gate. A frame with no shot at all
        // still evaluates (router TRACK, no offer) so the rebound
        // override and the RECOVER path keep running.
        // Curve fix (item 2): a committed pre-shot RUSH used to
        // swallow the save evaluation for the whole frame — including
        // the frame the attacker strikes the ball, when the ball is
        // usually still within 60 px of him so the rush commits
        // again. If the ball is already in flight toward our goal
        // (valid prediction, moving down-frame at >= 2 px/frame —
        // the same speed floor MotionTracker uses for a real
        // displacement), the shot has been struck: run the save
        // evaluation anyway. The rush offer already went out; the
        // save path now gets its look on the same frame instead of
        // one frame late, already rushing.
        val ballInFlightTowardGoal = run {
            val bp = try { com.assistant.BallTrajectoryPredictor.current() } catch (_: Throwable) { null }
            bp != null && bp.valid && bp.velocityY > 0f && bp.speed >= 2f
        }
        if (lastDefensiveAction != DefensiveAction.RUSH || ballInFlightTowardGoal) {
            // SPLENDOR_P10_ZONE_LOG: temporary, remove after live
            // confirmation. ADAPTATION vs the trace sketch: TelemetrySnapshot
            // has NO goalDetected/goalLeftX/goalRightX fields (only ball /
            // keeper telemetry), so the goal comes from SceneTracker
            // (guarded; "n/a" when unavailable) and the ball is re-read
            // from the live scene (the local `t` above is scoped
            // inside the run{} block and is not visible here).
            // LIGHTWEIGHT-2E4: null-guard, same pattern as runPreShotRushIfNeeded
            // :223 — the scene is the only source now the bridge is gone, so
            // with no scene there is no save evaluation this frame (the P10
            // block is the last statement of this function, so ?: return
            // skips nothing else). Without the guard every bare p10Scene
            // member access below is a compile error (nullable receiver).
            val p10Scene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null } ?: return
            // L12 (batch 1): the save path's zone comes from the BALL via
            // the Model-X logic (ThreatZoneEngine.zoneOfBall), not from
            // the scan strip's gauge pixel — the strip only ever yields
            // BOX/GOAL_AREA, so LEFT/RIGHT/CENTER zones and NEAR_POST /
            // FAR_POST directions were unreachable from scan. The ball
            // coords are also passed as the evaluate x/y (same as
            // ThreatPriorityContributor.decisionOf), so heightBand/normX
            // derive from the ball and the TOP band is reachable from the
            // save path. The strip zone stays on the log line as
            // stripZone= for audit.
            val ballZone = ThreatZoneEngine.zoneOfBall(
                p10Scene.trackedBallX,
                p10Scene.trackedBallY,
                p10Scene?.goalLeftX ?: 0f,
                p10Scene?.goalRightX ?: 0f,
                p10Scene?.goalDetected ?: false,
                width.toFloat(),
                height.toFloat()
            )
            // Item 12 (A4): the predicted impact point — normX /
            // heightBand aim at where the ball will cross the line,
            // not where it is now. The prediction is read once here.
            val ballPrediction = com.assistant.BallTrajectoryPredictor.current()
            // Queue item 13: the 1v1 flag for the SAVE-band router RUSH
            // arm — the same PreShotRushEngine test the pre-shot rush
            // uses, so the router only rushes when the attacker still
            // has the ball (a shot already in flight fails the
            // possession check and dives instead).
            val rushAttacker = nearestAttackerToBall(p10Scene.trackedBallX, p10Scene.trackedBallY, p10Scene)
            val rushPred = try { com.assistant.KeeperTrajectoryPredictor.current() } catch (_: Throwable) { null }
            val isOneVsOne = rushAttacker != null && PreShotRushEngine.shouldRush(
                p10Scene.goalkeeperX, p10Scene.goalkeeperY,
                rushPred?.velocityX ?: 0f, rushPred?.velocityY ?: 0f,
                rushAttacker.x, rushAttacker.y, p10Scene.trackedBallX, p10Scene.trackedBallY
            )
            val decision = ThreatPriorityEngine.evaluate(
                detectedThreat,
                ballZone,
                p10Scene.trackedBallX.toInt(),
                p10Scene.trackedBallY.toInt(),
                width,
                height,
                // Q68-86 (batch 5b — D15): live ball trajectory speed so
                // LONG_BALL is trajectory-gated, not a catch-all.
                ballPrediction.speed,
                ballPrediction.predictedX,
                ballPrediction.predictedY,
                ballPrediction.valid,
                isOneVsOne
            )

            GoalkeeperDecisionRegistry.latestDecision = decision

            // W (Phase 2): the fusion trigger — unconditional, every
            // frame. The mouth comes from the live assembled frame
            // (GoalMouthGeometry.resolve: detected box, else calibrated
            // posts, else invalid); when no frame has been assembled
            // yet, the scene's goal box feeds fromBox() (FRAME or
            // UNAVAILABLE only — no calibration fallback on that path;
            // fail open). Orientation is the live attack direction,
            // same fallback shape. Trajectory is the pure evaluate()
            // on the live prediction + the resolved mouth (not
            // evaluateFrame — the mouth is already resolved here).
            // Any fault anywhere in this block -> TRACK (no offer, no
            // crash): the old behaviour for a frame with no anomaly.
            var fused = DetectionFusionEngine.FusedShotHypothesis.NO_SHOT
            // Phase 3 REVIVE-DIVE: the mouth must survive the fusion
            // try block to the evaluate call below (same shape as `fused`
            // above) — on any fault it stays the invalid UNAVAILABLE
            // mouth, and the dive trigger fails open to REACH.
            var mouth = GoalMouthGeometry.GoalMouth(valid = false, source = GoalMouthGeometry.GoalMouthSource.UNAVAILABLE)
            val saveDecision: DetectionConfidenceEngine.SaveDecision = try {
                val liveFrame = try { com.assistant.FrameAssembler.current() } catch (_: Throwable) { null }
                mouth = if (liveFrame != null) {
                    GoalMouthGeometry.resolve(liveFrame, width.toFloat(), height.toFloat())
                } else {
                    GoalMouthGeometry.fromBox(
                        p10Scene?.goalDetected ?: false,
                        p10Scene?.goalLeftX ?: 0f, p10Scene?.goalRightX ?: 0f,
                        p10Scene?.goalTopY ?: 0f, p10Scene?.goalBottomY ?: 0f,
                        width.toFloat(), height.toFloat()
                    )
                }
                val orientation = if (liveFrame != null) {
                    GoalOrientationResolver.resolveFromFrame(liveFrame)
                } else {
                    GoalOrientationResolver.resolveFromLatest(
                        com.assistant.AttackAxisModel.directionIfConfident()
                    )
                }
                val trajectory = ShotTrajectoryDetector.evaluate(
                    com.assistant.BallTrajectoryPredictor.current(),
                    mouth, width.toFloat(), height.toFloat()
                )
                val gaugeForFusion = if (gaugeHit.found) gaugeHit else null
                fused = DetectionFusionEngine.fuse(
                    trajectory, gaugeForFusion, liveFrame?.let { ShotIntentProxy.evaluate(com.assistant.BallTrajectoryPredictor.current(), it, mouth) }, mouth, orientation
                )
                DetectionConfidenceEngine.record(fused)
                // Learning loop (classifier KDoc: learn() takes ONLY a
                // confirmed gauge pixel — a shot the fusion layer
                // confirmed as a real gauge hit). Without this call the
                // model never learns and the gauge can never reach the
                // 0.7 fusion bar (13 confirmed hits); the per-call
                // bounds (LEARN_GATE, drift caps) are the protection.
                if (DetectionFusionEngine.ShotSource.GAUGE in fused.sources) {
                    try {
                        val learnIndex = (gaugeHit.y * rowStride) + (gaugeHit.x * 4)
                        if (learnIndex + 2 < buffer.capacity()) {
                            AdaptiveGaugeClassifier.learn(
                                buffer.get(learnIndex).toInt() and 0xFF,
                                buffer.get(learnIndex + 1).toInt() and 0xFF,
                                buffer.get(learnIndex + 2).toInt() and 0xFF
                            )
                        }
                    } catch (_: Throwable) { }
                }
                DetectionConfidenceEngine.decide(fused, decision.priority)
            } catch (_: Throwable) {
                DetectionConfidenceEngine.SaveDecision.TRACK
            }

            val p10GoalDet = p10Scene?.goalDetected ?: false
            val p10GoalCx = if (p10Scene != null && p10Scene.goalDetected) ((p10Scene.goalLeftX + p10Scene.goalRightX) * 0.5f).toString() else "n/a"
            // AI keeper fix (2026-11-24, item 8): the keeper-side
            // goal-bound verdict on this frame — the promote in
            // evaluateOpponentShotTrajectory runs the same test on
            // the same inputs, so this line tells the next live
            // test whether a missed save was a late line (H1), a
            // late prediction (H3), or a promote that never fired.
            val keeperGoalBoundScan = GoalBoundBallEngine.goalBoundToLine(
                ballPrediction.currentX, ballPrediction.currentY,
                ballPrediction.velocityX, ballPrediction.velocityY, ballPrediction.valid,
                p10Scene?.goalLeftX ?: 0f, p10Scene?.goalRightX ?: 0f,
                p10Scene?.goalDetected ?: false,
                p10Scene?.goalBottomY ?: 0f,
                width.toFloat(), height.toFloat(),
                ballPrediction.accelerationX, ballPrediction.accelerationY
            )
            com.assistant.diagnostic.RuntimeLogger.log(
                "GK_ZONE_SCAN threat=" + detectedThreat + "(AdaptiveGaugeClassifier)" +
                    " zone=" + decision.zone + " dir=" + decision.direction + "(ShotDirectionEngine)" +
                    " pri=" + decision.priority + "(ThreatPriorityEngine)" + " band=" + decision.heightBand + " normX=" + decision.normX +
                    " px=(" + detectedX + "," + detectedY + ") stripZone=" + detectedZone + " cap=" + width + "x" + height +
                    " ball=(" + p10Scene.trackedBallX + "," + p10Scene.trackedBallY + ")" +
                    " goalDet=" + p10GoalDet + " goalCX=" + p10GoalCx +
                    " fused=" + fused.isShot + ":" + fused.confidence + " src=" + fused.sources + " save=" + saveDecision +
                    " goalBound=" + keeperGoalBoundScan.goalBound + " predY=" + ballPrediction.predictedY +
                    " lineY=" + keeperGoalBoundScan.goalLineY + " lineX=" + keeperGoalBoundScan.predictedXAtLine +
                    " ttlFrames=" + keeperGoalBoundScan.timeToLineFrames +
                    " ax=" + ballPrediction.accelerationX + " ay=" + ballPrediction.accelerationY +
                    " mouth=" + mouth.source +
                    (if (keeperGoalBoundScan.goalBound) "" else " block=" + keeperGoalBoundScan.blockReason),
                "GOALKEEPER")

            // Phase 3 REVIVE-DIVE: keeper position is the real tracked
            // keeper from this frame's live scene (p10Scene, same source
            // the pre-shot rush uses) — never a fabricated point.
            evaluateOpponentShotTrajectory(
                decision, saveDecision, fused, mouth,
                p10Scene.goalkeeperX, p10Scene.goalkeeperY
            )
        }
    }

    @Volatile private var lastShotEvaluationTimestamp = 0L
    @Volatile private var lastSaveTimestamp = 0L // Tracks the exact millisecond of the last successful save/parry for rebound logic

    // Item 12 (B5): whether the current recovery was entered from a
    // save (ends on the rebound window) or a rush (ends on its own
    // deadline — a rush has no save timestamp, so the old window check
    // finished a rush recovery at the very next evaluation).
    @Volatile private var recoveryFromSave = false
    @Volatile private var rushRecoveryUntilMs = 0L

    // No64-D27: save-offer stroke duration — 15 ms, the floor the loop
    // enforces for SMART_ASSIST requests (was 8L, below that floor).
    private const val SAVE_OFFER_DURATION_MS = 15L

    // Phase 3 REVIVE-DIVE: the MID mouth split — a fused impact in the
    // LOWER half of the goal mouth dives (end 0.38h, keeper to ground),
    // the UPPER half keeps the reach (end 0.55h, standing save).
    // impactFrac 0 = crossbar, 1 = goal line. 0.5 is the geometric
    // midpoint of the mouth itself — TUNABLE, not a proven tactical
    // boundary; phone logs (GK_DIVE impactFrac) validate or move it.
    private const val DIVE_MID_SPLIT_FRACTION = 0.5f

    // No65-D14: the dive-family set is hoisted — it used to be built with
    // setOf(...) inside `if (accepted)` on EVERY accepted save (a fresh
    // HashSet per save on the hot path, against this file's
    // zero-allocation claim). Membership is unchanged.
    // Item 12 (B4): REBOUND_SAVE is OUT of this set — it used to re-arm
    // its own rebound window (lastSaveTimestamp) and re-enter recovery
    // on every accept, so the window never expired while second balls
    // kept coming. A rebound save is the END of a rebound, not a new
    // save: it sets neither the timestamp nor recovery.
    private val DIVE_FAMILY_ACTIONS = setOf(
        GoalkeeperAction.DIVE_LEFT,
        GoalkeeperAction.DIVE_RIGHT,
        GoalkeeperAction.DIVE_BOTTOM_LEFT,
        GoalkeeperAction.DIVE_BOTTOM_RIGHT,
        GoalkeeperAction.BLOCK_LEFT,
        GoalkeeperAction.BLOCK_RIGHT,
        GoalkeeperAction.JUMP_TOP_CENTER,
        GoalkeeperAction.JUMP_TOP_LEFT,
        GoalkeeperAction.JUMP_TOP_RIGHT,
        GoalkeeperAction.REACH_LEFT_CENTER,
        GoalkeeperAction.REACH_RIGHT_CENTER,
        GoalkeeperAction.CATCH_CENTER,
        GoalkeeperAction.REFLEX_CENTER,
        GoalkeeperAction.PARRY_BOTTOM_CENTER
    )

    // No64-D22: per-episode tracker for the recovery counter. The
    // recovery count increments only when the recovery target changes.
    // (The router keeps its own lastRoutedAction. No66-D9: the
    // PUNCH/CLAIM interception classification that used to live here
    // is removed — it double-counted the router's episode increments
    // into the same counter; the router is now the single writer of
    // interceptions.)
    @Volatile private var lastRecoveryTarget: RecoveryTarget? = null

    // Phase 3 REVIVE-DIVE: the 8-condition dive trigger. Returns
    // DIVE_LEFT/DIVE_RIGHT when every condition holds, else the input
    // action unchanged. Fail open by construction — any false condition
    // or any fault returns the input action; the trigger never
    // produces TRACK and never suppresses a save. No travel number is
    // baked in here: `reachable` comes from GoalMouthGeometry's
    // diveReachPx (gesture travel, coarse filter only — live dive
    // travel is asymmetric per side and neither side equals it).
    private fun divePromotionFor(
        action: GoalkeeperAction,
        decision: ThreatDecision,
        saveDecision: DetectionConfidenceEngine.SaveDecision,
        fused: DetectionFusionEngine.FusedShotHypothesis,
        mouth: GoalMouthGeometry.GoalMouth,
        keeperX: Float,
        keeperY: Float,
        width: Float,
        height: Float,
        // Curve fix (item 1c): the curved impact X at the same
        // 6-frame horizon as fused.impact (null = no bend measured
        // — the fused point is used unchanged).
        curvedImpactX: Float? = null
    ): GoalkeeperAction {
        try {
            // (1) SAVE — the confidence arbiter has decided this fused shot saves.
            if (saveDecision != DetectionConfidenceEngine.SaveDecision.SAVE) return action
            // (2) MID — evaluated-point ny in [0.40, 0.90). TOP/BOTTOM keep their arms.
            if (decision.heightBand != HeightBand.MID) return action
            // (3) MID side REACH — the router already chose a side save.
            if (action != GoalkeeperAction.REACH_LEFT_CENTER &&
                action != GoalkeeperAction.REACH_RIGHT_CENTER) return action
            // (4) FRAME mouth — height is needed for the Y split (geometry contract).
            if (!mouth.valid || mouth.source != GoalMouthGeometry.GoalMouthSource.FRAME) return action
            // (5) Positional fused shot inside the mouth — INTENT-only fused
            // shots carry impact (0f, 0f), "save, no aim point", and never dive.
            val positional = DetectionFusionEngine.ShotSource.TRAJECTORY in fused.sources ||
                DetectionFusionEngine.ShotSource.GAUGE in fused.sources
            if (!fused.isShot || !positional) return action
            // Curve fix (item 1c): the impact point tested here is
            // the fused LINEAR 6-frame point. A curling ball's true
            // 6-frame point is further toward the far post — test
            // the curved X (passed in, null = no bend measured)
            // so the dive is not refused / mis-aimed on a bend.
            // impactY stays the fused one: the bend is lateral.
            val impactX = curvedImpactX ?: fused.impactX
            if (!mouth.isInsideMouth(impactX, fused.impactY)) return action
            // (6) G7 reach gate — the dive target must exist, be valid, and
            // be within gesture dive reach of the real tracked keeper.
            val target = mouth.diveTargetFor(
                impactX, fused.impactY, keeperX, keeperY, width, height
            ) ?: return action
            if (!target.valid || !target.reachable) return action
            // (7) Goal-relative side must match the router's side (the
            // router's normX 0.33/0.66 split is a rough full-frame test;
            // the mouth split at goalCenterX is the goal-relative one).
            val diveAction = when {
                action == GoalkeeperAction.REACH_LEFT_CENTER && target.side == GoalMouthGeometry.DiveSide.LEFT ->
                    GoalkeeperAction.DIVE_LEFT
                action == GoalkeeperAction.REACH_RIGHT_CENTER && target.side == GoalMouthGeometry.DiveSide.RIGHT ->
                    GoalkeeperAction.DIVE_RIGHT
                else -> return action
            }
            // (8) Lower half of the mouth — the dive (end 0.38h) is the
            // lower save, the reach (end 0.55h) the standing higher one.
            // impactFrac 0 = crossbar, 1 = goal line (bounded [0, 1] by
            // the isInsideMouth check at (5) above).
            val impactFrac = (fused.impactY - mouth.goalTopY) / mouth.goalHeightPx
            if (!impactFrac.isFinite() || impactFrac < DIVE_MID_SPLIT_FRACTION) return action
            com.assistant.diagnostic.RuntimeLogger.log(
                "GK_DIVE promote=" + action + "->" + diveAction +
                    " impactFrac=" + impactFrac +
                    " distancePx=" + target.distancePx +
                    " reachable=" + target.reachable +
                    " side=" + target.side,
                "GOALKEEPER")
            return diveAction
        } catch (_: Throwable) {
            return action
        }
    }

    private fun evaluateOpponentShotTrajectory(
        decision: ThreatDecision,
        saveDecision: DetectionConfidenceEngine.SaveDecision,
        fused: DetectionFusionEngine.FusedShotHypothesis,
        mouth: GoalMouthGeometry.GoalMouth,
        keeperX: Float,
        keeperY: Float
    ) {
        val now = System.currentTimeMillis()
        if (now - lastShotEvaluationTimestamp < 8L) return // 8 ms minimum inter-call gap (~0.16 of a 50 ms processed frame at 20 fps; binds only on same-frame re-entry, not a display cadence)
        lastShotEvaluationTimestamp = now

        // Reaction speed control: a higher reaction value keeps the keeper
        // in rebound mode for a shorter window, so it re-commits to a fresh
        // read sooner. Previously this control was read by nothing.
        // (Hoisted here from below so the No64-D16 window-end check can
        // use the same value as the rebound override.)
        val reboundWindowMs =
            (500L - (GoalkeeperRuntimeState.reactions.coerceIn(0, 100) * 2.5f)).toLong()

        // No64-D16: the rebound window ends recovery — finish it before
        // the next decision is evaluated, so RECOVERY spans the window.
        // Item 12 (B5): a rush recovery has no save timestamp — the old
        // check finished it at the very next evaluation (stale
        // lastSaveTimestamp). Save recoveries still end on the rebound
        // window; rush recoveries end on their own deadline.
        if (RecoveryPositionEngine.recovering()) {
            if (recoveryFromSave &&
                System.currentTimeMillis() - lastSaveTimestamp >= reboundWindowMs
            ) {
                RecoveryPositionEngine.finishRecovery()
            } else if (!recoveryFromSave &&
                System.currentTimeMillis() >= rushRecoveryUntilMs
            ) {
                RecoveryPositionEngine.finishRecovery()
            }
        }

        // Item 12 (A8): the SAVE transition used to sit here, at the top
        // of EVERY evaluation — even when the action ended up TRACK
        // (nothing), so the state read SAVE between evaluations while
        // the keeper did nothing. The transition now follows the action
        // and lives below, after finalAction is known.

        GoalkeeperMetricsRegistry.triggerCount.incrementAndGet()

        com.assistant.diagnostic.RuntimeMetricsRegistry.goalkeeperTriggers.incrementAndGet()

        try {

            // Absolute Hardware Limit Vectors for Redmi 15C class
            val screenWidthBase = capturedWidth
            val screenHeightBase = capturedHeight


                val recoveryTarget = RecoveryPredictionEngine.predict(decision)

                // No64-D17: the write goes through recordTarget() now that
                // lastTarget is private.
                RecoveryAuthorityRegistry.recordTarget(recoveryTarget)

                when (recoveryTarget) {
                    RecoveryTarget.CENTER -> {
                        RecoveryAuthorityRegistry.centerRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.LEFT -> {
                        RecoveryAuthorityRegistry.leftRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.RIGHT -> {
                        RecoveryAuthorityRegistry.rightRecoveries.incrementAndGet()
                    }
                    RecoveryTarget.GOAL_AREA -> {
                        RecoveryAuthorityRegistry.goalAreaRecoveries.incrementAndGet()
                    }
                }

                // No64-D33: name the recovery engine and its output in the
                // log, so a live session proves RecoveryPredictionEngine is
                // active. (No64-D40: the target value itself still steers
                // no gesture — it is observable here and in the snapshot,
                // but there is no designed recovery-position gesture yet.)
                com.assistant.diagnostic.RuntimeLogger.log(
                    "GK_RECOVERY target=" + recoveryTarget + "(RecoveryPredictionEngine)",
                    "GOALKEEPER")

                val action = GoalkeeperActionRouter.route(decision)

                // Item 12 (F1): goal-bound promote — the second
                // qualification path. A ball predicted to cross the goal
                // line inside the posts is a save whatever the gauge
                // priority says; a TRACK/CATCH under that prediction
                // becomes the dive the router itself would choose at the
                // SAVE line (re-route the decision at priority 100, so
                // the router's own matrix picks the dive — direction and
                // heightBand preserved, no invented action).
                val ballPred = com.assistant.BallTrajectoryPredictor.current()
                val goalScene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null }
                // AI keeper fix (2026-11-24, H1+H2): the promote used
                // to test the fixed 6-frame prediction against the
                // FRAME BOTTOM as the goal line, so goalBound flipped
                // true only 0-4 frames before the ball left the frame
                // — no time to dive. Now the ball is extrapolated to
                // the REAL goal line (detected goal box bottom, else
                // the frame bottom) with a 12-frame warning horizon
                // (~600 ms at the 20 fps processed rate).
                val keeperGoalBoundResult = GoalBoundBallEngine.goalBoundToLine(
                    ballPred.currentX, ballPred.currentY,
                    ballPred.velocityX, ballPred.velocityY, ballPred.valid,
                    goalScene?.goalLeftX ?: 0f, goalScene?.goalRightX ?: 0f,
                    goalScene?.goalDetected ?: false,
                    goalScene?.goalBottomY ?: 0f,
                    screenWidthBase, screenHeightBase,
                    ballPred.accelerationX, ballPred.accelerationY
                )
                val goalBound = keeperGoalBoundResult.goalBound
                // Curve fix (item 3a, 2026-11-29): the item-2
                // in-flight test, recomputed from the prediction
                // already in scope — the shot has been struck
                // when the prediction is valid, moving
                // down-frame, at >= 2 px/frame (the same speed
                // floor MotionTracker uses for a real
                // displacement).
                val ballInFlightTowardGoal = ballPred.valid && ballPred.velocityY > 0f && ballPred.speed >= 2f
                val promotedAction =
                    if (goalBound && (action == GoalkeeperAction.TRACK || action == GoalkeeperAction.CATCH_CENTER)) {
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    } else if (goalBound && action == GoalkeeperAction.RUSH_OUT &&
                        !decision.isOneVsOne && decision.direction == ShotDirection.LONG_BALL) {
                        // No-signal save (2026-11-24): the router's
                        // INTERCEPT arm rushes the keeper at an
                        // in-flight long ball (direction alone, no
                        // opponent/possession check) — 644 such
                        // RUSH_OUTs in the morning logs. A goal-bound
                        // one is a shot, not an interception: re-route
                        // it at priority 100, where the router's own
                        // matrix picks the dive instead (SAVE band,
                        // matrix above the INTERCEPT arm). Genuine 1v1
                        // rushes (isOneVsOne) are excluded, as are
                        // CROSS-direction rushes.
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    } else if (goalBound && action == GoalkeeperAction.RUSH_OUT &&
                        decision.isOneVsOne && decision.direction == ShotDirection.CENTER &&
                        decision.zone == ThreatZone.GOAL_AREA && ballInFlightTowardGoal) {
                        // Curve fix (item 3a, 2026-11-29): the in-box
                        // 1v1 CENTER shot. For 2-4 frames after the
                        // strike the ball is still within 60 px of the
                        // attacker (PreShotRushEngine possession rule),
                        // so isOneVsOne is stale-true and the router's
                        // SAVE-band arm keeps routing RUSH_OUT — while
                        // the ball is already in flight toward goal
                        // (the item-2 test, recomputed above). It is a
                        // shot, not a 1v1 to rush. Re-route it at
                        // priority 100 with the stale flag cleared on
                        // the copy only: with the flag set, the
                        // SAVE-band arm would return RUSH_OUT again on
                        // the re-route (it sits above the matrix), so
                        // the re-route would be a no-op. The decision
                        // itself is untouched, so the log line and the
                        // state machine still see the true 1v1 flag.
                        // Genuine pre-shot 1v1s (ball not in flight)
                        // still rush as before.
                        GoalkeeperActionRouter.route(decision.copy(priority = 100, isOneVsOne = false))
                    } else {
                        action
                    }

                // AI keeper fix (2026-11-24, item 8): log every
                // actual promote re-route — without this the next
                // live test cannot tell whether the promote fired.
                if (promotedAction != action) {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "GK_PROMOTE action=" + action + "->" + promotedAction +
                            " goalBound=" + goalBound +
                            " lineY=" + keeperGoalBoundResult.goalLineY +
                            " lineX=" + keeperGoalBoundResult.predictedXAtLine +
                            " ttlFrames=" + keeperGoalBoundResult.timeToLineFrames,
                        "GOALKEEPER")
                }

                // No-signal save (2026-11-24): the effective save
                // verdict. The goal-bound promote above re-routes a
                // TRACK/CATCH_CENTER/RUSH_OUT at priority 100, but the
                // confidence gate below reads saveDecision — computed
                // by DetectionConfidenceEngine from the UN-promoted
                // priority — so a promoted dive is vetoed back to
                // TRACK whenever the gauge priority says TRACK (a lone
                // 0.7 trajectory-only shot at priority 75-99). A
                // promoted dive-family action IS the save verdict:
                // when the promote actually re-routed (goal-bound,
                // and the action was one of the three the promote
                // handles), the effective verdict is SAVE; otherwise
                // the caller's verdict stands untouched.
                val effectiveSaveDecision =
                    if (goalBound && promotedAction in DIVE_FAMILY_ACTIONS &&
                        (action == GoalkeeperAction.TRACK || action == GoalkeeperAction.CATCH_CENTER || action == GoalkeeperAction.RUSH_OUT)
                    ) {
                        DetectionConfidenceEngine.SaveDecision.SAVE
                    } else {
                        saveDecision
                    }

                // Phase 3 REVIVE-DIVE: the dive promotion sits between
                // the goal-bound promote above and the confidence gate
                // below. It reads the EFFECTIVE verdict, not the
                // caller's: a promoted dive carries its own SAVE
                // (see the no-signal note above), so condition (1)
                // of the trigger passes for it. A promoted DIVE
                // flows on through the re-aim block, the state
                // machine (DIVE is already in DIVE_FAMILY_ACTIONS)
                // and the rebound override, unchanged from any
                // other dive-family save.
                // Curve fix (item 1c): the curved 6-frame impact X
                // for the dive promotion — same horizon as the fused
                // impact point (MotionTracker LOOK_AHEAD_FRAMES = 6).
                // Fail-open: no valid prediction -> null -> the
                // fused point is used unchanged.
                val curvedImpactX = if (ballPred.valid) {
                    GoalBoundBallEngine.curvedXAt(
                        ballPred.currentX, ballPred.velocityX, ballPred.accelerationX, 6f
                    )
                } else null
                val diveAction = divePromotionFor(
                    promotedAction, decision, effectiveSaveDecision, fused, mouth,
                    keeperX, keeperY, screenWidthBase, screenHeightBase,
                    curvedImpactX
                )

                // W (Phase 2): DetectionConfidenceEngine is the SAVE
                // arbiter — it replaces ShotAnticipationEngine's fixed
                // priority >= 100 bar for fused shots (G2/QF-8). Two
                // directions, both through the router's own matrix (no
                // invented action):
                //  - saveDecision != SAVE suppresses ONLY the shot-save
                //    actions (DIVE_FAMILY_ACTIONS: dives, blocks, jumps,
                //    reaches, catch/reflex/parry). Cross interceptions
                //    (PUNCH/CLAIM/AERIAL) and the SAVE-band 1v1 RUSH_OUT
                //    are not shot saves and are NOT suppressed; the
                //    rebound override and the RECOVER path below still
                //    apply to a suppressed TRACK, exactly as before.
                //  - saveDecision == SAVE with a router TRACK re-routes
                //    the decision at priority 100 — the same idiom as
                //    the goal-bound promote above — so the matrix picks
                //    the dive for a corroborated 75-99 shot instead of
                //    standing still (this is the G2 kill).
                val confidenceAction = when {
                    effectiveSaveDecision == DetectionConfidenceEngine.SaveDecision.SAVE &&
                        diveAction == GoalkeeperAction.TRACK ->
                        GoalkeeperActionRouter.route(decision.copy(priority = 100))
                    effectiveSaveDecision != DetectionConfidenceEngine.SaveDecision.SAVE &&
                        diveAction in DIVE_FAMILY_ACTIONS ->
                        GoalkeeperAction.TRACK
                    else -> diveAction
                }

                // Item 12 (A9): RECOVER is now produced — on a quiet
                // (TRACK) frame while recovering, the recovery vector
                // (RecoveryVectorEngine, goal-line point for the predicted
                // target) is offered instead of skipping. It never
                // competes with a live save: only when the confidence-
                // gated action says TRACK, and the rebound override below
                // still wins.
                // The No64-D16 finish-on-TRACK that used to sit here is
                // removed: TRACK-while-recovering is now the RECOVER
                // offer, and recovery ends on the window check at the
                // top of the next evaluation instead.
                val recoveryVector: FloatArray? =
                    if (confidenceAction == GoalkeeperAction.TRACK && RecoveryPositionEngine.recovering()) {
                        val joyX = screenWidthBase * com.assistant.ControlMappingTrainer.joystickCenterX()
                        val joyY = screenHeightBase * com.assistant.ControlMappingTrainer.joystickCenterY()
                        RecoveryVectorEngine.vectorForTarget(
                            recoveryTarget,
                            goalScene?.goalLeftX ?: 0f, goalScene?.goalRightX ?: 0f,
                            screenWidthBase, screenHeightBase, joyX, joyY
                        )
                    } else {
                        null
                    }

                // BEAST MODE REBOUND OVERRIDE: If a save was made <500ms ago, force REBOUND_SAVE to prevent lying down
                val finalAction =
                    if (GoalkeeperRuntimeState.enabled && System.currentTimeMillis() - lastSaveTimestamp < reboundWindowMs) {
                        GoalkeeperAction.REBOUND_SAVE
                    } else if (recoveryVector != null) {
                        GoalkeeperAction.RECOVER
                    } else {
                        confidenceAction
                    }

                // Item 12 (A8): the state follows the action (see the
                // note at the top of this function) — SAVE only for a
                // save, PANIC for a panic block, CROSS for a cross
                // claim/punch, RECOVERY for the recovery walk, THREAT
                // for a rush, TRACKING for everything else.
                when {
                    finalAction == GoalkeeperAction.BLOCK_LEFT || finalAction == GoalkeeperAction.BLOCK_RIGHT ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.PANIC)
                    finalAction in DIVE_FAMILY_ACTIONS || finalAction == GoalkeeperAction.REBOUND_SAVE ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.SAVE)
                    finalAction == GoalkeeperAction.PUNCH_CROSS || finalAction == GoalkeeperAction.CLAIM_CROSS ||
                        finalAction == GoalkeeperAction.AERIAL_CLAIM ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.CROSS)
                    finalAction == GoalkeeperAction.RECOVER ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.RECOVERY)
                    finalAction == GoalkeeperAction.RUSH_OUT ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.THREAT)
                    else ->
                        GoalkeeperStateMachine.transition(GoalkeeperState.TRACKING)
                }

                // No64-D39: TRACK is "do nothing" — offering its zero-length
                // HoldPosition swipe wastes a bus slot, can occupy the
                // (source, phase) reservation, and counts as a save attempt.
                // Skip the offer entirely. (The rebound override above
                // already turns a TRACK inside the window into REBOUND_SAVE,
                // so this only skips genuine do-nothing frames.)
                // No65-D16: the vector is computed only when an offer will
                // be made — it used to be computed for TRACK too and then
                // thrown away (a fresh FloatArray per TRACK frame, the
                // common idle case, for a zero vector nothing reads).
                val accepted = if (finalAction == GoalkeeperAction.TRACK) {
                    false
                } else {
                    // Item 12 (A9): RECOVER carries its own vector
                    // (RecoveryVectorEngine) — vectorFor(RECOVER) is a
                    // zero-length hold, so it is not used here.
                    val vector = if (finalAction == GoalkeeperAction.RECOVER) {
                        recoveryVector ?: GoalkeeperExecutionEngine.vectorFor(
                            finalAction,
                            screenWidthBase,
                            screenHeightBase
                        )
                    } else {
                        GoalkeeperExecutionEngine.vectorFor(
                            finalAction,
                            screenWidthBase,
                            screenHeightBase
                        )
                    }

                    // Positioning control: how far off the goal line the keeper stands.
                    // 50 is neutral; above pushes the keeper up the pitch, below drops
                    // it back. Bounded to +/-8% of screen height.
                    // Item 12 (A9): the RECOVER vector is already exact
                    // (goal-line point) — the positioning bias must not
                    // push it off the line.
                    val positioningBias =
                        if (finalAction == GoalkeeperAction.RECOVER) 0f
                        else ((GoalkeeperRuntimeState.positioning.coerceIn(0, 100) - 50) / 50f) *
                            (screenHeightBase * 0.08f)

                    // Hyper-velocity interceptor swipe paths with integrated Server/Noise offsets
                    executionCoordinates[0] = vector[0]
                    // No64-D13: RushOutActionEngine clamps its startY, but this
                    // positioningBias (±8% of screen height, unclamped) used to
                    // push the coordinates off-screen afterwards. Clamp the sum.
                    executionCoordinates[1] = (vector[1] + positioningBias).coerceIn(0f, screenHeightBase)
                    executionCoordinates[2] = vector[2]
                    executionCoordinates[3] = (vector[3] + positioningBias).coerceIn(0f, screenHeightBase)

                    // Queue item 13 (dive-end coverage): a dive's end is a
                    // fixed screen point, so a laterally moving shot was
                    // dived at where the fixed end sits, not where the ball
                    // will cross the line. When the ball is predicted
                    // goal-bound with a valid prediction, re-aim the dive
                    // end X at the predicted crossing, clamped to the goal
                    // span (0.32–0.68w fallback when the scene has no
                    // posts). End Y keeps the dive's height band. The
                    // reach-refusal gate is NOT built here: no dive-reach
                    // constant exists in the repo — it needs a measured
                    // dive-travel distance or Ed's number (queued).
                    if (finalAction == GoalkeeperAction.DIVE_LEFT ||
                        finalAction == GoalkeeperAction.DIVE_RIGHT ||
                        finalAction == GoalkeeperAction.DIVE_BOTTOM_LEFT ||
                        finalAction == GoalkeeperAction.DIVE_BOTTOM_RIGHT
                    ) {
                        if (goalBound && ballPred.valid) {
                            val spanLeft =
                                if (goalScene?.goalDetected == true) goalScene.goalLeftX
                                else screenWidthBase * GoalBoundBallEngine.GOAL_AREA_LEFT_FRACTION
                            val spanRight =
                                if (goalScene?.goalDetected == true) goalScene.goalRightX
                                else screenWidthBase * GoalBoundBallEngine.GOAL_AREA_RIGHT_FRACTION
                            // Curve fix (item 1b): the crossing is the
                            // CURVED one (goalBoundToLine's quadratic
                            // lineX), not the linear 6-frame point — a
                            // curling ball's true crossing is further
                            // toward the far post.
                            executionCoordinates[2] =
                                keeperGoalBoundResult.predictedXAtLine.coerceIn(spanLeft, spanRight)
                        }
                    }

                    ContributionRegistry.offer(
                        ExecutionRequest(
                            source = ExecutionSource.GOALKEEPER,
                            phase = finalAction.ordinal,
                            // No64-D32: carry the PRODUCING action engine's
                            // name to the dispatch log (no59 ITEM 1), not the
                            // offerer's — so the dispatch line reads
                            // engine=<ActionEngineName> instead of
                            // engine=OmnipotentGoalkeeperEngine action=?.
                            engine = GoalkeeperExecutionEngine.engineNameFor(finalAction),
                            startX = executionCoordinates[0],
                            startY = executionCoordinates[1],
                            endX = executionCoordinates[2],
                            endY = executionCoordinates[3],
                            duration = SAVE_OFFER_DURATION_MS
                        )
                    )
                }

                if (accepted) {
                    // No64-D28: this counts bus-accepted OFFERS, not
                    // dispatched gestures — a cooling-dropped offer still
                    // counts here. The snapshot labels it SaveOffers.
                    // There is no dispatch-confirmation signal at this site,
                    // so no confirmed-dispatch count is invented.
                    GoalkeeperMetricsRegistry.saveAttempts.incrementAndGet()
                    // Item 12 (C5): the accept log names keeper
                    // visibility — a save offered while the keeper is
                    // not visible is a blind offer, and the log must
                    // say so instead of counting it silently.
                    val gkScene = try { com.assistant.SceneTracker.current() } catch (_: Throwable) { null }
                    val keeperVisible = gkScene != null && gkScene.goalkeeperX != 0f && gkScene.goalkeeperY != 0f
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "GK_SAVE accepted action=" + finalAction + " keeperVisible=" + keeperVisible,
                        "GOALKEEPER")
                    if (finalAction in DIVE_FAMILY_ACTIONS) {
                        // LOGGAPS: GK_DIVE execution log — the v268 log pass
                        // proved dives ARE accepted (152 GK_SAVE DIVE_*) but
                        // the GK_DIVE marker never fires (the only GK_DIVE
                        // line is the promote log). DIVE_* only: BLOCK/JUMP/
                        // REACH/CATCH/REFLEX/PARRY share this family but are
                        // not dives. Logs the accepted offer, not a
                        // confirmed gesture — no dispatch-confirmation
                        // signal exists at this site (No64-D28).
                        if (finalAction.name.startsWith("DIVE")) {
                            com.assistant.diagnostic.RuntimeLogger.log(
                                "GK_DIVE accepted action=" + finalAction + " keeperVisible=" + keeperVisible,
                                "GOALKEEPER")
                        }
                        lastSaveTimestamp = System.currentTimeMillis()
                        recoveryFromSave = true
                        // No64-D16: an accepted dive-family save enters
                        // recovery — RECOVERY then spans the rebound window
                        // (finished at the top of the next evaluation, or
                        // when the next decision is TRACK). Q65-6 (batch 5b)
                        // fixed the torn-read caveat that used to sit here:
                        // begin/finish + the state transition are now one
                        // atomic step under the shared monitor.
                        RecoveryPositionEngine.beginRecovery()
                    } else if (finalAction == GoalkeeperAction.RUSH_OUT) {
                        // Item 12 (B5): a rush leaves the keeper high up
                        // the pitch — enter recovery so the RECOVER offer
                        // walks him back to the line. No save timestamp:
                        // a rush is not a save and must not arm the
                        // REBOUND_SAVE override. The recovery ends on
                        // rushRecoveryUntilMs (top of this function).
                        recoveryFromSave = false
                        rushRecoveryUntilMs = System.currentTimeMillis() + reboundWindowMs
                        RecoveryPositionEngine.beginRecovery()
                    }
                    // Item 12 (A14): BLOCK is only ever produced by the
                    // router's PANIC arm, so an accepted BLOCK is a panic
                    // save by construction — count it here, at accept,
                    // not at route (the router's increment counted
                    // cooling-dropped BLOCKs too).
                    if (finalAction == GoalkeeperAction.BLOCK_LEFT || finalAction == GoalkeeperAction.BLOCK_RIGHT) {
                        GoalkeeperMetricsRegistry.panicSaves.incrementAndGet()
                    }
                }

                // No66-D9: classify the accepted action for the panic-save
                // counter only. The PUNCH/CLAIM interception arm that used
                // to live here is removed: it wrote interceptions from a
                // second tracker (lastClassifiedAction) while the router
                // writes the same counter from lastRoutedAction, so one
                // PUNCH/CLAIM episode incremented Intercept twice — once
                // per tracker. The router is now the single writer of
                // interceptions (episode-gated, no64-D22); panicSaves is
                // not a feedback counter and stays per-accept, as before.
                if (accepted && finalAction == GoalkeeperAction.REBOUND_SAVE) {
                    if (com.assistant.SmartAssistRepository.panicActive()) {
                        GoalkeeperMetricsRegistry.panicSaves.incrementAndGet()
                    }
                }


            // No64-D22: recoveryCount counts recovery-target EPISODES, not
            // trajectory evaluations — it used to increment on every call.
            if (recoveryTarget != lastRecoveryTarget) {
                lastRecoveryTarget = recoveryTarget
                GoalkeeperMetricsRegistry.recoveryCount.incrementAndGet()
            }
        } finally {
            // No64-D16: do not clobber RECOVERY — the save path's finally
            // used to transition to IDLE unconditionally, which would undo
            // beginRecovery() in the same call. While recovering, the state
            // is restored to RECOVERY after each evaluation (the top of the
            // next evaluation transitions to SAVE, so without this the state
            // would read SAVE between evaluations instead of RECOVERY).
            // Q65-6 (batch 5b): the recovering() read + transition pair
            // runs under the shared GoalkeeperStateMachine monitor, so a
            // concurrent begin/finish cannot land between the read and the
            // transition and clobber the restore.
            synchronized(GoalkeeperStateMachine) {
                if (RecoveryPositionEngine.recovering()) {
                    GoalkeeperStateMachine.transition(GoalkeeperState.RECOVERY)
                } else {
                    GoalkeeperStateMachine.transition(GoalkeeperState.IDLE)
                }
            }
        }
    }
}
