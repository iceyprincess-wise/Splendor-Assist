package com.assistant

import android.app.AlarmManager
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File

/**
 * In-app update page (updater Pieces 3 + 4, Phase 2 update fix) —
 * inflates the orphaned activity_update layout (File No 96, no60
 * premium re-touch), tuned to the eFootball maintenance style.
 *
 * This page appears ONLY when an update is CONFIRMED available — the
 * splash hook (SplashActivity.maybeShowUpdatePage) enforces that; this
 * activity is never started otherwise. It shows the available version
 * (and the release notes, when the checker fetched them) with a
 * DOWNLOAD & INSTALL button and a SKIP FOR NOW button.
 *
 * VERSION SELECTION (Ed's rule): the checker (UpdateChecker) reads
 * the LATEST release only (releases/latest) — there is no code path
 * that steps through intermediate versions. Six pushes behind means
 * one download of the latest version, never v1 then v2 then v3.
 * The redownload pain Ed reported was not stepping — it was the old
 * DownloadManager download restarting from byte 0 on every failure.
 *
 * DOWNLOAD & INSTALL (Phase 2 fix): the button is a state button —
 * DOWNLOAD & INSTALL → PAUSE while downloading → RESUME while paused.
 * The download runs on [UpdateDownloader], a ranged downloader: a
 * failure or a pause keeps the partial file and the next resume
 * continues from the bytes already fetched, never from 0. The
 * install-unknown-apps flow (REQUEST_INSTALL_PACKAGES) is checked
 * first: if the app cannot request installs, the user is sent to the
 * "Allow from this source" settings page and the download starts
 * when they return.
 *
 * SKIP FOR NOW (Ed's rule, supersedes the old forced-update rule):
 * dismisses the update and enters the app (MainActivity) WITHOUT
 * updating and WITHOUT closing the app. If a download is in progress,
 * SKIP cancels it first (the partial file is deleted). Skipping is
 * per-launch — the splash re-checks on the next launch and shows the
 * page again while a newer version is still available.
 *
 * A download that is running when this activity is recreated
 * (rotation / process death) resumes automatically from the partial
 * file — the pending state (custom flag + version) survives in
 * SharedPreferences, and the splash's APK cleanup refuses to delete
 * while it is set.
 *
 * After the install intent fires, the app schedules its own restart
 * (AlarmManager, ~30s, relaunching SplashActivity) and closes, so the
 * update takes effect on its own. The downloaded APK is deleted on
 * the next app launch (SplashActivity calls
 * UpdateActivity.deleteDownloadedApk) once the install is confirmed
 * complete — it is never deleted while a download is pending or an
 * install is still in progress. The installed update is recorded
 * in SharedPreferences (version + time) so Settings can show the
 * update history (the Settings page itself is a later piece).
 */
class UpdateActivity : AppCompatActivity() {

    companion object {
        /** The latest release's versionCode (Long). */
        const val EXTRA_LATEST_VERSION_CODE = "extra_latest_version_code"

        /** The latest release's notes (String?), may be absent. */
        const val EXTRA_RELEASE_NOTES = "extra_release_notes"

        /** The APK download URL (String), from UpdateChecker.Result. */
        const val EXTRA_APK_DOWNLOAD_URL = "extra_apk_download_url"

        private const val PREFS_NAME = "splendor_update_history"
        private const val KEY_HISTORY = "update_history"
        // Migration-only: the old DownloadManager download id, written
        // by the pre-fix build. New code never writes it; onCreate
        // removes the stale DownloadManager download once and clears
        // it. Kept (read-only) so a mid-download user on the old build
        // is not left with an orphaned system download.
        private const val KEY_PENDING_DOWNLOAD_ID = "pending_download_id"
        private const val KEY_PENDING_DOWNLOAD_VERSION = "pending_download_version"
        /** A ranged ([UpdateDownloader]) download is pending / partial. */
        private const val KEY_PENDING_CUSTOM = "pending_custom_download"
        private const val HISTORY_MAX_ENTRIES = 20
        private const val APK_FILE_NAME = "app-release.apk"

        // Updater cleanup piece: 30s (was 5s). The alarm fires after
        // the install INTENT, not after the install completes — the
        // user still has to confirm in the package installer UI. 5s
        // fired before most users could confirm, relaunching the OLD
        // version, which re-prompted for the update. 30s gives time to
        // confirm + install so the NEW version is what reopens. If the
        // user is slower than 30s, the old version relaunches and
        // re-prompts — self-correcting, same as before.
        private const val RESTART_DELAY_MS = 30000L

        /**
         * The recorded update history, newest first, as
         * (versionCode, installedAtMillis) pairs. Read by the Settings
         * page (later piece). Empty when no update has been installed
         * through the in-app updater yet.
         */
        fun readHistory(context: Context): List<Pair<Long, Long>> {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_HISTORY, null) ?: return emptyList()
            return raw.split(";").mapNotNull { entry ->
                val parts = entry.split("|")
                if (parts.size != 2) null
                else {
                    val version = parts[0].toLongOrNull() ?: return@mapNotNull null
                    val at = parts[1].toLongOrNull() ?: return@mapNotNull null
                    version to at
                }
            }
        }

