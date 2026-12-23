package com.assistant

// F49_PATCH_V1

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.graphics.toColorInt

import com.assistant.overlay.interceptor.DispatcherDesyncGuard
import com.assistant.overlay.interceptor.InterceptionRuntimeRegistry
import com.assistant.overlay.repository.GoalkeeperRepository
import com.assistant.overlay.repository.GoalkeeperRuntimeState
import com.assistant.overlay.repository.InterceptionRepository
import com.assistant.controlroom.ui.ThemeTokens
import com.assistant.diagnostic.InAppLiveDisplay
import com.assistant.diagnostic.RuntimeLogger

class ModMenuController(private val context: Context) {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ModMenuController")

    private val fpsPreferences by lazy { context.getSharedPreferences("splendor_capture", Context.MODE_PRIVATE) }

    init {
        val migrated20 = fpsPreferences.getBoolean("migrated_20fps_4gb_v396", false)
        val saved = if (!migrated20) {
            fpsPreferences.edit {
                putInt("target_fps", 20)
                putBoolean("migrated_20fps_4gb_v396", true)
            }
            20
        } else {
            fpsPreferences.getInt("target_fps", 20)
        }
        com.assistant.MemoryCaptureGateEngine.setTargetFps(saved)
        // SPLENDOR_P11_D15: restore the persisted bypass flag before the
        // switch is built (createView reads the registry value). The flag
        // used to reset to `true` on every process start with no record of
        // what it had been, and an unlogged tap could flip it to false and
        // silently kill all gesture dispatch. (InterceptionRepository was
        // read first: its state/bridge sync exactly 4 fields and carry no
        // bypass field, so the in-file SharedPreferences pattern already
        // used here for target_fps is the fitting store.)
        InterceptionRuntimeRegistry.keeperAutonomyEnabled = fpsPreferences.getBoolean("bypass_touch_gate", true)
        // SPLIT (2026-12-01): INT no-touch autonomy is a separate flag
        // with its own pref ("interception_autonomy", default true), so a
        // user who never touches the new switch sees exactly the old
        // behaviour (both ON) and an existing keeper preference migrates
        // untouched under its old key.
        InterceptionRuntimeRegistry.interceptionAutonomyEnabled = fpsPreferences.getBoolean("interception_autonomy", true)
        try {
            RuntimeLogger.log(
                "MODMENU_INIT targetFps=$saved keeperAutonomy=${InterceptionRuntimeRegistry.keeperAutonomyEnabled} interceptionAutonomy=${InterceptionRuntimeRegistry.interceptionAutonomyEnabled}",
                "OVERLAY"
            )
        } catch (_: Throwable) { }
    }

    /* Colour tokens: accent #7C4DFF, background #070B14, muted text #9FB3D1 (same values
       as the app theme and layouts). Restyle here only. */
    private companion object {
        const val ACCENT = ThemeTokens.ACCENT_HEX
        const val BG = ThemeTokens.BG_HEX
        const val TEXT_MUTED = ThemeTokens.TEXT_MUTED_HEX
        const val PANEL_BG = ThemeTokens.PANEL_BG_HEX
        const val ORB_BG = ThemeTokens.ORB_BG_HEX
    }

    // SPLENDOR_F34_TICKER_LEAK: controller-owned single ticker loop.
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusRunnable = object : Runnable {
        override fun run() {
            if (!isShown) return
            try {
                statusView?.text = liveStatusLine()
            } catch (_: Throwable) {}
            // no59 ITEM 4: STOPPED — the 1s status ticker no longer
            // re-arms. InAppLiveDisplay is the single switch (default
            // OFF): with it off the line updates once, when
            // startStatusTicker() posts this runnable, and then only on
            // the next show(). File logging is untouched by this flag.
            if (InAppLiveDisplay.liveRefreshAllowed()) {
                statusHandler.postDelayed(this, 1000L)
            }
        }
    }
    private fun startStatusTicker() {
        statusHandler.removeCallbacks(statusRunnable)
        statusHandler.postDelayed(statusRunnable, 1000L)
    }
    private fun stopStatusTicker() {
        statusHandler.removeCallbacks(statusRunnable)
    }
    private var windowManager: WindowManager? = null
    private var menuView: View? = null
    private var launcherView: View? = null
    private var isShown = false
    private var isLauncherShown = false
    private var statusView: TextView? = null

    private val smartRepo by lazy { SmartAssistRepository(context) }
    // No63-D16: shared() — see GoalkeeperRepository; direct construction
    // used to create a second instance with its own stale flow.
    private val goalkeeperRepo by lazy { GoalkeeperRepository.shared(context) }
    private val interceptionRepo by lazy { InterceptionRepository.shared(context) }

