package com.assistant.overlay.interceptor

import com.assistant.ShizukuShellExecutor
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
 *   via the ModMenu "bypass_touch_gate" switch: when the switch is OFF, even
 *   these sources require touch. The switch no longer affects any other source.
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

    /**
     * Whether a dispatch from [source] requires an authorizing user touch.
     * Returns false only for the autonomous sources (GOALKEEPER, INTERCEPTION)
     * while the user has left the ModMenu bypass switch ON.
     */
    fun requiresTouch(source: ExecutionSource): Boolean {
        return when (source) {
            ExecutionSource.GOALKEEPER, ExecutionSource.INTERCEPTION -> {
                // Autonomous by policy, revocable by the user via the ModMenu
                // "bypass_touch_gate" switch. Switch ON (default) = autonomous;
                // switch OFF = even keeper/interception require touch.
                !InterceptionRuntimeRegistry.bypassTouchGate
            }
            ExecutionSource.SMART_ASSIST, ExecutionSource.STUTTER -> true
        }
    }

    /**
     * Backend-aware authorization (Phase 1 piece 3): whether an action
     * from [source] may proceed without a live authorizing touch.
     *
     * Three legs, in order. The first two are the behaviour as it
     * stood; the third is the piece-3 addition:
     * 1. The policy exempts the source ([requiresTouch] false) —
     *    GOALKEEPER / INTERCEPTION with the ModMenu bypass switch ON.
     * 2. The user is authorizing a touch right now
     *    ([UserTouchState.isUserTouchAuthorizing]) — the 500 ms
     *    post-lift retention and 5 s stuck-true cap apply.
     * 3. The shell backend is available ([isShellBackendAvailable]).
     *    The touch signal is starved at the event level (A11Y_FLOW
     *    all -1 in batch 9) even with the mask re-asserted, so a
     *    missing touch proves nothing about whether the user is
     *    holding a control. The shell path carries its own
     *    authorization instead: the user deliberately set Shizuku up
     *    (installed, server running, permission granted), the service
     *    is bound, and the app's own gates (package deny, game
     *    foreground, UiExecutionGate) still run in front of BOTH
     *    backends in GestureExecutionAuthority.execute().
     *
     * When the shell backend is NOT available this reduces exactly to
     * the old condition: requiresTouch(source) &&
     * !isUserTouchAuthorizing(). Behaviour with the Accessibility
     * backend is unchanged.
     *
     * HONEST LIMIT: shell availability is a setup-time authorization,
     * not a live "user is touching" signal. It cannot distinguish a
     * user holding the stick from a user who has let go. The
     * mitigations that remain are the app's own gates above, the
     * upstream never-fight gates (UserIntentVision slot holds — the
     * assist never steers against the user's own drag), and backend 1
     * still being attempted first in execute(). Ghost movement on
     * the shell path is an on-device proof item for Ed's test of the
     * shipped build, not something this piece can prove in the sandbox.
     */
    fun isAuthorizationSatisfied(source: ExecutionSource): Boolean {
        if (!requiresTouch(source)) return true
        if (UserTouchState.isUserTouchAuthorizing()) return true
        return isShellBackendAvailable()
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
    fun isShellBackendAvailable(): Boolean = ShizukuShellExecutor.isShellServiceBound()
}
