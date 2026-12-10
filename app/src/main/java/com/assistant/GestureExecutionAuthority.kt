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
    private const val MATCH_STATE_MAX_AGE_MS = 10_000L

    private fun isLiveMatchPlay(nowMs: Long): Boolean {
        // OCR-ONLY GATE (Manual Match switch removed 2026-12-06, Ed):
        // the engine is pre-warmed before the match; the full engine
        // is active when OCR detects the match. A live KNOWN state
        // with a live phase (EARLY/MID/LATE) plus a fresh TRUSTED
        // frame is live play — no manual bypass exists any more.
        // FULLTIME is denied on this path (minute >= 90 maps to
        // FULLTIME, so live stoppage-time play is denied too — known
        // v1 cost).
        val frame = try { FrameAssembler.current() } catch (_: Throwable) { null }
        val state = try { MatchStateEngine.current() } catch (_: Throwable) { return false }
        if (!state.known) return false
        if (state.phase != MatchPhase.EARLY && state.phase != MatchPhase.MID &&
            state.phase != MatchPhase.LATE) return false
        if (frame == null) return false
        if (!frame.trusted) return false
        if (nowMs - frame.timestampMs > MATCH_STATE_MAX_AGE_MS) return false
        // OCR page-gate (Ed 2026-12-06, FULL gate): the game plan page must
        // have armed the gate after the last FULLTIME flip.
        val gateDeny = try { GamePlanGate.denyReason(MatchStateEngine.lastFulltimeMs()) }
            catch (_: Throwable) { "not-armed" }
        if (gateDeny != null) {
            logGateDeny(gateDeny, nowMs)
            return false
        }
        return true
    }

    // G5: hard injection lock. Mod Menu open OR a manual Train session
    // armed. Null OverlayService instance reads "menu closed": the menu
    // can only exist while the service instance exists. This is the ONE
    // lock — the Trainer agent's separate "trainer-armed" reject was a
    // duplicate of this and is NOT added separately. injectionLockLeg()
    // names the leg for the reject line: the v342 log's 151 locks carry
    // no leg, so the next session can tell menu from trainer.
    private fun injectionLockLeg(): String {
        try { if (OverlayService.isModMenuOpen()) return "mod-menu" } catch (_: Throwable) { }
        try { if (ControlMappingTrainer.isManualTrainArmed()) return "trainer-armed" } catch (_: Throwable) { }
        return "none"
    }

    private fun isInjectionLocked(): Boolean = injectionLockLeg() != "none"

    // EXEC-0 FIX (piece #159): the G4 gate was a black box — its computed
    // state was never logged anywhere (MatchStateEngine named 0 times in
    // the v341 logs). Every TOUCH_TRACE now carries the gate inputs, and
    // the G4 rejection line carries them too. Fail-safe: any read failure
    // yields "matchState=unavailable", never a throw on the dispatch path.
    // OCR page-gate (Ed 2026-12-06): throttled GATE_DENY log + the last
    // deny reason for the snapshot leg. At most one line per 5 s per
    // reason; the reason var itself always tracks the latest denial.
    @Volatile private var lastGateDenyLogMs = 0L
    private var lastGateDenyReason: String? = null

    private fun logGateDeny(reason: String, nowMs: Long) {
        val sameReason = reason == lastGateDenyReason
        lastGateDenyReason = reason
        if (sameReason && nowMs - lastGateDenyLogMs < 5_000L) return
        lastGateDenyLogMs = nowMs
        try { RuntimeLogger.log("GATE_DENY reason=$reason", "GATE") } catch (_: Throwable) { }
    }

    private fun matchStateSnapshot(nowMs: Long): String {
        return try {
            val s = MatchStateEngine.current()
            val upd = try { MatchStateEngine.lastUpdateMs() } catch (_: Throwable) { 0L }
            val f = try { FrameAssembler.current() } catch (_: Throwable) { null }
            val gateArmed = try { GamePlanGate.armedSince(MatchStateEngine.lastFulltimeMs()) } catch (_: Throwable) { false }
            val gateArmedAt = try { GamePlanGate.armedAtMs() } catch (_: Throwable) { -1L }
            "matchKnown=${s.known} matchPhase=${s.phase} matchMinute=${s.minute} " +
                "matchScore=${s.scoreFor}-${s.scoreAgainst} matchAgeMs=${if (upd > 0L) nowMs - upd else -1} " +
                "frameTrusted=${f?.trusted ?: false} frameAgeMs=${if (f != null) nowMs - f.timestampMs else -1} " +
                "gateArmed=$gateArmed gateArmedAtMs=$gateArmedAt gateDeny=${lastGateDenyReason ?: "none"}"
        } catch (_: Throwable) { "matchState=unavailable" }
    }

    // Logger trace: one TOUCH_TRACE record per gesture, on the existing
    // RuntimeLogger SMART_ASSIST sink (no new logger). Emitted exactly
    // once per gesture: a refusal return, the wrapped-callback outcome,
    // or the terminal all-backends-failed branch. touchOverlap is the
    // physical finger: PhysicalTouchState at emit time; appGestureActive
    // is whether OUR dispatch window is live (the ghost-touch
    // discriminator's own signal). uptimeMs is the call-site clock for
    // correlating against the input-dispatcher timeline. seq reuses the
    // requested counter (one per execute() call); actionId is the join key.
    private fun emitTouchTrace(actionId: String, seq: Long, state: String, reason: String, backend: String, evidence: String, sourceName: String) {
        val now = System.currentTimeMillis()
        try {
            RuntimeLogger.log(
                "TOUCH_TRACE actionId=$actionId seq=$seq state=$state reason=$reason " +
                "engine=$lastOrigin source=$sourceName " +
                "touchOverlap=${PhysicalTouchState.state(now)} touchAuthorizing=${UserTouchState.isUserTouchAuthorizing()} " +
                "appGestureActive=${TouchSourceDiscriminator.isAppGestureActive(now)} " +
                "backend=$backend evidence=$evidence " +
                matchStateSnapshot(now) + " " +
                "tsMs=$now uptimeMs=${SystemClock.uptimeMillis()}",
                "SMART_ASSIST"
            )
        } catch (_: Throwable) { }
    }

    fun execute(
        service: AccessibilityService,
        gesture: GestureDescription,
        callback: AccessibilityService.GestureResultCallback? = null,
        handler: Handler? = null,
        origin: String = "unattributed",
        // Phase 0 #3 (PerSourceTouchPolicy): the dispatch source, for the
        // per-source touch gate. Null = undeclared (fail-closed: treated as
        // SMART_ASSIST, which requires touch). SAAE passes request.source;
        // legacy callers that don't pass it get the fail-closed default.
        source: ExecutionSource? = null,
        actionIdParam: String? = null,
        busAcceptedParam: Boolean = false,
        busConsumedParam: Boolean = false
    ): Boolean {
        // F49 hard package deny: FORCE_ON cannot authorize gestures outside the game package.
        if (!com.assistant.VisionTrust.isExecutionPackageAllowed()) {
            com.assistant.diagnostic.RuntimeLogger.log("GestureExecutionAuthority rejected: package deny gate", "SMART_ASSIST")
            // F37-D2: was a silent return — deaths invisible in EXEC.
            rejected.incrementAndGet()
            rejectedPackageDeny.incrementAndGet()
            emitTouchTrace(actionId = "none", seq = -1L, state = "rejected", reason = "package-deny", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name)
            return false
        }
        // FINAL EXECUTION GATE: preserve own-UI and central foreground policy checks.
        if (!com.assistant.VisionTrust.isGameForeground()) {
            com.assistant.diagnostic.RuntimeLogger.log("GestureExecutionAuthority rejected: game not foreground", "SMART_ASSIST")
            // F37-D2: was a silent return — deaths invisible in EXEC.
            rejected.incrementAndGet()
            rejectedGameNotForeground.incrementAndGet()
            emitTouchTrace(actionId = "none", seq = -1L, state = "rejected", reason = "game-not-foreground", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name)
            return false
        }
        // G5: injection lock BEFORE every backend (accessibility, binder,
        // shell) — a ghost tap while the menu is open or the Trainer is
        // armed would corrupt training / tap menu controls.
        if (isInjectionLocked()) {
            rejected.incrementAndGet()
            rejectedInjectionLocked.incrementAndGet()
            lastRejectReason = "injection-locked"
            RuntimeLogger.log("GestureExecutionAuthority rejected: injection locked (leg=${injectionLockLeg()}; Mod Menu open or Trainer armed)", "SMART_ASSIST")
            emitTouchTrace(actionId = "none", seq = -1L, state = "rejected", reason = "injection-locked", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name)
            return false
        }
        // G4: match-state allowlist, deny-by-default. Menus, Settings,
        // Button Config, loading and pre-HUD kickoff have no fresh
        // score+minute parse and are denied here.
        if (!isLiveMatchPlay(System.currentTimeMillis())) {
            rejected.incrementAndGet()
            rejectedMatchState.incrementAndGet()
            lastRejectReason = "match-state"
            RuntimeLogger.log("GestureExecutionAuthority rejected: not live match play (no fresh known match state) " + matchStateSnapshot(System.currentTimeMillis()), "SMART_ASSIST")
            emitTouchTrace(actionId = "none", seq = -1L, state = "rejected", reason = "match-state", backend = "none", evidence = "none", sourceName = (source ?: ExecutionSource.SMART_ASSIST).name)
            return false
        }

        requested.incrementAndGet()
        lastOrigin = origin
        lastUpdatedMs = System.currentTimeMillis()
        // TOUCH_TRACE: actionId hoisted above the gates so refusals get an
        // ID too; traceSeq reuses the requested counter — no new counter.
        val actionId = actionIdParam ?: createCorrelationId()
        val traceSeq = requested.get()
        val traceSource = (source ?: ExecutionSource.SMART_ASSIST).name

        val gateBlocked = com.assistant.execution.UiExecutionGate.blocked()
        DispatcherDesyncGuard.noteGateState(gateBlocked, System.currentTimeMillis())
        DispatcherDesyncGuard.noteTouchSample(UserTouchState.isTouching(), System.currentTimeMillis())
        if (gateBlocked) {
            // SPLENDOR_P11_D01: was a silent discard — requested was counted
            // but neither accepted nor rejected, so execution counters
            // under-reported rejections.
            rejected.incrementAndGet()
            rejectedUiGateBlocked.incrementAndGet()
            RuntimeLogger.log("GestureExecutionAuthority rejected: UiExecutionGate blocked", "SMART_ASSIST")
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "ui-gate-blocked", backend = "none", evidence = "none", sourceName = traceSource)
            return false
        }
        if (!DispatcherDesyncGuard.mayDispatch(System.currentTimeMillis())) {
            rejected.incrementAndGet()
            rejectedDesyncGuard.incrementAndGet()
            lastRejectReason = DispatcherDesyncGuard.REJECT_REASON
            RuntimeLogger.log("GestureExecutionAuthority rejected: desync guard", "SMART_ASSIST")
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "desync-guard", backend = "none", evidence = "none", sourceName = traceSource)
            return false
        }
        val wrappedCallback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                // TOUCHSOURCE-DISCRIMINATOR (Phase 0 #1): close the dispatch
                // window so touch events arriving after our gesture ends are
                // no longer attributed to us (guard margin still applies).
                TouchSourceDiscriminator.completeDispatch(actionId, System.currentTimeMillis())
                emitTouchTrace(actionId, traceSeq, state = "completed", reason = "callback", backend = lastBackendUsed, evidence = "callback", sourceName = traceSource)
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
                // TOUCHSOURCE-DISCRIMINATOR (Phase 0 #1): close the dispatch
                // window on cancel too — a cancelled gesture is no longer
                // live, and its events must not be attributed to us.
                TouchSourceDiscriminator.completeDispatch(actionId, System.currentTimeMillis())
                emitTouchTrace(actionId, traceSeq, state = "cancelled", reason = "callback", backend = lastBackendUsed, evidence = "callback", sourceName = traceSource)
                RuntimeLogger.log("GestureExecutionAuthority gesture cancelled actionId=$actionId; cancelling outcome verification", "SMART_ASSIST")
                ActionOutcomeVerifier.cancelDispatch(actionId)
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

        // Phase 0 #3 (PerSourceTouchPolicy): the touch gate is per-source,
        // not global. GOALKEEPER/INTERCEPTION are autonomous ONLY while the
        // ModMenu keeper-autonomy switch is ON; SMART_ASSIST/STUTTER and
        // undeclared sources always require a LIVE authorizing touch.
        // Live rule (G3, v341): authorisation is
        // PerSourceTouchPolicy.authorizationLeg() — "exempt" (autonomous
        // source), "touch-authorizing" (isUserTouchAuthorizing(): 500 ms
        // post-lift retention, 5 s stuck-true cap), or "post-lift"
        // (200..2000 ms after a lift, from the real finger signal in
        // PhysicalTouchState.lastLiftMs()). Shell availability no longer
        // authorises anything: the old leg 3 (a bound Shizuku shell
        // satisfies the touch requirement) is DELETED. A bound shell is a
        // setup-time fact, not a live "user is touching" signal, and
        // whether it explained the fx0x 10:27 dispatches is UNVERIFIED —
        // the gate log now records shellBound + the authorising leg so
        // the next session can settle it.
        val effectiveSource = source ?: ExecutionSource.SMART_ASSIST
        // Capture the authorising leg once: it is the gate decision and
        // the value logged on the dispatch-boundary line, so the two
        // can never disagree by re-evaluating a time-dependent signal.
        val authLeg = PerSourceTouchPolicy.authorizationLeg(effectiveSource)
        if (authLeg == "none") {
            RuntimeLogger.log(
                "Gesture blocked: no active user touch "
                    + "(source=$effectiveSource, "
                    + "isTouching=${UserTouchState.isTouching()} "
                    + PhysicalTouchState.snapshot() + " "
                    + "shellBound=${ShizukuShellExecutor.isShellServiceBound()}) "
                    + "GestureExecutionAuthority.kt dispatch gate",
                "SMART_ASSIST"
            )
            // SPLENDOR_F33_GATE_COUNTERS: refusals were invisible in EXEC counters.
            rejected.incrementAndGet()
            rejectedTouchGate.incrementAndGet()
            // CAPTUREFIX-3: name the refusing gate for the BUS_DISPATCH
            // reason field.
            lastRejectReason = "touch-gate"
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "touch-gate", backend = "none", evidence = "none", sourceName = traceSource)
            return false
        }

        // G2 — NEVER INJECT OVER A LIVE FINGER. Keeper autonomy means "may
        // fire when the user is NOT touching", never "may fire over a live
        // finger". This check runs for EVERY source (including autonomous
        // GOALKEEPER/INTERCEPTION) and in front of EVERY backend. It is a
        // DROP, not a queue: execute() is synchronous boolean, and the
        // per-frame bus re-offers the action next frame (UNVERIFIED that
        // every caller retries — acceptance check A5).
        val nowMs = System.currentTimeMillis()
        if (PhysicalTouchState.isDown(nowMs)) {
            rejected.incrementAndGet()
            rejectedOverFinger.incrementAndGet()
            lastRejectReason = "over-finger"
            RuntimeLogger.log(
                "Gesture blocked: finger down (source=$effectiveSource "
                    + PhysicalTouchState.snapshot(nowMs) + ") "
                    + "GestureExecutionAuthority.kt over-finger gate",
                "SMART_ASSIST"
            )
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "over-finger", backend = "none", evidence = "none", sourceName = traceSource)
            return false
        }
        // Hold-off after lift: a finger that lifted <200 ms ago is still
        // settling (200 ms is inside the 150-250 ms brief; ~4 frames at the
        // 20 fps processed rate). UNKNOWN state has no lift time, so no
        // hold-off applies there — UNKNOWN keeper fire is the labelled
        // residual in G1.
        val liftAgeMs = nowMs - PhysicalTouchState.lastLiftMs()
        if (PhysicalTouchState.state(nowMs) == PhysicalTouchState.Touch.UP
            && PhysicalTouchState.lastLiftMs() != 0L && liftAgeMs in 0..200L) {
            rejected.incrementAndGet()
            rejectedHoldOff.incrementAndGet()
            lastRejectReason = "hold-off"
            RuntimeLogger.log(
                "Gesture blocked: hold-off ${liftAgeMs}ms after lift (source=$effectiveSource) "
                    + "GestureExecutionAuthority.kt hold-off gate",
                "SMART_ASSIST"
            )
            emitTouchTrace(actionId, traceSeq, state = "rejected", reason = "hold-off", backend = "none", evidence = "none", sourceName = traceSource)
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
                // Terminal reason: both backends failed. The backend-1
                // reason is in the BACKEND_FALLBACK line above.
                lastRejectReason = "shell-failed"
                emitTouchTrace(actionId, traceSeq, state = "failed", reason = "shell-failed", backend = backendUsed, evidence = evidence, sourceName = traceSource)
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
    }
}

/* ========
GoalDetectionResult
======== */
