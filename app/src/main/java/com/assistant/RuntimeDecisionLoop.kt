package com.assistant
// F49_PATCH_V1

import android.os.SystemClock
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ContributionRegistry
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.GestureBudgetGate
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.latency.AntiLatencyHub
import com.assistant.latency.EngineAntiLatency
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.EngineExecutionTelemetry
import com.assistant.runtime.GameplayEngineRegistry
import com.assistant.runtime.RuntimeFrame
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

object RuntimeDecisionLoop {

    val antiLatency = EngineAntiLatency(
        engineName = "RuntimeDecisionLoop",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 8f,
        allowDurationStretch = true
    )

    private val actionValues = ActionClass.values()
    private val coolingCache = BooleanArray(actionValues.size)
    private val confFactorCache = FloatArray(actionValues.size) { 1f }

    private const val MAX_OPTICAL_VARIANCE_FOR_ACTION = 0.85f
    private var lastCaptureId = -1L

    // LOGGING-STOP (c): producer-side liveness beat, bypassing RuntimeLogger
    // entirely. The agent thread (this onFrame, once per frame from the
    // vision coroutine) overwrites a tiny beat file with the latest cycle
    // count + timestamp, at most once per second — a direct FileOutputStream
    // write, no logger monitor, no queue. If the field log wedges mid-match
    // but the agent is alive, this file keeps advancing; if it stops, the
    // agent itself stopped. Throttled to 1/s: a write per frame (20/s)
    // would be 20 disk opens a second for the same proof.
    @Volatile
    private var agentBeatFile: java.io.File? = null

    @Volatile
    private var agentBeatResolved = false

    @Volatile
    private var lastAgentBeatMs = 0L
    // FOLLOW-UP (2026-11-29): throttle for the SLOT-DROP diagnostic below.
    private var lastSlotDropLogMs = 0L

    private fun writeAgentBeat() {
        val now = System.currentTimeMillis()
        if (now - lastAgentBeatMs < 5_000L) return
        lastAgentBeatMs = now
        try {
            if (!agentBeatResolved) {
                agentBeatResolved = true
                agentBeatFile = try { com.assistant.storage.SplendorStorageRoot.file("agent-beat.txt") } catch (_: Throwable) { null }
            }
            val file = agentBeatFile ?: return
            java.io.FileOutputStream(file, false).use { fos ->
                fos.write("agent-beat decisions=${decisions.get()} ts=$now\n".toByteArray(Charsets.UTF_8))
            }
        } catch (_: Throwable) {
        }
    }
    // PARKED-LANE WIRING (D11): floor between triggerInstantExecution
    // calls. The trigger runs the whole legacy injectWinningVector (heavy)
    // and routes a direct legacy request, so it must not run every frame.
    private const val PARKED_TRIGGER_MIN_INTERVAL_MS = 250L
    private var lastParkedTriggerMs = 0L
    private val decisions = AtomicLong(0L)
    private val routed = AtomicLong(0L)
    private val idleNoContribution = AtomicLong(0L)
    private val idleNonMatchScreen = AtomicLong(0L)
    private val idleUntrusted = AtomicLong(0L)
    // N3 (f58): idleUntrusted used to merge two different gates (foreground/enabled
    // vs frame.trusted/opticalVariance) into one counter with no log line, so
    // the 2026-11-18 session's 877/947 could not be attributed to either.
    // Keep idleUntrusted as the sum for the existing snapshot/heal readers;
    // the split counters below are the attribution.
    private val idleUntrustedFg = AtomicLong(0L)
    private val idleUntrustedFrame = AtomicLong(0L)
    private val idleUntrustedVariance = AtomicLong(0L)
    // COLLECT_ZERO (f70): the merged idleUntrustedFg hid WHICH fg
    // sub-cause blocked the frame (own UI vs FORCE_OFF vs AUTO-not-game
    // vs disabled), so the 2026-12-06 session's 724 idleFg could not be
    // attributed. Split counters below are the attribution;
    // idleUntrustedFg stays the sum for existing readers.
    private val idleFgOwnUi = AtomicLong(0L)
    private val idleFgForceOff = AtomicLong(0L)
    private val idleFgNotGame = AtomicLong(0L)
    private val idleFgDisabled = AtomicLong(0L)
    // COLLECT_ZERO ramp: tight 4-frame release (~130 ms) so returning to eFootball
    // unlocks swiftly without stalling decisions.
    private const val COLLECT_RAMP_FRAMES = 4
    private const val COLLECT_RAMP_MIN_STARVED_FRAMES = 15L
    @Volatile private var rampFramesRemaining = 0
    @Volatile private var rampFrameIndex = 0
    private val idleFgSinceCollect = AtomicLong(0L)
    @Volatile private var lastFgBlockLogMs = 0L
    // F37-D4/D6: the four loss exits below had no counter, so a DEC/ROUTED
    // gap could not be attributed. chooseNull splits the silent
    // chooseRequest() nulls out of idleNoContribution.
    private val gateBlocked = AtomicLong(0L)
    private val staleFrame = AtomicLong(0L)
    private val settingsExit = AtomicLong(0L)
    private val routeRejected = AtomicLong(0L)
    private val chooseNull = AtomicLong(0L)
    // GHOST-TOUCH (batch G): MOVE/EVADE holds dropped because the user
    // was not touching a control. The hold is counted here, not in
    // routeRejected: the bus never saw it, and the room's "Decision
    // Routed=" must stop climbing while the user is hands-off.
    private val moveHeldNoTouch = AtomicLong(0L)
    // JOYSTICK SLEW LIMITER (output stage) — state. ConAI is a stateless
    // per-frame max, so a winner flip swings the joystick direction
    // instantly. The limiter holds the previous smoothed direction and
    // the possession it was computed under; a possession flip resets it
    // so the stick snaps to the new situation instead of slewing
    // through the flip.
    @Volatile private var slewPrevDirX: Float = 0f
    @Volatile private var slewPrevDirY: Float = 0f
    @Volatile private var slewHasPrev: Boolean = false
    @Volatile private var slewPrevHasBall: Boolean = false
    @Volatile private var slewHasPrevBall: Boolean = false
    // USER-INTENT (UserIntentVision, Tier 2): requests held because
    // the user is holding that slot's control (see the gate below).
    private val intentHeld = AtomicLong(0L)
    // KNOB DIRECTION (JoystickKnobReader): requests held because they
    // oppose the user's held joystick direction (see the gate below).
    private val intentDirectionHeld = AtomicLong(0L)

