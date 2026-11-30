package com.assistant.overlay.interceptor

object InterceptionRuntimeRegistry {

    @Volatile
    var enabled: Boolean = true

    @Volatile var autoIntercept: Boolean = true

    @Volatile var armed: Boolean = true

    // Phase 0 #3 (PerSourceTouchPolicy): RE-SCOPED, renamed G3 (v341):
    // keeperAutonomyEnabled — this flag used to bypass the touch gate
    // GLOBALLY (every source dispatched without touch — GHOST-1). It now
    // governs ONLY the autonomous sources (KEEPER/INTERCEPTION):
    // PerSourceTouchPolicy.requiresTouch() returns !keeperAutonomyEnabled
    // for them. SMART_ASSIST (incl. the OCR pipe) and STUTTER always
    // require touch, regardless of this flag. The SharedPreferences key
    // ("bypass_touch_gate", default true) is UNCHANGED so an existing user
    // preference migrates; only the identifier and the ModMenu label changed.
    // The flag can NEVER authorise injection over a live finger: G2 in
    // GestureExecutionAuthority drops every source while a finger is down.
    @Volatile var keeperAutonomyEnabled: Boolean = true

    @Volatile
    var awareness: Int = 100

    @Volatile
    var prediction: Int = 100
}
