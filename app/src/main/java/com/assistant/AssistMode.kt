package com.assistant

/**
 * Top-level operating mode for Splendor-Assist.
 *
 * All three modes use documented public Android APIs (MediaProjection,
 * WindowManager, AccessibilityService.dispatchGesture) and share the same
 * lightweight vision core tuned for 4 GB Redmi 15C hardware.
 */
enum class AssistMode(val label: String) {
    /**
     * Live 5-domain reactive gameplay assist: vision routes pass, shot,
     * close-control/agility (MagneticFeet + V5 Agility), controlled-defender
     * interception, and honest GK cues cleanly without 60-engine contention.
     */
    REACTIVE_ASSIST("Reactive 5-Domain Assist"),

    /**
     * Manual Hybrid Button-Hub (v394): strict zero auto-fire; gestures fire
     * only from touchable overlay trigger pads or evdev Slot 4 Dash release.
     */
    BUTTON_HUB("Button-Hub Pads"),

    /**
     * Read-only Visual Tactical HUD: zero synthetic touches (0 ms input lag,
     * zero thumb collision), drawing live tactical cues on a non-touchable canvas.
     */
    VISUAL_HUD_ONLY("Visual HUD Only");

    companion object {
        fun fromStored(name: String?): AssistMode {
            if (name.isNullOrBlank()) return REACTIVE_ASSIST
            return entries.firstOrNull { it.name == name } ?: REACTIVE_ASSIST
        }
    }
}
