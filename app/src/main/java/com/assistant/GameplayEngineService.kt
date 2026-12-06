package com.assistant

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import com.assistant.diagnostic.MachineLedger
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.diagnostic.notification.NodeNotificationHub

class GameplayEngineService : Service() {

    // Heartbeat for the watchdog. LIGHTWEIGHT-2E2: the performance
    // service is deleted; this service now owns its surviving starts.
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
        // SPLENDOR_F34_ERRORS: report registration failures loudly instead of swallowing.
        try {
            AppContributorRegistration.ensureRegistered()
        } catch (t: Throwable) {
            RuntimeLogger.log("CRITICAL: AppContributorRegistration.ensureRegistered failed: ${t.message}", "ENGINE_FAULT")
        }
        try {
            AccessibilitySurvivalEngine.getInstance(this).protect()
        } catch (t: Throwable) {
            RuntimeLogger.log("CRITICAL: AccessibilitySurvivalEngine.protect failed: ${t.message}", "ENGINE_FAULT")
        }

        // LIGHTWEIGHT-2E2: re-homed starts from the deleted
        // PerformanceEngineService (same :survival process, so no
        // process requirement changes). NetworkStateEngine,
        // DnsWarmupEngine and RadioKeepAliveEngine are NOT re-homed:
        // repo-wide search at 3c8a8eab PROVES zero live readers for
        // each (only the deleted service + already-deleted engines
        // referenced them), so they are deleted in this piece.
        // PerformanceScheduler IS re-homed: its battery/thermal bus
        // publishes are still read live (RuntimeSelfHealEngine,
        // GlobalCrashHandler) — deletion needs the bus-default +
        // self-heal-use verification, a stage-3 item.
        ignite({ MachineLedger.startMonitoring() }, "MachineLedger")
        ignite({ TouchQualityEngine.start() }, "TouchQualityEngine")
        ignite({ ActionWindowEngine.start() }, "ActionWindowEngine")
        ignite({ MemoryMonitorEngine.start(this) }, "MemoryMonitorEngine")
        ignite({ InputPriorityEngine.start() }, "InputPriorityEngine")
        ignite({ InputThermalEliminatorEngine.start(this) }, "InputThermalEliminatorEngine")
        ignite({ InputVsyncEliminatorEngine.start(this) }, "InputVsyncEliminatorEngine")
        ignite({ OomAdaptiveThrottleEngine.start() }, "OomAdaptiveThrottleEngine")
        ignite({ PerformanceScheduler.start(this) }, "PerformanceScheduler")

        RuntimeLogger.log("Gameplay domain ignited", "ENGINE")
    }

    // LIGHTWEIGHT-2E2: same helper shape as the deleted service's
    // ignite() — one place that counts a failure and logs it, so a
    // missed start is visible instead of silent.
    @Volatile private var engineStartFailures = 0
    private fun ignite(block: () -> Unit, name: String) {
        try {
            block()
        } catch (e: Throwable) {
            engineStartFailures++
            RuntimeLogger.log("ENGINE_FAULT: re-homed start failed ($name): " + e.message, "ENGINE_FAULT")
        }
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
        // LIGHTWEIGHT-2E2: stop the re-homed engines this service now
        // owns (same stop calls the deleted service made in onDestroy).
        try { MachineLedger.stopMonitoring() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { PerformanceScheduler.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { TouchQualityEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { ActionWindowEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { MemoryMonitorEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { InputPriorityEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { InputThermalEliminatorEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { InputVsyncEliminatorEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { OomAdaptiveThrottleEngine.stop() } catch (e: Throwable) { RuntimeLogger.log("TRUTH SERUM EXCEPTION: " + e.message, "ENGINE_FAULT") }
        try { AccessibilitySurvivalEngine.getInstance(this).release() } catch (_: Throwable) {}
        NodeNotificationHub.detach(this, "gameplay_engine")
        RuntimeLogger.log("GameplayEngineService destroyed", "ENGINE")
        super.onDestroy()
    }
}
