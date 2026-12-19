package com.assistant

import com.assistant.diagnostic.AdapterSignalBus
import com.assistant.diagnostic.RuntimeLogger

object MemoryPressureBusEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MemoryPressureBusEngine")
    fun publish(tier: String, availMb: Long) {
        AdapterSignalBus.publishMemory(tier, availMb)
        // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted — the
        // publishDeviceMemory mirror is gone with it.
        try { MemoryCaptureGateEngine.onTierChange(tier, availMb) } catch (_: Throwable) {}
        if (tier == "CRITICAL")
            RuntimeLogger.log("MemoryPressureBus: CRITICAL (avail=${availMb}MB)", "MEMBUSENGINE")
    }
}
