package com.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.ComponentName
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.Manifest
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.assistant.controlroom.AdapterControlRoomRegistry
import com.assistant.controlroom.ui.FutureRoomsActivity
import com.assistant.controlroom.ui.AgentHubActivity
import com.assistant.controlroom.ui.GameplayRoomActivity
import com.assistant.controlroom.ui.DiagnosisRoomActivity
import com.assistant.controlroom.ui.NotificationRoomActivity
import com.assistant.controlroom.ui.PermissionsRoomActivity
import com.assistant.controlroom.ui.GoalkeeperControlRoomActivity
import com.assistant.controlroom.ui.InterceptionControlRoomActivity
import com.assistant.controlroom.ui.SmartAssistControlRoomActivity
import com.assistant.SmartAssistRepository
import com.assistant.RuntimeDiagnosticsRegistry
import com.assistant.RuntimeVisualizationRegistry
import com.assistant.ConfidenceHeatmap
import com.assistant.compliance.ComplianceState

class MainActivity : AppCompatActivity() {

    private enum class PermissionStage {
        BATTERY,
        AUTOSTART_WAIT,
        ACCESSIBILITY,
        OVERLAY,
        ALL_FILES,
        NOTIFICATION,
        MEDIA_PROJECTION,
        COMPLETE
    }

    private var permissionStage = PermissionStage.BATTERY

    companion object {

        // F-AUTOSTART-1: keys for the permission-pipeline state saved
        // across the settings round-trip (see onSaveInstanceState).
        private const val KEY_PIPELINE_ACTIVE = "permissionPipelineActive"
        private const val KEY_PERMISSION_STAGE = "permissionStage"

        // F-PERMS2-1: the autostart confirm is ONE-TIME — Ed confirms
        // once and is never asked again. Persisted in SharedPreferences
        // (not the instance-state bundle) so it survives process death,
        // app restarts and any re-entry into AUTOSTART_WAIT.
        private const val PREFS_NAME = "splendor_permissions"
        private const val KEY_AUTOSTART_CONFIRMED = "autostartConfirmed"
    }

    private val hubRefreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hubRefreshTick = object : Runnable {
        override fun run() {
            refreshRuntimeHub()
            // UPGRADE: Increased from 1000L to 3000L. 
            // Polling 8 engine registries every 1 second creates massive String/Map 
            // allocations on the Main Thread, triggering GC pauses that stutter 
            // eFootball 2027. 3 seconds provides smooth UI updates without CPU theft.
            // no59 ITEM 4: STOPPED — the 3s live refresh no longer re-arms.
            // InAppLiveDisplay is the single switch (default OFF): with it
            // off the hub refreshes exactly once, when the tick is first
            // posted, and then only when the user re-opens the screen.
            // File logging is untouched by this flag.
            if (com.assistant.diagnostic.InAppLiveDisplay.liveRefreshAllowed()) {
                hubRefreshHandler.postDelayed(this, 3000L)
            }
        }
    }

    private var permissionPipelineActive = false
    private var projectionRecoveryFlow = false

    // F-PERMS3: the All files access prompt fires at most once per
    // MainActivity instance — "Later" (or a return from Settings
    // without granting) never re-prompts in the same instance, so it
    // can never loop the way a pipeline re-dispatch would. The
    // Permissions room stays reachable from Settings for a later fix.
    private var allFilesPromptShown = false

    // READLOGS-GRANT (2026-12-06, Ed): the READ_LOGS grant is
    // one-time access, granted EVERY fresh app start — it is not
    // permanent, and the crash reports prove it was missing ("no
    // system_server lines — READ_LOGS grant may be missing") because
    // nothing ever asked for it: ShizukuShellExecutor.grantReadLogs()
    // had zero callers. Same once-per-instance guard shape as
    // F-PERMS3 above.
    private var readLogsPromptShown = false


    private lateinit var projectionManager: MediaProjectionManager

    private val screenCaptureLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->

            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                permissionPipelineActive = false


                // EngineData now safely handles WeakReferences to prevent Context leaks
                EngineData.code = result.resultCode
                EngineData.intent = result.data

                val recoveryAccepted = projectionRecoveryFlow
                projectionRecoveryFlow = false

