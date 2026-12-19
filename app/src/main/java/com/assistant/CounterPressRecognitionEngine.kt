package com.assistant






























































































object CounterPressRecognitionEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "CounterPressRecognitionEngine")
    private var previousPossession = false
    private var lastLossAt = Long.MIN_VALUE
    // No68-G-D11: pressure measured at the loss (or the first valid
    // pressure inside the window), not the trigger frame's pressure.
    private var lastLossPressure: Float? = null

    /**
     * Test hook (no53 round): resets the loss memory so unit tests start
     * from a known state. No production caller uses it. Tests call it in
     * @Before so JUnit's hash method order can never flip a result.
     */
    fun reset() {
        previousPossession = false
        lastLossAt = Long.MIN_VALUE
        lastLossPressure = null
    }
    fun analyze(scene: SceneSnapshot, possession: BallPossessionResult, pressure: PressureFieldResult,
        nowNanos: Long = System.nanoTime(),
        frameWidth: Float = 0f, frameHeight: Float = 0f): CounterPressRecognitionResult {
        // No68-G-D10: arm the window on ANY possession flip. The old code
        // required scene.ballVisible on the flip frame, so a loss that
        // happened while the ball was briefly unseen never started the
        // window. The trigger below still requires ballVisible.
        val lost = previousPossession && !possession.hasPossession
        previousPossession = possession.hasPossession
        if (lost) {
            lastLossAt = nowNanos
            lastLossPressure = null
        }
        // D11 (verified, same proof as PressingRecognitionEngine): the old
        // code read ObservedTactics.pressure — the MEAN of the whole
        // max-normalised opponent grid. Replicating the exact 1/d kernel
        // (288x640, grid 8x6) gives mean 0.24 for a concentrated 11-man
        // press vs 0.46 for a spread-out shape, so the > 0.4 gate fired on
        // spread play and missed a real press (the no68 replication quoted
        // 0.394 vs 0.406 for the same ordering). The fix measures the
        // pressure AT THE BALL — the opponents-only grid's ball cell —
        // at the loss frame: concentrated press 0.79, spread shape 0.36,
        // single far opponent 0.09. Ball-cell needs frame dimensions to
        // map ball pixels to a cell: explicit args first (VisionCore's
        // frame size — pass them when wiring the call site), else the live
        // capture size, the same source DefensiveCompactnessEngine uses in
        // this pass. Never the landscape fallback (1650x720, Q62-1): a
        // wrong geometry maps the ball to the wrong cell, so unset
        // capture fails closed (no detection) instead of guessing.
        val grid = pressure.pressure
        if (pressure.rows <= 0 || pressure.columns <= 0 || grid.size != pressure.rows ||
            grid.any { it.size != pressure.columns || it.any { v -> !v.isFinite() || v !in 0f..1f } }
        ) return CounterPressRecognitionResult()
        val w = when {
            frameWidth > 0f -> frameWidth
            com.assistant.vision.CameraProfile.captureWidth > 0 ->
                com.assistant.vision.CameraProfile.captureWidthOrFallback()
            else -> 0f
        }
        val h = when {
            frameHeight > 0f -> frameHeight
            com.assistant.vision.CameraProfile.captureHeight > 0 ->
                com.assistant.vision.CameraProfile.captureHeightOrFallback()
            else -> 0f
        }
        if (w <= 0f || h <= 0f) return CounterPressRecognitionResult()
        // scene.ballVisible and scene.trackedBallVisible are the same
        // value (both state.ballDetected in SceneTracker), so the ball
        // position below is the one the trigger judges.
        val ballCellPressure = if (scene.trackedBallVisible)
            pressure.cellPressureAt(scene.trackedBallX, scene.trackedBallY, w, h) else null
        if (lost && ballCellPressure != null) lastLossPressure = ballCellPressure
        // First valid pressure inside the window stands in for the loss
        // frame's pressure when that frame's grid was malformed or the
        // ball was unseen at the loss.
        if (lastLossPressure == null && lastLossAt != Long.MIN_VALUE &&
            nowNanos - lastLossAt in 0L..800_000_000L) lastLossPressure = ballCellPressure
        val lostRecently = lastLossAt != Long.MIN_VALUE && nowNanos - lastLossAt in 0L..800_000_000L
        if (!scene.ballVisible || possession.hasPossession || !lostRecently) return CounterPressRecognitionResult()
        return CounterPressRecognitionResult((lastLossPressure ?: 0f) > 0.4f,
            (scene.confidence.coerceIn(0f,1f) + (ballCellPressure ?: 0f)) / 2f)
    }
}

/* ========
CounterPressRecognitionResult
======== */
