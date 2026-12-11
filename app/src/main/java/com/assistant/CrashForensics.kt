package com.assistant

// F49_PATCH_V1

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.assistant.storage.SplendorStorageRoot
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

/** Fixed-size, primitive-only breadcrumbs and low-rate watchdog for crash forensics. */
object CrashForensics {
    private const val CAPACITY = 200
    private const val WATCHDOG_MS = 15000L
    private const val CHECK_MS = 15000L
    private const val REPORT_MAX_BYTES = 512L * 1024L
    private const val CAPTURE = 1
    private const val VISION = 2
    private const val ENGINE = 3
    private const val OVERLAY = 4
    private const val REPORT_NAME = "SplendorHealLog.txt"
    private val lock = Any()
    private val ioLock = Any()
    private val times = LongArray(CAPACITY)
    private val stages = IntArray(CAPACITY)
    private val details = LongArray(CAPACITY)
    private val locations = Array(CAPACITY) { "unknown:0" }

    private val beats = LongArray(5)
    private fun nativeBreadcrumbText(): String = synchronized(lock) {
        try { NativeBridge.nativeBreadcrumbDump() } catch (_: Throwable) { "" }
    }
    private val reported = LongArray(5)
    private val cursor = AtomicLong(0L)
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    @Volatile private var engineStage = 0
    @Volatile private var installed = false
    @Volatile private var monitorThread: HandlerThread? = null
    @Volatile private var monitorHandler: Handler? = null
    private val monitor = object : Runnable {
        override fun run() {
            try {
                // Only detect and log real loop stalls; never dump 200 lines + fsync
                // every 10s on the UI thread during healthy gameplay.
                checkStalls(System.currentTimeMillis())
            } catch (t: Throwable) { android.util.Log.e("CrashForensics", "monitor tick failed", t) }
            monitorHandler?.postDelayed(this, CHECK_MS)
        }
    }

