package com.assistant.hub

import com.assistant.ButtonMappingEngine
import com.assistant.ControlMappingTrainer
import com.assistant.FrameAssembler
import com.assistant.GestureTimingFeedbackEngine
import com.assistant.PhysicalTouchState
import com.assistant.RuntimePulseEngine
import com.assistant.SmartAssistRepository
import com.assistant.VisionTrust
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.AimMotion
import com.assistant.execution.CentralExecutionBus
import com.assistant.execution.ExecutionRequest
import com.assistant.execution.ExecutionSource
import com.assistant.execution.HybridExecutionTerminal
import com.assistant.execution.UiExecutionGate
import com.assistant.hub.ClassicControlCatalog.ButtonGestureKind
import com.assistant.hub.ClassicControlCatalog.ButtonHubSlot
import com.assistant.hub.ClassicControlCatalog.ClassicCommand
import com.assistant.hub.ClassicControlCatalog.PitchPhase
import com.assistant.latency.AntiLatencyHub
import com.assistant.latency.EngineAntiLatency
import com.assistant.overlay.interceptor.OmnipotentGoalkeeperEngine
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayEngineRegistry
import com.assistant.runtime.RuntimeFrame
import com.assistant.vision.CameraProfile
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

/**
 * Button-Hub Coordinator (v394) — single strict user-triggered hub router.
 *
 * Core architectural invariants:
 *  1. STRICT ZERO AUTO-FIRE (`strictButtonHubOnly = true`): no gameplay or goalkeeper engine
 *     fires autonomously without an explicit user trigger (overlay trigger pad or evdev Slot 4).
 *  2. HYBRID TRIGGER MODEL:
 *     - Pass / Switch (Slot 3), Through / Match-up (Slot 1), Shoot / Tackle (Slot 2), and
 *       Manual Goalkeeper (`🧤 GK`) run through dedicated touchable overlay trigger pads
 *       (`ButtonHubOverlayController`), eliminating finger collision on those buttons and
 *       dispatching the exact Classic command + vision-guided aim immediately on trigger.
 *     - Dash / Dash & Pressure (Slot 4) stays a native eFootball button monitored via live
 *       hardware evdev (`PhysicalTouchState`) so continuous sprint/press is never interrupted,
 *       while firing `DashPressureHub` (MagneticFeet / SharpTouch / BallPress / Dreadnought)
 *       cleanly on Slot 4 release or flick.
 *  3. MANUAL OVERLAY GK BUTTON: goalkeeper engines NEVER run autonomously. They arm ONLY while
 *     the user taps or holds the overlay `🧤 GK` button and disarm instantly on release.
 */
object ButtonHubCoordinator {

    val antiLatency = EngineAntiLatency(
        engineName = "ButtonHubCoordinator",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 4f,
        emergencyExempt = true
    )

    /** Strict zero-ghost-touch mode: blocks all autonomous background loops. */
    @Volatile var strictButtonHubOnly: Boolean = true

    /** Whether touchable overlay trigger pads are active for Slots 1/2/3 + Manual GK. */
    @Volatile var overlayPadsEnabled: Boolean = true

    // --- Wired engine sets per Button Hub (exact 36 retained contributors) ---
    val PASS_SWITCH_ATTACK_ENGINES: Set<String> = setOf(
        "Passing", "TruePass", "LASER_PASS_DIRECTOR",
        "Cross", "TrueCross", "CrossDelivery", "CombinationPlay",
        "MagneticFeet", "MAGNETIC_FEET"
    )
    val PASS_SWITCH_DEFEND_ENGINES: Set<String> = setOf("PlayerSwitch")

    val THROUGH_MATCHUP_ATTACK_ENGINES: Set<String> = setOf("TrueThroughPass")
    val THROUGH_MATCHUP_DEFEND_ENGINES: Set<String> = setOf(
        "WingBlock", "LegGapBlocker", "OurInterception", "InstantIntercept", "Anticipation"
    )

