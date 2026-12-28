package com.assistant.vision

import com.assistant.latency.EngineAntiLatency
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Pure-heuristic per-frame adaptive pitch-grass colour model (zero ML/TFLite, < 0.05 ms).
 *
 * Samples a fast 24x12 grid across the playable pitch region into reusable fixed buffers
 * to determine median grass RGB, MAD tolerance, luminance, and pitch grass fraction.
 * Feeds [MatchScreenClassifier], [com.assistant.ControlMappingTrainer],
 * [com.assistant.PlayerDetector], [com.assistant.BallCandidateEngine], and
 * [com.assistant.FieldLineDetector].
 */
object PitchColorModel {

    data class PitchModel(
        val isPitchFrame: Boolean = false,
        val grassFraction: Float = 0f,
        val medianR: Int = 96,
        val medianG: Int = 138,
        val medianB: Int = 62,
        val tolR: Int = 24,
        val tolG: Int = 26,
        val tolB: Int = 24,
        val grassLum: Int = 122,
        val timestampMs: Long = 0L
    ) {
        fun isGrass(r: Int, g: Int, b: Int): Boolean {
            if (!isPitchFrame) {
                return g > r + 10 && g > b + 14 && g in 75..195 && r in 35..155 && b in 20..125
            }
            if (g > r + 6 && g > b + 8 &&
                abs(r - medianR) <= tolR &&
                abs(g - medianG) <= tolG &&
                abs(b - medianB) <= tolB
            ) return true
            val sum = r + g + b
            val grassSum = (medianR + medianG + medianB).coerceAtLeast(1)
            val lum = (r * 77 + g * 150 + b * 29) shr 8
            return g > r + 8 && g > b + 12 && sum >= 60 &&
                lum >= (grassLum shr 1) && lum <= (grassLum + 55) &&
                abs(g * grassSum - medianG * sum) * 20 <= grassSum * sum &&
                abs(b * grassSum - medianB * sum) * 20 <= grassSum * sum
        }

        /** True when a pixel in the playable pitch band strongly contrasts with grass (kits, ball, lines). */
        fun isNonGrassForeground(r: Int, g: Int, b: Int): Boolean {
            if (isGrass(r, g, b)) return false
            if (!isPitchFrame) return true
            val dr = abs(r - medianR)
            val dg = abs(g - medianG)
            val db = abs(b - medianB)
            return dr + dg + db >= (tolR + tolG + tolB)
        }
    }

    val antiLatency = EngineAntiLatency(
        engineName = "PitchColorModel",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1f
    )

    private const val GRID_X = 24
    private const val GRID_Y = 12
    private const val MAX_SAMPLES = GRID_X * GRID_Y
    private const val PITCH_GRASS_MIN_FRACTION = 0.22f

    private val lock = Any()
    private val sampleR = IntArray(MAX_SAMPLES)
    private val sampleG = IntArray(MAX_SAMPLES)
    private val sampleB = IntArray(MAX_SAMPLES)
    private val madBuf = IntArray(MAX_SAMPLES)

    @Volatile
    private var latest: PitchModel = PitchModel()

    fun current(): PitchModel = latest

    fun reset() {
        latest = PitchModel()
    }

    fun analyze(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): PitchModel {
        if (width < 32 || height < 32 || rowStride < width * pixelStride || pixelStride < 3) {
            return latest
        }
        val t0 = System.nanoTime()
        val limit = buffer.limit()
        val xStart = (width * 0.08f).toInt().coerceIn(0, width - 1)
        val xEnd = (width * 0.92f).toInt().coerceIn(xStart + 1, width)
        val yStart = (height * 0.18f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.82f).toInt().coerceIn(yStart + 1, height)
        val stepX = ((xEnd - xStart) / GRID_X).coerceAtLeast(1)
        val stepY = ((yEnd - yStart) / GRID_Y).coerceAtLeast(1)

        val result = synchronized(lock) {
            var total = 0
            var grass = 0
            var y = yStart
            var gy = 0
            while (y < yEnd && gy < GRID_Y) {
                val rowBase = y.toLong() * rowStride
                var x = xStart
                var gx = 0
                while (x < xEnd && gx < GRID_X) {
                    val idx = rowBase + x.toLong() * pixelStride
                    if (idx >= 0L && idx + 2L < limit) {
                        val off = idx.toInt()
                        val r = buffer.get(off).toInt() and 0xFF
                        val g = buffer.get(off + 1).toInt() and 0xFF
                        val b = buffer.get(off + 2).toInt() and 0xFF
                        total++
                        if (g > r + 8 && g > b + 12 && g in 70..200 && r in 30..160 && b in 15..130) {
                            if (grass < MAX_SAMPLES) {
                                sampleR[grass] = r
                                sampleG[grass] = g
                                sampleB[grass] = b
                            }
                            grass++
                        }
                    }
                    x += stepX
                    gx++
                }
                y += stepY
                gy++
            }
            val frac = if (total > 0) (grass.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
            val isPitch = frac >= PITCH_GRASS_MIN_FRACTION && grass >= 16
            if (!isPitch) {
                PitchModel(
                    isPitchFrame = false,
                    grassFraction = frac,
                    timestampMs = System.currentTimeMillis()
                )
            } else {
                val n = minOf(grass, MAX_SAMPLES)
                val medR = medianOf(sampleR, n)
                val medG = medianOf(sampleG, n)
                val medB = medianOf(sampleB, n)
                val tolR = (madOf(sampleR, n, medR) * 3 + 10).coerceIn(18, 36)
                val tolG = (madOf(sampleG, n, medG) * 3 + 10).coerceIn(20, 38)
                val tolB = (madOf(sampleB, n, medB) * 3 + 10).coerceIn(18, 36)
                val lum = (medR * 77 + medG * 150 + medB * 29) shr 8
                PitchModel(
                    isPitchFrame = true,
                    grassFraction = frac,
                    medianR = medR,
                    medianG = medG,
                    medianB = medB,
                    tolR = tolR,
                    tolG = tolG,
                    tolB = tolB,
                    grassLum = lum,
                    timestampMs = System.currentTimeMillis()
                )
            }
        }
        latest = result
        antiLatency.recordWork(System.nanoTime() - t0)
        return result
    }

    private fun medianOf(arr: IntArray, n: Int): Int {
        java.util.Arrays.sort(arr, 0, n)
        return arr[n / 2]
    }

    private fun madOf(arr: IntArray, n: Int, median: Int): Int {
        for (i in 0 until n) madBuf[i] = abs(arr[i] - median)
        java.util.Arrays.sort(madBuf, 0, n)
        return madBuf[n / 2]
    }
}
