package com.assistant

import java.util.concurrent.atomic.AtomicBoolean

/**
 * G1 — getevent reader for PhysicalTouchState. Works through the EXISTING
 * one-shot ShizukuShellExecutor.runCommand() contract (no new AIDL, no
 * streaming): each iteration runs ONE blocking poll that returns on the
 * next touch events or after 5 s idle, so one binder call per burst.
 *   timeout 5 getevent -lt -c 200 <device>
 * Device discovery (no hardcoded /dev/input/eventN — the node differs
 * per device): `getevent -p` once at start; first device whose block
 * lists a touchscreen absolute axis wins. If discovery fails, the
 * poller never starts and the state stays UNKNOWN (fail-closed).
 * `timeout` is toybox on Android — PROVEN present on Ed's phone by
 * the 2026-12-01 log: the poller ran all session with zero
 * "GETEVENT poll failed x3" lines, so `timeout 5 getevent` executes
 * and returns 124 on idle expiry as designed.
 * Cost: one fork + one binder call per burst (the `input` backend
 * already costs 114–281 ms/call on this phone, so this is the same
 * order — but it runs on a daemon thread, never on the dispatch path).
 * Started from ShizukuShellExecutor.onServiceConnected (shell bound),
 * stopped on disconnect / binder-dead (see G1d). Never on the main thread.
 *
 * ROOT CAUSE (diagnosis from the 2026-12-01 log + code trace — on-device
 * proof of the discovered node and first raw getevent line is UNVERIFIED
 * until the next log, which this file now prints once), v345, 00:34–00:48,
 * 894 physical=UNKNOWN traces, downSrc=none upSrc=none, geteventAlive=true,
 * 0 DOWN / 0 UP ever, ghost storm 00:37:47–49 with 10 real MIUIInput DOWN
 * events the poller never saw) — the poller was blind by construction, two halves:
 *  (1) `-c 1` reads exactly ONE input_event per invocation and the
 *      process then exits. A finger DOWN is a BURST (ABS_MT_SLOT,
 *      ABS_MT_TRACKING_ID, ABS_MT_POSITION_X/Y, BTN_TOUCH, SYN_REPORT),
 *      and BTN_TOUCH is near the END of that burst, not the first
 *      event. The one event `-c 1` grabs is the burst's first event
 *      (SLOT/TRACKING_ID), which the old parser ignored; the rest of
 *      the burst — including BTN_TOUCH — is dropped in the respawn gap,
 *      because evdev only buffers events for a process that has the
 *      device OPEN at the moment the event fires. No reader open =
 *      event lost forever. So BTN_TOUCH DOWN/UP could never match.
 *  (2) DOWN detection depended ENTIRELY on BTN_TOUCH. Many MT
 *      touchscreens never emit BTN_TOUCH at all — only ABS_MT_* — so
 *      even a perfect reader would see no DOWN. The old parser also
 *      ignored ABS_MT_TRACKING_ID with a live id (finger down) and
 *      ABS_MT_POSITION_X (a position report only exists while a
 *      finger is down).
 * FIX (this file only): `-c 200` so one invocation captures whole
 * bursts; [parsePollLine] accepts BTN_TOUCH DOWN/UP (labelled and
 * numeric forms), TRACKING_ID live-id = DOWN / ffffffff = UP, and
 * POSITION_X = DOWN (a later MOVE re-asserts DOWN even if the DOWN
 * burst itself fell in a respawn gap). Discovery now also matches the
 * toybox hex ABS codes (0035 POSITION_X, 0036 POSITION_Y, 0039
 * TRACKING_ID, 002f SLOT), which `getevent -p` prints instead of the
 * symbolic names the old parser looked for — the old parser could
 * only find a touchscreen by name fallback, and could pick a
 * wrong "touch"-named non-touch device (e.g. touchkeys) listed first.
 * The discovered device and the first raw poll line are now logged
 * once, so the next on-device log names the node and the exact
 * getevent format instead of leaving both to guesswork.
 */
object PhysicalTouchGeteventPoller {

    private val running = AtomicBoolean(false)
    private val threadStarted = AtomicBoolean(false)
    @Volatile private var device: String? = null
    @Volatile private var consecutiveFailures = 0
    @Volatile private var firstRawLogged = false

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
    // touchscreen absolute axis wins; fallback: first device whose name
    // matches a known touch-controller token. Pure string parsing — no I/O.
    // Axes are matched BOTH ways because the dump format differs by
    // getevent build: toybox prints hex codes under `ABS (0003):`
    // (002f SLOT, 0035 POSITION_X, 0036 POSITION_Y, 0039 TRACKING_ID)
    // while older toolbox builds print the symbolic names — the old
    // parser only knew the symbolic names, so on toybox it could never
    // match on axes and fell through to the name guess, which can pick
    // a wrong "touch"-named non-touch device (e.g. touchkeys) listed
    // before the real touchscreen. Public (not private) so the harness
    // can call it directly; behaviour for callers is unchanged.
    // Public-method names are unchanged (ensureRunning/stop/isRunning);
    // the room piece (#161) calls them by their current names.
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
                    // Section header lines look like "ABS (0003): ..." /
                    // "KEY (0001): ...". Continuation lines under ABS are
                    // bare hex codes ("0035  : value 0, ...").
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