    // Hide-button position memory: the menu and its launcher orb reopen
    // where the user last left them, in the "splendor_capture" store
    // alongside target_fps / bypass_touch_gate / joystick_use_measured_centre.
    // Missing keys -> (40, 120), today's fixed spot. A corrupt read or a
    // negative stored value -> clamped to >= 0, else the default. Never
    // throws: a bad read falls back to the default, so the menu and orb
    // can never be left unreachable. (No display size is read here — the
    // file uses no display metrics, so there is no upper-bound clamp;
    // the orb stays draggable and can be pulled back by hand.)
    private fun restoredMenuX(): Int = try {
        fpsPreferences.getInt("modmenu_x", 40).coerceAtLeast(0)
    } catch (_: Throwable) { 40 }

    private fun restoredMenuY(): Int = try {
        fpsPreferences.getInt("modmenu_y", 120).coerceAtLeast(0)
    } catch (_: Throwable) { 120 }

    private fun persistMenuPosition(x: Int, y: Int) {
        try {
            fpsPreferences.edit {
                putInt("modmenu_x", x.coerceAtLeast(0))
                putInt("modmenu_y", y.coerceAtLeast(0))
            }
        } catch (_: Throwable) {}
    }

    /** G5: true while the Mod Menu panel is on screen. Read by OverlayService.isModMenuOpen(). */
    fun isMenuShown(): Boolean = isShown

    fun show() {
        if (isShown) return
        windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (windowManager == null) return

        val layoutParams = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            format = PixelFormat.TRANSLUCENT
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.START
            x = restoredMenuX()
            y = restoredMenuY()
        }

