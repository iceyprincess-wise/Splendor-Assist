package com.assistant

data class PassingLane(
    val passer: TrackedPlayer,
    val receiver: TrackedPlayer,
    val distance: Float,
    val pressure: Float,
    val blocked: Boolean,
    val score: Float,
    // LIGHTWEIGHT-2E (3): true when the receiver is onside at release
    // (set by OffsideRiskEstimationEngine.analyze via copy; default
    // true = today's behaviour — no gate fires until the engine runs).
    val offsideSafe: Boolean = true
)