    val SHOOT_TACKLE_ATTACK_ENGINES: Set<String> = setOf(
        "Shot", "TrueShot", "TrueShotPass", "APEX_FINISHER",
        "ShotOpportunity", "KickingPosture", "Clearance"
    )
    val SHOOT_TACKLE_DEFEND_ENGINES: Set<String> = setOf("BeastTackle", "PhysicalBarge")

    val DASH_PRESSURE_ATTACK_ENGINES: Set<String> = setOf("SharpTouchTiming")
    val DASH_PRESSURE_DEFEND_ENGINES: Set<String> = setOf(
        "DashPressure", "BallPress", "MagneticFeet", "MAGNETIC_FEET",
        "BodyWeightPress", "DREADNOUGHT_BUMPER", "SecondBall"
    )

    val MANUAL_GK_ENGINES: Set<String> = setOf(
        "ThreatPriority", "PanicSave", "CrossClaim", "KeeperBias", "KeeperDistribution"
    )

    // Manual Overlay GK hold state (zero auto-fire unless pressed/held).
    @Volatile private var manualGkHeld: Boolean = false
    @Volatile private var manualGkArmedUntilMs: Long = 0L
    @Volatile private var lastManualGkPulseMs: Long = 0L
    private const val MANUAL_GK_TAP_WINDOW_MS = 320L
    private const val MANUAL_GK_HOLD_REPEAT_MS = 185L

    // Evdev Slot 4 (Dash / Dash & Pressure) edge tracking.
    @Volatile private var lastHandledSlot4UpMs: Long = 0L
    @Volatile private var lastSlot4HubDispatchMs: Long = 0L
    private const val SLOT4_HUB_COOLDOWN_MS = 160L
    private const val SLOT4_FRESH_LIFT_MAX_MS = 260L

    // Per-hub diagnostics counters.
    private val passTriggers = AtomicLong(0L)
    private val throughTriggers = AtomicLong(0L)
    private val shootTriggers = AtomicLong(0L)
    private val dashTriggers = AtomicLong(0L)
    private val gkTriggers = AtomicLong(0L)
    private val hubDispatched = AtomicLong(0L)

    /** Result of a Button Hub trigger evaluation (also returned to unit tests). */
    data class HubDispatchOutcome(
        val slot: ButtonHubSlot,
        val gesture: ButtonGestureKind,
        val phase: PitchPhase,
        val command: ClassicCommand,
        val winningEngine: String,
        val request: ExecutionRequest?,
        val dispatched: Boolean,
        val reason: String
    )

    /** True ONLY when the user is actively holding or just tapped the Manual Overlay GK button. */
    fun isManualGkArmed(nowMs: Long = System.currentTimeMillis()): Boolean =
        manualGkHeld || (manualGkArmedUntilMs > 0L && nowMs <= manualGkArmedUntilMs)

    /** Called by [ButtonHubOverlayController] when the user touches or releases the `🧤 GK` overlay button. */
    fun onManualGkButtonChanged(
        pressed: Boolean,
        gestureOnRelease: ButtonGestureKind = ButtonGestureKind.TAP,
        holdMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): HubDispatchOutcome? {
        if (pressed) {
            manualGkHeld = true
            manualGkArmedUntilMs = nowMs + MANUAL_GK_TAP_WINDOW_MS
            // Fire immediately on press-down so GK reacts without waiting for finger lift!
            lastManualGkPulseMs = nowMs
            return dispatchButtonHub(
                slot = ButtonHubSlot.MANUAL_GK,
                gesture = ButtonGestureKind.HOLD,
                holdDurationMs = holdMs,
                fromOverlayPad = true,
                frameOverride = null,
                nowMs = nowMs
            )
        } else {
            val wasHeld = manualGkHeld
            manualGkHeld = false
            manualGkArmedUntilMs = 0L // Instant disarm on release -> zero ghost touches
            if (wasHeld && gestureOnRelease == ButtonGestureKind.FLICK_UP) {
                return dispatchButtonHub(
                    slot = ButtonHubSlot.MANUAL_GK,
                    gesture = ButtonGestureKind.FLICK_UP,
                    holdDurationMs = holdMs,
                    fromOverlayPad = true,
                    frameOverride = null,
                    nowMs = nowMs
                )
            }
            return null
        }
    }

