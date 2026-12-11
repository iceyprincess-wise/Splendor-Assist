package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object FieldLineDetector {

    fun detect(
        blobs: List<ConnectedComponentEngine.Blob>
    ): FieldLineDetectionResult 
{
        if (blobs.isEmpty()) {
            return FieldLineDetectionResult(
                touchLinesDetected = false,
                penaltyAreaDetected = false,
                centerCircleDetected = false,
                goalAreaDetected = false,
                confidence = 0f
            )
        }

        var pixels = 0
        for (i in 0 until blobs.size) {
            val b = blobs[i]
            if (b.averageRed > 220f && b.averageGreen > 220f && b.averageBlue > 220f) {
                pixels += b.pixelCount
            }
        }

        // White area alone cannot identify a specific pitch marking.
        // Preserve the appearance score, but publish semantic geometry as unknown.
        return FieldLineDetectionResult(
            touchLinesDetected = false,
            penaltyAreaDetected = false,
            centerCircleDetected = false,
            goalAreaDetected = false,
            confidence = (pixels / 400f).coerceIn(0f,1f)
        )
    }

}
