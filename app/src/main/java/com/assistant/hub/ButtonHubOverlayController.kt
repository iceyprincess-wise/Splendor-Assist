package com.assistant.hub

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.assistant.ButtonMappingEngine
import com.assistant.ControlMappingTrainer
import com.assistant.OverlayService
import com.assistant.SmartAssistRepository
import com.assistant.VisionTrust
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.hub.ClassicControlCatalog.ButtonGestureKind
import com.assistant.hub.ClassicControlCatalog.ButtonHubSlot
import com.assistant.vision.CameraProfile
import com.assistant.vision.MatchScreenClassifier
import com.assistant.vision.OverlaySelfMask
import com.assistant.vision.PitchColorModel
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Hybrid Touchable Overlay Trigger Pads + Manual GK Button (v394).
 *
 * Design:
 *  - Creates 4 tiny, non-HW-accelerated, `OverlaySelfMask`-registered overlay windows:
 *      1. Pass / Switch Trigger Pad (Slot 3) — auto-aligned to `ButtonMappingEngine`
 *      2. Through / Match-up Trigger Pad (Slot 1) — auto-aligned to `ButtonMappingEngine`
 *      3. Shoot / Tackle Trigger Pad (Slot 2) — auto-aligned to `ButtonMappingEngine`
 *      4. Manual `🧤 GK` Trigger Button (Slot 5) — draggable, placed cleanly above Shoot/Tackle
 *  - Leaves Slot 4 (`Dash` / `Dash & Pressure`) and the Left Joystick 100% uncovered so native
 *    held sprint/dribble and analog steering are never intercepted (`PhysicalTouchState` evdev
 *    monitors Slot 4 directly).
 *  - Auto-hides cleanly whenever off-pitch (menus, pause, Game Plan, Settings/button config,
 *    or ModMenu open) so our pads NEVER obstruct non-match navigation.
 */
