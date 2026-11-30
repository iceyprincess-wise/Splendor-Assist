package com.assistant.diagnostic

import com.assistant.ShizukuShellExecutor
import com.assistant.execution.UiExecutionGate
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
import com.assistant.overlay.repository.GoalkeeperRuntimeState
import com.assistant.storage.SplendorStorageRoot
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ghost Logger — round #151. An in-app system-log collector that does
 * what the LADB logcat capture did, so no LADB commands are ever needed
 * again.
 *
 * Two streams merge into ONE timestamp-ordered file,
 * /sdcard/Splendor-Assist/ghost.log (ring ghost.log.1 .. ghost.log.6,
 * 2 MB each, 7 files max — Ed's decision, 2026-11-30):
 *  1. SYSTEM logcat — read DIRECTLY with Runtime.exec("logcat")
 *     (the app holds READ_LOGS, granted 2026-11-29, declared in the
 *     manifest: "The executor grants it; the log reader reads
 *     logcat"). This path does NOT depend on the shell being bound.
 *     Fallback when the direct stream is dead: periodic
 *     `logcat -d -t 200` polls through the Shizuku shell (uid 2000),
 *     the DiagnosticsAuthority pattern, only while bound.
 *  2. APP lines — tailed from Splendor_Field_Logs.txt (the same file
 *     TruthLogcatEngine tails). PROVEN NECESSARY: the app's
 *     BUS_DISPATCH / keeper / SHIZUKU_BIND lines never reach the
 *     system logcat (0 app lines in 5,607 LADB-captured lines), so
 *     the system stream alone can never show what the app decided.
 *  3. GATE transitions — UiExecutionGate.blocked()/reason polled every
 *     250 ms. The gate blocks with a log line but UNBLOCKS SILENTLY
 *     (in production it only ever unblocks by timeout expiry; reset()
 *     has no production callers), so without this poller Ed's
 *     hypothesis — ghost swipes happen when the gate unblocks — could
 *     never be tested.
 *
 * Runs on daemon MIN_PRIORITY background threads, never on the frame
 * path. Every line written is a real event from one of the streams or
 * a real gate transition — nothing is synthesised. All failures are
 * fail-open: a dead logcat, a missing file, a revoked grant, or an
 * unbound shell degrades the logger, never the engine.
 *
 * OBSERVES ONLY: this round changes nothing the app dispatches.
 */
object GhostLogger {
    private val running = AtomicBoolean(false)
    private val merger = GhostLogCore.Merger()
    private val gateDetector = GhostLogCore.GateTransitionDetector()
    private val toggleDetector = GhostLogCore.ToggleTransitionDetector()
    private val registry = GhostLogCore.DispatchRegistry()
    private val stormDetector = GhostLogCore.StormDetector()
    @Volatile private var directDead = false
    @Volatile private var logcatProcess: Process? = null
    private var threads: List<Thread> = emptyList()

    // Direct path: the app's own READ_LOGS grant. Declared in the
    // manifest; granted 2026-11-29 via `pm grant`; survives reboot.
    // No pre-check is needed here: if the grant is missing the
    // logcat process dies at once and the shell fallback takes over.
    // (The real grant check is ShizukuShellExecutor.isReadLogsGranted
    // — there is no hasReadLogs() on the executor; do not invent one.)
    private fun resolveDir(): File? {
        return try {
            SplendorStorageRoot.directory()
        } catch (_: Throwable) {
            null
        }
    }

    fun start() {
        if (running.getAndSet(true)) return
        directDead = false
        val ts = ArrayList<Thread>()

        // Thread 1 — direct system logcat stream (preferred path).
        ts.add(Thread({
            var proc: Process? = null
            try {
                proc = Runtime.getRuntime().exec(arrayOf("logcat", "-v", "threadtime"))
                logcatProcess = proc
                // If the process dies at once (no READ_LOGS), the direct
                // path is dead and the shell fallback takes over.
                Thread.sleep(2000)
                if (!running.get()) return@Thread
                if (!proc.isAlive) {
                    directDead = true
                    return@Thread
                }
                val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                var line: String?
                while (running.get()) {
                    line = try {
                        reader.readLine()
                    } catch (_: Throwable) {
                        null
                    } ?: break
                    if (GhostLogCore.isGhostSystemLine(line)) {
                        val tsMs = GhostLogCore.parseLogcatTimestamp(line)
                            ?: System.currentTimeMillis()
                        merger.offer(tsMs, "SYS", line)
                        // Storm linkage: a burst of dropping /
                        // inconsistent lines opens a GHOST_STORM summary
                        // that names the dispatches behind it.
                        stormDetector.onStormLine(line, tsMs)?.let { storm ->
                            merger.offer(tsMs, "STORM", storm)
                        }
                    }
                }
            } catch (_: Throwable) {
                directDead = true
            } finally {
                try {
                    proc?.destroy()
                } catch (_: Throwable) {
                }
                if (logcatProcess === proc) logcatProcess = null
                // A dead direct stream hands over to the shell fallback;
                // the fallback thread below notices directDead.
                directDead = true
            }
        }, "GhostLogger-Logcat").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // Thread 2 — shell fallback: periodic `logcat -d` polls through
        // the bound Shizuku shell. Only runs while the direct stream is
        // dead. Same DiagnosticsAuthority pattern (runShellLine, capped,
        // never throws). Dedupe by (timestamp + line): each -d dump
        // overlaps the previous one.
        ts.add(Thread({
            val seen = LinkedHashSet<String>()
            while (running.get()) {
                try {
                    if (directDead && ShizukuShellExecutor.isShellServiceBound()) {
                        val r = ShizukuShellExecutor.runShellLine(
                            "logcat -d -t 200 -v threadtime | grep -e InputDispatcher -e InputReader -e MIUIInput -e WindowManager -e ActivityManager -e AndroidRuntime -e system_server -e com.assistant.overlay",
                            10_000L
                        )
                        if (r.ok) {
                            for (line in r.stdout.lineSequence()) {
                                val l = line.trim()
                                if (l.isEmpty()) continue
                                if (!GhostLogCore.isGhostSystemLine(l)) continue
                                val tsMs = GhostLogCore.parseLogcatTimestamp(l)
                                    ?: System.currentTimeMillis()
                                val key = "$tsMs|$l"
                                if (seen.add(key)) {
                                    merger.offer(tsMs, "SYS", l)
                                }
                            }
                            if (seen.size > 2000) seen.clear()
                        }
                    }
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(2000)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "GhostLogger-ShellFallback").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // Thread 3 — app-line tailer: Splendor_Field_Logs.txt, the same
        // file TruthLogcatEngine tails, same RandomAccessFile poll
        // pattern (500 ms, re-resolve on rotation, fail-open).
        ts.add(Thread({
            var sourceFile: File? = null
            var filePointer = 0L
            while (running.get()) {
                try {
                    if (sourceFile == null || !sourceFile.exists()) {
                        sourceFile = SplendorStorageRoot.file("Splendor_Field_Logs.txt")
                        if (!sourceFile.exists()) sourceFile.createNewFile()
                        filePointer = sourceFile.length()
                    }
                    val raf = RandomAccessFile(sourceFile, "r")
                    try {
                        val fileLength = raf.length()
                        if (fileLength < filePointer) filePointer = 0L
                        raf.seek(filePointer)
                        var line = raf.readLine()?.let {
                            String(it.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                        }
                        while (true) {
                            // Elvis + break: the null check and the
                            // non-null local are one step, so no smart
                            // cast on the reassigned var is needed.
                            val current: String = line ?: break
                            if (GhostLogCore.isGhostAppLine(current)) {
                                val tsMs = GhostLogCore.parseLogcatTimestamp(current)
                                    ?: System.currentTimeMillis()
                                merger.offer(tsMs, "APP", current)
                                feedRegistry(current, tsMs)
                            }
                            line = raf.readLine()?.let {
                                String(it.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                            }
                        }
                        filePointer = raf.filePointer
                    } finally {
                        try {
                            raf.close()
                        } catch (_: Throwable) {
                        }
                    }
                    Thread.sleep(500)
                } catch (t: Throwable) {
                    if (!running.get()) break
                    sourceFile = null
                    try {
                        Thread.sleep(500)
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
        }, "GhostLogger-AppTail").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // Thread 4 — gate + keeper/INT toggle poller: timestamp
        // UiExecutionGate block/unblock transitions (the unblock is
        // silent today) and every keeper/INT toggle, so one session
        // splits into ON/OFF periods by time.
        ts.add(Thread({
            while (running.get()) {
                try {
                    val now = System.currentTimeMillis()
                    gateDetector.poll(
                        UiExecutionGate.blocked(),
                        UiExecutionGate.reason,
                        now
                    )?.let { merger.offer(now, "GATE", it) }
                    toggleDetector.poll(
                        GoalkeeperRuntimeState.enabled,
                        InterceptionRuntimeRegistry.enabled,
                        now
                    )?.let { merger.offer(now, "TOGGLE", it) }
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(GhostLogCore.GATE_POLL_MS)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "GhostLogger-GateToggle").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // Thread 5 — writer: drain the merge buffer in timestamp
        // order and append through the rotator. Every line is printed
        // with a normalised [HH:MM:SS.mmm] timestamp directly on it,
        // plus its source tag; BUS_DISPATCH lines carry their LINK
        // enrichment (backend + nearest decision). The directory is
        // resolved on every drain (TruthLogcatEngine lesson: a grant
        // that lands late heals the writer instead of a cached null
        // failing forever).
        ts.add(Thread({
            while (running.get()) {
                try {
                    val dir = resolveDir()
                    if (dir != null) {
                        val rotator = GhostLogCore.Rotator(dir)
                        val now = System.currentTimeMillis()
                        for (entry in merger.drainReady(now)) {
                            rotator.write(formatEntry(entry))
                        }
                        stormDetector.checkClose(now) { s, e ->
                            registry.dispatchIdsInWindow(s, e)
                        }?.let { storm ->
                            rotator.write("[${GhostLogCore.formatTime(now)}] STORM $storm")
                        }
                    }
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(500)
                } catch (_: Throwable) {
                    break
                }
            }
            // Final flush on stop: nothing buffered is lost.
            try {
                val dir = resolveDir()
                if (dir != null) {
                    val rotator = GhostLogCore.Rotator(dir)
                    for (entry in merger.drainAll()) {
                        rotator.write(formatEntry(entry))
                    }
                }
            } catch (_: Throwable) {
            }
        }, "GhostLogger-Writer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        for (t in ts) {
            try {
                t.start()
            } catch (_: Throwable) {
            }
        }
        threads = ts
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            logcatProcess?.destroy()
        } catch (_: Throwable) {
        }
        for (t in threads) {
            try {
                t.interrupt()
            } catch (_: Throwable) {
            }
        }
        for (t in threads) {
            try {
                t.join(1000)
            } catch (_: Throwable) {
            }
        }
        threads = emptyList()
    }

    fun isRunning(): Boolean = running.get()

    /**
     * Print one merged entry: "[HH:MM:SS.mmm] SOURCE <original line>".
     * The original line keeps its own timestamp; the normalised prefix
     * makes every line uniformly readable and matchable. BUS_DISPATCH
     * lines carry their LINK enrichment (backend + nearest decision)
     * so a dispatch is traceable to what produced it.
     */
    private fun formatEntry(entry: GhostLogCore.Entry): String {
        val line = if (entry.source == "APP" && entry.line.contains("BUS_DISPATCH")) {
            registry.enrichBusDispatch(entry.line, entry.timestampMs)
        } else {
            entry.line
        }
        return "[${GhostLogCore.formatTime(entry.timestampMs)}] ${entry.source} $line"
    }

    /**
     * Feed the linkage registry from one merged app line. All patterns
     * are exact field matches on lines already in the file — nothing
     * is inferred:
     *  - BUS_DISPATCH -> recordDispatch (actionId, source, phase,
     *    start/end, dispatched, reason).
     *  - "dispatchGesture result=true actionId=..." -> backend
     *    1-accessibility for that actionId.
     *  - "BACKEND_FALLBACK backend=SHELL_BINDER|SHELL_INPUT
     *    actionId=..." -> backend 3-binder / 2-shell.
     *  - GK_SAVE / GK_DECISION / GK_DIVE / INTERCEPT decision lines
     *    (action=...) -> most-recent decision (they carry no
     *    actionId, so the link is nearest-preceding by time).
     */
    private fun feedRegistry(line: String, timestampMs: Long) {
        try {
            if (line.contains("BUS_DISPATCH")) {
                val id = Regex("actionId=(\\S+)").find(line)?.groupValues?.get(1) ?: return
                val source = Regex("source=(\\S+)").find(line)?.groupValues?.get(1) ?: "?"
                val phase = Regex("phase=(\\S+)").find(line)?.groupValues?.get(1) ?: "?"
                val start = Regex("start=\\(([^)]+)\\)").find(line)?.groupValues?.get(1) ?: "?"
                val end = Regex("end=\\(([^)]+)\\)").find(line)?.groupValues?.get(1) ?: "?"
                val dispatched = line.contains("dispatched=true")
                val reason = Regex("reason=(\\S+)").find(line)?.groupValues?.get(1) ?: "?"
                registry.recordDispatch(id, source, phase, start, end, dispatched, reason, timestampMs)
                return
            }
            if (line.contains("dispatchGesture result=true")) {
                val id = Regex("actionId=(\\S+)").find(line)?.groupValues?.get(1) ?: return
                registry.recordBackend(id, "1-accessibility")
                return
            }
            if (line.contains("BACKEND_FALLBACK")) {
                val id = Regex("actionId=(\\S+)").find(line)?.groupValues?.get(1) ?: return
                val backend = Regex("backend=(\\S+)").find(line)?.groupValues?.get(1) ?: return
                registry.recordBackend(
                    id,
                    when (backend) {
                        "SHELL_BINDER" -> "3-binder"
                        "SHELL_INPUT" -> "2-shell"
                        else -> backend
                    }
                )
                return
            }
            val decisionType = when {
                line.contains("GK_DECISION") -> "GK_DECISION"
                line.contains("GK_SAVE") -> "GK_SAVE"
                line.contains("GK_DIVE") -> "GK_DIVE"
                line.contains("INTERCEPT") -> "INTERCEPT"
                else -> return
            }
            val action = Regex("action=(\\S+)").find(line)?.groupValues?.get(1) ?: return
            registry.recordDecision(decisionType, action, timestampMs)
        } catch (_: Throwable) {
        }
    }
}
