package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object FieldLineDetector {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "FieldLineDetector",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1.5f
    )

    fun detect(
        blobs: List<ConnectedComponentEngine.Blob>
    ): FieldLineDetectionResult {
        if (blobs.isEmpty()) {
            return FieldLineDetectionResult(
                touchLinesDetected = false,
                penaltyAreaDetected = false,
                centerCircleDetected = false,
                goalAreaDetected = false,
                confidence = 0f
            )
        }
        val t0 = System.nanoTime()
        val capW = com.assistant.vision.CameraProfile.captureWidthOrFallback().coerceAtLeast(160f)
        val capH = com.assistant.vision.CameraProfile.captureHeightOrFallback().coerceAtLeast(90f)

        var pixels = 0
        var touchLines = false
        var penaltyArea = false
        var goalArea = false
        var centerCircle = false
        var endZoneVertLines = 0
        var endZoneHorizLines = 0
        var innerGoalZoneLines = 0

        for (i in 0 until blobs.size) {
            val b = blobs[i]
            val r = b.averageRed
            val g = b.averageGreen
            val bl = b.averageBlue
            val isBrightWhite = r > 220f && g > 220f && bl > 220f
            val isLineWhite = (isBrightWhite || (r > 198f && g > 198f && bl > 198f &&
                abs(r - g) <= 22f && abs(g - bl) <= 22f))
            if (isBrightWhite) {
                pixels += b.pixelCount
            }
            if (!isLineWhite) continue

            val bw = (b.maxX - b.minX + 1).toFloat()
            val bh = (b.maxY - b.minY + 1).toFloat()
            if (bw <= 0f || bh <= 0f) continue
            val cx = (b.minX + b.maxX) * 0.5f
            val cy = (b.minY + b.maxY) * 0.5f
            // Ignore top HUD/scoreboard and bottom radar
            if (cy < capH * 0.08f) continue
            if (cy > capH * 0.80f && cx in (capW * 0.40f)..(capW * 0.60f)) continue

            val longSide = maxOf(bw, bh)
            val shortSide = minOf(bw, bh)
            val elongation = longSide / shortSide
            val density = (b.pixelCount.toFloat() / (bw * bh)).coerceIn(0f, 1f)

            // Compact square white blobs (e.g. white jerseys) have elongation ~1.0 -> never pitch lines.
            val isHorizLine = bw >= 36f && elongation >= 4.0f
            val isVertOrDiagLine = bh >= 28f && (elongation >= 3.2f || (longSide >= 42f && density <= 0.30f))
            val isHollowArc = bw >= 40f && bh >= 18f && density in 0.04f..0.28f && b.pixelCount >= 28

            if (isHorizLine && (cy <= capH * 0.32f || cy >= capH * 0.70f)) {
                touchLines = true
            }
            if (isVertOrDiagLine && (cx <= capW * 0.36f || cx >= capW * 0.64f)) {
                endZoneVertLines++
            }
            if (isHorizLine && cy in (capH * 0.22f)..(capH * 0.78f) && (cx <= capW * 0.38f || cx >= capW * 0.62f)) {
                endZoneHorizLines++
            }
            if ((isVertOrDiagLine || isHorizLine) && (cx <= capW * 0.18f || cx >= capW * 0.82f) &&
                cy in (capH * 0.25f)..(capH * 0.75f)
            ) {
                innerGoalZoneLines++
            }
            if (cx in (capW * 0.34f)..(capW * 0.66f) && cy in (capH * 0.20f)..(capH * 0.80f)) {
                if (isHollowArc || (isVertOrDiagLine && bh >= capH * 0.22f)) {
                    centerCircle = true
                }
            }
        }

        if (endZoneVertLines >= 1 && (endZoneHorizLines >= 1 || endZoneVertLines >= 2)) {
            penaltyArea = true
        }
        if (innerGoalZoneLines >= 2) {
            goalArea = true
        }

        antiLatency.recordWork(System.nanoTime() - t0)
        return FieldLineDetectionResult(
            touchLinesDetected = touchLines,
            penaltyAreaDetected = penaltyArea,
            centerCircleDetected = centerCircle,
            goalAreaDetected = goalArea,
            confidence = (pixels / 400f).coerceIn(0f, 1f)
        )
    }

}
