package com.assistant.diagnostic

import com.assistant.ShizukuShellExecutor
import com.assistant.execution.UiExecutionGate
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
import com.assistant.overlay.repository.GoalkeeperRuntimeState
import com.assistant.storage.SplendorStorageRoot
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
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
 *     Fallback when the direct stream is dead — and, since #154,
 *     ALWAYS while the shell is bound: the direct logcat (app uid)
 *     cannot see the system-buffer tags (v337: 6,241 SYS lines, zero
 *     InputDispatcher), only the shell (uid 2000) can.
 *     Periodic `logcat -d -t 5000` / `-T` polls through the Shizuku
 *     shell (uid 2000), the DiagnosticsAuthority pattern.
 *  2. GATE transitions — UiExecutionGate.blocked()/reason polled every
 *     250 ms. The gate blocks with a log line but UNBLOCKS SILENTLY
 *     (in production it only ever unblocks by timeout expiry; reset()
 *     has no production callers), so without this poller Ed's
 *     hypothesis — ghost swipes happen when the gate unblocks — could
 *     never be tested.
 *
 * P2-DEDUP (2026-11-30, Ed's rule: Ghost logs SYSTEM side only, never
 * app side): the old stream 2 — APP lines tailed from
 * Splendor_Field_Logs.txt + stroke_log.txt — is DELETED. The v342
 * session proved it was a copy, not evidence: 3,726 APP lines vs
 * 1,214 SYS in ghost.log, every APP line already in the field log or
 * the stroke mirror. The app side lives in Splendor_Field_Logs.txt;
 * ghost.log keeps the system stream + gate/toggle transitions only.
 * The LINK enrichment (BUS_DISPATCH backend + nearest decision) died
 * with the tail — it can only be built from app lines, which ghost no
 * longer reads; the same link is derivable from the field log itself.
 *
 * Runs on daemon MIN_PRIORITY background threads, never on the frame
 * path. Every line written is a real event from one of the streams or
 * a real gate transition — nothing is synthesised. All failures are
 * fail-open: a dead logcat, a missing file, a revoked grant, or an
 * unbound shell degrades the logger, never the engine.
 *
 * OBSERVES ONLY: this round changes nothing the app dispatches.
 *
 * Round #152 (2026-11-30) repairs the first live run (v336):
 *  1. Direct logcat RETRIES every 10 s instead of dying once, reads
 *     "-b all", and notes GHOST_SYS_SRC transitions — the v336 direct
 *     stream was dead (no READ_LOGS grant; Ed tapped "Allow one-time
 *     access" only after the session) and the one-time grant is never
 *     assumed persistent.
 *  2. Shell fallback fetches since-last-seen ("-T") after a wide
 *     first dump ("-t 5000"), polls every 1 s, reads "-b all", and
 *     feeds the storm detector — the #151 "-t 200" window missed the
 *     01:53:07 storm on this chatty ring.
 *  3. The app tailer reads stroke_log.txt too (BUS_DISPATCH lives
 *     there: 1,243 in v336, 0 in the field log) — the #151 LINK
 *     enrichment never fired.
 *  4. A baseline already in the live file (last 120 s) suppresses
 *     the duplicate TOGGLE baseline on re-start.
 *  5. The first writer drain is held 5 s (ring dump lands in order);
 *     drains every 250 ms with a 500 ms merge window (v336 lost 2
 *     of 39 gate lines to the 1 s buffer on process death).
 *  6. UiExecutionGate.blocked() DOES reflect block() calls (source:
 *     blockedUntilNanos set by block(), read by blocked()) — the
 *     v336 gate poller worked (18 GHOST_UI_GATE lines; the v336
 *     report's "0" was a miscount, corrected here).
 */
object GhostLogger {
    private val running = AtomicBoolean(false)
    private val merger = GhostLogCore.Merger()
    private val gateDetector = GhostLogCore.GateTransitionDetector()
    private val toggleDetector = GhostLogCore.ToggleTransitionDetector()
    private val registry = GhostLogCore.DispatchRegistry()
    private val stormDetector = GhostLogCore.StormDetector()
    @Volatile private var directDead = false
    @Volatile private var directWasDead: Boolean? = null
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

    // P2-DEDUP: TailState belonged to the deleted AppTail thread (see
    // start()); no tailer remains, so no per-file tail state remains.

    /**
     * Transition-only source-state note: offered to the merger as a
     * SRC line when the direct stream changes state (dead <-> live),
     * so the merged file records which source was live when. Silent
     * while the state is unchanged — a dead stream does not spam one
     * note per retry.
     */
    private fun noteSourceTransition(nowDead: Boolean, message: String) {
        if (nowDead == directWasDead) return
        directWasDead = nowDead
        try {
            merger.offer(System.currentTimeMillis(), "SRC", "GHOST_SYS_SRC $message")
        } catch (_: Throwable) {
        }
    }

    /**
     * #152 defect 3: true when the live ghost.log already holds a
     * GHOST_KEEPER_INT baseline from the last 120 s (this start is a
     * re-start, not a new session). Reads only the last 8 KB — the
     * baseline is always near the end of a live session file.
     */
    private fun hasRecentBaseline(): Boolean {
        return try {
            val dir = resolveDir() ?: return false
            val live = File(dir, GhostLogCore.LIVE_NAME)
            if (!live.exists()) return false
            val bytes = live.readBytes()
            val tail = String(
                bytes.copyOfRange(maxOf(0, bytes.size - 8192), bytes.size),
                Charsets.UTF_8
            )
            val now = System.currentTimeMillis()
            for (line in tail.lineSequence()) {
                if (!line.contains("GHOST_KEEPER_INT")) continue
                val m = Regex("""\[(\d\d):(\d\d):(\d\d)\.(\d\d\d)\]""").find(line) ?: continue
                val (hh, mm, ss, ms) = m.destructured
                val cal = java.util.Calendar.getInstance()
                cal.set(java.util.Calendar.HOUR_OF_DAY, hh.toInt())
                cal.set(java.util.Calendar.MINUTE, mm.toInt())
                cal.set(java.util.Calendar.SECOND, ss.toInt())
                cal.set(java.util.Calendar.MILLISECOND, ms.toInt())
                if (now - cal.timeInMillis in 0..120_000L) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun start() {
        if (running.getAndSet(true)) return
        directDead = false
        // #152 defect 3: the v336 session has two TOGGLE baselines 6 s
        // apart (the logger started twice). If the live file already
        // holds a baseline from the last 120 s, this start is a
        // re-start, not a new session — suppress the duplicate.
        try {
            if (hasRecentBaseline()) toggleDetector.suppressBaseline()
        } catch (_: Throwable) {
        }
        val ts = ArrayList<Thread>()

        // Thread 1 — direct system logcat stream (preferred path).
        // #152: RETRIES instead of dying once. In v336 the direct
        // stream was dead (no READ_LOGS grant — Ed tapped "Allow
        // one-time access" only after the session) and the #151 code
        // exited the thread permanently, leaving only the narrow
        // 200-line shell fallback. Now a dead stream retries every
        // 10 s, so a grant tapped mid-session is picked up without a
        // restart — and a one-time grant is never assumed persistent.
        // "-b all" reads every buffer explicitly (main + system +
        // crash + radio + events): InputDispatcher lives in the
        // system buffer, and the ROM default must not decide what the
        // logger sees. Transition-only GHOST_SYS_SRC notes record
        // which source was live, so the next session shows the grant
        // state over time instead of leaving it to guesswork.
        ts.add(Thread({
            var attempt = 0
            while (running.get()) {
                attempt++
                var proc: Process? = null
                try {
                    proc = Runtime.getRuntime().exec(arrayOf("logcat", "-b", "all", "-v", "threadtime"))
                    logcatProcess = proc
                    // If the process dies at once (no READ_LOGS), the
                    // direct path is dead and the shell fallback runs
                    // until the next retry.
                    Thread.sleep(2000)
                    if (!running.get()) return@Thread
                    if (!proc.isAlive) {
                        directDead = true
                        noteSourceTransition(true, "direct died at once (attempt=$attempt, no READ_LOGS grant?) — shell fallback active, retry in 10s")
                    } else {
                        directDead = false
                        noteSourceTransition(false, "direct live (attempt=$attempt, buffers=all)")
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
                        directDead = true
                        noteSourceTransition(true, "direct stream ended (attempt=$attempt) — shell fallback active, retry in 10s")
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
                try {
                    Thread.sleep(10000)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "GhostLogger-Logcat").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // Thread 2 — shell fallback: periodic `logcat -d` polls through
        // the bound Shizuku shell. #154: runs whenever the shell is
        // bound, NOT only while the direct stream is dead. v337 proved
        // the direct logcat (app uid, READ_LOGS) is BLIND to the
        // system-buffer tags: 6,241 SYS lines in 5 min, ZERO
        // InputDispatcher / system_server / WindowManager /
        // ActivityManager — while the shell (uid 2000) caught the
        // 02:56:17.467 dropping lines in the same session. The direct
        // stream never died (one SRC note; auditd lines flowed through
        // the storm window), so gating this thread on directDead left
        // the storm invisible. Dedupe (timestamp+line) keeps the
        // overlap with the direct stream harmless. Same
        // DiagnosticsAuthority pattern (runShellLine, capped, never
        // throws). #152: the #151 "-t 200" window is TOO NARROW
        // on this chatty ring — the v336 storm fell outside it between
        // polls (the ring churns >200 lines in ~2 s during a match).
        // Now the first dump is wide ("-t 5000") and every later poll
        // fetches everything SINCE the last seen timestamp ("-T"), so
        // a storm cannot fall outside the window between polls as long
        // as the ring still holds it. Polls every 1 s (was 2 s).
        // "-b all" reads every buffer explicitly. Dedupe by
        // (timestamp + line): each -d dump overlaps the previous one.
        // Storm lines from the fallback ALSO feed the storm detector
        // (#151 fed it only from the direct stream — in v336 the
        // fallback was the only source, so no GHOST_STORM ever fired).
        ts.add(Thread({
            val seen = LinkedHashSet<String>()
            var lastSeenMs: Long? = null
            while (running.get()) {
                try {
                    if (ShizukuShellExecutor.isShellServiceBound()) {
                        val cmd = if (lastSeenMs == null) {
                            "logcat -d -b all -t 5000 -v threadtime | grep -e InputDispatcher -e InputReader -e MIUIInput -e WindowManager -e ActivityManager -e AndroidRuntime -e system_server"
                        } else {
                            "logcat -d -b all -T \"${GhostLogCore.formatLogcatTime(lastSeenMs!!)}\" -v threadtime | grep -e InputDispatcher -e InputReader -e MIUIInput -e WindowManager -e ActivityManager -e AndroidRuntime -e system_server"
                        }
                        val r = ShizukuShellExecutor.runShellLine(cmd, 10_000L)
                        if (r.ok) {
                            for (line in r.stdout.lineSequence()) {
                                val l = line.trim()
                                if (l.isEmpty()) continue
                                if (!GhostLogCore.isGhostSystemLine(l)) continue
                                val tsMs = GhostLogCore.parseLogcatTimestamp(l)
                                    ?: System.currentTimeMillis()
                                if (lastSeenMs == null || tsMs > lastSeenMs!!) lastSeenMs = tsMs
                                val key = "$tsMs|$l"
                                if (seen.add(key)) {
                                    merger.offer(tsMs, "SYS", l)
                                    stormDetector.onStormLine(l, tsMs)?.let { storm ->
                                        merger.offer(tsMs, "STORM", storm)
                                    }
                                }
                            }
                            if (seen.size > 5000) seen.clear()
                        }
                    }
                } catch (_: Throwable) {
                }
                try {
                    Thread.sleep(1000)
                } catch (_: Throwable) {
                    break
                }
            }
        }, "GhostLogger-ShellFallback").apply { isDaemon = true; priority = Thread.MIN_PRIORITY })

        // P2-DEDUP (2026-11-30): Thread 3 (GhostLogger-AppTail) DELETED.
        // It tailed Splendor_Field_Logs.txt + stroke_log.txt every
        // 500 ms and re-offered app lines into ghost.log as APP
        // entries — 3,726 of them in the v342 file, every one already
        // in the field log or the stroke mirror. Ghost is system-only
        // now (Ed's rule); the app side stays in the field log. The
        // thread numbering below keeps its old labels (Thread 4 =
        // gate/toggle, Thread 5 = writer) so the surviving comments
        // still match the code.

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
                        now,
                        InterceptionRuntimeRegistry.keeperAutonomyEnabled,
                        InterceptionRuntimeRegistry.interceptionAutonomyEnabled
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
        // #152 defect 4: the FIRST drain is held 5 s so the direct
        // stream's ring-buffer dump (old timestamps, e.g. 01:09:58)
        // lands in the merge queue BEFORE anything drains — otherwise
        // the 01:46:54 baseline drains first and the older SYS lines
        // follow it, out of order. #152 defect 5: drains every
        // 250 ms (was 500 ms) with the 500 ms merge window, so a
        // process death loses at most ~0.5 s of buffered lines
        // (v336 lost 2 of 39 gate lines to the 1 s buffer).
        ts.add(Thread({
            var first = true
            while (running.get()) {
                if (first) {
                    first = false
                    try {
                        Thread.sleep(5000)
                    } catch (_: Throwable) {
                        break
                    }
                    continue
                }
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
                    Thread.sleep(250)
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
     * makes every line uniformly readable and matchable.
     * P2-DEDUP: the old BUS_DISPATCH LINK enrichment (registry
     * .enrichBusDispatch) is gone with the AppTail thread that fed the
     * registry — no APP entries exist any more, so there is nothing to
     * enrich. The registry object itself stays: the writer thread
     * still consults it for STORM windows (it now answers empty).
     */
    private fun formatEntry(entry: GhostLogCore.Entry): String {
        return "[${GhostLogCore.formatTime(entry.timestampMs)}] ${entry.source} ${entry.line}"
    }
}
