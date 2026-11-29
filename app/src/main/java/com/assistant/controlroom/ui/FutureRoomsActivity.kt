package com.assistant.controlroom.ui


import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.assistant.CaptureAuthority
import com.assistant.DiagnosticsAuthority
import com.assistant.ShizukuConnectionState
import com.assistant.ShizukuSetupGuide
import com.assistant.ShizukuShellExecutor
import com.assistant.UpdateActivity
import com.assistant.UpdateChecker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PHASE4 UPGRADE: FutureRoomsActivity
 *
 * Room directory: app info, the Permissions room, and the Shizuku
 * shell-channel status — the settings page for this app.
 *
 * (Ed, 29 Nov 2026: the rooms directory was trimmed to what is
 * actually wired. The unwired rooms list and the duplicate monitor
 * button were removed from this page; the monitor itself still
 * lives in AgentHubActivity.)
 *
 * App info: read-only app details (name, version, package, SDKs,
 * install dates, update channel, in-app update history) at the top —
 * UI piece 2. Every value is read live at runtime; no toggles here.
 *
 * Navigation: launched plain from the home card (MainActivity).
 * No intent extra is read: the old "room_label" extra (single value
 * "Future Rooms", activity exported=false) was deleted in the Letter F
 * fix phase (F3-2) — it selected no screen.
 */
class FutureRoomsActivity : AppCompatActivity() {

    // Q61-2/Q66-B4 (batch 5b): the themed palette, resolved once from this
    // activity's theme — the theme is the source of truth, the ThemeTokens
    // hex values are fallbacks for any attribute the theme does not define.
    // Roles with no theme attribute (TEXT_DIM, WARN, BUTTON_NEUTRAL) keep
    // their hex constants. Other ThemeTokens users (Goalkeeper/Interception/
    // AgentHub/GameplayRoom activities, ModMenuController) stay on hex for
    // now — the resolver exists; they adopt one by one.
    private val paletteBg by lazy { ThemeTokens.bg(this) }
    private val paletteText by lazy { ThemeTokens.text(this) }
    private val paletteTextMuted by lazy { ThemeTokens.textMuted(this) }
    private val paletteSuccess by lazy { ThemeTokens.success(this) }
    private val paletteButton by lazy { ThemeTokens.button(this) }
    private val paletteButtonAlt by lazy { ThemeTokens.buttonAlt(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHome()
    }

    // The Shizuku permission request returns via the Shizuku app; when
    // Ed comes back, rebuild the page so the new state shows. Only set
    // by the Shizuku permission button — a plain open never rebuilds.
    private var shizukuRefreshPending = false

    override fun onResume() {
        super.onResume()
        if (shizukuRefreshPending) {
            shizukuRefreshPending = false
            showHome()
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Shared UI helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun page(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(24), dp(16), dp(32))
        setBackgroundColor(paletteBg)
    }

    private fun mount(v: LinearLayout) {
        setContentView(ScrollView(this).apply {
            setBackgroundColor(paletteBg)
            addView(v, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        })
    }

    private fun text(list: LinearLayout, t: String, size: Float = 13f,
                     bold: Boolean = false, color: Int = paletteText): TextView {
        val tv = TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(3))
        }
        list.addView(tv)
        return tv
    }

    private fun btn(list: LinearLayout, label: String,
                    bg: Int = paletteButton, onClick: () -> Unit) {
        list.addView(Button(this).apply {
            text = label; isAllCaps = false; setBackgroundColor(bg)
            // No66-D23: white text on BUTTON_ALT was 2.38:1; alt buttons
            // (now brand cyan #00E5FF) take dark text — 12.79:1.
            setTextColor(if (bg == paletteButtonAlt) paletteBg else Color.WHITE); textSize = 14f
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, dp(5), 0, dp(5))
            layoutParams = lp
            setOnClickListener { onClick() }
        })
    }

    private fun divider(list: LinearLayout) {
        list.addView(android.view.View(this).apply {
            setBackgroundColor(ThemeTokens.BUTTON_NEUTRAL)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            lp.setMargins(0, dp(14), 0, dp(14))
            layoutParams = lp
        })
    }

