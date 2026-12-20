package com.assistant.overlay.interceptor

object LongBallCounterEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "LongBallCounterEngine")

    fun detected(
        decision: ThreatDecision
    ): Boolean {

        return decision.direction ==
            ShotDirection.LONG_BALL
    }
}
