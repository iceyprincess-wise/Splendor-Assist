package com.assistant






































import com.assistant.runtime.*


























import kotlin.math.*




























object BallOwnershipEngine {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "BallOwnershipEngine",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 0.5f
    )

    // Queue item 10: visibility widened (was private) so
    // WingBlockContributor reuses this possession rule instead of
    // duplicating the 60 px literal. Value unchanged.
    const val MAX_OWNERSHIP_DISTANCE = 60f

    fun compute(
        ball: BallDetectionResult,
        scene: SceneSnapshot
    ): BallOwnershipResult {

        val closest =
            ClosestPlayerEngine.compute(
                ball,
                scene
            )

        if (!closest.found || closest.player == null) {
            return BallOwnershipResult(
                hasOwner = false
            )
        }

        val capH = com.assistant.vision.CameraProfile.captureHeight
        val maxDist = if (capH > 0) {
            (capH * 0.145f).coerceIn(28f, MAX_OWNERSHIP_DISTANCE)
        } else {
            MAX_OWNERSHIP_DISTANCE
        }

        if (closest.distance > maxDist) {
            return BallOwnershipResult(
                hasOwner = false,
                owner = closest.player,
                ownerIndex = closest.index,
                confidence = 0f
            )
        }

        val confidence =
            (1f - (closest.distance / maxDist))
                .coerceIn(0f, 1f) *
                closest.player.confidence

        return BallOwnershipResult(
            hasOwner = true,
            owner = closest.player,
            ownerIndex = closest.index,
            confidence = confidence
        )
    }
}

/* ========
BallOwnershipResult
======== */
