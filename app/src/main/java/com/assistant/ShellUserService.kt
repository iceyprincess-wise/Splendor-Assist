package com.assistant

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Phase 1 foundation: the Shizuku UserService that runs shell commands.
 *
 * This class runs in the Shizuku UserService process as shell (uid 2000),
 * NOT in the app process. That is the whole point: the app process never
 * shells out (zero Runtime.exec / ProcessBuilder in the app process), and
 * the shell-privileged process is a separate process that survives the
 * app process being frozen or killed.
 *
 * This is the ONLY file in the repo allowed to call ProcessBuilder.
 * Every other file must go through [ShizukuShellExecutor.runCommand].
 *
 * Shizuku v13 tries the (Context) constructor first; the Context it
 * passes is NOT a working app Context (most Context APIs do not work in
 * a UserService process) — it is accepted and ignored here on purpose.
 */
class ShellUserService : IShellService.Stub {

    constructor() : super()

    @Suppress("UNUSED_PARAMETER")
    constructor(context: android.content.Context) : super()

    companion object {
        private const val MAX_OUTPUT_BYTES = 64 * 1024
        private const val EXIT_SERVICE_FAILURE = -1
        private const val EXIT_TIMED_OUT = -2
        // Phase 1 piece 4 — backend 3 inject protocol (see injectMotion).
        private const val INJECT_ARGV0 = "__inject_motion__"
        private const val INPUT_SERVICE_NAME = "input"
        private const val INPUT_MANAGER_DESCRIPTOR = "android.hardware.input.IInputManager"
        // android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT.
        // Literal, not the constant: the field is hidden API.
        private const val INJECT_MODE_WAIT_FOR_RESULT = 1
        private const val TAP_UP_DELAY_MS = 10L
        private const val SWIPE_STEPS = 8
    }

