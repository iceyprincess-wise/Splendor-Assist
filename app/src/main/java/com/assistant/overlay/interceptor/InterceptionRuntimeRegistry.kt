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

    // SPLIT (2026-12-01, keeper/INT autonomy split): the keeper and
    // interception no-touch rights are now SEPARATE flags. Before this
    // split one flag governed both autonomous sources, so the log could
    // not tell which source's autonomy caused a ghost touch and Ed
    // could not turn one off while keeping the other. keeperAutonomyEnabled
    // (above, pref "bypass_touch_gate") governs GOALKEEPER only;
    // interceptionAutonomyEnabled (here, pref "interception_autonomy",
    // default true) governs INTERCEPTION only. Both default true, so a
    // user who never touches the new switch sees exactly the old
    // behaviour. Turning keeper autonomy OFF disables only the keeper's
    // no-touch right — it does NOT disable the keeper engine
    // (GoalkeeperRuntimeState.enabled is a separate switch).
    @Volatile var interceptionAutonomyEnabled: Boolean = true

    @Volatile
    var awareness: Int = 100

    @Volatile
    var prediction: Int = 100
}