    @Volatile private var lastAction: String = "none"
    @Volatile private var lastWeight: Float = 0f
    @Volatile private var lastUpdatedMs: Long = 0L
    private val gestureIntentIds = AtomicLong(0L)
    @Volatile private var activeGestureEnvelope: com.assistant.execution.GestureIntentEnvelope? = null
    private val reactiveLastRoutedMs = LongArray(actionValues.size)
    @Volatile internal var foregroundProvider: () -> Boolean = { com.assistant.VisionTrust.isGameForeground() }
    @Volatile internal var elapsedRealtimeProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    private fun reactiveClassCooldownMs(actionClass: ActionClass?): Long = when (actionClass) {
        ActionClass.PASS, ActionClass.THROUGH, ActionClass.CROSS -> 420L
        ActionClass.SHOT -> 550L
        ActionClass.SWITCH -> 400L
        ActionClass.DEFEND -> 110L
        else -> 0L
    }

    private fun mintOrRefreshGestureEnvelope(now: Long): com.assistant.execution.GestureIntentEnvelope {
        val current = activeGestureEnvelope
        val next = if (current == null || current.isExpired(now)) {
            com.assistant.execution.GestureIntentEnvelope(gestureIntentIds.incrementAndGet(), now, now)
        } else current.copy(lastActivityElapsedMs = now)
        activeGestureEnvelope = next
        return next
    }

    @JvmStatic fun invalidateGestureEnvelopeOnManualTouch() { activeGestureEnvelope = null }

