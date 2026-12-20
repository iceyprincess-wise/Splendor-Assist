package com.assistant.overlay.interceptor

import com.assistant.UserTouchState
import com.assistant.execution.ExecutionSource

/**
 * PerSourceTouchPolicy (Phase 0 #3) — replaces the global bypassTouchGate
 * with per-source touch rules.
 *
 * PROBLEM (GHOST-1, verified at 208c4a86): InterceptionRuntimeRegistry.bypassTouchGate
 * was a single global boolean, default true. It was introduced so keeper saves
 * fire while the user isn't touching — but it disabled the touch gate for EVERY
 * source: SMART_ASSIST, STUTTER, OCR, legacy. Any accepted request from any
 * engine dispatched with zero user touch. That was the primary ghost-touch
 * surface in the app.
 *
 * RULES (per source):
 * - GOALKEEPER, INTERCEPTION: AUTONOMOUS — do not require touch. They must
 *   save/intercept while the user isn't touching. This is the same definition
 *   as SmartAssistAccessibilityEngine.isEmergencySource() and
 *   ContributionRegistry.isEmergencySource(). The user can revoke autonomy
 *   per source via the ModMenu switches: GOALKEEPER via the
 *   "bypass_touch_gate" switch (keeperAutonomyEnabled), INTERCEPTION via
 *   the "interception_autonomy" switch (interceptionAutonomyEnabled).
 *   When a source's own switch is OFF, that source requires touch; the
 *   other source is unaffected. The switches no longer affect any other source.
 * - SMART_ASSIST: REQUIRES touch. This is the main assist lane AND the OCR
 *   pipe (SmartAssistPipeline.createExecutionRequest uses SMART_ASSIST), so an
 *   OCR-triggered swipe with no user touch is now rejected (closes GHOST-6).
 *   Discrete actions (PASS/SHOT/CROSS/DEFEND) ride SMART_ASSIST; their
 *   "explicit intent trigger" is enforced upstream by the RDL never-fight
 *   gate and UserIntentVision slot holds, where intent is known — the
 *   authority enforces the touch requirement, not a second intent check.
 *   No new intent mechanism is invented here.
 * - STUTTER: REQUIRES touch. STUTTER is a re-assert of an existing hold
 *   (BurstForensicsEngine). The re-assert is only legitimate while the user
 *   is still holding; if the user has released, re-asserting extends a hold
 *   they released (GHOST-7). The 2.5 s isTouching() retention covers brief
 *   touch-state gaps, so a legitimate re-assert while the user still holds
 *   is not dropped.
 * - null / unknown source: REQUIRES touch (fail-closed). Any caller that does
 *   not declare its source is treated as SMART_ASSIST. GestureExecutionAuthority
 *   resolves a null source to SMART_ASSIST before calling requiresTouch().
 *
 * TOUCH SIGNAL: the gate reads UserTouchState.isTouching() for now. The
 * Split-boolean piece (Phase 0 #2) adds UserTouchState.isUserTouchAuthorizing()
 * — a source-discriminated, staleness-guarded, short-window signal. When it
 * lands, the touch check in GestureExecutionAuthority should call
 * isUserTouchAuthorizing() instead of isTouching(). This policy does NOT
 * duplicate the split-boolean logic; it only decides WHO must be touching.
 */
