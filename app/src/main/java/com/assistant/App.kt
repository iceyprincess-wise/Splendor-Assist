package com.assistant

// F49_PATCH_V1

import com.assistant.storage.SplendorStorageRoot
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.execution.DispatchBounds
import android.content.ComponentCallbacks2
import android.content.Context
import android.app.Application
import android.os.Build

class App : Application() {

    companion object {
        // FIX #5: Centralized process role suffixes to prevent silent role drift
        const val ROLE_SUFFIX_SURVIVAL = ":survival"
        const val ROLE_SUFFIX_TELEMETRY = ":telemetry"
    }

    private fun getCurrentProcessName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName() ?: ""
        } else {
            try {
                java.io.File("/proc/self/cmdline").readText().trim()
            } catch (e: Exception) {
                ""
            }
        }
    }

    private fun logSafe(message: String, tag: String) {
        try {
            RuntimeLogger.log(message, tag)
        } catch (_: Throwable) {
        }
    }

    private fun faultSafe(feature: String, message: String) {
        try {
            GlobalCrashHandler.logFeatureFault(feature, message)
        } catch (_: Throwable) {
        }
    }

    // PULSE-OS: available RAM in MB for the trim callback (rare event
    // only — never on the hot path). -1L when unreadable.
    private fun memoryAvailMb(): Long {
        return try {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val info = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.availMem / (1024L * 1024L)
        } catch (_: Throwable) { -1L }
    }

    override fun onCreate() {
        super.onCreate()
        // LOGFOLDER fresh-install reset: retain the application context
        // so SplendorStorageRoot.initialize() can wipe
        // /sdcard/Splendor-Assist on first run after a fresh install
        // (marker in noBackupFilesDir, which Android deletes on
        // uninstall and never restores from backup) and recreate it
        // empty. Runs before any storage use; fail-open inside.
        SplendorStorageRoot.attach(this)
        GlobalCrashHandler.install(this)
        ShizukuShellExecutor.registerListeners()
        OverrideStore.initialize(this)
        EngineCreditStore.initialize(this)
        // NEXT-FIX (2026-11-29): one-time slot training — load the
        // persisted trained slots (if any) before the first frame.
        try { com.assistant.ControlMappingTrainer.initialize(this) } catch (_: Throwable) { }
        registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}
            // PULSE-OS: free OS memory push (main process only — the
            // getCurrentProcessName check below; :survival registers its
            // own copy but the guard drops it there). Zero polling
            // threads; the trim callback only fires on real OS pressure.
            // Also re-connects the main copy of MemoryCaptureGateEngine
            // (its captureThrottle was stuck 0 with no caller in main).
            // PULSE-FIX P0-1: ONLY the RUNNING levels are memory
            // pressure — 5 RUNNING_MODERATE, 10 RUNNING_LOW,
            // 15 RUNNING_CRITICAL. UI_HIDDEN (20) fires every time the
            // UI goes behind eFootball and is NOT pressure; 40/60/80
            // are background levels, also not pressure. Ignoring them
            // is load-bearing: Android never fires a callback to report
            // recovery, so treating 20 as CRITICAL latched
            // MEMORY_CRITICAL + captureThrottle=3 (ball-only vision)
            // for the whole session. Level 5 unlatches the gate with
            // "HEALTHY" (MemoryCaptureGateEngine maps it to throttle 0).
            override fun onTrimMemory(level: Int) {
                try {
                    if (getCurrentProcessName() != packageName) return
                    when (level) {
                        5 -> {
                            RuntimePulseEngine.onMemoryTrim(level)
                            MemoryCaptureGateEngine.onTierChange("HEALTHY", memoryAvailMb())
                        }
                        10 -> {
                            RuntimePulseEngine.onMemoryTrim(level)
                            MemoryCaptureGateEngine.onTierChange("PRESSURE", memoryAvailMb())
                            try { NonEssentialCacheEvictor.evictIfDue() } catch (_: Throwable) { }
                            try { OverlayService.shedMemoryLoad(RuntimePulseEngine.MEMORY_PRESSURE) } catch (_: Throwable) { }
                        }
                        15 -> {
                            RuntimePulseEngine.onMemoryTrim(level)
                            MemoryCaptureGateEngine.onTierChange("CRITICAL", memoryAvailMb())
                            try { NonEssentialCacheEvictor.evict() } catch (_: Throwable) { }
                            try { OverlayService.shedMemoryLoad(RuntimePulseEngine.MEMORY_CRITICAL) } catch (_: Throwable) { }
                            try { RuntimeLogger.flushAll(150L) } catch (_: Throwable) { }
                        }
                        else -> { /* 20 UI_HIDDEN, 40/60/80: not pressure, ignore */ }
                    }
                } catch (_: Throwable) { }
            }
            override fun onLowMemory() {
                try {
                    if (getCurrentProcessName() != packageName) return
                    RuntimePulseEngine.onLowMemory()
                    MemoryCaptureGateEngine.onTierChange("CRITICAL", memoryAvailMb())
                    try { NonEssentialCacheEvictor.evict() } catch (_: Throwable) { }
                    try { OverlayService.shedMemoryLoad(RuntimePulseEngine.MEMORY_CRITICAL) } catch (_: Throwable) { }
                    try { RuntimeLogger.flushAll(150L) } catch (_: Throwable) { }
                } catch (_: Throwable) { }
            }
        })
        val currentProcess = getCurrentProcessName()
        val isMainProcess = currentProcess == packageName
        val isBackgroundProcess = currentProcess.endsWith(ROLE_SUFFIX_SURVIVAL) || currentProcess.endsWith(ROLE_SUFFIX_TELEMETRY)

        if (isMainProcess) {
            try { CrashForensics.install() } catch (t: Throwable) { android.util.Log.e("App", "CrashForensics.install failed, no crash forensics this session", t) }
            try { OsThermalAndPerformanceBridge.install(this) } catch (_: Throwable) { }
            // Load libsplendor_native.so ONLY in main process (never :survival — saves ~13MB PSS).
            try { NativeBridge.nativeSetCrashLogPath(java.io.File(filesDir, "native_sig_crash.txt").absolutePath) } catch (_: Throwable) { }
        }

        // FIX #2: Capture storage initialization result to detect degraded bootstrap state
        val storageReady = SplendorStorageRoot.initialize()
        if (!storageReady) {
            faultSafe("SplendorStorageRoot", "External storage unavailable. Degraded bootstrap state.")
        }

        // GRACE STALE-SCORE FIX: a new session starts with no match state
        // known. MatchStateEngine.reset() had zero callers, so the previous
        // match's latched score/minute survived in this process singleton
        // until OCR overwrote it. Reset BEFORE initialize() writes the
        // SESSION START line, so the session marker and the clean state
        // agree. In-session 60 s latch, Manual Match bypass, FULLTIME and
        // forgotten-ON behaviour are all unchanged.
        try { MatchStateEngine.reset() } catch (_: Throwable) { }
        try { GamePlanGate.reset() } catch (_: Throwable) { }
        RuntimeLogger.initialize(this)

        // L15 (batch 1): restore the persisted VisionConfiguration
        // toggles — without this a restart lost every toggle (Q68-97).
        // Runs on every process start (main + :survival); the seam reads
        // SharedPreferences, so each process restores its own copy.
        try { com.assistant.VisionConfigurationEngine.restore(applicationContext) } catch (_: Throwable) { }

        // RC1 anchor fix (2026-11-24): apply Ed's joystick-origin pref at
        // startup. The measured centre comes from his own 13 screenshots
        // (ButtonMappingEngine.BUTTONS); the pref makes it explicit,
        // logged and reversible — NOT a silent re-anchor. Default true
        // (measured); recordProbeOutcome(false) restores the anchor.
        // Runs on every process start like the restore above; the state
        // is per-process in-memory, and background processes dispatch
        // nothing, so the call is harmless there.
        // Radius re-arm: the one-shot maxDrag probe measured ~8 px from
        // the WRONG origin (the anchor) and then disarmed, locking the
        // bad radius for the session. Clear it and re-arm so the probe
        // re-measures from the corrected centre (~23 px expected). The
        // probe already reads d7JoystickCenter, so the re-anchor alone
        // un-poisons it — this clears the already-locked value.
        try {
            val joyPrefs = applicationContext.getSharedPreferences("splendor_capture", Context.MODE_PRIVATE)
            val useMeasured = joyPrefs.getBoolean("joystick_use_measured_centre", true)
            ButtonMappingEngine.recordProbeOutcome(useMeasured)
            DispatchBounds.setMaxDrag(null)
            ControlMappingTrainer.setMaxDragProbeActive(true)
            logSafe("JOY_ORIGIN verdict=${ButtonMappingEngine.probeOutcome()} source=pref", "TRAINER")
        } catch (_: Throwable) { }

        // Domain Backup Generator: Forces class loading for all 216+ engine objects
        // and verifies SMART_ASSIST (90) and STUTTER (80) execution sources.
        // FIX #1: Removed duplicate RuntimeLogger.reconcileExpired() since initialize() already calls it

        // GlobalCrashHandler must be installed everywhere to catch process-wide crashes

        if (isMainProcess) {
            // PULSE-OS: free OS thermal push (main process only, once).
            // Zero polling threads — replaces any polling thermal read.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                try {
                    val pm = getSystemService(android.os.PowerManager::class.java)
                    pm?.addThermalStatusListener { status ->
                        try { RuntimePulseEngine.onThermalStatus(status) } catch (_: Throwable) { }
                    }
                } catch (_: Throwable) { }
            }
            DeathWatch.install(this)
            com.assistant.diagnostic.EngineLogger.start()
            com.assistant.controlroom.ControlRoomBootstrap.initialize()
            com.assistant.controlroom.AdapterControlRoomSync.start(this)

            // SPLENDOR_P7_APP_START_BEGIN
            // PHASE-3-CUT-1: FilterEngine.start() removed — display-only.
            // FILTERENGINE TOTAL REMOVAL (Dec 10): the engine file is
            // deleted and its sole reader (DashboardInjector.kt:178)
            // removed with it. Score was hardcoded 100, telemetryMissing
            // pinned true, multiplier pinned 1.0; SpeedCompensation-
            // Contributor reads fixed 1.0f. The filter report.txt
            // stops being written — expected.
            // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted — the
            // registry initialize call is gone with it.
            // D31-5: start the adapter recovery engine here, in the main
            // process only - same reason as the deleted FilterEngine block was:
            // App.onCreate runs on every process start, so recovery runs
            // even when no capture frame ever arrives (the BoosterIgnition
            // path is frame-gated). Main-process-only is load-bearing:
            // the engine's unique job is restarting adapter_watchdog,
            // which the :survival watchdog cannot do for itself, so the
            // engine must live in a process that outlives :survival.
            // start() is idempotent (started flag) and self-schedules
            // its 30s scan; the try/catch mirrors the pattern above so
            // a recovery-engine failure can never fail boot.
            try {
                com.assistant.recovery.AdapterRecoveryEngine.start(this)
                logSafe("App.onCreate: AdapterRecoveryEngine started (main process)", "BOOT")
            } catch (t: Throwable) {
                faultSafe("AdapterRecoveryEngine.start", "${t.javaClass.simpleName}: ${t.message ?: "unknown"}")
            }
            // ComplianceMonitor wire (Ed's call, 2026-11-20): start the
            // 30 s COMPLIANCE heartbeat here, in the main process only,
            // next to AdapterRecoveryEngine.start().
            // App.onCreate runs on every process start, so the monitor
            // must NOT start in :survival (it would log a second
            // heartbeat from the headless process). The monitor only
            // LOGS (ENGINE READY / BLOCKED: <permission>) — it never
            // fixes, re-requests or changes anything. start() is
            // idempotent (started flag) and self-schedules its 30 s
            // re-post; the try/catch mirrors the blocks above so a
            // monitor failure can never fail boot.
            try {
                com.assistant.compliance.ComplianceMonitor.start(this)
                logSafe("App.onCreate: ComplianceMonitor started (main process)", "BOOT")
            } catch (t: Throwable) {
                faultSafe("ComplianceMonitor.start", "${t.javaClass.simpleName}: ${t.message ?: "unknown"}")
            }
            // SPLENDOR_P7_APP_START_END

            if (!storageReady) {
                logSafe("App.onCreate: IN-APP AGENT SKIPPED - Storage not ready", "BOOT")
            } else {
                val agentStarted = try {
                    com.assistant.InAppAgentCore.tryStart()
                } catch (t: Throwable) {
                    val reason = "${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
                    logSafe("IN-APP AGENT FAILED TO START: $reason", "BOOT")
                    faultSafe("InAppAgentCore.start", reason)
                    false
                }

                if (agentStarted && com.assistant.InAppAgentCore.isRunning()) {
                    logSafe("App.onCreate: InAppAgentCore bootstrap verified running", "BOOT")
                } else {
                    val snapshotRunning = try {
                        com.assistant.InAppAgentCore.snapshot().running
                    } catch (_: Throwable) {
                        false
                    }
                    val reason = "started=$agentStarted snapshotRunning=$snapshotRunning"
                    logSafe("App.onCreate: IN-APP AGENT NOT RUNNING after bootstrap ($reason)", "BOOT")
                    faultSafe("InAppAgentCore.start", "agent not running after bootstrap ($reason)")
                }
            }
        } else if (isBackgroundProcess) {
            // SPLENDOR_P12_B8_SURVIVAL: DeathWatch was armed in the main
            // process only, so a :survival-only LMK kill was invisible
            // (no marker, no heartbeat, no death report). Markers are
            // per-process files, so arming here cannot collide with main.
            DeathWatch.install(this)
            logSafe("App.onCreate: Headless process initialized [$currentProcess]", "BOOT")
        }
    }
}
