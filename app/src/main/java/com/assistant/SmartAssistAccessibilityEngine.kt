package com.assistant

// F49_PATCH_V1

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.accessibility.AccessibilityEvent
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionSource
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.AccessibilitySurvivalEngine

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class SmartAssistAccessibilityEngine : AccessibilityService() {

    companion object {
        @Volatile
        var globalInstance: SmartAssistAccessibilityEngine? = null
        @Volatile
        var isDispatching = false

        // A11Y-FLOW (watchdog): arrival stamps — the ONLY in-app record
        // of when an accessibility event last arrived. Nothing else in
        // the repo tracks event flow (G1/survival measure bind state,
        // not events).
        @Volatile
        var lastAccessibilityEventMs = 0L
        @Volatile
        var lastTouchInteractionMs = 0L

        @Volatile
        private var dispatchStartedMs = 0L
        @Volatile
        private var dispatchingPriority = Int.MIN_VALUE
        // No68-H-D2: dispatchingSource removed — written on every dispatch,
        // never read anywhere (write-only field).
        val antiLatency = com.assistant.latency.EngineAntiLatency(
            engineName = "SmartAssistAccessibilityEngine",
            maxFrameAgeMs = 150L,
            maxComputeBudgetMs = 4f,
            emergencyExempt = true
        )

        private const val DISPATCH_LATCH_TIMEOUT_MS = 280L
        private const val LATCH_STUCK_GRACE_MS = 25L

        private fun latchStuck(): Boolean =
            isDispatching &&
                System.currentTimeMillis() - dispatchStartedMs > DISPATCH_LATCH_TIMEOUT_MS

        @Volatile
        private var serverTickRateMs = 16.6667f 
        
        private const val MIN_VISIBLE_DURATION_MS = 60L
        private const val MAX_SAFE_DURATION_MS = 240L
        private const val BUS_POLL_RATE_MS = 3L
        private const val BUS_IDLE_POLL_RATE_MS = 30L
        private const val DISPATCH_RATE_WINDOW_MS = 10_000L
    }

    @Volatile private var currentActionId: String? = null
    private var reportedStallActionId: String? = null
    @Volatile private var lastBusHeartbeatMs = 0L
    @Volatile private var lastBusIdleReason: String? = null
    @Volatile private var lastPreemptKey: String? = null
    @Volatile private var latchStuckSinceMs = 0L
    @Volatile private var pathClampLogged = false
    @Volatile var continuousJoystickStrokesEnabled: Boolean = true
    private val joystickStrokeController = ContinuousJoystickStrokeController()
    @Volatile private var activeContinuedStroke: GestureDescription.StrokeDescription? = null
    @Volatile private var lastContinuedEndX: Float = 0f
    @Volatile private var lastContinuedEndY: Float = 0f
    private val continuedReleaseRunnable = Runnable {
        releaseDanglingContinuedStroke()
    }

    private fun cancelContinuedReleaseTimer() {
        if (::busHandler.isInitialized) {
            try { busHandler.removeCallbacks(continuedReleaseRunnable) } catch (_: Throwable) { }
        }
    }

    private fun scheduleContinuedReleaseTimer() {
        if (!::busHandler.isInitialized) return
        try {
            busHandler.removeCallbacks(continuedReleaseRunnable)
            busHandler.postDelayed(continuedReleaseRunnable, 45L)
        } catch (_: Throwable) { }
    }

    private fun releaseDanglingContinuedStroke() {
        val prev = activeContinuedStroke ?: return
        activeContinuedStroke = null
        joystickStrokeController.reset()
        try {
            if (isDispatching) return
            if (com.assistant.execution.UiExecutionGate.blocked() || !VisionTrust.isGameForeground()) return
            val releasePath = Path().apply {
                moveTo(lastContinuedEndX, lastContinuedEndY)
                lineTo(lastContinuedEndX, lastContinuedEndY)
            }
            val finishStroke = prev.continueStroke(releasePath, 0L, 16L, false)
            val finishGesture = GestureDescription.Builder().addStroke(finishStroke).build()
            dispatchGesture(finishGesture, null, null)
        } catch (_: Throwable) { }
    }

    @Synchronized private fun completeDispatch(actionId: String) {
        if (currentActionId == actionId) releaseDispatch()
    }
    @Synchronized private fun releaseDispatch() {
        currentActionId?.let { CentralExecutionBus.complete(it) }
        currentActionId = null
        reportedStallActionId = null
        latchStuckSinceMs = 0L
        isDispatching = false
        if (CentralExecutionBus.pendingCount() > 0) {
            wakeBusConsumer()
        }
    }

    private lateinit var dispatcher: ActiveGestureController
    private lateinit var busHandler: Handler
    private lateinit var busThread: HandlerThread
    @Volatile private var busConsumerAlive = false

    private val windowDispatches = AtomicLong(0L)
    @Volatile private var windowStartMs = 0L

    private fun clampDispatchDuration(targetDuration: Long): Long {
        if (targetDuration <= 0L) return MIN_VISIBLE_DURATION_MS
        return max(MIN_VISIBLE_DURATION_MS, min(targetDuration, MAX_SAFE_DURATION_MS))
    }

    /**
     * Builds a clean, collinear ramp-and-hold path with zero perpendicular wobble:
     * Android's GestureDescription interpolates at constant arc-length speed. Moving straight
     * to the target rim/button followed by a tiny collinear terminal settle keeps the exact
     * intended animation angle so eFootball triggers crisp, noise-free built-in animations.
     */
    private fun generatePrecisionPath(startX: Float, startY: Float, endX: Float, endY: Float, screenWidth: Float = 0f, screenHeight: Float = 0f): Path {
        val path = Path()
        fun clampX(v: Float): Float = if (screenWidth > 0f) v.coerceIn(0f, screenWidth) else v.coerceAtLeast(0f)
        fun clampY(v: Float): Float = if (screenHeight > 0f) v.coerceIn(0f, screenHeight) else v.coerceAtLeast(0f)
        val safeStartX = clampX(startX)
        val safeStartY = clampY(startY)
        val safeEndX = clampX(endX)
        val safeEndY = clampY(endY)
        path.moveTo(safeStartX, safeStartY)

        if (safeStartX == safeEndX && safeStartY == safeEndY) {
            val tapHoldX = clampX(safeStartX + 1.0f)
            path.lineTo(tapHoldX, safeStartY)
            path.lineTo(safeStartX, safeStartY)
        } else {
            if (!pathClampLogged && (safeEndX != endX || safeEndY != endY || safeStartX != startX || safeStartY != startY)) {
                pathClampLogged = true
                try { com.assistant.diagnostic.RuntimeLogger.log("PATH_CLAMPED origStart=($startX,$startY) origEnd=($endX,$endY) clampedEnd=($safeEndX,$safeEndY) screen=${screenWidth.toInt()}x${screenHeight.toInt()}", "SMART_ASSIST") } catch (_: Throwable) {}
            }
            path.lineTo(safeEndX, safeEndY)
            val dx = safeEndX - safeStartX
            val dy = safeEndY - safeStartY
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist >= 6f) {
                val ux = dx / dist
                val uy = dy / dist
                val settleX = clampX(safeEndX + ux * 0.8f)
                val settleY = clampY(safeEndY + uy * 0.8f)
                path.lineTo(settleX, settleY)
                path.lineTo(safeEndX, safeEndY)
            }
        }
        return path
    }

    private fun recordDispatchForRate() {
        val now = System.currentTimeMillis()
        if (windowStartMs == 0L) windowStartMs = now
        windowDispatches.incrementAndGet()
        val elapsed = now - windowStartMs
        if (elapsed >= DISPATCH_RATE_WINDOW_MS) {
            val count = windowDispatches.getAndSet(0L)
            windowStartMs = now
            val perSecond = count * 1000f / elapsed.coerceAtLeast(1L)
            RuntimeLogger.execution(
                "DISPATCH_RATE",
                "actions=$count window=${elapsed}ms rate=${"%.1f".format(perSecond)}/s"
            )
        }
    }

    private fun isEmergencySource(source: ExecutionSource): Boolean =
        source == ExecutionSource.GOALKEEPER ||
            source == ExecutionSource.INTERCEPTION

    private fun hasEmergencyHead(): Boolean {
        val head = CentralExecutionBus.peekSource()
        return head != null && isEmergencySource(head)
    }

    @Volatile private var lastRejectReason = "none"

    private fun cancelTracking(actionId: String, reason: String) {
        try { ActionOutcomeVerifier.cancelDispatch(actionId) } catch (_: Throwable) { }
        try { RuntimePulseEngine.recordCancel(actionId.hashCode()) } catch (_: Throwable) { }
        try { GestureTimingFeedbackEngine.cancelSubmission(actionId) } catch (_: Throwable) { }
        try { com.assistant.latency.AntiLatencyHub.notifyActionCancelled(actionId, reason) } catch (_: Throwable) { }
    }

    fun executeDirectRequest(request: com.assistant.execution.ExecutionRequest): Boolean {
        lastRejectReason = "none"
        if (com.assistant.execution.UiExecutionGate.blocked()) {
            RuntimeLogger.log(
                "Direct dispatch blocked: UiExecutionGate blocked reason=${com.assistant.execution.UiExecutionGate.reason}",
                "SMART_ASSIST"
            )
            lastRejectReason = "ui-gate"
            cancelTracking(request.actionId, "ui-gate")
            return false
        }
        if (!SmartAssistRepository.enabled() && !isEmergencySource(request.source)) {
            RuntimeLogger.log(
                "Direct dispatch blocked: SmartAssist disabled",
                "SMART_ASSIST"
            )
            lastRejectReason = "sa-disabled"
            cancelTracking(request.actionId, "sa-disabled")
            return false
        }

        if (!VisionTrust.isGameForeground()) {
            RuntimeLogger.log(
                "Direct dispatch blocked: game foreground is false",
                "SMART_ASSIST"
            )
            lastRejectReason = "not-foreground"
            cancelTracking(request.actionId, "not-foreground")
            return false
        }

        if (!VisionTrust.isExecutionPackageAllowed()) {
            RuntimeLogger.log(
                "Direct dispatch blocked: package deny pkg=${VisionTrust.diagnostics()}",
                "SMART_ASSIST"
            )
            lastRejectReason = "package-deny"
            cancelTracking(request.actionId, "package-deny")
            return false
        }

        val category = request.actionClass
            ?: if (request.source == ExecutionSource.GOALKEEPER) com.assistant.runtime.ActionClass.KEEPER
            else if (request.source == ExecutionSource.INTERCEPTION) com.assistant.runtime.ActionClass.DEFEND
            else null
        if (category != null && ActionOutcomeVerifier.cooling(category)) {
            RuntimeLogger.execution("BUS_DROPPED", "reason=cooling actionClass=$category actionId=${request.actionId}")
            RuntimeLogger.log("Direct dispatch dropped: cooling actionClass=$category actionId=${request.actionId}", "SMART_ASSIST")
            lastRejectReason = "cooling"
            cancelTracking(request.actionId, "cooling")
            return false
        }
        val latchTaken = synchronized(this@SmartAssistAccessibilityEngine) {
            if (isDispatching) {
                false
            } else {
                currentActionId = request.actionId
                isDispatching = true
                dispatchStartedMs = System.currentTimeMillis()
                dispatchingPriority = HybridExecutionTerminal.priority(request.source)
                true
            }
        }
        if (!latchTaken) {
            RuntimeLogger.execution("BUS_DROPPED", "reason=latch-held heldBy=$currentActionId actionId=${request.actionId}")
            RuntimeLogger.log("Direct dispatch dropped: dispatch latch held by actionId=$currentActionId actionId=${request.actionId}", "SMART_ASSIST")
            lastRejectReason = "latch-held"
            cancelTracking(request.actionId, "latch-held")
            return false
        }

        return try {
            val screenStartX = com.assistant.vision.CameraProfile.captureToScreenX(request.startX)
            val screenStartY = com.assistant.vision.CameraProfile.captureToScreenY(request.startY)
            val screenEndX = com.assistant.vision.CameraProfile.captureToScreenX(request.endX)
            val screenEndY = com.assistant.vision.CameraProfile.captureToScreenY(request.endY)
            val screenW = com.assistant.vision.CameraProfile.sourceWidth.toFloat()
            val screenH = com.assistant.vision.CameraProfile.sourceHeight.toFloat()
            val syncedDuration = clampDispatchDuration(request.duration)

            cancelContinuedReleaseTimer()
            val nextQueuedAction = CentralExecutionBus.peekActionClass()
            val nextIsContinuous = joystickStrokeController.isContinuousCandidate(nextQueuedAction)
            val allowContinued = continuousJoystickStrokesEnabled &&
                (activeContinuedStroke != null || nextIsContinuous)
            val plan = joystickStrokeController.planNext(
                actionClass = request.actionClass,
                startX = screenStartX,
                startY = screenStartY,
                endX = screenEndX,
                endY = screenEndY,
                nowMs = System.currentTimeMillis(),
                enabled = allowContinued
            )
            val stroke: GestureDescription.StrokeDescription = when (plan.kind) {
                ContinuousJoystickStrokeController.StrokePlanKind.CONTINUE_CHAIN,
                ContinuousJoystickStrokeController.StrokePlanKind.FINISH_CHAIN -> {
                    val prev = activeContinuedStroke
                    val contPath = generatePrecisionPath(plan.fromX, plan.fromY, plan.toX, plan.toY, screenW, screenH)
                    if (prev != null) {
                        prev.continueStroke(contPath, 0L, syncedDuration, plan.willContinue)
                    } else {
                        val fallbackPath = generatePrecisionPath(screenStartX, screenStartY, screenEndX, screenEndY, screenW, screenH)
                        GestureDescription.StrokeDescription(fallbackPath, 0L, syncedDuration, plan.willContinue)
                    }
                }
                ContinuousJoystickStrokeController.StrokePlanKind.START_CONTINUED -> {
                    val startPath = generatePrecisionPath(plan.fromX, plan.fromY, plan.toX, plan.toY, screenW, screenH)
                    GestureDescription.StrokeDescription(startPath, 0L, syncedDuration, true)
                }
                ContinuousJoystickStrokeController.StrokePlanKind.ONE_SHOT -> {
                    activeContinuedStroke = null
                    val oneShotPath = generatePrecisionPath(screenStartX, screenStartY, screenEndX, screenEndY, screenW, screenH)
                    GestureDescription.StrokeDescription(oneShotPath, 0L, syncedDuration)
                }
            }
            if (plan.willContinue) {
                activeContinuedStroke = stroke
                lastContinuedEndX = plan.toX
                lastContinuedEndY = plan.toY
            } else {
                activeContinuedStroke = null
            }

            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()

            RuntimeLogger.execution(
                "DIRECT_DISPATCH",
                "actionId=${request.actionId} source=${request.source} phase=${request.phase} actionClass=${request.actionClass ?: "NONE"} engine=${request.engine.ifBlank { "?" }} duration=$syncedDuration strokeKind=${plan.kind} start=($screenStartX,$screenStartY) end=($screenEndX,$screenEndY)"
            )

            val dispatchFrame = FrameAssembler.current()?.takeIf { it.trusted }
            dispatchFrame?.let { frame ->
                ActionOutcomeVerifier.recordDispatch(request, frame)
            }
            val accepted = GestureExecutionAuthority.execute(
                this,
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        RuntimeLogger.log("Direct dispatch gesture completed actionId=${request.actionId}", "SMART_ASSIST")
                        if (plan.willContinue && activeContinuedStroke != null) {
                            scheduleContinuedReleaseTimer()
                        }
                        completeDispatch(request.actionId)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        cancelContinuedReleaseTimer()
                        activeContinuedStroke = null
                        joystickStrokeController.reset()
                        RuntimeLogger.log("Direct dispatch gesture cancelled actionId=${request.actionId}", "SMART_ASSIST")
                        completeDispatch(request.actionId)
                    }
                },
                null,
                origin = request.engine.ifBlank { "bus:${request.source}" },
                source = request.source,
                actionIdParam = request.actionId,
                busAcceptedParam = request.busAccepted,
                busConsumedParam = request.busConsumed,
                buttonHubTriggered = request.buttonHubTriggered,
                bypassOverFinger = request.bypassOverFinger
            )

            if (!accepted) {
                cancelContinuedReleaseTimer()
                activeContinuedStroke = null
                joystickStrokeController.reset()
                lastRejectReason = GestureExecutionAuthority.lastRejectReason
                com.assistant.runtime.EngineExecutionTelemetry.recordBlocked(request.engine, "dispatch:$lastRejectReason")
                cancelTracking(request.actionId, lastRejectReason)
                releaseDispatch()
            } else {
                com.assistant.runtime.EngineExecutionTelemetry.recordDispatched(request.engine)
                ActionPhaseEstimator.notifyDispatch(request.actionClass)
                recordDispatchForRate()
                ControlMappingTrainer.recordDispatch(request.phase, request.duration)
            }

            accepted
        } catch (t: Throwable) {
            cancelContinuedReleaseTimer()
            activeContinuedStroke = null
            joystickStrokeController.reset()
            cancelTracking(request.actionId, "exception")
            releaseDispatch()
            RuntimeLogger.log(
                "Direct dispatch vector crash: ${t.message}",
                "SMART_ASSIST"
            )
            lastRejectReason = "exception"
            false
        }
    }

    private val busRunnable = object : Runnable {
        override fun run() {
        try {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBusHeartbeatMs >= 60_000L) {
                lastBusHeartbeatMs = nowMs
                val busStats = CentralExecutionBus.statistics.value
                RuntimeLogger.log("BUS_ALIVE pending=${CentralExecutionBus.pendingCount()} accepted=${busStats.acceptedCount} consumed=${busStats.consumedCount} reservationDrops=${busStats.reservationDrops}", "SMART_ASSIST")
            }
            synchronized(this@SmartAssistAccessibilityEngine) {
                if (latchStuck()) {
                    if (reportedStallActionId != currentActionId) {
                        reportedStallActionId = currentActionId
                        latchStuckSinceMs = System.currentTimeMillis()
                        RuntimeLogger.log("dispatch callback overdue actionId=$currentActionId; retaining active stroke until callback or service recovery", "SMART_ASSIST")
                    } else if (System.currentTimeMillis() - latchStuckSinceMs > LATCH_STUCK_GRACE_MS) {
                        RuntimeLogger.log("dispatch callback lost; force-releasing stuck dispatch $currentActionId", "SMART_ASSIST")
                        releaseDispatch()
                    }
                }
            }

            // Release any retained high-value intent the instant the user lifts their finger (post-18ms settle).
            if (!isDispatching && !com.assistant.execution.UiExecutionGate.blocked()) {
                val readyDeferred = com.assistant.execution.GestureBudgetGate.drainReadyIntent(nowMs)
                if (readyDeferred != null) {
                    CentralExecutionBus.submit(readyDeferred)
                }
            }

            val busIdleReason = when {
                com.assistant.execution.UiExecutionGate.blocked() -> "uiGate:${com.assistant.execution.UiExecutionGate.reason}"
                !SmartAssistRepository.enabled() && !hasEmergencyHead() -> "smartAssistDisabled"
                else -> null
            }
            if (busIdleReason != null) {
                if (busIdleReason != lastBusIdleReason) {
                    lastBusIdleReason = busIdleReason
                    RuntimeLogger.log("Bus loop idle: $busIdleReason", "SMART_ASSIST")
                }
                busHandler.postDelayed(this, BUS_POLL_RATE_MS)
                return
            }
            if (lastBusIdleReason != null) {
                lastBusIdleReason = null
                RuntimeLogger.log("Bus loop idle cleared - resuming", "SMART_ASSIST")
            }

            if (isDispatching) {
                val headSource = CentralExecutionBus.peekSource()
                val headPriority = if (headSource != null) HybridExecutionTerminal.priority(headSource) else Int.MIN_VALUE
                val preempt =
                    headSource != null &&
                        headPriority > dispatchingPriority
                if (!preempt) {
                    lastPreemptKey = null
                    busHandler.postDelayed(this, BUS_POLL_RATE_MS)
                    return
                }
                val preemptKey = "$headSource/$headPriority/$dispatchingPriority/$currentActionId"
                if (preemptKey != lastPreemptKey) {
                    lastPreemptKey = preemptKey
                    RuntimeLogger.execution(
                        "BUS_PREEMPT",
                        "head=$headSource headPriority=$headPriority currentPriority=$dispatchingPriority waitingForStroke"
                    )
                }
                busHandler.postDelayed(this, BUS_POLL_RATE_MS)
                return
            }
            lastPreemptKey = null

            GestureTimingFeedbackEngine.checkExpiry()
            val request = CentralExecutionBus.consume()
            if (request != null) {
                SmartAssistMetrics.recordBusConsumed(request)
                GestureTimingFeedbackEngine.recordDispatch(request.actionId)

                val accepted = executeDirectRequest(request)
                if (accepted) {
                    try { com.assistant.RuntimePulseEngine.recordDispatch(request.actionId.hashCode(), System.nanoTime()) } catch (_: Throwable) { }
                } else {
                    try { com.assistant.RuntimePulseEngine.recordCancel(request.actionId.hashCode()) } catch (_: Throwable) { }
                }
                CentralExecutionBus.complete(request.actionId)

                SmartAssistMetrics.recordBusDispatchResult(request, accepted)
                if (accepted) {
                    SmartAssistMetrics.executeRequest()
                }

                RuntimeLogger.execution(
                    "BUS_DISPATCH",
                    "actionId=${request.actionId} source=${request.source} phase=${request.phase} dispatched=$accepted reason=${if (accepted) "none" else lastRejectReason} start=(${request.startX},${request.startY}) end=(${request.endX},${request.endY})"
                )
            }
        } catch (e: Throwable) {
            RuntimeLogger.log("Bus execution FATAL ${e::class.simpleName}: ${e.message}", "SMART_ASSIST")
        }

        val nextDelay = if (isDispatching || CentralExecutionBus.pendingCount() > 0) BUS_POLL_RATE_MS else BUS_IDLE_POLL_RATE_MS
        busHandler.postDelayed(this, nextDelay)
        }
    }

    private fun wakeBusConsumer() {
        if (!busConsumerAlive || !::busHandler.isInitialized) return
        try {
            busHandler.removeCallbacks(busRunnable)
            busHandler.post(busRunnable)
        } catch (_: Throwable) { }
    }

    override fun onServiceConnected() {
        try {
            serviceInfo?.let { info ->
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or
                    AccessibilityEvent.TYPE_TOUCH_INTERACTION_END
                info.feedbackType = android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_HAPTIC
                info.notificationTimeout = 0L
                info.flags = 0
                setServiceInfo(info)
            }
        } catch (_: Throwable) {}
        try {
            val windowManager = getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
            @Suppress("DEPRECATION")
            val display: android.view.Display? = windowManager.defaultDisplay
            val refreshRate = display?.refreshRate ?: 60.0f
            serverTickRateMs = if (refreshRate > 0f) 1000.0f / refreshRate else 16.6667f
            com.assistant.latency.AntiLatencyHub.recordDisplayRefreshHz(refreshRate)
        } catch (_: Throwable) {
            serverTickRateMs = 16.6667f
        }

        // Bridge :core bus/budget/dedup cancellations directly into :app verifiers so ZERO cancelled
        // actions ever linger 800 ms to trigger false submitExpired / AOV-EXPIRED / GTFE EXPIRED!
        com.assistant.latency.AntiLatencyHub.onActionCancelled = { actionId, _ ->
            try { ActionOutcomeVerifier.cancelDispatch(actionId) } catch (_: Throwable) { }
            try { RuntimePulseEngine.recordCancel(actionId.hashCode()) } catch (_: Throwable) { }
            try { GestureTimingFeedbackEngine.cancelSubmission(actionId) } catch (_: Throwable) { }
        }

        AccessibilitySurvivalEngine.getInstance(this).protect()

        busThread = HandlerThread("SmartAssistBus", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
        busHandler = Handler(busThread.looper)
        busConsumerAlive = true
        CentralExecutionBus.onSubmitWake = { wakeBusConsumer() }

        dispatcher = ActiveGestureController(this)
        globalInstance = this
        AccessibilitySurvivalEngine.connected()

        com.assistant.survival.AccessibilitySurvivalRegistry.update(
            com.assistant.survival.AccessibilitySurvivalRegistry.STATUS_CONNECTED
        )

        try {
            val activeRoot = rootInActiveWindow
            val seedPkg = activeRoot?.packageName?.toString()
            if (!seedPkg.isNullOrEmpty() && seedPkg != packageName && !seedPkg.contains("systemui", true)) {
                VisionTrust.onForegroundPackage(seedPkg, VisionTrust.GAME_PACKAGES)
                RuntimeLogger.log("Seeded foreground package on connect: $seedPkg", "SMART_ASSIST")
            }
        } catch (_: Throwable) {}
        try {
            busHandler.postDelayed({
                try {
                    val pkg = rootInActiveWindow?.packageName?.toString()
                    if (!pkg.isNullOrEmpty() && pkg != packageName && !pkg.contains("systemui", true)) {
                        VisionTrust.onForegroundPackage(pkg, VisionTrust.GAME_PACKAGES)
                        RuntimeLogger.log("Re-seeded foreground package after connect: $pkg", "SMART_ASSIST")
                    }
                } catch (_: Throwable) {}
            }, 5_000L)
        } catch (_: Throwable) {}

        GestureTimingFeedbackEngine.reset()
        RuntimeCoordinator.attachExecutionLoop(
            start = { busHandler.post(busRunnable) },
            stop = { stopExecutionLoop() }
        )
        RuntimeCoordinator.reportPermissionsVerified()
        RuntimeCoordinator.reportAccessibilityReady()
        try { com.assistant.events.SystemEventHub.emit("accessibility-connected") } catch (_: Throwable) {}
        RuntimeLogger.log("SmartAssistAccessibilityEngine [OMEGA BUILD] connected BUILD_MARKER=TASKC-PREEMPTIVE-DISPATCH", "SMART_ASSIST")
    }

    fun triggerInstantExecution(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (com.assistant.execution.UiExecutionGate.blocked() || !SmartAssistRepository.enabled()) {
            RuntimeLogger.log("SmartAssist disabled, trigger dropped", "SMART_ASSIST")
            return
        }

        if (!VisionTrust.isGameForeground()) {
            RuntimeLogger.log(
                "Game foreground is false, trigger dropped",
                "SMART_ASSIST"
            )
            return
        }

        val syncedDuration = clampDispatchDuration(105L)
        if (::dispatcher.isInitialized) {
            try {
                dispatcher.injectWinningVector(
                    (x1),
                    (y1),
                    (x2),
                    (y2),
                    syncedDuration
                )
            } catch (t: Throwable) {
                RuntimeLogger.log("triggerInstantExecution failed: ${t.message}", "SMART_ASSIST")
            }
        }
    }

    @Volatile private var cachedImePackages: Set<String>? = null

    private fun isNonBlockingForegroundPackage(pkg: String): Boolean {
        if (pkg.equals(packageName, ignoreCase = true)) return true
        if (pkg.equals("com.android.systemui", ignoreCase = true)) return true
        if (pkg.equals("miui.systemui.plugin", ignoreCase = true)) return true
        return try {
            var imePackages = cachedImePackages
            if (imePackages == null) {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imePackages = imm?.inputMethodList?.map { it.packageName }?.toSet() ?: emptySet()
                cachedImePackages = imePackages
            }
            imePackages.any { it.equals(pkg, ignoreCase = true) }
        } catch (_: Throwable) { false }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        lastAccessibilityEventMs = System.currentTimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END) {
            lastTouchInteractionMs = lastAccessibilityEventMs
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                val nowMs = System.currentTimeMillis()
                // Use 65ms A11y echo guard to break self-authorizing Accessibility echo ghost loops.
                if (!TouchSourceDiscriminator.isA11yEchoActive(nowMs)) {
                    UserTouchState.setTouching(true)
                    PhysicalTouchState.onAccessibilityTouch(true, nowMs)
                    RuntimeDecisionLoop.invalidateGestureEnvelopeOnManualTouch()
                    CentralExecutionBus.clearPending()
                    cancelContinuedReleaseTimer()
                    activeContinuedStroke = null
                    joystickStrokeController.reset()
                }
                RuntimeLogger.log("TOUCH_MASK_DIAG type=TOUCH_INTERACTION_START a11yEchoActive=${TouchSourceDiscriminator.isA11yEchoActive(nowMs)} isTouching=${UserTouchState.isTouching()}", "SMART_ASSIST")
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                val nowMs = System.currentTimeMillis()
                if (!TouchSourceDiscriminator.isA11yEchoActive(nowMs)) {
                    UserTouchState.setTouching(false)
                    PhysicalTouchState.onAccessibilityTouch(false, nowMs)
                }
                RuntimeLogger.log("TOUCH_MASK_DIAG type=TOUCH_INTERACTION_END a11yEchoActive=${TouchSourceDiscriminator.isA11yEchoActive(nowMs)} isTouching=${UserTouchState.isTouching()}", "SMART_ASSIST")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                try {
                    // F37-D3: transient overlays (systemui, keyboard) used to
                    // write foregroundIsGame=false on every window change,
                    // then the 2s dwell delayed the flip back. Only genuine
                    // app switches write the trust flag now.
                    if (!isNonBlockingForegroundPackage(pkg))
                        VisionTrust.onForegroundPackage(pkg, VisionTrust.GAME_PACKAGES)
                    if (!VisionTrust.GAME_PACKAGES.any { pkg.equals(it, ignoreCase = true) } && !isNonBlockingForegroundPackage(pkg))
                        com.assistant.execution.UiExecutionGate.block("foreground:$pkg")
                } catch (_: Throwable) {
                }
            }
            else -> Unit
        }
    }

    /**
     * B3 — re-establishes the bus consumer after a G1 loss. This is NOT
     * a bus restart (forbidden): it recreates the dead HandlerThread +
     * Handler, re-attaches the execution loop, and re-reports G1 ready
     * so RuntimeCoordinator's normal G5 path re-enables the bus. Called
     * by AccessibilityGateRecoveryEngine (self-heal cycle). Returns false
     * when the consumer could not be rebuilt (the engine retries).
     */
    @Synchronized fun isBusConsumerAlive(): Boolean {
        if (!busConsumerAlive) return false
        if (!::busThread.isInitialized || !::busHandler.isInitialized) return false
        return busThread.isAlive
    }

    @Synchronized fun restartBusConsumer(): Boolean {
        if (isBusConsumerAlive()) return true
        return try {
            if (::busThread.isInitialized) {
                try { busThread.quitSafely() } catch (_: Throwable) { }
            }
            busThread = HandlerThread("SmartAssistBus", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
            busHandler = Handler(busThread.looper)
            busConsumerAlive = true
            CentralExecutionBus.onSubmitWake = { wakeBusConsumer() }
            globalInstance = this
            RuntimeCoordinator.attachExecutionLoop(
                start = { busHandler.post(busRunnable) },
                stop = { stopExecutionLoop() }
            )
            RuntimeCoordinator.reportAccessibilityReady()
            true
        } catch (_: Throwable) { false }
    }

    private fun stopExecutionLoop(clearInstance: Boolean = true) {
        busConsumerAlive = false
        CentralExecutionBus.onSubmitWake = null
        if (::busHandler.isInitialized) {
            busHandler.removeCallbacks(busRunnable)
        }
        if (::busThread.isInitialized) {
            busThread.quitSafely()
        }
        releaseDispatch()
        if (clearInstance && globalInstance === this) {
            globalInstance = null
        }
        RuntimeCoordinator.reportAccessibilityLost()
        try { com.assistant.events.SystemEventHub.emit("accessibility-lost") } catch (_: Throwable) {}
    }

    override fun onInterrupt() {
        // N2: name the lifecycle callback — the bare "G1 lost" line cannot
        // distinguish onInterrupt vs onUnbind vs onDestroy.
        RuntimeLogger.log("SmartAssistAccessibilityEngine onInterrupt: stopping execution loop", "SMART_ASSIST")
        // L4 (batch 1): teardown attribution — a system interrupt is an
        // external teardown event for the next shutdown().
        com.assistant.TeardownAttributionEngine.noteInterrupt()
        // B3: an interrupt kills the consumer thread but the service
        // object is still alive — keep globalInstance so the gate
        // recovery engine can find it and rebuild the consumer. (onUnbind
        // / onDestroy still clear it: the service is really gone there.)
        stopExecutionLoop(clearInstance = false)
        AccessibilitySurvivalEngine.interrupted()
        AccessibilitySurvivalEngine.getInstance(this).release()
        RuntimeLogger.log(
            "SmartAssistAccessibilityEngine interrupted",
            "SMART_ASSIST"
        )
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // N2: name the lifecycle callback (see onInterrupt).
        RuntimeLogger.log("SmartAssistAccessibilityEngine onUnbind: stopping execution loop", "SMART_ASSIST")
        // L4 (batch 1): teardown attribution — unbind is the accessibility
        // service going away (toggle off / system unbind).
        com.assistant.TeardownAttributionEngine.noteAccessibilityOff("SmartAssistAccessibilityEngine.onUnbind")
        stopExecutionLoop()
        AccessibilitySurvivalEngine.getInstance(this).release()
        // No63-D1: the service is unbound — the registry ages from here
        // (CONNECTED for 30s, then DEGRADED, then OFFLINE).
        com.assistant.survival.AccessibilitySurvivalRegistry.update(
            com.assistant.survival.AccessibilitySurvivalRegistry.STATUS_DISCONNECTED
        )
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        // N2: name the lifecycle callback (see onInterrupt).
        RuntimeLogger.log("SmartAssistAccessibilityEngine onDestroy: stopping execution loop", "SMART_ASSIST")
        // L4 (batch 1): the teardown attribution — the service going away
        // is an external teardown event; the next shutdown() names it.
        com.assistant.TeardownAttributionEngine.noteAccessibilityOff("SmartAssistAccessibilityEngine.onDestroy")
        // L8 (batch 1): the optimizer teardown hook (Q68-41).
        try {
            if (::dispatcher.isInitialized) dispatcher.shutdown()
        } catch (_: Throwable) { }
        stopExecutionLoop()
        AccessibilitySurvivalEngine.getInstance(this).release()
        // No63-D1: same as onUnbind — the service is gone.
        com.assistant.survival.AccessibilitySurvivalRegistry.update(
            com.assistant.survival.AccessibilitySurvivalRegistry.STATUS_DISCONNECTED
        )
        super.onDestroy()
    }
}