    /** True when a `getevent -p` line carries a touchscreen ABS hex code. */
    private fun hasTouchAxisHexCode(line: String): Boolean {
        val tokens = line.split(Regex("[^0-9a-fA-F]+")).filter { it.isNotEmpty() }
        return tokens.any { it.lowercase(java.util.Locale.ROOT) in TOUCH_AXIS_HEX_CODES }
    }

    /** One parsed touch transition from a single `getevent -lt` line. */
    enum class PollTouch { DOWN, UP }

    // Parse one `getevent -lt` output line. Public so the harness can
    // call it directly; the poll loop below is its only production caller.
    // Accepted DOWN signals (any one asserts DOWN — onGeteventDown is
    // idempotent, it only refreshes the DOWN timestamp):
    //  - BTN_TOUCH DOWN (labelled form) or BTN_TOUCH 00000001 (numeric);
    //  - ABS_MT_TRACKING_ID with a live id (any hex other than ffffffff):
    //    the first event of a DOWN burst on BTN_TOUCH-less touchscreens;
    //  - ABS_MT_POSITION_X: a position report only exists while a finger
    //    is down, so a later MOVE re-asserts DOWN even if the DOWN burst
    //    itself fell in a respawn gap between poll invocations.
    // Accepted UP signals: BTN_TOUCH UP / 00000000, or TRACKING_ID
    // ffffffff (last finger lifted). SLOT alone proves nothing (it
    // precedes both DOWN and UP bursts) and SYN_REPORT is ignored.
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
        val upCount: Long
    )

    internal fun parseWatchReply(stdout: String): WatchReply? {
        val parts = stdout.trim().split(Regex("\\s+"))
        if (parts.size < 4) return null
        val seq = parts[0].toLongOrNull() ?: return null
        val state = parts[1]
        if (state != "DOWN" && state != "UP" && state != "UNKNOWN") return null
        val downCount = parts[2].toLongOrNull() ?: return null
        val upCount = parts[3].toLongOrNull() ?: return null
        return WatchReply(seq, state, downCount, upCount)
    }

    /**
     * Apply one `__touch_watch__` reply into [PhysicalTouchState].
     * On initial sync (`prevDownCount < 0`), only a currently-held DOWN is
     * recorded — an old pre-connect UP must not fabricate a fresh post-lift
     * authorization window. Thereafter, if both `downCount` and `upCount`
     * advanced before an UP reply (fast tap between polls), emit DOWN then UP
     * so the paired lift is preserved cleanly.
     */
    internal fun applyWatchReply(
        reply: WatchReply,
        prevDownCount: Long,
        prevUpCount: Long,
        now: Long = System.currentTimeMillis()
    ) {
        if (prevDownCount < 0L) {
            if (reply.state == "DOWN") PhysicalTouchState.onGeteventDown(now)
            return
        }
        val newDowns = reply.downCount > prevDownCount
        val newUps = reply.upCount > prevUpCount
        when (reply.state) {
            // Refresh lastDownMs on every DOWN reply (including 5 s idle
            // keepalives while a finger is held motionless) so a genuine
            // continuous hold never decays to UNKNOWN past STALE_DOWN_MS.
            "DOWN" -> PhysicalTouchState.onGeteventDown(now)
            // Gate UP strictly on newUps so idle keepalives while hands-off
            // never re-stamp lastUpMs or re-open the 200..2000 ms post-lift window.
            "UP" -> if (newUps) {
                if (newDowns) PhysicalTouchState.onGeteventDown(now)
                PhysicalTouchState.onGeteventUp(now)
            }
        }
    }

    private fun runLoop() {
        device = discoverDevice()
        if (device == null) {
            try { com.assistant.diagnostic.RuntimeLogger.log("GETEVENT no touchscreen device found via getevent -p; physical touch UNKNOWN", "SMART_ASSIST") } catch (_: Throwable) {}
            return
        }
        try { com.assistant.diagnostic.RuntimeLogger.log("GETEVENT device=$device poller started", "SMART_ASSIST") } catch (_: Throwable) {}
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

                // Fallback path when in-process evdev watch is unavailable:
                // shorter timeout (1 s) and burst (-c 32) so lifts are not
                // stalled for 5 s, and stdout is parsed on BOTH exit 0 and
                // timeout exit 124 (previously exit 124 discarded stdout).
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
                // First-raw-line log (once per run): the next on-device log
                // then shows the exact getevent line format on this phone,
                // settling device-vs-format without guessing. Only the
                // first non-empty line, so there is no per-event log spam.
                if (!firstRawLogged) {
                    firstRawLogged = true
                    try {
                        val first = r.stdout.lines().firstOrNull { it.isNotBlank() } ?: ""
                        com.assistant.diagnostic.RuntimeLogger.log("GETEVENT first-raw device=$device line=[$first]", "SMART_ASSIST")
                    } catch (_: Throwable) { }
                }
                for (line in r.stdout.lines()) {
                    when (parsePollLine(line)) {
                        PollTouch.DOWN -> PhysicalTouchState.onGeteventDown()
                        PollTouch.UP -> PhysicalTouchState.onGeteventUp()
                        null -> { }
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
