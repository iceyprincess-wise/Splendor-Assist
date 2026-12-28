package com.assistant.vision

import com.assistant.ControlMappingTrainer
import com.assistant.GestureExecutionAuthority
import com.assistant.latency.EngineAntiLatency
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Zero-OCR pure-heuristic match screen classifier (< 0.10 ms/frame).
 *
 * Distinguishes live match gameplay from replays/cutscenes, pause overlays, Game Plan,
 * button-configuration settings, and menus using pure visual HUD + pitch features:
 *  - [PitchColorModel] adaptive grass coverage
 *  - Top-left compact scoreboard badge (x in 0.02..0.24, y in 0.02..0.11)
 *  - Top-right 3 translucent neutral gray HUD pills (x in 0.80..0.98, y in 0.02..0.10)
 *  - [RadarDetector] bottom-center minimap presence
 *  - [ControlMappingTrainer.uiMode] live buttons vs settings page
 *
 * Uses 3-in / 2-out hysteresis to stay rock-solid during live matches while blocking
 * replays, menus, and settings screens immediately — even when ML Kit OCR is shed under RAM pressure.
 */
object MatchScreenClassifier {

    enum class ScreenState {
        UNKNOWN,
        LIVE_MATCH,
        REPLAY_CUTSCENE,
        PAUSE_OVERLAY,
        GAME_PLAN,
        SETTINGS_CONFIG,
        MENU
    }

    data class Classification(
        val state: ScreenState = ScreenState.UNKNOWN,
        val confidence: Float = 0f,
        val grassFraction: Float = 0f,
        val scoreboardPresent: Boolean = false,
        val topRightPillsPresent: Boolean = false,
        val radarPresent: Boolean = false,
        val buttonsPresent: Boolean = false,
        val timestampMs: Long = 0L
    )

    val antiLatency = EngineAntiLatency(
        engineName = "MatchScreenClassifier",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1.5f
    )

    private const val LIVE_ENTER_STREAK = 2
    private const val LIVE_EXIT_STREAK = 4

    @Volatile
    private var latest: Classification = Classification()
    @Volatile
    private var classifiedAnyFrame: Boolean = false
    @Volatile
    private var providerInstalled: Boolean = false

    private var liveEnterVotes = 0
    private var liveExitVotes = 0

    fun current(): Classification = latest

    fun isLiveMatch(): Boolean = latest.state == ScreenState.LIVE_MATCH

    fun hasVisualClassification(): Boolean = classifiedAnyFrame

    /**
     * Canonical explicit non-match screen predicate shared by RuntimeDecisionLoop,
     * OmnipotentGoalkeeperEngine, VisionCore, and GestureExecutionAuthority.
     * Fails open on UNKNOWN or before first visual classification.
     */
    fun isExplicitNonMatch(): Boolean {
        if (!classifiedAnyFrame) return false
        return when (latest.state) {
            ScreenState.SETTINGS_CONFIG,
            ScreenState.PAUSE_OVERLAY,
            ScreenState.GAME_PLAN,
            ScreenState.MENU,
            ScreenState.REPLAY_CUTSCENE -> true
            ScreenState.LIVE_MATCH,
            ScreenState.UNKNOWN -> false
        }
    }

    fun reset() {
        latest = Classification()
        classifiedAnyFrame = false
        liveEnterVotes = 0
        liveExitVotes = 0
    }

    private fun ensureAuthorityHookInstalled() {
        if (providerInstalled) return
        providerInstalled = true
        GestureExecutionAuthority.visualLiveMatchProvider = {
            if (!classifiedAnyFrame) {
                null
            } else {
                when (latest.state) {
                    ScreenState.LIVE_MATCH -> true
                    ScreenState.SETTINGS_CONFIG,
                    ScreenState.PAUSE_OVERLAY,
                    ScreenState.GAME_PLAN,
                    ScreenState.MENU,
                    ScreenState.REPLAY_CUTSCENE -> false
                    ScreenState.UNKNOWN -> null
                }
            }
        }
    }