    /**
     * Entry point called by [ButtonHubOverlayController] when the user taps, holds, or flicks
     * an overlay trigger pad (Pass/Switch, Through/Match-up, Shoot/Tackle).
     */
    fun onOverlayPadGesture(
        slot: ButtonHubSlot,
        gesture: ButtonGestureKind,
        holdDurationMs: Long,
        frameOverride: RuntimeFrame? = null,
        nowMs: Long = System.currentTimeMillis()
    ): HubDispatchOutcome {
        return dispatchButtonHub(
            slot = slot,
            gesture = gesture,
            holdDurationMs = holdDurationMs,
            fromOverlayPad = true,
            frameOverride = frameOverride,
            nowMs = nowMs
        )
    }

    /** Injectable foreground check (defaults to live VisionTrust.isGameForeground()). */
    @Volatile internal var foregroundProvider: () -> Boolean = { VisionTrust.isGameForeground() }

    /**
     * Frame heartbeat called by [com.assistant.RuntimeDecisionLoop.onFrame] on every live frame.
     * Under strict Button-Hub mode, this ONLY:
     *  1. Refreshes continuous `🧤 GK` hub while the user is actively holding the overlay GK button.
     *  2. Fires `DashPressureHub` (Slot 4) when evdev reports a fresh Dash / Dash & Pressure
     *     interaction (never while Slot 4 is untouched).
     */
    fun onVisionFrame(frame: RuntimeFrame, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (UiExecutionGate.blocked() || !SmartAssistRepository.enabled() || !foregroundProvider()) {
            return false
        }
        if (ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS) return false

        // 1. Continuous Manual GK pulse ONLY while user is physically holding the overlay GK button.
        if (manualGkHeld && nowMs - lastManualGkPulseMs >= MANUAL_GK_HOLD_REPEAT_MS) {
            lastManualGkPulseMs = nowMs
            val out = dispatchButtonHub(
                slot = ButtonHubSlot.MANUAL_GK,
                gesture = ButtonGestureKind.HOLD,
                holdDurationMs = MANUAL_GK_HOLD_REPEAT_MS,
                fromOverlayPad = true,
                frameOverride = frame,
                nowMs = nowMs
            )
            if (out.dispatched) return true
        }

        // 2. Hybrid Evdev Slot 4 (Dash / Dash & Pressure): native button untouched by overlay.
        //    Fires cleanly on lift/release gap (or flick) so it never fights the held Dash thumb.
        val slot4UpMs = PhysicalTouchState.slotUpTimestampMs(4)
        if (slot4UpMs > lastHandledSlot4UpMs &&
            nowMs - slot4UpMs in 0L..SLOT4_FRESH_LIFT_MAX_MS &&
            !PhysicalTouchState.isDown(nowMs) &&
            nowMs - lastSlot4HubDispatchMs >= SLOT4_HUB_COOLDOWN_MS
        ) {
            lastHandledSlot4UpMs = slot4UpMs
            val (dxSrc, dySrc, holdMs) = PhysicalTouchState.lastSlot4GestureMetrics()
            val gesture = ClassicControlCatalog.classifyGesture(
                dxPx = dxSrc,
                dyPx = dySrc,
                holdDurationMs = holdMs,
                flickThresholdPx = 42f,
                holdThresholdMs = 220L
            )
            val out = dispatchButtonHub(
                slot = ButtonHubSlot.DASH_PRESSURE,
                gesture = gesture,
                holdDurationMs = holdMs,
                fromOverlayPad = false,
                frameOverride = frame,
                nowMs = nowMs
            )
            if (out.dispatched) {
                lastSlot4HubDispatchMs = nowMs
                return true
            }
        }
        return false
    }

