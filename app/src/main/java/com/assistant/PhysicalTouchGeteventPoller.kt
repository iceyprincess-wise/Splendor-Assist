package com.assistant

import com.assistant.vision.CameraProfile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * G1 — getevent / in-process evdev reader for PhysicalTouchState.
 *
 * Works through the existing one-shot ShizukuShellExecutor.runCommand() contract
 * (no new AIDL, no new process forks):
 *  - Discovers the touchscreen node AND its hardware ABS_MT_POSITION_X/Y min/max
 *    bounds from a single `getevent -p` call at start.
 *  - Streams live multi-touch DOWN/UP, slot-count transitions, and throttled drag
 *    coordinates via `ShellUserService`'s persistent in-process evdev watcher
 *    (`__touch_watch__`), mapping raw panel coordinates through [CameraProfile.displayRotation]
 *    into normalized screen coordinates for [PhysicalTouchState].
 *  - Falls back cleanly to `timeout 1 getevent -lt -c 32` when evdev watch is unavailable.
 */
object PhysicalTouchGeteventPoller {

    private val running = AtomicBoolean(false)
    private val threadStarted = AtomicBoolean(false)
    @Volatile private var device: String? = null
    @Volatile private var axisBounds: TouchAxisBounds? = null
    @Volatile private var consecutiveFailures = 0
    @Volatile private var firstRawLogged = false

    /** Hardware touchscreen ABS_MT_POSITION_X/Y bounds parsed from `getevent -p`. */
    data class TouchAxisBounds(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    ) {
        val valid: Boolean get() = maxX > minX && maxY > minY
    }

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

    /** Toybox `getevent -p` ABS hex codes for a touchscreen (0003 = EV_ABS). */
    private val TOUCH_AXIS_HEX_CODES = setOf("002f", "0035", "0036", "0039")

    private val MIN_MAX_REGEX = Regex("""min\s+(-?\d+)\s*,\s*max\s+(-?\d+)""")

