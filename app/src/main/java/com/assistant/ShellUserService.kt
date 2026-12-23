package com.assistant

import android.os.Build
import android.os.Process
import android.view.InputDevice
import android.view.MotionEvent
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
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
        // Touch-gate permanent fix — in-process evdev touch watcher (see watchTouch).
        internal const val TOUCH_WATCH_ARGV0 = "__touch_watch__"
        internal const val EV_SYN = 0x00
        internal const val EV_KEY = 0x01
        internal const val EV_ABS = 0x03
        internal const val SYN_REPORT = 0x00
        internal const val SYN_DROPPED = 0x03
        internal const val BTN_TOUCH = 0x14a
        internal const val ABS_MT_SLOT = 0x2f
        internal const val ABS_MT_POSITION_X = 0x35
        internal const val ABS_MT_POSITION_Y = 0x36
        internal const val ABS_MT_TRACKING_ID = 0x39
        private const val DOWN_HEARTBEAT_MS = 2_000L
        private const val MOVE_NOTIFY_MIN_MS = 25L
        private const val MOVE_NOTIFY_DELTA_RAW = 18
        internal const val MAX_MT_SLOTS = 10
        private const val INPUT_SERVICE_NAME = "input"
        private const val INPUT_MANAGER_DESCRIPTOR = "android.hardware.input.IInputManager"
        // android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT.
        // Literal, not the constant: the field is hidden API.
        private const val INJECT_MODE_WAIT_FOR_RESULT = 1
        private const val TAP_UP_DELAY_MS = 10L
        private const val SWIPE_STEPS = 8
    }

    /**
     * Pure multi-touch evdev packet tracker (testable on the JVM, zero hot-path
     * allocations). Tracks active MT slots, per-slot hardware (x, y) coordinates,
     * and BTN_TOUCH, committing state only on SYN_REPORT so:
     *  - a second finger lifting never reports global UP while the first finger stays down;
     *  - a second finger tapping Pass/Shoot/Through/Dash while the left thumb holds the
     *    joystick changes [activeCount] immediately instead of being hidden inside DOWN;
     *  - live joystick drag coordinates reach the app in <25 ms without pixel guessing.
     */
    internal class EvdevTouchTracker {
        private var currentSlot = 0
        private val slotActive = BooleanArray(MAX_MT_SLOTS)
        private val slotHasCoord = BooleanArray(MAX_MT_SLOTS)
        private val slotX = IntArray(MAX_MT_SLOTS)
        private val slotY = IntArray(MAX_MT_SLOTS)
        private var activeCount = 0
        private var btnTouchDown = false
        private var sawTrackingId = false
        private var sawBtnTouch = false
        private var sawPosInFrame = false
        private var reportedDown: Boolean? = null
        private var lastEventX = 0
        private var lastEventY = 0
        private var hasLastEventCoord = false

        private fun recountActive(): Int {
            var c = 0
            for (i in 0 until MAX_MT_SLOTS) {
                if (slotActive[i]) c++
            }
            activeCount = c
            return c
        }

        private fun clearAllSlots() {
            for (i in 0 until MAX_MT_SLOTS) {
                slotActive[i] = false
            }
            activeCount = 0
        }

        fun onEvent(type: Int, code: Int, value: Int): Boolean? {
            when (type) {
                EV_KEY -> {
                    if (code == BTN_TOUCH) {
                        sawBtnTouch = true
                        if (value != 0) {
                            btnTouchDown = true
                        } else {
                            btnTouchDown = false
                            clearAllSlots()
                        }
                    }
                }
                EV_ABS -> {
                    when (code) {
                        ABS_MT_SLOT -> currentSlot = value.coerceIn(0, MAX_MT_SLOTS - 1)
                        ABS_MT_TRACKING_ID -> {
                            sawTrackingId = true
                            val s = currentSlot
                            if (value == -1) {
                                if (slotHasCoord[s]) {
                                    lastEventX = slotX[s]
                                    lastEventY = slotY[s]
                                    hasLastEventCoord = true
                                }
                                slotActive[s] = false
                                if (recountActive() == 0) btnTouchDown = false
                            } else {
                                slotActive[s] = true
                                recountActive()
                            }
                        }
                        ABS_MT_POSITION_X -> {
                            val s = currentSlot
                            sawPosInFrame = true
                            slotX[s] = value
                            slotHasCoord[s] = true
                            if (!sawTrackingId && !slotActive[s]) {
                                slotActive[s] = true
                                recountActive()
                            }
                            lastEventX = value
                            hasLastEventCoord = true
                        }
                        ABS_MT_POSITION_Y -> {
                            val s = currentSlot
                            sawPosInFrame = true
                            slotY[s] = value
                            slotHasCoord[s] = true
                            if (!sawTrackingId && !slotActive[s]) {
                                slotActive[s] = true
                                recountActive()
                            }
                            lastEventY = value
                            hasLastEventCoord = true
                        }
                    }
                }
                EV_SYN -> {
                    if (code == SYN_DROPPED) {
                        clearAllSlots()
                        btnTouchDown = false
                        sawPosInFrame = false
                        return null
                    }
                    if (code == SYN_REPORT) {
                        if (!sawTrackingId && !sawBtnTouch && !sawPosInFrame) {
                            clearAllSlots()
                        }
                        sawPosInFrame = false
                        val nowDown = btnTouchDown || activeCount > 0
                        reportedDown = nowDown
                        return nowDown
                    }
                }
            }
            return null
        }

        fun isDown(): Boolean = reportedDown == true

        fun activeSlotCount(): Int = activeCount

        fun formatActiveSlots(sb: StringBuilder): String {
            sb.setLength(0)
            var written = 0
            for (i in 0 until MAX_MT_SLOTS) {
                if (slotActive[i] && slotHasCoord[i]) {
                    if (written > 0) sb.append(';')
                    sb.append(slotX[i]).append(',').append(slotY[i])
                    written++
                }
            }
            return if (written == 0) "-" else sb.toString()
        }

        fun formatLastEvent(sb: StringBuilder): String {
            if (!hasLastEventCoord) return "-"
            sb.setLength(0)
            sb.append(lastEventX).append(',').append(lastEventY)
            return sb.toString()
        }

        fun movedBeyond(prevX: IntArray, prevY: IntArray, prevActive: BooleanArray, threshold: Int): Boolean {
            for (i in 0 until MAX_MT_SLOTS) {
                if (slotActive[i] != prevActive[i]) return true
                if (slotActive[i] && slotHasCoord[i]) {
                    val dx = kotlin.math.abs(slotX[i] - prevX[i])
                    val dy = kotlin.math.abs(slotY[i] - prevY[i])
                    if (dx >= threshold || dy >= threshold) return true
                }
            }
            return false
        }

        fun copyNotifiedState(dstX: IntArray, dstY: IntArray, dstActive: BooleanArray) {
            for (i in 0 until MAX_MT_SLOTS) {
                dstActive[i] = slotActive[i]
                dstX[i] = slotX[i]
                dstY[i] = slotY[i]
            }
        }
    }

    private val touchLock = ReentrantLock()
    private val touchCond = touchLock.newCondition()
    private var touchReaderDevice: String? = null
    private var touchReaderRunning = false
    private var touchReaderInitializing = false
    private var touchReaderError: String? = null
    private var touchReaderStream: FileInputStream? = null
    private var touchSeq = 0L
    private var touchState = "UNKNOWN"
    private var touchDownCount = 0L
    private var touchUpCount = 0L
    private var touchActiveCount = 0
    private var touchSlotsPayload = "-"
    private var touchLastEventPayload = "-"
    private var lastTouchNotifyMs = 0L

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
        // Touch-gate permanent fix: reserved argv[0] for continuous in-process
        // kernel evdev touch watching (no subprocess fork, no -c 200 stall).
        if (argv[0] == TOUCH_WATCH_ARGV0) return watchTouch(argv, timeoutMs, stdout, stderr)
        val safeTimeoutMs = timeoutMs.coerceIn(100L, 120_000L)
        var process: java.lang.Process? = null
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
        var ok = true
        if (gesture.kind == "tap") {
            val down = newTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, gesture.x0, gesture.y0)
            try {
                if (!injectInputEvent(down)) ok = false
            } finally {
                try { down.recycle() } catch (_: Throwable) {}
            }
            android.os.SystemClock.sleep(TAP_UP_DELAY_MS)
            val upTime = android.os.SystemClock.uptimeMillis()
            val up = newTouchEvent(downTime, upTime, MotionEvent.ACTION_UP, gesture.x0, gesture.y0)
            try {
                if (!injectInputEvent(up)) ok = false
            } finally {
                try { up.recycle() } catch (_: Throwable) {}
            }
            return ok
        }

        val totalMs = gesture.durationMs.coerceIn(12L, 180L)
        val steps = (totalMs / 6L).toInt().coerceIn(2, SWIPE_STEPS)
        val stepMs = (totalMs / steps).coerceAtLeast(2L)
        val down = newTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, gesture.x0, gesture.y0)
        try {
            if (!injectInputEvent(down)) ok = false
        } finally {
            try { down.recycle() } catch (_: Throwable) {}
        }
        for (i in 1 until steps) {
            android.os.SystemClock.sleep(stepMs)
            val f = i.toFloat() / steps
            val x = (gesture.x0 + (gesture.x1 - gesture.x0) * f).roundToInt()
            val y = (gesture.y0 + (gesture.y1 - gesture.y0) * f).roundToInt()
            val evTime = android.os.SystemClock.uptimeMillis()
            val move = newTouchEvent(downTime, evTime, MotionEvent.ACTION_MOVE, x, y)
            try {
                if (!injectInputEvent(move)) ok = false
            } finally {
                try { move.recycle() } catch (_: Throwable) {}
            }
        }
        val remaining = (downTime + totalMs) - android.os.SystemClock.uptimeMillis()
        if (remaining > 1L) android.os.SystemClock.sleep(remaining.coerceAtMost(stepMs))
        val upTime = android.os.SystemClock.uptimeMillis()
        val up = newTouchEvent(downTime, upTime, MotionEvent.ACTION_UP, gesture.x1, gesture.y1)
        try {
            if (!injectInputEvent(up)) ok = false
        } finally {
            try { up.recycle() } catch (_: Throwable) {}
        }
        return ok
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

    /**
     * Touch-gate permanent fix: persistent in-process Linux evdev touch reader.
     * Reached only via the reserved argv[0] [TOUCH_WATCH_ARGV0] intercepted in
     * [runCommand]; never reaches ProcessBuilder.
     *
     * Protocol: `["__touch_watch__", devicePath, lastSeq, waitMs]`.
     * Opens [devicePath] once in a daemon thread reading raw Linux
     * `struct input_event` records directly from the kernel fd (zero forks,
     * zero respawn gaps, zero stdio buffering, multi-touch slot accurate) and
     * wakes waiting callers immediately (<1 ms) on any DOWN/UP transition or
     * 2 s continuous-hold heartbeat. Passing `lastSeq < 0` performs an
     * immediate initial baseline sync without waiting for [waitMs].
     * Returns exit 0 with stdout `"<seq> <state> <downCount> <upCount>"`, or
     * exit 1 with stderr on reader failure (caller falls back to getevent).
     */
    private fun watchTouch(
        argv: Array<String>,
        timeoutMs: Long,
        stdout: Array<String>?,
        stderr: Array<String>?
    ): Int {
        if (argv.size < 4) {
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = "bad touch_watch argv"
            return EXIT_SERVICE_FAILURE
        }
        val devicePath = argv[1]
        if (!devicePath.startsWith("/dev/input/")) {
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = "invalid evdev path"
            return EXIT_SERVICE_FAILURE
        }
        val lastSeq = argv[2].toLongOrNull() ?: run {
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = "bad lastSeq"
            return EXIT_SERVICE_FAILURE
        }
        val waitMs = (argv[3].toLongOrNull() ?: timeoutMs).coerceIn(50L, 10_000L)
        return try {
            touchLock.lock()
            try {
                ensureTouchReaderLocked(devicePath)
                val initDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L)
                while (touchReaderInitializing) {
                    val remNs = initDeadlineNs - System.nanoTime()
                    if (remNs <= 0L) break
                    touchCond.awaitNanos(remNs)
                }
                if (!touchReaderRunning) {
                    if (stderr != null && stderr.isNotEmpty()) {
                        stderr[0] = touchReaderError ?: "evdev reader failed to start"
                    }
                    return 1
                }
                if (lastSeq >= 0L) {
                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
                    while (touchReaderRunning && touchSeq == lastSeq) {
                        val remNs = deadlineNs - System.nanoTime()
                        if (remNs <= 0L) break
                        touchCond.awaitNanos(remNs)
                    }
                }
                if (!touchReaderRunning) {
                    if (stderr != null && stderr.isNotEmpty()) {
                        stderr[0] = touchReaderError ?: "evdev reader stopped"
                    }
                    return 1
                }
                if (stdout != null && stdout.isNotEmpty()) {
                    stdout[0] = "$touchSeq $touchState $touchDownCount $touchUpCount $touchActiveCount $touchSlotsPayload $touchLastEventPayload"
                }
                0
            } finally {
                touchLock.unlock()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            1
        } catch (e: Throwable) {
            try {
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = e.toString()
            } catch (_: Throwable) {
            }
            EXIT_SERVICE_FAILURE
        }
    }

    private fun ensureTouchReaderLocked(devicePath: String) {
        if (touchReaderDevice == devicePath && (touchReaderRunning || touchReaderInitializing)) {
            return
        }
        try {
            touchReaderStream?.close()
        } catch (_: Throwable) {
        }
        touchReaderStream = null
        touchReaderDevice = devicePath
        touchReaderRunning = false
        touchReaderInitializing = true
        touchReaderError = null
        touchState = "UNKNOWN"
        touchActiveCount = 0
        touchSlotsPayload = "-"
        touchLastEventPayload = "-"
        Thread({
            val is64Bit = Process.is64Bit()
            val eventSize = if (is64Bit) 24 else 16
            val headerOffset = if (is64Bit) 16 else 8
            val buf = ByteArray(eventSize * 64)
            val tracker = EvdevTouchTracker()
            val lastNotifiedX = IntArray(MAX_MT_SLOTS)
            val lastNotifiedY = IntArray(MAX_MT_SLOTS)
            val lastNotifiedActive = BooleanArray(MAX_MT_SLOTS)
            val slotsSb = StringBuilder(64)
            val lastSb = StringBuilder(24)
            var stream: FileInputStream? = null
            try {
                stream = FileInputStream(devicePath)
                touchLock.lock()
                try {
                    if (touchReaderDevice != devicePath) {
                        try { stream.close() } catch (_: Throwable) {}
                        return@Thread
                    }
                    touchReaderStream = stream
                    touchReaderRunning = true
                    touchReaderInitializing = false
                    touchReaderError = null
                    touchCond.signalAll()
                } finally {
                    touchLock.unlock()
                }
                while (true) {
                    val readBytes = stream.read(buf)
                    if (readBytes < 0) {
                        touchLock.lock()
                        try {
                            if (touchReaderDevice == devicePath) {
                                touchReaderError = "evdev EOF"
                            }
                        } finally {
                            touchLock.unlock()
                        }
                        break
                    }
                    var pos = 0
                    while (pos + eventSize <= readBytes) {
                        val base = pos + headerOffset
                        val type = (buf[base].toInt() and 0xFF) or
                            ((buf[base + 1].toInt() and 0xFF) shl 8)
                        val code = (buf[base + 2].toInt() and 0xFF) or
                            ((buf[base + 3].toInt() and 0xFF) shl 8)
                        val value = (buf[base + 4].toInt() and 0xFF) or
                            ((buf[base + 5].toInt() and 0xFF) shl 8) or
                            ((buf[base + 6].toInt() and 0xFF) shl 16) or
                            ((buf[base + 7].toInt() and 0xFF) shl 24)
                        val nowDown = tracker.onEvent(type, code, value)
                        if (nowDown != null) {
                            val nowMs = System.currentTimeMillis()
                            val curActive = tracker.activeSlotCount()
                            touchLock.lock()
                            try {
                                if (touchReaderDevice != devicePath) return@Thread
                                val prevState = touchState
                                val changed = (nowDown && prevState != "DOWN") ||
                                    (!nowDown && prevState == "DOWN")
                                val slotCountChanged = curActive != touchActiveCount
                                val moveReady = nowDown &&
                                    (nowMs - lastTouchNotifyMs >= MOVE_NOTIFY_MIN_MS) &&
                                    tracker.movedBeyond(lastNotifiedX, lastNotifiedY, lastNotifiedActive, MOVE_NOTIFY_DELTA_RAW)
                                val heartbeat = nowDown && (nowMs - lastTouchNotifyMs >= DOWN_HEARTBEAT_MS)
                                if (changed || slotCountChanged || moveReady || heartbeat) {
                                    if (nowDown) {
                                        touchState = "DOWN"
                                        if (changed || heartbeat) touchDownCount++
                                    } else {
                                        touchState = "UP"
                                        touchUpCount++
                                    }
                                    touchActiveCount = curActive
                                    touchSlotsPayload = tracker.formatActiveSlots(slotsSb)
                                    touchLastEventPayload = tracker.formatLastEvent(lastSb)
                                    tracker.copyNotifiedState(lastNotifiedX, lastNotifiedY, lastNotifiedActive)
                                    touchSeq++
                                    lastTouchNotifyMs = nowMs
                                    touchCond.signalAll()
                                }
                            } finally {
                                touchLock.unlock()
                            }
                        }
                        pos += eventSize
                    }
                }
            } catch (e: Throwable) {
                touchLock.lock()
                try {
                    if (touchReaderDevice == devicePath) {
                        touchReaderError = e.toString()
                    }
                } finally {
                    touchLock.unlock()
                }
            } finally {
                try { stream?.close() } catch (_: Throwable) {}
                touchLock.lock()
                try {
                    if (touchReaderDevice == devicePath) {
                        if (touchReaderStream === stream) touchReaderStream = null
                        touchReaderRunning = false
                        touchReaderInitializing = false
                        touchCond.signalAll()
                    }
                } finally {
                    touchLock.unlock()
                }
            }
        }, "ShellTouchEvdevReader").apply { isDaemon = true }.start()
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
