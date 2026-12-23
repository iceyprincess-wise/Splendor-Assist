package com.assistant.hub

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.assistant.AssistMode
import com.assistant.ControlMappingTrainer
import com.assistant.OverlayService
import com.assistant.SmartAssistRepository
import com.assistant.VisionTrust
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.runtime.RuntimeFrame
import com.assistant.vision.MatchScreenClassifier
import com.assistant.vision.OverlaySelfMask
import com.assistant.vision.PitchColorModel
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Read-Only Tactical HUD Overlay (Phase 4 — Unified 5-Domain Assist).
 *
 * Renders up to 5 crisp, non-touchable visual cues directly from [TacticalHudCueBuilder]
 * (open pass/through lane, carrier press halo + escape vector, live landscape offside line,
 * defending cutback threat line, and open goal corner / 1v1 GK rush alert).
 *
 * Constraints for 4 GB Redmi 15C + MediaProjection safety:
 *  - Strictly `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` (never intercepts thumb input).
 *  - Deliberately NO `FLAG_HARDWARE_ACCELERATED` to avoid a ~14 MB GPU surface allocation.
 *  - Zero white (`#FFFFFF`) strokes so white-blob ball/goalpost vision never sees HUD artifacts.
 *  - Strictly avoids the bottom-center Radar minimap (`y >= 0.72, x in 0.30..0.70`) and top HUD
 *    (`y <= 0.12`), and registers compact cue bounding rects into [OverlaySelfMask].
 *  - Zero object allocations inside `onDraw`.
 */
