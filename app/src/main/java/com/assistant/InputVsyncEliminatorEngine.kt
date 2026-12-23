package com.assistant






















import android.os.Handler


import android.os.Looper




import android.os.Process
import android.os.SystemClock

import android.view.Choreographer

import com.assistant.diagnostic.AdapterSignalBus
import com.assistant.diagnostic.RuntimeLogger






























object InputVsyncEliminatorEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "InputVsyncEliminatorEngine")

    @Volatile private var running = false
    @Volatile var lastFrameDelayMs = 0L; private set

    // Phase I (I-3): same D18 class as InputLatencyEngine (no68) — stop()
    // only cleared the flag, so a restart within the 1s re-post window let
    // the pending runnable fire after the new start() and reschedule
    // itself, leaving two runnables cycling. Keep the handler + runnable
    // so stop() can remove the pending callback.
    private val handler = Handler(Looper.getMainLooper())
    private var checkRunnable: Runnable? = null

    fun start() {
        if (running) return
        running = true

        val checkIntervalMs = 1000L

        val runnable = object : Runnable {
            override fun run() {
                if (!running) return
                
                val startMs = SystemClock.elapsedRealtime()
                try {
                    Choreographer.getInstance().postFrameCallback {
                        if (!running) return@postFrameCallback
                        
                        val callbackMs = SystemClock.elapsedRealtime()
                        val delay = callbackMs - startMs
                        lastFrameDelayMs = delay
                        
                        // CONDITIONLESS ACTIVE MITIGATION:
                        // If frame callback is delayed by > 66ms (1 frame at 15fps)
                        if (delay > 66L) {
                            AdapterSignalBus.publishInput("VSYNC_STARVATION", delay)
                            // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted —
                            // the publishDeviceInput mirror is gone with it.
                            // Force boost main thread priority to clear compositor backlog
                            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Throwable) {}
                        } else {
                            AdapterSignalBus.publishInput("VSYNC_OK", delay)
                            // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted —
                            // the publishDeviceInput mirror is gone with it.
                        }
                    }
                } catch (_: Throwable) {}
                
                if (running) {
                    handler.postDelayed(this, checkIntervalMs)
                }
            }
        }
        
        checkRunnable = runnable
        handler.post(runnable)
        RuntimeLogger.log("InputVsyncEliminatorEngine started (Hardworking Eliminator Mode)", "INPUT")
    }

    fun stop() {
        running = false
        // Phase I (I-3): remove the pending re-post so it cannot fire
        // after a restart and reschedule a second cycle. Null-guarded:
        // removeCallbacks(null) would clear the whole main queue.
        val r = checkRunnable
        if (r != null) {
            try { handler.removeCallbacks(r) } catch (_: Throwable) {}
        }
        checkRunnable = null
    }
}

/* ========
OomAdaptiveThrottleEngine
======== */
/**
 * OomAdaptiveThrottleEngine — HARDWORKING ELIMINATOR & BOOSTER for HyperOS OOM/Cgroup throttling.
 *
 * Upgraded for eFootball 2027 (15fps/30fps target on Helio G81-Ultra).
 * HyperOS aggressively throttles apps via cgroups and OOM adj adjustments during fast gameplay.
 * A 3-second polling delay causes up to 45 frames of input lag at 15fps.
 *
 * This engine now:
 * 1. Polls every 500ms for instant detection of HyperOS throttling.
 * 2. Conditionlessly forces THREAD_PRIORITY_URGENT_AUDIO (-19) every cycle to fight silent cgroup throttling.
 * 3. Triggers OOM_HOSTILE at adj >= 10 (ultra-aggressive threshold).
 * 4. Signals the Queen Bee (SmartAssist) to drop non-essential UI work when hostile.
 */
