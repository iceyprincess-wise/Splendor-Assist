package com.assistant

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.PathMeasure
import android.os.Looper
import com.assistant.diagnostic.RuntimeLogger
import kotlin.math.roundToInt

/**
 * Phase 1 piece 4 — ExecutionAuthority backend 3: binder injection
 * through the Shizuku UserService ([ShellUserService.injectMotion]).
 *
 * WHY IT EXISTS: backend 2 (shell `input`) forks a fresh Android runtime
 * per gesture — measured 114–281ms/call on Ed's phone (Phase 0), too
 * slow for the keeper path. Backend 3 injects real MotionEvents through
 * IInputManager.injectInputEvent via the input-service binder, in the
 * UserService process (shell uid 2000): no fork per gesture, binder
 * round-trips only (~1ms/event), and a boolean return from the
 * inputflinger — a real delivery signal, unlike shell exit-0.
 *
 * HOW IT REACHES THE SERVICE: there is NO new AIDL method. The gesture
 * is formatted as a reserved argv ([INJECT_ARGV0]) and sent through the
 * existing [ShizukuShellExecutor.runCommand] channel; ShellUserService
 * intercepts that argv[0] before ProcessBuilder and injects in-process.
 * That keeps the AIDL surface unchanged (no framework-parcelable
 * compile risk) and keeps the injection code in the shell process where
 * it belongs. The result travels back as exit code + stdout "1"/"0":
 * ok is true only when the service exit code is 0 AND stdout is "1"
 * (every injected event returned true).
 *
 * ORDER (GestureExecutionAuthority): backend 1 (Accessibility) first,
 * backend 3 second, backend 2 (shell `input`) last — backend 3 is the
 * fast path, backend 2 the slow fallback. Backend 1 and backend 2
 * behaviour is unchanged.
 *
 * EVIDENCE: [EVIDENCE_SHELL_BINDER_RESULT] — the inputflinger's boolean.
 * Stronger than shell exit-0 (proves the event was accepted for dispatch
 * to the focused window), weaker than the accessibility callback (no OS
 * gesture lifecycle). The frame-effect compare remains the arbiter.
 *
 * HONEST LIMITS:
 * - Single-pointer only — matches current usage (every live gesture is
 *   one stroke), no loss. A multi-stroke gesture returns null from
 *   [translate] and backend 3 is skipped (backend 2 is skipped too).
 * - No pressure control — the current code never sets pressure, no loss.
 * - The transact's acceptance by this HyperOS inputflinger is UNVERIFIED
 *   until Ed's phone runs it (the UID acceptance itself is PROVEN — the
 *   `input` command runs as the same shell uid 2000 and delivers).
 * - The inject branch ignores the runCommand timeout (no process to
 *   kill); the transact is bounded by the inputflinger's own injection
 *   timeout (believed ~5s, UNVERIFIED). A stuck transact blocks the
 *   calling thread — the same thread backend 2 already blocks on.
 *
 * THREADING: [dispatch] blocks (binder round-trips). It must run off the
 * main thread — the live caller is GestureExecutionAuthority.execute()
 * on the SmartAssistBus HandlerThread. A main-thread call is refused
 * outright (fail-safe, reason "main-thread") rather than risking an ANR.
 *
 * The app's own gates (package deny, game foreground, UiExecutionGate,
 * per-source touch gate) live in GestureExecutionAuthority.execute()
 * and stay in front of ALL backends — binder injection does not check
 * the foreground package and could inject into the wrong app. This file
 * never bypasses them.
 */
object ShellBinderBackend {

    const val BACKEND_NAME = "SHELL_BINDER"

    /** Backend 3 evidence: the inputflinger's inject boolean. */
    const val EVIDENCE_SHELL_BINDER_RESULT = "SHELL_BINDER_RESULT"

