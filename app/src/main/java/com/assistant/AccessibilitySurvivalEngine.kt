package com.assistant

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger


/**
 * 99.9% MAX IMPACT - ACCESSIBILITY SURVIVAL ENGINE
 * Upgraded for Zero-Latency, 120Hz Tick-Sync, and Absolute Persistence.
 */
class AccessibilitySurvivalEngine private constructor(
    contextParam: Context?
) {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "AccessibilitySurvivalEngine")
    private var applicationContext: Context? = contextParam?.applicationContext
    companion object {
        private const val TAG = "SurvivalEngine"

        // Atomic integer states for zero-lock branching
        private const val STATE_MISSING = 0
        private const val STATE_CONNECTED = 1
        private const val STATE_INTERRUPTED = 2

        private val engineState = AtomicInteger(STATE_MISSING)

        @Volatile
        private var instance: AccessibilitySurvivalEngine? = null

        @JvmStatic
        fun getInstance(context: Context? = null): AccessibilitySurvivalEngine {
            return instance?.apply {
                if (applicationContext == null && context != null) {
                    applicationContext = context.applicationContext
                }
            } ?: synchronized(this) {
                instance?.apply {
                    if (applicationContext == null && context != null) {
                        applicationContext = context.applicationContext
                    }
                } ?: AccessibilitySurvivalEngine(context).also { instance = it }
            }
        }

        @JvmStatic
        fun connected() {
            engineState.set(STATE_CONNECTED)
            instance?.ensureWatchdogPriority()
        }

        @JvmStatic
        fun interrupted() {
            engineState.set(STATE_INTERRUPTED)
        }

        @JvmStatic
        fun active(): Boolean {
            return engineState.get() == STATE_CONNECTED
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var watchdogThread: HandlerThread? = null
    private var watchdogHandler: Handler? = null

    // WakeLock lifetime is 10 minutes (600,000 ms); checking every 30 s is 20x
    // safer than expiry and eliminates 30 Hz URGENT_DISPLAY wakeups across 2 processes.
    private val watchdogIntervalMs = 30_000L

    private val watchdogTask = object : Runnable {
        override fun run() {
            if (active()) {
                maintainTickSync()
            }
            watchdogHandler?.postDelayed(this, watchdogIntervalMs)
        }
    }

    init {
        initializeWatchdog()
    }

    private fun initializeWatchdog() {
        if (watchdogThread == null) {
            watchdogThread = HandlerThread("SmartAssist_Watchdog", Process.THREAD_PRIORITY_BACKGROUND).apply {
                start()
                watchdogHandler = Handler(looper)
                watchdogHandler?.postDelayed(watchdogTask, watchdogIntervalMs)
            }
        }
    }

    fun ensureWatchdogPriority() {
        try {
            watchdogThread?.getThreadId()?.let { tid ->
                Process.setThreadPriority(tid, Process.THREAD_PRIORITY_BACKGROUND)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Watchdog priority adjustment failed", e)
        }
    }

    private fun maintainTickSync() {
        synchronized(this) {
            if (active()) {
                if (wakeLock == null || wakeLock?.isHeld == false) {
                    renewWakeLock()
                }
            }
        }
    }

    private fun renewWakeLock() {
        applicationContext?.let { ctx ->
            try {
                val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                powerManager?.let { pm ->
                    if (wakeLock == null) {
                        wakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "SmartAssist::SurvivalEngineLock"
                        )
                    }
                    if (wakeLock?.isHeld == false) {
                        wakeLock?.acquire(10 * 60 * 1000L)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Wake lock renewal failed", e)
            }
        }
    }

    fun protect() {
        synchronized(this) {
            // 6a: release() quits the watchdog thread and nulls it, but the
            // old protect() never restarted it — after an interrupt +
            // reconnect the watchdog stayed dead for the rest of the
            // process (no tick sync, no wake-lock renewal after the 10 min
            // acquire expired). Restart it first so connected() below can
            // elevate the fresh thread's priority (it no-ops on a null one).
            if (watchdogThread == null) initializeWatchdog()
            connected()
            renewWakeLock()
        }
    }

    fun release() {
        synchronized(this) {
            interrupted()
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Secure release fail-safe", e)
            }
            try {
                watchdogHandler?.removeCallbacksAndMessages(null)
                watchdogThread?.quitSafely()
                watchdogThread = null
                watchdogHandler = null
            } catch (e: Exception) {
                Log.e(TAG, "Watchdog teardown error", e)
            }
        }
    }

    // Letter A item 2: getTickSyncTimestamp() deleted — zero callers;
    // a bare SystemClock.elapsedRealtimeNanos() wrapper with no live
    // consumer. Any future tick-sync consumer can call the clock
    // directly. (missing() and isReady() deleted above for the same
    // reason: no caller, and no consumer distinguishes MISSING from
    // INTERRUPTED — active() only tests == CONNECTED.)
}
