package com.assistant

// F49_PATCH_V1

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription













import android.os.Handler











import com.assistant.diagnostic.RuntimeLogger








import com.assistant.execution.ExecutionSource
import com.assistant.overlay.interceptor.PerSourceTouchPolicy
import com.assistant.overlay.interceptor.DispatcherDesyncGuard
import com.assistant.runtime.*
























import java.util.concurrent.atomic.AtomicLong
import android.os.SystemClock

import kotlin.math.*




























object GestureExecutionAuthority {

    private val requested = AtomicLong(0L)
    private val accepted = AtomicLong(0L)
    private val rejected = AtomicLong(0L)
    private val failed = AtomicLong(0L)
    private val correlationCounter = AtomicLong(1000L)
    // Phase 1 piece 2 — backend-2 (shell input) accounting. `failed`
    // stays a gesture-outcome counter (a gesture that ultimately
    // failed); a backend-1 exception that backend 2 recovers is
    // counted in backend1Exceptions, not in `failed`.
    private val backend1Accepted = AtomicLong(0L)
    private val backend2Accepted = AtomicLong(0L)
    // Phase 1 piece 4 — backend-3 (binder injection) accounting.
    private val backend3Accepted = AtomicLong(0L)
    private val backendFallbacks = AtomicLong(0L)
    private val backend1Exceptions = AtomicLong(0L)
    // AGENT PROMOTION (piece 1): per-reason rejection histogram, ADDITIVE.
    // Each counter sits beside the existing `rejected` increment at its
    // gate, so the totals are unchanged — these only name WHICH leg
    // refused. Keys match the TOUCH_TRACE reason strings exactly.
    // shell-failed counts both terminal paths (rejected + failed/exception);
    // it is a reason histogram, not a partition of `rejected`.
    private val rejectedPackageDeny = AtomicLong(0L)
    private val rejectedGameNotForeground = AtomicLong(0L)
    private val rejectedInjectionLocked = AtomicLong(0L)
    private val rejectedMatchState = AtomicLong(0L)
    private val rejectedUiGateBlocked = AtomicLong(0L)
    private val rejectedDesyncGuard = AtomicLong(0L)
    private val rejectedTouchGate = AtomicLong(0L)
    private val rejectedOverFinger = AtomicLong(0L)
    private val rejectedHoldOff = AtomicLong(0L)
    private val rejectedShellFailed = AtomicLong(0L)
    @Volatile private var lastBackendUsed: String = ShellInputBackend.BACKEND_ACCESSIBILITY
    @Volatile private var lastFallbackReason: String = "none"

    @Volatile private var lastOrigin: String = "none"
    @Volatile private var lastAccepted: Boolean = false
    @Volatile private var lastUpdatedMs: Long = 0L
    // CAPTUREFIX-3: the refusing gate of the last execute() call, for
    // the BUS_DISPATCH reason field (read by
    // SmartAssistAccessibilityEngine). Set at every false return:
    // touch-gate / dispatch-false / exception. "none" means the last
    // call was not refused by this authority.
    @Volatile var lastRejectReason: String = "none"
        private set
    @Volatile private var currentActionTelemetry: ActionTelemetry? = null
    @Volatile private var lastActionTelemetry: Map<String, Any>? = null

    private fun updateTelemetryMap(telemetry: ActionTelemetry) {
        currentActionTelemetry = telemetry
        lastActionTelemetry = mapOf(
            "ACTION_ID" to telemetry.actionId,
            "ENGINE" to telemetry.engine,
            "CONTRIBUTOR" to telemetry.contributor,
            "ACTION_CLASS" to telemetry.actionClass,
            "INTENT" to telemetry.intent,
            "REQUEST_CREATED" to telemetry.requestCreated,
            "BUS_ACCEPTED" to telemetry.busAccepted,
            "BUS_CONSUMED" to telemetry.busConsumed,
            "BACKEND_SELECTED" to telemetry.backendSelected,
            "BACKEND_INVOKED" to telemetry.backendInvoked,
            "OS_DISPATCH_ACCEPTED" to telemetry.osDispatchAccepted,
            "GESTURE_COMPLETED" to telemetry.gestureCompleted,
            "GESTURE_CANCELLED" to telemetry.gestureCancelled,
            "GESTURE_FAILED" to telemetry.gestureFailed,
            "EFFECT_OBSERVED" to telemetry.effectObserved,
            "EFFECT_NOT_OBSERVED" to telemetry.effectNotObserved,
            "DISPATCH_EVIDENCE" to telemetry.dispatchEvidence
        )
    }

    fun recordEffectObserved(actionId: String? = null, observed: Boolean) {
        val curr = currentActionTelemetry ?: return
        if (actionId == null || curr.actionId == actionId) {
            val updated = curr.copy(
                effectObserved = observed,
                effectNotObserved = !observed
            )
            updateTelemetryMap(updated)
        }
    }