        /**
         * Deletes the updater's downloaded APK (updater cleanup piece,
         * Ed's requirement: the APK must not pile up in storage after
         * the install). Called from SplashActivity on every app launch
         * (including the auto-restart after an install).
         *
         * The APK lives in the app's own external files dir
         * (getExternalFilesDir(DOWNLOADS)/app-release.apk), which the
         * app owns — File.delete() needs no permission. Only this one
         * file is ever deleted, nothing else. The file is also the only
         * APK the updater ever writes (same name every update, so it
         * can never pile up — but Ed wants it gone after install).
         *
         * Two guards, both fail-closed (do NOT delete):
         * 1. A download is pending — either the old DownloadManager
         *    id (migration) or the ranged downloader's pending flag.
         *    The download is still writing this file, or
         *    UpdateActivity will resume it. Pending state is cleared
         *    on download success, so after a completed download there
         *    is no pending state.
         * 2. An install is still pending — the newest history entry is
         *    the version whose install intent fired. If the running
         *    version is still older than that, the install has not
         *    completed (the installer may still need the file).
         * Returns true when the file is gone (deleted, or was never
         * there); false when a guard blocked it or the delete failed.
         */
        fun deleteDownloadedApk(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1L) >= 0) return false
            if (prefs.getBoolean(KEY_PENDING_CUSTOM, false)) return false
            val installed = UpdateChecker.installedVersionCode(context)
            val latestRecorded = readHistory(context).firstOrNull()?.first ?: 0L
            if (installed < 0 || installed < latestRecorded) return false
            val apkFile = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME
            )
            if (!apkFile.exists()) return true
            return runCatching { apkFile.delete() }.getOrDefault(false)
        }
    }

    private enum class DownloadState { IDLE, DOWNLOADING, PAUSED }

    private var downloader: UpdateDownloader? = null
    private var downloadState = DownloadState.IDLE
    private var latestVersionCode: Long = -1L
    private var apkDownloadUrl: String? = null
    private var pendingUnknownSources: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge (targetSdk 36 enforces it) — draw behind the
        // system bars; the insets are applied to the content frame so
        // the text and buttons never sit under a system bar.
        enableEdgeToEdge()
        setContentView(com.assistant.overlay.R.layout.activity_update)
        val content = findViewById<android.view.View>(android.R.id.content)
        if (content != null) {
            ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }

        // Show the available version (and the release notes) in the
        // subtitle. The notes are capped so a long changelog cannot
        // push the buttons off the page.
        latestVersionCode = intent.getLongExtra(EXTRA_LATEST_VERSION_CODE, -1L)
        apkDownloadUrl = intent.getStringExtra(EXTRA_APK_DOWNLOAD_URL)
        val releaseNotes = intent.getStringExtra(EXTRA_RELEASE_NOTES)
        val subtitle = findViewById<TextView>(com.assistant.overlay.R.id.updateSubtitle)
        if (latestVersionCode > 0) {
            val versionLine = "Version $latestVersionCode is available."
            val notes = releaseNotes?.take(600)?.trimEnd()
            subtitle?.text = if (!notes.isNullOrBlank()) "$versionLine\n\n$notes" else versionLine
        }

        // One-time migration: a DownloadManager download left pending
        // by the pre-fix build cannot be resumed by the ranged
        // downloader. Remove it and its partial file, then clear the
        // pending state — the user re-downloads once, with resume from
        // then on. This is the only DownloadManager call left.
        migrateStaleDownloadManagerDownload()

        // DOWNLOAD & INSTALL — state button: DOWNLOAD & INSTALL when
        // idle, PAUSE while downloading, RESUME while paused.
        findViewById<android.view.View>(com.assistant.overlay.R.id.btnDownloadUpdate)
            ?.setOnClickListener { onDownloadButtonClicked() }

        // SKIP FOR NOW — dismisses the update and enters the app
        // WITHOUT updating and WITHOUT closing it (Ed's rule — this
        // supersedes the old forced-update behaviour, which called
        // finishAffinity() here). Cancels an in-progress download
        // first (the partial file is deleted).
        findViewById<android.view.View>(com.assistant.overlay.R.id.btnSkipUpdate)
            ?.setOnClickListener {
                cancelDownloadIfRunning()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }

        // Resume a ranged download that was running when this activity
        // was recreated (rotation / process death). The partial file
        // is the state — resume continues from its length. Auto-resume
        // matches the old behaviour (the system download kept going);
        // the bytes already fetched are never re-downloaded.
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pendingCustom = prefs.getBoolean(KEY_PENDING_CUSTOM, false)
        val pendingVersion = prefs.getLong(KEY_PENDING_DOWNLOAD_VERSION, -1L)
        if (pendingCustom && pendingVersion == latestVersionCode) {
            val apkFile = File(
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME
            )
            if (apkFile.exists() && apkFile.length() > 0) {
                beginDownload()
            } else {
                clearPendingDownload()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Returning from the "Allow from this source" settings page:
        // if the permission is now granted, proceed with the download.
        if (pendingUnknownSources) {
            pendingUnknownSources = false
            if (packageManager.canRequestPackageInstalls()) {
                beginDownload()
            } else {
                setProgressText("Install permission not granted. Tap DOWNLOAD & INSTALL to try again.")
                setDownloadButtonEnabled(true)
            }
        }
    }

    override fun onDestroy() {
        // Rotation / leaving the page pauses the worker thread; the
        // partial file stays and onCreate resumes it. This avoids
        // callbacks into a destroyed activity (the downloader holds
        // its listener). Skip and install cancel/complete first, so
        // this is a no-op on those paths.
        if (downloadState == DownloadState.DOWNLOADING) {
            downloader?.pause()
        }
        super.onDestroy()
    }

    /**
     * The download button's state machine: idle starts the download,
     * downloading pauses it, paused resumes it. The button text is
     * the state — DOWNLOAD & INSTALL / PAUSE / RESUME.
     */
    private fun onDownloadButtonClicked() {
        when (downloadState) {
            DownloadState.IDLE -> startUpdateDownload()
            DownloadState.DOWNLOADING -> {
                downloader?.pause()
                downloadState = DownloadState.PAUSED
                setDownloadButtonText("RESUME")
                setProgressText("Paused. Tap RESUME to continue — nothing is re-downloaded.")
            }
            DownloadState.PAUSED -> {
                downloader?.resume()
                downloadState = DownloadState.DOWNLOADING
                setDownloadButtonText("PAUSE")
                setProgressText("Resuming download…")
            }
        }
    }

    /**
     * DOWNLOAD & INSTALL entry point. Checks the install-unknown-apps
     * permission first (Ed's Piece 4 decision), then starts the
     * ranged download.
     */
    private fun startUpdateDownload() {
        if (downloadState == DownloadState.DOWNLOADING) return
        if (apkDownloadUrl.isNullOrBlank()) {
            setProgressText("Download link not available.")
            return
        }
        // Install-unknown-apps flow: the app must be allowed to install
        // packages from this source before the install intent can run.
        if (!packageManager.canRequestPackageInstalls()) {
            pendingUnknownSources = true
            setProgressText("Enable 'Allow from this source', then return here.")
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = "package:$packageName".toUri()
            }
            startActivity(intent)
            return
        }
        beginDownload()
    }

    /** Starts (or resumes) the ranged APK download. */
    private fun beginDownload() {
        val url = apkDownloadUrl ?: return
        val apkFile = File(
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME
        )
        downloader = UpdateDownloader(url, apkFile, object : UpdateDownloader.Listener {
            override fun onProgress(downloadedBytes: Long, totalBytes: Long) {
                if (totalBytes > 0) {
                    val percent = (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100)
                    setDownloadProgress(percent)
                    setProgressText(
                        "Downloading… $percent% (${formatMb(downloadedBytes)} / ${formatMb(totalBytes)})"
                    )
                } else {
                    setProgressText("Downloading… ${formatMb(downloadedBytes)}")
                }
            }

            override fun onPaused(downloadedBytes: Long, totalBytes: Long) {
                downloadState = DownloadState.PAUSED
                setDownloadingUi(false)
                setDownloadButtonText("RESUME")
                val at = if (totalBytes > 0) {
                    val percent = (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100)
                    "$percent% (${formatMb(downloadedBytes)} / ${formatMb(totalBytes)})"
                } else {
                    formatMb(downloadedBytes)
                }
                setProgressText("Download stopped at $at. Tap RESUME to continue — nothing is re-downloaded.")
                setDownloadButtonEnabled(true)
            }

            override fun onComplete() {
                downloadState = DownloadState.IDLE
                clearPendingDownload()
                installDownloadedApk()
            }

            override fun onError(message: String) {
                downloadState = DownloadState.PAUSED
                setDownloadingUi(false)
                setDownloadButtonText("RESUME")
                setProgressText("$message Tap RESUME to retry — downloaded bytes are kept.")
                setDownloadButtonEnabled(true)
            }
        })
        downloadState = DownloadState.DOWNLOADING
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_PENDING_CUSTOM, true)
            putLong(KEY_PENDING_DOWNLOAD_VERSION, latestVersionCode)
        }
        setDownloadingUi(true)
        setDownloadButtonText("PAUSE")
        setProgressText("Downloading… 0%")
        downloader?.start()
    }

    /** Cancels a running download (SKIP) and clears the pending state. */
    private fun cancelDownloadIfRunning() {
        downloader?.cancel()
        downloader = null
        downloadState = DownloadState.IDLE
        clearPendingDownload()
    }

    private fun clearPendingDownload() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            remove(KEY_PENDING_DOWNLOAD_ID)
            remove(KEY_PENDING_CUSTOM)
            remove(KEY_PENDING_DOWNLOAD_VERSION)
        }
    }

    /**
     * One-time migration for a DownloadManager download left pending
     * by the pre-fix build. The ranged downloader cannot resume a
     * system download, so it is removed and its partial file deleted;
     * the user re-downloads once, with resume from then on. This is
     * the only DownloadManager call in the file.
     */
    private fun migrateStaleDownloadManagerDownload() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val oldId = prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1L)
        if (oldId < 0 || prefs.getBoolean(KEY_PENDING_CUSTOM, false)) return
        runCatching {
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).remove(oldId)
        }
        runCatching {
            File(
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME
            ).delete()
        }
        clearPendingDownload()
    }

    /**
     * Installs the downloaded APK via FileProvider, records the update
     * in history, schedules the auto-restart, and closes this page so
     * the installer UI is in front.
     */
    private fun installDownloadedApk() {
        val apkFile = File(
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME
        )
        if (!apkFile.exists()) {
            downloadState = DownloadState.PAUSED
            setDownloadingUi(false)
            setDownloadButtonText("RESUME")
            setProgressText("Download failed. Tap RESUME to retry.")
            setDownloadButtonEnabled(true)
            return
        }
        val uri = FileProvider.getUriForFile(
            this, "$packageName.fileprovider", apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        recordUpdateHistory(latestVersionCode)
        startActivity(installIntent)
        scheduleRestart()
        finishAffinity()
    }

    /**
     * Auto-restart (Ed's Piece 4 requirement): after the install, the
     * app restarts on its own so the update takes effect. An alarm
     * relaunches the splash (~30s — enough time to confirm the install
     * in the package installer UI; the 5s delay in Piece 4 fired
     * before most users could confirm). If the user is slower than
     * that, the alarm relaunches the old version, which re-prompts for
     * the update via the splash check — not broken, just re-prompted.
     * setAndAllowWhileIdle fires even in Doze and needs no exact-alarm
     * permission (setExact would need SCHEDULE_EXACT_ALARM granted).
     */
    private fun scheduleRestart() {
        val intent = Intent(this, SplashActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            val alarm = getSystemService(ALARM_SERVICE) as AlarmManager
            alarm.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + RESTART_DELAY_MS,
                pending
            )
        }
    }

    /**
     * Records an installed update (version + time) in SharedPreferences
     * so Settings can show the update history. Recorded when the
     * install intent fires (the package installer confirms the rest).
     * Newest first, capped so the list cannot grow unbounded.
     */
    private fun recordUpdateHistory(version: Long) {
        if (version <= 0) return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = readHistory(this).toMutableList()
        val entry = version to System.currentTimeMillis()
        existing.removeAll { it.first == version }
        existing.add(0, entry)
        val stored = existing.take(HISTORY_MAX_ENTRIES)
            .joinToString(";") { "${it.first}|${it.second}" }
        prefs.edit { putString(KEY_HISTORY, stored) }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb < 10) "%.1f MB".format(mb) else "%.0f MB".format(mb)
    }

    private fun setDownloadingUi(downloading: Boolean) {
        val bar = findViewById<ProgressBar>(com.assistant.overlay.R.id.updateProgressBar)
        val text = findViewById<TextView>(com.assistant.overlay.R.id.progressText)
        bar?.visibility = if (downloading) View.VISIBLE else View.GONE
        text?.visibility = View.VISIBLE
        if (downloading) bar?.progress = 0
        setDownloadButtonEnabled(!downloading)
    }

    private fun setDownloadProgress(percent: Int) {
        findViewById<ProgressBar>(com.assistant.overlay.R.id.updateProgressBar)
            ?.progress = percent
    }

    private fun setProgressText(text: String) {
        val view = findViewById<TextView>(com.assistant.overlay.R.id.progressText)
        view?.visibility = View.VISIBLE
        view?.text = text
    }

    private fun setDownloadButtonEnabled(enabled: Boolean) {
        findViewById<android.view.View>(com.assistant.overlay.R.id.btnDownloadUpdate)
            ?.isEnabled = enabled
    }

    private fun setDownloadButtonText(text: String) {
        findViewById<TextView>(com.assistant.overlay.R.id.btnDownloadUpdate)?.text = text
    }
}
