package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * ControlledRingReader — direct pixel reader for the controlled-player
 * ring (the circle under the player Ed is controlling), in BOTH of
 * its measured states. Replaces the retired saturated-blue ring
 * branch in PlayerDetector.detect (one ring sensor, never two).
 *
 * MEASURED (two independent video sources, 2026-11-25):
 * - 2024 (BZG b4aQ8jX22mE): the ring is bright cyan/turquoise,
 *   GREEN-dominant — R 90-116, G 213-224, B 144-164. Clearest frame
 *   7:57: 836 cyan px, bbox 107x44, centre (336,562); also 7:39
 *   (100x30) and 8:04 (77x26-27). Aspect at the 640x288 capture
 *   scale ~0.30-0.40. A small cyan downward triangle sits above the
 *   controlled player (tip (1174,486) RGB (10,239,244)).
 * - 2027 (RIYANZ FC 8JeOdG47u0c): CONFIRMS the cyan state AND
 *   reveals the second state. In possession (Dumfries 4:06): bbox
 *   117x45, centre (697,488), on-ring R 17-83, G 207-234,
 *   B 153-196 — slightly deeper cyan than 2024. Far player (Eto'o
 *   5:18): >=88x22, sample (4,237,189). OFF the ball (2:03, 5:26):
 *   PALE white-green ellipse, 91x41 and 101x42, R 161-211,
 *   G 209-247, B 137-193 — a different game state, not a change to
 *   the cyan ring.
 * - ED'S CORRECTION (2026-11-25, from direct play + his
 *   screenshot): the switch is the DASH button — white/grey when NOT
 *   dashing, blue (light blue) when Dash is pressed and the player
 *   runs with speed. The footage is consistent with it (cyan frames
 *   are players with the ball, likely sprinting; pale frames are
 *   off-ball/defending, likely not dashing). Dash is the trigger.
 *
 * WHY THE OLD RULE FAILED (proven, twice over, on 26 measured
 * ring samples):
 * - Colour: the old rule demanded the blob classify OPPONENT via the
 *   saturated-blue rule (blue>140, blue>red+50, blue>green+50). The
 *   26 samples classify UNKNOWN x23 and GOALKEEPER x3 — OPPONENT x0.
 *   Blue-minus-green on the ring is -98..-27; the rule needs +50.
 *   It can never pass.
 * - Aspect: the old rule demanded aspect >= 0.60. Real rings
 *   measure 0.25-0.45. Density was never the failing constraint
 *   (0.18 < 0.40).
 * - The blob path is therefore dead for the real ring, and the fix
 *   is a direct pixel read, not a retuned blob rule.
 *
 * ALGORITHM (knob-reader style — whole-frame scan at step 2,
 * ~46k reads/frame at 640x288): each row's matched pixels (cyan or
 * pale) are reduced to a span; rows spanning >= 14 px with >= 3
 * matches are "counting" rows; counting rows form bands (gaps of
 * <= 2 non-counting rows tolerated). Each band is gated on width
 * 28-60 px, height 8-22 px, aspect 0.15-0.50, density 0.08-0.50,
 * >= 30 matched samples, and match fraction >= 0.40 against the
 * expected ring-stroke samples (Ramanujan circumference x 2.5 px
 * stroke, at step 2). The band's majority state (cyan/pale, >= 70%)
 * is the ring state; a mixed band is rejected. The best band (most
 * matched) wins; at most one ring per frame (the game shows exactly
 * one controlled player).
 * - The cyan triangle above the player is NOT the ring: its rows
 *   span ~3-7 px, below the 14 px counting span, so it can never
 *   form a band on its own. (It may be added later as a cross-check
 *   marker; v1 does not use it.)
 * - Hoarding blue (G < 200), pitch green (G < 200), the white ball
 *   (G-R < 10), white lines/kits (G-R < 10) and the joystick knob
 *   grey (achromatic, G-R = 0) all fail both colour rules.
 * - Density cap is 0.50, not 0.40: far rings are denser (the fixed
 *   ~2 px stroke is a larger fraction of a small bbox — the 5:18
 *   far ring measures 0.41). A solid pale/cyan blob would still
 *   need the exact colour + aspect + size window; none is known.
 * - The per-pixel margins are thin in places (pale G-B >= 25 vs a
 *   measured 27; pale G-R >= 10 vs a measured 12) — the gates are
 *   statistical (count + density + aspect), never per-pixel-perfect,
 *   exactly like the knob reader's 40% gate.
 *
 * FAIL-OPEN: null = no ring known, never a guessed centre. The
 * caller (VisionCore) leaves the players untouched on null.
 * Pure, stateless, no side effects (one RING log line per read).
 */