    override fun runCommand(
        argv: Array<String>?,
        timeoutMs: Long,
        stdout: Array<String>?,
        stderr: Array<String>?
    ): Int {
        if (argv == null || argv.isEmpty()) {
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = "empty argv"
            return EXIT_SERVICE_FAILURE
        }
        // Phase 1 piece 4 — backend 3: a reserved argv[0] is not a shell
        // command at all; it is an in-process binder injection request.
        // It never reaches ProcessBuilder (no fork per gesture).
        if (argv[0] == INJECT_ARGV0) return injectMotion(argv, stdout, stderr)
        val safeTimeoutMs = timeoutMs.coerceIn(100L, 120_000L)
        var process: Process? = null
        return try {
            process = ProcessBuilder(argv.toList()).start()
            val proc = process
            val outBytes = ByteArrayOutputStream()
            val errBytes = ByteArrayOutputStream()
            val outThread = Thread { copyCapped(proc.inputStream, outBytes) }
            val errThread = Thread { copyCapped(proc.errorStream, errBytes) }
            outThread.start()
            errThread.start()
            val finished = proc.waitFor(safeTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                outThread.join(1000)
                errThread.join(1000)
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = "TIMEOUT after ${safeTimeoutMs}ms"
                if (stdout != null && stdout.isNotEmpty()) stdout[0] = ""
                return EXIT_TIMED_OUT
            }
            outThread.join(2000)
            errThread.join(2000)
            if (stdout != null && stdout.isNotEmpty()) stdout[0] = outBytes.toString(Charsets.UTF_8.name())
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = errBytes.toString(Charsets.UTF_8.name())
            proc.exitValue()
        } catch (e: Throwable) {
            try {
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = (e.toString())
            } catch (_: Throwable) {
            }
            EXIT_SERVICE_FAILURE
        } finally {
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Phase 1 piece 4 — backend 3: inject MotionEvents through the input
     * service binder (IInputManager.injectInputEvent), in-process, no
     * fork per gesture. Reached only via the reserved argv[0]
     * [INJECT_ARGV0] intercepted in [runCommand]; it never goes through
     * ProcessBuilder.
     *
     * MECHANISM (traced from AOSP, android16-release + android15/14):
     * - AIDL is NOT used for the input call: a same-package AIDL
     *   (android.hardware.input) would be shadowed by the boot
     *   classloader (parent-first), and an own-package AIDL would write
     *   the wrong interface token (the system Stub enforces
     *   "android.hardware.input.IInputManager"). Reflection on the
     *   framework's IInputManager$Stub is a hidden-API call. So the call
     *   is a raw IBinder.transact with a hand-built Parcel — every API
     *   used is public except one reflection call.
     * - The binder comes from android.os.ServiceManager.getService("input")
     *   via reflection — the same call Shizuku's own binder acquisition
     *   relies on (greylisted, works in practice). Fails closed: a
     *   blocked reflection returns false and backend 2 still runs.
     * - Transaction code for injectInputEvent (FIRST_CALL_TRANSACTION +
     *   0-based method index in IInputManager.aidl): API 34 -> 10,
     *   API 35/36 -> 11 (verified from the AOSP aidl files). The device
     *   is API 36, so 11; unknown future levels default to 11 and fail
     *   closed (wrong code -> the service rejects the transact).
     * - Parcel format (verified by compiling a test AIDL with the local
     *   aidl tool, build-tools 34.0.0, and reading the generated Proxy):
     *   writeInterfaceToken("android.hardware.input.IInputManager"),
     *   writeInt(1) (non-null typed object), event.writeToParcel
     *   (writes PARCEL_TOKEN_MOTION_EVENT first — MotionEvent.java:4253),
     *   writeInt(mode); reply: readException, readInt != 0.
     * - Mode is WAIT_FOR_RESULT (1): the boolean means the event was
     *   delivered to the focused window with a handled result — a real
     *   delivery signal, the honest analog of dispatchGesture's boolean,
     *   and it does not serialize the swipe to the game's frame clock
     *   the way WAIT_FOR_FINISH (2) can. The `input` command's mode is
     *   UNVERIFIED (its source fetch failed); WAIT_FOR_FINISH stays a
     *   one-constant tuning item.
     * - The UID acceptance itself is PROVEN: the `input` command runs as
     *   the same shell uid 2000 and its taps/swipes reach the foreground
     *   app (Phase 0). What is UNVERIFIED is only our hand-built Parcel
     *   and this HyperOS inputflinger accepting a transact from this
     *   process — Ed's phone proves it.
     */
    private fun injectMotion(
        argv: Array<String>,
        stdout: Array<String>?,
        stderr: Array<String>?
    ): Int {
        return try {
            val gesture = parseInjectArgv(argv)
            if (gesture == null) {
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = "bad inject argv"
                return EXIT_SERVICE_FAILURE
            }
            val ok = injectGesture(gesture)
            if (stdout != null && stdout.isNotEmpty()) stdout[0] = if (ok) "1" else "0"
            if (ok) 0 else 1
        } catch (e: Throwable) {
            try {
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = e.toString()
            } catch (_: Throwable) {
            }
            EXIT_SERVICE_FAILURE
        }
    }

    private data class InjectGesture(
        val kind: String,
        val x0: Int,
        val y0: Int,
        val x1: Int,
        val y1: Int,
        val durationMs: Long
    )

    private fun parseInjectArgv(argv: Array<String>): InjectGesture? {
        return try {
            if (argv.size < 2) return null
            when (argv[1]) {
                "tap" -> {
                    if (argv.size != 4) return null
                    val x = argv[2].toIntOrNull() ?: return null
                    val y = argv[3].toIntOrNull() ?: return null
                    InjectGesture("tap", x, y, x, y, 0L)
                }
                "swipe" -> {
                    if (argv.size != 7) return null
                    val x0 = argv[2].toIntOrNull() ?: return null
                    val y0 = argv[3].toIntOrNull() ?: return null
                    val x1 = argv[4].toIntOrNull() ?: return null
                    val y1 = argv[5].toIntOrNull() ?: return null
                    val durationMs = argv[6].toLongOrNull() ?: return null
                    InjectGesture("swipe", x0, y0, x1, y1, durationMs)
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun injectGesture(gesture: InjectGesture): Boolean {
        val downTime = android.os.SystemClock.uptimeMillis()
        val events = ArrayList<MotionEvent>()
        try {
            if (gesture.kind == "tap") {
                events += newTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, gesture.x0, gesture.y0)
                events += newTouchEvent(downTime, downTime + TAP_UP_DELAY_MS, MotionEvent.ACTION_UP, gesture.x0, gesture.y0)
            } else {
                val stepMs = (gesture.durationMs / SWIPE_STEPS).coerceAtLeast(1L)
                events += newTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, gesture.x0, gesture.y0)
                for (i in 1 until SWIPE_STEPS) {
                    val f = i.toFloat() / SWIPE_STEPS
                    val x = (gesture.x0 + (gesture.x1 - gesture.x0) * f).roundToInt()
                    val y = (gesture.y0 + (gesture.y1 - gesture.y0) * f).roundToInt()
                    events += newTouchEvent(downTime, downTime + i * stepMs, MotionEvent.ACTION_MOVE, x, y)
                }
                events += newTouchEvent(downTime, downTime + gesture.durationMs, MotionEvent.ACTION_UP, gesture.x1, gesture.y1)
            }
            var ok = true
            for (event in events) {
                if (!injectInputEvent(event)) ok = false
            }
            return ok
        } finally {
            for (event in events) {
                try { event.recycle() } catch (_: Throwable) {}
            }
        }
    }

    private fun newTouchEvent(downTime: Long, eventTime: Long, action: Int, x: Int, y: Int): MotionEvent {
        val event = MotionEvent.obtain(downTime, eventTime, action, x.toFloat(), y.toFloat(), 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        // No setDisplayId call: MotionEvent.obtain already initialises the
        // event with Display.DEFAULT_DISPLAY (AOSP MotionEvent.java: the
        // 6-arg obtain at line 2303 delegates through the 12-arg overload,
        // which passes DEFAULT_DISPLAY to nativeInitialize), so setting it
        // to 0 afterwards would be a no-op. setDisplayId itself is
        // @hide/@TestApi and absent from the API 34 stubs — it does not
        // resolve at compile time (CI run 46193748872). Do not re-add it;
        // reflection would only reach a hidden API to set a value that is
        // already correct.
        return event
    }

    private fun injectInputEvent(event: MotionEvent): Boolean {
        val binder = inputBinder() ?: return false
        val data = android.os.Parcel.obtain()
        val reply = android.os.Parcel.obtain()
        return try {
            data.writeInterfaceToken(INPUT_MANAGER_DESCRIPTOR)
            data.writeInt(1)
            event.writeToParcel(data, 0)
            data.writeInt(INJECT_MODE_WAIT_FOR_RESULT)
            binder.transact(injectTransactionCode(), data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            try { reply.recycle() } catch (_: Throwable) {}
            try { data.recycle() } catch (_: Throwable) {}
        }
    }

    @Volatile private var cachedInputBinder: android.os.IBinder? = null

    private fun inputBinder(): android.os.IBinder? {
        cachedInputBinder?.let { return it }
        return try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, INPUT_SERVICE_NAME) as? android.os.IBinder
            cachedInputBinder = binder
            binder
        } catch (_: Throwable) {
            null
        }
    }

    private fun injectTransactionCode(): Int {
        return when (Build.VERSION.SDK_INT) {
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> 10
            Build.VERSION_CODES.VANILLA_ICE_CREAM, Build.VERSION_CODES.BAKLAVA -> 11
            else -> 11
        }
    }

    private fun copyCapped(input: java.io.InputStream, out: ByteArrayOutputStream) {
        try {
            val buf = ByteArray(8192)
            var remaining = MAX_OUTPUT_BYTES
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read < 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        } catch (_: Throwable) {
        } finally {
            try {
                input.close()
            } catch (_: Throwable) {
            }
        }
    }
}