    /** Reserved argv[0]: intercepted by ShellUserService, never a shell command. */
    const val INJECT_ARGV0 = "__inject_motion__"

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ShellBinderBackend",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 25f,
        emergencyExempt = true
    )

    private const val INJECT_TIMEOUT_MS = 450L
    private const val BIND_WAIT_MS = 100L
    private const val BIND_POLL_MS = 8L

    private const val TAG = "ShellBinderBackend"

    data class BinderDispatchResult(
        val ok: Boolean,
        val exitCode: Int,
        val reason: String,
        val durationMs: Long
    )

    /**
     * Translate one single-stroke gesture into an inject argv, or null
     * when backend 3 cannot express it (multi-stroke, empty path,
     * off-screen coordinates, or any parse failure). Coordinates are
     * already screen pixels at this seam (SAAE converts at the choke
     * point); they are only rounded and bounds-checked here.
     * Tap = zero-length path → `__inject_motion__ tap x y`; stroke →
     * `__inject_motion__ swipe x0 y0 x1 y1 durationMs`.
     */
    fun translate(gesture: GestureDescription): Array<String>? {
        return try {
            if (gesture.strokeCount != 1) return null
            val stroke = gesture.getStroke(0)
            val path = stroke.path ?: return null
            val measure = PathMeasure(path, false)
            val length = measure.length
            val start = FloatArray(2)
            val end = FloatArray(2)
            if (length <= 0f) {
                measure.getPosTan(0f, start, null)
                val x = start[0].roundToInt()
                val y = start[1].roundToInt()
                if (!onScreen(x, y)) return null
                return arrayOf(INJECT_ARGV0, "tap", x.toString(), y.toString())
            }
            measure.getPosTan(0f, start, null)
            measure.getPosTan(length, end, null)
            val x0 = start[0].roundToInt()
            val y0 = start[1].roundToInt()
            val x1 = end[0].roundToInt()
            val y1 = end[1].roundToInt()
            if (!onScreen(x0, y0) || !onScreen(x1, y1)) return null
            val durationMs = stroke.duration.coerceIn(1L, 10_000L)
            arrayOf(
                INJECT_ARGV0, "swipe",
                x0.toString(), y0.toString(), x1.toString(), y1.toString(),
                durationMs.toString()
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun onScreen(x: Int, y: Int): Boolean {
        if (x < 0 || y < 0) return false
        val w = com.assistant.vision.CameraProfile.sourceWidth
        val h = com.assistant.vision.CameraProfile.sourceHeight
        if (w > 0 && x > w) return false
        if (h > 0 && y > h) return false
        return true
    }

    /**
     * Run one gesture through binder injection. Returns ok=true only when
     * the service exited 0 AND reported "1" (every event accepted).
     * Fails closed on: main thread, untranslatable gesture, Shizuku not
     * READY, service bind timeout, command timeout / non-zero exit /
     * stdout != "1". Never throws.
     */
    fun dispatch(context: Context, gesture: GestureDescription): BinderDispatchResult {
        val startedMs = System.currentTimeMillis()
        fun done(ok: Boolean, exit: Int, reason: String): BinderDispatchResult =
            BinderDispatchResult(ok, exit, reason, System.currentTimeMillis() - startedMs)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return done(false, -1, "main-thread")
        }
        val argv = translate(gesture) ?: return done(false, -1, "untranslatable")
        if (ShizukuShellExecutor.ensureReady(context) != ShizukuConnectionState.READY) {
            return done(false, -1, "shizuku-not-ready")
        }
        if (!ShizukuShellExecutor.isShellServiceBound()) {
            // First fallback gesture pays the bind: bind is async, so
            // wait a bounded window for onServiceConnected. Later
            // gestures find the daemon service already bound.
            ShizukuShellExecutor.bindShellService(context)
            if (!awaitBound()) return done(false, -1, "bind-timeout")
        }
        val res = ShizukuShellExecutor.runCommand(argv, INJECT_TIMEOUT_MS)
        val ok = res.ok && res.stdout.trim() == "1"
        try {
            RuntimeLogger.log(
                "SHELL_BINDER argv=${argv.joinToString(" ")} exit=${res.exitCode} " +
                    "ok=$ok ms=${System.currentTimeMillis() - startedMs} reason=${if (ok) "injected" else (res.error ?: "exit-${res.exitCode}")}",
                TAG
            )
        } catch (_: Throwable) {
        }
        return done(ok, res.exitCode, if (ok) "injected" else (res.error ?: "exit-${res.exitCode}"))
    }

    private fun awaitBound(): Boolean {
        val deadlineMs = System.currentTimeMillis() + BIND_WAIT_MS
        while (System.currentTimeMillis() < deadlineMs) {
            if (ShizukuShellExecutor.isShellServiceBound()) return true
            try {
                Thread.sleep(BIND_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } catch (_: Throwable) {
                return false
            }
        }
        return ShizukuShellExecutor.isShellServiceBound()
    }
}
