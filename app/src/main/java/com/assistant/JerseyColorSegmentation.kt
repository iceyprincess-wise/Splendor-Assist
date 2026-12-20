package com.assistant

object JerseyColorSegmentation {

    enum class Team {
        USER,
        OPPONENT,
        GOALKEEPER,
        UNKNOWN
    }

    data class ClassificationResult(
        val team: Team,
        val confidence: Float
    )

    /**
     * Live team classifier (6a rewrite — the old rules assumed a RED user
     * shirt and classified ALL THREE of Ed's current strips UNKNOWN,
     * proven by running the old rules on the measured medians).
     *
     * Ground truth (measured 2026-11-19 from his screenshots, PLAN.md
     * kits audit): 1st Dortmund YELLOW shirt (median 179,150,42);
     * 2nd Dortmund BLACK shirt (30,27,37); 3rd Coke Limited Kit (ARG)
     * BLACK shirt (33,32,43) + light-blue/white striped shorts
     * (median 115,146,171). Means agree with the same verdicts.
     *
     * Rules (checked in this order — light-blue must precede the
     * saturated-blue opponent rule, which it would otherwise miss):
     * - YELLOW-dominant -> USER (1st kit shirt).
     * - LIGHT-BLUE-dominant -> USER (3rd kit shorts, supporting signal).
     * - GREEN-dominant -> GOALKEEPER (unchanged; keeper kit unknown,
     *   green is the keeper colour, not an outfield colour).
     * - Saturated BLUE -> OPPONENT (pre-existing opponent signal kept;
     *   opponent kits are otherwise UNKNOWN — do not invent them).
     * - RED-dominant -> UNKNOWN. The old red->USER rule is REMOVED, not
     *   restored: no current strip is red-dominant.
     * - BLACK / anything else -> UNKNOWN. Colour alone CANNOT separate
     *   his black kits (2nd all-black, 3rd black shirt) from dark
     *   opponent kits — any black->USER rule would swallow opponents.
     *   Black-kit players become visible ONLY via the blue-circle /
     *   direction indicator (PlayerDetector's ring rule), never via
     *   colour. Black-kit luminance (~28) is also dropped at the
     *   FrameScanner gate, by design — the gate keeps kind!=1 pixels.
     *
     * ForegroundPixel.kind() delegates to this function, so the two
     * live copies can never drift again. segment() was DELETED in
     * item 13 (zero callers; its red->USER rule contradicted the 6a
     * rules above) — do not revive as-is.
     */
    fun classify(
        red: Float,
        green: Float,
        blue: Float
    ): ClassificationResult {

        if (!red.isFinite() || !green.isFinite() || !blue.isFinite()) return ClassificationResult(Team.UNKNOWN, 0f)
        return when {

            // 1st kit: Dortmund yellow shirt.
            red > 140f && green > 100f && blue < 90f && red > green && green > blue ->
                ClassificationResult(Team.USER, ((red - maxOf(green, blue)) / 255f).coerceIn(0.5f, 1f))

            // 3rd kit: Coke light-blue shorts (supporting USER signal).
            blue > 140f && blue > red + 20f && blue > green + 15f && green > 100f ->
                ClassificationResult(Team.USER, ((blue - maxOf(red, green)) / 255f).coerceIn(0.5f, 1f))

            green > 160f && green > red + 60f && green > blue + 60f ->
                ClassificationResult(Team.GOALKEEPER, ((green - maxOf(red, blue)) / 255f).coerceIn(0.5f, 1f))

            blue > 140f && blue > red + 50f && blue > green + 50f ->
                ClassificationResult(Team.OPPONENT, ((blue - maxOf(red, green)) / 255f).coerceIn(0.5f, 1f))

            else ->
                ClassificationResult(
                    Team.UNKNOWN,
                    0f
                )
        }
    }

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "JerseyColorSegmentation",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1.5f
    )

    // Per-match kit-agnostic adaptive colour model. Anchors USER kit directly from the
    // torso blob sitting above the controlled-player ring, and learns OPPONENT kit from
    // contrasting outfield clusters on live pitch frames (works for white, red, black,
    // navy, yellow, striped, or any opponent strip). Inactive on synthetic/non-pitch frames.
    @Volatile private var userKitR = Float.NaN
    @Volatile private var userKitG = Float.NaN
    @Volatile private var userKitB = Float.NaN
    @Volatile private var userKitSamples = 0

    @Volatile private var oppKitR = Float.NaN
    @Volatile private var oppKitG = Float.NaN
    @Volatile private var oppKitB = Float.NaN
    @Volatile private var oppKitSamples = 0

    private const val KIT_MATCH_MAX_DIST = 68f
    private const val KIT_SEPARATION_MIN_DIST = 62f

    fun resetAdaptiveKits() {
        userKitR = Float.NaN; userKitG = Float.NaN; userKitB = Float.NaN; userKitSamples = 0
        oppKitR = Float.NaN; oppKitG = Float.NaN; oppKitB = Float.NaN; oppKitSamples = 0
    }

    fun hasLearnedUserKit(): Boolean = userKitSamples >= 2 && userKitR.isFinite()
    fun hasLearnedOpponentKit(): Boolean = oppKitSamples >= 3 && oppKitR.isFinite()

    fun colorDistance(r1: Float, g1: Float, b1: Float, r2: Float, g2: Float, b2: Float): Float {
        val dr = r1 - r2
        val dg = g1 - g2
        val db = b1 - b2
        return kotlin.math.sqrt(dr * dr + dg * dg + db * db)
    }

    /** True if RGB looks strongly different from both learned outfield kits (useful for non-green GK detection). */
    fun isDistinctFromOutfieldKits(r: Float, g: Float, b: Float): Boolean {
        if (!hasLearnedUserKit() || !hasLearnedOpponentKit()) return false
        val dUser = colorDistance(r, g, b, userKitR, userKitG, userKitB)
        val dOpp = colorDistance(r, g, b, oppKitR, oppKitG, oppKitB)
        return dUser >= 78f && dOpp >= 78f
    }

    /**
     * Learns live USER and OPPONENT kit colours on real pitch frames without ML/TFLite.
     * Call once per frame from VisionCore after ControlledRingReader.read().
     */
    fun observePitchFrameBlobs(
        blobs: List<ConnectedComponentEngine.Blob>,
        ring: ControlledRingReader.RingRead?,
        frameW: Int,
        frameH: Int,
        pitch: com.assistant.vision.PitchColorModel.PitchModel
    ) {
        if (!pitch.isPitchFrame || frameW < 200 || frameH < 120 || blobs.isEmpty()) return
        val t0 = System.nanoTime()
        val rxMax = (frameH * 0.055f).coerceIn(10f, 20f)
        val ryUp = (frameH * 0.11f).coerceIn(16f, 34f)
        val ryDown = (frameH * 0.035f).coerceIn(5f, 12f)

        // 1. Anchor USER kit from the player torso sitting directly above the controlled ring.
        if (ring != null) {
            var bestTorso: ConnectedComponentEngine.Blob? = null
            var bestDist = Float.MAX_VALUE
            for (i in 0 until blobs.size) {
                val b = blobs[i]
                if (b.pixelCount !in 14..380) continue
                val bw = (b.maxX - b.minX + 1).toFloat()
                val bh = (b.maxY - b.minY + 1).toFloat()
                val aspect = minOf(bw, bh) / maxOf(bw, bh)
                if (aspect < 0.25f) continue
                if (pitch.isGrass(b.averageRed.toInt(), b.averageGreen.toInt(), b.averageBlue.toInt())) continue
                if (classify(b.averageRed, b.averageGreen, b.averageBlue).team == Team.GOALKEEPER) continue
                val cx = (b.minX + b.maxX) * 0.5f
                val cy = (b.minY + b.maxY) * 0.5f
                val dx = kotlin.math.abs(cx - ring.centerX)
                val dy = cy - ring.centerY // torso is above ring (negative dy)
                if (dx <= rxMax && dy in -ryUp..ryDown) {
                    val d = dx + kotlin.math.abs(dy + frameH * 0.045f)
                    if (d < bestDist) {
                        bestDist = d
                        bestTorso = b
                    }
                }
            }
            if (bestTorso != null) {
                val r = bestTorso.averageRed
                val g = bestTorso.averageGreen
                val bl = bestTorso.averageBlue
                if (!userKitR.isFinite() || userKitSamples == 0) {
                    userKitR = r; userKitG = g; userKitB = bl; userKitSamples = 1
                } else {
                    val alpha = if (userKitSamples < 8) 0.30f else 0.08f
                    userKitR = userKitR * (1f - alpha) + r * alpha
                    userKitG = userKitG * (1f - alpha) + g * alpha
                    userKitB = userKitB * (1f - alpha) + bl * alpha
                    if (userKitSamples < 1000) userKitSamples++
                }
            }
        }

        // 2. Learn OPPONENT kit from contrasting outfield blobs in the playable pitch band.
        if (hasLearnedUserKit()) {
            var sumR = 0f; var sumG = 0f; var sumB = 0f; var count = 0
            val yMin = frameH * 0.14f
            val yMax = frameH * 0.78f
            val xMin = frameW * 0.05f
            val xMax = frameW * 0.95f
            for (i in 0 until blobs.size) {
                val b = blobs[i]
                if (b.pixelCount !in 16..320) continue
                val cx = (b.minX + b.maxX) * 0.5f
                val cy = (b.minY + b.maxY) * 0.5f
                if (cx !in xMin..xMax || cy !in yMin..yMax) continue
                val bw = (b.maxX - b.minX + 1).toFloat()
                val bh = (b.maxY - b.minY + 1).toFloat()
                val aspect = minOf(bw, bh) / maxOf(bw, bh)
                val density = b.pixelCount.toFloat() / (bw * bh)
                if (aspect < 0.28f || density < 0.28f) continue
                val r = b.averageRed; val g = b.averageGreen; val bl = b.averageBlue
                if (pitch.isGrass(r.toInt(), g.toInt(), bl.toInt())) continue
                if (classify(r, g, bl).team == Team.GOALKEEPER) continue
                // Skip pure white lines/ball fragments when user kit isn't bright white
                val dUser = colorDistance(r, g, bl, userKitR, userKitG, userKitB)
                if (dUser < KIT_SEPARATION_MIN_DIST) continue
                if (oppKitR.isFinite() && oppKitSamples >= 4) {
                    val dOpp = colorDistance(r, g, bl, oppKitR, oppKitG, oppKitB)
                    if (dOpp > 85f) continue
                }
                sumR += r; sumG += g; sumB += bl; count++
            }
            if (count >= 2) {
                val mr = sumR / count; val mg = sumG / count; val mb = sumB / count
                if (!oppKitR.isFinite() || oppKitSamples == 0) {
                    oppKitR = mr; oppKitG = mg; oppKitB = mb; oppKitSamples = count
                } else {
                    val alpha = if (oppKitSamples < 12) 0.25f else 0.08f
                    oppKitR = oppKitR * (1f - alpha) + mr * alpha
                    oppKitG = oppKitG * (1f - alpha) + mg * alpha
                    oppKitB = oppKitB * (1f - alpha) + mb * alpha
                    if (oppKitSamples < 1000) oppKitSamples += count
                }
            }
        }
        antiLatency.recordWork(System.nanoTime() - t0)
    }

    /**
     * Live-frame team classifier: delegates straight to [classify] on non-pitch/unit-test frames,
     * and combines learned kit prototypes with static fallbacks on live match frames so ANY kit
     * colour (white, red, black, navy, yellow, etc.) separates USER vs OPPONENT accurately.
     */
    fun classifyAdaptive(
        red: Float,
        green: Float,
        blue: Float,
        isPitchFrame: Boolean
    ): ClassificationResult {
        if (!red.isFinite() || !green.isFinite() || !blue.isFinite()) {
            return ClassificationResult(Team.UNKNOWN, 0f)
        }
        val base = classify(red, green, blue)
        if (!isPitchFrame) return base
        if (base.team == Team.GOALKEEPER) return base

        if (hasLearnedUserKit()) {
            val dUser = colorDistance(red, green, blue, userKitR, userKitG, userKitB)
            val hasOpp = hasLearnedOpponentKit()
            val dOpp = if (hasOpp) colorDistance(red, green, blue, oppKitR, oppKitG, oppKitB) else Float.MAX_VALUE
            if (dUser <= KIT_MATCH_MAX_DIST && dUser + 14f < dOpp) {
                val conf = (1f - dUser / (KIT_MATCH_MAX_DIST * 1.4f)).coerceIn(0.45f, 0.96f)
                return ClassificationResult(Team.USER, conf)
            }
            if (hasOpp && dOpp <= KIT_MATCH_MAX_DIST && dOpp + 14f < dUser) {
                val conf = (1f - dOpp / (KIT_MATCH_MAX_DIST * 1.4f)).coerceIn(0.45f, 0.96f)
                return ClassificationResult(Team.OPPONENT, conf)
            }
            // If user kit is learned and this distinct saturated/dark outfield kit is far from user kit,
            // trust base if known, else classify saturated non-white red/crimson/dark kits as OPPONENT.
            if (base.team != Team.UNKNOWN) return base
            if (dUser >= 82f) {
                val maxC = maxOf(red, green, blue)
                val minC = minOf(red, green, blue)
                val chroma = maxC - minC
                val isDistinctKit = (chroma >= 45f && !(green > red + 10f && green > blue + 10f)) ||
                    (maxC <= 65f && userKitR + userKitG + userKitB > 240f)
                if (isDistinctKit) {
                    return ClassificationResult(Team.OPPONENT, 0.52f)
                }
            }
        }
        return base
    }
}
