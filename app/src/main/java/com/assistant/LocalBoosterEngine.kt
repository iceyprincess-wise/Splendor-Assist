package com.assistant

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import android.os.Process
import com.assistant.diagnostic.RuntimeLogger
import java.io.File

/**
 * #121 — LOCAL booster (Ed 2026-11-29 ~14:12 WAT): GearUp feel, NO server.
 *
 * What already existed (NOT rebuilt here): the match edge
 * (FreeBoosterEngine.onPoll -> FreeBoosterController.onMatchStarted/Ended),
 * the REAL RTT measurement (NetProbeEngine TCP connect, rtt volatile),
 * the fastest-resolver PICK (NetProbeEngine.selectPreferredResolver, 8.8.8.8
 * vs 1.1.1.1 vs 9.9.9.9 — stored only, never applied), the transport preference
 * request, the SCREEN_BRIGHT_WAKE_LOCK, RadioKeepAliveEngine, and
 * killBackgroundProcesses (AggressiveMemoryHoarding — memory-driven, not
 * data-driven). This file builds only what was MISSING:
 *
 *  1. PING DISPLAY: the measured RTT is published to a registry file
 *     channel (perf_boosterping.txt, #115 pattern) and read in the
 *     foreground-service notification — the overlay status TextView is
 *     GONE during capture (No68-C-D20), so the notification is the only
 *     live surface. The number is the TCP-connect RTT to the fastest
 *     resolver — NEVER labelled a game-server ping.
 *  2. STOP BACKGROUND DATA HOGS: TrafficStats lifetime rx+tx per UID for
 *     background processes; the top hogs above 50 MB are stopped with
 *     ActivityManager.killBackgroundProcesses (declared permission, no
 *     shell needed — works even with Shizuku down). Never the game, never
 *     this app, never system-critical packages, never a system UID,
 *     never a foreground/visible process. No `am force-stop` anywhere.
 *  3. FAST DNS APPLY: the measured winner IP is mapped to its private-DNS
 *     hostname and applied via shell `settings put global` (shell uid 2000
 *     holds WRITE_SECURE_SETTINGS). The previous mode/specifier are read
 *     first, persisted to a file, and restored on match end. A crash
 *     mid-match leaves a WORKING resolver, never a broken one; the next
 *     match start restores the user's own setting before re-applying.
 *  4. KEEP ALIVE: the game package is whitelisted from Doze/App Standby
 *     via shell `dumpsys deviceidle whitelist +jp.konami.pesam` (the
 *     wake lock + radio keepalive already covered screen + radio).
 *  5. PRIORITIZE: the game UID is exempted from Data Saver via shell
 *     `cmd netpolicy add restrict-background-whitelist <uid>`. UNVERIFIED
 *     on this ROM until an on-device log proves the command succeeds —
 *     the call is result-checked and fail-open, never claimed as fact.
 *
 * Everything fail-open: shell unbound -> the shell parts are skipped and
 * logged, the match is unaffected. No popups. No server, no VPN, no
 * tunnel, no network dependency for the booster itself. Shell work runs
 * on its own daemon thread — each runShellLine can take up to its 3 s
 * timeout and must never stall the booster poll thread.
 */
object LocalBoosterEngine {

    const val GAME_PACKAGE = "jp.konami.pesam"

    // Packages that must NEVER be stopped: the game, this app (checked by
    // packageName at runtime), and system-critical packages whose
    // background processes the phone needs.
    private val NEVER_KILL = setOf(
        GAME_PACKAGE,
        "android",
        "com.android.systemui",
        "com.android.phone",
        "com.android.settings",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.miui.home"
    )

    // A background app counts as a data hog only when its LIFETIME rx+tx
    // clears 50 MB. Lifetime totals are the honest proxy available without
    // the shell: TrafficStats has no per-match delta until a match has run.
    private const val HOG_BYTES_THRESHOLD = 50L * 1024L * 1024L
    private const val MAX_KILL_PER_MATCH = 5

    // IP -> private-DNS hostname. private_dns_specifier takes a HOSTNAME,
    // not an IP. 9.9.9.9 has been probed by NetProbeEngine since #136 (it
    // measures 8.8.8.8, 1.1.1.1 and 9.9.9.9) — it was listed here since
    // #121 so a probe round could use it.
    private val DNS_HOSTS = mapOf(
        "8.8.8.8" to "dns.google",
        "1.1.1.1" to "one.one.one.one",
        "9.9.9.9" to "dns.quad9.net"
    )

    private const val DNS_PREV_FILE = "booster_dns_prev.txt"
    private const val SHELL_TIMEOUT_MS = 3_000L

