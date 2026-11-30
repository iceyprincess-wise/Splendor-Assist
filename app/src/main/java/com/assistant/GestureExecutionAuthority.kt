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
            return false
        }
        // FINAL EXECUTION GATE: preserve own-UI and central foreground policy checks.
        if (!com.assistant.VisionTrust.isGameForeground()) {
            com.assistant.diagnostic.RuntimeLogger.log("GestureExecutionAuthority rejected: game not foreground", "SMART_ASSIST")
            // F37-D2: was a silent return — deaths invisible in EXEC.
            rejected.incrementAndGet()
            return false
        }

        requested.incrementAndGet()
        lastOrigin = origin
        lastUpdatedMs = System.currentTimeMillis()

        val gateBlocked = com.assistant.execution.UiExecutionGate.blocked()
        DispatcherDesyncGuard.noteGateState(gateBlocked, System.currentTimeMillis())
        DispatcherDesyncGuard.noteTouchSample(UserTouchState.isTouching(), System.currentTimeMillis())
        if (gateBlocked) {
            // SPLENDOR_P11_D01: was a silent discard — requested was counted
            // but neither accepted nor rejected, so execution counters
            // under-reported rejections.
            rejected.incrementAndGet()
            RuntimeLogger.log("GestureExecutionAuthority rejected: UiExecutionGate blocked", "SMART_ASSIST")
            return false
        }
        if (!DispatcherDesyncGuard.mayDispatch(System.currentTimeMillis())) {
            rejected.incrementAndGet()
            lastRejectReason = DispatcherDesyncGuard.REJECT_REASON
            RuntimeLogger.log("GestureExecutionAuthority rejected: desync guard", "SMART_ASSIST")
            return false
        }
        val actionId = actionIdParam ?: createCorrelationId()

        val wrappedCallback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                // TOUCHSOURCE-DISCRIMINATOR (Phase 0 #1): close the dispatch
                // window so touch events arriving after our gesture ends are
                // no longer attributed to us (guard margin still applies).
                TouchSourceDiscriminator.completeDispatch(actionId, System.currentTimeMillis())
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
        // not global. KEEPER/INTERCEPTION are autonomous (unless the user
        // revoked autonomy via the ModMenu switch); SMART_ASSIST/STUTTER
        // and undeclared sources always require touch. Touch signal is
        // isUserTouchAuthorizing() (Split-boolean piece, Phase 0 #2) — the
        // 500 ms post-lift retention and 5 s stuck-true cap apply.
        // Phase 1 piece 3: the gate now consults
        // isAuthorizationSatisfied() — the shell backend's own
        // authorization (executor READY + service bound) satisfies the
        // touch requirement when the live signal is starved. With the
        // shell backend unavailable this is exactly the old condition.
        val effectiveSource = source ?: ExecutionSource.SMART_ASSIST
        if (!PerSourceTouchPolicy.isAuthorizationSatisfied(effectiveSource)) {
            RuntimeLogger.log(
                "Gesture blocked: no active user touch "
                    + "(source=$effectiveSource, "
                    + "isTouching=${UserTouchState.isTouching()}) "
                    + "GestureExecutionAuthority.kt dispatch gate",
                "SMART_ASSIST"
            )
            // SPLENDOR_F33_GATE_COUNTERS: refusals were invisible in EXEC counters.
            rejected.incrementAndGet()
            // CAPTUREFIX-3: name the refusing gate for the BUS_DISPATCH
            // reason field.
            lastRejectReason = "touch-gate"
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
            RuntimeLogger.log(
                "dispatchGesture result=$b1Result actionId=$actionId "
                    + "source=$effectiveSource "
                    + "isTouching=${UserTouchState.isTouching()} "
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
                // Terminal reason: both backends failed. The backend-1
                // reason is in the BACKEND_FALLBACK line above.
                lastRejectReason = "shell-failed"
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
