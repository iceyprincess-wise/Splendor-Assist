package com.assistant

data class SmartAssistConfiguration(
    val passThreshold: Int = 50,
    val shotThreshold: Int = 50,
    val crossThreshold: Int = 50,
    val panicThreshold: Int = 80,
    val authority: Int = 100,
    val assistMode: AssistMode = AssistMode.REACTIVE_ASSIST,
    val visualHudOverlayEnabled: Boolean = false
)