    // ─────────────────────────────────────────────────────────────────────
    // APP INFO — read-only app details (UI piece 2)
    // ─────────────────────────────────────────────────────────────────────
    // Every value is read LIVE at runtime (PackageManager /
    // UpdateChecker / UpdateActivity history) — nothing is hardcoded, so
    // nothing goes stale when a new release lands. No toggles, no
    // controls: this is an info page, not an admin page. No sensitive
    // info (no keystore, signing, or token details) is shown here.
    private fun infoRow(list: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(TextView(this).apply {
            text = label; textSize = 12f; setTextColor(ThemeTokens.TEXT_DIM)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = value; textSize = 12f; setTextColor(paletteText)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        })
        list.addView(row)
    }

    private fun packageInfo(): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun fmtTime(millis: Long): String =
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date(millis))

    private fun showAppInfo(root: LinearLayout) {
        text(root, "APP INFO", 13f, bold = true, color = paletteSuccess)

        val pi = packageInfo()
        val appName = try {
            applicationInfo.loadLabel(packageManager).toString()
        } catch (e: Exception) {
            packageName
        }
        infoRow(root, "App", appName)
        val versionName = pi?.versionName ?: "Unknown"
        val versionCode = UpdateChecker.installedVersionCode(this)
        infoRow(root, "Version",
            if (versionCode >= 0) "$versionName ($versionCode)" else versionName)
        infoRow(root, "Package", packageName)
        infoRow(root, "Target SDK", applicationInfo.targetSdkVersion.toString())
        infoRow(root, "Minimum SDK", applicationInfo.minSdkVersion.toString())
        if (pi != null) {
            infoRow(root, "Installed", fmtTime(pi.firstInstallTime))
            infoRow(root, "Last updated", fmtTime(pi.lastUpdateTime))
        }
        infoRow(root, "Updates", "GitHub releases")

        // Update history, newest first — recorded by the in-app updater
        // (UpdateActivity.readHistory). Empty until the first update
        // lands through the in-app updater.
        val history = UpdateActivity.readHistory(this)
        if (history.isEmpty()) {
            text(root, "   No updates installed through the in-app updater yet",
                11f, color = paletteTextMuted)
        } else {
            text(root, "   Recent updates", 12f, color = paletteTextMuted)
            for ((version, at) in history.take(3)) {
                text(root, "   v$version — ${fmtTime(at)}",
                    11f, color = paletteTextMuted)
            }
        }

        divider(root)
    }

    /**
     * The Shizuku status line, from the live state — never hardcoded.
     * READY also names the server uid (2000) and version when the
     * server answers them.
     */
    private fun shizukuStatusLine(state: ShizukuConnectionState): String {
        return when (state) {
            ShizukuConnectionState.READY -> {
                val uid = ShizukuShellExecutor.serverUid()
                val version = ShizukuShellExecutor.serverVersion()
                val extra = listOfNotNull(
                    uid?.let { "uid $it" },
                    version?.let { "server v$it" }
                ).joinToString(", ")
                if (extra.isEmpty()) "Active — shell channel ready"
                else "Active — shell channel ready ($extra)"
            }
            ShizukuConnectionState.NOT_INSTALLED ->
                "Not installed — install the Shizuku app first"
            ShizukuConnectionState.SERVER_STOPPED ->
                "Installed, server stopped — start it, and re-start it after every reboot"
            ShizukuConnectionState.PERMISSION_DENIED ->
                "Server running, permission not granted yet"
            ShizukuConnectionState.PERMISSION_RATIONALE ->
                "Permission denied — re-enable it inside the Shizuku app"
        }
    }

    /**
     * The capture-backend line, read LIVE from the authority every time
     * this page is built. CaptureAuthority.currentBackend is a public
     * @Volatile read (private set) on the authority object — no IPC,
     * no I/O, no file read. The authority starts at MEDIA_PROJECTION
     * and switches only on its own monitor's verdicts, so this row
     * reports exactly what the authority holds, never a hardcoded claim.
     * (Considered and rejected: parsing statusLine() — a display
     * string is the wrong seam for a value the enum already carries.)
     */
    private fun captureBackendLine(): String = when (CaptureAuthority.currentBackend) {
        CaptureAuthority.CaptureBackend.MEDIA_PROJECTION -> "MediaProjection — full rate"
        CaptureAuthority.CaptureBackend.SCREENCAP -> "screencap ~1 fps (fallback)"
        CaptureAuthority.CaptureBackend.NONE -> "no capture"
    }

    // ─────────────────────────────────────────────────────────────────────
    // HOME SCREEN — Room Cards
    // ─────────────────────────────────────────────────────────────────────
    private fun showHome() {
        val root = page()

        text(root, "SPLENDOR ROOMS", 22f, bold = true, color = Color.WHITE)
        text(root, "Control centers for every subsystem", 12f, color = ThemeTokens.TEXT_DIM)

        divider(root)

        // UI piece 2: app info/details first — the details a settings
        // room for this app needs (all read live, no toggles).
        showAppInfo(root)

        // F-PERMS3: the Permissions room — every permission the app needs
        // with granted / missing status, tap a missing one to open its
        // settings page. Lives here because the Settings card opens this
        // page (the full Settings page is a later piece).
        btn(root, "🔐   Permissions", paletteButtonAlt) {
            startActivity(Intent(this, PermissionsRoomActivity::class.java))
        }
        text(root, "   Every permission the app needs, with granted / missing status. Tap a missing one to open its settings page — the system's App info page only lists Notifications and Phone.", 11f, color = paletteTextMuted)

        // SHIZUKU (Phase 2 update fix; Ed 29 Nov: complete, not
        // minimal): everything Shizuku-relevant the app can show,
        // read LIVE every time this page is built — never a hardcoded
        // claim. Server version/uid are null when the server does not
        // answer; the two input backends report from
        // isShellServiceBound(), the exact flag their dispatch()
        // gates on; capture reports the authority's live currentBackend
        // (MEDIA_PROJECTION / SCREENCAP ~1fps / NONE) on every page
        // build; diagnostics reports the cached SYSTEM VIEW's
        // collection time, or not-collected-yet.
        // The permission button appears only when an in-app request
        // can be shown (PERMISSION_DENIED); after the request,
        // onResume rebuilds the page so the new state shows.
        text(root, "SHIZUKU", 13f, bold = true, color = paletteSuccess)
        val shizukuState = ShizukuShellExecutor.state(this)
        text(root, "   " + shizukuStatusLine(shizukuState), 12f, color = paletteText)
        val readLogsGranted = ShizukuShellExecutor.isReadLogsGranted(this)
        text(root, "   READ_LOGS: " + if (readLogsGranted) "granted — system log lines available" else "not granted — system log lines unavailable", 11f, color = paletteText)
        val shellBound = ShizukuShellExecutor.isShellServiceBound()
        text(root, "   Shell service: " + if (shellBound) "bound — commands can run" else "not bound", 11f, color = paletteText)
        val backendStatus = if (shellBound) "ready — shell service bound" else "unavailable — shell service not bound"
        text(root, "   Shell input (backend 2): $backendStatus", 11f, color = paletteText)
        text(root, "   Binder injection (backend 3): $backendStatus", 11f, color = paletteText)
        text(root, "   Capture backend: " + captureBackendLine(), 11f, color = paletteText)
        val lastView = DiagnosticsAuthority.cachedSystemView()
        text(root, "   Diagnostics (system view): " + if (lastView == null) "not collected yet" else "last collected " + fmtTime(lastView.collectedMs), 11f, color = paletteText)
        for (step in ShizukuSetupGuide.steps(shizukuState)) {
            val mark = if (step.done) "✓" else "○"
            text(root, "   $mark ${step.title}", 11f, color = paletteText)
            text(root, "      ${step.detail}", 11f, color = paletteTextMuted)
        }
        if (shizukuState == ShizukuConnectionState.PERMISSION_DENIED) {
            btn(root, "Request Shizuku permission", paletteButtonAlt) {
                shizukuRefreshPending = true
                ShizukuShellExecutor.requestPermission()
            }
        }

        divider(root)

        btn(root, "←  Back", ThemeTokens.BUTTON_NEUTRAL) { finish() }
        mount(root)
    }
}
