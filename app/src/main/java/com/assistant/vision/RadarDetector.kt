package com.assistant.vision

import com.assistant.latency.EngineAntiLatency
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Pure-heuristic bottom-center minimap / radar detector (zero ML/TFLite, < 0.08 ms).
 *
 * Measured on live eFootball landscape frames (640x288):
 *   Radar box occupies x in [0.41w, 0.59w], y in [0.78h, 0.96h], rendered as a
 *   translucent dark-green pitch overlay with crisp bright team dots and a white ball dot.
 *
 * Provides strong live-match evidence for [MatchScreenClassifier] even when OCR is shed,
 * plus radar-assisted ball and attack-axis cues.
 */
object RadarDetector {

    data class RadarState(
        val present: Boolean = false,
        val confidence: Float = 0f,
        val dotCount: Int = 0,
        val ballDotNormX: Float = 0.5f,
        val ballDotNormY: Float = 0.5f,
        val attackDirectionHint: Int = 0,
        val timestampMs: Long = 0L
    )

    val antiLatency = EngineAntiLatency(
        engineName = "RadarDetector",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1.5f
    )

    @Volatile
    private var latest: RadarState = RadarState()

    fun current(): RadarState = latest

    fun reset() {
        latest = RadarState()
    }

    fun detect(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        pitch: PitchColorModel.PitchModel = PitchColorModel.current()
    ): RadarState {
        if (width < 120 || height < 64 || rowStride < width * pixelStride || pixelStride < 3) {
            latest = RadarState()
            return latest
        }
        val t0 = System.nanoTime()
        val limit = buffer.limit()
        val x0 = (width * 0.415f).toInt().coerceIn(0, width - 1)
        val x1 = (width * 0.585f).toInt().coerceIn(x0 + 1, width)
        val y0 = (height * 0.785f).toInt().coerceIn(0, height - 1)
        val y1 = (height * 0.955f).toInt().coerceIn(y0 + 1, height)
        val boxW = (x1 - x0).coerceAtLeast(1)
        val boxH = (y1 - y0).coerceAtLeast(1)

        var sampled = 0
        var darkTint = 0
        var brightDots = 0
        var whiteBallSumX = 0f
        var whiteBallSumY = 0f
        var whiteBallPx = 0
        var warmDotsX = 0f
        var warmCount = 0
        var coolDotsX = 0f
        var coolCount = 0

        val grassLumRef = if (pitch.isPitchFrame) pitch.grassLum else 120
        val darkThreshold = (grassLumRef - 16).coerceIn(55, 118)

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
                    sampled++
                    if (lum in 22..darkThreshold && g >= r - 8 && g >= b - 8) {
                        darkTint++
                    } else if (lum >= 165 || abs(r - g) >= 48 || abs(b - g) >= 48) {
                        brightDots++
                        val nx = (x - x0).toFloat() / boxW.toFloat()
                        val ny = (y - y0).toFloat() / boxH.toFloat()
                        if (r >= 205 && g >= 205 && b >= 205 && abs(r - g) <= 22 && abs(g - b) <= 22) {
                            whiteBallSumX += nx
                            whiteBallSumY += ny
                            whiteBallPx++
                        } else if (r > b + 28) {
                            warmDotsX += nx
                            warmCount++
                        } else if (b > r + 24) {
                            coolDotsX += nx
                            coolCount++
                        }
                    }
                }
                x += 2
            }
            y += 2
        }

        val darkRatio = if (sampled > 0) darkTint.toFloat() / sampled.toFloat() else 0f
        val dotRatio = if (sampled > 0) brightDots.toFloat() / sampled.toFloat() else 0f
        // Real radar: translucent dark box (30%..92% dark tint) with sparse crisp dots (1%..28%),
        // never a solid black screen or solid white menu dialog.
        val present = pitch.isPitchFrame && darkRatio in 0.28f..0.94f && brightDots >= 6 && dotRatio <= 0.30f
        val confidence = if (!present) {
            0f
        } else {
            val tintScore = (darkRatio / 0.65f).coerceIn(0f, 1f)
            val dotScore = (brightDots / 28f).coerceIn(0.25f, 1f)
            (tintScore * 0.55f + dotScore * 0.45f).coerceIn(0f, 1f)
        }
        val ballNx = if (whiteBallPx > 0) (whiteBallSumX / whiteBallPx).coerceIn(0f, 1f) else 0.5f
        val ballNy = if (whiteBallPx > 0) (whiteBallSumY / whiteBallPx).coerceIn(0f, 1f) else 0.5f
        val dirHint = if (present && warmCount >= 4 && coolCount >= 4) {
            val warmMean = warmDotsX / warmCount
            val coolMean = coolDotsX / coolCount
            when {
                warmMean + 0.08f < coolMean -> 1
                coolMean + 0.08f < warmMean -> -1
                else -> 0
            }
        } else 0

        val state = RadarState(
            present = present,
            confidence = confidence,
            dotCount = brightDots,
            ballDotNormX = ballNx,
            ballDotNormY = ballNy,
            attackDirectionHint = dirHint,
            timestampMs = System.currentTimeMillis()
        )
        latest = state
        antiLatency.recordWork(System.nanoTime() - t0)
        return state
    }
}