        menuView = createView()
        try {
            windowManager?.addView(menuView, layoutParams)
            isShown = true
            // SPLENDOR_P12_T4_SELFMASK: the menu overlay was never
            // published, so OCR read the app's own MOD MENU. Publish
            // after layout (post) so the view has real bounds.
            menuView?.post { com.assistant.vision.OverlaySelfMask.publishView("modmenu", menuView) }
        } catch (_: Throwable) {
            isShown = false
        }
    }

    fun hide() {
        stopStatusTicker()
        if (!isShown || menuView == null) {
            isShown = false
            return
        }
        try {
            windowManager?.removeView(menuView)
        } catch (_: Throwable) {}
        com.assistant.vision.OverlaySelfMask.clear("modmenu")
        menuView = null
        isShown = false
    }

    /**
     * Compact always-on-screen affordance. This is the hide tab a real mod
     * menu needs: after collapsing, the user can reopen the panel from inside
     * the game without returning to Splendor-Assist.
     */
    fun showLauncher() {
        if (isLauncherShown) return
        val wm = windowManager ?: return
        val lp = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            format = PixelFormat.TRANSLUCENT
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.START
            x = restoredMenuX()
            y = restoredMenuY()
        }

        var dragX = 0
        var dragY = 0
        var downX = 0f
        var downY = 0f
        var moved = false

        val orb = object : androidx.appcompat.widget.AppCompatTextView(context) {
            override fun performClick(): Boolean {
                super.performClick()
                hideLauncher()
                show()
                return true
            }
        }.apply {
            text = "\u2699"
            setTextColor(ACCENT.toColorInt())
            textSize = 20f
            setBackgroundColor(ORB_BG.toColorInt())
            setPadding(24, 12, 24, 12)
        }
        orb.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragX = lp.x; dragY = lp.y
                    downX = event.rawX; downY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - downX) > 12f ||
                        kotlin.math.abs(event.rawY - downY) > 12f) moved = true
                    lp.x = dragX + (event.rawX - downX).toInt()
                    lp.y = dragY + (event.rawY - downY).toInt()
                    windowManager?.updateViewLayout(orb, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) persistMenuPosition(lp.x, lp.y) else view.performClick()
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(orb, lp)
            launcherView = orb
            isLauncherShown = true
        } catch (_: Throwable) {
            isLauncherShown = false
        }
    }

    fun hideLauncher() {
        if (!isLauncherShown || launcherView == null) return
        try {
            windowManager?.removeView(launcherView)
        } catch (_: Throwable) {}
        launcherView = null
        isLauncherShown = false
    }

    /**
     * Reads the live runtime pipeline, not the toggle values the user just
     * typed. GAME/CAP/TRUST come from the same gates that decide whether a
     * gesture may be dispatched at all, so an UNTRUSTED frame here explains
     * why nothing is reaching the screen.
     */
    private fun liveStatusLine(): String {
        val runtime = RuntimeCoordinator.runtimeState()
        val frame = FrameAssembler.frameRuntimeSnapshot()
        val decision = RuntimeDecisionLoop.decisionRuntimeSnapshot()
        val execution = GestureExecutionAuthority.executionRuntimeSnapshot()
        // Truthful counters (Ed, 2026-11-23): DEC/ROUTED/EXEC above read
        // only the RDL + GEA snapshots, so they are structurally blind to
        // the keeper/interception emergency lane, which bypasses the RDL.
        // The lane's offers ARE counted here — bus accepted/consumed and
        // the emergency offered/accepted/rejected, from the same live
        // contribution snapshot the control rooms read. Display only:
        // DEC/ROUTED/EXEC counting itself is unchanged.
        val contributions =
            com.assistant.execution.ContributionRegistry.contributionRuntimeSnapshot()
        val busAccepted = (contributions["busAccepted"] as? Number)?.toLong() ?: 0L
        val busConsumed = (contributions["busConsumed"] as? Number)?.toLong() ?: 0L
        val resvDrops = (contributions["busReservationDrops"] as? Number)?.toLong() ?: 0L
        val emgOffered = (contributions["emergencyOffered"] as? Number)?.toLong() ?: 0L
        val emgAccepted = (contributions["emergencyAccepted"] as? Number)?.toLong() ?: 0L
        val emgRejected = (contributions["emergencyRejected"] as? Number)?.toLong() ?: 0L
        val trusted = frame["trusted"] as? Boolean ?: false
        val capture = runtime["captureReady"] as? Boolean ?: false
        val accepted = (execution["accepted"] as? Number)?.toLong() ?: 0L
        val rejected = (execution["rejected"] as? Number)?.toLong() ?: 0L
        val decisions = (decision["decisions"] as? Number)?.toLong() ?: 0L
        val routed = (decision["routed"] as? Number)?.toLong() ?: 0L
        val statusLine = StringBuilder()
        statusLine.append("GAME=").append(onOff(VisionTrust.isGameForeground()))
            .append(" [").append(VisionTrust.gameOverrideMode()).append("]")
        statusLine.append(" CAP=").append(onOff(capture))
        statusLine.append(" TRUST=").append(onOff(trusted))
            .append(" [").append(VisionTrust.trustOverrideMode()).append("]")
        statusLine.append("\n")
        val budget = OsThermalAndPerformanceBridge.snapshot()
        statusLine.append("MODE=").append(SmartAssistRepository.assistMode().name)
        statusLine.append(" PSS=").append(budget.pssMb).append("MB")
        statusLine.append(" THERM=").append(budget.thermalLabel)
        statusLine.append("\n")
        statusLine.append("SA=").append(onOff(SmartAssistRepository.enabled()))
        statusLine.append(" GK=").append(onOff(GoalkeeperRuntimeState.enabled))
        statusLine.append(" INT=").append(onOff(InterceptionRuntimeRegistry.enabled))
        statusLine.append("\n")
        statusLine.append("DEC=").append(decisions)
        statusLine.append(" ROUTED=").append(routed)
        statusLine.append(" EXEC=").append(accepted).append("/").append(rejected)
        statusLine.append(" KPR=").append(onOff(InterceptionRuntimeRegistry.keeperAutonomyEnabled))
        statusLine.append(" IPR=").append(onOff(InterceptionRuntimeRegistry.interceptionAutonomyEnabled))
        statusLine.append("\n")
        statusLine.append("BUS=").append(busAccepted).append("/").append(busConsumed)
        statusLine.append(" RESV_DROP=").append(resvDrops)
        statusLine.append("\n")
        // EMG order is offered/accepted/rejected — the keeper lane's
        // offers, which ROUTED above never sees.
        statusLine.append("EMG=").append(emgOffered).append("/").append(emgAccepted).append("/").append(emgRejected)
        statusLine.append("\n")
        statusLine.append("AWR=").append(InterceptionRuntimeRegistry.awareness)
        statusLine.append(" AUTH=").append(SmartAssistRepository.configuration().authority)
        return statusLine.toString()
    }

    private fun onOff(value: Boolean): String = if (value) "ON" else "OFF"

    private fun overrideSelector(flag: String, label: String): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 4)
        }
        row.addView(TextView(context).apply { text = label; setTextColor(Color.WHITE); textSize = 12f })
        val choices = android.widget.RadioGroup(context).apply { orientation = android.widget.RadioGroup.HORIZONTAL }
        val modes = OverrideStore.Mode.values()
        modes.forEach { mode ->
            val button = android.widget.RadioButton(context).apply {
                id = View.generateViewId()
                text = mode.name
                tag = mode
                setTextColor(Color.WHITE)
                isChecked = OverrideStore.mode(flag) == mode
            }
            choices.addView(button)
        }
        choices.setOnCheckedChangeListener { group, checkedId ->
            val selected = group.findViewById<android.widget.RadioButton>(checkedId)?.tag as? OverrideStore.Mode
            if (selected != null) OverrideStore.setMode(flag, selected)
        }
        row.addView(choices)
        return row
    }

    private fun createView(): View {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        val mainLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL_BG.toColorInt())
            setPadding(24, 20, 24, 20)
        }

        val headerLayout = object : LinearLayout(context) {
            override fun performClick(): Boolean = super.performClick()
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(context).apply {
            text = "⚡ SPLENDOR MOD MENU"
            setTextColor(ACCENT.toColorInt())
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val toggleBtn = Button(context).apply {
            text = "―"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 14f
        }

        headerLayout.addView(title)
        headerLayout.addView(toggleBtn)
        mainLayout.addView(headerLayout)

        val contentScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(480, 600)
        }

        val contentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // #153 (Train button, Ed 2026-11-30): on-demand slot training for
        // the button-config tab on screen, at the TOP of the Mod Menu. The
        // automatic "train complete" popup never appeared in v336 (the
        // trainer never saw the config page that session), and Ed will not
        // rely on something he cannot see — so the button is the trigger
        // and it reports what happened on EVERY tap (Toast + log). It
        // trains the CURRENT tab only; when the tab cannot be determined
        // it trains nothing and says so. Manual-only: it never trains on
        // menu open, and the automatic learning path is untouched.
        val btnTrainTab = Button(context).apply {
            text = "Train This Tab"
            setTextColor(Color.WHITE)
            setBackgroundColor(ACCENT.toColorInt())
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(24, 16, 24, 16)
            setOnClickListener {
                val tabBefore = ControlMappingTrainer.currentConfigTab
                val result = ControlMappingTrainer.requestManualTrain()
                val tabName = when (tabBefore) {
                    ControlMappingTrainer.ConfigTab.ATTACKING -> "Attacking"
                    ControlMappingTrainer.ConfigTab.DEFENDING -> "Defending"
                    else -> null
                }
                val msg = when (result) {
                    ControlMappingTrainer.ManualTrainRequest.OK ->
                        "Training $tabName — watch for confirmation"
                    ControlMappingTrainer.ManualTrainRequest.NOT_ON_CONFIG_PAGE ->
                        "Open the button-config page first (Settings → Play Settings → button configuration)"
                    ControlMappingTrainer.ManualTrainRequest.TAB_UNKNOWN ->
                        "Could not tell which tab is showing — training nothing. Move the menu off the tabs and try again."
                    ControlMappingTrainer.ManualTrainRequest.TAB_STALE ->
                        "Tab reading is stale — wait a moment on the config page and try again."
                    ControlMappingTrainer.ManualTrainRequest.ALREADY_TRAINED ->
                        "Already trained — all 4 buttons learned."
                }
                try {
                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {}
                try {
                    RuntimeLogger.log("MODMENU Train button tapped result=$result tab=$tabBefore", "TRAINER")
                } catch (_: Throwable) {}
            }
        }
        contentContainer.addView(btnTrainTab)

        // #159: manual override — Ed asserts the tab when the classifier
        // cannot (fx0x: tab stayed UNKNOWN because the SETTINGS gate never
        // fired). Same Toast + log path as btnTrainTab above.
        fun addOverrideButton(label: String, tab: ControlMappingTrainer.ConfigTab) {
            val btn = Button(context).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(ACCENT.toColorInt())
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setPadding(24, 16, 24, 16)
                setOnClickListener {
                    val result = ControlMappingTrainer.requestManualTrainOverride(tab)
                    val tabName = if (tab == ControlMappingTrainer.ConfigTab.ATTACKING) "Attacking" else "Defending"
                    val msg = when (result) {
                        ControlMappingTrainer.ManualTrainRequest.OK -> "Training $tabName (override) — watch for confirmation"
                        ControlMappingTrainer.ManualTrainRequest.ALREADY_TRAINED -> "Already trained — all 4 buttons learned."
                        else -> "Could not start $tabName training ($result)."
                    }
                    try { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                    try { RuntimeLogger.log("MODMENU Train override tapped tab=$tab result=$result", "TRAINER") } catch (_: Throwable) {}
                }
            }
            contentContainer.addView(btn)
        }
        addOverrideButton("Train Attacking (override)", ControlMappingTrainer.ConfigTab.ATTACKING)
        addOverrideButton("Train Defending (override)", ControlMappingTrainer.ConfigTab.DEFENDING)

        // #161b (User-Guided PANEL, Ed's correction 2026-11-30 23:01 WAT):
        // #161 opened UserGuidedRoomActivity with FLAG_ACTIVITY_NEW_TASK +
        // startActivity — a separate foreground Activity. Tapping it took
        // Ed OUT of the game app, and going back restarted the game.
        // That is NOT what he asked for. The three buttons now live in a
        // collapsible inner panel INSIDE this same Mod Menu overlay
        // window: the top button toggles the panel open/closed in place,
        // the Mod Menu stays alive, no Activity is ever launched, no
        // Intent leaves the overlay, the game is never backgrounded.
        // Same 3 wirings as the old room (same calls, same Toast + log
        // confirmation per tap): Re-sync -> PhysicalTouchGeteventPoller.ensureRunning() +
        // DispatcherDesyncGuard.reset(), Freeze ->
        // DiagnosticsAuthority.requestCollection("manual-freeze"),
        // Restart -> OverlayService.requestAutoHealSilent().
        // UserGuidedRoomActivity.kt + its Manifest entry are DELETED
        // (Phase 2 push, 2026-11-30): James proved deletion safe with an
        // authenticated repo-wide grep — only 3 files referenced it, all
        // handled. Nothing in this file references it.
        val userGuidedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL_BG.toColorInt())
            setPadding(16, 16, 16, 16)
            visibility = View.GONE
        }
        // One manual-action button inside the panel. Runs [action] on
        // tap, shows its returned message as a Toast, logs the same
        // message — the Train-button / old-room standard: visible
        // confirmation on every tap, never silent.
        fun addUserGuidedButton(label: String, action: () -> String) {
            val btn = Button(context).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(ThemeTokens.BUTTON)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setPadding(24, 16, 24, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
                setOnClickListener {
                    val msg = try { action() } catch (t: Throwable) { "$label failed (${t.javaClass.simpleName})" }
                    try { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                    try { RuntimeLogger.log("USER_GUIDED $msg", "USER_GUIDED") } catch (_: Throwable) {}
                }
            }
            userGuidedPanel.addView(btn)
        }
        addUserGuidedButton("👆  Re-sync Touch") {
            val pollerRunning = try {
                PhysicalTouchGeteventPoller.ensureRunning()
                PhysicalTouchGeteventPoller.isRunning()
            } catch (_: Throwable) { false }
            try { DispatcherDesyncGuard.reset() } catch (_: Throwable) {}
            "Touch re-sync requested — getevent poller running=$pollerRunning, desync guard reset"
        }
        addUserGuidedButton("❄  Freeze Snapshot") {
            try { DiagnosticsAuthority.requestCollection("manual-freeze") } catch (_: Throwable) {}
            "Freeze snapshot requested — check deathwatch/systemview.txt (max once per 60s)"
        }
        addUserGuidedButton("↻  Restart Capture") {
            val result = try { OverlayService.requestAutoHealSilent() } catch (t: Throwable) { "EXCEPTION:${t.javaClass.simpleName}" }
            "Capture restart requested — auto-heal result=$result"
        }
        val btnUserGuidedRoom = Button(context).apply {
            text = "User-Guided Room ▸"
            setTextColor(Color.WHITE)
            setBackgroundColor(ACCENT.toColorInt())
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(24, 16, 24, 16)
            setOnClickListener {
                val opening = userGuidedPanel.visibility != View.VISIBLE
                userGuidedPanel.visibility = if (opening) View.VISIBLE else View.GONE
                text = if (opening) "User-Guided Room ▾" else "User-Guided Room ▸"
                try { RuntimeLogger.log("MODMENU User-Guided panel ${if (opening) "opened" else "closed"} (in place, no Activity)", "USER_GUIDED") } catch (_: Throwable) {}
            }
        }
        contentContainer.addView(btnUserGuidedRoom)
        contentContainer.addView(userGuidedPanel)

        val swSmart = Switch(context).apply {
            text = "Smart Assist Engine"
            setTextColor(Color.WHITE)
            isChecked = SmartAssistRepository.enabled()
            setOnCheckedChangeListener { _, isChecked ->
                smartRepo.updateEnabled(isChecked)
                OverlayService.activeButtonHubOverlay?.refreshVisibilityAndLayout(force = true)
            }
        }
        contentContainer.addView(swSmart)

        val btnAssistMode = Button(context).apply {
            fun labelFor(mode: AssistMode) = "Mode: ${mode.label}"
            text = labelFor(SmartAssistRepository.assistMode())
            setTextColor(Color.WHITE)
            setBackgroundColor("#232B45".toColorInt())
            isAllCaps = false
            setOnClickListener {
                val modes = AssistMode.entries
                val next = modes[(SmartAssistRepository.assistMode().ordinal + 1) % modes.size]
                smartRepo.updateAssistMode(next)
                text = labelFor(next)
                OverlayService.activeButtonHubOverlay?.refreshVisibilityAndLayout(force = true)
                statusView?.text = liveStatusLine()
            }
        }
        contentContainer.addView(btnAssistMode)

        val swVisualHud = Switch(context).apply {
            text = "Visual Tactical HUD Cues (Read-Only)"
            setTextColor(Color.rgb(128, 216, 255))
            isChecked = SmartAssistRepository.visualHudOverlayEnabled()
            setOnCheckedChangeListener { _, isChecked ->
                smartRepo.updateVisualHudOverlayEnabled(isChecked)
                OverlayService.refreshTacticalHudVisibility()
            }
        }
        contentContainer.addView(swVisualHud)

        val swButtonHubPads = Switch(context).apply {
            text = "Overlay Button Hubs (Pass/Through/Shoot)"
            setTextColor(Color.rgb(105, 240, 174))
            isChecked = OverlayService.activeButtonHubOverlay?.actionPadsEnabled
                ?: com.assistant.hub.ButtonHubCoordinator.overlayPadsEnabled
            setOnCheckedChangeListener { _, isChecked ->
                com.assistant.hub.ButtonHubCoordinator.overlayPadsEnabled = isChecked
                OverlayService.activeButtonHubOverlay?.actionPadsEnabled = isChecked
            }
        }
        contentContainer.addView(swButtonHubPads)

        val swManualGkButton = Switch(context).apply {
            text = "Manual GK Overlay Button (Zero Auto-Fire)"
            setTextColor(Color.rgb(255, 213, 79))
            isChecked = OverlayService.activeButtonHubOverlay?.manualGkPadEnabled ?: true
            setOnCheckedChangeListener { _, isChecked ->
                OverlayService.activeButtonHubOverlay?.manualGkPadEnabled = isChecked
            }
        }
        contentContainer.addView(swManualGkButton)

        val swPanic = Switch(context).apply {
            text = "Panic Emergency Mode"
            setTextColor("#FF5252".toColorInt())
            isChecked = SmartAssistRepository.panicActive()
            setOnCheckedChangeListener { _, isChecked ->
                smartRepo.updatePanicMode(isChecked)
            }
        }
        contentContainer.addView(swPanic)

        val swKeeper = Switch(context).apply {
            text = "Omnipotent Goalkeeper"
            setTextColor(Color.WHITE)
            isChecked = GoalkeeperRuntimeState.enabled
            setOnCheckedChangeListener { _, isChecked ->
                goalkeeperRepo.updateEnabled(isChecked)
            }
        }
        contentContainer.addView(swKeeper)

        val swIntercept = Switch(context).apply {
            text = "Interception"
            setTextColor(Color.WHITE)
            isChecked = InterceptionRuntimeRegistry.enabled
            setOnCheckedChangeListener { _, isChecked ->
                interceptionRepo.updateEnabled(isChecked)
                InterceptionRuntimeRegistry.enabled = isChecked
            }
        }
        contentContainer.addView(swIntercept)

        val swAutoIntercept = Switch(context).apply {
            text = "Auto-intercept"
            setTextColor(Color.WHITE)
            isChecked = InterceptionRuntimeRegistry.autoIntercept
            setOnCheckedChangeListener { _, isChecked ->
                interceptionRepo.updateAutoIntercept(isChecked)
                InterceptionRuntimeRegistry.autoIntercept = isChecked
            }
        }
        contentContainer.addView(swAutoIntercept)

        // Phase 0 #3 (PerSourceTouchPolicy): this switch is re-scoped. It used
        // to bypass the touch gate GLOBALLY (every source dispatched without
        // touch). It now controls ONLY whether the GOALKEEPER may dispatch
        // without touch. SMART_ASSIST (incl. the OCR pipe) and STUTTER
        // always require touch, and the switch can no longer bypass them.
        // The SharedPreferences key is unchanged ("bypass_touch_gate",
        // default true) so an existing user preference is preserved.
        // SPLIT (2026-12-01): INTERCEPTION has its own switch below
        // ("INT dispatch without touch", pref "interception_autonomy").
        // Before the split one switch governed both autonomous sources, so
        // the log could not tell which source's autonomy caused a ghost
        // touch. Turning this keeper switch OFF revokes only the keeper's
        // no-touch right; it does not disable the keeper engine.
        val swTouchGateBypass = Switch(context).apply {
            text = "Keeper dispatch without touch"
            setTextColor(Color.WHITE)
            isChecked = InterceptionRuntimeRegistry.keeperAutonomyEnabled
            setOnCheckedChangeListener { _, isChecked ->
                InterceptionRuntimeRegistry.keeperAutonomyEnabled = isChecked
                fpsPreferences.edit { putBoolean("bypass_touch_gate", isChecked) }
                RuntimeLogger.log("ModMenu keeperAutonomyEnabled toggled source=ModMenu switch value=$isChecked (now governs autonomous GOALKEEPER only; SMART_ASSIST/STUTTER always require touch; never authorises injection over a live finger)", "SMART_ASSIST")
            }
        }
        contentContainer.addView(swTouchGateBypass)

        // SPLIT (2026-12-01): the INT half of the old shared
        // "Keeper/INT dispatch without touch" switch. Same pattern as the
        // keeper switch above, own flag + own pref, default true so the
        // split is behaviour-preserving for a user who never touches it.
        val swIntAutonomy = Switch(context).apply {
            text = "INT dispatch without touch"
            setTextColor(Color.WHITE)
            isChecked = InterceptionRuntimeRegistry.interceptionAutonomyEnabled
            setOnCheckedChangeListener { _, isChecked ->
                InterceptionRuntimeRegistry.interceptionAutonomyEnabled = isChecked
                fpsPreferences.edit { putBoolean("interception_autonomy", isChecked) }
                RuntimeLogger.log("ModMenu interceptionAutonomyEnabled toggled source=ModMenu switch value=$isChecked (now governs autonomous INTERCEPTION only; SMART_ASSIST/STUTTER always require touch; never authorises injection over a live finger)", "SMART_ASSIST")
            }
        }
        contentContainer.addView(swIntAutonomy)

        // RC1 anchor fix (2026-11-24): A/B the joystick origin live.
        // ON = measured centre (Ed's 13 screenshots); OFF = the trained
        // anchor (0.182, 0.648). Flipping re-records the verdict, clears
        // the locked maxDrag radius and re-arms the probe so it
        // re-measures from the new origin — the evidence Q-N6-1 wanted,
        // without building a probe executor. Same pref + store as the
        // startup wiring in App.onCreate.
        val swJoyOrigin = Switch(context).apply {
            text = "Joystick origin: measured centre"
            setTextColor(Color.WHITE)
            isChecked = fpsPreferences.getBoolean("joystick_use_measured_centre", true)
            setOnCheckedChangeListener { _, isChecked ->
                fpsPreferences.edit { putBoolean("joystick_use_measured_centre", isChecked) }
                ButtonMappingEngine.recordProbeOutcome(isChecked)
                com.assistant.execution.DispatchBounds.setMaxDrag(null)
                ControlMappingTrainer.setMaxDragProbeActive(true)
                RuntimeLogger.log("JOY_ORIGIN verdict=${ButtonMappingEngine.probeOutcome()} source=ModMenu switch value=$isChecked", "TRAINER")
            }
        }
        contentContainer.addView(swJoyOrigin)

        val targetFpsLabel = TextView(context).apply {
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        val fpsValues = intArrayOf(30, 45, 60)
        val savedFps = com.assistant.MemoryCaptureGateEngine.targetFps
        targetFpsLabel.text = "Target capture FPS: ${savedFps}"
        contentContainer.addView(targetFpsLabel)
        val fpsSeek = SeekBar(context).apply {
            max = 2
            progress = fpsValues.indexOf(savedFps).coerceAtLeast(0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val fps = fpsValues[progress.coerceIn(0, fpsValues.lastIndex)]
                    targetFpsLabel.text = "Target capture FPS: $fps"
                    if (fromUser) {
                        com.assistant.MemoryCaptureGateEngine.setTargetFps(fps)
                        fpsPreferences.edit { putInt("target_fps", fps) }
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(fpsSeek)

        val swArmed = Switch(context).apply {
            text = "Armed (engine analysis + keeper actions)"
            setTextColor(Color.WHITE)
            isChecked = InterceptionRuntimeRegistry.armed
            setOnCheckedChangeListener { _, isChecked ->
                // No65-D26: persist like the neighbouring switches — the
                // switch used to write the registry only, so a restart
                // silently reset armed to true.
                interceptionRepo.updateArmed(isChecked)
                InterceptionRuntimeRegistry.armed = isChecked
            }
        }
        contentContainer.addView(swArmed)


        val tvPass = TextView(context).apply {
            text = "Pass Force Threshold: ${SmartAssistRepository.configuration().passThreshold}"
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvPass)

        val seekPass = SeekBar(context).apply {
            max = 100
            progress = SmartAssistRepository.configuration().passThreshold
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvPass.text = "Pass Force Threshold: $progress"
                    if (fromUser) {
                        val cfg = SmartAssistRepository.configuration()
                        smartRepo.updateThresholds(progress, cfg.shotThreshold, cfg.crossThreshold)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekPass)

        val tvShot = TextView(context).apply {
            text = "Shot Force Threshold: ${SmartAssistRepository.configuration().shotThreshold}"
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvShot)

        val seekShot = SeekBar(context).apply {
            max = 100
            progress = SmartAssistRepository.configuration().shotThreshold
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvShot.text = "Shot Force Threshold: $progress"
                    if (fromUser) {
                        val cfg = SmartAssistRepository.configuration()
                        smartRepo.updateThresholds(cfg.passThreshold, progress, cfg.crossThreshold)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekShot)

        val tvCross = TextView(context).apply {
            text = "Cross Force Threshold: ${SmartAssistRepository.configuration().crossThreshold}"
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvCross)

        val seekCross = SeekBar(context).apply {
            max = 100
            progress = SmartAssistRepository.configuration().crossThreshold
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvCross.text = "Cross Force Threshold: $progress"
                    if (fromUser) {
                        val cfg = SmartAssistRepository.configuration()
                        smartRepo.updateThresholds(cfg.passThreshold, cfg.shotThreshold, progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekCross)

        val tvStatus = TextView(context).apply {
            text = liveStatusLine()
            setTextColor("#00E676".toColorInt())
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 20, 0, 0)
        }
        statusView = tvStatus
        contentContainer.addView(tvStatus)

        // Goalkeeper controls that reach the engine state it actually reads.
        val swKeeperAggressive = Switch(context).apply {
            text = "Keeper Aggressive Push"
            setTextColor(Color.WHITE)
            isChecked = GoalkeeperRuntimeState.aggressiveMode
            setOnCheckedChangeListener { _, isChecked ->
                goalkeeperRepo.updateAggressiveMode(isChecked)
            }
        }
        contentContainer.addView(swKeeperAggressive)

        contentContainer.addView(overrideSelector("GAME", "GAME override"))
        contentContainer.addView(overrideSelector("TRUST", "TRUST override"))

        val tvKeeperPositioning = TextView(context).apply {
            text = "Keeper Positioning: " + GoalkeeperRuntimeState.positioning
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvKeeperPositioning)

        val seekKeeperPositioning = SeekBar(context).apply {
            max = 100
            progress = GoalkeeperRuntimeState.positioning
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvKeeperPositioning.text = "Keeper Positioning: " + progress
                    if (fromUser) goalkeeperRepo.updatePositioning(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekKeeperPositioning)

        val tvKeeperReactions = TextView(context).apply {
            text = "Keeper Reactions: " + GoalkeeperRuntimeState.reactions
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvKeeperReactions)

        val seekKeeperReactions = SeekBar(context).apply {
            max = 100
            progress = GoalkeeperRuntimeState.reactions
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvKeeperReactions.text = "Keeper Reactions: " + progress
                    if (fromUser) goalkeeperRepo.updateReactions(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekKeeperReactions)

        val tvAwareness = TextView(context).apply {
            text = "Awareness: ${InterceptionRuntimeRegistry.awareness}"
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvAwareness)

        val seekAwareness = SeekBar(context).apply {
            max = 100
            progress = InterceptionRuntimeRegistry.awareness
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvAwareness.text = "Awareness: $progress"
                    if (fromUser) {
                        // No65-D29: repo only — the direct registry write
                        // used to sit here too and defeated the repo clamp:
                        // the raw slider value was written straight to the
                        // registry after the repo save, so the live value
                        // raced the bridge's async sync. (No66-D48: the old
                        // comment claimed the repo clamped to 25..150 — it
                        // never did; InterceptionRepository clamps 0..100,
                        // the slider range. The repo save emits the clamped
                        // state and the bridge sets the registry from it —
                        // the keeper-reactions slider just above already
                        // uses this repo-only pattern.)
                        interceptionRepo.updateAwareness(progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekAwareness)

        val tvPrediction = TextView(context).apply {
            text = "Prediction: ${InterceptionRuntimeRegistry.prediction}"
            setTextColor(TEXT_MUTED.toColorInt())
            textSize = 12f
            setPadding(0, 12, 0, 4)
        }
        contentContainer.addView(tvPrediction)

        val seekPrediction = SeekBar(context).apply {
            max = 100
            progress = InterceptionRuntimeRegistry.prediction
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvPrediction.text = "Prediction: $progress"
                    if (fromUser) {
                        // No65-D29: repo only — same clamp-defeating double
                        // write as the awareness slider above (the raw
                        // 0..100 value overwrote the repo-clamped value and
                        // raced the bridge sync). No66-D48: the repo clamp
                        // is 0..100, not 25..150 as the old comment said.
                        interceptionRepo.updatePrediction(progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        contentContainer.addView(seekPrediction)

        // SPLENDOR_F34_TICKER_LEAK: controller-owned single ticker, re-scheduled only while shown.
        startStatusTicker()

        contentScroll.addView(contentContainer)
        mainLayout.addView(contentScroll)

        // Real hide: collapse the panel and leave a compact launcher orb so the
        // menu stays reachable while the game is in the foreground.
        toggleBtn.setOnClickListener {
            hide()
            showLauncher()
        }

        headerLayout.setOnTouchListener { view, event ->
            val lp = mainLayout.layoutParams as? WindowManager.LayoutParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = initialX + (event.rawX - initialTouchX).toInt()
                    lp.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager?.updateViewLayout(mainLayout, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    persistMenuPosition(lp.x, lp.y)
                    view.performClick()
                    true
                }
                else -> false
            }
        }

        return mainLayout
    }
}