    /**
     * Core Button-Hub execution pipeline:
     *  1. Validates active match/UI safety gates.
     *  2. Analyzes live vision surroundings (controlled player blue cursor, nearest opponent, open targets).
     *  3. Resolves exact Classic command for `(slot, gesture, phase, pitchZone)`.
     *  4. Evaluates ONLY the engines wired to this hub (never unwired engines).
     *  5. Constructs the authoritative 20 FPS stroke (or joystick deflection for MagneticFeet/SharpTouch)
     *     and dispatches through [HybridExecutionTerminal.route].
     */
    fun dispatchButtonHub(
        slot: ButtonHubSlot,
        gesture: ButtonGestureKind,
        holdDurationMs: Long = 0L,
        fromOverlayPad: Boolean = true,
        frameOverride: RuntimeFrame? = null,
        nowMs: Long = System.currentTimeMillis()
    ): HubDispatchOutcome {
        val t0 = System.nanoTime()
        incrementTriggerCounter(slot)

        if (UiExecutionGate.blocked()) {
            return rejectedOutcome(slot, gesture, PitchPhase.ATTACKING, "ui-gate-blocked")
        }
        if (ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS) {
            return rejectedOutcome(slot, gesture, PitchPhase.ATTACKING, "settings-screen")
        }

        val frame = frameOverride ?: FrameAssembler.current()
        val frameW = (frame?.captureWidth?.takeIf { it > 1f } ?: CameraProfile.captureWidthOrFallback()).coerceAtLeast(1f)
        val frameH = (frame?.captureHeight?.takeIf { it > 1f } ?: CameraProfile.captureHeightOrFallback()).coerceAtLeast(1f)
        val surroundings = if (frame != null) VisionSurroundingsAnalyzer.analyze(frame) else null
        val phase = surroundings?.phase ?: PitchPhase.ATTACKING

        val command = ClassicControlCatalog.resolveCommand(
            slot = slot,
            gesture = gesture,
            phase = phase,
            inWingCrossZone = surroundings?.inWingCrossZone ?: false,
            inOwnDefensiveBox = surroundings?.inOwnDefensiveBox ?: false
        )

        // Strict guard: GK hub only executes when explicitly armed via the overlay GK button (or explicit Match-up/Dash flick-down).
        if (slot == ButtonHubSlot.MANUAL_GK && !isManualGkArmed(nowMs) && !fromOverlayPad) {
            return rejectedOutcome(slot, gesture, phase, "gk-not-armed")
        }

        val allowedEngines = enginesForHub(slot, phase)
        val candidates = if (frame != null && frame.trusted) {
            GameplayEngineRegistry.collectForEngines(frame, allowedEngines)
        } else {
            emptyList()
        }
        val bestEngineContribution = selectBestContribution(candidates, command, slot)

        // Manual GK overlay button: also let OmnipotentGoalkeeperEngine evaluate live 1v1 rush/reflex when armed.
        if (slot == ButtonHubSlot.MANUAL_GK && frame != null) {
            val gk = frame.entities.firstOrNull { it.teammate && it.isGoalkeeper }
            val opp = surroundings?.nearestOpponent
            val (pressNx, pressNy) = ControlMappingTrainer.slotCenter(4)
            val joyX = frameW * ControlMappingTrainer.joystickCenterX()
            val joyY = frameH * ControlMappingTrainer.joystickCenterY()
            if (gk != null && opp != null) {
                try {
                    OmnipotentGoalkeeperEngine.processGoalkeeperDefensiveLayer(
                        ballX = frame.ballX, ballY = frame.ballY,
                        gkX = gk.x, gkY = gk.y,
                        nearestAttackerX = opp.x, nearestAttackerY = opp.y,
                        pressureButtonX = pressNx * frameW, pressureButtonY = pressNy * frameH,
                        joystickX = joyX, joystickY = joyY,
                        screenWidth = frameW, screenHeight = frameH,
                        isBallInDangerZone = true, isGkDetected = true,
                        manualOverlayOverride = true
                    )
                } catch (_: Throwable) { }
            }
        }

        // Resolve target control coordinates & vision-guided aim vector.
        val request = buildHubRequest(
            slot = slot,
            command = command,
            phase = phase,
            frame = frame,
            frameW = frameW,
            frameH = frameH,
            surroundings = surroundings,
            bestContribution = bestEngineContribution,
            userHoldMs = holdDurationMs,
            fromOverlayPad = fromOverlayPad
        )

        val routed = HybridExecutionTerminal.route(request)
        antiLatency.recordWork(System.nanoTime() - t0, skipped = !routed)

        if (routed) {
            hubDispatched.incrementAndGet()
            GestureTimingFeedbackEngine.recordSubmission(request.actionId)
            try {
                RuntimePulseEngine.recordSubmit(
                    request.actionId.hashCode(),
                    frame?.capturedAtNanos ?: 0L,
                    System.nanoTime()
                )
            } catch (_: Throwable) { }
            // Wake the accessibility bus thread immediately for minimum dispatch latency.
            try { CentralExecutionBus.onSubmitWake?.invoke() } catch (_: Throwable) { }
        }

        val oppDistStr = surroundings?.nearestOpponentDistPx
            ?.takeIf { it.isFinite() && it < 9999f }?.toInt()?.toString() ?: "none"
        try {
            RuntimeLogger.log(
                "BUTTON_HUB slot=$slot gesture=$gesture phase=$phase cmd=$command " +
                    "purple=${command.isPurpleStunning} engine=${request.engine} " +
                    "dur=${request.duration}ms oppDist=$oppDistStr pressure=${surroundings?.pressureTier ?: "NONE"} " +
                    "overlay=$fromOverlayPad routed=$routed actionId=${request.actionId}",
                "BUTTON_HUB"
            )
        } catch (_: Throwable) { }

        return HubDispatchOutcome(
            slot = slot,
            gesture = gesture,
            phase = phase,
            command = command,
            winningEngine = request.engine,
            request = request,
            dispatched = routed,
            reason = if (routed) "dispatched" else "bus-rejected"
        )
    }

