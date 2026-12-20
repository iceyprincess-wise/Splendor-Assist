package com.assistant

data class RuntimeObservation(
    val timestampMs: Long,
    val health: RuntimeHealthMonitor.HealthState,
    val decisions: Long,
    val routed: Long,
    val loadShed: String,
    val selfHealRunning: Boolean,
    val selfHealStatus: String,
    val totalHeals: Int,
    val performanceAuthority: Int
) {
    companion object {
        fun capture(): RuntimeObservation {
            val health = RuntimeHealthMonitor.snapshot()
            val decision = RuntimeDecisionLoop.decisionRuntimeSnapshot()

            val decisions =
                (decision["decisions"] as? Number)?.toLong() ?: 0L

            val routed =
                (decision["routed"] as? Number)?.toLong() ?: 0L

            // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted —
            // no load-shed signal exists anymore; UNKNOWN is the honest value.
            val loadShed = "UNKNOWN"

            return RuntimeObservation(
                timestampMs = System.currentTimeMillis(),
                health = health,
                decisions = decisions,
                routed = routed,
                loadShed = loadShed,
                selfHealRunning = RuntimeSelfHealEngine.isRunning(),
                selfHealStatus = RuntimeSelfHealEngine.agentStatus,
                totalHeals = RuntimeSelfHealEngine.totalHeals,
                performanceAuthority = RuntimePerformanceCoordinator.authority()
            )
        }
    }
}