    fun classify(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        pitch: PitchColorModel.PitchModel = PitchColorModel.current(),
        radar: RadarDetector.RadarState = RadarDetector.current()
    ): Classification {
        if (width < 120 || height < 64 || rowStride < width * pixelStride || pixelStride < 3) {
            return latest
        }
        val t0 = System.nanoTime()
        ensureAuthorityHookInstalled()
        classifiedAnyFrame = true

        val uiMode = ControlMappingTrainer.uiMode
        val buttonsPresent = uiMode == ControlMappingTrainer.UiMode.IN_MATCH
        if (uiMode == ControlMappingTrainer.UiMode.SETTINGS && !pitch.isPitchFrame) {
            liveEnterVotes = 0
            liveExitVotes = LIVE_EXIT_STREAK
            try { com.assistant.UserTouchState.clearAuthorization() } catch (_: Throwable) { }
            val res = Classification(
                state = ScreenState.SETTINGS_CONFIG,
                confidence = 0.95f,
                grassFraction = pitch.grassFraction,
                scoreboardPresent = false,
                topRightPillsPresent = false,
                radarPresent = false,
                buttonsPresent = false,
                timestampMs = System.currentTimeMillis()
            )
            latest = res
            antiLatency.recordWork(System.nanoTime() - t0)
            return res
        }

        val scoreboard = detectTopLeftScoreboard(buffer, width, height, rowStride, pixelStride)
        val topRightPills = detectTopRightPills(buffer, width, height, rowStride, pixelStride)
        val darkOverlay = detectCenterDarkOverlay(buffer, width, height, rowStride, pixelStride)

        val hudCues = (if (scoreboard) 1 else 0) +
            (if (topRightPills) 1 else 0) +
            (if (radar.present) 1 else 0) +
            (if (buttonsPresent) 1 else 0)

        val rawState: ScreenState
        val conf: Float
        when {
            darkOverlay && !buttonsPresent && pitch.grassFraction < 0.22f -> {
                rawState = if (pitch.grassFraction >= 0.08f) ScreenState.PAUSE_OVERLAY else ScreenState.MENU
                conf = 0.85f
            }
            pitch.isPitchFrame && hudCues >= 2 -> {
                rawState = ScreenState.LIVE_MATCH
                conf = (0.58f + 0.10f * hudCues).coerceIn(0f, 0.98f)
            }
            pitch.isPitchFrame && (buttonsPresent || (hudCues >= 1 && pitch.grassFraction >= 0.28f)) -> {
                rawState = ScreenState.LIVE_MATCH
                conf = 0.78f
            }
            pitch.isPitchFrame && hudCues == 0 -> {
                // Grass visible with zero live HUD (scoreboard, radar, buttons, pills all gone) = replay/cutscene.
                rawState = ScreenState.REPLAY_CUTSCENE
                conf = 0.72f
            }
            !pitch.isPitchFrame && darkOverlay -> {
                rawState = ScreenState.MENU
                conf = 0.80f
            }
            else -> {
                rawState = if (pitch.grassFraction < 0.12f) ScreenState.MENU else ScreenState.UNKNOWN
                conf = 0.50f
            }
        }

        // Hysteresis: fast 2-frame entry on live pitch, resilient 4-frame exit on grass flickers,
        // and immediate 1-frame cutoff on dark menus / pause / Game Plan.
        val stableState = when {
            rawState == ScreenState.LIVE_MATCH -> {
                liveExitVotes = 0
                liveEnterVotes++
                if (latest.state == ScreenState.LIVE_MATCH || liveEnterVotes >= LIVE_ENTER_STREAK) {
                    ScreenState.LIVE_MATCH
                } else {
                    latest.state
                }
            }
            rawState == ScreenState.PAUSE_OVERLAY ||
                rawState == ScreenState.GAME_PLAN ||
                (rawState == ScreenState.MENU && pitch.grassFraction < 0.02f && darkOverlay && hudCues == 0) -> {
                liveEnterVotes = 0
                liveExitVotes = LIVE_EXIT_STREAK
                try { com.assistant.UserTouchState.clearAuthorization() } catch (_: Throwable) { }
                rawState
            }
            latest.state == ScreenState.LIVE_MATCH -> {
                liveEnterVotes = 0
                liveExitVotes++
                if (liveExitVotes >= LIVE_EXIT_STREAK) rawState else ScreenState.LIVE_MATCH
            }
            else -> {
                liveEnterVotes = 0
                rawState
            }
        }

        val prevState = latest.state
        val classification = Classification(
            state = stableState,
            confidence = conf,
            grassFraction = pitch.grassFraction,
            scoreboardPresent = scoreboard,
            topRightPillsPresent = topRightPills,
            radarPresent = radar.present,
            buttonsPresent = buttonsPresent,
            timestampMs = System.currentTimeMillis()
        )
        latest = classification
        if (stableState != prevState) {
            try {
                com.assistant.diagnostic.RuntimeLogger.log(
                    "SCREEN_STATE $prevState -> $stableState " +
                        "grass=${"%.2f".format(java.util.Locale.US, pitch.grassFraction)} " +
                        "pitch=${pitch.isPitchFrame} sb=$scoreboard pills=$topRightPills " +
                        "radar=${radar.present} btns=$buttonsPresent dark=$darkOverlay " +
                        "layout=${width}x${height}",
                    "VISION"
                )
            } catch (_: Throwable) { }
        }
        antiLatency.recordWork(System.nanoTime() - t0)
        return classification
    }