                val serviceIntent =
                    Intent(this, OverlayService::class.java).apply {
                        putExtra("CROSS_PROCESS_CODE", result.resultCode)
                        putExtra("CROSS_PROCESS_DATA", result.data)
                        putExtra("CROSS_PROCESS_RECOVERY", recoveryAccepted)
                    }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }

                Toast.makeText(this, "Engine Linked", Toast.LENGTH_LONG).show()

            } else {
                permissionPipelineActive = false
                permissionStage = PermissionStage.COMPLETE
                Toast.makeText(this, "MediaProjection permission cancelled", Toast.LENGTH_SHORT).show()

            }
        }

    // Batch 6b VERDICT — PingEliminatorVpnService REMOVED, do not
    // re-add a start path here. The service was a real VpnService that
    // captured ALL traffic (route 0.0.0.0/0) and wrote every TUN packet
    // back to the same fd — no socket, no server, no forwarding, no
    // protect() — so it could not reduce ping or pick a route, and its
    // "Network latency masking enabled" notification was false. A real
    // upstream needs a server decision from Ed (not invented here), so
    // the tunnel goes instead of being faked. The consent launcher,
    // the REQUEST_VPN_CONSENT resume branch and the manifest entry
    // are all gone with it; the class itself is deleted.

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlobalCrashHandler.install(this)

        // F-AUTOSTART-1: restore the permission-pipeline state if the
        // process died while Ed was in a settings page (HyperOS kills
        // background apps aggressively, and this app has no battery
        // exemption or autostart yet at that point). Without this the
        // pipeline was silently dead on return and the app just sat
        // there — "the app will just off". The bundle is only delivered
        // when the system recreates this activity after it was stopped,
        // never when the user swipes the app away, so this cannot
        // auto-resume the pipeline on a fresh launch.
        savedInstanceState?.let { state ->
            permissionPipelineActive = state.getBoolean(KEY_PIPELINE_ACTIVE, false)
            runCatching {
                permissionStage = PermissionStage.valueOf(
                    state.getString(KEY_PERMISSION_STAGE) ?: PermissionStage.BATTERY.name
                )
            }
        }

        // UI-1: edge-to-edge (targetSdk 36 enforces it) — draw behind the
        // system bars; the insets are applied to dashboardRoot below so
        // content is never hidden behind the status / navigation bars.
        enableEdgeToEdge()
        setContentView(com.assistant.overlay.R.layout.activity_main)
        applyDashboardInsets()

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        bindHomeButtons()

        refreshRoomBulbs()
        refreshRuntimeHub()
    }

    // UI-1: edge-to-edge insets — the ScrollView root gets the system-bars
    // insets as padding (top = status bar, bottom = navigation bar) so no
    // dashboard content sits under a system bar. The inner content keeps
    // its own 24dp padding; this only adds the bars.
    private fun applyDashboardInsets() {
        val root = findViewById<android.view.View>(com.assistant.overlay.R.id.dashboardRoot) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun synchronizeApplicationRuntime() {
        runCatching { RuntimeDiagnosticsRegistry.refresh() }
        runCatching { RuntimeVisualizationRegistry.refresh() }
        runCatching { ConfidenceHeatmap.refresh() }
    }

    override fun onResume() {
        super.onResume()

        // Batch 6b: the REQUEST_VPN_CONSENT branch is gone with
        // PingEliminatorVpnService (see the verdict note above) — no
        // in-repo code can set that extra any more, so a stale extra
        // from an old install is ignored instead of starting a tunnel.

        if (intent?.getBooleanExtra("REQUEST_MEDIA_PROJECTION_RECOVERY", false) == true) {
            intent.removeExtra("REQUEST_MEDIA_PROJECTION_RECOVERY")

            projectionRecoveryFlow = true
            permissionPipelineActive = false
            permissionStage = PermissionStage.MEDIA_PROJECTION

            projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

            screenCaptureLauncher.launch(createFullScreenCaptureIntent(projectionManager))
            return
        }

        if (permissionPipelineActive) {
            when (permissionStage) {
                PermissionStage.AUTOSTART_WAIT -> {
                    if (ComplianceState.battery(this)) {
                        showAutoStartConfirmation()
                    } else {
                        checkBatteryAndProceed()
                    }
                }
                PermissionStage.BATTERY -> checkBatteryAndProceed()
                PermissionStage.ACCESSIBILITY -> checkAccessibilityAndProceed()
                PermissionStage.OVERLAY -> checkOverlayAndProceed()
                PermissionStage.ALL_FILES -> checkAllFilesAndProceed()
                PermissionStage.NOTIFICATION -> checkNotificationAndProceed()
                PermissionStage.MEDIA_PROJECTION -> checkMediaProjectionAndProceed()
                else -> checkBatteryAndProceed()
            }
        }

        // F-PERMS3: surface a missing All files access on open (see
        // maybePromptAllFilesAccess). Runs only when the pipeline is NOT
        // active — while it runs, its own ALL_FILES stage owns this.
        maybePromptAllFilesAccess()
        maybePromptReadLogsGrant()

        synchronizeApplicationRuntime()
        refreshRoomBulbs()
        
        hubRefreshHandler.removeCallbacks(hubRefreshTick)
        hubRefreshHandler.post(hubRefreshTick)
    }

    private fun bindHomeButtons() {
        findViewById<Button>(com.assistant.overlay.R.id.btnStartEngine).setOnClickListener {
            permissionPipelineActive = true
            checkBatteryAndProceed()
        }

        findViewById<Button>(com.assistant.overlay.R.id.btnStopEngine).setOnClickListener {
            permissionPipelineActive = false
            // L4 (batch 1): teardown attribution — the Stop tap is a user
            // teardown event; record it BEFORE shutdown() so the TEARDOWN
            // line can correlate this shutdown to the tap.
            com.assistant.TeardownAttributionEngine.noteUserStop("MainActivity.btnStopEngine")
            stopService(Intent(this, OverlayService::class.java))
            com.assistant.RuntimeCoordinator.shutdown(caller = "MainActivity.btnStopEngine")
            refreshRuntimeHub()
        }

        // Log viewer removed: /sdcard/Splendor-Assist is the only log destination.

        findViewById<View>(com.assistant.overlay.R.id.cardSmartAssist).setOnClickListener {
            startActivity(Intent(this, SmartAssistControlRoomActivity::class.java))
        }

        findViewById<View>(com.assistant.overlay.R.id.cardGoalkeeper).setOnClickListener {
            startActivity(Intent(this, GoalkeeperControlRoomActivity::class.java))
        }

        findViewById<View>(com.assistant.overlay.R.id.cardInterception).setOnClickListener {
            startActivity(Intent(this, InterceptionControlRoomActivity::class.java))
        }

        fun openFutureRoom() {
            startActivity(Intent(this, FutureRoomsActivity::class.java))
        }

        findViewById<View>(com.assistant.overlay.R.id.cardOverlay).setOnClickListener { startActivity(Intent(this, GameplayRoomActivity::class.java)) }
        findViewById<View>(com.assistant.overlay.R.id.cardAccessibility).setOnClickListener { startActivity(Intent(this, AgentHubActivity::class.java)) }
        findViewById<View>(com.assistant.overlay.R.id.cardMediaProjection).setOnClickListener {
            // F-PERMS-4: arm the pipeline — without this, onResume never
            // re-enters after the first settings page and the flow stalls.
            permissionPipelineActive = true
            checkBatteryAndProceed()
        }
        // UI-1: cardDiagnostics removed (duplicate of cardOverlay). The
        // Future Rooms card is now Settings (opens FutureRoomsActivity
        // for now; the full Settings page is a later piece).
        findViewById<View>(com.assistant.overlay.R.id.cardSettings).setOnClickListener { openFutureRoom() }
        // UI-2: Diagnosis Room (live engine/file status) and Notification
        // Room (app issues; the badge shows how many there are).
        findViewById<View>(com.assistant.overlay.R.id.cardDiagnosis).setOnClickListener {
            startActivity(Intent(this, DiagnosisRoomActivity::class.java))
        }
        findViewById<View>(com.assistant.overlay.R.id.cardNotifications).setOnClickListener {
            startActivity(Intent(this, NotificationRoomActivity::class.java))
        }
    }

    private fun refreshRoomBulbs() {
        // Project live runtime state into the registry before reading it,
        // so these bulbs reflect reality instead of the bootstrap snapshot.
        // D-R5 (batch 5): the old code discarded snapshot()'s return and
        // re-read the registry (and SmartAssistRepository) directly. The
        // bulbs now drive from the returned list — same values, one read.
        val rooms = com.assistant.controlroom.AdapterControlRoomSync.snapshot()
        val smart = rooms.find { it.adapterId == "smart_assist" }
        val smartReady = smart?.enabled ?: SmartAssistRepository.enabled()
        setBulb(
            com.assistant.overlay.R.id.tvSmartAssistBulb,
            com.assistant.overlay.R.id.tvSmartAssistState,
            smartReady,
            if (smartReady) "READY ${smart?.intensity ?: 50}%" else "LOCKED"
        )

        val goalkeeper = rooms.find { it.adapterId == "goalkeeper" }
        val goalkeeperReady = goalkeeper?.enabled ?: (AdapterControlRoomRegistry.get("goalkeeper")?.enabled == true)
        setBulb(
            com.assistant.overlay.R.id.tvGoalkeeperBulb,
            com.assistant.overlay.R.id.tvGoalkeeperState,
            goalkeeperReady,
            if (goalkeeperReady) "ACTIVE ${goalkeeper?.intensity ?: 50}%" else "OFF"
        )

        val interception = rooms.find { it.adapterId == "interception" }
        val interceptionReady = interception?.enabled ?: (AdapterControlRoomRegistry.get("interception")?.enabled == true)
        setBulb(
            com.assistant.overlay.R.id.tvInterceptionBulb,
            com.assistant.overlay.R.id.tvInterceptionState,
            interceptionReady,
            if (interceptionReady) "ACTIVE ${interception?.intensity ?: 50}%" else "OFF"
        )

    }

    private fun setBulb(bulbId: Int, stateId: Int, active: Boolean, label: String) {
        val bulb = findViewById<android.widget.TextView>(bulbId)
        val state = findViewById<android.widget.TextView>(stateId)

        bulb.setTextColor(
            if (active) "#00E676".toColorInt()
            else "#C7D2E5".toColorInt()
        )
        state.text = label
    }

    private fun launchIfExists(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun openBatteryOptimizationManager(): Boolean {
        permissionStage = PermissionStage.AUTOSTART_WAIT

        val manufacturer = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        val isXiaomi = manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ||
            manufacturer.contains("poco") || brand.contains("xiaomi") ||
            brand.contains("redmi") || brand.contains("poco")

        // F-PERMS-3: the direct exemption request FIRST — it opens the
        // system allow dialog for this exact app (the page
        // ComplianceState.battery() checks). The old code only tried the
        // MIUI autostart activities and the system app LIST, so Ed landed
        // on a list and had to find the app by hand. Only when the
        // exemption is not yet granted; when battery is already granted
        // there is no dialog to request, so the flow below opens the
        // system list instead of the vendor pages.
        if (!ComplianceState.battery(this)) {
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                "package:$packageName".toUri()
            )
            if (launchIfExists(direct)) return true
        }

        // Battery-page fix: the system battery-optimization intents come
        // BEFORE the MIUI vendor pages. The vendor list's FIRST entry used
        // to be the autostart main-setup page, so whenever it launched the
        // system list was unreachable — and when battery was already
        // granted the old code went straight to the vendor pages (exactly
        // what Ed hit on the fresh install). The autostart entry is kept,
        // reordered after the battery intents, as a fallback if no system
        // intent launches.
        val batteryIntents = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            // Battery-page fix: the explicit AOSP app-info activity
            // opens the NEW-style editable page (battery usage can be
            // changed there). Ed confirmed in Termux that
            // InstalledAppDetails opens it; the generic
            // ACTION_APPLICATION_DETAILS_SETTINGS below resolves to
            // the OLD MIUI page, where the battery setting cannot be
            // edited. Tried before the generic intent; launchIfExists
            // falls through if the component is absent.
            Intent().apply {
                component = ComponentName("com.android.settings", "com.android.settings.applications.InstalledAppDetails")
                data = "package:$packageName".toUri()
            },
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
        )

        batteryIntents.forEach {
            if (launchIfExists(it)) return true
        }

        if (isXiaomi) {
            val vendorIntents = listOf(
                Intent().apply {
                    component = ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                },
                Intent().apply {
                    component = ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")
                }
            )

            vendorIntents.forEach {
                if (launchIfExists(it)) return true
            }
        }

        return false
    }

    private fun checkBatteryAndProceed() {
        permissionStage = PermissionStage.BATTERY
        try {
            if (ComplianceState.battery(this)) {
                com.assistant.RuntimeCoordinator.reportPermissionsVerified()
                checkAccessibilityAndProceed()
                return
            }

            if (!openBatteryOptimizationManager()) {
                checkAccessibilityAndProceed()
            }
        } catch (_: Exception) {
            checkAccessibilityAndProceed()
        }
    }

    private fun checkAccessibilityAndProceed() {
        permissionStage = PermissionStage.ACCESSIBILITY
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""

        val expectedService = "com.assistant.SmartAssistAccessibilityEngine"

        if (!enabled.contains(expectedService, true) && !enabled.contains(packageName, true)) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        checkOverlayAndProceed()
    }

    private fun checkNotificationAndProceed() {
        permissionStage = PermissionStage.NOTIFICATION

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9001)
            return
        }

        checkMediaProjectionAndProceed()
    }


    private fun createFullScreenCaptureIntent(pm: MediaProjectionManager): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            pm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            pm.createScreenCaptureIntent()
        }
    }

    private fun checkMediaProjectionAndProceed() {
        permissionStage = PermissionStage.MEDIA_PROJECTION

        screenCaptureLauncher.launch(createFullScreenCaptureIntent(projectionManager))
    }

    private fun checkOverlayAndProceed() {
        permissionStage = PermissionStage.OVERLAY

        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
            return
        }
        checkAllFilesAndProceed()
    }

    private fun checkAllFilesAndProceed() {
        permissionStage = PermissionStage.ALL_FILES

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !android.os.Environment.isExternalStorageManager()) {
            val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri())
            try {
                startActivity(appIntent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                    checkNotificationAndProceed()
                }
            }
            return
        }

        // S17-D3 (batch 5): DeathWatch.install() is guarded — it returns
        // early when storage is not ready, and App.onCreate only calls it
        // once, so a phone that boots before all-files access is granted
        // never arms the death watcher. All-files access is confirmed on
        // this path (the missing-permission branch returned above), so
        // retry the install here: initialize() re-checks the permission
        // and install() is idempotent (returns at once if already armed).
        // Guarded so a storage failure can never break the permission
        // flow. Note: the :survival process has no activity to retry
        // from — its install attempt stays one-shot (App.kt:179).
        try {
            com.assistant.storage.SplendorStorageRoot.initialize()
            DeathWatch.install(this)
        } catch (_: Throwable) {}

        checkNotificationAndProceed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 9001) {
            // F-PERMS-1: re-enter the notification stage when granted.
            // When denied, go straight to media projection: re-entering
            // checkNotificationAndProceed would re-prompt 9001 forever.
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                checkNotificationAndProceed()
            } else {
                checkMediaProjectionAndProceed()
            }
        }
    }

    private fun showAutoStartConfirmation() {
        // F-PERMS2-1: one-time confirm — if Ed already confirmed, never
        // show this dialog again; go straight to the next stage.
        if (getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTOSTART_CONFIRMED, false)) {
            permissionStage = PermissionStage.ACCESSIBILITY
            checkAccessibilityAndProceed()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Background Auto Start")
            .setMessage("Before continuing, please confirm that you enabled:\n\n• Auto Start\n• Background Activity\n• No Restrictions (if available)")
            .setCancelable(false)
            .setPositiveButton("Done") { _, _ ->
                // F-PERMS2-1: persist the confirm — this dialog is never
                // shown again after the first "Done".
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                    putBoolean(KEY_AUTOSTART_CONFIRMED, true)
                }
                permissionStage = PermissionStage.ACCESSIBILITY
                checkAccessibilityAndProceed()
            }
            .setNegativeButton("Open Settings Again") { _, _ ->
                permissionStage = PermissionStage.AUTOSTART_WAIT
                openBatteryOptimizationManager()
            }
            .show()
    }

    // F-PERMS3: surface a missing All files access when the app opens.
    // The permission pipeline only runs when Ed taps Start Engine, so
    // a revoked (or never-granted) All files access otherwise sits
    // silent while log writing fails — Ed had to hunt through Settings
    // himself to enable it. This prompt opens only the All files access
    // page (or the Permissions room, which lists every permission); it
    // never runs the pipeline and never starts the engine or the
    // media-projection flow. Guarded out while the pipeline is active
    // (its own ALL_FILES stage owns the prompt then) and below API 30
    // (no all-files gate there).
    private fun maybePromptAllFilesAccess() {
        if (allFilesPromptShown) return
        if (permissionPipelineActive) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (android.os.Environment.isExternalStorageManager()) return
        allFilesPromptShown = true
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Storage access needed")
            .setMessage("Splendor Assist needs All files access to write logs to storage. It is off right now — open settings to turn it on, or see every permission the app needs.")
            .setCancelable(true)
            .setPositiveButton("Open settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()))
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Could not open settings", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNeutralButton("All permissions") { _, _ ->
                startActivity(Intent(this, PermissionsRoomActivity::class.java))
            }
            .setNegativeButton("Later", null)
            .show()
    }

    // READLOGS-GRANT (2026-12-06, Ed): surface a missing READ_LOGS
    // grant when the app opens fresh. READ_LOGS is signature|privileged
    // so only the shell can grant it — ShizukuShellExecutor.grantReadLogs()
    // runs `pm grant` via Shizuku. The grant is one-time: it must be
    // asked for on every fresh start, never assumed to persist (a
    // reinstall wipes it, and the 2026-12-06 crash drop proves it was
    // missing). Guarded out while the permission pipeline is active
    // (its stages own the screen then) and while the All files prompt
    // is still unresolved (never stack two dialogs). Fires at most
    // once per MainActivity instance — "Not now" never re-prompts in
    // the same instance; the next fresh start asks again because the
    // grant is still missing.
    private fun maybePromptReadLogsGrant() {
        if (readLogsPromptShown) return
        if (permissionPipelineActive) return
        if (com.assistant.ShizukuShellExecutor.isReadLogsGranted(this)) return
        // Never stack on the All files prompt: if it fired this
        // instance and storage is still ungranted, its dialog owns
        // the screen; this prompt gets its turn on the next resume.
        if (allFilesPromptShown && !android.os.Environment.isExternalStorageManager()) return
        readLogsPromptShown = true
        // setCancelable(false): the popup PERSISTS until Ed taps a
        // button — never flashes away, never dismissed by back press
        // or a stray touch. That was the reported failure.
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("READ_LOGS Grant")
            .setMessage("Grant one-time access to read system logs. This is not permanent — it must be granted every time the app starts, so crash reports can include system_server lines. Tap Grant to allow it.")
            .setCancelable(false)
            .setPositiveButton("Grant one-time access") { _, _ ->
                // pm grant can block up to 10s on the Shizuku shell —
                // never on the main thread. The tap always ends in a
                // confirmation dialogue, success or failure.
                Thread {
                    runCatching { com.assistant.ShizukuShellExecutor.grantReadLogs() }
                    val granted = com.assistant.ShizukuShellExecutor.isReadLogsGranted(this)
                    runOnUiThread { showReadLogsGrantResult(granted) }
                }.start()
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    // READLOGS-GRANT: the confirmation dialogue after the Grant tap.
    // Success: "logs have been read". Failure: Shizuku was not
    // running/authorized, so `pm grant` could not run — Retry
    // re-attempts the grant, Close leaves it for the next start.
    private fun showReadLogsGrantResult(granted: Boolean) {
        if (granted) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("READ_LOGS granted")
                .setMessage("Logs have been read — crash reports will now include system_server lines.")
                .setCancelable(false)
                .setPositiveButton("OK", null)
                .show()
        } else {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("READ_LOGS grant failed")
                .setMessage("The grant did not go through — Shizuku may not be running. Start Shizuku and try again, or close and grant it on the next start.")
                .setCancelable(false)
                .setPositiveButton("Retry") { _, _ ->
                    Thread {
                        runCatching { com.assistant.ShizukuShellExecutor.grantReadLogs() }
                        val retried = com.assistant.ShizukuShellExecutor.isReadLogsGranted(this)
                        runOnUiThread { showReadLogsGrantResult(retried) }
                    }.start()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    // UI-1: the dashboard bulbs. Same live sources the old monospace dump
    // read (RuntimeCoordinator.runtimeState, RuntimeHealthMonitor.
    // runtimeHealthSnapshot, GameplayEngineRegistry.registryRuntimeSnapshot)
    // — the values are identical, only the presentation changed from a
    // key=value dump to bulbs. Runs on the 3s hub tick (when live refresh
    // is allowed) and on resume, like the dump did. UI-3 restores the
    // FRAME (FrameAssembler.frameRuntimeSnapshot) and DECISION
    // (RuntimeDecisionLoop.decisionRuntimeSnapshot) sections the old
    // dump had. UI-4 restores the last four sections the old dump had —
    // CONTRIBUTIONS (ContributionRegistry.contributionRuntimeSnapshot),
    // EXECUTION (GestureExecutionAuthority.executionRuntimeSnapshot),
    // CONTROL MAPPING (ControlMappingTrainer.mappingRuntimeSnapshot) and
    // EVENTS (EventHubs.eventRuntimeSnapshot). The dashboard now has all
    // nine old sections; nothing from the dump is left unrestored.
    private fun refreshRuntimeHub() {
        val runtime = com.assistant.RuntimeCoordinator.runtimeState()
        val health = com.assistant.RuntimeHealthMonitor.runtimeHealthSnapshot()
        val registry = com.assistant.runtime.GameplayEngineRegistry.registryRuntimeSnapshot()
        val frame = com.assistant.FrameAssembler.frameRuntimeSnapshot()
        val decision = com.assistant.RuntimeDecisionLoop.decisionRuntimeSnapshot()
        val contributions = com.assistant.execution.ContributionRegistry.contributionRuntimeSnapshot()
        val execution = com.assistant.GestureExecutionAuthority.executionRuntimeSnapshot()
        val mapping = com.assistant.ControlMappingTrainer.mappingRuntimeSnapshot()
        val events = com.assistant.events.EventHubs.eventRuntimeSnapshot()
        renderRuntimeBulbs(runtime)
        renderHealthBulbs(health)
        renderRegistryBulbs(registry)
        renderFrameBulbs(frame)
        renderDecisionBulbs(decision)
        renderContributionsBulbs(contributions)
        renderExecutionBulbs(execution)
        renderMappingBulbs(mapping)
        renderEventsBulbs(events)
        // UI-2: the Notifications badge and the Diagnosis card subtitle
        // read the SAME health snapshot the HEALTH bulbs just rendered —
        // one evaluation per tick, and the badge always agrees with the
        // Notification Room (same degraded-reasons source).
        updateIssueBadges(health)
    }

    // UI-2: the Notifications badge is the count of active issues (the
    // health monitor's degraded reasons); the Diagnosis card subtitle
    // shows the same count, or "All live" when there are none. Hidden
    // badge when zero — no fake notifications.
    private fun updateIssueBadges(health: Map<String, Any>) {
        val reasons = (health["degradedReasons"] as? String ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val count = reasons.size
        val badge = findViewById<android.widget.TextView>(com.assistant.overlay.R.id.tvNotificationsBadge)
        if (count > 0) {
            badge.text = "$count"
            badge.visibility = android.view.View.VISIBLE
        } else {
            badge.visibility = android.view.View.GONE
        }
        val diagnosisState = findViewById<android.widget.TextView>(com.assistant.overlay.R.id.tvDiagnosisState)
        if (count > 0) {
            diagnosisState.text = "$count issue${if (count == 1) "" else "s"}"
            diagnosisState.setTextColor("#FF5252".toColorInt())
        } else {
            diagnosisState.text = getString(com.assistant.overlay.R.string.diagnosis_card_subtitle)
            diagnosisState.setTextColor(themeColor(android.R.attr.textColorSecondary))
        }
    }

    // UI-1 bulb model: GREEN = true/alive (or a live counter > 0),
    // YELLOW = false/waiting (or a counter at 0), RED = an issue — a
    // health value that is false AND has a matching degraded reason.
    // Nothing here is hardcoded: every value comes from the live
    // snapshot maps passed in.
    private enum class BulbState { GREEN, YELLOW, RED }

    private data class BulbEntry(val label: String, val state: BulbState, val value: String)

    private fun bulbColor(state: BulbState): Int = when (state) {
        BulbState.GREEN -> "#00E676".toColorInt()
        BulbState.YELLOW -> "#FFC107".toColorInt()
        BulbState.RED -> "#FF5252".toColorInt()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // UI-BULBS: framework text colours (textColorPrimary/Secondary)
    // resolve to a ColorStateList, not a plain colour — TypedValue.data
    // is 0 for the CSL reference, and setTextColor(0) is fully
    // transparent. That is why the v231 dashboard bulb boxes showed only
    // the dot (hardcoded colour) with invisible label/value text, while
    // XML-inflated text on the same screen (headers, room cards, the
    // Diagnosis Room boxes) rendered fine. Resolve the CSL and take its
    // default colour; fall back to the theme's on-surface colour if the
    // attribute does not resolve at all.
    private fun themeColor(attr: Int): Int {
        val tv = android.util.TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return "#E8EEF9".toColorInt()
        if (tv.resourceId != 0) {
            return try {
                resources.getColorStateList(tv.resourceId, theme)?.defaultColor ?: tv.data
            } catch (_: Exception) {
                tv.data
            }
        }
        return tv.data
    }

    private fun renderBulbSection(containerId: Int, entries: List<BulbEntry>) {
        val container = findViewById<android.widget.LinearLayout>(containerId) ?: return
        container.removeAllViews()
        entries.chunked(2).forEach { row ->
            val rowLayout = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            }
            row.forEach { entry -> rowLayout.addView(buildBulbCell(entry)) }
            if (row.size == 1) {
                rowLayout.addView(android.view.View(this).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, 1, 1f)
                })
            }
            container.addView(rowLayout)
        }
    }

    private fun buildBulbCell(entry: BulbEntry): android.widget.LinearLayout {
        val cell = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            // UI-3 (Ed): the bulb sections are CENTERED, not left-aligned.
            // The cell centres its children (the dot+label row and the
            // value) horizontally.
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(4); marginEnd = dp(4) }
            setBackgroundResource(com.assistant.overlay.R.drawable.panel_surface)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val top = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            // Wrap-content so the cell's CENTER_HORIZONTAL gravity centres
            // the dot+label group as a unit (a match-parent row would fill
            // the cell and the group would stay left).
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val dot = android.widget.TextView(this).apply {
            text = "●"
            textSize = 14f
            setTextColor(bulbColor(entry.state))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        val label = android.widget.TextView(this).apply {
            text = entry.label
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(themeColor(android.R.attr.textColorPrimary))
            // Wrap-content (not weight 1f) so the dot+label group stays a
            // compact unit the cell can centre; single line so a long
            // label never wraps and breaks the centring.
            maxLines = 1
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        top.addView(dot)
        top.addView(label)
        val value = android.widget.TextView(this).apply {
            text = entry.value
            textSize = 11f
            setTextColor(themeColor(android.R.attr.textColorSecondary))
            // Full-width row with centred text, so a long value (e.g. a
            // last-action name) wraps on centred lines instead of
            // overflowing the cell.
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        cell.addView(top)
        cell.addView(value)
        return cell
    }

    private fun renderRuntimeBulbs(runtime: Map<String, Any>) {
        fun bool(key: String, label: String): BulbEntry {
            val v = runtime[key] as? Boolean ?: false
            return BulbEntry(label, if (v) BulbState.GREEN else BulbState.YELLOW, if (v) "Ready" else "Waiting")
        }
        val pending = (runtime["busPending"] as? Number)?.toLong() ?: 0L
        renderBulbSection(
            com.assistant.overlay.R.id.runtimeBulbGrid,
            listOf(
                bool("permissionsVerified", "Permissions"),
                bool("accessibilityReady", "Accessibility"),
                bool("captureReady", "Capture"),
                bool("enginesWarm", "Engines warm"),
                bool("busEnabled", "Bus"),
                bool("runtimeReady", "Runtime ready"),
                BulbEntry("Bus pending", if (pending == 0L) BulbState.GREEN else BulbState.YELLOW, "$pending pending")
            )
        )
    }

    private fun renderHealthBulbs(health: Map<String, Any>) {
        val reasons = health["degradedReasons"]?.toString() ?: ""
        fun alive(key: String, label: String, reason: String): BulbEntry {
            val v = health[key] as? Boolean ?: false
            val state = when {
                v -> BulbState.GREEN
                reason.isNotEmpty() && reasons.contains(reason) -> BulbState.RED
                else -> BulbState.YELLOW
            }
            val value = when (state) {
                BulbState.GREEN -> "Alive"
                BulbState.RED -> "Issue"
                BulbState.YELLOW -> "Waiting"
            }
            return BulbEntry(label, state, value)
        }
        val evaluations = (health["evaluations"] as? Number)?.toLong() ?: 0L
        renderBulbSection(
            com.assistant.overlay.R.id.healthBulbGrid,
            listOf(
                alive("accessibilityAlive", "Accessibility", "accessibility-not-ready"),
                alive("overlayAlive", "Overlay", "overlay"),
                alive("frameAlive", "Frame", "frame-stale"),
                alive("decisionAlive", "Decision", "decision-stale"),
                alive("busAlive", "Bus", "bus-idle"),
                alive("dispatchAlive", "Dispatch", "dispatch"),
                alive("gameplayAlive", "Gameplay", "gameplay-idle"),
                BulbEntry("Health checks", if (evaluations > 0) BulbState.GREEN else BulbState.YELLOW, "$evaluations checks")
            )
        )
    }

    private fun renderRegistryBulbs(registry: Map<String, Any>) {
        fun count(key: String, label: String): BulbEntry {
            val v = (registry[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        renderBulbSection(
            com.assistant.overlay.R.id.registryBulbGrid,
            listOf(
                count("engines", "Engines"),
                count("collectCycles", "Collect cycles"),
                count("contributed", "Contributed"),
                count("generation", "Generation"),
                count("collisions", "Collisions")
            )
        )
    }

    // UI-3: FRAME bulbs, from FrameAssembler.frameRuntimeSnapshot() — the
    // same live source the old dump's FRAME section read. The snapshot
    // carries "state" = "cold" only while no frame has ever been
    // assembled; once a frame exists the map has no "state" key, so the
    // bulb shows "live". Nothing here is hardcoded: every value comes
    // from the live snapshot map passed in.
    private fun renderFrameBulbs(frame: Map<String, Any>) {
        fun count(key: String, label: String): BulbEntry {
            val v = (frame[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        fun flag(key: String, label: String, on: String, off: String): BulbEntry {
            val v = frame[key] as? Boolean ?: false
            return BulbEntry(label, if (v) BulbState.GREEN else BulbState.YELLOW, if (v) on else off)
        }
        val state = frame["state"]?.toString() ?: "live"
        renderBulbSection(
            com.assistant.overlay.R.id.frameBulbGrid,
            listOf(
                count("frames", "Frames"),
                BulbEntry("State", if (state == "live") BulbState.GREEN else BulbState.YELLOW, state),
                flag("trusted", "Trusted", "Trusted", "Untrusted"),
                flag("hasBall", "Ball", "Seen", "Not seen"),
                count("players", "Players"),
                count("opponents", "Opponents")
            )
        )
    }

    // UI-3: DECISION bulbs, from RuntimeDecisionLoop.
    // decisionRuntimeSnapshot() — the same live source the old dump's
    // DECISION section read. The idle counters say WHY decisions are not
    // routing (untrusted frame, no contribution, gate blocked, route
    // rejected, choose-null); a counter that is counting is GREEN, a
    // counter at 0 is YELLOW (waiting), same rule as the REGISTRY
    // counters. Nothing here is hardcoded: every value comes from the
    // live snapshot map passed in.
    private fun renderDecisionBulbs(decision: Map<String, Any>) {
        fun count(key: String, label: String): BulbEntry {
            val v = (decision[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        val lastAction = decision["lastAction"]?.toString() ?: "none"
        renderBulbSection(
            com.assistant.overlay.R.id.decisionBulbGrid,
            listOf(
                count("decisions", "Decisions"),
                count("routed", "Routed"),
                count("idleUntrusted", "Idle untrusted"),
                count("idleNoContribution", "Idle no-contribution"),
                count("gateBlocked", "Gate blocked"),
                count("routeRejected", "Route rejected"),
                count("chooseNull", "Choose null"),
                BulbEntry("Last action", if (lastAction != "none") BulbState.GREEN else BulbState.YELLOW, lastAction)
            )
        )
    }

    // UI-4: CONTRIBUTIONS bulbs, from ContributionRegistry.
    // contributionRuntimeSnapshot() (core) — the same live source the old
    // dump's CONTRIBUTIONS section read; all 20 keys are shown. Colour
    // rule differs by kind, because a drop counter is not a flow counter:
    // flow counters (offered, drained, accepted, consumed, emergency
    // offered/accepted) are GREEN when counting, YELLOW at 0; drop
    // counters (expired, stopped, UI-blocked, invalid, stale, capacity,
    // reservation, aim-null) are GREEN at 0 (nothing lost) and YELLOW
    // when dropping; pending is GREEN at 0 (nothing stuck). Emergency
    // rejected is RED when > 0 — it is the same "emergency-rejected"
    // degraded reason the health monitor and the Notification Room flag
    // as the app's one issue. droppedNonBest is structurally 0 (retained
    // non-best is the live counter) and shows as 0, truthfully.
    private fun renderContributionsBulbs(contributions: Map<String, Any>) {
        fun flow(key: String, label: String): BulbEntry {
            val v = (contributions[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        fun drops(key: String, label: String): BulbEntry {
            val v = (contributions[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v == 0L) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        val pending = (contributions["pending"] as? Number)?.toLong() ?: 0L
        val busPending = (contributions["busPending"] as? Number)?.toLong() ?: 0L
        val emergencyRejected = (contributions["emergencyRejected"] as? Number)?.toLong() ?: 0L
        renderBulbSection(
            com.assistant.overlay.R.id.contributionsBulbGrid,
            listOf(
                flow("offered", "Offered"),
                flow("superseded", "Superseded"),
                flow("drained", "Drained"),
                drops("expired", "Expired"),
                drops("droppedNonBest", "Dropped non-best"),
                flow("retainedNonBest", "Retained non-best"),
                BulbEntry("Pending", if (pending == 0L) BulbState.GREEN else BulbState.YELLOW, "$pending"),
                flow("busAccepted", "Accepted"),
                flow("busConsumed", "Consumed"),
                BulbEntry("Bus pending", if (busPending == 0L) BulbState.GREEN else BulbState.YELLOW, "$busPending"),
                drops("busStoppedDrops", "Stopped drops"),
                drops("busUiBlockedDrops", "UI-blocked drops"),
                drops("busInvalidDrops", "Invalid drops"),
                drops("busStaleDrops", "Stale drops"),
                drops("busCapacityDrops", "Capacity drops"),
                drops("busReservationDrops", "Reservation drops"),
                drops("busAimNull", "Aim null"),
                flow("emergencyOffered", "Emergency offered"),
                flow("emergencyAccepted", "Emergency accepted"),
                BulbEntry("Emergency rejected", if (emergencyRejected == 0L) BulbState.GREEN else BulbState.RED, "$emergencyRejected")
            )
        )
    }

    // UI-4: EXECUTION bulbs, from GestureExecutionAuthority.
    // executionRuntimeSnapshot() — the same live source the old dump's
    // EXECUTION section read and the mod menu reads. Requested/accepted
    // are flow counters (GREEN when counting); rejected/failed are loss
    // counters (GREEN at 0, YELLOW when > 0 — rejected > 0 is the normal
    // state when Bypass is OFF, so it is attention, not an error).
    // lastUpdatedMs (a raw epoch) and lastActionTelemetry (a nested map)
    // are NOT shown: a bulb cannot show a raw epoch or a nested map
    // meaningfully, and the old dump showed them only as raw text.
    private fun renderExecutionBulbs(execution: Map<String, Any>) {
        fun count(key: String, label: String): BulbEntry {
            val v = (execution[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        val rejected = (execution["rejected"] as? Number)?.toLong() ?: 0L
        val failed = (execution["failed"] as? Number)?.toLong() ?: 0L
        val lastOrigin = execution["lastOrigin"]?.toString() ?: "none"
        val lastAccepted = execution["lastAccepted"] as? Boolean ?: false
        renderBulbSection(
            com.assistant.overlay.R.id.executionBulbGrid,
            listOf(
                count("requested", "Requested"),
                count("accepted", "Accepted"),
                BulbEntry("Rejected", if (rejected == 0L) BulbState.GREEN else BulbState.YELLOW, "$rejected"),
                BulbEntry("Failed", if (failed == 0L) BulbState.GREEN else BulbState.YELLOW, "$failed"),
                BulbEntry("Last origin", if (lastOrigin != "none") BulbState.GREEN else BulbState.YELLOW, lastOrigin),
                BulbEntry("Last accepted", if (lastAccepted) BulbState.GREEN else BulbState.YELLOW, if (lastAccepted) "Accepted" else "Not accepted")
            )
        )
    }

    // UI-4: CONTROL MAPPING bulbs, from ControlMappingTrainer.
    // mappingRuntimeSnapshot() — the same live source the old dump's
    // CONTROL MAPPING section read. UI mode is GREEN only in a match
    // (IN_MATCH); max drag is GREEN once measured, YELLOW while
    // "unmeasured". lastThroughPressMs (a raw epoch) is NOT shown, for
    // the same reason as EXECUTION's lastUpdatedMs.
    private fun renderMappingBulbs(mapping: Map<String, Any>) {
        fun count(key: String, label: String): BulbEntry {
            val v = (mapping[key] as? Number)?.toLong() ?: 0L
            return BulbEntry(label, if (v > 0) BulbState.GREEN else BulbState.YELLOW, "$v")
        }
        fun flag(key: String, label: String, on: String, off: String): BulbEntry {
            val v = mapping[key] as? Boolean ?: false
            return BulbEntry(label, if (v) BulbState.GREEN else BulbState.YELLOW, if (v) on else off)
        }
        val uiMode = mapping["uiMode"]?.toString() ?: "UNKNOWN"
        val maxDragPx = mapping["maxDragPx"]?.toString() ?: "unmeasured"
        val lastMove = mapping["lastMove"]?.toString() ?: "none"
        renderBulbSection(
            com.assistant.overlay.R.id.mappingBulbGrid,
            listOf(
                BulbEntry("UI mode", if (uiMode == "IN_MATCH") BulbState.GREEN else BulbState.YELLOW, uiMode),
                flag("matchActive", "Match active", "Active", "Inactive"),
                count("observedFrames", "Observed frames"),
                count("settingsFrames", "Settings frames"),
                count("matchFrames", "Match frames"),
                count("probesRead", "Probes read"),
                count("trainedSlots", "Trained slots"),
                BulbEntry("Max drag", if (maxDragPx != "unmeasured") BulbState.GREEN else BulbState.YELLOW, maxDragPx),
                flag("maxDragProbeActive", "Drag probe", "Active", "Inactive"),
                count("maxDragProbeSamples", "Drag probe samples"),
                flag("throughPressCandidateActive", "Through-press", "Active", "Inactive"),
                BulbEntry("Last move", if (lastMove != "none") BulbState.GREEN else BulbState.YELLOW, lastMove)
            )
        )
    }

    // UI-4: EVENTS bulbs, from EventHubs.eventRuntimeSnapshot() (core) —
    // the three channels (system, runtime, gameplay) the old dump's
    // EVENTS section read, each with its emitted count and last event
    // name. Per channel, lastUpdatedMs (a raw epoch) and history (the
    // bounded-ring size, capped at 120) are NOT shown: neither is a live
    // signal a bulb can show meaningfully.
    private fun renderEventsBulbs(events: Map<String, Any>) {
        fun channel(key: String, label: String): List<BulbEntry> {
            val ch = events[key] as? Map<*, *>
            if (ch == null) {
                return listOf(
                    BulbEntry("$label emitted", BulbState.YELLOW, "0"),
                    BulbEntry("$label last", BulbState.YELLOW, "none")
                )
            }
            val emitted = (ch["emitted"] as? Number)?.toLong() ?: 0L
            val lastName = ch["lastName"]?.toString() ?: "none"
            return listOf(
                BulbEntry("$label emitted", if (emitted > 0) BulbState.GREEN else BulbState.YELLOW, "$emitted"),
                BulbEntry("$label last", if (lastName != "none") BulbState.GREEN else BulbState.YELLOW, lastName)
            )
        }
        renderBulbSection(
            com.assistant.overlay.R.id.eventsBulbGrid,
            channel("system", "System") + channel("runtime", "Runtime") + channel("gameplay", "Gameplay")
        )
    }

    override fun onPause() {
        hubRefreshHandler.removeCallbacks(hubRefreshTick)
        super.onPause()
    }

    // F-AUTOSTART-1: save the permission-pipeline state so the flow
    // survives the settings round-trip even if HyperOS kills the
    // process while Ed is in a settings page. onResume re-enters the
    // stage machine from the restored stage, so the flow continues
    // instead of dying silently. When the pipeline completes (or the
    // user taps Stop) permissionPipelineActive is already false, so
    // nothing stale is ever restored.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PIPELINE_ACTIVE, permissionPipelineActive)
        outState.putString(KEY_PERMISSION_STAGE, permissionStage.name)
    }
}