object PerSourceTouchPolicy {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "PerSourceTouchPolicy")

    /**
     * Whether a dispatch from [source] requires an authorizing user touch.
     * Returns false only for an autonomous source (GOALKEEPER, INTERCEPTION)
     * while the user has left that source's own ModMenu autonomy switch ON.
     * SPLIT (2026-12-01): the two sources no longer share one flag —
     * GOALKEEPER reads keeperAutonomyEnabled, INTERCEPTION reads
     * interceptionAutonomyEnabled, so one can be revoked without the other.
     */
    fun requiresTouch(source: ExecutionSource): Boolean {
        return when (source) {
            ExecutionSource.GOALKEEPER -> {
                // Autonomous by policy, revocable by the user via the ModMenu
                // "Keeper dispatch without touch" switch (pref
                // "bypass_touch_gate"). Switch ON (default) = autonomous;
                // switch OFF = even the keeper requires touch.
                !InterceptionRuntimeRegistry.keeperAutonomyEnabled
            }
            ExecutionSource.INTERCEPTION -> {
                // Autonomous by policy, revocable by the user via the ModMenu
                // "INT dispatch without touch" switch (pref
                // "interception_autonomy"). Switch ON (default) = autonomous;
                // switch OFF = even interception requires touch.
                !InterceptionRuntimeRegistry.interceptionAutonomyEnabled
            }
            ExecutionSource.SMART_ASSIST, ExecutionSource.STUTTER -> true
        }
    }

    /**
     * Backend-aware authorization (Phase 1 piece 3): whether an action
     * from [source] may proceed without a live authorizing touch.
     *
     * Legs, in order (G3, v341 — leg 3 DELETED, see
     * isAuthorizationSatisfied below):
     * 1. The policy exempts the source ([requiresTouch] false) —
     *    GOALKEEPER / INTERCEPTION with that source's own ModMenu
     *    autonomy switch ON (keeper / INT split 2026-12-01).
     * 2. The user is authorizing a touch right now
     *    ([UserTouchState.isUserTouchAuthorizing]) — the 500 ms
     *    post-lift retention and 5 s stuck-true cap apply.
     * 3. (DELETED v341) The shell backend was available. A bound shell
     *    is a setup-time fact, not a live "user is touching" signal —
     *    its own KDoc admitted it cannot distinguish holding from
     *    let-go. Whether it explained the fx0x 10:27 dispatches is
     *    UNVERIFIED (the poll log shows bound=false only at ~15 s poll
     *    instants, and fx0x has no BOUND_CLEARED lines, so a stale-true
     *    flag between polls remains possible).
     *    Replacement leg 3: the post-lift window from the REAL finger
     *    signal ([PhysicalTouchState.lastLiftMs], 200..2000 ms after
     *    lift). DOWN is not authorising: G2 drops every dispatch
     *    while a finger is down, so it would be dead code.
     *
     * HONEST LIMIT: with the getevent source unhealthy (shell
     * unbound / poller dead), SMART_ASSIST/STUTTER cannot authorise
     * at all — the fail-closed price of deleting leg 3. That is an
     * on-device proof item for Ed's test of the shipped build, not
     * something this piece can prove in the sandbox.
     */
    /**
     * Which leg authorises [source], or "none". Evaluated once per
     * gate check by GestureExecutionAuthority and logged on the
     * dispatch-boundary line, so an accepted dispatch can be
     * correlated with the leg that authorised it. Legs, in order:
     * "exempt" (source needs no touch), "touch-authorizing" (live
     * isUserTouchAuthorizing()), "post-lift" (200..2000 ms after a
     * lift, from the real finger signal). "none" authorises nothing.
     */
    /** Post-lift authorization opens right after the 18 ms settle guard and stays live for 1.8 s of active play (evdev UP backed; cleared immediately on non-match). */
    const val POST_LIFT_MIN_MS = 18L
    const val POST_LIFT_MAX_MS = 1_800L

    fun authorizationLeg(source: ExecutionSource): String {
        if (!requiresTouch(source)) return "exempt"
        val nowMs = System.currentTimeMillis()
        // Never authorize while the user's physical finger is actively held down
        // (eliminates guaranteed upstream -> over-finger rejection loops).
        if (com.assistant.PhysicalTouchState.isDown(nowMs)) return "none"
        if (UserTouchState.isUserTouchAuthorizing(nowMs)) return "touch-authorizing"
        val liftMs = com.assistant.PhysicalTouchState.lastLiftMs()
        if (liftMs != 0L) {
            val ageMs = nowMs - liftMs
            if (ageMs in POST_LIFT_MIN_MS..POST_LIFT_MAX_MS) return "post-lift"
        }
        return "none"
    }

    fun isAuthorizationSatisfied(source: ExecutionSource): Boolean {
        // Consequence (stated, not hidden): with getevent unhealthy
        // (shell unbound / poller dead) SMART_ASSIST/STUTTER cannot
        // authorise at all — that is the fail-closed price of deleting
        // leg 3, and the on-device test must measure it.
        return authorizationLeg(source) != "none"
    }

    /**
     * Shell-backend availability (Phase 1): the shell UserService is
     * bound. [ShizukuShellExecutor.bindShellService] refuses unless
     * the connection state is READY, and the binder-death /
     * disconnect listeners clear the bound flag — so the volatile
     * flag IS the synchronous "executor READY + shell service bound"
     * signal: no Context needed at the gate, and no binder IPC on
     * the hot path (a live pingBinder per gate check would be an IPC
     * per frame). Fail-closed: unbound reads false. The actual
     * injection still goes through the executor's own bound check
     * in runCommand, so a stale-true flag can only authorize an
     * attempt, never an injection.
     */
    // G3: isShellBackendAvailable() DELETED with leg 3. Verified: its
    // only caller in the repo was isAuthorizationSatisfied() above.
    // The shell backend is still ATTEMPTED (backends 2/3 in
    // GestureExecutionAuthority) — it just no longer AUTHORISES.
}