    data class ActionTelemetry(
        val actionId: String,
        val engine: String,
        val contributor: String,
        val actionClass: String,
        val intent: String,
        val requestCreated: Long,
        val busAccepted: Boolean,
        val busConsumed: Boolean,
        val backendSelected: String,
        val backendInvoked: Boolean,
        val osDispatchAccepted: Boolean,
        val gestureCompleted: Boolean = false,
        val gestureCancelled: Boolean = false,
        val gestureFailed: Boolean = false,
        val effectObserved: Boolean = false,
        val effectNotObserved: Boolean = false,
        // Phase 1 piece 2 — what proves the dispatch happened:
        // "ACCESSIBILITY_CALLBACK" (backend 1, OS callback) or
        // "SHELL_EXIT_0_WEAK" (backend 2, shell exit 0 — proves the
        // command ran, NOT that the game received it; the frame-effect
        // compare remains the arbiter).
        val dispatchEvidence: String = ShellInputBackend.EVIDENCE_ACCESSIBILITY_CALLBACK
    )

    fun createCorrelationId(): String = "ACT-${System.currentTimeMillis()}-${correlationCounter.incrementAndGet()}"

    // G4: match-state allowlist, deny-by-default. A KNOWN state with a
    // live phase (EARLY/MID/LATE) plus a fresh TRUSTED frame is live play.
    // Parse recency is DELIBERATELY NOT required (EXEC FIX, v342): the
    // OCR score+clock conjunction fired twice in a whole 90-min match,
    // and all 1312 known-state gate rejects were stale >10 s (median
    // 173 s, max 415 s) while the frame stayed fresh (2-229 ms,
    // median 25 ms — corrected per verifier Jennifer; the 15-70 ms
    // range in the first report was wrong) and trusted — so the 10 s
    // parse-recency rule closed the gate for the
    // entire match except a ~10 s window, admitting 5 of 2096
    // dispatches. Frame freshness is the live signal; the minute/score
    // changes slowly (minute: 1/min) and MatchStateEngine latches the
    // score so clock-only ticks move it. FULLTIME is still denied on the OFF path (the
    // engine maps minute >= 90 to FULLTIME, so live stoppage-time play
    // is denied too — known v1 cost). Known residual: a stale known
    // state still passes G4 for a while after leaving a match, until
    // FULLTIME/reset; package, foreground, UiExecutionGate replay/FT
    // phrases, touch and injection-lock gates stay in front of it.
    // MATCH_STATE_MAX_AGE_MS now bounds FRAME freshness only.
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "GestureExecutionAuthority",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 5f,
        emergencyExempt = true
    )

    /** Optional pure-heuristic visual screen classifier hook installed by VisionCore / MatchScreenClassifier. */
    @Volatile
    var visualLiveMatchProvider: (() -> Boolean?)? = null

    private const val MATCH_STATE_MAX_AGE_MS = 10_000L
    const val HOLD_OFF_AFTER_LIFT_MS = 18L

    fun ensureBudgetGateWired() {
        com.assistant.execution.GestureBudgetGate.fingerDownProvider = { nowMs -> PhysicalTouchState.isDown(nowMs) }
        com.assistant.execution.GestureBudgetGate.lastLiftMsProvider = { PhysicalTouchState.lastLiftMs() }
        com.assistant.execution.GestureBudgetGate.postLiftHoldOffMs = HOLD_OFF_AFTER_LIFT_MS
    }

    init {
        ensureBudgetGateWired()
    }

    internal fun isLiveMatchPlay(nowMs: Long): Boolean {
        val gateState = try { GamePlanGate.currentState() } catch (_: Throwable) { GamePlanGate.GateState.IDLE }
        if (gateState == GamePlanGate.GateState.ARMED) {
            logGateDeny("on-game-plan", nowMs)
            return false
        }
        val frame = try { FrameAssembler.current() } catch (_: Throwable) { null }
        if (frame == null || !frame.trusted || nowMs - frame.timestampMs > MATCH_STATE_MAX_AGE_MS) {
            logGateDeny("frame-untrusted-or-stale", nowMs)
            return false
        }
        val state = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
        if (state.known && state.phase == MatchPhase.FULLTIME) {
            logGateDeny("fulltime", nowMs)
            return false
        }
        val ocrLiveMatch = state.known && (state.phase == MatchPhase.EARLY || state.phase == MatchPhase.MID || state.phase == MatchPhase.LATE)
        // Pure-heuristic visual match-screen classifier (0-OCR):
        // - Always block hard non-pitch screens (SETTINGS, PAUSE, GAME_PLAN, dark MENU).
        // - When visual classifier explicitly confirms LIVE_MATCH -> allow even if OCR was shed for RAM!
        // - Do NOT let a transient grass-only REPLAY/HUD flicker block an already-confirmed OCR live match.
        val visualLive = try { visualLiveMatchProvider?.invoke() } catch (_: Throwable) { null }
        if (visualLive == false) {
            val visualState = try { com.assistant.vision.MatchScreenClassifier.current().state } catch (_: Throwable) { null }
            val hardNonPitch = visualState == null ||
                visualState == com.assistant.vision.MatchScreenClassifier.ScreenState.SETTINGS_CONFIG ||
                visualState == com.assistant.vision.MatchScreenClassifier.ScreenState.PAUSE_OVERLAY ||
                visualState == com.assistant.vision.MatchScreenClassifier.ScreenState.GAME_PLAN ||
                visualState == com.assistant.vision.MatchScreenClassifier.ScreenState.MENU
            if (hardNonPitch || !ocrLiveMatch) {
                logGateDeny("visual-non-match", nowMs)
                return false
            }
        }
        if (visualLive == true) {
            lastGateDenyReason = null
            return true
        }
        // Fallback to OCR MatchState + GamePlanGate when visual classifier is undetermined (e.g. unit tests / startup).
        if (!ocrLiveMatch) {
            logGateDeny("match-unknown", nowMs)
            return false
        }
        val gateDeny = try { GamePlanGate.denyReason(MatchStateEngine.lastFulltimeMs()) }
            catch (_: Throwable) { "not-armed" }
        if (gateDeny != null) {
            logGateDeny(gateDeny, nowMs)
            return false
        }
        lastGateDenyReason = null
        return true
    }

    private fun injectionLockLeg(): String {
        try { if (OverlayService.isModMenuOpen()) return "mod-menu" } catch (_: Throwable) { }
        try { if (ControlMappingTrainer.isManualTrainArmed()) return "trainer-armed" } catch (_: Throwable) { }
        return "none"
    }

    private fun isInjectionLocked(): Boolean = injectionLockLeg() != "none"

    @Volatile private var lastGateDenyLogMs = 0L
    @Volatile private var lastGateDenyReason: String? = null
    @Volatile private var lastRejectTraceMs = 0L
    @Volatile private var lastRejectTraceReason: String? = null
    @Volatile private var lastOverFingerLogMs = 0L
    @Volatile private var lastHoldOffLogMs = 0L
    @Volatile private var lastTouchGateLogMs = 0L

    private fun logGateDeny(reason: String, nowMs: Long) {
        val sameReason = reason == lastGateDenyReason
        lastGateDenyReason = reason
        if (sameReason && nowMs - lastGateDenyLogMs < 5_000L) return
        lastGateDenyLogMs = nowMs
        try { RuntimeLogger.log("GATE_DENY reason=$reason", "GATE") } catch (_: Throwable) { }
    }

    internal fun matchStateSnapshot(nowMs: Long): String {
        return try {
            val s = MatchStateEngine.current()
            val upd = try { MatchStateEngine.lastUpdateMs() } catch (_: Throwable) { 0L }
            val f = try { FrameAssembler.current() } catch (_: Throwable) { null }
            val gateState = try { GamePlanGate.currentState().name } catch (_: Throwable) { "?" }
            val gateArmed = try { GamePlanGate.armedSince(MatchStateEngine.lastFulltimeMs()) } catch (_: Throwable) { false }
            val gateArmedAt = try { GamePlanGate.armedAtMs() } catch (_: Throwable) { -1L }
            val vState = try { com.assistant.vision.MatchScreenClassifier.current().state.name } catch (_: Throwable) { "?" }
            "matchKnown=${s.known} matchPhase=${s.phase} matchMinute=${s.minute} " +
                "matchScore=${s.scoreFor}-${s.scoreAgainst} matchAgeMs=${if (upd > 0L) nowMs - upd else -1} " +
                "frameTrusted=${f?.trusted ?: false} frameAgeMs=${if (f != null) nowMs - f.timestampMs else -1} " +
                "gateState=$gateState gateArmed=$gateArmed gateArmedAtMs=$gateArmedAt visualState=$vState gateDeny=${lastGateDenyReason ?: "none"}"
        } catch (_: Throwable) { "matchState=unavailable" }
    }

    private fun emitTouchTrace(
        actionId: String,
        seq: Long,
        state: String,
        reason: String,
        backend: String,
        evidence: String,
        sourceName: String,
        origin: String = lastOrigin
    ) {
        val now = System.currentTimeMillis()
        if (state == "rejected") {
            if (reason == lastRejectTraceReason && now - lastRejectTraceMs < 1_000L) return
            lastRejectTraceReason = reason
            lastRejectTraceMs = now
        }
        try {
            RuntimeLogger.log(
                "TOUCH_TRACE actionId=$actionId seq=$seq state=$state reason=$reason " +
                "engine=$origin source=$sourceName " +
                "touchOverlap=${PhysicalTouchState.state(now)} touchAuthorizing=${UserTouchState.isUserTouchAuthorizing()} " +
                "appGestureActive=${TouchSourceDiscriminator.isAppGestureActive(now)} " +
                "backend=$backend evidence=$evidence " +
                matchStateSnapshot(now) + " " +
                "tsMs=$now uptimeMs=${SystemClock.uptimeMillis()}",
                "SMART_ASSIST"
            )
        } catch (_: Throwable) { }
    }

    private fun notifyRejected(actionId: String?, reason: String) {
        if (!actionId.isNullOrEmpty() && actionId != "none") {
            com.assistant.latency.AntiLatencyHub.notifyActionCancelled(actionId, reason)
        }
    }

    fun execute(
        service: AccessibilityService,
        gesture: GestureDescription,
        callback: AccessibilityService.GestureResultCallback? = null,
        handler: Handler? = null,
        origin: String = "unattributed",
        source: ExecutionSource? = null,
        actionIdParam: String? = null,
        busAcceptedParam: Boolean = false,
        busConsumedParam: Boolean = false,
        buttonHubTriggered: Boolean = false,
        bypassOverFinger: Boolean = false
    ): Boolean {
        if (com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly && !buttonHubTriggered) {
            rejected.incrementAndGet()
            lastRejectReason = "strict-button-hub-only"
            notifyRejected(actionIdParam, "strict-button-hub-only")
            emitTouchTrace(actionId = actionIdParam ?: "none", seq = -1L, state = "rejected", reason = "strict-button-hub-only", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name, origin = origin)
            return false
        }
        if (!com.assistant.VisionTrust.isExecutionPackageAllowed()) {
            rejected.incrementAndGet()
            rejectedPackageDeny.incrementAndGet()
            lastRejectReason = "package-deny"
            notifyRejected(actionIdParam, "package-deny")
            emitTouchTrace(actionId = actionIdParam ?: "none", seq = -1L, state = "rejected", reason = "package-deny", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name, origin = origin)
            return false
        }
        if (!com.assistant.VisionTrust.isGameForeground()) {
            rejected.incrementAndGet()
            rejectedGameNotForeground.incrementAndGet()
            lastRejectReason = "game-not-foreground"
            notifyRejected(actionIdParam, "game-not-foreground")
            emitTouchTrace(actionId = actionIdParam ?: "none", seq = -1L, state = "rejected", reason = "game-not-foreground", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name, origin = origin)
            return false
        }
        if (isInjectionLocked()) {
            rejected.incrementAndGet()
            rejectedInjectionLocked.incrementAndGet()
            lastRejectReason = "injection-locked"
            notifyRejected(actionIdParam, "injection-locked")
            emitTouchTrace(actionId = actionIdParam ?: "none", seq = -1L, state = "rejected", reason = "injection-locked:${injectionLockLeg()}", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name, origin = origin)
            return false
        }
        val gateNowMs = System.currentTimeMillis()
        val liveMatchOk = isLiveMatchPlay(gateNowMs)
        // Explicit user tap on our own touchable Overlay Hub Pad also works in Training Mode
        // (green pitch frame without match scoreboard), while still blocking SETTINGS/MENU/PAUSE/GAME_PLAN.
        val overlayTrainingPitchOk = if (!liveMatchOk && bypassOverFinger) {
            val vState = try { com.assistant.vision.MatchScreenClassifier.current().state } catch (_: Throwable) { null }
            val hardNonPitch = vState == com.assistant.vision.MatchScreenClassifier.ScreenState.SETTINGS_CONFIG ||
                vState == com.assistant.vision.MatchScreenClassifier.ScreenState.PAUSE_OVERLAY ||
                vState == com.assistant.vision.MatchScreenClassifier.ScreenState.GAME_PLAN ||
                vState == com.assistant.vision.MatchScreenClassifier.ScreenState.MENU ||
                ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS
            val pitchSeen = try { com.assistant.vision.PitchColorModel.current().isPitchFrame } catch (_: Throwable) { false }
            !hardNonPitch && pitchSeen
        } else false
        if (!liveMatchOk && !overlayTrainingPitchOk) {
            rejected.incrementAndGet()
            rejectedMatchState.incrementAndGet()
            lastRejectReason = "match-state"
            notifyRejected(actionIdParam, "match-state")
            emitTouchTrace(actionId = actionIdParam ?: "none", seq = -1L, state = "rejected", reason = "match-state", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name, origin = origin)
            return false
        }
        if (overlayTrainingPitchOk) lastGateDenyReason = null

        requested.incrementAndGet()
        lastOrigin = origin
        lastUpdatedMs = gateNowMs
        val actionId = actionIdParam ?: createCorrelationId()
        val traceSeq = requested.get()
        val traceSource = (source ?: ExecutionSource.SMART_ASSIST).name

        val gateBlocked = com.assistant.execution.UiExecutionGate.blocked()
        DispatcherDesyncGuard.noteGateState(gateBlocked, gateNowMs)
        // Feed REAL physical finger-down state (NOT 2.5s sticky UserTouchState.isTouching()) so clean UP clears immediately!
        DispatcherDesyncGuard.noteTouchSample(PhysicalTouchState.isDown(gateNowMs), gateNowMs)
        if (gateBlocked) {
            rejected.incrementAndGet()
            rejectedUiGateBlocked.incrementAndGet()
            lastRejectReason = "ui-gate-blocked"
            notifyRejected(actionId, "ui-gate-blocked")
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "ui-gate-blocked", backend = "none", evidence = "none", sourceName = traceSource, origin = origin)
            return false
        }
        if (!DispatcherDesyncGuard.mayDispatch(gateNowMs)) {
            rejected.incrementAndGet()
            rejectedDesyncGuard.incrementAndGet()
            lastRejectReason = DispatcherDesyncGuard.REJECT_REASON
            notifyRejected(actionId, DispatcherDesyncGuard.REJECT_REASON)
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "desync-guard", backend = "none", evidence = "none", sourceName = traceSource, origin = origin)
            return false
        }
        val wrappedCallback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                TouchSourceDiscriminator.completeDispatch(actionId, System.currentTimeMillis())
                emitTouchTrace(actionId, traceSeq, state = "completed", reason = "callback", backend = lastBackendUsed, evidence = "callback", sourceName = traceSource, origin = origin)
                RuntimeLogger.log("GestureExecutionAuthority gesture completed actionId=$actionId", "SMART_ASSIST")
                val curr = currentActionTelemetry
                if (curr != null && curr.actionId == actionId) {
                    val updated = curr.copy(
                        gestureCompleted = true,
                        gestureCancelled = false,
                        gestureFailed = false
                    )
                    updateTelemetryMap(updated)
                }
                callback?.onCompleted(gestureDescription)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                DispatcherDesyncGuard.noteGestureCancelled(System.currentTimeMillis())
                TouchSourceDiscriminator.completeDispatch(actionId, System.currentTimeMillis())
                emitTouchTrace(actionId, traceSeq, state = "cancelled", reason = "callback", backend = lastBackendUsed, evidence = "callback", sourceName = traceSource, origin = origin)
                RuntimeLogger.log("GestureExecutionAuthority gesture cancelled actionId=$actionId; cancelling outcome verification", "SMART_ASSIST")
                ActionOutcomeVerifier.cancelDispatch(actionId)
                notifyRejected(actionId, "os-cancelled")
                val curr = currentActionTelemetry
                if (curr != null && curr.actionId == actionId) {
                    val updated = curr.copy(
                        gestureCompleted = false,
                        gestureCancelled = true,
                        gestureFailed = true
                    )
                    updateTelemetryMap(updated)
                }
                callback?.onCancelled(gestureDescription)
            }
        }

        val effectiveSource = source ?: ExecutionSource.SMART_ASSIST
        val nowMs = System.currentTimeMillis()
        // G2 — NEVER INJECT OVER A LIVE FINGER for background/evdev gestures.
        // Explicit Overlay Button-Hub taps (`bypassOverFinger = true`) represent the user's own
        // direct button press on our touchable overlay pad (their left thumb may hold the stick)
        // and carry their own direct user authorization.
        if (!bypassOverFinger && PhysicalTouchState.isDown(nowMs)) {
            rejected.incrementAndGet()
            rejectedOverFinger.incrementAndGet()
            lastRejectReason = "over-finger"
            notifyRejected(actionId, "over-finger")
            if (nowMs - lastOverFingerLogMs >= 1_000L) {
                lastOverFingerLogMs = nowMs
                RuntimeLogger.log(
                    "Gesture blocked: finger down (source=$effectiveSource count=${rejectedOverFinger.get()} "
                        + PhysicalTouchState.snapshot(nowMs) + ") "
                        + "GestureExecutionAuthority.kt over-finger gate",
                    "SMART_ASSIST"
                )
            }
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "over-finger", backend = "none", evidence = "none", sourceName = traceSource, origin = origin)
            return false
        }
        val liftAgeMs = nowMs - PhysicalTouchState.lastLiftMs()
        if (!bypassOverFinger && PhysicalTouchState.state(nowMs) == PhysicalTouchState.Touch.UP
            && PhysicalTouchState.lastLiftMs() != 0L && liftAgeMs in 0 until HOLD_OFF_AFTER_LIFT_MS) {
            rejected.incrementAndGet()
            rejectedHoldOff.incrementAndGet()
            lastRejectReason = "hold-off"
            notifyRejected(actionId, "hold-off")
            if (nowMs - lastHoldOffLogMs >= 1_000L) {
                lastHoldOffLogMs = nowMs
                RuntimeLogger.log(
                    "Gesture blocked: hold-off ${liftAgeMs}ms after lift (source=$effectiveSource count=${rejectedHoldOff.get()}) "
                        + "GestureExecutionAuthority.kt hold-off gate",
                    "SMART_ASSIST"
                )
            }
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "hold-off", backend = "none", evidence = "none", sourceName = traceSource, origin = origin)
            return false
        }

        val authLeg = if (bypassOverFinger) "overlay-button-hub" else PerSourceTouchPolicy.authorizationLeg(effectiveSource)
        if (authLeg == "none") {
            rejected.incrementAndGet()
            rejectedTouchGate.incrementAndGet()
            lastRejectReason = "touch-gate"
            notifyRejected(actionId, "touch-gate")
            if (nowMs - lastTouchGateLogMs >= 1_000L) {
                lastTouchGateLogMs = nowMs
                RuntimeLogger.log(
                    "Gesture blocked: no active user touch "
                        + "(source=$effectiveSource, count=${rejectedTouchGate.get()} "
                        + "isTouching=${UserTouchState.isTouching()} "
                        + PhysicalTouchState.snapshot(nowMs) + " "
                        + "shellBound=${ShizukuShellExecutor.isShellServiceBound()}) "
                        + "GestureExecutionAuthority.kt dispatch gate",
                    "SMART_ASSIST"
                )
            }
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "touch-gate", backend = "none", evidence = "none", sourceName = traceSource, origin = origin)
            return false
        }

        // Phase 1 piece 2 — ExecutionAuthority backends, least-privileged
        // first. Backend 1 (Accessibility dispatchGesture, as today) is
        // attempted first; backend 3 (binder injection,
        // ShellBinderBackend) runs when backend 1 fails; backend 2
        // (shell input via the Shizuku executor) runs ONLY when backends
        // 1 and 3 both fail. Backend 2 is the SLOW path by measurement
        // (114–281ms/call on Ed's phone) and has no delivery callback —
        // see ShellInputBackend for the limits. The gates above (package
        // deny, game foreground, UiExecutionGate, per-source touch gate)
        // stay in front of ALL backends: shell input does not check
        // the foreground package.
        // TOUCHSOURCE-DISCRIMINATOR (Phase 0 #1): capture the dispatch
        // start so the window covers the whole live gesture.
        val dispatchStartMs = System.currentTimeMillis()
        var backendUsed = ShellInputBackend.BACKEND_ACCESSIBILITY
        var osAccepted = false
        var gestureDone = false
        var evidence = ShellInputBackend.EVIDENCE_ACCESSIBILITY_CALLBACK
        var b1Threw: Exception? = null
        try {
            val b1Result = service.dispatchGesture(gesture, wrappedCallback, handler)
            // SPLENDOR_F31_EVIDENCE: dispatch boundary state for every attempt.
            // shellBound + authLeg are logged here so an accepted dispatch
            // can be correlated with the shell state and the authorising
            // leg at that instant (verifier follow-up: the rejection line
            // already carries shellBound, this line did not).
            RuntimeLogger.log(
                "dispatchGesture result=$b1Result actionId=$actionId "
                    + "source=$effectiveSource "
                    + "authLeg=$authLeg "
                    + "shellBound=${ShizukuShellExecutor.isShellServiceBound()} "
                    + "isTouching=${UserTouchState.isTouching()} "
                    + PhysicalTouchState.snapshot() + " "
                    + matchStateSnapshot(System.currentTimeMillis()) + " "
                    + "GestureExecutionAuthority.kt dispatchGesture boundary",
                "SMART_ASSIST"
            )
            if (b1Result) {
                accepted.incrementAndGet()
                backend1Accepted.incrementAndGet()
                // Anchor outcome verification to actual dispatch boundary
                ActionOutcomeVerifier.confirmDispatch(actionId)
                // TOUCHSOURCE-DISCRIMINATOR (Phase 0 #1): register the
                // dispatch window. Only on result==true — a rejected
                // dispatch never becomes a live gesture.
                TouchSourceDiscriminator.registerDispatch(actionId, dispatchStartMs)
                osAccepted = true
            }
        } catch (e: Exception) {
            b1Threw = e
            backend1Exceptions.incrementAndGet()
            // CAPTUREFIX-3: name the refusing gate for the BUS_DISPATCH
            // reason field. (The value is overwritten with
            // "shell-failed" below if backend 2 also fails; the
            // backend-1 reason is in the BACKEND_FALLBACK line.)
            lastRejectReason = "exception"
            RuntimeLogger.log(
                "Gesture execution failed origin=$origin, actionId=$actionId: ${e.message}",
                "SMART_ASSIST"
            )
        }

        var result = osAccepted
        if (!osAccepted) {
            // Phase 1 piece 4 — backend 3 (binder injection) is tried
            // BEFORE backend 2: it is the fast path (no fork per gesture;
            // binder round-trips only), while backend 2 (shell `input`)
            // measured 114–281ms/call and stays the last resort. The
            // fallback announces itself (this log line plus the snapshot
            // counters), read by the control-room activities.
            backendFallbacks.incrementAndGet()
            val fallbackReason = if (b1Threw != null) "exception" else "dispatch-false"
            lastFallbackReason = fallbackReason
            val binder = ShellBinderBackend.dispatch(service, gesture)
            RuntimeLogger.log(
                "BACKEND_FALLBACK backend=SHELL_BINDER actionId=$actionId "
                    + "reason=$fallbackReason "
                    + "binderOk=${binder.ok} binderExit=${binder.exitCode} binderReason=${binder.reason} "
                    + "binderMs=${binder.durationMs}",
                "SMART_ASSIST"
            )
            if (binder.ok) {
                accepted.incrementAndGet()
                backend3Accepted.incrementAndGet()
                backendUsed = ShellBinderBackend.BACKEND_NAME
                evidence = ShellBinderBackend.EVIDENCE_SHELL_BINDER_RESULT
                osAccepted = true
                gestureDone = true
                result = true
                // confirmDispatch decision (piece 4): the binder boolean is
                // a real delivery signal — the inputflinger accepted the
                // event for dispatch to the focused window — so it anchors
                // confirmDispatch like dispatchGesture's result==true.
                // Stronger than shell exit-0 (SHELL_EXIT_0_WEAK), weaker
                // than the accessibility callback (no OS gesture
                // lifecycle); the frame-effect compare remains the arbiter.
                ActionOutcomeVerifier.confirmDispatch(actionId)
                // Timer-based close: binder injection has no completion
                // callback, so the dispatch window closes on a timer
                // (stroke duration + guard margin), exactly as backend 2.
                TouchSourceDiscriminator.registerDispatchWithTimer(
                    actionId, dispatchStartMs, ShellInputBackend.gestureDurationMs(gesture)
                )
                // Release the SAAE dispatch latch via the existing
                // callback path: the inject returning IS the gesture
                // completing (synchronous injection).
                try {
                    wrappedCallback.onCompleted(gesture)
                } catch (_: Throwable) {
                }
            }
        }
        if (!osAccepted) {
            // Backend 1 and backend 3 both failed — fall back to
            // backend 2, the last resort. The fallback announces
            // itself: this log line plus the snapshot counters
            // (backendFallbacks / lastBackendUsed / lastFallbackReason),
            // read by the control-room activities. (backendFallbacks
            // was already incremented in the backend-3 block above —
            // one increment per backend-1 failure.)
            val shell = ShellInputBackend.dispatch(service, gesture)
            val fallbackReason = if (b1Threw != null) "exception" else "dispatch-false"
            lastFallbackReason = fallbackReason
            RuntimeLogger.log(
                "BACKEND_FALLBACK backend=SHELL_INPUT actionId=$actionId "
                    + "reason=$fallbackReason "
                    + "shellOk=${shell.ok} shellExit=${shell.exitCode} shellReason=${shell.reason} "
                    + "shellMs=${shell.durationMs}",
                "SMART_ASSIST"
            )
            if (shell.ok) {
                accepted.incrementAndGet()
                backend2Accepted.incrementAndGet()
                backendUsed = ShellInputBackend.BACKEND_NAME
                evidence = ShellInputBackend.EVIDENCE_SHELL_EXIT_0_WEAK
                osAccepted = true
                gestureDone = true
                result = true
                // confirmDispatch decision (option A — recorded in
                // DIFF_SUMMARY): exit-0 counts as "dispatched" so the
                // frame-effect compare still judges the outcome. The
                // evidence kind above is the "say so": a shell exit
                // code is weaker than a callback, and the verdict
                // comes from the frame effect, not from this claim.
                ActionOutcomeVerifier.confirmDispatch(actionId)
                // Timer-based close: shell input has no completion
                // callback, so the dispatch window closes on a timer
                // (stroke duration + guard margin). The wrapped
                // callback fired below ALSO closes the window; the
                // second close of the same window is harmless.
                TouchSourceDiscriminator.registerDispatchWithTimer(
                    actionId, dispatchStartMs, ShellInputBackend.gestureDurationMs(gesture)
                )
                // Release the SAAE dispatch latch via the existing
                // callback path: the shell command returning IS the
                // gesture completing (`input` injects synchronously).
                // Firing it here releases the latch at shell-return
                // time (~172ms mean), inside the 250ms latch budget;
                // the bus loop's stuck-grace force-release stays as
                // the backstop for a lost callback. The latch itself
                // is backend-agnostic, so no SAAE change was needed.
                try {
                    wrappedCallback.onCompleted(gesture)
                } catch (_: Throwable) {
                }
            } else {
                if (b1Threw != null) {
                    failed.incrementAndGet()
                } else {
                    rejected.incrementAndGet()
                }
                // AGENT PROMOTION (piece 1): reason histogram counts both
                // terminal paths (rejected + failed/exception).
                rejectedShellFailed.incrementAndGet()
                lastRejectReason = "shell-failed"
                notifyRejected(actionId, "shell-failed")
                emitTouchTrace(actionId, traceSeq, state = "failed", reason = "shell-failed", backend = backendUsed, evidence = evidence, sourceName = traceSource, origin = origin)
            }
        }

        val telemetry = ActionTelemetry(
            actionId = actionId,
            engine = origin,
            contributor = origin,
            actionClass = "TOUCH_GESTURE",
            intent = "DYNAMIC_STROBE_INJECTION",
            requestCreated = lastUpdatedMs,
            busAccepted = busAcceptedParam,
            busConsumed = busConsumedParam,
            backendSelected = backendUsed,
            backendInvoked = true,
            osDispatchAccepted = osAccepted,
            gestureCompleted = gestureDone,
            gestureCancelled = false,
            gestureFailed = !result,
            effectObserved = false,
            effectNotObserved = false,
            dispatchEvidence = evidence
        )
        updateTelemetryMap(telemetry)

        try {
            com.assistant.events.GameplayEventHub.emit(
                if (result) "dispatch-accepted" else "dispatch-rejected",
                "origin=$origin,actionId=$actionId"
            )
        } catch (_: Throwable) {
        }
        lastAccepted = result
        lastBackendUsed = backendUsed
        return result
    }

    fun executionRuntimeSnapshot(): Map<String, Any> = mapOf(
        "requested" to requested.get(),
        "accepted" to accepted.get(),
        "rejected" to rejected.get(),
        "failed" to failed.get(),
        "backend1Accepted" to backend1Accepted.get(),
        "backend2Accepted" to backend2Accepted.get(),
        "backend3Accepted" to backend3Accepted.get(),
        "backendFallbacks" to backendFallbacks.get(),
        "backend1Exceptions" to backend1Exceptions.get(),
        // AGENT PROMOTION (piece 1): per-reason rejection histogram for
        // the agent's AuditExecution — which leg refused, not just how many.
        "rejectedByReason" to mapOf(
            "package-deny" to rejectedPackageDeny.get(),
            "game-not-foreground" to rejectedGameNotForeground.get(),
            "injection-locked" to rejectedInjectionLocked.get(),
            "match-state" to rejectedMatchState.get(),
            "ui-gate-blocked" to rejectedUiGateBlocked.get(),
            "desync-guard" to rejectedDesyncGuard.get(),
            "touch-gate" to rejectedTouchGate.get(),
            "over-finger" to rejectedOverFinger.get(),
            "hold-off" to rejectedHoldOff.get(),
            "shell-failed" to rejectedShellFailed.get()
        ),
        "lastBackendUsed" to lastBackendUsed,
        "lastFallbackReason" to lastFallbackReason,
        "lastOrigin" to lastOrigin,
        "lastAccepted" to lastAccepted,
        "lastUpdatedMs" to lastUpdatedMs,
        "lastActionTelemetry" to (lastActionTelemetry ?: emptyMap<String, Any>())
    )

    fun reset() {
        requested.set(0L)
        accepted.set(0L)
        rejected.set(0L)
        failed.set(0L)
        backend1Accepted.set(0L)
        backend2Accepted.set(0L)
        backend3Accepted.set(0L)
        backendFallbacks.set(0L)
        backend1Exceptions.set(0L)
        rejectedPackageDeny.set(0L)
        rejectedGameNotForeground.set(0L)
        rejectedInjectionLocked.set(0L)
        rejectedMatchState.set(0L)
        rejectedUiGateBlocked.set(0L)
        rejectedDesyncGuard.set(0L)
        rejectedTouchGate.set(0L)
        rejectedOverFinger.set(0L)
        rejectedHoldOff.set(0L)
        rejectedShellFailed.set(0L)
        lastBackendUsed = ShellInputBackend.BACKEND_ACCESSIBILITY
        lastFallbackReason = "none"
        currentActionTelemetry = null
        lastActionTelemetry = null
        lastOrigin = "none"
        lastAccepted = false
        lastUpdatedMs = 0L
        lastGateDenyReason = null
    }
}

/* ========
GoalDetectionResult
======== */
