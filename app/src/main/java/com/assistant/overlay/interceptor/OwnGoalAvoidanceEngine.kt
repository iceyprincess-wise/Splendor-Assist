package com.assistant.overlay.interceptor

enum class OwnGoalSafety {

    SAFE,

    RISKY,

    BLOCKED
}

object OwnGoalAvoidanceEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "OwnGoalAvoidanceEngine")

    @JvmOverloads
    fun evaluate(
        direction: ShotDirection,
        zone: ThreatZone,
        isKeeper: Boolean = false
    ): OwnGoalSafety {

        return when {

            zone == ThreatZone.GOAL_AREA &&
            direction == ShotDirection.CENTER ->
                if (isKeeper) OwnGoalSafety.RISKY else OwnGoalSafety.BLOCKED

            zone == ThreatZone.GOAL_AREA ->
                OwnGoalSafety.RISKY

            else ->
                OwnGoalSafety.SAFE
        }
    }

    fun allowExecution(
        safety: OwnGoalSafety
    ): Boolean {

        return safety !=
            OwnGoalSafety.BLOCKED
    }
}
