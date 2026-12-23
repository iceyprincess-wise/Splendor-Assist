package com.assistant

object LiveVectorResolver {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "LiveVectorResolver")

    data class LiveVector(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val duration: Long,
        val hasRealData: Boolean
    )

    fun resolve(frameWidth: Float, frameHeight: Float): LiveVector {
        // LIGHTWEIGHT-2E3: bridge deleted — ball/keeper state comes from the
        // live scene + predictor. Freshness reads the scene timestamp
        // (SceneTracker.update() rebuilds the snapshot per frame, so a dead
        // vision thread leaves a stale stamp). playerVelocity /
        // opponentDistance have NO producer (their fields sat at no-data
        // defaults), so the duration stays at its 90 ms default and the
        // hasReal check drops them — identical values to before.
        val scene = try { SceneTracker.current() } catch (_: Throwable) { null }
        val pred = try { BallTrajectoryPredictor.current() } catch (_: Throwable) { null }
        val ballStamped = scene?.timestamp ?: 0L
        val snapshotFresh = scene != null && System.currentTimeMillis() - ballStamped <= MAX_TELEMETRY_AGE_MS
        val ballX = scene?.trackedBallX ?: 0f
        val ballY = scene?.trackedBallY ?: 0f
        val ballVx = pred?.velocityX ?: 0f
        val ballVy = pred?.velocityY ?: 0f
        val hasReal = snapshotFresh && (ballX != 0f || ballY != 0f)

        // Anchor: real goalkeeper position, else lower-left attacking zone.
        val gkX = scene?.goalkeeperX ?: 0f
        val gkY = scene?.goalkeeperY ?: 0f
        val startX = if (gkX != 0f) gkX else frameWidth * 0.30f
        val startY = if (gkY != 0f) gkY else frameHeight * 0.62f

        // Target: predicted ball if real, else forward attacking vector toward goal.
        val lookAhead = 6f
        val endX = if (hasReal) (ballX + ballVx * lookAhead).coerceIn(0f, frameWidth)
                   else frameWidth * 0.70f
        val endY = if (hasReal) (ballY + ballVy * lookAhead).coerceIn(0f, frameHeight)
                   else frameHeight * 0.40f

        val duration = 90L

        // Preserve fallback vectors, but expose whether telemetry is actually live.
        return LiveVector(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            duration = duration,
            hasRealData = hasReal
        )
    }
}