    /** Returns the exact subset of contributors wired to `(slot, phase)`. */
    fun enginesForHub(slot: ButtonHubSlot, phase: PitchPhase): Set<String> = when (slot) {
        ButtonHubSlot.PASS_SWITCH ->
            if (phase == PitchPhase.ATTACKING) PASS_SWITCH_ATTACK_ENGINES else PASS_SWITCH_DEFEND_ENGINES
        ButtonHubSlot.THROUGH_MATCHUP ->
            if (phase == PitchPhase.ATTACKING) THROUGH_MATCHUP_ATTACK_ENGINES else THROUGH_MATCHUP_DEFEND_ENGINES
        ButtonHubSlot.SHOOT_TACKLE ->
            if (phase == PitchPhase.ATTACKING) SHOOT_TACKLE_ATTACK_ENGINES else SHOOT_TACKLE_DEFEND_ENGINES
        ButtonHubSlot.DASH_PRESSURE ->
            if (phase == PitchPhase.ATTACKING) DASH_PRESSURE_ATTACK_ENGINES else DASH_PRESSURE_DEFEND_ENGINES
        ButtonHubSlot.MANUAL_GK -> MANUAL_GK_ENGINES
    }

    private fun selectBestContribution(
        candidates: List<EngineContribution>,
        command: ClassicCommand,
        slot: ButtonHubSlot
    ): EngineContribution? {
        if (candidates.isEmpty()) return null
        // Prefer engines whose actionClass aligns with the exact Classic command triggered.
        val aligned = candidates.filter { c ->
            when {
                command.actionClass == c.actionClass -> true
                slot == ButtonHubSlot.PASS_SWITCH && (c.actionClass == ActionClass.PASS || c.actionClass == ActionClass.CROSS) -> true
                slot == ButtonHubSlot.DASH_PRESSURE && (c.actionClass == ActionClass.DEFEND || c.actionClass == ActionClass.MOVE) -> true
                else -> false
            }
        }
        val pool = if (aligned.isNotEmpty()) aligned else candidates
        return pool.maxByOrNull { it.weight }
    }

