package com.assistant

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.PathMeasure
import android.os.Looper
import com.assistant.diagnostic.RuntimeLogger
import kotlin.math.roundToInt

/**
 * Phase 1 piece 2 — ExecutionAuthority backend 2: shell input through
 * the Shizuku executor ([ShizukuShellExecutor], foundation piece 1).
 *
 * MEASURED COST (Phase 0, Ed's phone, shell uid 2000 via LADB): one
 * `input` call costs 114–281ms, mean ~172ms. Backend 2 is the SLOW
 * path by measurement — it is a fallback for when backend 1
 * (Accessibility dispatchGesture) fails, never the fast path. Backend 3
 * (binder injection, no fork per gesture) is the fast path and a LATER
 * piece, not this one. Do not present backend 2 as fast.
 *
 * HONEST LIMITS (plan §ExecutionAuthority, carried verbatim):
 * - Single-pointer only — matches current usage (every live gesture is
 *   one stroke), no loss. A multi-stroke gesture returns null from
 *   [translate] and backend 2 is skipped.
 * - No pressure control — the current code never sets pressure, no loss.
 * - One shell spawn per gesture, ~114–281ms measured.
 * - NO delivery callback — the sharpest break. The only feedback is
 *   the process exit code, which proves the command ran, NOT that the
 *   game received it. The confirmDispatch decision for this piece is
 *   option A (see [GestureExecutionAuthority]): exit-0 counts as
 *   "dispatched" so the frame-effect compare still judges the outcome,
 *   and the evidence kind is labelled [EVIDENCE_SHELL_EXIT_0_WEAK] in
 *   telemetry and the log — never presented as a callback.
 *
 * THREADING: [dispatch] blocks (binder round-trip + the `input`
 * process). It must run off the main thread — the live caller is
 * GestureExecutionAuthority.execute() on the SmartAssistBus
 * HandlerThread. A main-thread call is refused outright (fail-safe,
 * reason "main-thread") rather than risking an ANR.
 *
 * The app's own gates (package deny, game foreground, UiExecutionGate,
 * per-source touch gate) live in GestureExecutionAuthority.execute()
 * and stay in front of BOTH backends — shell input does not check the
 * foreground package and could inject into the wrong app. This file
 * never bypasses them.
 */
object ShellInputBackend {

    const val BACKEND_ACCESSIBILITY = "ACCESSIBILITY_DISPATCH"
    const val BACKEND_NAME = "SHELL_INPUT"

    /** Backend 1 evidence: the OS GestureResultCallback fired. */
    const val EVIDENCE_ACCESSIBILITY_CALLBACK = "ACCESSIBILITY_CALLBACK"

    /**
     * Backend 2 evidence: the shell command exited 0. WEAKER than a
     * callback — it proves the command ran, not that the game received
     * the gesture. The frame-effect compare remains the arbiter.
     */
    const val EVIDENCE_SHELL_EXIT_0_WEAK = "SHELL_EXIT_0_WEAK"

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ShellInputBackend",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 40f,
        emergencyExempt = true
    )

    private const val TAG = "ShellInputBackend"
    private const val INPUT_TIMEOUT_MS = 450L
    private const val BIND_WAIT_MS = 100L
    private const val BIND_POLL_MS = 8L

    data class ShellDispatchResult(
        val ok: Boolean,
        val exitCode: Int,
        val reason: String,
        val durationMs: Long
    )

    /**
     * Translate one single-stroke gesture into an `input` argv, or null
     * when backend 2 cannot express it (multi-stroke, empty path,
     * off-screen coordinates, or any parse failure). Coordinates are
     * already screen pixels at this seam (SAAE converts at the choke
     * point); they are only rounded and bounds-checked here.
     * Tap = zero-length path → `input tap x y`; stroke = `input swipe
     * x0 y0 x1 y1 durationMs`.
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
                return arrayOf("input", "tap", x.toString(), y.toString())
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
                "input", "swipe",
                x0.toString(), y0.toString(), x1.toString(), y1.toString(),
                durationMs.toString()
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Stroke duration of the single stroke, or 0 when unreadable. Drives the TouchSourceDiscriminator timer close. */
    fun gestureDurationMs(gesture: GestureDescription): Long {
        return try {
            if (gesture.strokeCount != 1) 0L else gesture.getStroke(0).duration.coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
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
     * Run one gesture through shell `input`. Returns ok=true only on
     * exit code 0 (see the evidence note above — that is weak evidence).
     * Fails closed on: main thread, untranslatable gesture, Shizuku not
     * READY, service bind timeout, command timeout / non-zero exit.
     * Never throws.
     */
    fun dispatch(context: Context, gesture: GestureDescription): ShellDispatchResult {
        val startedMs = System.currentTimeMillis()
        fun done(ok: Boolean, exit: Int, reason: String): ShellDispatchResult =
            ShellDispatchResult(ok, exit, reason, System.currentTimeMillis() - startedMs)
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
        val res = ShizukuShellExecutor.runCommand(argv, INPUT_TIMEOUT_MS)
        val ok = res.ok
        try {
            RuntimeLogger.log(
                "SHELL_INPUT argv=${argv.joinToString(" ")} exit=${res.exitCode} " +
                    "ok=$ok ms=${System.currentTimeMillis() - startedMs} reason=${if (ok) "exit-0" else (res.error ?: "exit-${res.exitCode}")}",
                TAG
            )
        } catch (_: Throwable) {
        }
        return done(ok, res.exitCode, if (ok) "exit-0" else (res.error ?: "exit-${res.exitCode}"))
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
