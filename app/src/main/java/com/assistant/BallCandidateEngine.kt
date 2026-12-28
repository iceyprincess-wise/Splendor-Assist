package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*
import kotlin.math.PI












import kotlin.math.sqrt














object BallCandidateEngine {

    /*
     * Ball candidate ranking upgrade.
     *
     * This layer deliberately uses only evidence already present in Blob:
     * geometry, pixel count and average RGB values — plus ONE audited
     * temporal input (batch 6b): the last ball position BallDetector
     * already holds. The temporal prior is a bounded bonus, never a
     * fabrication: a blob near where the ball was scores higher, but a
     * far blob with a clearly better appearance score still wins.
     * No motion or frame-position evidence beyond that is used here.
     */

    // Batch 6b (measured 2026-11-20 from real eFootball frames in
    // ~/workspace/efootball_frames/hunt/): at match distance the ball
    // is ~4-5 px diameter (~12-20 px^2) at the 288x640 capture — e.g.
    // the white ball at Mbappe's feet is ~11 px across in a 720-wide
    // phone recording (x0.4 -> ~4.4 px at capture), and ~4-6 px across
    // in 640-wide YouTube frames. Contact 27's coloured panels split
    // the white base into same-kind fragments (ConnectedComponentEngine
    // grows blobs only through same-kind pixels), so the white core can
    // be 3-4 px. MIN_PIXELS=5 could drop a real distant ball; 3 keeps
    // the 3-4 px white core while NoiseFilter (min 4 px) still removes
    // sub-4 px noise upstream. 1-2 px blobs stay rejected here.
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "BallCandidateEngine",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 1.5f
    )

    private const val MIN_PIXELS = 3
    private const val MAX_PIXELS = 4096

    // Baseline ball area at 640x288 capture (~4.5-6.5 px diameter -> ~16-34 px^2).
    // Scaled dynamically by capture resolution and vertical pitch perspective.
    private const val BASE_BALL_AREA_288 = 24f

    // Batch 6b temporal prior: at the 20-30 fps processed rate a ball
    // cannot teleport — a blob within this radius of the predicted ball
    // position earns a bonus worth at most 0.18 of score, fading
    // linearly to 0 at the radius.
    private const val TEMPORAL_RADIUS_PX = 64f
    private const val TEMPORAL_BONUS = 0.18f

    private const val SIZE_WEIGHT = 0.25f
    private const val ASPECT_WEIGHT = 0.24f
    private const val DENSITY_WEIGHT = 0.20f
    private const val BRIGHTNESS_WEIGHT = 0.16f
    private const val NEUTRALITY_WEIGHT = 0.15f

    fun select(
        blobs: List<ConnectedComponentEngine.Blob>,
        // Batch 6b: last known ball position from BallDetector, or null
        // when the detector has never locked on. Null = no prior.
        lastBall: Pair<Float, Float>? = null,
        lastVelocity: Pair<Float, Float>? = null
    ): BallCandidate? {

        if (blobs.isEmpty()) return null
        val t0 = System.nanoTime()

        val capW = com.assistant.vision.CameraProfile.captureWidth.toFloat()
        val capH = com.assistant.vision.CameraProfile.captureHeight.toFloat()
        val hasScale = capW >= 160f && capH >= 100f
        val pitch = com.assistant.vision.PitchColorModel.current()
        val filterHud = hasScale && pitch.isPitchFrame
        val resScale = if (hasScale) (capH / 288f).coerceIn(0.5f, 3.0f) else 1f
        val resScaleSq = resScale * resScale

        val priorSpeed = if (lastVelocity != null && lastVelocity.first.isFinite() && lastVelocity.second.isFinite()) {
            kotlin.math.hypot(lastVelocity.first.toDouble(), lastVelocity.second.toDouble()).toFloat()
        } else 0f
        val effectiveTemporalRadius = TEMPORAL_RADIUS_PX + priorSpeed.coerceIn(0f, 40f) * 1.1f

        val priorPoint: Pair<Float, Float>? = if (lastBall != null && lastVelocity != null &&
            lastVelocity.first.isFinite() && lastVelocity.second.isFinite()
        ) {
            val vx = lastVelocity.first.coerceIn(-48f, 48f)
            val vy = lastVelocity.second.coerceIn(-36f, 36f)
            Pair(lastBall.first + vx, lastBall.second + vy)
        } else {
            lastBall
        }

        var best: BallCandidate? = null

        for (i in 0 until blobs.size) {
            val blob = blobs[i]

            val width =
                (blob.maxX - blob.minX + 1).toFloat()

            val height =
                (blob.maxY - blob.minY + 1).toFloat()

            val pixels = blob.pixelCount

            if (width <= 0f || height <= 0f) continue
            if (pixels < MIN_PIXELS || pixels > MAX_PIXELS) continue

            val centerX = (blob.minX + blob.maxX) * 0.5f
            val centerY = (blob.minY + blob.maxY) * 0.5f

            val red = blob.averageRed.coerceIn(0f, 255f)
            val green = blob.averageGreen.coerceIn(0f, 255f)
            val blue = blob.averageBlue.coerceIn(0f, 255f)

            if (filterHud) {
                // Exclude HUD zones (top scoreboard/pills, bottom-center radar, control clusters)
                // while rescuing far-touchline mid-pitch play (0.36W..0.78W).
                if (centerY < capH * 0.05f || (centerY < capH * 0.11f && (centerX < capW * 0.36f || centerX > capW * 0.78f))) continue
                if (centerY > capH * 0.78f && centerX in (capW * 0.40f)..(capW * 0.60f)) continue
                if (centerX < capW * 0.25f && centerY > capH * 0.56f && pixels > (45f * resScaleSq).toInt()) continue
                if (centerX > capW * 0.72f && centerY > capH * 0.45f && pixels > (55f * resScaleSq).toInt()) continue
                // Reject pitch-grass fragments outright
                if (pitch.isGrass(red.toInt(), green.toInt(), blue.toInt())) continue
                // Reject stadium/crowd/large jersey blobs far too big to be a football
                if (pixels > (240f * resScaleSq).toInt()) continue
            }

            val boundingArea = width * height
            if (boundingArea <= 0f) continue

            val aspect =
                if (width > height) {
                    height / width
                } else {
                    width / height
                }

            val aspectScore = aspect.coerceIn(0f, 1f)
            val density = (pixels / boundingArea).coerceIn(0f, 1f)

            // Reject elongated lines / thin artefacts
            if (aspectScore < 0.20f && density < 0.35f) continue
            if (filterHud && aspectScore < 0.42f && maxOf(width, height) > 16f * resScale) continue

            // Perspective-scaled expected ball area: smaller near far touchline, larger near bottom
            val yFrac = if (hasScale) (centerY / capH).coerceIn(0f, 1f) else 0.5f
            val expectedArea = if (hasScale) {
                (14f + 24f * yFrac) * resScaleSq
            } else {
                BASE_BALL_AREA_288
            }

            val normalizedSize =
                sqrt(pixels / expectedArea)
                    .coerceIn(0f, 1.8f)

            val sizeScore =
                when {
                    normalizedSize <= 1f -> normalizedSize
                    else -> (2f - normalizedSize).coerceAtLeast(0f)
                }.coerceIn(0f, 1f)

            val brightness = ((red + green + blue) / (255f * 3f)).coerceIn(0f, 1f)
            val maxChannel = maxOf(red, green, blue)
            val minChannel = minOf(red, green, blue)
            val neutrality =
                if (maxChannel <= 0f) {
                    0f
                } else {
                    (1f - ((maxChannel - minChannel) / maxChannel)).coerceIn(0f, 1f)
                }

            // On live pitch frames, reject dark shadows and strongly non-ball green/blue blobs
            if (filterHud && brightness < 0.38f && neutrality < 0.55f) continue

            val compactBallBonus = if (
                brightness >= 0.68f && neutrality >= 0.72f && aspectScore >= 0.58f && density >= 0.45f
            ) 0.08f else 0f

            val score =
                (
                    sizeScore * SIZE_WEIGHT +
                    aspectScore * ASPECT_WEIGHT +
                    density * DENSITY_WEIGHT +
                    brightness * BRIGHTNESS_WEIGHT +
                    neutrality * NEUTRALITY_WEIGHT +
                    compactBallBonus +
                    temporalBonus(centerX, centerY, priorPoint, effectiveTemporalRadius)
                ).coerceIn(0f, 1f)

            val candidate =
                BallCandidate(
                    centerX = centerX,
                    centerY = centerY,
                    radius = sqrt(pixels / Math.PI).toFloat(),
                    pixelCount = pixels,
                    score = score
                )

            if (
                best == null ||
                candidate.score > best.score ||
                (
                    candidate.score == best.score &&
                    candidate.pixelCount < best.pixelCount
                )
            ) {
                best = candidate
            }
        }

        antiLatency.recordWork(System.nanoTime() - t0)
        return best
    }

    /*
     * Batch 6b temporal prior (pure, pinned): 0 when there is no last
     * position or the blob is outside radiusPx of it, rising
     * linearly to TEMPORAL_BONUS at the last position. Non-finite
     * inputs earn 0 — a corrupt prior must never boost a blob.
     */
    fun temporalBonus(
        centerX: Float,
        centerY: Float,
        lastBall: Pair<Float, Float>?,
        radiusPx: Float = TEMPORAL_RADIUS_PX
    ): Float {
        if (lastBall == null) return 0f
        if (!radiusPx.isFinite() || radiusPx <= 0f) return 0f
        val dx = centerX - lastBall.first
        val dy = centerY - lastBall.second
        val dist = sqrt(dx * dx + dy * dy)
        if (!dist.isFinite()) return 0f
        if (dist >= radiusPx) return 0f
        return (TEMPORAL_BONUS * (1f - dist / radiusPx)).coerceIn(0f, TEMPORAL_BONUS)
    }
}

/* ========
BallDetectionResult
======== */