    private fun buildHubRequest(
        slot: ButtonHubSlot,
        command: ClassicCommand,
        phase: PitchPhase,
        frame: RuntimeFrame?,
        frameW: Float,
        frameH: Float,
        surroundings: VisionSurroundingsAnalyzer.SurroundingsSnapshot?,
        bestContribution: EngineContribution?,
        userHoldMs: Long,
        fromOverlayPad: Boolean
    ): ExecutionRequest {
        val carrier = surroundings?.ballCarrier ?: surroundings?.controlledPlayer
        val originX = bestContribution?.aimOriginX ?: carrier?.x ?: frame?.ballX ?: (frameW * 0.5f)
        val originY = bestContribution?.aimOriginY ?: carrier?.y ?: frame?.ballY ?: (frameH * 0.5f)

        // Vision-guided aim target: hub engine target -> surroundings analyzer target -> attack direction.
        val (targetX, targetY, targetId) = resolveTarget(command, phase, frame, frameW, frameH, surroundings, bestContribution)
        val aimDx = targetX - originX
        val aimDy = targetY - originY

        // For Dash & Pressure (evdev Slot 4): MagneticFeet / SharpTouch / BallPress act on the
        // joystick when closing/bursting after lift, while Call for Pressure / GK Rush act on Slot 4!
        val useJoystickVector = (slot == ButtonHubSlot.DASH_PRESSURE &&
            (command == ClassicCommand.DASH_AND_PRESSURE || command == ClassicCommand.SHARP_TOUCH || command == ClassicCommand.DASH_SPRINT))

        val engineLabel = bestContribution?.engine?.let { "${slot.name}:$it" } ?: "${slot.name}:${command.name}"
        val source = when (slot) {
            ButtonHubSlot.MANUAL_GK -> ExecutionSource.GOALKEEPER
            ButtonHubSlot.DASH_PRESSURE -> if (phase == PitchPhase.DEFENDING) ExecutionSource.INTERCEPTION else ExecutionSource.SMART_ASSIST
            else -> ExecutionSource.SMART_ASSIST
        }

        if (useJoystickVector) {
            val joyX = frameW * ControlMappingTrainer.joystickCenterX()
            val joyY = frameH * ControlMappingTrainer.joystickCenterY()
            val len = hypot(aimDx.toDouble(), aimDy.toDouble()).toFloat()
            val ux = if (len.isFinite() && len > 1f) aimDx / len else (if ((frame?.attackDirection ?: 1) >= 0) 1f else -1f)
            val uy = if (len.isFinite() && len > 1f) aimDy / len else 0f
            val maxDrag = (com.assistant.execution.DispatchBounds.maxDragPx ?: (minOf(frameW, frameH) * 0.11f)).coerceIn(22f, 44f)
            val endX = (joyX + ux * maxDrag).coerceIn(0f, frameW - 1f)
            val endY = (joyY + uy * maxDrag).coerceIn(0f, frameH - 1f)
            val durMs = antiLatency.cleanseDuration(
                bestContribution?.durationHintMs ?: 122L,
                isDiscreteTap = false
            )
            return ExecutionRequest(
                source = source,
                phase = command.actionClass.ordinal,
                startX = joyX,
                startY = joyY,
                endX = endX,
                endY = endY,
                duration = durMs,
                aimMotion = buildAimMotion(originX, originY, targetX, targetY, frame, maxDrag, frameW, frameH),
                actionClass = command.actionClass,
                engine = engineLabel,
                targetEntityId = targetId,
                buttonHubTriggered = true,
                bypassOverFinger = false
            )
        }

        // Standard right-side Classic button stroke (Pass/Switch, Through/Match-up, Shoot/Tackle, Manual GK Rush).
        val targetSlotId = when (slot) {
            ButtonHubSlot.MANUAL_GK ->
                if (command == ClassicCommand.GK_MANUAL_EMERGENCY_CLEAR) 2 else 4 // Slot 4 flick DOWN = GK Rush Out
            else -> slot.slotId
        }
        val (btnNx, btnNy) = resolveButtonCenter(targetSlotId)
        val startX = btnNx * frameW
        val startY = btnNy * frameH

        // When under TIGHT pressure on normal ground pass/shot, keep tap crisp at the 20 FPS floor
        // so the ball releases before the marker closes down.
        val engineDurHint = when {
            surroundings?.pressureTier == VisionSurroundingsAnalyzer.PressureTier.TIGHT &&
                (command == ClassicCommand.GROUND_PASS || command == ClassicCommand.LOW_THROUGH) -> 68L
            else -> bestContribution?.durationHintMs ?: 0L
        }

        val stroke = ClassicControlCatalog.buildButtonStroke(
            command = command,
            startX = startX,
            startY = startY,
            frameW = frameW,
            frameH = frameH,
            userHoldMs = userHoldMs,
            engineDurationHintMs = engineDurHint,
            aimDirX = aimDx,
            aimDirY = aimDy
        )

        return ExecutionRequest(
            source = source,
            phase = stroke.actionClass.ordinal,
            startX = stroke.startX,
            startY = stroke.startY,
            endX = stroke.endX,
            endY = stroke.endY,
            duration = stroke.durationMs,
            aimMotion = buildAimMotion(originX, originY, targetX, targetY, frame, 24f, frameW, frameH),
            actionClass = stroke.actionClass,
            engine = engineLabel,
            targetEntityId = targetId,
            buttonHubTriggered = true,
            bypassOverFinger = fromOverlayPad
        )
    }