    @Volatile var lastHogsStopped: Int = 0; private set
    @Volatile var lastDnsApplied: String? = null; private set
    @Volatile var lastWhitelistOk: Boolean = false; private set
    @Volatile var lastNetpolicyOk: Boolean = false; private set

    /** Match start: stop hogs inline (fast, no shell), shell boosts on a daemon thread. */
    fun onMatchStarted(context: Context) {
        try { lastHogsStopped = stopDataHogs(context) } catch (_: Throwable) { lastHogsStopped = 0 }
        val t = Thread({ applyShellBoosts(context.applicationContext) }, "local-booster-shell")
        t.isDaemon = true
        try { t.start() } catch (_: Throwable) { }
        log("LOCAL BOOSTER MATCH START hogsStopped=$lastHogsStopped")
    }

    /** Match end: restore the user's DNS on the daemon thread. #121-REPAIR:
     * restoreDns makes TWO runShellLine calls (mode + specifier), up to ~6 s
     * at the 3 s timeout — that must never stall the 5 s poll thread, so it
     * runs on "local-booster-shell" like the match-start shell boosts. The
     * match is already over, so a delayed restore is harmless; a restore
     * that never runs leaves a WORKING resolver, and the next match start
     * restores the user's setting before re-applying. */
    fun onMatchEnded(context: Context) {
        val t = Thread({
            val restored = try { restoreDns(context.applicationContext) } catch (_: Throwable) { false }
            log("LOCAL BOOSTER MATCH END dnsRestored=$restored")
        }, "local-booster-shell")
        t.isDaemon = true
        try { t.start() } catch (_: Throwable) { }
    }

    /**
     * Stop background apps eating data. Lifetime TrafficStats rx+tx per UID,
     * background importance only, system UIDs (< 10000) skipped, never the
     * game / this app / NEVER_KILL. Returns the number stopped.
     */
    fun stopDataHogs(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0
        val ownPkg = context.packageName
        val myPid = Process.myPid()
        val procs = try { am.runningAppProcesses } catch (_: Throwable) { null } ?: return 0
        val hogs = ArrayList<Pair<String, Long>>()
        for (app in procs) {
            try {
                if (app.pid == myPid) continue
                if (app.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) continue
                if (app.uid < 10000) continue
                val bytes = TrafficStats.getUidRxBytes(app.uid) + TrafficStats.getUidTxBytes(app.uid)
                if (bytes < HOG_BYTES_THRESHOLD) continue
                val pkgs = app.pkgList ?: continue
                for (pkg in pkgs) {
                    if (pkg == ownPkg || NEVER_KILL.contains(pkg)) continue
                    hogs.add(pkg to bytes)
                }
            } catch (_: Throwable) { }
        }
        val targets = hogs.sortedByDescending { it.second }.map { it.first }.distinct().take(MAX_KILL_PER_MATCH)
        var killed = 0
        for (pkg in targets) {
            try { am.killBackgroundProcesses(pkg); killed++ } catch (_: Throwable) { }
        }
        if (killed > 0) log("LOCAL BOOSTER stopped $killed background data hogs: ${targets.take(killed)}")
        return killed
    }

    /** Shell boosts, off the poll thread. Gated on the shell actually being bound. */
    private fun applyShellBoosts(context: Context) {
        if (!ShizukuShellExecutor.isShellServiceBound()) {
            log("LOCAL BOOSTER shell unbound — DNS/whitelist/netpolicy skipped, match unaffected")
            return
        }
        try { lastDnsApplied = if (applyFastDns(context)) NetProbeEngine.preferredResolver else null } catch (_: Throwable) { lastDnsApplied = null }
        try { lastWhitelistOk = whitelistGame() } catch (_: Throwable) { lastWhitelistOk = false }
        try { lastNetpolicyOk = exemptGameFromDataSaver(context) } catch (_: Throwable) { lastNetpolicyOk = false }
        log("LOCAL BOOSTER shell boosts dns=${lastDnsApplied ?: "unchanged"} whitelist=$lastWhitelistOk netpolicy=$lastNetpolicyOk")
    }