class ButtonHubOverlayController(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private data class PadHandle(
        val slot: ButtonHubSlot,
        val maskTag: String,
        val view: HubPadView,
        val params: WindowManager.LayoutParams,
        var attached: Boolean = false
    )

    private val pads = mutableListOf<PadHandle>()
    @Volatile private var started = false
    @Volatile private var padsVisible = false
    @Volatile private var lastSyncMs = 0L

    private var gkNormX: Float = prefs.getFloat(KEY_GK_NX, DEFAULT_GK_NX).coerceIn(0.06f, 0.94f)
    private var gkNormY: Float = prefs.getFloat(KEY_GK_NY, DEFAULT_GK_NY).coerceIn(0.10f, 0.90f)

    @Volatile var actionPadsEnabled: Boolean = prefs.getBoolean(KEY_ACTION_PADS, true)
        set(value) {
            field = value
            ButtonHubCoordinator.overlayPadsEnabled = value
            prefs.edit().putBoolean(KEY_ACTION_PADS, value).apply()
            refreshVisibilityAndLayout(force = true)
        }

    @Volatile var manualGkPadEnabled: Boolean = prefs.getBoolean(KEY_GK_PAD, true)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_GK_PAD, value).apply()
            refreshVisibilityAndLayout(force = true)
        }

    fun start() {
        if (started) return
        started = true
        ButtonHubCoordinator.overlayPadsEnabled = actionPadsEnabled
        mainHandler.post {
            try {
                createPad(ButtonHubSlot.PASS_SWITCH, "hub_pass", "PASS")
                createPad(ButtonHubSlot.THROUGH_MATCHUP, "hub_through", "THR")
                createPad(ButtonHubSlot.SHOOT_TACKLE, "hub_shoot", "SHT")
                createPad(ButtonHubSlot.MANUAL_GK, "hub_gk", "🧤 GK")
                refreshVisibilityAndLayout(force = true)
                RuntimeLogger.log(
                    "BUTTON_HUB_OVERLAY attached pads=${pads.size} actionPads=$actionPadsEnabled gkPad=$manualGkPadEnabled",
                    "BUTTON_HUB"
                )
            } catch (t: Throwable) {
                RuntimeLogger.log("BUTTON_HUB_OVERLAY start failed: ${t.message}", "BUTTON_HUB")
            }
        }
    }

    fun stop() {
        started = false
        mainHandler.post {
            for (p in pads) {
                if (p.attached) {
                    try { windowManager.removeView(p.view) } catch (_: Throwable) { }
                    p.attached = false
                }
                try { OverlaySelfMask.clearPrefix(p.maskTag) } catch (_: Throwable) { }
            }
            pads.clear()
            padsVisible = false
        }
    }

    /**
     * Called from the capture/status loop (~1-2 Hz) to keep pads auto-hidden on menus/settings
     * and dynamically aligned to any user button relocation from [ButtonMappingEngine].
     */
    fun refreshVisibilityAndLayout(force: Boolean = false) {
        if (!started) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSyncMs < 450L) return
        lastSyncMs = now

        val inGame = try { VisionTrust.isGameForeground() } catch (_: Throwable) { false }
        val enabled = try { SmartAssistRepository.enabled() } catch (_: Throwable) { false }
        val modOpen = try { OverlayService.isModMenuOpen() } catch (_: Throwable) { false }
        val inSettings = ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS
        val screenState = try { MatchScreenClassifier.current().state } catch (_: Throwable) { MatchScreenClassifier.ScreenState.UNKNOWN }
        val hardNonPitch = screenState == MatchScreenClassifier.ScreenState.SETTINGS_CONFIG ||
            screenState == MatchScreenClassifier.ScreenState.PAUSE_OVERLAY ||
            screenState == MatchScreenClassifier.ScreenState.GAME_PLAN ||
            screenState == MatchScreenClassifier.ScreenState.MENU
        val pitchVisible = MatchScreenClassifier.isLiveMatch() ||
            try { PitchColorModel.current().isPitchFrame } catch (_: Throwable) { false }

        val assistMode = try { SmartAssistRepository.assistMode() } catch (_: Throwable) { com.assistant.AssistMode.REACTIVE_ASSIST }
        val shouldShow = inGame && enabled && !modOpen && !inSettings && !hardNonPitch && pitchVisible &&
            assistMode != com.assistant.AssistMode.VISUAL_HUD_ONLY
        val screenW = currentScreenWidth()
        val screenH = currentScreenHeight()

        mainHandler.post {
            if (!started) return@post
            padsVisible = shouldShow
            for (p in pads) {
                val showThis = shouldShow && if (p.slot == ButtonHubSlot.MANUAL_GK) {
                    manualGkPadEnabled
                } else {
                    assistMode == com.assistant.AssistMode.BUTTON_HUB && actionPadsEnabled
                }
                val desiredVis = if (showThis) View.VISIBLE else View.GONE
                if (p.view.visibility != desiredVis) {
                    p.view.visibility = desiredVis
                }
                if (showThis && screenW > screenH && screenW > 0 && screenH > 0) {
                    val (nx, ny) = resolveScreenNormCenter(p.slot)
                    val half = p.params.width / 2
                    val targetX = (nx * screenW - half).roundToInt().coerceIn(0, (screenW - p.params.width).coerceAtLeast(0))
                    val targetY = (ny * screenH - half).roundToInt().coerceIn(0, (screenH - p.params.height).coerceAtLeast(0))
                    if (abs(p.params.x - targetX) >= 3 || abs(p.params.y - targetY) >= 3) {
                        p.params.x = targetX
                        p.params.y = targetY
                        try { windowManager.updateViewLayout(p.view, p.params) } catch (_: Throwable) { }
                    }
                    try { OverlaySelfMask.publishHierarchy(p.maskTag, p.view) } catch (_: Throwable) { }
                } else {
                    try { OverlaySelfMask.clearPrefix(p.maskTag) } catch (_: Throwable) { }
                }
            }
        }
    }

    private fun createPad(slot: ButtonHubSlot, maskTag: String, label: String) {
        val density = context.resources.displayMetrics.density
        val sizePx = if (slot == ButtonHubSlot.MANUAL_GK) {
            (54f * density).roundToInt()
        } else {
            (62f * density).roundToInt()
        }

        val view = HubPadView(context, slot, label)
        val screenW = currentScreenWidth().coerceAtLeast(1)
        val screenH = currentScreenHeight().coerceAtLeast(1)
        val (nx, ny) = resolveScreenNormCenter(slot)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            windowType,
            // Touchable tiny pad; NOT focusable so eFootball keeps full window focus & audio/input.
            // Deliberately NO FLAG_HARDWARE_ACCELERATED to keep RAM near zero on 4GB Redmi 15C.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (nx * screenW - sizePx / 2f).roundToInt().coerceIn(0, (screenW - sizePx).coerceAtLeast(0))
            y = (ny * screenH - sizePx / 2f).roundToInt().coerceIn(0, (screenH - sizePx).coerceAtLeast(0))
        }

        val handle = PadHandle(slot, maskTag, view, lp)
        view.attachController(this, handle)
        view.visibility = View.GONE
        windowManager.addView(view, lp)
        handle.attached = true
        pads.add(handle)
    }

    private fun resolveScreenNormCenter(slot: ButtonHubSlot): Pair<Float, Float> {
        return when (slot) {
            ButtonHubSlot.THROUGH_MATCHUP ->
                ButtonMappingEngine.center(ButtonMappingEngine.Button.MATCHUP_THROUGH, ButtonMappingEngine.Orientation.LANDSCAPE)
            ButtonHubSlot.SHOOT_TACKLE ->
                ButtonMappingEngine.center(ButtonMappingEngine.Button.TACKLE_SHOOT, ButtonMappingEngine.Orientation.LANDSCAPE)
            ButtonHubSlot.PASS_SWITCH ->
                ButtonMappingEngine.center(ButtonMappingEngine.Button.SWITCH_PASS, ButtonMappingEngine.Orientation.LANDSCAPE)
            ButtonHubSlot.DASH_PRESSURE ->
                ButtonMappingEngine.center(ButtonMappingEngine.Button.DASH, ButtonMappingEngine.Orientation.LANDSCAPE)
            ButtonHubSlot.MANUAL_GK -> gkNormX to gkNormY
        }
    }

    private fun currentScreenWidth(): Int {
        val srcW = CameraProfile.sourceWidth
        val srcH = CameraProfile.sourceHeight
        if (srcW > srcH && srcW > 0) return srcW
        val dm = context.resources.displayMetrics
        return maxOf(dm.widthPixels, dm.heightPixels)
    }

    private fun currentScreenHeight(): Int {
        val srcW = CameraProfile.sourceWidth
        val srcH = CameraProfile.sourceHeight
        if (srcW > srcH && srcH > 0) return srcH
        val dm = context.resources.displayMetrics
        return minOf(dm.widthPixels, dm.heightPixels)
    }

    private fun onGkPadDragged(handle: PadHandle, newRawX: Float, newRawY: Float) {
        val screenW = currentScreenWidth().coerceAtLeast(1)
        val screenH = currentScreenHeight().coerceAtLeast(1)
        val half = handle.params.width / 2f
        val clampedX = (newRawX - half).roundToInt().coerceIn(0, (screenW - handle.params.width).coerceAtLeast(0))
        val clampedY = (newRawY - half).roundToInt().coerceIn(0, (screenH - handle.params.height).coerceAtLeast(0))
        handle.params.x = clampedX
        handle.params.y = clampedY
        gkNormX = ((clampedX + half) / screenW.toFloat()).coerceIn(0.06f, 0.94f)
        gkNormY = ((clampedY + half) / screenH.toFloat()).coerceIn(0.10f, 0.90f)
        try { windowManager.updateViewLayout(handle.view, handle.params) } catch (_: Throwable) { }
        try { OverlaySelfMask.publishHierarchy(handle.maskTag, handle.view) } catch (_: Throwable) { }
        prefs.edit().putFloat(KEY_GK_NX, gkNormX).putFloat(KEY_GK_NY, gkNormY).apply()
    }

    private class HubPadView(
        context: Context,
        private val slot: ButtonHubSlot,
        label: String
    ) : TextView(context) {

        private var controller: ButtonHubOverlayController? = null
        private var handle: PadHandle? = null

        private val density = context.resources.displayMetrics.density
        private val flickThresholdPx = 22f * density
        private val dragThresholdPx = 36f * density

        private var downRawX = 0f
        private var downRawY = 0f
        private var downTimeMs = 0L
        private var draggingGk = false

        private val ringDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }

        init {
            text = label
            gravity = Gravity.CENTER
            textSize = if (slot == ButtonHubSlot.MANUAL_GK) 11f else 9.5f
            setTextColor(
                if (slot == ButtonHubSlot.MANUAL_GK) Color.argb(235, 255, 240, 210)
                else Color.argb(165, 225, 255, 235)
            )
            background = ringDrawable
            applyIdleVisual()
        }

        fun attachController(ctrl: ButtonHubOverlayController, padHandle: PadHandle) {
            controller = ctrl
            handle = padHandle
        }

        private fun applyIdleVisual() {
            if (slot == ButtonHubSlot.MANUAL_GK) {
                ringDrawable.setColor(Color.argb(95, 18, 28, 44))
                ringDrawable.setStroke((2f * density).roundToInt(), Color.argb(190, 255, 183, 77))
            } else {
                // Ultra-subtle transparent ring so eFootball's native button label stays 100% readable underneath.
                ringDrawable.setColor(Color.argb(34, 14, 24, 34))
                ringDrawable.setStroke((1.5f * density).roundToInt(), Color.argb(115, 0, 230, 118))
            }
        }

        private fun applyActiveVisual(purpleStunning: Boolean, gkActive: Boolean) {
            when {
                gkActive -> {
                    ringDrawable.setColor(Color.argb(175, 229, 57, 53))
                    ringDrawable.setStroke((2.5f * density).roundToInt(), Color.argb(255, 255, 213, 79))
                }
                purpleStunning -> {
                    ringDrawable.setColor(Color.argb(120, 156, 39, 176))
                    ringDrawable.setStroke((2.5f * density).roundToInt(), Color.argb(235, 224, 64, 251))
                }
                else -> {
                    ringDrawable.setColor(Color.argb(95, 0, 200, 83))
                    ringDrawable.setStroke((2.5f * density).roundToInt(), Color.argb(235, 105, 240, 174))
                }
            }
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val now = System.currentTimeMillis()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downTimeMs = now
                    draggingGk = false
                    if (slot == ButtonHubSlot.MANUAL_GK) {
                        applyActiveVisual(purpleStunning = false, gkActive = true)
                        ButtonHubCoordinator.onManualGkButtonChanged(pressed = true, nowMs = now)
                    } else {
                        applyActiveVisual(purpleStunning = false, gkActive = false)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    if (slot == ButtonHubSlot.MANUAL_GK) {
                        // Allow relocating the GK pill if the user drags it far while holding >350ms
                        if ((draggingGk || (now - downTimeMs >= 350L && dist >= dragThresholdPx))) {
                            draggingGk = true
                            val h = handle
                            val c = controller
                            if (h != null && c != null) c.onGkPadDragged(h, event.rawX, event.rawY)
                        }
                    } else {
                        val preview = ClassicControlCatalog.classifyGesture(dx, dy, now - downTimeMs, flickThresholdPx)
                        val isPurple = preview == ButtonGestureKind.FLICK_LEFT || preview == ButtonGestureKind.FLICK_RIGHT
                        applyActiveVisual(purpleStunning = isPurple, gkActive = false)
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val holdMs = (now - downTimeMs).coerceAtLeast(0L)
                    applyIdleVisual()
                    if (slot == ButtonHubSlot.MANUAL_GK) {
                        val releaseGesture = if (draggingGk) {
                            ButtonGestureKind.TAP
                        } else {
                            ClassicControlCatalog.classifyGesture(dx, dy, holdMs, flickThresholdPx)
                        }
                        ButtonHubCoordinator.onManualGkButtonChanged(
                            pressed = false,
                            gestureOnRelease = releaseGesture,
                            holdMs = holdMs,
                            nowMs = now
                        )
                    } else {
                        val gesture = ClassicControlCatalog.classifyGesture(dx, dy, holdMs, flickThresholdPx)
                        ButtonHubCoordinator.onOverlayPadGesture(
                            slot = slot,
                            gesture = gesture,
                            holdDurationMs = holdMs,
                            nowMs = now
                        )
                    }
                    performClick()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    applyIdleVisual()
                    if (slot == ButtonHubSlot.MANUAL_GK) {
                        ButtonHubCoordinator.onManualGkButtonChanged(pressed = false, nowMs = now)
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        private const val PREFS_NAME = "splendor_button_hub_overlay"
        private const val KEY_ACTION_PADS = "action_pads_enabled"
        private const val KEY_GK_PAD = "manual_gk_pad_enabled"
        private const val KEY_GK_NX = "manual_gk_nx"
        private const val KEY_GK_NY = "manual_gk_ny"
        // Default Manual GK pill: cleanly above Shoot/Tackle (never covering any game button)
        private const val DEFAULT_GK_NX = 0.915f
        private const val DEFAULT_GK_NY = 0.34f
    }
}
