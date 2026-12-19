package com.assistant.overlay.interceptor



enum class CrossAction {
    HOLD,
    CLAIM,
    PUNCH
}

object CrossClaimEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "CrossClaimEngine")
    fun evaluate(decision: ThreatDecision): CrossAction {
        val actionOrdinal = com.assistant.NativePorts.claim(
            decision.direction.ordinal,
            decision.priority
        )
        return CrossAction.values()[actionOrdinal]
    }
}
