package com.assistant

object SpeedCompensationEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "SpeedCompensationEngine",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 1f
    )
    private val outBuffer = ThreadLocal.withInitial { FloatArray(5) }
    fun compensate(distance: Float, angle: Float, strength: Int): SpeedCompensationResult {
        val buf = outBuffer.get() ?: FloatArray(5)
        NativePorts.speed(distance, angle, strength, 0f, 0f, 0f, 0f, 0f, buf)
        return SpeedCompensationResult(buf[0], buf[1], buf[2], buf[3], buf[4])
    }
}