    /* Called once per assembled frame by OverlayService's capture loop. */
    @Synchronized fun onFrame(frame: RuntimeFrame): Boolean {
        writeAgentBeat()
        ActionOutcomeVerifier.verify(frame)
        if (com.assistant.execution.UiExecutionGate.blocked()) { gateBlocked.incrementAndGet(); CentralExecutionBus.clearPending(); return false }
        if (frame.frameId <= lastCaptureId) { staleFrame.incrementAndGet(); return false }
        lastCaptureId = frame.frameId
        decisions.incrementAndGet()
        lastUpdatedMs = System.currentTimeMillis()

        // AssistMode.VISUAL_HUD_ONLY: zero synthetic touches (0 ms input lag).
        // The live TacticalHudOverlay renders cues directly from RuntimeFrame.
        if (SmartAssistRepository.assistMode() == AssistMode.VISUAL_HUD_ONLY) {
            idleNoContribution.incrementAndGet()
            lastAction = "idle-visual-hud-only"
            return false
        }

        // Early stale-frame latency cull before running 65 gameplay contributors.
        if (antiLatency.shouldSkipForLatency(frame.capturedAtNanos, isEmergency = frame.panic)) {
            staleFrame.incrementAndGet()
            lastAction = "idle-latency-stale"
            return false
        }

        // COLLECT_ZERO: name the fg sub-cause instead of guessing — the
        // merged idleFg hid whether the block was own UI, FORCE_OFF,
        // AUTO-not-game, or disabled. Zero behaviour change: the gate
        // blocks exactly when the old condition blocked.
        val gameForeground = foregroundProvider()
        val assistEnabled = com.assistant.SmartAssistRepository.enabled()
        if (!gameForeground || !assistEnabled) {
            idleUntrusted.incrementAndGet()
            idleUntrustedFg.incrementAndGet()
            idleFgSinceCollect.incrementAndGet()
            val ownUi = com.assistant.vision.ForegroundGate.ownUiVisible()
            val mode = com.assistant.OverrideStore.mode("GAME")
            val flag = com.assistant.VisionTrust.isForegroundFlag()
            when {
                !assistEnabled -> idleFgDisabled.incrementAndGet()
                ownUi -> idleFgOwnUi.incrementAndGet()
                mode == com.assistant.OverrideStore.Mode.FORCE_OFF -> idleFgForceOff.incrementAndGet()
                else -> idleFgNotGame.incrementAndGet()
            }
            val nowBlock = System.currentTimeMillis()
            if (nowBlock - lastFgBlockLogMs >= 1_000L) {
                lastFgBlockLogMs = nowBlock
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "FG_BLOCK ownUi=$ownUi mode=$mode flag=$flag enabled=$assistEnabled",
                        "FGATE"
                    )
                } catch (_: Throwable) { }
            }
            lastAction = "idle-untrusted-fg"
            return false
        }

        // COLLECT_ZERO ramp: only engage after real prolonged fg absence (>= 15 frames / 0.5 s),
        // and finish in 4 frames (~130 ms) so transient UI flickers never stall decisions.
        if (idleFgSinceCollect.get() >= COLLECT_RAMP_MIN_STARVED_FRAMES && rampFramesRemaining <= 0) {
            rampFramesRemaining = COLLECT_RAMP_FRAMES
            rampFrameIndex = 0
            try { com.assistant.diagnostic.RuntimeLogger.log("COLLECT_RAMP start frames=$COLLECT_RAMP_FRAMES", "FGATE") } catch (_: Throwable) { }
        }
        if (rampFramesRemaining > 0) {
            rampFrameIndex++
            rampFramesRemaining--
            val collectThisFrame = when {
                rampFrameIndex <= 2 -> rampFrameIndex % 2 == 1
                else -> true
            }
            if (rampFrameIndex >= COLLECT_RAMP_FRAMES) {
                rampFramesRemaining = 0
                try { com.assistant.diagnostic.RuntimeLogger.log("COLLECT_RAMP end", "FGATE") } catch (_: Throwable) { }
            }
            if (!collectThisFrame) {
                idleNoContribution.incrementAndGet()
                lastAction = "idle-ramp-skip"
                return false
            }
        }

        if (!frame.trusted) {
            idleUntrusted.incrementAndGet()
            idleUntrustedFrame.incrementAndGet()
            lastAction = "idle-untrusted-frame"
            return false
        }

        if (frame.opticalVariance >= MAX_OPTICAL_VARIANCE_FOR_ACTION) {
            idleUntrusted.incrementAndGet()
            idleUntrustedVariance.incrementAndGet()
            lastAction = "idle-untrusted-variance"
            return false
        }

        // CONTROL-MAPPING GATE: the mapping/settings screen must never
        // receive gameplay gestures; trained in-match cluster arms the stack.
        if (ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS) {
            settingsExit.incrementAndGet(); com.assistant.execution.UiExecutionGate.block("control-calibration"); return false
        }
        ControlMappingTrainer.observeOutcome(frame)

        // BUTTON-HUB MODE (v394 strict zero auto-fire) when active:
        if (com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly) {
            val hubFired = com.assistant.hub.ButtonHubCoordinator.onVisionFrame(frame)
            if (hubFired) {
                routed.incrementAndGet()
                lastAction = "button-hub"
            } else {
                idleNoContribution.incrementAndGet()
                lastAction = "idle-awaiting-button-hub"
            }
            return hubFired
        }

        // Upstream match-screen gate (P0-2): skip contributor collection and bus flooding during explicit
        // menus/replays/pause/settings when MatchScreenClassifier has classified the screen and OCR has no live match phase.
        val explicitNonMatch = try { com.assistant.vision.MatchScreenClassifier.isExplicitNonMatch() } catch (_: Throwable) { false }
        if (explicitNonMatch) {
            val ms = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
            val ocrLive = ms.known && (ms.phase == com.assistant.runtime.MatchPhase.EARLY ||
                ms.phase == com.assistant.runtime.MatchPhase.MID ||
                ms.phase == com.assistant.runtime.MatchPhase.LATE)
            if (!ocrLive) {
                idleNonMatchScreen.incrementAndGet()
                lastAction = "idle-non-match-screen"
                return false
            }
        }

        // D13: sanitize Ed's through press, if this frame carries one.
        // User-only: the gateway fires only on a fresh physical
        // press candidate + a viable through lane, and never initiates
        // a through pass on its own. Best-effort (never fails onFrame).
        try { ThroughPassSanitizerGateway.maybeSanitize(frame) } catch (_: Throwable) { }

        val decideStartNanos = System.nanoTime()
        try {
            val authorityFactor = try {
                (SmartAssistRepository.configuration().authority / 100f).coerceIn(0.1f, 1f)
            } catch (_: Throwable) { 1f }
            val matchReadyForSlots = ControlMappingTrainer.matchActive ||
                (MatchStateEngine.current().known &&
                    ControlMappingTrainer.uiMode != ControlMappingTrainer.UiMode.SETTINGS)

            // Cache cooling & confidenceFactor once per frame (12 calls instead of ~120 synchronized calls).
            for (i in actionValues.indices) {
                val ac = actionValues[i]
                coolingCache[i] = ActionOutcomeVerifier.cooling(ac)
                confFactorCache[i] = (ActionOutcomeVerifier.confidenceFactor(ac) *
                    com.assistant.calibration.CausalCalibrationPlane.confidenceScale(ac)).coerceIn(0.55f, 1.15f)
            }

            val contributions = ArrayList<EngineContribution>()
            idleFgSinceCollect.set(0L)
            val reactiveFiveDomainOnly = SmartAssistRepository.assistMode() == AssistMode.REACTIVE_ASSIST
            val collected = if (reactiveFiveDomainOnly) {
                GameplayEngineRegistry.collectForEngines(frame, AppContributorRegistration.REACTIVE_5_DOMAIN_ENGINES)
            } else {
                GameplayEngineRegistry.collect(frame)
            }
            for (c in collected) {
                val ord = c.actionClass.ordinal
                if (coolingCache[ord]) continue
                val scaled = c.copy(confidence = (c.confidence * confFactorCache[ord] * EngineCreditStore.credit(c.engine)).coerceIn(0f, 1f))
                val reqSlot = requiredControlSlot(scaled)
                if (reqSlot == 0 || (matchReadyForSlots && ControlMappingTrainer.isSlotTrained(reqSlot))) {
                    contributions.add(if (authorityFactor >= 1f) scaled else scaled.copy(authority = (scaled.authority * authorityFactor).coerceIn(0f, 1f)))
                } else {
                    if (scaled.actionClass == ActionClass.TACKLE || scaled.actionClass == ActionClass.PRESSURE_CALL) {
                        val nowDrop = System.currentTimeMillis()
                        if (nowDrop - lastSlotDropLogMs >= 5_000L) {
                            lastSlotDropLogMs = nowDrop
                            try {
                                com.assistant.diagnostic.RuntimeLogger.log(
                                    "SLOT-DROP action=${scaled.actionClass} slot=$reqSlot engine=${scaled.engine} matchActive=${ControlMappingTrainer.matchActive} matchKnown=${MatchStateEngine.current().known}",
                                    "SLOT"
                                )
                            } catch (_: Throwable) { }
                        }
                    }
                }
            }
            val netHold = false

            // ConAI Meta-Arbiter decision loop
            val best = ConAIEngine.arbitrate(frame, contributions, netHold)
            if (best != null) {
                EngineExecutionTelemetry.recordArbitrated(best.engine)
            }

            if (best == null && !reactiveFiveDomainOnly) maybeTriggerParkedLane(frame)

            val parked = if (best == null) {
                val candidate = ContributionRegistry.drainBest()
                if (reactiveFiveDomainOnly && candidate != null &&
                    !(candidate.source == ExecutionSource.GOALKEEPER && candidate.phase == 100)
                ) {
                    null
                } else {
                    candidate
                }
            } else null

            val chooseNullBefore = chooseNull.get()
            val rawRequest = chooseRequest(best, parked, frame)
            val request = rawRequest?.copy(gestureEnvelope = mintOrRefreshGestureEnvelope(elapsedRealtimeProvider()))
            if (request == null) {
                if (best != null) {
                    EngineExecutionTelemetry.recordBlocked(best.engine, "choose-null")
                }
                if (chooseNull.get() == chooseNullBefore) {
                    idleNoContribution.incrementAndGet()
                    lastAction = "idle-no-contribution"
                } else {
                    lastAction = "idle-choose-null"
                }
                return false
            }

            // ── Crowding Zone detection ─────────────────────────────────
            // Runs BEFORE amplifiers. Arms the duration cap and updates
            // AdapterSignalBus.crowdingZone for LagVerdictEngine next poll.
            val inCrowdedZone = CrowdingZoneDetector.evaluate(frame)

            val finalRequest = request
            val resolvedRequest = finalRequest

            // ── Crowding Zone saturation cap ──────────────────────────────
            // Penalty box / corner: keep holds deliberate (<=115ms, ~2.3 ticks at 20fps)
            // without shrinking below single-frame visibility.
            val terminalRequest = if (inCrowdedZone && resolvedRequest.duration > 115L) {
                resolvedRequest.copy(duration = resolvedRequest.duration.coerceAtMost(115L))
            } else resolvedRequest
            val winningEngine = terminalRequest.engine.ifBlank { best?.engine ?: "" }

            if (reactiveFiveDomainOnly) {
                val ac = terminalRequest.actionClass
                val cdMs = reactiveClassCooldownMs(ac)
                if (ac != null && cdMs > 0L) {
                    val lastMs = reactiveLastRoutedMs[ac.ordinal]
                    val nowMs = System.currentTimeMillis()
                    if (lastMs > 0L && nowMs - lastMs < cdMs) {
                        idleNoContribution.incrementAndGet()
                        EngineExecutionTelemetry.recordBlocked(winningEngine, "reactive-cooldown")
                        lastAction = "idle-reactive-cooldown"
                        return false
                    }
                }
            }

            if (!terminalRequest.bypassOverFinger && !PerSourceTouchPolicy.isAuthorizationSatisfied(terminalRequest.source)) {
                val isMoveHold = HybridExecutionTerminal.isMovementHold(terminalRequest)
                if (isMoveHold) {
                    moveHeldNoTouch.incrementAndGet()
                }
                val blockReason = if (isMoveHold) "no-touch-move" else "no-touch-auth"
                EngineExecutionTelemetry.recordBlocked(winningEngine, blockReason)
                lastAction = if (isMoveHold) "idle-no-touch-move" else "idle-no-touch-auth"
                return false
            }

            val requestSlot = slotForRequest(terminalRequest.actionClass)
            if (requestSlot >= 0 && frame.userIntentMask and UserIntentVision.slotBit(requestSlot) != 0) {
                intentHeld.incrementAndGet()
                EngineExecutionTelemetry.recordBlocked(winningEngine, "intent-held")
                lastAction = "idle-intent-held"
                return false
            }

            // User Pass-tap channeling: if the user just tapped Pass (Slot 3) on hardware
            // evdev within 160 ms, never queue a second delayed assist PASS tap on top of
            // theirs (a duplicate Pass tap re-charges the power bar and causes dispossession).
            if (terminalRequest.actionClass == ActionClass.PASS &&
                PhysicalTouchState.wasSlotRecentlyTapped(UserIntentVision.SLOT_PASS, 160L)
            ) {
                intentHeld.incrementAndGet()
                EngineExecutionTelemetry.recordBlocked(winningEngine, "user-pass-channel")
                lastAction = "idle-user-pass-channel"
                return false
            }

            if (requestSlot == 0) {
                val userDir = frame.userIntentDirection
                if (userDir != null && userDir.magnitude >= com.assistant.overlay.interceptor.JoystickKnobReader.MIN_DIRECTION_MAGNITUDE) {
                    val rdx = terminalRequest.endX - terminalRequest.startX
                    val rdy = terminalRequest.endY - terminalRequest.startY
                    val rlen = hypot(rdx, rdy)
                    if (rlen > 0f) {
                        val dot = (rdx / rlen) * userDir.dirX + (rdy / rlen) * userDir.dirY
                        if (dot < 0f) {
                            intentDirectionHeld.incrementAndGet()
                            EngineExecutionTelemetry.recordBlocked(winningEngine, "intent-opposed")
                            lastAction = "idle-intent-opposed"
                            return false
                        }
                    }
                }
            }

            EngineExecutionTelemetry.recordAuthorized(winningEngine)

            // Register before publishing: the bus consumer runs on another thread.
            ActionOutcomeVerifier.recordDispatch(terminalRequest, frame)
            val accepted = HybridExecutionTerminal.route(terminalRequest)
            // G2 (item 20): timing-feedback submit leg — only when the bus accepts.
            if (accepted) GestureTimingFeedbackEngine.recordSubmission(terminalRequest.actionId, terminalRequest.actionClass)
            // PULSE-3: submit leg (measurement only).
            if (accepted) try { com.assistant.RuntimePulseEngine.recordSubmit(terminalRequest.actionId.hashCode(), frame.capturedAtNanos, System.nanoTime()) } catch (_: Throwable) { }
            if (!accepted) {
                val rejectReason = HybridExecutionTerminal.lastRouteRejectReason()
                val deferred = rejectReason == "budget-deferred" || GestureBudgetGate.isDeferred(terminalRequest.actionId)
                EngineExecutionTelemetry.recordBlocked(
                    winningEngine,
                    if (deferred) "budget-deferred" else rejectReason.ifBlank { "bus-rejected" }
                )
                if (!deferred) {
                    routeRejected.incrementAndGet()
                    ActionOutcomeVerifier.cancelDispatch(terminalRequest.actionId)
                    if (rejectReason == "bus-rejected") {
                        SmartAssistMetrics.noteDecisionError()
                    }
                }
            }
            if (accepted) {
                EngineExecutionTelemetry.recordRouted(winningEngine)
                terminalRequest.actionClass?.let { reactiveLastRoutedMs[it.ordinal] = System.currentTimeMillis() }
                routed.incrementAndGet()
                SmartAssistMetrics.noteActionTriggered()
                try {
                    com.assistant.events.GameplayEventHub.emit(
                        "routed",
                        "source=${request.source} phase=${request.phase}"
                    )
                } catch (_: Throwable) {
                }
            }
            lastAction = describe(best, parked)
            lastWeight = best?.weight ?: 0f
            return accepted
        } finally {
            val elapsedNanos = System.nanoTime() - decideStartNanos
            antiLatency.recordWork(elapsedNanos)
            AntiLatencyHub.recordDecideStage(elapsedNanos / 1_000_000f)
        }
    }

    private fun isDiscreteButtonAction(actionClass: ActionClass?): Boolean = when (actionClass) {
        ActionClass.PASS,
        ActionClass.SHOT,
        ActionClass.TACKLE,
        ActionClass.THROUGH,
        ActionClass.CROSS,
        ActionClass.SWITCH,
        ActionClass.PRESSURE_CALL -> true
        else -> false
    }

    // ── Output stage: AnalogDeflection + JoystickSlewLimiter ─────────
    // ANALOG DEFLECTION: the contributor's intended travel distance
    // (aim origin → target, capture-frame px) sets the joystick
    // deflection radius, bounded by the MEASURED max drag. Falls back
    // to the legacy 0.08f factor only while the trainer probe has not
    // measured a radius on this device (maxDragPx == null). Never
    // invents a radius: the ceiling is the probe's measured
    // DispatchBounds.maxDragPx (file comment: "NOTHING consumes it
    // yet" — this is the queued follow-up that wires it in).
    // A short intent (small distance) deflects gently (fine dribble);
    // a long intent clamps to the ceiling (full stick, sprint).
    private fun analogDeflectionRadius(distance: Float): Float {
        val measuredMax = com.assistant.execution.DispatchBounds.maxDragPx
        val ceiling = measuredMax ?: (minOf(frameWidth(), frameHeight()) * 0.08f)
        return distance.coerceIn(0f, ceiling)
    }

    // SLEW LIMITER tuning (30 fps capture / 30 fps eFootball baseline):
    // deadband 3.5° (fine micro-adjustments register without jitter),
    // max 75°/frame settled (~54°/frame effective with EMA 0.72 -> 180° in ~3 frames / ~100 ms),
    // max 120°/frame urgent (~86°/frame effective -> 180° in ~2 frames / ~66 ms while still
    // smoothly slewed, never teleport-snapping in a single frame).
    // INVARIANT: the urgent clamp always widens relative to settled.
    private const val SLEW_DEADBAND_DEG = 3.5f
    private const val SLEW_MAX_DEG_PER_FRAME = 75f
    private const val SLEW_MAX_DEG_PER_FRAME_URGENT = 120f
    private const val SLEW_EMA_ALPHA = 0.72f

    // Urgency signal for the slew limiter: the winning contribution's
    // action class (typed enum, read at the chooseRequest call site
    // where `best` is in scope). KEEPER = keeper save/rush — the
    // panic save itself is a KEEPER move (PanicSaveContributor);
    // DEFEND = interception and defensive engagement (InstantIntercept
    // :164/:170, InterceptMatrix, ShotAnticipation :22, Defense
    // Contributor — all DEFEND); EVADE = dodging an opponent
    // (EvadeContributor / Agility burst / urgent MagneticFeet trap);
    // SWITCH = the cursor-switch flick (Phase 5, step 2). All of these
    // are reactive: the situation changed under the player, so the
    // stick must catch up quickly.
    private fun isUrgentTurn(actionClass: ActionClass): Boolean = when (actionClass) {
        ActionClass.KEEPER, ActionClass.DEFEND, ActionClass.EVADE, ActionClass.SWITCH,
        ActionClass.TACKLE, ActionClass.PRESSURE_CALL -> true
        else -> false
    }

    // Returns the slew-limited unit direction for this frame.
    // newDirX/newDirY must already be a unit vector. A possession flip
    // resets the limiter so the stick snaps to the new situation
    // instead of slewing through the flip. `urgent` widens the
    // per-frame clamp (120° vs 75°) — it never narrows it.
    internal fun slewLimitDirection(newDirX: Float, newDirY: Float, hasBall: Boolean, urgent: Boolean = false): Pair<Float, Float> {
        if (slewHasPrevBall && slewPrevHasBall != hasBall) slewHasPrev = false
        slewPrevHasBall = hasBall
        slewHasPrevBall = true
        if (!slewHasPrev) {
            slewPrevDirX = newDirX
            slewPrevDirY = newDirY
            slewHasPrev = true
            return newDirX to newDirY
        }
        val prevX = slewPrevDirX
        val prevY = slewPrevDirY
        val dot = (prevX * newDirX + prevY * newDirY).coerceIn(-1f, 1f)
        val angleDeg = Math.toDegrees(acos(dot.toDouble())).toFloat()
        // Deadband: a sub-deadband change is jitter, not intent — hold
        // the previous direction. Drift accumulates against the held
        // direction, so a slow real turn still breaks through once the
        // accumulated angle exceeds the deadband.
        if (angleDeg < SLEW_DEADBAND_DEG) return prevX to prevY
        // Slew clamp: rotate the previous direction toward the new one
        // by at most the per-frame maximum — 120° on an urgent turn,
        // 75° settled. The wide value is never below the settled one.
        val maxDeg = if (urgent) SLEW_MAX_DEG_PER_FRAME_URGENT else SLEW_MAX_DEG_PER_FRAME
        val clamped = rotateToward(prevX, prevY, newDirX, newDirY, maxDeg)
        // EMA: blend the previous direction toward the clamped target.
        val bx = prevX + (clamped.first - prevX) * SLEW_EMA_ALPHA
        val by = prevY + (clamped.second - prevY) * SLEW_EMA_ALPHA
        val blen = hypot(bx, by)
        val outX = if (blen > 0f) bx / blen else newDirX
        val outY = if (blen > 0f) by / blen else newDirY
        slewPrevDirX = outX
        slewPrevDirY = outY
        return outX to outY
    }

    // Rotate unit vector (fromX, fromY) toward unit vector (toX, toY)
    // by at most maxDeg degrees. Returns a unit vector.
    private fun rotateToward(fromX: Float, fromY: Float, toX: Float, toY: Float, maxDeg: Float): Pair<Float, Float> {
        val dot = (fromX * toX + fromY * toY).coerceIn(-1f, 1f)
        val angleDeg = Math.toDegrees(acos(dot.toDouble())).toFloat()
        if (angleDeg <= maxDeg || angleDeg <= 0f) return toX to toY
        val cross = fromX * toY - fromY * toX
        val sign = if (cross >= 0f) 1f else -1f
        val theta = Math.toRadians(maxDeg.toDouble()).toFloat() * sign
        val c = cos(theta)
        val s = sin(theta)
        val rx = fromX * c - fromY * s
        val ry = fromX * s + fromY * c
        val rlen = hypot(rx, ry)
        return if (rlen > 0f) (rx / rlen) to (ry / rlen) else (toX to toY)
    }

    internal fun chooseRequest(
        best: EngineContribution?,
        parked: ExecutionRequest?,
        frame: RuntimeFrame
    ): ExecutionRequest? {
        // SWITCH (Phase 5, step 2): a switch request is only
        // meaningful when the game cursor is known — the switch is
        // FROM the cursor player TOWARD the target point.
        if ((parked?.actionClass == ActionClass.SWITCH || best?.actionClass == ActionClass.SWITCH) && frame.cursorId == null) {
            chooseNull.incrementAndGet()
            return null
        }
        if (parked != null && best == null) {
            return parked
        }
        if (best == null) return null

        val latSnap = AntiLatencyHub.current()

        // PRESSURE_CALL — Call for Pressure: flick Pressure button (Slot 4) straight UP.
        if (best.actionClass == ActionClass.PRESSURE_CALL) {
            val pressureSlot = requiredControlSlot(best)
            val matchReadyForSlots = ControlMappingTrainer.matchActive ||
                (MatchStateEngine.current().known &&
                    ControlMappingTrainer.uiMode != ControlMappingTrainer.UiMode.SETTINGS)
            if (!matchReadyForSlots || !ControlMappingTrainer.isSlotTrained(pressureSlot)) { chooseNull.incrementAndGet(); return null }
            val center = ControlMappingTrainer.slotCenter(pressureSlot)
            val flickStartX = center.first * frameWidth()
            val flickStartY = center.second * frameHeight()
            val flickRadius = (minOf(frameWidth(), frameHeight()) * 0.085f).coerceIn(18f, 30f)
            val forwardLatencyNanos = if (best.latencyCompensated) 0L
            else (latSnap.residualLeadMs.coerceIn(0f, 100f).toLong() * 1_000_000L)
            val flickMotion = com.assistant.execution.AimMotion(
                flickStartX, flickStartY, best.targetX, best.targetY,
                0f, 0f, frame.predictedAtNanos, flickRadius, frameWidth(), frameHeight(),
                forwardLatencyNanos = forwardLatencyNanos
            )
            val rawDur = (ControlMappingTrainer.personalDuration(best.actionClass, best.durationHintMs) * executionBias(best.actionClass)).toLong()
            return ExecutionRequest(
                aimMotion = flickMotion,
                actionClass = best.actionClass,
                source = ExecutionSource.SMART_ASSIST,
                phase = best.actionClass.ordinal,
                passMode = best.mode,
                targetEntityId = best.targetEntityId,
                engine = best.engine,
                startX = flickStartX,
                startY = flickStartY,
                endX = flickStartX,
                endY = (flickStartY - flickRadius).coerceIn(0f, frameHeight() - 1f),
                duration = antiLatency.cleanseDuration(rawDur, isDiscreteTap = true)
            )
        }

        // Contributor targets carry action-specific intent (goal, receiver, movement).
        var leadX = best.targetX
        var leadY = best.targetY
        var startX = com.assistant.vision.CameraProfile.captureWidthOrFallback() * ControlMappingTrainer.joystickCenterX()
        var startY = com.assistant.vision.CameraProfile.captureHeightOrFallback() * ControlMappingTrainer.joystickCenterY()
        val controlSlot = requiredControlSlot(best)
        val mover = if (frame.hasBall) {
            frame.entities.firstOrNull { it.id == frame.ownerId && it.teammate }
                ?: frame.entities.firstOrNull { it.id == frame.cursorId && it.teammate }
                ?: frame.entities.filter { it.teammate && !it.isGoalkeeper }
                    .minByOrNull { hypot(it.x - frame.ballX, it.y - frame.ballY) }
        } else if (best.actionClass == ActionClass.KEEPER) {
            frame.entities.firstOrNull { it.teammate && it.isGoalkeeper }
                ?: frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
                ?: frame.entities.firstOrNull { it.id == frame.cursorId && it.teammate }
        } else {
            frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
                ?: frame.entities.firstOrNull { it.id == frame.cursorId && it.teammate }
                ?: frame.entities.filter { it.teammate && !it.isGoalkeeper }
                    .minByOrNull { hypot(it.x - frame.ballX, it.y - frame.ballY) }
        }
        val aimOriginX = best.aimOriginX ?: if (controlSlot != 0) frame.ballX else mover?.x
        val aimOriginY = best.aimOriginY ?: if (controlSlot != 0) frame.ballY else mover?.y
        var deflectionRadius = minOf(frameWidth(), frameHeight()) * 0.08f
        if (aimOriginX != null && aimOriginY != null) {
            if (controlSlot != 0) {
                val matchReadyForSlots = ControlMappingTrainer.matchActive ||
                    (MatchStateEngine.current().known &&
                        ControlMappingTrainer.uiMode != ControlMappingTrainer.UiMode.SETTINGS)
                if (!matchReadyForSlots || !ControlMappingTrainer.isSlotTrained(controlSlot)) { chooseNull.incrementAndGet(); return null }
                val center = ControlMappingTrainer.slotCenter(controlSlot)
                startX = center.first * frameWidth()
                startY = center.second * frameHeight()
            }
            val dx = best.targetX - aimOriginX
            val dy = best.targetY - aimOriginY
            val distance = hypot(dx, dy)
            if (!distance.isFinite() || distance <= 0f) { chooseNull.incrementAndGet(); return null }
            val dirX = dx / distance
            val dirY = dy / distance
            // Discrete action buttons (PASS/SHOT/THROUGH/CROSS/TACKLE/SWITCH) must aim
            // directly at their target without being slewed onto the stale joystick heading
            // or polluting joystick slew state.
            val (aimDirX, aimDirY) = if (controlSlot == 0) {
                slewLimitDirection(dirX, dirY, frame.hasBall, isUrgentTurn(best.actionClass))
            } else {
                dirX to dirY
            }
            // Button geometry:
            // - PASS/SHOT/TACKLE: compact 10..15px directional micro-flick staying 100% inside
            //   the ~27.5px button circle so taps always register cleanly without dragging off.
            // - THROUGH/CROSS/SWITCH: crisp 18..30px directional flick.
            // - Joystick (slot 0): analog deflection bounded by measured knob maxDragPx.
            deflectionRadius = when {
                controlSlot == 0 -> analogDeflectionRadius(distance)
                best.actionClass == ActionClass.PASS ||
                    best.actionClass == ActionClass.SHOT ||
                    best.actionClass == ActionClass.TACKLE ->
                    (minOf(frameWidth(), frameHeight()) * 0.048f).coerceIn(10f, 15f)
                else ->
                    (minOf(frameWidth(), frameHeight()) * 0.085f).coerceIn(18f, 30f)
            }
            leadX = (startX + aimDirX * deflectionRadius).coerceIn(0f, frameWidth() - 1f)
            leadY = (startY + aimDirY * deflectionRadius).coerceIn(0f, frameHeight() - 1f)
            if (controlSlot == 0 && hypot(leadX - startX, leadY - startY) < 2f) {
                chooseNull.incrementAndGet(); return null
            }
        }
        if (aimOriginX == null || aimOriginY == null) { chooseNull.incrementAndGet(); return null }
        val targetId = best.targetEntityId ?: frame.passTargetId.takeIf {
            best.actionClass == ActionClass.PASS && best.targetX == frame.passTargetX && best.targetY == frame.passTargetY
        }
        val target = frame.entities.firstOrNull { it.id == targetId }
        val origin = frame.entities.firstOrNull { it.id == best.aimEntityId } ?: if (controlSlot == 0) mover else null
        val originVx = origin?.velocityXPerSecond ?: frame.ballVelocityXPerSecond
        val originVy = origin?.velocityYPerSecond ?: frame.ballVelocityYPerSecond
        // De-stacked lead via AntiLatencyHub (residualLeadMs subtracts lead already applied
        // by FrameAssembler; 0 if contributor already compensated). Zero congestion stretch
        // on discrete buttons so taps stay instant and never over-charge power bars.
        val forwardLatencyNanos = if (best.latencyCompensated) 0L
        else (latSnap.residualLeadMs.coerceIn(0f, 100f).toLong() * 1_000_000L)
        val isDiscrete = isDiscreteButtonAction(best.actionClass)
        val congestionStretchMs = if (isDiscrete || best.latencyCompensated) {
            0L
        } else {
            (latSnap.holdStretchMs / 2L).coerceIn(0L, 12L)
        }
        val motion = com.assistant.execution.AimMotion(aimOriginX, aimOriginY, best.targetX, best.targetY,
            (target?.velocityXPerSecond ?: 0f) - originVx, (target?.velocityYPerSecond ?: 0f) - originVy,
            frame.predictedAtNanos, deflectionRadius, frameWidth(), frameHeight(),
            forwardLatencyNanos = forwardLatencyNanos)
        return ExecutionRequest(
            aimMotion = motion,
            actionClass = best.actionClass,
            source = ExecutionSource.SMART_ASSIST,
            phase = best.actionClass.ordinal,
            passMode = best.mode,
            targetEntityId = targetId,
            engine = best.engine,
            startX = startX,
            startY = startY,
            endX = leadX.coerceAtLeast(0f),
            endY = leadY.coerceAtLeast(0f),
            duration = run {
                val raw = (ControlMappingTrainer.personalDuration(best.actionClass, best.durationHintMs) * executionBias(best.actionClass)).toLong()
                val calDurationOffsetMs = com.assistant.calibration.CausalCalibrationPlane.durationOffsetMs(best.actionClass)
                val stretched = raw + congestionStretchMs + calDurationOffsetMs
                when {
                    best.barge -> stretched.coerceIn(72L, 96L)
                    isDiscrete -> antiLatency.cleanseDuration(raw, isDiscreteTap = true).coerceIn(62L, 78L)
                    best.actionClass == ActionClass.MOVE -> stretched.coerceIn(62L, 82L)
                    best.actionClass == ActionClass.EVADE -> stretched.coerceIn(72L, 92L)
                    best.actionClass == ActionClass.DEFEND -> stretched.coerceIn(68L, 88L)
                    else -> antiLatency.cleanseDuration(stretched, isDiscreteTap = false)
                }
            }
        )
    }

    private fun maybeTriggerParkedLane(frame: RuntimeFrame) {
        if (PhysicalTouchState.isDown() || GestureBudgetGate.isFingerBlocking()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastParkedTriggerMs < PARKED_TRIGGER_MIN_INTERVAL_MS) return
        val service = SmartAssistAccessibilityEngine.globalInstance ?: return
        val joystickX =
            com.assistant.vision.CameraProfile.captureWidthOrFallback() *
                ControlMappingTrainer.joystickCenterX()
        val joystickY =
            com.assistant.vision.CameraProfile.captureHeightOrFallback() *
                ControlMappingTrainer.joystickCenterY()
        // Measure opponent proximity to the BALL/CARRIER in pitch coordinates,
        // never to the HUD joystick pixel on the bottom-left overlay!
        val nearestOpp = frame.entities.filter { !it.teammate }.minByOrNull { e ->
            val dx = e.x - frame.ballX
            val dy = e.y - frame.ballY
            dx * dx + dy * dy
        } ?: return
        if (!evadeTriggerPlausible(
                frame.ballX, frame.ballY,
                nearestOpp.x, nearestOpp.y,
                frameHeight()
            )
        ) return
        lastParkedTriggerMs = now
        service.triggerInstantExecution(joystickX, joystickY, frame.ballX, frame.ballY)
    }

    internal fun evadeTriggerPlausible(
        joystickX: Float,
        joystickY: Float,
        nearestOppX: Float,
        nearestOppY: Float,
        frameHeight: Float
    ): Boolean {
        val traj = BallTrajectoryPredictor.current()
        val predictedOppX = nearestOppX + traj.velocityX * 2f
        val predictedOppY = nearestOppY + traj.velocityY * 2f
        val closing = hypot(predictedOppX - joystickX, predictedOppY - joystickY)
        return closing < frameHeight * 0.085f * 1.4f
    }

    /* f5: Pass/Shot/Cross threshold slider -> live duration factor. 50 = 1.0 (unchanged),
       0 = 0.0, 100 = 2.0. DEFEND/EVADE/other classes are not biased. */
    internal fun requiredControlSlot(contribution: EngineContribution): Int =
        if (contribution.controlSlot != 0) contribution.controlSlot else when (contribution.actionClass) {
            ActionClass.PASS, ActionClass.CROSS -> 3
            ActionClass.SHOT -> 2
            ActionClass.TACKLE -> 2
            ActionClass.PRESSURE_CALL -> 4
            ActionClass.THROUGH -> 1
            ActionClass.SWITCH -> 3
            else -> 0
        }

    private fun slotForRequest(actionClass: ActionClass?): Int = when (actionClass) {
        ActionClass.THROUGH -> 1
        ActionClass.PRESSURE_CALL -> 4
        ActionClass.SHOT, ActionClass.TACKLE -> 2
        ActionClass.PASS, ActionClass.CROSS, ActionClass.SWITCH -> 3
        ActionClass.MOVE, ActionClass.EVADE, ActionClass.DEFEND, ActionClass.KEEPER -> 0
        else -> -1
    }

    private fun frameWidth() = com.assistant.vision.CameraProfile.captureWidthOrFallback()
    private fun frameHeight() = com.assistant.vision.CameraProfile.captureHeightOrFallback()

    private fun executionBias(actionClass: ActionClass): Float {
        val cfg = SmartAssistRepository.configuration()
        val threshold = when (actionClass) {
            ActionClass.PASS -> cfg.passThreshold
            ActionClass.SHOT -> cfg.shotThreshold
            ActionClass.CROSS -> cfg.crossThreshold
            else -> 50
        }
        return threshold.coerceIn(0, 100) / 50f
    }

    private fun describe(best: EngineContribution?, parked: ExecutionRequest?): String =
        when {
            parked != null && best == null -> "parked:${parked.engine.ifBlank { parked.source.toString() }}"
            best != null -> "${best.engine}:${best.actionClass}"
            else -> "none"
        }

    fun reset() {
        lastCaptureId = -1L
        activeGestureEnvelope = null
        reactiveLastRoutedMs.fill(0L)
        slewPrevDirX = 0f; slewPrevDirY = 0f; slewHasPrev = false
        slewPrevHasBall = false; slewHasPrevBall = false
        ActionOutcomeVerifier.reset()
        decisions.set(0L); routed.set(0L)
        CaptaincySkillEngine.reset()
        CrowdingZoneDetector.reset()
        lastParkedTriggerMs = 0L
        idleNoContribution.set(0L); idleNonMatchScreen.set(0L); idleUntrusted.set(0L)
        idleUntrustedFg.set(0L); idleUntrustedFrame.set(0L); idleUntrustedVariance.set(0L)
        idleFgOwnUi.set(0L); idleFgForceOff.set(0L); idleFgNotGame.set(0L); idleFgDisabled.set(0L)
        rampFramesRemaining = 0; rampFrameIndex = 0; idleFgSinceCollect.set(0L); lastFgBlockLogMs = 0L
        gateBlocked.set(0L); staleFrame.set(0L); settingsExit.set(0L); routeRejected.set(0L); chooseNull.set(0L)
        moveHeldNoTouch.set(0L); intentHeld.set(0L); intentDirectionHeld.set(0L)
        lastAction = "none"; lastWeight = 0f; lastUpdatedMs = 0L
        EngineExecutionTelemetry.reset()
    }

    fun decisionRuntimeSnapshot(): Map<String, Any> = mapOf(
        "decisions" to decisions.get(),
        "routed" to routed.get(),
        "idleUntrusted" to idleUntrusted.get(),
        "idleUntrustedFg" to idleUntrustedFg.get(),
        "idleFgOwnUi" to idleFgOwnUi.get(),
        "idleFgForceOff" to idleFgForceOff.get(),
        "idleFgNotGame" to idleFgNotGame.get(),
        "idleFgDisabled" to idleFgDisabled.get(),
        "rampFramesRemaining" to rampFramesRemaining,
        "idleUntrustedFrame" to idleUntrustedFrame.get(),
        "idleUntrustedVariance" to idleUntrustedVariance.get(),
        "idleNoContribution" to idleNoContribution.get(),
        "idleNonMatchScreen" to idleNonMatchScreen.get(),
        "gateBlocked" to gateBlocked.get(),
        "staleFrame" to staleFrame.get(),
        "settingsExit" to settingsExit.get(),
        "routeRejected" to routeRejected.get(),
        "chooseNull" to chooseNull.get(),
        "moveHeldNoTouch" to moveHeldNoTouch.get(),
        "intentHeld" to intentHeld.get(),
        "intentDirectionHeld" to intentDirectionHeld.get(),
        "lastAction" to lastAction,
        "lastWeight" to lastWeight,
        "lastUpdatedMs" to lastUpdatedMs,
        "mappingUiMode" to ControlMappingTrainer.uiMode.name,
        "mappingMatchActive" to ControlMappingTrainer.matchActive,
        "mappingTrainedSlots" to ControlMappingTrainer.trainedSlots(),
        "engineFunnel" to EngineExecutionTelemetry.summarySnapshot()
    )
}
