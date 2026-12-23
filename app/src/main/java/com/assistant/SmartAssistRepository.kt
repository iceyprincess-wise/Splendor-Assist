package com.assistant

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SmartAssistRepository(context: Context) {
    companion object {
        private const val PREFS_NAME = "smart_assist_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PASS = "pass_threshold"
        private const val KEY_SHOT = "shot_threshold"
        private const val KEY_CROSS = "cross_threshold"
        private const val KEY_PANIC_THRESHOLD = "panic_threshold"
        private const val KEY_AUTHORITY = "authority"
        private const val KEY_ASSIST_MODE = "assist_mode"
        private const val KEY_VISUAL_HUD_OVERLAY = "visual_hud_overlay"
        private const val KEY_MIGRATED_HUD_OFF_V398 = "migrated_hud_off_v398"
        
        // Static accessor for controllers that need it
        private var instance: SmartAssistRepository? = null
        private var staticState: SmartAssistState = SmartAssistState()
        
        fun enabled(): Boolean = staticState.enabled
        internal fun setEnabledForTest(enabled: Boolean) {
            staticState = staticState.copy(enabled = enabled)
        }
        fun assistMode(): AssistMode = staticState.configuration.assistMode
        fun visualHudOverlayEnabled(): Boolean =
            staticState.configuration.visualHudOverlayEnabled || staticState.configuration.assistMode == AssistMode.VISUAL_HUD_ONLY

        internal fun setAssistModeForTest(mode: AssistMode) {
            staticState = staticState.copy(configuration = staticState.configuration.copy(assistMode = mode))
            applyModeSideEffects(mode)
        }

        internal fun setVisualHudOverlayForTest(enabled: Boolean) {
            staticState = staticState.copy(configuration = staticState.configuration.copy(visualHudOverlayEnabled = enabled))
        }

        private fun applyModeSideEffects(mode: AssistMode) {
            when (mode) {
                AssistMode.REACTIVE_ASSIST -> {
                    com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly = false
                    com.assistant.hub.ButtonHubCoordinator.overlayPadsEnabled = false
                }
                AssistMode.BUTTON_HUB -> {
                    com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly = true
                    com.assistant.hub.ButtonHubCoordinator.overlayPadsEnabled = true
                }
                AssistMode.VISUAL_HUD_ONLY -> {
                    com.assistant.hub.ButtonHubCoordinator.strictButtonHubOnly = false
                    com.assistant.hub.ButtonHubCoordinator.overlayPadsEnabled = false
                }
            }
        }
        fun panicActive(): Boolean = staticState.panicMode
        // AUTO-PANIC GATE: the user's Panic switch choice. True only when
        // the user turned Panic on in the mod menu or the Smart Assist
        // control room.
        fun panicUserEnabled(): Boolean = staticState.panicUserEnabled
        fun configuration(): SmartAssistConfiguration = staticState.configuration
        
        // PHASE10_PANIC_PERSISTENCE_FINAL_MARKER
        // System-only: activate panic without touching the user's switch
        // choice. Must NOT go through updatePanicMode() — that is the
        // user's write and would record a system activation as consent.
        fun activatePanic() {
            instance?.setPanicActive(true)
                ?: run {
                    staticState = staticState.copy(panicMode = true)
                }
        }
        
        fun clearPanic() {
            instance?.setPanicActive(false)
                ?: run {
                    staticState = staticState.copy(panicMode = false)
                }
        }
    }
    
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<SmartAssistState> = _state.asStateFlow()
    
    init {
        instance = this
        updateStaticState()
        applyModeSideEffects(_state.value.configuration.assistMode)
    }
    
    private fun updateStaticState() {
        staticState = _state.value
    }
    
    private fun loadState(): SmartAssistState {
        val migratedHudOff = prefs.getBoolean(KEY_MIGRATED_HUD_OFF_V398, false)
        val visualHudDefault = if (!migratedHudOff) {
            prefs.edit()
                .putBoolean(KEY_VISUAL_HUD_OVERLAY, false)
                .putBoolean(KEY_MIGRATED_HUD_OFF_V398, true)
                .apply()
            false
        } else {
            prefs.getBoolean(KEY_VISUAL_HUD_OVERLAY, false)
        }
        return SmartAssistState(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            panicMode = false, // Never restore stale panic state across sessions
            configuration = SmartAssistConfiguration(
                // No66-D17: persisted ints were read verbatim — a stale or
                // out-of-range value flowed straight into the config and
                // crashed the control room (Slider throws outside 0..100).
                // Same class as No63-D12/D13 (INT/GK repos); clamp here.
                passThreshold = prefs.getInt(KEY_PASS, 50).coerceIn(0, 100),
                shotThreshold = prefs.getInt(KEY_SHOT, 50).coerceIn(0, 100),
                crossThreshold = prefs.getInt(KEY_CROSS, 50).coerceIn(0, 100),
                panicThreshold = prefs.getInt(KEY_PANIC_THRESHOLD, 80).coerceIn(0, 100),
                authority = prefs.getInt(KEY_AUTHORITY, 100).coerceIn(0, 100),
                assistMode = AssistMode.fromStored(prefs.getString(KEY_ASSIST_MODE, AssistMode.REACTIVE_ASSIST.name)),
                visualHudOverlayEnabled = visualHudDefault
            )
        )
    }
    
    fun saveState(newState: SmartAssistState) {
        prefs.edit().apply {
            putBoolean(KEY_ENABLED, newState.enabled)
            // putBoolean(KEY_PANIC, newState.panicMode) // Panic is transient, do not persist
            putInt(KEY_PASS, newState.configuration.passThreshold)
            putInt(KEY_SHOT, newState.configuration.shotThreshold)
            putInt(KEY_CROSS, newState.configuration.crossThreshold)
            putInt(KEY_PANIC_THRESHOLD, newState.configuration.panicThreshold)
            putInt(KEY_AUTHORITY, newState.configuration.authority)
            putString(KEY_ASSIST_MODE, newState.configuration.assistMode.name)
            putBoolean(KEY_VISUAL_HUD_OVERLAY, newState.configuration.visualHudOverlayEnabled)
            apply()
        }
        _state.value = newState.copy(lastUpdated = System.currentTimeMillis())
        updateStaticState()
        applyModeSideEffects(newState.configuration.assistMode)
    }
    
    fun updateEnabled(enabled: Boolean) = saveState(_state.value.copy(enabled = enabled))
    fun updateAssistMode(mode: AssistMode) =
        saveState(_state.value.copy(configuration = _state.value.configuration.copy(assistMode = mode)))
    fun updateVisualHudOverlayEnabled(enabled: Boolean) =
        saveState(_state.value.copy(configuration = _state.value.configuration.copy(visualHudOverlayEnabled = enabled)))
    // User write (mod-menu Panic toggle, Smart Assist control room): records
    // the user's switch choice AND the live panic state. This is the ONLY
    // writer of panicUserEnabled — the system paths (activatePanic /
    // clearPanic) go through setPanicActive() and never touch it.
    fun updatePanicMode(panic: Boolean) = saveState(_state.value.copy(panicMode = panic, panicUserEnabled = panic))
    // System-only: set the live panic state without touching the user's
    // switch choice. Used by activatePanic() / clearPanic().
    fun setPanicActive(active: Boolean) = saveState(_state.value.copy(panicMode = active))
    // No66-D17: no clamp — any caller could persist an out-of-range threshold
    // that later crashes the control-room sliders. The repo is the choke
    // point (all writers go through here, incl. ModMenu); clamp here.
    fun updateThresholds(pass: Int, shot: Int, cross: Int) = 
        saveState(_state.value.copy(configuration = _state.value.configuration.copy(
            passThreshold = pass.coerceIn(0, 100), shotThreshold = shot.coerceIn(0, 100), crossThreshold = cross.coerceIn(0, 100)
        )))

    fun updateAuthority(authority:Int)=
        saveState(
            _state.value.copy(
                configuration =
                    _state.value.configuration.copy(
                        authority = authority.coerceIn(0, 100)
                    )
            )
        )

fun getCurrentState(): SmartAssistState = _state.value
}
