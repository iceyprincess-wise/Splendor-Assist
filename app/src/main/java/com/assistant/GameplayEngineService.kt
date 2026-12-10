package com.assistant

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.diagnostic.notification.NodeNotificationHub

class GameplayEngineService : Service() {

    // Heartbeat for the watchdog. LIGHTWEIGHT-2E2: the performance
    // service is deleted; this service now owns the surviving
    // :survival work (watchdog heartbeat + AccessibilitySurvivalEngine).
    // PHASE-3-CUT-1 removed the 9 re-homed engine starts (see onCreate).
    private val healthHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val healthHeartbeat = object : Runnable {
        override fun run() {
            try {
                com.assistant.diagnostic.registry.AdapterHealthRegistry.update(
                    com.assistant.diagnostic.registry.AdapterHealthSnapshot(
                        adapterName = "gameplay_engine",
                        status = "ACTIVE",
                        lastHeartbeat = System.currentTimeMillis(),
                        errorCount = 0,
                        recoveryCount = 0,
                        details = "service alive"
                    )
                )
            } catch (_: Throwable) {}
            healthHandler.postDelayed(this, 10000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        RuntimeLogger.log("GameplayEngineService started (Consolidated domain)", "ENGINE")

        NodeNotificationHub.attach(this, "gameplay_engine")
        com.assistant.diagnostic.registry.AdapterHealthRegistry.initialize(this)
        healthHandler.post(healthHeartbeat)

        // IGNITE CONSOLIDATED GAMEPLAY ENGINES & STATE STORES
        // PHASE-3-CUT-1: the :survival contributor warm
        // (AppContributorRegistration.ensureRegistered()) is removed.
        // GameplayEngineRegistry is per-process and collect() has
        // exactly one caller, RuntimeDecisionLoop (main); warming the
        // :survival copy served no reader. Registration still runs in
        // main via OverlayService / RuntimeSelfHealEngine.
        try {
            AccessibilitySurvivalEngine.getInstance(this).protect()
        } catch (t: Throwable) {
            RuntimeLogger.log("CRITICAL: AccessibilitySurvivalEngine.protect failed: ${t.message}", "ENGINE_FAULT")
        }

        // PHASE-3-CUT-1: all 9 re-homed starts removed (MachineLedger,
        // TouchQualityEngine, ActionWindowEngine, MemoryMonitorEngine,
        // InputPriorityEngine, InputThermalEliminatorEngine,
        // InputVsyncEliminatorEngine, OomAdaptiveThrottleEngine,
        // PerformanceScheduler). Verified live at HEAD 14cc9871:
        // AdapterSignalBus is in-process only, so their :survival
        // publishes had zero live main-process readers (only diagnostic
        // dumps + comments). The old comment's PerformanceScheduler
        // "live readers" claim is refuted — RuntimeSelfHealEngine reads
        // the MAIN bus copy (battery there is always -1) and
        // GlobalCrashHandler only lists it diagnostically; the
        // ActionWindowEngine "live reader is ConnectionHealEngine"
        // claim is refuted too (that file is deleted). Main's
        // MemoryCaptureGateEngine is fed by App.kt onTrimMemory (Pulse).
        // Engine files are kept; only the starts (and matching stops)
        // are removed. WatchdogAdapterService is untouched.

        RuntimeLogger.log("Gameplay domain ignited", "ENGINE")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // O37-2 (batch 5): cleanup first, the super call last — the
        // old order called super first, so detach()/stopForeground ran
        // after the service was already destroyed (WatchdogAdapterService
        // already had the correct order; this unifies the three).
        healthHandler.removeCallbacksAndMessages(null)
        // PHASE-3-CUT-1: the 9 re-homed engines are no longer started
        // here, so there is nothing to stop. (Each stop() was a safe
        // no-op on a never-started engine; the calls are removed with
        // the starts rather than left as dead lifecycle code.)
        try { AccessibilitySurvivalEngine.getInstance(this).release() } catch (_: Throwable) {}
        NodeNotificationHub.detach(this, "gameplay_engine")
        RuntimeLogger.log("GameplayEngineService destroyed", "ENGINE")
        super.onDestroy()
    }
}
