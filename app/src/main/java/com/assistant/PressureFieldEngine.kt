package com.assistant

import kotlin.math.sqrt

object PressureFieldEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "PressureFieldEngine")

    private const val GRID_COLUMNS = 8
    private const val GRID_ROWS = 6

    fun compute(
        scene: SceneSnapshot,
        frameWidth: Float,
        frameHeight: Float
    ): PressureFieldResult {

        val grid = Array(GRID_ROWS) { FloatArray(GRID_COLUMNS) }

        if (frameWidth <= 0f || frameHeight <= 0f) {
            return PressureFieldResult(GRID_COLUMNS, GRID_ROWS, grid)
        }

        // Fix 13 safe subset: the opponent list is NOT built — iterate the
        // shared players() list once and skip the user team inline. The
        // grid itself stays freshly allocated per call on purpose: the
        // result is published via Phase3WorldStateStore (@Volatile latest)
        // and read live by ActiveGestureController:247, so reusing the
        // grid would mutate a published frame's state under its readers
        // (same retention proof as #137's lane graph — full pooling UNSAFE).
        val players = ObservedTactics.players(scene)
        for (row in 0 until GRID_ROWS) {
            for (col in 0 until GRID_COLUMNS) {

                val x = (col + 0.5f) * frameWidth / GRID_COLUMNS
                val y = (row + 0.5f) * frameHeight / GRID_ROWS

                var pressure = 0f

                for (player in players) {
                    if (player.isUserTeam) continue
                    val dx = player.x - x
                    val dy = player.y - y
                    val d = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)

                    pressure += 1f / d
                }

                grid[row][col] = pressure
            }
        }

        var maxValue = 0f

        grid.forEach { r ->
            r.forEach {
                if (it > maxValue) maxValue = it
            }
        }

        if (maxValue > 0f) {
            // No68-I-D25: the inner `if (dynamicMax > 0f)` was redundant —
            // this block only runs when maxValue > 0. Divide directly.
            grid.forEachIndexed { r, _ ->
                grid[r].indices.forEach { c ->
                    grid[r][c] /= maxValue
                }
            }
        }

        return PressureFieldResult(
            GRID_COLUMNS,
            GRID_ROWS,
            grid
        )
    }
}
