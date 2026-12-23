package com.assistant

object PressingRecognitionEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "PressingRecognitionEngine")
    // No68-I-D24: the old metric was INVERTED. It read the MEAN of the
    // normalised pressure grid, but normalisation divides out the intensity:
    // on the harness geometry (288x640, grid 8x6) a concentrated 11-man
    // press on the ball scores mean 0.394, a spread-out opponent shape
    // scores 0.406, and a single far opponent scores 0.025 — so the > 0.4
    // gate fired when opponents were SPREAD (not pressing) and missed a
    // real concentrated press. Measured by replicating the exact 1/d kernel
    // over 48 cells in the sandbox (see defects.md §1). NOTE (no68
    // reconstruction): the first tracer's comment quoted 0.051 / 0.833 /
    // 0.397 for these three cases; those numbers could not be reproduced
    // from any geometry tried and have been corrected here to the replicated
    // values. The inversion itself stands, but the margins are thin
    // (0.394 vs 0.406) — the ball-cell metric, not the size of the gap, is
    // what makes the fix principled.
    // D11 (verified): the COMPACTNESS half of the gate was inverted too,
    // and for a separate reason. TeamShapeEngine.computeFor sets
    // compactness = sqrt(width^2 + depth^2) — the bounding-box diagonal
    // of ALL tracked players of BOTH teams (VisionCore passes
    // TeamShapeEngine.compute(scene), no team filter) — i.e. a SPREAD in
    // pixels, larger = more spread. The native
    // nativeDefensiveCompactness (native_tactical_engines.c) only rescales
    // it: r[2] = teamShapeCompactness / screen diagonal, coerced [0,1].
    // So DefensiveCompactnessResult.compactness is a normalised
    // ALL-PLAYERS SPREAD, and `compactness > 0.55` demanded the whole
    // pitch span > 55% of the screen diagonal — it fired on spread-out
    // play and VETOED a genuine collapsed press, the one shape whose
    // spread is small. The opponent-compactness-around-the-ball
    // measurement is the ball-cell pressure itself: PressureFieldEngine
    // builds the grid from OPPONENTS ONLY (1/d kernel, max-normalised),
    // so the ball cell is opponent density at the ball — replicated
    // 288x640/8x6: concentrated press 0.79, spread shape 0.36, single
    // far opponent 0.09, single tight opponent 0.69. A 3x3
    // neighbourhood-mass share was tried as a second condition and
    // REJECTED: a genuine 3-man partial press scores 0.22 against a
    // spread shape's 0.17 — too thin a margin for any threshold — because
    // the share penalises opponents elsewhere on the pitch; it measures
    // the rest of the field, not the press. The spread VALUE therefore no longer gates
    // anything; the gate is the ball-cell pressure alone. The
    // `compactness` parameter stays (caller-compatible) and its
    // CONFIDENCE — a confidence, not the spread value — still feeds the
    // confidence blend below. Default args keep old callers compiling.
    fun analyze(
        pressure: PressureFieldResult,
        compactness: DefensiveCompactnessResult,
        formation: FormationResult,
        ballX: Float = 0f,
        ballY: Float = 0f,
        frameWidth: Float = 0f,
        frameHeight: Float = 0f,
        ballVisible: Boolean = false
    ): PressingRecognitionResult {
        if (!ballVisible) return PressingRecognitionResult()
        // Validity guard (same shape/range rules as ObservedTactics.pressure,
        // without computing the mean it throws away).
        val grid = pressure.pressure
        if (pressure.rows <= 0 || pressure.columns <= 0 || grid.size != pressure.rows ||
            grid.any { it.size != pressure.columns || it.any { v -> !v.isFinite() || v !in 0f..1f } }
        ) return PressingRecognitionResult()
        val measuredPressure = pressure.cellPressureAt(ballX, ballY, frameWidth, frameHeight)
        if (!formation.found || !compactness.compactness.isFinite()) return PressingRecognitionResult()
        val confidence = (formation.confidence.coerceIn(0f,1f) + compactness.confidence.coerceIn(0f,1f) + measuredPressure) / 3f
        // D11: the inverted all-players spread gate is gone (see header).
        // Pressing = opponents compact around the ball, measured by the
        // opponents-only ball-cell pressure. compactness.confidence above
        // is a confidence, not the spread value — the spread value itself
        // is deliberately not read here.
        return PressingRecognitionResult(measuredPressure > 0.4f, confidence)
    }
}