    private fun resolveButtonCenter(slotId: Int): Pair<Float, Float> {
        val btn = when (slotId) {
            1 -> ButtonMappingEngine.Button.MATCHUP_THROUGH
            2 -> ButtonMappingEngine.Button.TACKLE_SHOOT
            3 -> ButtonMappingEngine.Button.SWITCH_PASS
            else -> ButtonMappingEngine.Button.DASH
        }
        return ButtonMappingEngine.center(btn, ButtonMappingEngine.Orientation.LANDSCAPE)
    }

    private fun resolveTarget(
        command: ClassicCommand,
        phase: PitchPhase,
        frame: RuntimeFrame?,
        frameW: Float,
        frameH: Float,
        surroundings: VisionSurroundingsAnalyzer.SurroundingsSnapshot?,
        bestContribution: EngineContribution?
    ): Triple<Float, Float, Int?> {
        if (bestContribution != null && bestContribution.targetX.isFinite() && bestContribution.targetY.isFinite()) {
            return Triple(bestContribution.targetX, bestContribution.targetY, bestContribution.targetEntityId)
        }
        val attackDir = frame?.attackDirection ?: 1
        return when {
            command == ClassicCommand.LOW_THROUGH || command == ClassicCommand.CHIPPED_THROUGH ||
                command == ClassicCommand.STUNNING_LOW_THROUGH || command == ClassicCommand.STUNNING_CHIPPED_THROUGH -> {
                val t = surroundings?.bestThroughTarget ?: surroundings?.bestPassTarget
                if (t != null) Triple(t.x, t.y, t.entityId)
                else Triple(if (attackDir >= 0) frameW * 0.85f else frameW * 0.15f, frameH * 0.5f, null)
            }
            command.actionClass == ActionClass.PASS || command.actionClass == ActionClass.CROSS -> {
                val t = surroundings?.bestPassTarget
                if (t != null) Triple(t.x, t.y, t.entityId)
                else Triple(if (attackDir >= 0) frameW * 0.78f else frameW * 0.22f, frameH * 0.5f, null)
            }
            command.actionClass == ActionClass.SHOT -> {
                val goalX = if (attackDir >= 0) frameW * 0.96f else frameW * 0.04f
                Triple(goalX, frameH * 0.5f, null)
            }
            command.actionClass == ActionClass.SWITCH -> {
                val def = surroundings?.bestSwitchDefender
                if (def != null) Triple(def.x, def.y, def.id)
                else Triple(frame?.ballX ?: (frameW * 0.5f), frame?.ballY ?: (frameH * 0.5f), null)
            }
            phase == PitchPhase.DEFENDING -> {
                val opp = surroundings?.nearestOpponent ?: surroundings?.ballCarrier
                if (opp != null) Triple(opp.x, opp.y, opp.id)
                else Triple(frame?.ballX ?: (frameW * 0.5f), frame?.ballY ?: (frameH * 0.5f), null)
            }
            else -> Triple(if (attackDir >= 0) frameW * 0.82f else frameW * 0.18f, frameH * 0.5f, null)
        }
    }

