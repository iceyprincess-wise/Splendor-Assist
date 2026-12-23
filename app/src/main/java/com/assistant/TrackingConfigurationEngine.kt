package com.assistant

object TrackingConfigurationEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "TrackingConfigurationEngine")

    @Volatile
    private var configuration = TrackingConfiguration()

    fun current(): TrackingConfiguration = configuration

    fun update(
        block:(TrackingConfiguration)->TrackingConfiguration
    ){
        configuration = block(configuration)
    }

    fun reset(){
        configuration = TrackingConfiguration()
    }
}