class TacticalHudOverlayController(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stabilizer = TacticalHudStabilizer()
    private var hudView: TacticalHudCanvasView? = null
    @Volatile private var started = false
    @Volatile private var attached = false
    @Volatile private var lastDrawPostMs = 0L
    @Volatile private var latestCueFrame = TacticalHudCueBuilder.TacticalHudFrame()

    fun start() {
        if (started) return
        started = true
        mainHandler.post {
            if (!started || attached) return@post
            try {
                val view = TacticalHudCanvasView(context)
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                view.visibility = View.GONE
                windowManager.addView(view, lp)
                hudView = view
                attached = true
                RuntimeLogger.log("TACTICAL_HUD_OVERLAY attached (non-touchable, non-HW-accel)", "HUD")
            } catch (t: Throwable) {
                RuntimeLogger.log("TACTICAL_HUD_OVERLAY start failed: ${t.message}", "HUD")
            }
        }
    }

    fun stop() {
        started = false
        stabilizer.reset()
        latestCueFrame = TacticalHudCueBuilder.TacticalHudFrame()
        try { OverlaySelfMask.clearPrefix(MASK_PREFIX) } catch (_: Throwable) { }
        mainHandler.post {
            val v = hudView
            if (v != null && attached) {
                try { windowManager.removeView(v) } catch (_: Throwable) { }
            }
            hudView = null
            attached = false
        }
    }

    /** Called immediately when the user switches AssistMode or toggles Visual HUD in ModMenu. */
    fun refreshVisibility() {
        if (!started) return
        val hardHide = isHardHidden()
        if (hardHide) {
            stabilizer.reset()
            latestCueFrame = TacticalHudCueBuilder.TacticalHudFrame()
        }
        val visible = stabilizer.stabilizeVisibility(
            rawVisible = !hardHide && isPitchVisible() && latestCueFrame.active,
            hardHide = hardHide
        )
        mainHandler.post {
            val v = hudView ?: return@post
            val desired = if (visible) View.VISIBLE else View.GONE
            if (v.visibility != desired) {
                v.visibility = desired
            }
            if (!visible) {
                v.clearCues()
                try { OverlaySelfMask.clearPrefix(MASK_PREFIX) } catch (_: Throwable) { }
            } else {
                v.updateCues(latestCueFrame)
                publishSelfMask(v.width, v.height, latestCueFrame)
            }
        }
    }

    /** Called from the vision coroutine right after [com.assistant.FrameAssembler.assemble]. */
    fun onRuntimeFrame(frame: RuntimeFrame?) {
        if (!started) return
        val hardHide = isHardHidden()
        if (hardHide) {
            stabilizer.stabilizeVisibility(rawVisible = false, hardHide = true)
            stabilizer.reset()
            if (latestCueFrame.active) {
                latestCueFrame = TacticalHudCueBuilder.TacticalHudFrame()
                refreshVisibility()
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastDrawPostMs < MIN_REDRAW_INTERVAL_MS) return
        lastDrawPostMs = nowMs

        val allowDraw = stabilizer.stabilizeVisibility(
            rawVisible = isPitchVisible(),
            hardHide = false
        )
        if (!allowDraw) {
            if (latestCueFrame.active) {
                stabilizer.reset()
                latestCueFrame = TacticalHudCueBuilder.TacticalHudFrame()
                refreshVisibility()
            }
            return
        }

        val rawCues = try {
            TacticalHudCueBuilder.build(frame)
        } catch (_: Throwable) {
            TacticalHudCueBuilder.TacticalHudFrame()
        }
        val cues = stabilizer.update(rawCues, nowMs)
        latestCueFrame = cues

        mainHandler.post {
            if (!started) return@post
            val v = hudView ?: return@post
            if (!cues.active || isHardHidden()) {
                if (v.visibility != View.GONE) {
                    v.visibility = View.GONE
                    v.clearCues()
                    try { OverlaySelfMask.clearPrefix(MASK_PREFIX) } catch (_: Throwable) { }
                }
                return@post
            }
            if (v.visibility != View.VISIBLE) {
                v.visibility = View.VISIBLE
            }
            v.updateCues(cues)
            publishSelfMask(v.width, v.height, cues)
        }
    }

    private fun isHardHidden(): Boolean {
        val hudRequested = try {
            SmartAssistRepository.visualHudOverlayEnabled() ||
                SmartAssistRepository.assistMode() == AssistMode.VISUAL_HUD_ONLY
        } catch (_: Throwable) { false }
        if (!hudRequested) return true
        val inGame = try { VisionTrust.isGameForeground() } catch (_: Throwable) { false }
        val enabled = try { SmartAssistRepository.enabled() } catch (_: Throwable) { false }
        val modOpen = try { OverlayService.isModMenuOpen() } catch (_: Throwable) { false }
        val inSettings = ControlMappingTrainer.uiMode == ControlMappingTrainer.UiMode.SETTINGS
        if (!inGame || !enabled || modOpen || inSettings) return true
        val screenState = try {
            MatchScreenClassifier.current().state
        } catch (_: Throwable) {
            MatchScreenClassifier.ScreenState.UNKNOWN
        }
        return screenState == MatchScreenClassifier.ScreenState.SETTINGS_CONFIG ||
            screenState == MatchScreenClassifier.ScreenState.PAUSE_OVERLAY ||
            screenState == MatchScreenClassifier.ScreenState.GAME_PLAN ||
            screenState == MatchScreenClassifier.ScreenState.MENU
    }

    private fun isPitchVisible(): Boolean =
        MatchScreenClassifier.isLiveMatch() ||
            try { PitchColorModel.current().isPitchFrame } catch (_: Throwable) { false }

    private fun publishSelfMask(viewW: Int, viewH: Int, cues: TacticalHudCueBuilder.TacticalHudFrame) {
        if (viewW <= 0 || viewH <= 0 || !cues.active) {
            try { OverlaySelfMask.clearPrefix(MASK_PREFIX) } catch (_: Throwable) { }
            return
        }
        val pad = (16f * context.resources.displayMetrics.density).roundToInt()

        val pass = cues.passLane
        if (pass != null) {
            val tx = (pass.endNormX * viewW).roundToInt()
            val ty = (pass.endNormY * viewH).roundToInt()
            OverlaySelfMask.publishScreenRect("$MASK_PREFIX/pass", tx - pad, ty - pad, tx + pad, ty + pad)
        } else {
            OverlaySelfMask.clear("$MASK_PREFIX/pass")
        }

        val press = cues.pressEscape
        if (press != null) {
            val cx = (press.carrierNormX * viewW).roundToInt()
            val cy = (press.carrierNormY * viewH).roundToInt()
            val ex = (press.escapeNormX * viewW).roundToInt()
            val ey = (press.escapeNormY * viewH).roundToInt()
            OverlaySelfMask.publishScreenRect(
                "$MASK_PREFIX/press",
                min(cx, ex) - pad,
                min(cy, ey) - pad,
                max(cx, ex) + pad,
                max(cy, ey) + pad
            )
        } else {
            OverlaySelfMask.clear("$MASK_PREFIX/press")
        }

        val offsideX = cues.offsideLineNormX
        if (offsideX != null) {
            val ox = (offsideX * viewW).roundToInt()
            val topY = ((TacticalHudCueBuilder.TOP_HUD_EXCLUSION_MAX_Y + 0.02f) * viewH).roundToInt()
            val botY = ((TacticalHudCueBuilder.RADAR_EXCLUSION_MIN_Y - 0.02f) * viewH).roundToInt()
            OverlaySelfMask.publishScreenRect("$MASK_PREFIX/offside", ox - 6, topY, ox + 6, botY)
        } else {
            OverlaySelfMask.clear("$MASK_PREFIX/offside")
        }

        val threat = cues.cutbackThreat
        if (threat != null) {
            val tx = (threat.endNormX * viewW).roundToInt()
            val ty = (threat.endNormY * viewH).roundToInt()
            OverlaySelfMask.publishScreenRect("$MASK_PREFIX/threat", tx - pad, ty - pad, tx + pad, ty + pad)
        } else {
            OverlaySelfMask.clear("$MASK_PREFIX/threat")
        }

        val goal = cues.goalCue
        if (goal != null) {
            val gx = (goal.targetNormX * viewW).roundToInt()
            val gy = (goal.targetNormY * viewH).roundToInt()
            val gPad = (pad * 1.4f).roundToInt()
            OverlaySelfMask.publishScreenRect("$MASK_PREFIX/goal", gx - gPad, gy - gPad, gx + gPad, gy + gPad)
        } else {
            OverlaySelfMask.clear("$MASK_PREFIX/goal")
        }
    }

    private class TacticalHudCanvasView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var current = TacticalHudCueBuilder.TacticalHudFrame()

        private val passLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(132, 0, 230, 118)
        }
        private val throughLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.3f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(140, 0, 229, 255)
        }
        private val pressAmberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(136, 255, 179, 0)
        }
        private val pressRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(148, 255, 82, 82)
        }
        private val offsidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            color = Color.argb(120, 255, 213, 79)
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 7f * density), 0f)
        }
        private val threatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.1f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(138, 255, 82, 82)
            pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
        }
        private val goalCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            color = Color.argb(145, 0, 229, 255)
        }
        private val gkAlertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
            color = Color.argb(150, 255, 109, 0)
        }
        private val gkLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textAlign = Paint.Align.CENTER
            textSize = 10.5f * density
            isFakeBoldText = true
            color = Color.argb(155, 255, 179, 0)
        }

        fun updateCues(cues: TacticalHudCueBuilder.TacticalHudFrame) {
            current = cues
            invalidate()
        }

        fun clearCues() {
            current = TacticalHudCueBuilder.TacticalHudFrame()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cues = current
            if (!cues.active) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // 1. Live Landscape Offside Line (strictly between Top HUD and Radar minimap)
            cues.offsideLineNormX?.let { oxNorm ->
                val ox = oxNorm * w
                val topY = (TacticalHudCueBuilder.TOP_HUD_EXCLUSION_MAX_Y + 0.02f) * h
                val botY = (TacticalHudCueBuilder.RADAR_EXCLUSION_MIN_Y - 0.02f) * h
                canvas.drawLine(ox, topY, ox, botY, offsidePaint)
            }

            // 2. Open Pass / Through-Ball Lane
            cues.passLane?.let { lane ->
                val sx = lane.startNormX * w
                val sy = lane.startNormY * h
                val ex = lane.endNormX * w
                val ey = lane.endNormY * h
                val p = if (lane.isThroughBall) throughLinePaint else passLinePaint
                drawArrowLine(canvas, sx, sy, ex, ey, 9f * density, p)
                canvas.drawCircle(ex, ey, 11f * density, p)
            }

            // 3. Carrier Press Halo + Escape Vector
            cues.pressEscape?.let { press ->
                val cx = press.carrierNormX * w
                val cy = press.carrierNormY * h
                val ex = press.escapeNormX * w
                val ey = press.escapeNormY * h
                val isTight = press.tier == VisionSurroundingsAnalyzer.PressureTier.TIGHT
                val p = if (isTight) pressRedPaint else pressAmberPaint
                canvas.drawCircle(cx, cy, 16f * density, p)
                drawArrowLine(canvas, cx, cy, ex, ey, 8f * density, p)
            }

            // 4. Defending Cutback Threat Lane
            cues.cutbackThreat?.let { threat ->
                val sx = threat.startNormX * w
                val sy = threat.startNormY * h
                val ex = threat.endNormX * w
                val ey = threat.endNormY * h
                canvas.drawLine(sx, sy, ex, ey, threatPaint)
                canvas.drawCircle(ex, ey, 10f * density, pressRedPaint)
            }

            // 5. Open Goal Corner / 1v1 GK Rush Alert
            cues.goalCue?.let { goal ->
                val gx = goal.targetNormX * w
                val gy = goal.targetNormY * h
                if (goal.isGkRushAlert) {
                    canvas.drawCircle(gx, gy, 18f * density, gkAlertPaint)
                    canvas.drawText("GK", gx, gy + 4f * density, gkLabelPaint)
                } else {
                    val r = 12f * density
                    canvas.drawCircle(gx, gy, r, goalCornerPaint)
                    canvas.drawLine(gx - r * 1.3f, gy, gx + r * 1.3f, gy, goalCornerPaint)
                    canvas.drawLine(gx, gy - r * 1.3f, gx, gy + r * 1.3f, goalCornerPaint)
                }
            }
        }

        private fun drawArrowLine(
            canvas: Canvas,
            sx: Float,
            sy: Float,
            ex: Float,
            ey: Float,
            headLen: Float,
            paint: Paint
        ) {
            canvas.drawLine(sx, sy, ex, ey, paint)
            val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
            val spread = 0.52
            val x1 = ex - (headLen * cos(angle - spread)).toFloat()
            val y1 = ey - (headLen * sin(angle - spread)).toFloat()
            val x2 = ex - (headLen * cos(angle + spread)).toFloat()
            val y2 = ey - (headLen * sin(angle + spread)).toFloat()
            canvas.drawLine(ex, ey, x1, y1, paint)
            canvas.drawLine(ex, ey, x2, y2, paint)
        }
    }

    companion object {
        private const val MASK_PREFIX = "tactical_hud"
        private const val MIN_REDRAW_INTERVAL_MS = 90L
    }
}