    private fun discoverDeviceAndBounds(): Pair<String, TouchAxisBounds?>? {
        var lastStdout = ""
        for (attempt in 0 until 3) {
            try {
                val r = ShizukuShellExecutor.runCommand(arrayOf("getevent", "-p"), 5_000L)
                if (r.ok) {
                    lastStdout = r.stdout
                    val found = parseTouchDevice(r.stdout)
                    if (found != null) {
                        val bounds = parseTouchAxes(r.stdout, found)
                        return found to bounds
                    }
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

    fun parseTouchDevice(stdout: String): String? {
        val order = mutableListOf<String>()
        val names = mutableMapOf<String, String>()
        val axes = mutableSetOf<String>()
        var current: String? = null
        var inAbsSection = false
        for (line in stdout.lines()) {
            val t = line.trim()
            if (t.startsWith("add device")) {
                current = t.substringAfter(":").trim().split(" ").lastOrNull()
                if (current != null && !order.contains(current)) order.add(current)
                inAbsSection = false
            } else if (current != null) {
                if (t.startsWith("name:")) {
                    names[current] = t.substringAfter(":").trim().trim('"')
                } else if (t.contains("ABS_MT_POSITION_X") || t.contains("ABS_MT_TRACKING_ID") ||
                    t.contains("ABS_MT_SLOT")
                ) {
                    axes.add(current)
                } else {
                    val section = Regex("^([A-Z]+) \\([0-9a-fA-F]{4}\\):").find(t)
                    if (section != null) {
                        inAbsSection = section.groupValues[1] == "ABS"
                        if (inAbsSection && hasTouchAxisHexCode(t)) axes.add(current)
                    } else if (inAbsSection && hasTouchAxisHexCode(t)) {
                        axes.add(current)
                    }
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

    /**
     * Parse hardware min/max bounds for `ABS_MT_POSITION_X` (0035) and
     * `ABS_MT_POSITION_Y` (0036) from `getevent -p` output for [devicePath].
     * Pure string parsing (testable on JVM).
     */
    fun parseTouchAxes(stdout: String, devicePath: String): TouchAxisBounds? {
        var inDevice = false
        var inAbsSection = false
        var minX = 0; var maxX = 0; var hasX = false
        var minY = 0; var maxY = 0; var hasY = false

        for (rawLine in stdout.lines()) {
            val t = rawLine.trim()
            if (t.startsWith("add device")) {
                val dev = t.substringAfter(":").trim().split(" ").lastOrNull()
                inDevice = (dev == devicePath)
                inAbsSection = false
                continue
            }
            if (!inDevice) continue
            val section = Regex("^([A-Z]+) \\([0-9a-fA-F]{4}\\):").find(t)
            if (section != null) {
                inAbsSection = section.groupValues[1] == "ABS"
            }
            if (!inAbsSection && !t.contains("ABS_MT_POSITION_")) continue
            val isXLine = t.contains("ABS_MT_POSITION_X") || Regex("""\b0035\b""").containsMatchIn(t)
            val isYLine = t.contains("ABS_MT_POSITION_Y") || Regex("""\b0036\b""").containsMatchIn(t)
            if (isXLine) {
                MIN_MAX_REGEX.find(t)?.let { m ->
                    minX = m.groupValues[1].toIntOrNull() ?: 0
                    maxX = m.groupValues[2].toIntOrNull() ?: 0
                    hasX = maxX > minX
                }
            } else if (isYLine) {
                MIN_MAX_REGEX.find(t)?.let { m ->
                    minY = m.groupValues[1].toIntOrNull() ?: 0
                    maxY = m.groupValues[2].toIntOrNull() ?: 0
                    hasY = maxY > minY
                }
            }
        }
        return if (hasX && hasY) TouchAxisBounds(minX, maxX, minY, maxY) else null
    }

    /**
     * Map raw evdev panel coordinates to live screen-normalized `[0..1] x [0..1]`
     * coordinates accounting for Android `Surface.ROTATION_*` (0/1/2/3).
     * Pure math, directly JVM-testable.
     */
    fun mapRawToNormalized(
        rawX: Int,
        rawY: Int,
        bounds: TouchAxisBounds,
        displayRotation: Int = CameraProfile.displayRotation,
        captureWidth: Int = CameraProfile.captureWidth,
        captureHeight: Int = CameraProfile.captureHeight
    ): Pair<Float, Float> {
        val spanX = (bounds.maxX - bounds.minX).coerceAtLeast(1).toFloat()
        val spanY = (bounds.maxY - bounds.minY).coerceAtLeast(1).toFloat()
        val u = ((rawX - bounds.minX).toFloat() / spanX).coerceIn(0f, 1f)
        val v = ((rawY - bounds.minY).toFloat() / spanY).coerceIn(0f, 1f)

        val panelPortrait = spanY >= spanX
        val rot = displayRotation and 3
        // If displayRotation wasn't observed yet (0) while capture is clearly landscape on a portrait phone,
        // default to standard ROTATION_90 (phone turned 90 deg CCW for landscape gaming).
        val effectiveRot = if (panelPortrait && rot == 0 && captureWidth > captureHeight && captureWidth > 0) 1 else rot

        return if (panelPortrait) {
            when (effectiveRot) {
                1 -> v to (1f - u)           // ROTATION_90 (standard landscape, top of phone left)
                2 -> (1f - u) to (1f - v)    // ROTATION_180 (upside-down portrait)
                3 -> (1f - v) to u           // ROTATION_270 (reverse landscape, top of phone right)
                else -> u to v               // ROTATION_0 (natural portrait)
            }
        } else {
            when (effectiveRot) {
                1 -> (1f - v) to u
                2 -> (1f - u) to (1f - v)
                3 -> v to (1f - u)
                else -> u to v
            }
        }
    }

    private fun hasTouchAxisHexCode(line: String): Boolean {
        val tokens = line.split(Regex("[^0-9a-fA-F]+")).filter { it.isNotEmpty() }
        return tokens.any { it.lowercase(java.util.Locale.ROOT) in TOUCH_AXIS_HEX_CODES }
    }

    /** One parsed touch transition from a single `getevent -lt` line. */
    enum class PollTouch { DOWN, UP }

    fun parsePollLine(line: String): PollTouch? {
        if (line.contains("BTN_TOUCH")) {
            if (line.contains(" DOWN") || line.contains(" 00000001")) return PollTouch.DOWN
            if (line.contains(" UP") || line.contains(" 00000000")) return PollTouch.UP
            return null
        }
        if (line.contains("ABS_MT_TRACKING_ID")) {
            val value = line.trim().split(Regex("\\s+")).lastOrNull()
                ?.lowercase(java.util.Locale.ROOT) ?: return null
            if (value == "ffffffff" || value == "-1") return PollTouch.UP
            if (value.matches(Regex("[0-9a-f]+"))) return PollTouch.DOWN
            return null
        }
        if (line.contains("ABS_MT_POSITION_X")) return PollTouch.DOWN
        return null
    }

    /** Parsed reply from `ShellUserService`'s `__touch_watch__` handler. */
    internal data class WatchReply(
        val seq: Long,
        val state: String,
        val downCount: Long,
        val upCount: Long,
        val activeCount: Int = 0,
        val slotsRaw: String = "-",
        val lastEventRaw: String = "-"
    )

    internal fun parseWatchReply(stdout: String): WatchReply? {
        val parts = stdout.trim().split(Regex("\\s+"))
        if (parts.size < 4) return null
        val seq = parts[0].toLongOrNull() ?: return null
        val state = parts[1]
        if (state != "DOWN" && state != "UP" && state != "UNKNOWN") return null
        val downCount = parts[2].toLongOrNull() ?: return null
        val upCount = parts[3].toLongOrNull() ?: return null
        val activeCount = if (parts.size >= 5) parts[4].toIntOrNull() ?: 0 else 0
        val slotsRaw = if (parts.size >= 6) parts[5] else "-"
        val lastEventRaw = if (parts.size >= 7) parts[6] else "-"
        return WatchReply(seq, state, downCount, upCount, activeCount, slotsRaw, lastEventRaw)
    }

    // Pre-allocated scratch buffers on the single poller thread (zero hot-path allocations).
    private val scratchNormX = FloatArray(ShellUserService.MAX_MT_SLOTS)
    private val scratchNormY = FloatArray(ShellUserService.MAX_MT_SLOTS)

    /**
     * Apply one `__touch_watch__` reply into [PhysicalTouchState], including instant
     * multi-touch hardware slot/joystick classification when axis bounds are known.
     */
    internal fun applyWatchReply(
        reply: WatchReply,
        prevDownCount: Long,
        prevUpCount: Long,
        now: Long = System.currentTimeMillis(),
        bounds: TouchAxisBounds? = axisBounds,
        displayRotation: Int = CameraProfile.displayRotation,
        captureWidth: Int = CameraProfile.captureWidth,
        captureHeight: Int = CameraProfile.captureHeight
    ) {
        if (prevDownCount < 0L) {
            if (reply.state == "DOWN") PhysicalTouchState.onGeteventDown(now)
        } else {
            val newDowns = reply.downCount > prevDownCount
            val newUps = reply.upCount > prevUpCount
            when (reply.state) {
                "DOWN" -> PhysicalTouchState.onGeteventDown(now)
                "UP" -> if (newUps) {
                    if (newDowns) PhysicalTouchState.onGeteventDown(now)
                    PhysicalTouchState.onGeteventUp(now)
                }
            }
        }

        if (bounds != null && bounds.valid) {
            var pointCount = 0
            if (reply.state == "DOWN" && reply.slotsRaw.isNotEmpty() && reply.slotsRaw != "-") {
                var start = 0
                val s = reply.slotsRaw
                val len = s.length
                while (start < len && pointCount < ShellUserService.MAX_MT_SLOTS) {
                    val semi = s.indexOf(';', start).let { if (it < 0) len else it }
                    val comma = s.indexOf(',', start)
                    if (comma in (start + 1) until semi) {
                        val rx = parseIntSlice(s, start, comma)
                        val ry = parseIntSlice(s, comma + 1, semi)
                        if (rx != Int.MIN_VALUE && ry != Int.MIN_VALUE) {
                            val mapped = mapRawToNormalized(rx, ry, bounds, displayRotation, captureWidth, captureHeight)
                            scratchNormX[pointCount] = mapped.first
                            scratchNormY[pointCount] = mapped.second
                            pointCount++
                        }
                    }
                    start = semi + 1
                }
            }
            var hasLast = false
            var lastNx = 0f
            var lastNy = 0f
            if (reply.lastEventRaw.isNotEmpty() && reply.lastEventRaw != "-") {
                val comma = reply.lastEventRaw.indexOf(',')
                if (comma in 1 until reply.lastEventRaw.length - 1) {
                    val rx = parseIntSlice(reply.lastEventRaw, 0, comma)
                    val ry = parseIntSlice(reply.lastEventRaw, comma + 1, reply.lastEventRaw.length)
                    if (rx != Int.MIN_VALUE && ry != Int.MIN_VALUE) {
                        val mapped = mapRawToNormalized(rx, ry, bounds, displayRotation, captureWidth, captureHeight)
                        lastNx = mapped.first
                        lastNy = mapped.second
                        hasLast = true
                    }
                }
            }
            PhysicalTouchState.onHardwareTouchSnapshot(
                normXs = scratchNormX,
                normYs = scratchNormY,
                count = pointCount,
                hasLastEvent = hasLast,
                lastNx = lastNx,
                lastNy = lastNy,
                isDown = reply.state == "DOWN",
                now = now
            )
        }
    }

    private fun parseIntSlice(s: String, start: Int, end: Int): Int {
        if (start >= end) return Int.MIN_VALUE
        var idx = start
        var neg = false
        if (s[idx] == '-') {
            neg = true
            idx++
            if (idx >= end) return Int.MIN_VALUE
        }
        var acc = 0
        while (idx < end) {
            val ch = s[idx]
            if (ch !in '0'..'9') return Int.MIN_VALUE
            acc = acc * 10 + (ch - '0')
            idx++
        }
        return if (neg) -acc else acc
    }

    private fun runLoop() {
        val discovered = discoverDeviceAndBounds()
        if (discovered == null) {
            try { com.assistant.diagnostic.RuntimeLogger.log("GETEVENT no touchscreen device found via getevent -p; physical touch UNKNOWN", "SMART_ASSIST") } catch (_: Throwable) {}
            return
        }
        device = discovered.first
        axisBounds = discovered.second
        try {
            val b = axisBounds
            val axisInfo = if (b != null) "axes=${b.minX}..${b.maxX}x${b.minY}..${b.maxY}" else "axes=unknown"
            com.assistant.diagnostic.RuntimeLogger.log("GETEVENT device=$device $axisInfo poller started", "SMART_ASSIST")
        } catch (_: Throwable) {}
        PhysicalTouchState.setGeteventAlive(true)
        var useEvdevWatch = true
        var evdevFallbackLogged = false
        var lastSeq = -1L
        var lastDownCount = -1L
        var lastUpCount = -1L
        consecutiveFailures = 0
        while (running.get() && ShizukuShellExecutor.isShellServiceBound()) {
            try {
                if (useEvdevWatch) {
                    val r = ShizukuShellExecutor.runCommand(
                        arrayOf(ShellUserService.TOUCH_WATCH_ARGV0, device!!, lastSeq.toString(), "5000"),
                        6_000L
                    )
                    val reply = if (r.ok) parseWatchReply(r.stdout) else null
                    if (reply != null) {
                        consecutiveFailures = 0
                        PhysicalTouchState.setGeteventAlive(true)
                        if (!firstRawLogged) {
                            firstRawLogged = true
                            try {
                                com.assistant.diagnostic.RuntimeLogger.log(
                                    "GETEVENT first-raw device=$device mode=evdev-watch line=[${r.stdout.trim()}]",
                                    "SMART_ASSIST"
                                )
                            } catch (_: Throwable) { }
                        }
                        applyWatchReply(reply, lastDownCount, lastUpCount)
                        lastSeq = reply.seq
                        lastDownCount = reply.downCount
                        lastUpCount = reply.upCount
                        continue
                    }
                    if (!running.get() || !ShizukuShellExecutor.isShellServiceBound()) break
                    if (!evdevFallbackLogged) {
                        evdevFallbackLogged = true
                        try {
                            com.assistant.diagnostic.RuntimeLogger.log(
                                "GETEVENT evdev-watch unavailable exit=${r.exitCode} err=${r.error ?: r.stderr.trim()}; falling back to getevent subprocess",
                                "SMART_ASSIST"
                            )
                        } catch (_: Throwable) { }
                    }
                    useEvdevWatch = false
                    continue
                }

                val r = ShizukuShellExecutor.runCommand(
                    arrayOf("timeout", "1", "getevent", "-lt", "-c", "32", device!!), 2_000L
                )
                val timedOutIdle = !r.ok && r.exitCode == 124
                if (!r.ok && !timedOutIdle) {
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
                if (r.stdout.isBlank()) continue
                if (!firstRawLogged) {
                    firstRawLogged = true
                    try {
                        val first = r.stdout.lines().firstOrNull { it.isNotBlank() } ?: ""
                        com.assistant.diagnostic.RuntimeLogger.log("GETEVENT first-raw device=$device line=[$first]", "SMART_ASSIST")
                    } catch (_: Throwable) { }
                }
                var fallbackFingers = 0
                for (line in r.stdout.lines()) {
                    if (line.contains("BTN_TOUCH")) {
                        if (line.contains(" DOWN") || line.contains(" 00000001")) {
                            fallbackFingers = maxOf(1, fallbackFingers)
                            PhysicalTouchState.onGeteventDown()
                        } else if (line.contains(" UP") || line.contains(" 00000000")) {
                            fallbackFingers = 0
                            PhysicalTouchState.onGeteventUp()
                        }
                    } else if (line.contains("ABS_MT_TRACKING_ID")) {
                        when (parsePollLine(line)) {
                            PollTouch.DOWN -> {
                                fallbackFingers++
                                PhysicalTouchState.onGeteventDown()
                            }
                            PollTouch.UP -> {
                                fallbackFingers = (fallbackFingers - 1).coerceAtLeast(0)
                                if (fallbackFingers == 0) PhysicalTouchState.onGeteventUp()
                            }
                            null -> { }
                        }
                    } else if (line.contains("ABS_MT_POSITION_X")) {
                        if (fallbackFingers == 0) fallbackFingers = 1
                        PhysicalTouchState.onGeteventDown()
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
