package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import kotlin.math.abs

object PlayerDetector {

    private const val MIN_PIXEL_COUNT = 10
    private const val MIN_ASPECT_RATIO = 0.15f
    private const val MIN_CANDIDATE_CONFIDENCE = 0.30f

    // RING (retired 2026-11-25, ring-reader build): the controlled
    // player used to be keyed here from a blob whose average colour
    // classified OPPONENT via the saturated-blue rule AND density
    // < 0.40 AND aspect >= 0.60. That rule is PROVEN dead on the
    // real ring — measured on 26 ring samples from two videos
    // (2024 BZG, 2027 RIYANZ FC), the classifier returns UNKNOWN
    // x23 / GOALKEEPER x3 / OPPONENT x0 (blue-minus-green on the
    // ring is -98..-27; the rule needs +50), and real rings measure
    // aspect 0.25-0.45, below the 0.60 cutoff. The ring is now read
    // directly from the pixels by ControlledRingReader (both states:
    // cyan when dashing, pale white-green when not) and merged into
    // the players in VisionCore.process — one ring sensor, never
    // two. Nothing here keys a ring any more; the isControlled flag
    // on a detection comes only from that merge.
    
    private val rawPool = Array(1000) { PlayerDetection(0f, 0f, 0f, false) }
    private val keptPool = Array(1000) { PlayerDetection(0f, 0f, 0f, false) }
    private val suppressed = BooleanArray(1000)
    private val resultList = object : java.util.AbstractList<PlayerDetection>() {
        var count = 0
        override val size get() = count
        override fun get(index: Int): PlayerDetection {
            if (index < 0 || index >= count) {
                val trace = Thread.currentThread().stackTrace.joinToString("\n") { "  at $it" }
                try { com.assistant.diagnostic.RuntimeLogger.log("FATAL OOB: index=$index, count=$count\n$trace", "PLAYER_DETECTOR") } catch (_: Throwable) {}
                throw IndexOutOfBoundsException("length=${keptPool.size}; index=$index\nCaller:\n$trace")
            }
            return keptPool[index]
        }
        fun bind(c: Int) { count = c }
    }

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "PlayerDetector",
        maxFrameAgeMs = 130L,
        maxComputeBudgetMs = 3f
    )

    fun detect(
        blobs: List<ConnectedComponentEngine.Blob>
    ): PlayerDetectionResult {
        if (blobs.isEmpty()) {
            return PlayerDetectionResult(
                detected = false,
                confidence = 0f,
                detections = emptyList()
            )
        }
        val t0 = System.nanoTime()

        val captureHeight = com.assistant.vision.CameraProfile.captureHeightOrFallback()
        val capW = com.assistant.vision.CameraProfile.captureWidth.toFloat()
        val capH = com.assistant.vision.CameraProfile.captureHeight.toFloat()
        val pitch = com.assistant.vision.PitchColorModel.current()
        val livePitchFilter = pitch.isPitchFrame && capW >= 200f && capH >= 120f
        var rawCount = 0

        for (bi in 0 until blobs.size) {
            val blob = blobs[bi]
            if (blob.pixelCount < MIN_PIXEL_COUNT) continue

            val width = (blob.maxX - blob.minX + 1).coerceAtLeast(1)
            val height = (blob.maxY - blob.minY + 1).coerceAtLeast(1)
            val area = width.toFloat() * height.toFloat()
            val density = (blob.pixelCount.toFloat() / area).coerceIn(0f, 1f)
            val shortSide = minOf(width, height).toFloat()
            val longSide = maxOf(width, height).toFloat()
            val aspectRatio = if (longSide > 0f) shortSide / longSide else 0f

            if (aspectRatio < MIN_ASPECT_RATIO) continue

            val centerX = (blob.minX + blob.maxX) * 0.5f
            val centerY = (blob.minY + blob.maxY) * 0.5f

            if (livePitchFilter) {
                // Exclude HUD/overlays (scoreboard, top pills, radar, action buttons, joystick)
                if (centerY < capH * 0.11f) continue
                if (centerY > capH * 0.78f && centerX in (capW * 0.40f)..(capW * 0.60f)) continue
                if (centerX > capW * 0.73f && centerY > capH * 0.46f && blob.pixelCount > 80) continue
                if (centerX < capW * 0.24f && centerY > capH * 0.56f && blob.pixelCount > 80) continue
                // Reject huge background/banner/crowd blobs and pitch-grass patches
                if (blob.pixelCount > (capW * capH * 0.015f).toInt().coerceAtLeast(500)) continue
                if (pitch.isGrass(blob.averageRed.toInt(), blob.averageGreen.toInt(), blob.averageBlue.toInt())) continue
                // Reject elongated pitch lines pretending to be white jerseys
                if (aspectRatio < 0.24f && longSide > 22f) continue
            }

            // OMEGA FIX: Smooth Unreal 3D perspective depth scaling by screen Y
            val yNorm = (centerY / captureHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val depthFactor = (0.30f + 0.70f * yNorm)
            val effectivePixelCount = blob.pixelCount / depthFactor

            val jersey = JerseyColorSegmentation.classifyAdaptive(
                blob.averageRed,
                blob.averageGreen,
                blob.averageBlue,
                isPitchFrame = livePitchFilter
            )

            if (jersey.team != JerseyColorSegmentation.Team.USER && jersey.team != JerseyColorSegmentation.Team.OPPONENT) continue
            val sizeScore = (effectivePixelCount / 64f).coerceIn(0f, 1f)
            val densityScore = density.coerceIn(0f, 1f)
            val shapeScore = ((aspectRatio - MIN_ASPECT_RATIO) /
                (1f - MIN_ASPECT_RATIO)).coerceIn(0f, 1f)
            val jerseyScore = jersey.confidence.coerceIn(0f, 1f)

            val confidence = (
                sizeScore * 0.30f +
                densityScore * 0.25f +
                shapeScore * 0.20f +
                jerseyScore * 0.25f
            ).coerceIn(0f, 1f)

            if (confidence < MIN_CANDIDATE_CONFIDENCE) continue

            if (rawCount < rawPool.size) {
                val pd = rawPool[rawCount]
                pd.x = centerX
                pd.y = centerY
                pd.confidence = confidence
                pd.isUserTeam = jersey.team == JerseyColorSegmentation.Team.USER
                pd.isControlled = false
                rawCount++
            }
        }

        java.util.Arrays.sort(rawPool, 0, rawCount, compareByDescending<PlayerDetection> { it.confidence })
        antiLatency.recordWork(System.nanoTime() - t0)

        // NMS: suppress lower-confidence detection if it overlaps a better one
        var keptCount = 0
        var sumConf = 0f
        val safeRawCount = minOf(rawCount, rawPool.size)
        java.util.Arrays.fill(suppressed, 0, safeRawCount, false)
        for (i in 0 until rawCount) {
            if (suppressed[i]) continue
            val pi = rawPool[i]
            var keptIdx = -1
            if (keptCount < keptPool.size) {
                val kd = keptPool[keptCount]
                kd.x = pi.x; kd.y = pi.y; kd.confidence = pi.confidence; kd.isUserTeam = pi.isUserTeam
                // CURSOR-ID: the ring mark rides with the kept
                // detection; a suppressed ring detection of the same
                // player hands its mark to the kept one below.
                kd.isControlled = pi.isControlled
                keptIdx = keptCount
                keptCount++
            }
            sumConf += pi.confidence
            for (j in i + 1 until rawCount) {
                if (suppressed[j]) continue
                val dx = abs(pi.x - rawPool[j].x)
                val dy = abs(pi.y - rawPool[j].y)
                val distSq = dx * dx + dy * dy
                val radius = (com.assistant.vision.CameraProfile.captureHeightOrFallback() * 0.025f).coerceIn(3f, 12f)
                if (pi.isUserTeam == rawPool[j].isUserTeam && distSq < radius * radius) {
                    // CURSOR-ID: the suppressed detection is the same
                    // player (same team, inside the merge radius) — if
                    // it was the ring, the kept detection inherits the
                    // mark. Without this the flag dies whenever the
                    // shirt detection outranks the ring (0.55f).
                    if (rawPool[j].isControlled && keptIdx >= 0) keptPool[keptIdx].isControlled = true
                    suppressed[j] = true
                }
            }
        }

        val aggregateConfidence = if (keptCount == 0) 0f else (sumConf / keptCount).coerceIn(0f, 1f)
        resultList.bind(keptCount)

        // #142 fix 7 (pooled player snapshots): the returned list used
        // to be a fresh .map copy of keptPool (<=22 fresh PlayerDetection
        // objects + one list per frame). The pooled AbstractList view
        // (resultList, bound above) IS the return now. Safe because every
        // consumer reads it synchronously inside VisionCore.process —
        // mergeInto (mutates isControlled in place), mergePlayers (copies
        // the list, never retains), GameStateFusion (counts),
        // SceneTracker (copies scalars into TrackedPlayer) — and no
        // consumer retains the result past the frame; the next detect()
        // re-fills keptPool and re-binds the view, and NMS resets
        // isControlled from rawPool (never marked) for every kept slot
        // before returning.
        return PlayerDetectionResult(
            detected = keptCount > 0,
            confidence = aggregateConfidence,
            detections = resultList
        )
    }
}
