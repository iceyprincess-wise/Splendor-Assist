package com.assistant

import java.util.concurrent.atomic.AtomicBoolean

/**
 * G1 — getevent reader for PhysicalTouchState. Works through the EXISTING
 * one-shot ShizukuShellExecutor.runCommand() contract (no new AIDL, no
 * streaming): each iteration runs ONE blocking poll that returns on the
 * next touch event or after 5 s idle, so one binder call per event.
 *   timeout 5 getevent -lt -c 1 <device>
 * Device discovery (no hardcoded /dev/input/eventN — the node differs
 * per device): `getevent -p` once at start; first device whose block
 * lists ABS_MT_POSITION_X (touchscreen) wins. If discovery fails, the
 * poller never starts and the state stays UNKNOWN (fail-closed).
 * `timeout` is toybox on Android — UNVERIFIED on Ed's phone; if the
 * command errors, the poller backs off, logs, and reports UNKNOWN.
 * Cost: one fork + one binder call per touch event (the `input` backend
 * already costs 114–281 ms/call on this phone, so this is the same
 * order — but it runs on a daemon thread, never on the dispatch path).
 * Started from ShizukuShellExecutor.onServiceConnected (shell bound),
 * stopped on disconnect / binder-dead (see G1d). Never on the main thread.
 */
object PhysicalTouchGeteventPoller {

    private val running = AtomicBoolean(false)
    private val threadStarted = AtomicBoolean(false)
    @Volatile private var device: String? = null
    @Volatile private var consecutiveFailures = 0

    fun ensureRunning() {
        if (!ShizukuShellExecutor.isShellServiceBound()) return
        if (!threadStarted.compareAndSet(false, true)) return
        running.set(true)
        Thread({
            try { runLoop() } catch (_: Throwable) {
            } finally {
                threadStarted.set(false)
                running.set(false)
                PhysicalTouchState.setGeteventAlive(false)
            }
        }, "PhysicalTouch-getevent").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        PhysicalTouchState.setGeteventAlive(false)
    }

    fun isRunning(): Boolean = running.get()

    private val TOUCH_NAME_TOKENS = arrayOf(
        "touch", "fts", "focaltech", "synaptics", "goodix", "atmel",
        "elan", "ilitek", "novatek", "chipone", "touchscreen"
    )

    private fun discoverDevice(): String? {
        // EXEC-0 FIX (piece #159): discovery ran once, found nothing on the
        // Redmi 15C, and never retried — the poller was dead for the whole
        // session and physical touch stayed UNKNOWN on all 1,892 traces.
        // Retry boundedly (3 attempts, 2 s apart) and log the discovered
        // device list on failure, so the next failure is diagnosable.
        var lastStdout = ""
        for (attempt in 0 until 3) {
            try {
                val r = ShizukuShellExecutor.runCommand(arrayOf("getevent", "-p"), 5_000L)
                if (r.ok) {
                    lastStdout = r.stdout
                    val found = parseTouchDevice(r.stdout)
                    if (found != null) return found
                }
            } catch (_: Throwable) { }
            if (attempt < 2) {
                try { Thread.sleep(2_000L) } catch (_: InterruptedException) { return null }
            }
        }
        try {
            val summary = lastStdout.lines()
                .filter { it.trim().startsWith("add device") || it.trim().startsWith("name:") }
                .joinToString(" | ") { it.trim() }.take(500)
            com.assistant.diagnostic.RuntimeLogger.log("GETEVENT discovery failed after 3 attempts; devices=[$summary]; physical touch UNKNOWN", "SMART_ASSIST")
        } catch (_: Throwable) { }
        return null
    }

    // Parse one `getevent -p` dump. First device whose block lists a
    // touchscreen absolute axis (POSITION_X, TRACKING_ID or SLOT — some
    // dumps omit POSITION_X); fallback: first device whose name matches
    // a known touch-controller token. Pure string parsing — no I/O.
    // Public-method names are unchanged (ensureRunning/stop/isRunning);
    // the room piece (#161) calls them by their current names.
    private fun parseTouchDevice(stdout: String): String? {
        val order = mutableListOf<String>()
        val names = mutableMapOf<String, String>()
        val axes = mutableSetOf<String>()
        var current: String? = null
        for (line in stdout.lines()) {
            val t = line.trim()
            if (t.startsWith("add device")) {
                current = t.substringAfter(":").trim().split(" ").lastOrNull()
                if (current != null && !order.contains(current)) order.add(current)
            } else if (current != null) {
                if (t.startsWith("name:")) {
                    names[current] = t.substringAfter(":").trim().trim('"')
                } else if (t.contains("ABS_MT_POSITION_X") || t.contains("ABS_MT_TRACKING_ID") ||
                    t.contains("ABS_MT_SLOT")
                ) {
                    axes.add(current)
                }
            }
        }
        order.firstOrNull { axes.contains(it) }?.let { return it }
        order.firstOrNull { p ->
            val n = names[p]?.lowercase(java.util.Locale.ROOT) ?: ""
            TOUCH_NAME_TOKENS.any { n.contains(it) }
        }?.let { return it }
        return null
    }

    private fun runLoop() {
        device = discoverDevice()
        if (device == null) {
            try { com.assistant.diagnostic.RuntimeLogger.log("GETEVENT no touchscreen device found via getevent -p; physical touch UNKNOWN", "SMART_ASSIST") } catch (_: Throwable) {}
            return
        }
        PhysicalTouchState.setGeteventAlive(true)
        while (running.get() && ShizukuShellExecutor.isShellServiceBound()) {
            try {
                // Blocks until one touch event or 5 s idle. -c 1 makes the
                // process exit after the first event, so runCommand returns.
                val r = ShizukuShellExecutor.runCommand(
                    arrayOf("timeout", "5", "getevent", "-lt", "-c", "1", device!!), 6_000L
                )
                if (!r.ok) {
                    // timeout(124) on idle expiry is EXPECTED, not failure:
                    // `timeout` exits 124 when it kills getevent. Anything
                    // else is a real failure.
                    if (r.exitCode == 124) { consecutiveFailures = 0; continue }
                    consecutiveFailures++
                    if (consecutiveFailures >= 3) {
                        try { com.assistant.diagnostic.RuntimeLogger.log("GETEVENT poll failed x3 exit=${r.exitCode} err=${r.error}; physical touch UNKNOWN", "SMART_ASSIST") } catch (_: Throwable) {}
                        return
                    }
                    try { Thread.sleep(200L) } catch (_: InterruptedException) { return }
                    continue
                }
                consecutiveFailures = 0
                PhysicalTouchState.setGeteventAlive(true)
                for (line in r.stdout.lines()) {
                    if (line.contains("BTN_TOUCH")) {
                        if (line.contains(" DOWN")) PhysicalTouchState.onGeteventDown()
                        else if (line.contains(" UP")) PhysicalTouchState.onGeteventUp()
                    } else if (line.contains("ABS_MT_TRACKING_ID") && line.contains("ffffffff")) {
                        // Last finger lifted (tracking id released) — UP even
                        // if the BTN_TOUCH line was missed.
                        PhysicalTouchState.onGeteventUp()
                    }
                }
            } catch (_: InterruptedException) { return }
            catch (_: Throwable) {
                consecutiveFailures++
                if (consecutiveFailures >= 3) return
            }
        }
        PhysicalTouchState.setGeteventAlive(false)
    }
}