    private fun buildAimMotion(
        originX: Float, originY: Float,
        targetX: Float, targetY: Float,
        frame: RuntimeFrame?,
        radius: Float,
        frameW: Float,
        frameH: Float
    ): AimMotion? {
        if (frame == null) return null
        val latSnap = AntiLatencyHub.current()
        val leadNanos = latSnap.residualLeadMs.coerceIn(0f, 80f).toLong() * 1_000_000L
        return AimMotion(
            originX = originX,
            originY = originY,
            targetX = targetX,
            targetY = targetY,
            relativeVx = 0f,
            relativeVy = 0f,
            predictedAtNanos = frame.predictedAtNanos,
            radius = radius,
            width = frameW,
            height = frameH,
            forwardLatencyNanos = leadNanos
        )
    }

    private fun rejectedOutcome(
        slot: ButtonHubSlot,
        gesture: ButtonGestureKind,
        phase: PitchPhase,
        reason: String
    ): HubDispatchOutcome = HubDispatchOutcome(
        slot = slot,
        gesture = gesture,
        phase = phase,
        command = ClassicControlCatalog.resolveCommand(slot, gesture, phase),
        winningEngine = "none",
        request = null,
        dispatched = false,
        reason = reason
    )

    private fun incrementTriggerCounter(slot: ButtonHubSlot) {
        when (slot) {
            ButtonHubSlot.PASS_SWITCH -> passTriggers.incrementAndGet()
            ButtonHubSlot.THROUGH_MATCHUP -> throughTriggers.incrementAndGet()
            ButtonHubSlot.SHOOT_TACKLE -> shootTriggers.incrementAndGet()
            ButtonHubSlot.DASH_PRESSURE -> dashTriggers.incrementAndGet()
            ButtonHubSlot.MANUAL_GK -> gkTriggers.incrementAndGet()
        }
    }

    fun diagnostics(): String =
        "strict=$strictButtonHubOnly pads=$overlayPadsEnabled gkHeld=$manualGkHeld " +
            "pass=${passTriggers.get()} through=${throughTriggers.get()} shoot=${shootTriggers.get()} " +
            "dash=${dashTriggers.get()} gk=${gkTriggers.get()} dispatched=${hubDispatched.get()}"

    fun reset() {
        manualGkHeld = false
        manualGkArmedUntilMs = 0L
        lastManualGkPulseMs = 0L
        lastHandledSlot4UpMs = 0L
        lastSlot4HubDispatchMs = 0L
        passTriggers.set(0L)
        throughTriggers.set(0L)
        shootTriggers.set(0L)
        dashTriggers.set(0L)
        gkTriggers.set(0L)
        hubDispatched.set(0L)
    }
}
