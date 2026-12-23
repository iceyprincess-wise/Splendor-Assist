package com.assistant

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.SystemClock
import com.assistant.diagnostic.RuntimeLogger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Public Android OS API bridge (API 26–36) for 4 GB Redmi 15C / HyperOS stability:
 *  - API 29+ PowerManager.addThermalStatusListener: zero-polling OS thermal callback
 *    that throttles capture cadence & sheds non-critical work before thermal throttling
 *    drops eFootball frames.
 *  - API 31+ PerformanceHintManager (ADPF): optional fail-open hint session attached to
 *    the dedicated Splendor-Vision worker thread so Android schedules our short vision
 *    bursts cleanly without starving eFootball's RenderThread.
 *  - API 26+ Debug.getPss() / ActivityManager.getMemoryInfo: lazy (3 s cached) real
 *    on-device RAM budget telemetry.
 */
object OsThermalAndPerformanceBridge {

    private const val TARGET_VISION_WORK_NANOS = 12_000_000L // 12 ms target vision budget
    private const val TELEMETRY_REFRESH_MS = 3_000L

    data class BudgetSnapshot(
        val thermalStatus: Int = 0,
        val thermalLabel: String = "NONE",
        val adpfActive: Boolean = false,
        val pssMb: Long = 0L,
        val availMb: Long = 0L,
        val lastVisionMs: Float = 0f
    )

    private val installed = AtomicBoolean(false)
    private val thermalStatusCode = AtomicInteger(0)
    private val adpfAttached = AtomicBoolean(false)
    private val lastTelemetryRefreshMs = AtomicLong(0L)

    @Volatile private var appContext: Context? = null
    @Volatile private var powerManager: PowerManager? = null
    @Volatile private var thermalListener: Any? = null
    @Volatile private var hintSession: Any? = null
    @Volatile private var cachedPssMb: Long = 0L
    @Volatile private var cachedAvailMb: Long = 0L
    @Volatile private var lastVisionDurationMs: Float = 0f

    private val callbackExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "Splendor-OsHints").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        appContext = appCtx

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val pm = appCtx.getSystemService(PowerManager::class.java)
                powerManager = pm
                if (pm != null) {
                    val initial = pm.currentThermalStatus
                    applyThermalStatus(initial)
                    val listener = PowerManager.OnThermalStatusChangedListener { status ->
                        applyThermalStatus(status)
                    }
                    pm.addThermalStatusListener(callbackExecutor, listener)
                    thermalListener = listener
                    RuntimeLogger.log(
                        "OS_THERMAL_LISTENER installed (API ${Build.VERSION.SDK_INT}) initial=${thermalLabel(initial)}",
                        "GOVERNOR"
                    )
                }
            } catch (t: Throwable) {
                RuntimeLogger.log("OS_THERMAL_LISTENER unavailable: ${t.message}", "GOVERNOR")
            }
        }
    }

    /**
     * Attaches an optional API 31+ ADPF PerformanceHintManager.Session to the
     * dedicated single-thread vision worker TID. Fail-open on devices/ROMs where
     * ADPF hint sessions are unsupported (returns null).
     */
    fun attachVisionThread(tid: Int) {
        if (tid <= 0 || adpfAttached.get()) return
        val ctx = appContext ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!adpfAttached.compareAndSet(false, true)) return
        try {
            val phm = ctx.getSystemService(PerformanceHintManager::class.java)
            val session = phm?.createHintSession(intArrayOf(tid), TARGET_VISION_WORK_NANOS)
            if (session != null) {
                hintSession = session
                RuntimeLogger.log("ADPF_HINT_SESSION attached tid=$tid targetMs=12", "GOVERNOR")
            } else {
                adpfAttached.set(false)
            }
        } catch (t: Throwable) {
            adpfAttached.set(false)
            RuntimeLogger.log("ADPF_HINT_SESSION unavailable: ${t.message}", "GOVERNOR")
        }
    }

    /** Reports actual vision frame work duration to ADPF (API 31+) and updates telemetry. */
    fun reportVisionWorkNanos(durationNanos: Long) {
        if (durationNanos <= 0L) return
        lastVisionDurationMs = durationNanos / 1_000_000f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val session = hintSession as? PerformanceHintManager.Session ?: return
            try {
                session.reportActualWorkDuration(durationNanos.coerceAtLeast(100_000L))
            } catch (_: Throwable) { }
        }
    }

    fun applyThermalStatus(status: Int) {
        val clamped = status.coerceAtLeast(0)
        val prev = thermalStatusCode.getAndSet(clamped)
        GameCoexistenceGovernor.onOsThermalStatusChanged(clamped)
        MemoryCaptureGateEngine.onOsThermalStatusChanged(clamped)
        if (clamped != prev && clamped >= 2) {
            try {
                RuntimeLogger.log(
                    "OS_THERMAL_TRANSITION ${thermalLabel(prev)} -> ${thermalLabel(clamped)}",
                    "GOVERNOR"
                )
            } catch (_: Throwable) { }
        }
    }

    fun currentThermalStatus(): Int = thermalStatusCode.get()

    fun thermalLabel(status: Int = thermalStatusCode.get()): String = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "LVL_$status"
    }

    fun snapshot(): BudgetSnapshot {
        val now = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.currentTimeMillis() }
        val prev = lastTelemetryRefreshMs.get()
        if (now - prev >= TELEMETRY_REFRESH_MS && lastTelemetryRefreshMs.compareAndSet(prev, now)) {
            try {
                cachedPssMb = Debug.getPss() / 1024L
            } catch (_: Throwable) { }
            try {
                val am = appContext?.getSystemService(ActivityManager::class.java)
                if (am != null) {
                    val mi = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(mi)
                    cachedAvailMb = mi.availMem / (1024L * 1024L)
                }
            } catch (_: Throwable) { }
        }
        val status = thermalStatusCode.get()
        return BudgetSnapshot(
            thermalStatus = status,
            thermalLabel = thermalLabel(status),
            adpfActive = hintSession != null,
            pssMb = cachedPssMb,
            availMb = cachedAvailMb,
            lastVisionMs = lastVisionDurationMs
        )
    }

    fun uninstall() {
        if (!installed.compareAndSet(true, false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
                if (listener != null) {
                    powerManager?.removeThermalStatusListener(listener)
                }
            } catch (_: Throwable) { }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (hintSession as? PerformanceHintManager.Session)?.close()
            } catch (_: Throwable) { }
        }
        thermalListener = null
        hintSession = null
        adpfAttached.set(false)
        powerManager = null
    }

    internal fun resetForTest() {
        thermalStatusCode.set(0)
        cachedPssMb = 0L
        cachedAvailMb = 0L
        lastVisionDurationMs = 0f
        lastTelemetryRefreshMs.set(0L)
        GameCoexistenceGovernor.onOsThermalStatusChanged(0)
        MemoryCaptureGateEngine.onOsThermalStatusChanged(0)
    }
}
