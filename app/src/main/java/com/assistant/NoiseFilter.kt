package com.assistant

import com.assistant.diagnostic.RuntimeLogger

object NoiseFilter {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "NoiseFilter",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1f
    )

    @Volatile private var lastDropLogMs = 0L

    fun filter(
        blobs: List<ConnectedComponentEngine.Blob>,
        minimumPixels: Int = 4
    ): List<ConnectedComponentEngine.Blob> {

        if(blobs.isEmpty()){
            return emptyList()
        }

        if (blobs is BlobListResult) {
            val pool = blobs.pool
            val initialSize = blobs.size
            var writeIdx = 0
            var maxDroppedPx = 0
            for (i in 0 until initialSize) {
                val b = blobs[i]
                if (b.pixelCount >= minimumPixels && (b.maxX - b.minX) >= 1 && (b.maxY - b.minY) >= 1) {
                    if (writeIdx != i) {
                        val target = pool[writeIdx]
                        target.minX = b.minX
                        target.minY = b.minY
                        target.maxX = b.maxX
                        target.maxY = b.maxY
                        target.pixelCount = b.pixelCount
                        target.averageRed = b.averageRed
                        target.averageGreen = b.averageGreen
                        target.averageBlue = b.averageBlue
                    }
                    writeIdx++
                } else {
                    if (b.pixelCount > maxDroppedPx) maxDroppedPx = b.pixelCount
                }
            }
            BlobListResult.bind(pool, writeIdx)
            val dropped = initialSize - writeIdx
            if (maxDroppedPx >= 3) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastDropLogMs >= 5_000L) {
                    lastDropLogMs = nowMs
                    try { RuntimeLogger.log("NOISEFILTER dropped=$dropped maxDroppedPx=$maxDroppedPx minPx=$minimumPixels", "VISION") } catch (_: Throwable) {}
                }
            }
            return BlobListResult
        }

        return blobs.filter {

            it.pixelCount >= minimumPixels &&

            (it.maxX - it.minX) >= 1 &&

            (it.maxY - it.minY) >= 1

        }

    }
}