    /** Hot-path safe: zero stack unwinding, zero per-frame allocations. */
    @JvmStatic
    @JvmOverloads
    fun mark(stage: Int, loop: Int, detail: Long = 0L, source: String? = null) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val n = cursor.getAndIncrement()
            val slot = (n % CAPACITY).toInt()
            times[slot] = now
            stages[slot] = stage
            details[slot] = detail
            locations[slot] = source ?: stageName(stage)
            if (loop in CAPTURE..OVERLAY) beats[loop] = now
        }
    }

    @JvmStatic
    fun setCaptureSize(width: Int, height: Int) {
        captureWidth = width
        captureHeight = height
    }

    @JvmStatic
    fun setEngineStage(stage: Int) {
        engineStage = stage
    }

    @JvmStatic
    fun install() {
        if (installed) return
        installed = true
        try {
            val thread = HandlerThread("CrashForensics-Watchdog", Process.THREAD_PRIORITY_BACKGROUND).apply {
                isDaemon = true
                start()
            }
            monitorThread = thread
            val h = Handler(thread.looper)
            monitorHandler = h
            h.postDelayed(monitor, CHECK_MS)
        } catch (t: Throwable) {
            installed = false
            android.util.Log.e("CrashForensics", "CrashForensics thread start failed", t)
        }
    }

    /** Called before the platform handler, while the VM can still write a report. */
    @JvmStatic
    @Suppress("DEPRECATION")
    fun onUncaught(thread: Thread, error: Throwable) {
        try {
            val trace = java.io.StringWriter()
            error.printStackTrace(java.io.PrintWriter(trace))
            appendReport(
                "[DEATH] uncaught thread=${thread.name} id=${thread.id} " +
                    "${error.javaClass.name}: ${error.message} throwSite=${throwLocation(error)}\n" +
                    "capture=${captureWidth}x${captureHeight} engineStage=${stageName(engineStage)}\n" +
                    trace.toString() + snapshotText() + "\n--- NATIVE BREADCRUMBS ---\n" + nativeBreadcrumbText(),
                syncDisk = true
            )
        } catch (t: Throwable) { android.util.Log.e("CrashForensics", "onUncaught report failed, crash evidence lost", t) }
    }

    /** Resolve JVM frames to an app/core repository-relative path and source line. */
    private fun frameLocation(frame: StackTraceElement): String {
        val file = frame.fileName ?: "Unknown.kt"
        val className = frame.className.substringBefore('$')
        val pkg = className.substringBeforeLast('.', "").replace('.', '/')
        val root = if (className.startsWith("com.assistant.diagnostic."))
            "core/src/main/java" else "app/src/main/java"
        return "$root/$pkg/$file:${frame.lineNumber}"
    }

    private fun sourceFromCurrentStack(): String {
        val frame = Thread.currentThread().stackTrace.firstOrNull {
            it.className != Thread::class.java.name &&
                it.className != CrashForensics::class.java.name &&
                !it.className.startsWith("java.lang.Thread") &&
                it.className != "dalvik.system.VMStack" &&
                !it.className.startsWith("dalvik.system.") &&
                it.lineNumber > 0
        }
        return if (frame == null) "unknown:0" else frameLocation(frame)
    }

    @JvmStatic
    fun currentLocation(): String = sourceFromCurrentStack()

    @JvmStatic
    fun throwLocation(error: Throwable): String {
        val frame = error.stackTrace.firstOrNull { it.lineNumber > 0 }
        return if (frame == null) "unknown:0" else frameLocation(frame)
    }

    /** JNI callback for the first native vision frame only. */
    @JvmStatic
    fun nativeBreadcrumb(source: String, line: Int, phase: String) {
        try {
            val relative = if (source.contains("/app/src/main/cpp/"))
                source.substringAfter("/app/src/main/cpp/") else source.substringAfterLast('/')
            mark(4, VISION, line.toLong(), "app/src/main/cpp/$relative:$line native=$phase")
        } catch (t: Throwable) { android.util.Log.e("CrashForensics", "nativeBreadcrumb failed", t) }
    }

    /** A restarted survivor records the OS death verdict; previous snapshots remain in this log. */
    @JvmStatic
    fun reportDetectedDeath(process: String, pid: String, verdict: String) {
        try {
            appendReport(
                "[DEATH DETECTED] process=$process pid=$pid verdict=$verdict source=${sourceFromCurrentStack()} " +
                    "capture=${captureWidth}x$captureHeight engineStage=${stageName(engineStage)}\n" + snapshotText(),
                syncDisk = true
            )
        } catch (t: Throwable) { android.util.Log.e("CrashForensics", "reportDetectedDeath failed, death verdict lost", t) }
    }

    private fun checkStalls(now: Long) {
        val labels = arrayOf("", "CAPTURE", "VISION", "ENGINE", "OVERLAY")
        for (loop in CAPTURE..OVERLAY) {
            val beat: Long
            synchronized(lock) { beat = beats[loop] }
            if (beat > 0L && now - beat > WATCHDOG_MS && reported[loop] != beat) {
                reported[loop] = beat
                appendReport(
                    "[STALLED] loop=${labels[loop]} heartbeatAgeMs=${now - beat} " +
                        "thresholdMs=$WATCHDOG_MS capture=${captureWidth}x$captureHeight " +
                        "engineStage=${stageName(engineStage)} action=report-only\n" + snapshotText(),
                    syncDisk = false
                )
            }
        }
    }

    /** Snapshot formatting and disk I/O happen only on the watchdog/crash path. */
    private fun snapshotText(): String {
        val out = StringBuilder(4096)
        synchronized(lock) {
            val end = cursor.get()
            val start = (end - CAPACITY).coerceAtLeast(0L)
            out.append("--- BREADCRUMBS oldest-first-window count=").append(end - start).append(" ---\n")
            var n = start
            while (n < end) {
                val slot = (n % CAPACITY).toInt()
                val time = times[slot]
                if (time > 0L) out.append(time).append(" ").append(stageName(stages[slot]))
                    .append(" source=").append(locations[slot])
                    .append(" detail=").append(details[slot]).append('\n')
                n++
            }
            out.append("--- LOOP HEARTBEATS ---\n")
            out.append("capture=").append(beats[CAPTURE]).append(" vision=").append(beats[VISION])
                .append(" engine=").append(beats[ENGINE]).append(" overlay=").append(beats[OVERLAY]).append('\n')
        }
        return out.toString()
    }

    private fun rotateIfOversize(file: File) {
        try {
            if (file.exists() && file.length() > REPORT_MAX_BYTES) {
                val old = File(file.parentFile, "$REPORT_NAME.1")
                if (old.exists()) old.delete()
                file.renameTo(old)
            }
        } catch (_: Throwable) { }
    }

    private fun appendReport(text: String, syncDisk: Boolean) {
        val file = try { SplendorStorageRoot.file(REPORT_NAME) } catch (t: Throwable) { android.util.Log.e("CrashForensics", "appendReport storage lookup failed, report dropped", t); return }
        synchronized(ioLock) {
            try {
                rotateIfOversize(file)
                FileOutputStream(file, true).use { stream ->
                    stream.write(("\n" + text).toByteArray(Charsets.UTF_8))
                    stream.flush()
                    if (syncDisk) {
                        try { stream.fd.sync() } catch (t: Throwable) { android.util.Log.e("CrashForensics", "report fsync failed", t) }
                    }
                }
            } catch (t: Throwable) { android.util.Log.e("CrashForensics", "appendReport failed, death evidence lost", t) }
        }
    }

    private fun stageName(stage: Int): String = when (stage) {
        1 -> "OVERLAY_START"
        2 -> "CAPTURE_IMAGE"
        3 -> "VISION_NORMALIZE"
        4 -> "VISION_CORE"
        5 -> "ENGINE_FRAME_ASSEMBLY"
        6 -> "ENGINE_DECISION_LOOP"
        7 -> "CAPTURE_SIZE"
        else -> "STAGE_$stage"
    }
}