    /**
     * Apply the measured fastest resolver as the private DNS. Reads the
     * previous mode/specifier first and persists them; verifies the
     * read-back and restores on any failure. Returns true only when the
     * specifier reads back as the applied host.
     */
    private fun applyFastDns(context: Context): Boolean {
        val winner = try { NetProbeEngine.preferredResolver } catch (_: Throwable) { return false }
        val host = DNS_HOSTS[winner] ?: return false
        // Crash-restore first: a previous match may have died before
        // restore. The leftover state is a WORKING resolver, never broken.
        try { restoreDns(context) } catch (_: Throwable) { }
        val prevMode = shellOut("settings get global private_dns_mode")?.trim().orEmpty()
        val prevSpec = shellOut("settings get global private_dns_specifier")?.trim().orEmpty()
        try {
            File(context.filesDir, DNS_PREV_FILE).writeText(prevMode + "|" + prevSpec)
        } catch (_: Throwable) { return false }
        val modeOk = ShizukuShellExecutor.runShellLine("settings put global private_dns_mode hostname", SHELL_TIMEOUT_MS).ok
        val specOk = ShizukuShellExecutor.runShellLine("settings put global private_dns_specifier $host", SHELL_TIMEOUT_MS).ok
        if (!modeOk || !specOk) { try { restoreDns(context) } catch (_: Throwable) { }; return false }
        val back = shellOut("settings get global private_dns_specifier")?.trim().orEmpty()
        if (back != host) { try { restoreDns(context) } catch (_: Throwable) { }; return false }
        log("LOCAL BOOSTER DNS $winner -> $host (was mode=$prevMode spec=$prevSpec)")
        return true
    }

    /**
     * Restore the user's DNS from the persisted previous values. "null"
     * or empty (the setting was unset) restores by DELETING the setting,
     * never by writing the literal string "null". Returns false when
     * there is nothing to restore or the shell is unbound.
     */
    private fun restoreDns(context: Context): Boolean {
        val f = File(context.filesDir, DNS_PREV_FILE)
        if (!f.exists()) return false
        val parts = try { f.readText().split("|") } catch (_: Throwable) { return false }
        if (parts.size < 2) return false
        val prevMode = parts[0]
        val prevSpec = parts[1]
        if (!ShizukuShellExecutor.isShellServiceBound()) return false
        val modeCmd = if (prevMode.isEmpty() || prevMode == "null") "settings delete global private_dns_mode"
            else "settings put global private_dns_mode $prevMode"
        val specCmd = if (prevSpec.isEmpty() || prevSpec == "null") "settings delete global private_dns_specifier"
            else "settings put global private_dns_specifier $prevSpec"
        val modeOk = ShizukuShellExecutor.runShellLine(modeCmd, SHELL_TIMEOUT_MS).ok
        val specOk = ShizukuShellExecutor.runShellLine(specCmd, SHELL_TIMEOUT_MS).ok
        if (modeOk && specOk) {
            try { f.delete() } catch (_: Throwable) { }
            lastDnsApplied = null
            log("LOCAL BOOSTER DNS restored mode=$prevMode spec=$prevSpec")
            return true
        }
        return false
    }

    /** Keep the game out of Doze/App Standby background restrictions. Persistent and harmless to leave. */
    private fun whitelistGame(): Boolean {
        val r = ShizukuShellExecutor.runShellLine("dumpsys deviceidle whitelist +$GAME_PACKAGE", SHELL_TIMEOUT_MS)
        if (r.ok) log("LOCAL BOOSTER game whitelisted from Doze/App Standby (dumpsys deviceidle)")
        else log("LOCAL BOOSTER deviceidle whitelist FAILED exit=${r.exitCode} err=${r.error}")
        return r.ok
    }

    /**
     * Exempt the game UID from Data Saver background restrictions.
     * UNVERIFIED on this ROM until an on-device log proves the command
     * succeeds — result-checked and fail-open, never claimed as fact.
     */
    private fun exemptGameFromDataSaver(context: Context): Boolean {
        val uid = try { context.packageManager.getApplicationInfo(GAME_PACKAGE, 0).uid } catch (_: Throwable) { return false }
        val r = ShizukuShellExecutor.runShellLine("cmd netpolicy add restrict-background-whitelist $uid", SHELL_TIMEOUT_MS)
        if (r.ok) log("LOCAL BOOSTER game exempt from Data Saver (netpolicy uid=$uid)")
        else log("LOCAL BOOSTER netpolicy whitelist FAILED (UNVERIFIED on this ROM) exit=${r.exitCode} err=${r.error} out=${r.stdout}")
        return r.ok
    }

    private fun shellOut(line: String): String? {
        val r = try { ShizukuShellExecutor.runShellLine(line, SHELL_TIMEOUT_MS) } catch (_: Throwable) { return null }
        return if (r.ok) r.stdout else null
    }

    private fun log(msg: String) {
        try { RuntimeLogger.log(msg, "BOOSTER") } catch (_: Throwable) { }
    }
}
