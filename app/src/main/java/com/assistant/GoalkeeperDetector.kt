package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object GoalkeeperDetector {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "GoalkeeperDetector",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 1.5f
    )

    // OMEGA FIX: Dynamic Wide Camera Scaling
    private const val MIN_PIXEL_COUNT = 6
    private const val COAST_FRAMES = 3      // 15fps: 3 frames = 200ms coast
    private const val MIN_CONFIDENCE = 0.18f

    // Smoothed state — persists across frames
    @Volatile private var initialized = false
    @Volatile private var lastX = 0f
    @Volatile private var lastY = 0f
    @Volatile private var lastConf = 0f
    @Volatile private var lostFrames = 0

    /**
     * Test hook (no53 round) AND production reset (G4): resets the
     * smoothed keeper state and the coast counter so unit tests start
     * from a known state, and so a session shutdown (via
     * RuntimeCoordinator.resetRuntimeState) cannot leak a stale keeper
     * position / coast into the next session. Tests call it in @Before
     * so JUnit's hash method order can never flip a result.
     */
    fun reset() {
        initialized = false
        lastX = 0f
        lastY = 0f
        lastConf = 0f
        lostFrames = 0
    }

    fun detect(
        blobs: List<ConnectedComponentEngine.Blob>
    ): GoalkeeperDetectionResult {
        val t0 = System.nanoTime()

        var bestBlob: ConnectedComponentEngine.Blob? = null
        var bestScore = 0f
        val capW = com.assistant.vision.CameraProfile.captureWidth.toFloat()
        val capH = com.assistant.vision.CameraProfile.captureHeight.toFloat()
        val captureArea = com.assistant.vision.CameraProfile.captureWidth.toLong() * com.assistant.vision.CameraProfile.captureHeight
        val pitch = com.assistant.vision.PitchColorModel.current()
        val livePitchFilter = pitch.isPitchFrame && capW >= 200f && capH >= 120f
        val goalCal = GoalPostCalibrationEngine.latest()

        for (i in 0 until blobs.size) {
            val blob = blobs[i]
            if (blob.pixelCount < MIN_PIXEL_COUNT) continue
            if (captureArea > 0 && blob.pixelCount > captureArea * 0.02f) continue

            val cx = (blob.minX + blob.maxX) * 0.5f
            val cy = (blob.minY + blob.maxY) * 0.5f

            if (livePitchFilter) {
                if (cy < capH * 0.11f || cy > capH * 0.85f) continue
                if (cy > capH * 0.78f && cx in (capW * 0.40f)..(capW * 0.60f)) continue
                if (pitch.isGrass(blob.averageRed.toInt(), blob.averageGreen.toInt(), blob.averageBlue.toInt())) continue
            }

            val jersey = JerseyColorSegmentation.classify(
                blob.averageRed,
                blob.averageGreen,
                blob.averageBlue
            )
            var keeperJerseyConf = 0f
            if (jersey.team == JerseyColorSegmentation.Team.GOALKEEPER) {
                keeperJerseyConf = jersey.confidence
            } else if (livePitchFilter && blob.pixelCount in 14..320) {
                // Non-green goalkeeper strip (neon orange, pink, purple, bright cyan, lime)
                // anchored inside the calibrated goal mouth or penalty-box end zones,
                // distinct from both learned outfield kits and white pitch lines.
                val bw = (blob.maxX - blob.minX + 1).toFloat()
                val bh = (blob.maxY - blob.minY + 1).toFloat()
                val aspect = minOf(bw, bh) / maxOf(bw, bh)
                val inGoalZone = if (goalCal.valid) {
                    cx in (goalCal.leftPostX - capW * 0.08f)..(goalCal.rightPostX + capW * 0.08f)
                } else {
                    cx < capW * 0.22f || cx > capW * 0.78f
                }
                val r = blob.averageRed; val g = blob.averageGreen; val b = blob.averageBlue
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                if (inGoalZone && aspect >= 0.28f && chroma >= 65f &&
                    JerseyColorSegmentation.isDistinctFromOutfieldKits(r, g, b)
                ) {
                    keeperJerseyConf = (chroma / 255f).coerceIn(0.45f, 0.88f)
                }
            }
            if (keeperJerseyConf <= 0f) continue

            // OMEGA FIX: Distant keepers occupy fewer pixels. Divisor lowered.
            val sizeScore = (blob.pixelCount / 100f).coerceIn(0f, 1f)
            val boxBonus = if (livePitchFilter && goalCal.valid &&
                cx in (goalCal.leftPostX - capW * 0.06f)..(goalCal.rightPostX + capW * 0.06f)
            ) 0.12f else 0f
            val composite = (keeperJerseyConf * 0.65f + sizeScore * 0.35f + boxBonus).coerceIn(0f, 1f)

            if (composite > bestScore) {
                bestScore = composite
                bestBlob = blob
            }
        }

        antiLatency.recordWork(System.nanoTime() - t0)

        if (bestBlob == null || bestScore < MIN_CONFIDENCE) {
            lostFrames++
            return if (initialized && lostFrames <= COAST_FRAMES) {
                // Coast: hold last known position with linearly decayed confidence
                // At 15fps: 3 frames = 200ms — beast save contributors keep firing
                val coastFraction = 1f - (lostFrames.toFloat() / COAST_FRAMES)
                GoalkeeperDetectionResult(
                    detected = true,
                    x = lastX,
                    y = lastY,
                    confidence = (lastConf * coastFraction).coerceIn(0f, 1f)
                )
            } else {
                // Coast expired — lose the keeper
                initialized = false
                lastX = 0f; lastY = 0f; lastConf = 0f
                GoalkeeperDetectionResult(detected = false, x = 0f, y = 0f, confidence = 0f)
            }
        }

        lostFrames = 0
        val rawX = (bestBlob.minX + bestBlob.maxX) * 0.5f
        val rawY = (bestBlob.minY + bestBlob.maxY) * 0.5f

        // EWA smoothing: at 15fps keeper moves more between frames → new position wins
        val smoothX = if (initialized) lastX * 0.35f + rawX * 0.65f else rawX
        val smoothY = if (initialized) lastY * 0.35f + rawY * 0.65f else rawY
        val smoothConf = if (initialized) lastConf * 0.40f + bestScore * 0.60f else bestScore

        initialized = true
        lastX = smoothX
        lastY = smoothY
        lastConf = smoothConf

        return GoalkeeperDetectionResult(
            detected = true,
            x = smoothX,
            y = smoothY,
            confidence = smoothConf.coerceIn(0f, 1f)
        )
    }
}

/* ========
GoalkeeperTrajectoryPredictor
======== */