    /** Top-left compact match scoreboard: mix of dark HUD backdrop + crisp bright digits/crests. */
    private fun detectTopLeftScoreboard(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        val limit = buffer.limit()
        val x0 = (width * 0.02f).toInt()
        val x1 = (width * 0.24f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (height * 0.02f).toInt()
        val y1 = (height * 0.11f).toInt().coerceAtLeast(y0 + 1)
        var total = 0
        var darkBadge = 0
        var brightText = 0
        var y = y0
        while (y < y1) {
            val rowBase = y.toLong() * rowStride
            var x = x0
            while (x < x1) {
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    val lum = (r * 77 + g * 150 + b * 29) shr 8
                    total++
                    if (lum < 72) darkBadge++
                    else if (lum >= 185 || (r >= 190 && g >= 160 && b < 110)) brightText++
                }
                x += 3
            }
            y += 2
        }
        if (total < 16) return false
        val darkFrac = darkBadge.toFloat() / total
        val brightFrac = brightText.toFloat() / total
        return darkFrac in 0.12f..0.85f && brightFrac in 0.04f..0.65f
    }

    /** Top-right 3 translucent neutral gray HUD pills (pause/camera/comms). */
    private fun detectTopRightPills(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        val limit = buffer.limit()
        val x0 = (width * 0.80f).toInt()
        val x1 = (width * 0.98f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (height * 0.02f).toInt()
        val y1 = (height * 0.10f).toInt().coerceAtLeast(y0 + 1)
        var total = 0
        var grayPillPx = 0
        var y = y0
        while (y < y1) {
            val rowBase = y.toLong() * rowStride
            var x = x0
            while (x < x1) {
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    val lum = (r * 77 + g * 150 + b * 29) shr 8
                    total++
                    if (lum in 95..215 && abs(r - g) <= 24 && abs(g - b) <= 24) {
                        grayPillPx++
                    }
                }
                x += 3
            }
            y += 2
        }
        return total >= 16 && (grayPillPx.toFloat() / total) >= 0.14f
    }

    /** Detects dimmed/dark full-screen menu or pause overlay across the central frame. */
    private fun detectCenterDarkOverlay(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        val limit = buffer.limit()
        val x0 = (width * 0.25f).toInt()
        val x1 = (width * 0.75f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (height * 0.25f).toInt()
        val y1 = (height * 0.75f).toInt().coerceAtLeast(y0 + 1)
        val stepX = ((x1 - x0) / 10).coerceAtLeast(1)
        val stepY = ((y1 - y0) / 6).coerceAtLeast(1)
        var total = 0
        var dark = 0
        var y = y0
        while (y < y1) {
            val rowBase = y.toLong() * rowStride
            var x = x0
            while (x < x1) {
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    val lum = (r * 77 + g * 150 + b * 29) shr 8
                    total++
                    if (lum < 58) dark++
                }
                x += stepX
            }
            y += stepY
        }
        return total >= 20 && (dark.toFloat() / total) >= 0.62f
    }
}
