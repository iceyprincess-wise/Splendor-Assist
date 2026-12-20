package com.assistant.controlroom.ui

import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
 * SPLENDOR ROOMS — the settings page for this app.
 *
 * Rebuilt (Ed, 29 Nov 2026) on the Permissions room's UI pattern:
 * programmatic cards — purple section headers, SURFACE cards with a
 * status dot, a name, a description, and a coloured status pill —
 * instead of the bare TextViews the page used before. Same pattern,
 * same helpers, same button styles as PermissionsRoomActivity.
 *
 * Page order (Ed-approved, do not reorder): SPLENDOR ROOMS header →
 * APP INFO → Permissions button + statement → SHIZUKU section →
 * divider → Back.
 *
 * Status-bar fix (Ed, 29 Nov 2026): the old page had no edge-to-edge
 * handling, so the App Info rows started under the status-bar clock.
 * This page now calls enableEdgeToEdge() and applies the systemBars
 * insets to the ScrollView — the same two lines PermissionsRoomActivity
 * uses — so no row ever sits under the clock.
 *
 * Every Shizuku row is read LIVE every time the page is built — state
 * from ShizukuShellExecutor.state(), READ_LOGS from
 * isReadLogsGranted(), the bound flag from isShellServiceBound(), the
 * capture backend from CaptureAuthority.currentBackend, diagnostics
 * from DiagnosticsAuthority.cachedSystemView(), and the setup steps
 * from ShizukuSetupGuide.steps(state). Nothing is hardcoded: the word
 * "Active" appears only inside the READY branch.
 *
 * App info: read-only app details (name, version, package, SDKs,
 * install dates, update channel, in-app update history) — every value
 * read live at runtime; no toggles here. No sensitive info (no
 * keystore, signing, or token details) is shown here.
 *
 * Navigation: launched plain from the home card (MainActivity).
 * No intent extra is read: the old "room_label" extra (single value
 * "Future Rooms", activity exported=false) was deleted in the Letter F
 * fix phase (F3-2) — it selected no screen.
 */
class FutureRoomsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Status-bar fix: edge-to-edge + systemBars insets (same two
        // lines as PermissionsRoomActivity) so content never starts
        // under the clock.
        enableEdgeToEdge()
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
    // Shared UI helpers — the Permissions room's pattern, copied here
    // ─────────────────────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun page(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(20), dp(14), dp(40))
        setBackgroundColor(ThemeTokens.BG)
    }

    private fun mount(v: LinearLayout) {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ThemeTokens.BG)
            addView(v, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        // Status-bar fix, second half: the ScrollView takes the
        // systemBars insets as its padding (same as
        // PermissionsRoomActivity.buildUi).
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
    }

    private fun text(list: LinearLayout, t: String, size: Float = 13f,
                     bold: Boolean = false, color: Int = ThemeTokens.TEXT): TextView {
        val tv = TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(3))
        }
        list.addView(tv)
        return tv
    }

    private fun section(list: LinearLayout, title: String) {
        list.addView(TextView(this).apply {
            text = title; textSize = 13f
            setTextColor(ThemeTokens.ACCENT_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        })
        list.addView(android.view.View(this).apply {
            setBackgroundColor(ThemeTokens.SURFACE)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            lp.setMargins(0, 0, 0, dp(6)); layoutParams = lp
        })
    }

    /**
     * One card row in the Permissions room's pattern: SURFACE card, a
     * coloured dot, a bold name, a muted description, and an optional
     * bold status pill on the right. Info rows pass no pill; status
     * rows pass a pill whose text and colour come from a live read.
     */
    private fun cardRow(
        list: LinearLayout,
        name: String,
        what: String,
        dotColor: Int = ThemeTokens.TEXT_MUTED,
        pill: String? = null,
        pillColor: Int = ThemeTokens.SUCCESS,
        onClick: (() -> Unit)? = null
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ThemeTokens.SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, dp(6)); layoutParams = lp
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        row.addView(TextView(this).apply {
            text = "●"; textSize = 14f
            setTextColor(dotColor)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(8); layoutParams = lp
        })
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            layoutParams = lp
        }
        mid.addView(TextView(this).apply {
            text = name; textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ThemeTokens.TEXT)
        })
        mid.addView(TextView(this).apply {
            text = what; textSize = 11f
            setTextColor(ThemeTokens.TEXT_MUTED)
        })
        row.addView(mid)
        if (pill != null) {
            row.addView(TextView(this).apply {
                text = pill; textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(pillColor)
            })
        }
        list.addView(row)
    }

    private fun btn(list: LinearLayout, label: String,
                    bg: Int = ThemeTokens.BUTTON, onClick: () -> Unit) {
        list.addView(Button(this).apply {
            text = label; isAllCaps = false; setBackgroundColor(bg)
            setTextColor(Color.WHITE); textSize = 14f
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
    // APP INFO — read-only app details, one card row per item
    // ─────────────────────────────────────────────────────────────────────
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
        section(root, "APP INFO")

        val pi = packageInfo()
        val appName = try {
            applicationInfo.loadLabel(packageManager).toString()
        } catch (e: Exception) {
            packageName
        }
        cardRow(root, "App", appName)
        val versionName = pi?.versionName ?: "Unknown"
        val versionCode = UpdateChecker.installedVersionCode(this)
        cardRow(root, "Version",
            if (versionCode >= 0) "$versionName ($versionCode)" else versionName)
        cardRow(root, "Package", packageName)
        cardRow(root, "Target SDK", applicationInfo.targetSdkVersion.toString())
        cardRow(root, "Minimum SDK", applicationInfo.minSdkVersion.toString())
        if (pi != null) {
            cardRow(root, "Installed", fmtTime(pi.firstInstallTime))
            cardRow(root, "Last updated", fmtTime(pi.lastUpdateTime))
        }
        cardRow(root, "Updates", "GitHub releases")

        // Update history, newest first — recorded by the in-app updater
        // (UpdateActivity.readHistory). Empty until the first update
        // lands through the in-app updater.
        val history = UpdateActivity.readHistory(this)
        if (history.isEmpty()) {
            text(root, "   No updates installed through the in-app updater yet",
                11f, color = ThemeTokens.TEXT_MUTED)
        } else {
            text(root, "   Recent updates", 12f, color = ThemeTokens.TEXT_MUTED)
            for ((version, at) in history.take(3)) {
                text(root, "   v$version — ${fmtTime(at)}",
                    11f, color = ThemeTokens.TEXT_MUTED)
            }
        }
    }

    /**
     * The Shizuku status line, from the live state — never hardcoded.
     * READY also names the server uid (2000) and version when the
     * server answers them. "Active" appears ONLY in this READY branch.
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

    /** The pill text for the live Shizuku state — one branch per state. */
    private fun shizukuPill(state: ShizukuConnectionState): String {
        return when (state) {
            ShizukuConnectionState.READY -> "READY"
            ShizukuConnectionState.NOT_INSTALLED -> "NOT INSTALLED"
            ShizukuConnectionState.SERVER_STOPPED -> "STOPPED"
            ShizukuConnectionState.PERMISSION_DENIED -> "NO PERMISSION"
            ShizukuConnectionState.PERMISSION_RATIONALE -> "DENIED"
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
        CaptureAuthority.CaptureBackend.MEDIA_PROJECTION -> if (CaptureAuthority.hasFrames()) "MediaProjection — full rate" else "MediaProjection — starting, no frames yet"
        CaptureAuthority.CaptureBackend.SCREENCAP -> "screencap ~1 fps (fallback)"
        CaptureAuthority.CaptureBackend.NONE -> "no capture"
    }

    /** The pill text for the live capture backend — one branch per value. */
    private fun captureBackendPill(): String = when (CaptureAuthority.currentBackend) {
        CaptureAuthority.CaptureBackend.MEDIA_PROJECTION -> if (CaptureAuthority.hasFrames()) "FULL RATE" else "STARTING"
        CaptureAuthority.CaptureBackend.SCREENCAP -> "~1 FPS"
        CaptureAuthority.CaptureBackend.NONE -> "NONE"
    }

    // ─────────────────────────────────────────────────────────────────────
    // HOME SCREEN — header, App Info, Permissions, Shizuku, Back
    // ─────────────────────────────────────────────────────────────────────
    private fun showHome() {
        val root = page()

        text(root, "SPLENDOR ROOMS", 22f, bold = true, color = Color.WHITE)
        text(root, "Control centers for every subsystem", 10f, color = ThemeTokens.TEXT_MUTED)

        // App info/details first — the details a settings room for
        // this app needs (all read live, no toggles).
        showAppInfo(root)

        // F-PERMS3: the Permissions room — every permission the app needs
        // with granted / missing status, tap a missing one to open its
        // settings page. Lives here because the Settings card opens this
        // page (the full Settings page is a later piece).
        btn(root, "🔐   Permissions") {
            startActivity(Intent(this, PermissionsRoomActivity::class.java))
        }
        text(root, "   Every permission the app needs, with granted / missing status. Tap a missing one to open its settings page — the system's App info page only lists Notifications and Phone.", 11f, color = ThemeTokens.TEXT_MUTED)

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
        section(root, "SHIZUKU")
        val shizukuState = ShizukuShellExecutor.state(this)
        val shizukuReady = shizukuState == ShizukuConnectionState.READY
        cardRow(root, "Shizuku server", shizukuStatusLine(shizukuState),
            dotColor = if (shizukuReady) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = shizukuPill(shizukuState),
            pillColor = if (shizukuReady) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        val readLogsGranted = ShizukuShellExecutor.isReadLogsGranted(this)
        cardRow(root, "READ_LOGS",
            if (readLogsGranted) "granted — system log lines available" else "not granted — system log lines unavailable",
            dotColor = if (readLogsGranted) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = if (readLogsGranted) "GRANTED" else "MISSING",
            pillColor = if (readLogsGranted) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        val shellBound = ShizukuShellExecutor.isShellServiceBound()
        cardRow(root, "Shell service",
            if (shellBound) "bound — commands can run" else "not bound",
            dotColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = if (shellBound) "BOUND" else "NOT BOUND",
            pillColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        val backendStatus = if (shellBound) "ready — shell service bound" else "unavailable — shell service not bound"
        cardRow(root, "Shell input (backend 2)", backendStatus,
            dotColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = if (shellBound) "READY" else "UNAVAILABLE",
            pillColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        cardRow(root, "Binder injection (backend 3)", backendStatus,
            dotColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = if (shellBound) "READY" else "UNAVAILABLE",
            pillColor = if (shellBound) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        val captureIsFullRate =
            CaptureAuthority.currentBackend == CaptureAuthority.CaptureBackend.MEDIA_PROJECTION && CaptureAuthority.hasFrames()
        cardRow(root, "Capture backend", captureBackendLine(),
            dotColor = if (captureIsFullRate) ThemeTokens.SUCCESS else "#FFC107".toColorInt(),
            pill = captureBackendPill(),
            pillColor = if (captureIsFullRate) ThemeTokens.SUCCESS else "#FFC107".toColorInt())
        val lastView = DiagnosticsAuthority.cachedSystemView()
        cardRow(root, "Diagnostics (system view)",
            if (lastView == null) "not collected yet" else "last collected " + fmtTime(lastView.collectedMs),
            dotColor = if (lastView == null) "#FFC107".toColorInt() else ThemeTokens.SUCCESS,
            pill = if (lastView == null) "NOT COLLECTED" else "COLLECTED",
            pillColor = if (lastView == null) "#FFC107".toColorInt() else ThemeTokens.SUCCESS)
        for (step in ShizukuSetupGuide.steps(shizukuState, shellBound)) {
            val mark = if (step.done) "✓" else "○"
            text(root, "   $mark ${step.title}", 11f, color = ThemeTokens.TEXT)
            text(root, "      ${step.detail}", 11f, color = ThemeTokens.TEXT_MUTED)
        }
        if (shizukuState == ShizukuConnectionState.PERMISSION_DENIED) {
            btn(root, "Request Shizuku permission") {
                shizukuRefreshPending = true
                ShizukuShellExecutor.requestPermission()
            }
        }

        divider(root)

        btn(root, "←  Back", ThemeTokens.SURFACE) { finish() }
        mount(root)
    }
}