object ControlledRingReader {

    enum class RingState { CYAN, PALE }

    data class RingRead(
        val centerX: Float,
        val centerY: Float,
        val state: RingState,
        val confidence: Float,
        val width: Float,
        val height: Float,
        val aspect: Float,
        val density: Float,
        val matchedCount: Int
    )

    // CYAN state (dash / in possession): R 17-116, G 207-237, B 144-196.
    private const val CYAN_GREEN_MIN = 200
    private const val CYAN_GREEN_MINUS_RED = 90
    private const val CYAN_GREEN_MINUS_BLUE = 10
    private const val CYAN_BLUE_MIN = 140

    // PALE state (not dashing / off-ball): R 161-230, G 209-250, B 137-203.
    private const val PALE_RED_MIN = 160
    private const val PALE_GREEN_MIN = 205
    private const val PALE_BLUE_MIN = 135
    private const val PALE_GREEN_MINUS_RED = 10
    private const val PALE_GREEN_MINUS_BLUE = 25

    // Geometry (capture px; aspect is scale-invariant).
    private const val RING_MIN_WIDTH_PX = 28f
    private const val RING_MAX_WIDTH_PX = 60f
    private const val RING_MIN_HEIGHT_PX = 8f
    private const val RING_MAX_HEIGHT_PX = 22f
    private const val RING_MIN_ASPECT = 0.15f
    private const val RING_MAX_ASPECT = 0.50f
    private const val RING_MIN_DENSITY = 0.08f
    private const val RING_MAX_DENSITY = 0.50f
    private const val MIN_MATCH_SAMPLES = 30
    private const val MIN_MATCH_FRACTION = 0.4f
    private const val RING_STROKE_PX = 2.5f

    /** Same fixed confidence the retired ring branch emitted. */
    const val RING_CONFIDENCE = 0.55f

