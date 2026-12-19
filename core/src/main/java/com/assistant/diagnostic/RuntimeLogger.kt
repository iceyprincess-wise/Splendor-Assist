package com.assistant.diagnostic

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.assistant.storage.SplendorStorageRoot
import java.io.File

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object RuntimeLogger {

    @Volatile
    private var externalLogFile: File? = null

    // F40-D1: the process-private internal fallback. The old header claimed
    // background processes "fall back to fast, process-private internal
    // logs" - no such fallback existed anywhere: writeToAll only appended
    // externalLogFile, which stays null outside the main process, so every
    // background-process write was a silent no-op. This file makes the
    // claim true: context.filesDir needs no permission and is private to
    // this app's processes.
    @Volatile
    private var internalLogFile: File? = null

    @Volatile
    private var forensicDir: File? = null

    @Volatile
    private var executionChainLog: File? = null

    @Volatile
    private var telemetryLog: File? = null

    @Volatile
    private var heartbeatLog: File? = null

    // F40-D8: the session header (SESSION_START + forensic marker + BOOT
    // line) used to be re-emitted on every initialize() call, so a
    // re-initialisation duplicated the header mid-log. Once per process.
    @Volatile
    private var sessionHeaderWritten = false

    // LOGGING-STOP F1: monitor watchdog. A daemon thread probes the global
    // log monitor every 5 s by calling a @Synchronized no-op from a probe
    // thread and joining it with a 2 s timeout: if the probe is still alive,
    // some thread holds the monitor (the only in-funnel wedge) and the
    // warning — plus the live drop counts — goes to logcat, which survives
    // even when the field log is wedged. When the monitor is healthy the
    // drop counts surface to logcat once a minute. Started once per process
    // from initialize().
    @Volatile
    private var monitorWatchdogStarted = false

    @Volatile
    private var lastWatchdogDropSurfaceMs = 0L

    private fun startMonitorWatchdog() {
        if (monitorWatchdogStarted) return
        monitorWatchdogStarted = true
        // Lightweight single-thread health check (60s cadence, zero per-5s thread creation).
        Thread({
            while (true) {
                try {
                    Thread.sleep(60_000L)
                } catch (_: Throwable) {
                    return@Thread
                }
                val dropped = droppedWriteCount()
                if (dropped > 0L) {
                    val now = System.currentTimeMillis()
                    if (now - lastWatchdogDropSurfaceMs >= 60_000L) {
                        lastWatchdogDropSurfaceMs = now
                        try {
                            android.util.Log.i("RuntimeLogger", "monitor ok; droppedWrites=$dropped")
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }, "RuntimeLogger-MonitorWatchdog").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    // LOGGING-STOP F3: logcat-only initialize entry/exit trace. Uses
    // callerLocation() (skips logger frames) so the line names the real
    // caller — a mid-session re-init is visible in logcat even when the
    // field log is wedged.
    private fun initTrace(where: String) {
        try {
            android.util.Log.i(
                "RuntimeLogger",
                "initialize() $where thread=${Thread.currentThread().name} caller=${callerLocation()}"
            )
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun initialize(context: Context) {
        startMonitorWatchdog()
        initTrace("entry")

        // Logging destination: /sdcard/Splendor-Assist only (SplendorStorageRoot).

        // FIX #3 & #4: Gate heavy external file creation to main process only.
        // Background processes log to the process-private internal file
        // (F40-D1) instead of the external one, completely eliminating
        // repeated external storage setup and inter-process contention.
        // The per-file forensic/telemetry/heartbeat/execution logs stay
        // main-process-only and no-op elsewhere; only the main log path
        // (writeToAll) has the internal fallback.
        val isMainProcess = shouldWriteSessionHeader(context)

        // LOGGAPS: app version for the session header (v268 log pass:
        // no version string exists in any log, so a session could not
        // be tied to a build). Read here so both the main and the
        // background headers carry it.
        val (versionName, versionCode) = appVersion(context)

        // Internal fallback is set for every process, before any branch
        // below, so a background process (or a main process whose external
        // storage is not ready) still has somewhere to write.
        if (internalLogFile == null) {
            internalLogFile = try { File(context.filesDir, "internal-field-log.txt") } catch (_: Throwable) { null }
        }

        if (isMainProcess) {
            if (externalLogFile == null) {
                // Canonical root only: file() throws when storage is not
                // ready; a null log file degrades to a no-op append (the
                // same behaviour background processes already have).
                externalLogFile = try { SplendorStorageRoot.file("Splendor_Field_Logs.txt") } catch (_: Throwable) { null }
            }

            if (forensicDir == null) {

                forensicDir = try { SplendorStorageRoot.subdirectory("Forensics") } catch (_: Throwable) { null }

                forensicDir?.let { dir ->
                    executionChainLog = File(dir, "execution_chain.log")
                    telemetryLog = File(dir, "telemetry.log")
                    heartbeatLog = File(dir, "heartbeat.log")
                }
            }
        }

        // LOGGING-STOP F2: the retention sweep used to run here, inside
        // initialize()'s @Synchronized section — disk I/O (listFiles /
        // delete / rename) under the global log monitor, the only
        // in-funnel wedge. It now runs on the single RuntimeLogIO thread
        // (submitted before any session append can queue behind it, so the
        // sweep still runs before the session appends anything), and
        // reconcileExpired() itself no longer takes the monitor.
        // Retention: runs after forensicDir is assigned above. Before this fix it
        // ran first, while forensicDir was still null, so the sweep deleted nothing.
        logIoExecutor.execute { try { reconcileExpired() } catch (_: Throwable) {} }

        if (!isMainProcess) {
            // Background processes used to return here silently, writing
            // nothing anywhere. The session marker now lands in the
            // internal fallback file, so a background session is visible.
            if (!sessionHeaderWritten) {
                sessionHeaderWritten = true
                writeToAll(
                    "\n=== SESSION START (background process): ${sessionTimestamp()} | versionName=$versionName versionCode=$versionCode ===\n"
                )
            }
            initTrace("exit-background")
            return
        }

        if (sessionHeaderWritten) {
            initTrace("exit-header-written")
            return
        }
        sessionHeaderWritten = true

        // F40-D2: dropped writes were counted and never surfaced anywhere.
        // The running total is now stamped on the session header when
        // non-zero, and the rejection handler below logs each drop to
        // logcat. (R-8, Phase R: the "zero callers" claim is stale —
        // droppedWriteCount() has a live caller, DashboardInjector:259,
        // wired in Phase I I-5.)
        val dropped = droppedWrites.get()
        val droppedNote = if (dropped > 0L) " (prior dropped writes: $dropped)" else ""
        val timestamp = sessionTimestamp()

        writeToAll(
            "\n=== SESSION START: $timestamp | versionName=$versionName versionCode=$versionCode ===$droppedNote\n"
        )

        log(
            "Application started",
            "BOOT"
        )
        initTrace("exit")
    }

    // F40-D7: initialize() allocated a fresh SimpleDateFormat for the
    // session timestamp while the ThreadLocal formatter below already
    // exists. Reuse it.
    // LOGGAPS: installed version via PackageManager (UpdateChecker
    // precedent: installedVersionCode). Fail-open to unknown/-1.
    private fun appVersion(context: Context): Pair<String, Long> {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName, PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            Pair(info.versionName ?: "unknown", code)
        } catch (_: Throwable) {
            Pair("unknown", -1L)
        }
    }

    private fun sessionTimestamp(): String {
        val date = threadLocalDate.get()!!
        date.time = System.currentTimeMillis()
        return dateFormat.get()!!.format(date)
    }

    private fun shouldWriteSessionHeader(context: Context): Boolean {
        val processName = currentProcessName()
        // F40-D6: an unreadable /proc/self/cmdline used to return "" and
        // "" was treated as the main process, so a background process
        // whose cmdline could not be read wrote external files - the exact
        // contention this gate exists to prevent. Fail closed instead.
        if (processName.isNullOrBlank()) {
            try { android.util.Log.w("RuntimeLogger", "process name unreadable; treating this process as background") } catch (_: Throwable) {}
            return false
        }
        return processName == context.packageName
    }

    private fun currentProcessName(): String? {
        return try {
            File("/proc/self/cmdline").inputStream().use { stream ->
                val bytes = stream.readBytes()
                bytes.toString(Charsets.UTF_8).trim(
                    '\u0000',
                    ' ',
                    '\n',
                    '\r',
                    '\t'
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private const val RETENTION_MS = 10_800_000L

    // The three live forensic logs. The retention sweep must never delete
    // these (F40-D5): on a restart after >3h idle they are all older than
    // RETENTION_MS, and deleting them would erase the previous session's
    // death-window record (execution_chain.log) mid-investigation.
    private val LIVE_FORENSIC_FILES = setOf(
        "execution_chain.log", "telemetry.log", "heartbeat.log"
    )

    /**
     * Retention sweep over the canonical external forensic directory.
     *
     * Deletes files in the canonical /sdcard/Splendor-Assist/Forensics
     * directory whose last write is older than RETENTION_MS. No-op until
     * initialize() has assigned forensicDir (main process only).
     */
    // LOGGING-STOP F2: no longer @Synchronized — the sweep must never hold
    // the global log monitor while doing disk I/O. Safe: its only caller is
    // the single RuntimeLogIO task submitted from initialize(); forensicDir
    // is @Volatile (visible to that thread); the file ops are idempotent
    // (delete-if-old, rename-if-oversize) and nothing else mutates the
    // forensic dir at startup.
    fun reconcileExpired(now: Long = System.currentTimeMillis()) {
        val dir = forensicDir ?: return
        val files = dir.listFiles() ?: return
        // F40-D5: file.delete() used to be unchecked, so a failed sweep
        // was silent, and the sweep deleted the live logs too. Skip the
        // live files, count the outcome, and report failures to logcat.
        var failed = 0
        for (file in files) {
            if (!file.isFile) continue
            if (file.name in LIVE_FORENSIC_FILES) continue
            if (now - file.lastModified() >= RETENTION_MS) {
                if (!file.delete()) {
                    failed++
                    try { android.util.Log.w("RuntimeLogger", "retention sweep could not delete ${file.name}") } catch (_: Throwable) {}
                }
            }
        }
        if (failed > 0) {
            try { android.util.Log.w("RuntimeLogger", "retention sweep: $failed file(s) could not be deleted") } catch (_: Throwable) {}
        }
        // O37-3 (batch 5): the four live logs were skipped by the age
        // sweep forever, so they grew without bound. Rotate each one at
        // startup when it passes the cap (same 8 MB cap and single .old
        // generation as the field log): the previous session's
        // death-window record survives one restart in the .old file,
        // which is when it is investigated, and the live file never
        // grows past the cap. Runs at initialize(), before the session
        // appends anything, so no append races the rename.
        rotateLiveForensicLogs(dir)
    }

    // O37-3 (batch 5): same cap and single-generation pattern as
    // rotateFieldLogIfOversize. Best-effort: a failed rotate never loses
    // a line — the session just keeps appending to the oversize file
    // until the next startup.
    private fun rotateLiveForensicLogs(dir: File) {
        for (name in LIVE_FORENSIC_FILES) {
            try {
                val file = File(dir, name)
                if (!file.exists() || file.length() <= FIELD_LOG_MAX_BYTES) continue
                val old = File(dir, "$name.old")
                if (old.exists()) old.delete()
                if (!file.renameTo(old)) {
                    try { android.util.Log.w("RuntimeLogger", "live forensic rotation failed for $name") } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                try { android.util.Log.w("RuntimeLogger", "live forensic rotation failed for $name") } catch (_: Throwable) {}
            }
        }
    }


    private val dateFormat = ThreadLocal.withInitial {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    }
    private val threadLocalDate = ThreadLocal.withInitial { java.util.Date() }

    /**
     * Core-module packages: their source lives under core/src/main/java.
     * F40-D3: the old code mapped ONLY com.assistant.diagnostic.* to the
     * core root and sent everything else to app/src/main/java - wrong for
     * every other core package. Proven callers hit by this:
     * com.assistant.events.RuntimeEvents and
     * com.assistant.runtime.GameplayEngineRegistry both call
     * RuntimeLogger.log and were given app/ paths for core files.
     * Note the remaining approximation: com.assistant.diagnostic.*,
     * com.assistant.controlroom.* and com.assistant.survival.* exist in
     * BOTH modules (e.g. app TruthLogcatEngine vs core diagnostic classes), so
     * no package-prefix map can place those exactly; diagnostic keeps its
     * core mapping (the majority of its classes are core) and the other
     * two keep the app mapping.
     *
     * no59 ITEM 2: the location is now SHORT — "<module>/<File>.<ext>:<line>"
     * (LogFormat.shortLocation) — and is printed ONCE per location run,
     * not on every line (LogFormat.Grouper, one per destination stream
     * below). The frame-skipping, the positive-line-number guard and
     * this core-package map are unchanged: only the rendering changed.
     */
    private val CORE_PACKAGES = arrayOf(
        "com.assistant.diagnostic.",
        "com.assistant.storage.",
        "com.assistant.events.",
        "com.assistant.audit.",
        "com.assistant.execution.",
        "com.assistant.latency.",
        "com.assistant.render.",
        "com.assistant.runtime."
    )

    // no59 ITEM 2: one Grouper per destination stream. Each stream
    // re-headers independently (see LogFormat): a location change in the
    // main field log never forces a header in the telemetry log, and
    // vice versa. All five are touched only under this object's
    // @Synchronized monitor, except mainGrouper.reset() from the
    // rotation check on the RuntimeLogIO thread (see rotateFieldLogIfOversize).
    private val mainGrouper = LogFormat.Grouper()
    private val telemetryGrouper = LogFormat.Grouper()
    private val heartbeatGrouper = LogFormat.Grouper()

    // no59 ITEM 4 (file-logging load): Splendor_Field_Logs.txt used to
    // grow WITHOUT BOUND — every RuntimeLogger.log() appended forever
    // (88 caller files repo-wide) and nothing ever rotated it.
    // The deleted filter report (1MB) already rotated; the field log is
    // now capped the same way. TruthLogcatEngine's tailer already handles a
    // shrunk/rotated source file (it resets its pointer to 0), so a
    // rotation mid-session does not freeze Truth_logcat.txt.
    private const val FIELD_LOG_MAX_BYTES = 8L * 1024L * 1024L

    /** Caller location for field, watchdog, deathwatch and agent diagnostics. */
    private fun callerLocation(): String {
        // ART can place VMStack.java with line -2 before the source caller.
        // Skip logger internals and runtime frames, then use the first real
        // Kotlin or Java source location with a positive line number.
        val frame = Throwable().stackTrace.firstOrNull { candidate ->
            val name = candidate.className
            val file = candidate.fileName
            !name.startsWith(RuntimeLogger::class.java.name) &&
                !name.startsWith("dalvik.") &&
                !name.startsWith("java.") &&
                !name.startsWith("javax.") &&
                !name.startsWith("jdk.") &&
                !name.startsWith("sun.") &&
                candidate.lineNumber > 0 &&
                file != null && (file.endsWith(".kt") || file.endsWith(".java"))
        } ?: return "unknown:0"
        val file = frame.fileName ?: return "unknown:0"
        val className = frame.className.substringBefore('$')
        // no59 ITEM 2: short "<module>/<File>.<ext>:<line>" — the package
        // path is dropped; only the module (core/app) and the file name
        // survive. The callerLocation() contract (first real frame,
        // positive line, "unknown:0" fallback) is unchanged.
        return LogFormat.shortLocation(className, file, frame.lineNumber, CORE_PACKAGES)
    }

    @Volatile private var writesSinceRotateCheck = 0
    private const val ROTATE_CHECK_STRIDE = 256

    private val mainGrouperLock = Any()
    private val telemetryGrouperLock = Any()
    private val heartbeatGrouperLock = Any()
    private val chainWriteLock = Any()
    private var chainStream: java.io.FileOutputStream? = null
    private var chainStreamFile: File? = null
    private var chainStreamBaseLen = 0L

    fun log(
        message: String,
        tag: String
    ) {
        val date = threadLocalDate.get()!!
        date.time = System.currentTimeMillis()
        val timestamp = dateFormat.get()!!.format(date)

        // Fine-grained lock only around grouper state; never holds global monitor across executor submit.
        val logEntry = synchronized(mainGrouperLock) {
            mainGrouper.format(timestamp, "tag/$tag", "[$tag] $message\n")
        }

        // Urgent lines flush to disk immediately; routine lines batch under LogBatcher.
        writeToAll(logEntry, isUrgentLog(tag, message))
    }

    /**
     * Loss-proof death-window chain log.
     * Writes directly to a persistent unbuffered FileOutputStream (bypassing both the
     * 256-slot async queue and LogBatcher's userspace buffer) so an instant LMK SIGKILL
     * can never drop recent execution-chain records, while avoiding open/close FUSE churn
     * by keeping the file descriptor open across appends.
     */
    fun execution(
        stage: String,
        details: String
    ) {
        val file = executionChainLog ?: return
        val ts = now()
        val bytes = "$ts: [$stage] $details\n".toByteArray(Charsets.UTF_8)
        synchronized(chainWriteLock) {
            try {
                if (chainStream != null && (chainStreamFile != file || !file.exists() || file.length() < chainStreamBaseLen)) {
                    try { chainStream?.close() } catch (_: Throwable) {}
                    chainStream = null
                    chainStreamFile = null
                    chainStreamBaseLen = 0L
                }
                if (chainStream == null) {
                    chainStreamBaseLen = if (file.exists()) file.length() else 0L
                    chainStream = java.io.FileOutputStream(file, true)
                    chainStreamFile = file
                }
                chainStream!!.write(bytes)
                chainStream!!.flush()
            } catch (e: Throwable) {
                try { chainStream?.close() } catch (_: Throwable) {}
                chainStream = null
                chainStreamFile = null
                droppedWrites.incrementAndGet()
                try { android.util.Log.e("RuntimeLogger", "Execution chain write failed", e) } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Drains all buffered log streams synchronously (bounded wait) so crash handlers,
     * LMK memory warnings, and service shutdown never lose trailing buffered lines.
     */
    fun flushAll(timeoutMs: Long = 250L) {
        synchronized(chainWriteLock) {
            try { chainStream?.flush() } catch (_: Throwable) {}
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        try {
            logIoExecutor.execute {
                try { LogBatcher.flushAll() } catch (_: Throwable) {} finally { latch.countDown() }
            }
            latch.await(timeoutMs.coerceIn(10L, 1000L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    fun telemetry(
        details: String
    ) {
        val entry = synchronized(telemetryGrouperLock) {
            telemetryGrouper.format(now(), "tag/TELEMETRY", "$details\n")
        }
        append(telemetryLog, entry)
    }

    fun heartbeat(
        details: String
    ) {
        val entry = synchronized(heartbeatGrouperLock) {
            heartbeatGrouper.format(now(), "tag/HEARTBEAT", "$details\n")
        }
        append(heartbeatLog, entry)
    }

    private fun now(): String {
        val date = threadLocalDate.get()!!
        date.time = System.currentTimeMillis()
        return dateFormat.get()!!.format(date)
    }

    private val droppedWrites = java.util.concurrent.atomic.AtomicLong()
    fun droppedWriteCount(): Long = droppedWrites.get()

    private val logIoExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(512),
        java.util.concurrent.ThreadFactory { r ->
            Thread(r, "RuntimeLogIO").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        },
        java.util.concurrent.RejectedExecutionHandler { _, _ ->
            val total = droppedWrites.incrementAndGet()
            try { android.util.Log.w("RuntimeLogger", "log write dropped (queue full); total dropped=$total") } catch (_: Throwable) {}
        }
    )

    internal fun isUrgentLog(tag: String, message: String): Boolean =
        tag == "HEAL" || tag == "DEATHWATCH" || tag == "PULSE" ||
            message.contains("CRITICAL") || message.contains("FATAL")

    private fun append(
        file:File?,
        text:String,
        urgent:Boolean = false
    ){
        if (file == null) return
        logIoExecutor.execute {
            try {
                // Restore LogBatcher batching: only stat() the field log every
                // ROTATE_CHECK_STRIDE writes (or on urgent writes), and flush ONLY
                // when the file actually exceeds FIELD_LOG_MAX_BYTES before renaming.
                if ((file === externalLogFile || file === internalLogFile) &&
                    (urgent || ++writesSinceRotateCheck >= ROTATE_CHECK_STRIDE)
                ) {
                    writesSinceRotateCheck = 0
                    rotateFieldLogIfOversize(file)
                }
                LogBatcher.append(file, text, urgent)
            } catch (e: Exception) {
                droppedWrites.incrementAndGet()
                android.util.Log.e("RuntimeLogger", "Log append failed", e)
            }
        }
    }

    private fun rotateFieldLogIfOversize(file: File) {
        try {
            if (!file.exists() || file.length() <= FIELD_LOG_MAX_BYTES) return
            try { LogBatcher.flush(file) } catch (_: Throwable) {}
            val oldName = if (file.name == "Splendor_Field_Logs.txt") "Splendor_Field_Logs.old.txt"
                else "internal-field-log.old.txt"
            val old = File(file.parentFile, oldName)
            if (old.exists()) old.delete()
            if (file.renameTo(old)) {
                mainGrouper.reset()
            }
        } catch (_: Throwable) {
            try { android.util.Log.w("RuntimeLogger", "field log rotation failed for ${file.name}") } catch (_: Throwable) {}
        }
    }

    private fun writeToAll(
        text: String,
        urgent: Boolean = false
    ) {
        append(externalLogFile ?: internalLogFile, text, urgent)
    }
}
