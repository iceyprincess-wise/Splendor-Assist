package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import com.assistant.diagnostic.TruthLogcatEngine
import com.assistant.diagnostic.registry.PerformanceTelemetryRegistry
import com.assistant.storage.SplendorStorageRoot
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 2, piece 1 — DiagnosticsAuthority foundation (SYSTEM VIEW).
 *
 * ONE seam for system-side diagnostics. It reads system state ONLY
 * through [ShizukuShellExecutor] (the Phase 1 executor — the only shell
 * path in the repo; this file never calls Runtime.exec / ProcessBuilder).
 * It adds OBSERVATION, not control: it names the killer, it does not
 * stop the killing.
 *
 * THROTTLING (the hard rule): dumpsys is slow (~100ms to seconds per
 * invocation) and a collection runs up to 7 shell commands, so a
 * collection NEVER runs on the frame path, never inside
 * RuntimeHealthMonitor.snapshot() (which only reads the cached view
 * and fires the non-blocking trigger), and at most once per
 * [COLLECT_MIN_INTERVAL_MS]. The trigger is staleness: snapshot()
 * fires it when any degraded reason is present.
 *
 * WHAT SYSTEM VIEW ADDS (plan §5, source 3): (1) whether our pid was
 * frozen — best-effort: the word "frozen" on OUR package's
 * `dumpsys activity processes` lines (#162: scoped to our lines — the
 * old flag fired on any process's frozen line; the actual line is
 * reported, not just a boolean; the freezer state was never verified
 * from the shell, so this is a mention flag + raw lines, not a
 * claimed-precise freezer verdict); (2) whether the input dispatcher
 * was stalled — raw `dumpsys input` lines, no verdict beyond what the
 * lines say; (3) the standby bucket/whitelist as the system computed
 * them — raw `dumpsys deviceidle` lines for our package; (4) the
 * system_server log lines before the death — `logcat -d` tail via the
 * READ_LOGS grant path (no grant: the tail carries no system_server
 * lines and the view says so); (5) the game's PSS when
 * getProcessMemoryInfo() refuses it — `dumpsys meminfo jp.konami.pesam`;
 * (6) the game's frame stats — raw `dumpsys gfxinfo jp.konami.pesam`
 * summary lines (total frames, janky %, percentiles, missed vsync),
 * observation only: whether the game itself is dropping frames.
 * Absent lines mean "no signal", not "healthy" (#132).
 *
 * WHERE IT LANDS: the cached view is attached to
 * RuntimeHealthMonitor.snapshot() (HealthState.systemView); each
 * collection persists to deathwatch/systemview.txt, which
 * DeathWatch.reportDeath reads on the next start (the in-memory cache
 * dies with the process, so the file is the only bridge across a
 * death); the collection also publishes one line to
 * perf_systemview.txt and feeds capped system-server lines to
 * TruthLogcatEngine (direct file write — NEVER through RuntimeLogger's
 * 256-deep queue, which the tail must not widen or flood).
 *
 * THE :survival LIVE WATCHER (#162): multi-process support is now
 * enabled in WatchdogAdapterService.onCreate()
 * (ShizukuProvider.enableMultiProcessSupport(true)), so the :survival
 * process can bind the shell; on-device proof (a survival-watch
 * collection in Ed's logs) still waits on Ed's next match. The file
 * contract it writes is the same systemview.txt defined here, so
 * DeathWatch needs no change.
 */
object DiagnosticsAuthority {

    private const val COLLECT_MIN_INTERVAL_MS = 60_000L
    private const val COMMAND_TIMEOUT_MS = 15_000L
    private const val MAX_LINES = 10
    private const val SYSTEMVIEW_FILENAME = "systemview.txt"

    /** The game package (VisionTrust.GAME_PACKAGES) — the PSS target. */
    private const val GAME_PACKAGE = "jp.konami.pesam"

    data class SystemView(
        val collectedMs: Long,
        val trigger: String,
        val focusLines: List<String>,
        val procLines: List<String>,
        val frozenMentioned: Boolean,
        /** The actual OUR-package proc line carrying the frozen token, or null. Scoped to our package: the old flag fired on ANY process's frozen line (a frozen third-party app would have made our report say MENTIONED). The raw proc lines are still preserved in the report for manual inspection. */
        val frozenLine: String?,
        val dispatcherLines: List<String>,
        val standbyLines: List<String>,
        val gamePssKb: Long,
        val systemServerLines: List<String>,
        val readLogsNote: String,
        val gfxinfoLines: List<String>
    ) {
        fun summary(): String {
            val focus = focusLines.firstOrNull() ?: "?"
            return "sysview trigger=$trigger focus=[$focus] frozen=$frozenMentioned pssKb=$gamePssKb syslogLines=${systemServerLines.size} gfxinfoLines=${gfxinfoLines.size}"
        }

        fun formatForReport(): String {
            val sb = StringBuilder()
            sb.appendLine("Collected at : " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(collectedMs)))
            sb.appendLine("Trigger      : " + trigger)
            sb.appendLine("Focus        : " + (focusLines.ifEmpty { listOf("?") }.joinToString(" | ")))
            sb.appendLine("Frozen?      : " + if (frozenLine != null) "FROZEN token on our process line: $frozenLine" else "not mentioned on our process lines (freezer state unverified from shell)")
            if (procLines.isNotEmpty()) sb.appendLine("Proc lines   : " + procLines.joinToString(" | "))
            sb.appendLine("Dispatcher   : " + (dispatcherLines.ifEmpty { listOf("?") }.joinToString(" | ")))
            sb.appendLine("Standby      : " + (standbyLines.ifEmpty { listOf("?") }.joinToString(" | ")))
            sb.appendLine("Game PSS     : " + if (gamePssKb >= 0) "$gamePssKb KB" else "unknown")
            sb.appendLine("Gfxinfo      : " + (gfxinfoLines.ifEmpty { listOf("no gfxinfo lines — no signal (game may not be running, or gfxinfo unreadable from shell)") }.joinToString(" | ")))
            sb.appendLine("READ_LOGS    : " + readLogsNote)
            if (systemServerLines.isNotEmpty()) {
                sb.appendLine("Syslog lines :")
                for (line in systemServerLines) sb.appendLine("  " + line)
            }
            return sb.toString().trimEnd()
        }
    }

    private val lastCollectionMs = AtomicLong(0L)
    private val collecting = AtomicBoolean(false)

    @Volatile
    private var cached: SystemView? = null

    /** The last collected SYSTEM VIEW, or null when none was ever collected. Volatile read — safe on any thread, including snapshot(). */
    fun cachedSystemView(): SystemView? = cached

    /**
     * Non-blocking staleness trigger. Spawns one daemon collector thread
     * at most once per [COLLECT_MIN_INTERVAL_MS]; a second call inside
     * the window (or while a collection runs) returns immediately.
     * Never throws, never blocks the caller.
     */
    fun requestCollection(trigger: String) {
        try {
            val now = System.currentTimeMillis()
            if (now - lastCollectionMs.get() < COLLECT_MIN_INTERVAL_MS) return
            if (collecting.getAndSet(true)) return
            // Set before the run: a failed collection still throttles,
            // so a dead Shizuku cannot hammer the binder every 3s.
            lastCollectionMs.set(now)
            Thread({
                try {
                    collect(trigger)
                } catch (_: Throwable) {
                } finally {
                    collecting.set(false)
                }
            }, "DiagnosticsAuthority-Collect").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        } catch (_: Throwable) {
        }
    }

    /** The persisted last collection, for DeathWatch.reportDeath (the in-memory cache dies with the process). Null when never collected. Fail-open. */
    fun readPersistedSystemView(): String? {
        return try {
            val f = File(SplendorStorageRoot.subdirectory("deathwatch"), SYSTEMVIEW_FILENAME)
            if (!f.exists()) null else f.readText().ifBlank { null }
        } catch (_: Throwable) {
            null
        }
    }

    private fun collect(trigger: String) {
        if (!ShizukuShellExecutor.isShellServiceBound()) {
            try {
                RuntimeLogger.log("DIAG_SYSTEM_VIEW skipped: shell service not bound (trigger=$trigger)", "DIAG")
            } catch (_: Throwable) {
            }
            return
        }
        val view = buildSystemView(trigger)
        cached = view
        persist(view)
        try {
            PerformanceTelemetryRegistry.publishSystemView(view.summary())
        } catch (_: Throwable) {
        }
        // System-server lines feed the truth tail directly (file write),
        // capped at MAX_LINES — never through RuntimeLogger's 256 queue.
        for (line in view.systemServerLines) {
            try {
                TruthLogcatEngine.writeSystemLine(line)
            } catch (_: Throwable) {
            }
        }
        try {
            RuntimeLogger.log("DIAG_SYSTEM_VIEW collected " + view.summary(), "DIAG")
        } catch (_: Throwable) {
        }
    }

    private fun buildSystemView(trigger: String): SystemView {
        val focus = runShell("dumpsys window | grep -e mCurrentFocus -e mFocusedApp -e mFocusedWindow")
        val procs = runShell("dumpsys activity processes | grep -e com.assistant.overlay -e frozen")
        val dispatcher = runShell("dumpsys input | grep -e Dispatching -e FocusedApplication -e FocusedWindow")
        val standby = runShell("dumpsys deviceidle | grep -e com.assistant.overlay")
        val meminfo = runShell("dumpsys meminfo $GAME_PACKAGE | grep -e TOTAL")
        val gfxinfo = runShell("dumpsys gfxinfo $GAME_PACKAGE | grep -e \"Graphics stats\" -e \"Total frames\" -e \"Janky frames\" -e \"percentile\" -e \"Missed Vsync\"")
        val syslog = runShell("logcat -d -t 200 | grep -e system_server -e InputDispatcher -e ActivityManager")
        return SystemView(
            collectedMs = System.currentTimeMillis(),
            trigger = trigger,
            focusLines = focus,
            procLines = procs,
            // #162 freezer precision: attribute the frozen token ONLY to
            // our own package's lines. The old any-line check fired on a
            // frozen third-party app's line (false positive for our pid).
            // On Ed's phone the token has never appeared on our lines
            // (all 18 v341 collections: frozen=false), so the verdict
            // stays "not mentioned" until a real freeze puts the token
            // on our ProcessRecord line — then the line itself is
            // reported, not just a boolean.
            frozenMentioned = procs.any { it.contains("frozen", ignoreCase = true) && it.contains("com.assistant.overlay") },
            frozenLine = procs.firstOrNull { it.contains("frozen", ignoreCase = true) && it.contains("com.assistant.overlay") },
            dispatcherLines = dispatcher,
            standbyLines = standby,
            gamePssKb = parseTotalPssKb(meminfo),
            systemServerLines = syslog,
            readLogsNote = if (syslog.isEmpty()) "no system_server lines — READ_LOGS grant may be missing" else "${syslog.size} system_server lines",
            gfxinfoLines = gfxinfo
        )
    }

    /** One shell line through the executor. Empty list on any failure — never throws, never null. */
    private fun runShell(line: String): List<String> {
        return try {
            val r = ShizukuShellExecutor.runShellLine(line, COMMAND_TIMEOUT_MS)
            if (!r.ok) return emptyList()
            r.stdout.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_LINES)
                .toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** `dumpsys meminfo` TOTAL line: first number after TOTAL is PSS in KB. -1 when unparsable. */
    private fun parseTotalPssKb(lines: List<String>): Long {
        return try {
            val total = lines.firstOrNull { it.startsWith("TOTAL") } ?: return -1L
            total.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun persist(view: SystemView) {
        try {
            val f = File(SplendorStorageRoot.subdirectory("deathwatch"), SYSTEMVIEW_FILENAME)
            f.writeText(view.formatForReport())
        } catch (_: Throwable) {
        }
    }
}
