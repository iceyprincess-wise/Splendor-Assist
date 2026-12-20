package com.assistant.render

import android.view.Choreographer
import com.assistant.diagnostic.RuntimeLogger

object ChoreographerRenderLoop : Choreographer.FrameCallback {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ChoreographerRenderLoop")
    // CRL-D3: lifecycle flags are @Volatile — postUpdate is provably called
    // from a background thread (OverlayService.processBitmapForOCR, :1099),
    // while start/stop/doFrame run on the main thread, so the flags must be
    // visible across threads even if a future caller stops from a worker.
    @Volatile
    private var choreographer: Choreographer? = null
    private val pendingUpdates = mutableListOf<() -> Unit>()
    @Volatile
    private var isRunning = false
    @Volatile
    private var frameScheduled = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Synchronized
    fun start() {
        if (isRunning) return
        choreographer = Choreographer.getInstance()
        isRunning = true
        val hasPending = synchronized(pendingUpdates) { pendingUpdates.isNotEmpty() }
        if (hasPending && !frameScheduled) {
            frameScheduled = true
            choreographer?.postFrameCallback(this)
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        frameScheduled = false
        choreographer?.removeFrameCallback(this)
        choreographer = null
        synchronized(pendingUpdates) { pendingUpdates.clear() }
    }

    fun postUpdate(update: () -> Unit) {
        val shouldSchedule = synchronized(pendingUpdates) {
            pendingUpdates.add(update)
            if (isRunning && !frameScheduled) {
                frameScheduled = true
                true
            } else {
                false
            }
        }
        if (shouldSchedule) {
            val ch = choreographer
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                ch?.postFrameCallback(this)
            } else {
                mainHandler.post {
                    if (isRunning) choreographer?.postFrameCallback(this)
                }
            }
        }
    }

    override fun doFrame(_frameTimeNanos: Long) {
        if (!isRunning) {
            frameScheduled = false
            return
        }
        val updatesToRun = synchronized(pendingUpdates) {
            frameScheduled = false
            if (pendingUpdates.isEmpty()) emptyList()
            else {
                val copy = pendingUpdates.toList()
                pendingUpdates.clear()
                copy
            }
        }
        for (update in updatesToRun) {
            try {
                update()
            } catch (e: Throwable) {
                try {
                    RuntimeLogger.log("ChoreographerRenderLoop dropped failing overlay update: ${e.javaClass.simpleName}: ${e.message}", "ChoreographerRenderLoop")
                } catch (_: Throwable) {
                }
            }
        }
        // Re-schedule ONLY if new updates arrived while running this batch.
        val scheduleAgain = synchronized(pendingUpdates) {
            if (isRunning && pendingUpdates.isNotEmpty() && !frameScheduled) {
                frameScheduled = true
                true
            } else {
                false
            }
        }
        if (scheduleAgain) {
            choreographer?.postFrameCallback(this)
        }
    }
}
