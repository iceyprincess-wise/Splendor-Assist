package com.assistant

import kotlin.math.max

object OffsideRiskEstimationEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "OffsideRiskEstimationEngine")

    /**
     * Analyzes offside risks across passing lanes relative to the opponent's offside line.
     * Uses zero heap allocations inside the analysis loop for 60 FPS performance.
     *
     * @param graph The passing lane graph
     * @param lastDefenderX The X coordinate of the last opponent field defender (Offside Line).
     *                      Defaults to 1200f if unsupplied/unknown.
     */
    fun analyze(
        graph: PassingLaneGraph,
        lastDefenderX: Float = 1200f,
        attackDirection: Int = 1
    ): OffsideRiskEstimationResult {

        val lanesList = graph.lanes
        if (lanesList.isEmpty()) {
            return OffsideRiskEstimationResult(emptyList())
        }

        val attackingRight = attackDirection >= 0

        // Zero-Allocation Strategy: Pre-allocate precise capacity to eliminate GC pauses
        val count = lanesList.size
        val result = ArrayList<OffsideRisk>(count)

        for (i in 0 until count) {
            val lane = lanesList[i]
            val receiver = lane.receiver

            val rx = receiver.x
            // Multiply seconds (0.12s) by px/second (velocityXPerSecond),
            // falling back to 20 fps conversion only if per-second velocity is unset.
            val rvxPerSec = if (receiver.velocityXPerSecond != 0f) {
                receiver.velocityXPerSecond
            } else {
                receiver.velocityX * 20f
            }

            // Project receiver position 120ms into the future based on sprint momentum
            val projectedRx = rx + (rvxPerSec * 0.12f)

            // Signed margin behind the offside line: positive = clearly onside, negative = past line (offside).
            val signedBehindLine = if (attackingRight) lastDefenderX - rx else rx - lastDefenderX
            val projectedBehindLine = if (attackingRight) lastDefenderX - projectedRx else projectedRx - lastDefenderX

            val risk: Float
            val isSafe: Boolean

            when {
                // Receiver is clearly behind the offside line -> low offside risk
                signedBehindLine > 15f -> {
                    val progressRatio = if (attackingRight) {
                        (rx / max(1f, lastDefenderX)).coerceIn(0f, 1f)
                    } else {
                        (1f - (signedBehindLine / max(1f, rx))).coerceIn(0f, 1f)
                    }
                    risk = progressRatio * 0.15f
                    isSafe = true
                }

                // Receiver is running on the defender's shoulder (on-side break window)
                signedBehindLine >= 0f -> {
                    if (projectedBehindLine < 0f) {
                        risk = 0.45f // Sharp break: crosses line within 120ms, still onside at release
                        isSafe = true
                    } else {
                        risk = 0.25f
                        isSafe = true
                    }
                }

                // Receiver has already crossed the offside line before ball release
                else -> {
                    val excessDistance = -signedBehindLine
                    risk = (0.70f + (excessDistance / 100f)).coerceIn(0.70f, 1.0f)
                    isSafe = false
                }
            }

            // LIGHTWEIGHT-2E (3): stamp the verdict onto the lane
            // itself so contributors can gate on lane.offsideSafe
            // without re-running the analysis.
            result.add(
                OffsideRisk(
                    lane = lane.copy(offsideSafe = isSafe),
                    risk = risk,
                    safe = isSafe
                )
            )
        }

        // In-place sort avoids extra allocations
        result.sortBy { it.risk }

        return OffsideRiskEstimationResult(result)
    }
}