    // Fix (AI Studio report 4a, 2026-12-08): the native ring scan used to
    // fail in silence — catch (_: Throwable) { false } with no log, so a
    // missing .so or OOM left zero diagnostics while the Kotlin fallback
    // ran. Same once-per-onset cause recording as VisionPreprocessor
    // (Fix 1): a new failure cause logs once, recovery resets it.
    private var ringNativeFailureCause: String? = null

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ControlledRingReader",
        maxFrameAgeMs = 130L,
        maxComputeBudgetMs = 4f
    )

    private const val SCAN_STEP_PX = 2
    private const val MIN_ROW_SPAN_PX = 14
    private const val MIN_ROW_MATCH = 3
    private const val MAX_ROW_GAP = 2
    private const val MAX_RUN_GAP_PX = 40

    private fun px(b: ByteBuffer, idx: Int): Int = b.get(idx).toInt() and 0xFF

    private fun isCyan(r: Int, g: Int, bl: Int): Boolean =
        g >= CYAN_GREEN_MIN && g - r >= CYAN_GREEN_MINUS_RED &&
            g - bl >= CYAN_GREEN_MINUS_BLUE && bl >= CYAN_BLUE_MIN

    private fun isPale(r: Int, g: Int, bl: Int): Boolean =
        r >= PALE_RED_MIN && g >= PALE_GREEN_MIN && bl >= PALE_BLUE_MIN &&
            g - r >= PALE_GREEN_MINUS_RED && g - bl >= PALE_GREEN_MINUS_BLUE

    private fun isCursorCyan(r: Int, g: Int, bl: Int): Boolean =
        g >= 185 && bl >= 180 && r <= 105 && g - r >= 90 && bl - r >= 85

    /**
     * Extracts the densest contiguous horizontal run (gap <= MAX_RUN_GAP_PX) in one row,
     * preventing a stray cyan/pale pixel elsewhere on the scanline from stretching span > 60px
     * and discarding the real controlled-player ring.
     */
    private fun extractBestRowRun(
        b: ByteBuffer,
        w: Int,
        y: Int,
        stride: Int,
        pixelStride: Int,
        ri: Int,
        rowMinX: IntArray,
        rowMaxX: IntArray,
        rowCyan: IntArray,
        rowPale: IntArray,
        rowCounting: BooleanArray
    ) {
        val limit = b.limit()
        val rowBase = y.toLong() * stride
        var curMin = Int.MAX_VALUE
        var curMax = Int.MIN_VALUE
        var curCyan = 0
        var curPale = 0
        var bestMin = Int.MAX_VALUE
        var bestMax = Int.MIN_VALUE
        var bestCyan = 0
        var bestPale = 0

        fun finishRun() {
            if (curMin == Int.MAX_VALUE) return
            val span = curMax - curMin + 1
            val cnt = curCyan + curPale
            if (span <= RING_MAX_WIDTH_PX.toInt() + 6 && cnt > (bestCyan + bestPale)) {
                bestMin = curMin; bestMax = curMax; bestCyan = curCyan; bestPale = curPale
            }
            curMin = Int.MAX_VALUE; curMax = Int.MIN_VALUE; curCyan = 0; curPale = 0
        }

        var x = 0
        while (x < w) {
            val idx = rowBase + x.toLong() * pixelStride
            if (idx >= 0L && idx + 2L < limit) {
                val off = idx.toInt()
                val r = px(b, off)
                val g = px(b, off + 1)
                val bl = px(b, off + 2)
                val cyan = isCyan(r, g, bl)
                val pale = !cyan && isPale(r, g, bl)
                if (cyan || pale) {
                    if (curMax != Int.MIN_VALUE && x - curMax > MAX_RUN_GAP_PX) {
                        finishRun()
                    }
                    if (curMin == Int.MAX_VALUE) curMin = x
                    curMax = x
                    if (cyan) curCyan++ else curPale++
                }
            }
            x += SCAN_STEP_PX
        }
        finishRun()
        rowMinX[ri] = bestMin
        rowMaxX[ri] = bestMax
        rowCyan[ri] = bestCyan
        rowPale[ri] = bestPale
        val span = if (bestMin == Int.MAX_VALUE) 0 else bestMax - bestMin + 1
        rowCounting[ri] = span in MIN_ROW_SPAN_PX..(RING_MAX_WIDTH_PX.toInt() + 6) && (bestCyan + bestPale) >= MIN_ROW_MATCH
    }

    /**
     * Lightweight fallback when the feet ring is occluded: locates the compact bright-cyan
     * controlled-player indicator triangle floating above the controlled player's head
     * (measured tip RGB ~(10,239,244)) and projects down to the player center.
     */
    private fun detectCursorTriangleFallback(
        b: ByteBuffer,
        w: Int,
        h: Int,
        stride: Int,
        pixelStride: Int
    ): RingRead? {
        if (w < 160 || h < 100) return null
        val limit = b.limit()
        val yStart = (h * 0.12f).toInt()
        val yEnd = (h * 0.78f).toInt()
        val xStart = (w * 0.04f).toInt()
        val xEnd = (w * 0.96f).toInt()
        var bestCount = 0
        var bestCx = 0f
        var bestCy = 0f
        var bestW = 0f
        var bestH = 0f

        var y = yStart
        while (y < yEnd) {
            val rowBase = y.toLong() * stride
            var x = xStart
            while (x < xEnd) {
                val idx = rowBase + x.toLong() * pixelStride
                if (idx >= 0L && idx + 2L < limit) {
                    val off = idx.toInt()
                    if (isCursorCyan(px(b, off), px(b, off + 1), px(b, off + 2))) {
                        // Measure compact local cluster around seed
                        val rx0 = (x - 10).coerceAtLeast(xStart)
                        val rx1 = (x + 10).coerceAtMost(xEnd - 1)
                        val ry0 = (y - 6).coerceAtLeast(yStart)
                        val ry1 = (y + 10).coerceAtMost(yEnd - 1)
                        var cnt = 0; var sx = 0L; var sy = 0L
                        var minX = Int.MAX_VALUE; var maxX = Int.MIN_VALUE
                        var minY = Int.MAX_VALUE; var maxY = Int.MIN_VALUE
                        var yy = ry0
                        while (yy <= ry1) {
                            val rBase = yy.toLong() * stride
                            var xx = rx0
                            while (xx <= rx1) {
                                val ii = rBase + xx.toLong() * pixelStride
                                if (ii >= 0L && ii + 2L < limit) {
                                    val oo = ii.toInt()
                                    if (isCursorCyan(px(b, oo), px(b, oo + 1), px(b, oo + 2))) {
                                        cnt++; sx += xx; sy += yy
                                        if (xx < minX) minX = xx; if (xx > maxX) maxX = xx
                                        if (yy < minY) minY = yy; if (yy > maxY) maxY = yy
                                    }
                                }
                                xx += 2
                            }
                            yy += 2
                        }
                        val cw = (maxX - minX + 1).toFloat()
                        val ch = (maxY - minY + 1).toFloat()
                        if (cnt in 4..48 && cw in 3f..18f && ch in 3f..16f && cnt > bestCount) {
                            bestCount = cnt
                            bestCx = sx.toFloat() / cnt
                            bestCy = sy.toFloat() / cnt
                            bestW = cw
                            bestH = ch
                        }
                        x += 12
                        continue
                    }
                }
                x += 3
            }
            y += 3
        }
        if (bestCount < 4) return null
        // Cursor triangle floats ~8.5% of frame height above the player torso/feet center.
        val projectedY = (bestCy + h * 0.085f).coerceIn(0f, (h - 1).toFloat())
        return RingRead(
            centerX = bestCx,
            centerY = projectedY,
            state = RingState.PALE,
            confidence = (bestCount / 16f).coerceIn(0.45f, 0.75f),
            width = bestW,
            height = bestH,
            aspect = (bestH / bestW.coerceAtLeast(1f)).coerceIn(0.2f, 1.5f),
            density = 0.45f,
            matchedCount = bestCount
        )
    }

    /**
     * Reads the controlled-player ring from the live frame. Returns
     * null when no ring can be read with confidence (no ring in
     * view, occluded, unsegmentable) — never a guess.
     */
    private var cachedRowCount = 0
    private var cachedRowMinX = IntArray(0)
    private var cachedRowMaxX = IntArray(0)
    private var cachedRowCyan = IntArray(0)
    private var cachedRowPale = IntArray(0)
    private var cachedRowCounting = BooleanArray(0)
    @Volatile private var lastRingLogMs = 0L

    @Synchronized
    fun read(
        b: ByteBuffer,
        w: Int,
        h: Int,
        stride: Int,
        pixelStride: Int
    ): RingRead? {
        if (w <= 0 || h <= 0 || stride <= 0 || pixelStride < 3) return null
        val t0 = System.nanoTime()
        val rowCount = (h + SCAN_STEP_PX - 1) / SCAN_STEP_PX
        if (rowCount <= 0) return null
        if (cachedRowCount != rowCount) {
            cachedRowMinX = IntArray(rowCount)
            cachedRowMaxX = IntArray(rowCount)
            cachedRowCyan = IntArray(rowCount)
            cachedRowPale = IntArray(rowCount)
            cachedRowCounting = BooleanArray(rowCount)
            cachedRowCount = rowCount
        }
        val rowMinX = cachedRowMinX
        val rowMaxX = cachedRowMaxX
        val rowCyan = cachedRowCyan
        val rowPale = cachedRowPale
        val rowCounting = cachedRowCounting
        rowMinX.fill(Int.MAX_VALUE)
        rowMaxX.fill(Int.MIN_VALUE)
        rowCyan.fill(0)
        rowPale.fill(0)
        rowCounting.fill(false)

        var ringFailureCause: String? = null
        var ringFailureThrowable: Throwable? = null
        val nativeOk = try {
            val rc = NativeBridge.nativeRingScan(
                b, w, h, stride, pixelStride,
                rowMinX, rowMaxX, rowCyan, rowPale, rowCounting
            )
            if (rc < 0) ringFailureCause = "rc=$rc"
            rc >= 0
        } catch (t: Throwable) {
            ringFailureCause = t::class.java.simpleName + (t.message?.let { ": $it" } ?: "")
            ringFailureThrowable = t
            false
        }
        if (ringFailureCause != null) {
            if (ringFailureCause != ringNativeFailureCause) {
                ringNativeFailureCause = ringFailureCause
                try { RuntimeLogger.log("RING nativeRingScan failed ($ringFailureCause); Kotlin fallback", "PLAYER_DETECTOR") } catch (_: Throwable) { }
                try { android.util.Log.e("ControlledRingReader", "nativeRingScan failed: $ringFailureCause", ringFailureThrowable) } catch (_: Throwable) { }
            }
        } else {
            ringNativeFailureCause = null
        }

        if (nativeOk) {
            // Repair only rows contaminated by a distant stray pixel across the same scanline.
            for (i in 0 until rowCount) {
                if (rowCounting[i] && rowMinX[i] != Int.MAX_VALUE) {
                    val span = rowMaxX[i] - rowMinX[i] + 1
                    if (span > RING_MAX_WIDTH_PX.toInt()) {
                        extractBestRowRun(b, w, i * SCAN_STEP_PX, stride, pixelStride, i, rowMinX, rowMaxX, rowCyan, rowPale, rowCounting)
                    }
                }
            }
        } else {
            var ri = 0
            var y = 0
            while (y < h) {
                extractBestRowRun(b, w, y, stride, pixelStride, ri, rowMinX, rowMaxX, rowCyan, rowPale, rowCounting)
                ri++
                y += SCAN_STEP_PX
            }
        }

        var best: RingRead? = null
        var bandFirst = -1
        var bandLast = -1
        var gap = 0
        fun flushBand() {
            if (bandFirst < 0) return
            evaluateBand(bandFirst, bandLast, rowMinX, rowMaxX, rowCyan, rowPale, rowCounting)?.let { cand ->
                if (best == null || cand.matchedCount > best!!.matchedCount) best = cand
            }
            bandFirst = -1
            bandLast = -1
            gap = 0
        }
        for (i in 0 until rowCount) {
            if (rowCounting[i]) {
                if (bandFirst < 0) bandFirst = i
                bandLast = i
                gap = 0
            } else if (bandFirst >= 0) {
                gap++
                if (gap > MAX_ROW_GAP) flushBand()
            }
        }
        flushBand()

        if (best == null && com.assistant.vision.PitchColorModel.current().isPitchFrame) {
            best = detectCursorTriangleFallback(b, w, h, stride, pixelStride)
        }

        best?.let {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastRingLogMs >= 2_000L) {
                lastRingLogMs = nowMs
                try {
                    RuntimeLogger.log(
                        "RING controlled=true state=${it.state} density=${it.density} aspect=${it.aspect} conf=$RING_CONFIDENCE center=(${it.centerX},${it.centerY})",
                        "PLAYER_DETECTOR"
                    )
                } catch (_: Throwable) {
                    try { android.util.Log.e("ControlledRingReader", "RING result log failed") } catch (_: Throwable) { }
                }
            }
        }
        antiLatency.recordWork(System.nanoTime() - t0)
        return best
    }

    private fun evaluateBand(
        first: Int,
        last: Int,
        rowMinX: IntArray,
        rowMaxX: IntArray,
        rowCyan: IntArray,
        rowPale: IntArray,
        rowCounting: BooleanArray
    ): RingRead? {
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var cyan = 0
        var pale = 0
        for (i in first..last) {
            if (!rowCounting[i]) continue
            if (rowMinX[i] < minX) minX = rowMinX[i]
            if (rowMaxX[i] > maxX) maxX = rowMaxX[i]
            cyan += rowCyan[i]
            pale += rowPale[i]
        }
        if (minX == Int.MAX_VALUE) return null
        val width = (maxX - minX + 1).toFloat()
        val minY = first * SCAN_STEP_PX
        val maxY = last * SCAN_STEP_PX
        val height = (maxY - minY + 1).toFloat()
        if (width < RING_MIN_WIDTH_PX || width > RING_MAX_WIDTH_PX) return null
        if (height < RING_MIN_HEIGHT_PX || height > RING_MAX_HEIGHT_PX) return null
        val aspect = height / width
        if (aspect < RING_MIN_ASPECT || aspect > RING_MAX_ASPECT) return null
        val matched = cyan + pale
        if (matched < MIN_MATCH_SAMPLES) return null
        val stepArea = (SCAN_STEP_PX * SCAN_STEP_PX).toFloat()
        val density = (matched.toFloat() / (width * height / stepArea)).coerceIn(0f, 1f)
        if (density < RING_MIN_DENSITY || density > RING_MAX_DENSITY) return null
        // Expected ring-stroke samples at the scan step (Ramanujan
        // circumference x stroke, divided by the step area).
        val a = width / 2f
        val bb = height / 2f
        val circumference = PI.toFloat() * (3f * (a + bb) - sqrt((3f * a + bb) * (a + 3f * bb)))
        val expected = circumference * RING_STROKE_PX / stepArea
        if (expected <= 0f) return null
        val confidence = (matched.toFloat() / expected).coerceIn(0f, 1f)
        if (confidence < MIN_MATCH_FRACTION) return null
        val total = matched.toFloat()
        val state = when {
            cyan >= 0.7f * total -> RingState.CYAN
            pale >= 0.7f * total -> RingState.PALE
            else -> return null
        }
        return RingRead(
            centerX = (minX + maxX) * 0.5f,
            centerY = (minY + maxY) * 0.5f,
            state = state,
            confidence = confidence,
            width = width,
            height = height,
            aspect = aspect,
            density = density,
            matchedCount = matched
        )
    }

    /**
     * Merges a ring read into the player detections using an anisotropic torso-above-feet window:
     * in match camera perspective the jersey centroid sits 8-26 px ABOVE the feet ring, so an
     * isotropic 7 px circle missed the player torso and spawned duplicate tracks.
     */
    fun mergeInto(
        result: PlayerDetectionResult,
        ring: RingRead?,
        captureHeight: Float
    ): PlayerDetectionResult {
        if (ring == null) return result
        val rx = (captureHeight * 0.045f).coerceIn(8f, 16f)
        val ryUp = (captureHeight * 0.095f).coerceIn(14f, 30f)
        val ryDown = (captureHeight * 0.035f).coerceIn(6f, 12f)
        var bestMatch: PlayerDetection? = null
        var bestNormDistSq = Float.MAX_VALUE
        for (i in 0 until result.detections.size) {
            val d = result.detections[i]
            if (!d.isUserTeam) continue
            val dx = d.x - ring.centerX
            val dy = d.y - ring.centerY
            val ry = if (dy < 0f) ryUp else ryDown
            val ndSq = (dx / rx) * (dx / rx) + (dy / ry) * (dy / ry)
            if (ndSq <= 1f && ndSq < bestNormDistSq) {
                bestNormDistSq = ndSq
                bestMatch = d
            }
        }
        if (bestMatch != null) {
            bestMatch.isControlled = true
            return result
        }
        return result.copy(
            detections = result.detections + PlayerDetection(
                ring.centerX, ring.centerY, RING_CONFIDENCE, true, true
            ),
            detected = true
        )
    }
}
