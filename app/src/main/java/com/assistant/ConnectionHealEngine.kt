package com.assistant







import android.content.Context







import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
















import com.assistant.diagnostic.RuntimeLogger






























object ConnectionHealEngine {
    @Volatile private var running = false
    @Volatile private var pollThread: Thread? = null
    @Volatile private var lastHealMs = 0L
    @Volatile var healCount = 0; private set
    // Phase 3 seam: healCount is ATTEMPTS (every tryHeal past the
    // cooldown), never successes — the old log lines printed it as if it
    // were a success count. healSuccessCount counts attempts whose
    // rebind branch actually rebound the process to the best network.
    // GameplayRoomActivity.kt:670 reads "healCount" only; the new key is
    // additive and changes no existing consumer.
    @Volatile var healSuccessCount = 0; private set
    private const val COOLDOWN_MS = 15_000L

    // Fix 2 (NETHEAL logging, 2026-12-06): every heal line ALSO lands in
    // the exported /sdcard/Splendor-Assist/SplendorHealLog.txt. Root cause
    // of the missing v347 heal proof: this engine runs ONLY in the
    // :survival process (PerformanceEngineService, manifest :survival),
    // and RuntimeLogger routes :survival writes to the process-private
    // filesDir/internal-field-log.txt — never in the exported zips —
    // while logcat is never written by log() and Truth_logcat.txt is
    // SYSLOG-only since P2-DEDUP. So even "ConnectionHealEngine started"
    // was invisible in all 4 sets. The mirror uses the same direct
    // single-write O_APPEND append RuntimeSelfHealEngine already uses
    // for this file (no RuntimeLogger queue, no field-log contention —
    // the F40-D1 reason background processes stay off the field log).
    // Fail-open: a storage failure loses only the mirror line.
    private fun nethealLog(message: String) {
        RuntimeLogger.log(message, "NETHEAL")
        try {
            val ts = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US
            ).format(java.util.Date())
            val file = com.assistant.storage.SplendorStorageRoot.file("SplendorHealLog.txt")
            java.io.FileOutputStream(file, true).use { fos ->
                fos.write("$ts: [NETHEAL] $message\n".toByteArray(Charsets.UTF_8))
            }
        } catch (_: Throwable) { }
    }

    // Phase 3 seam: a heal reports its outcome per branch instead of
    // returning Unit. SKIPPED means the branch did not run (cooldown, or
    // a branch that does not apply); it is never logged as a success.
    enum class HealBranch { OK, FAILED, SKIPPED }

    data class HealResult(
        val rescan: HealBranch,
        val rebind: HealBranch,
        val skippedCooldown: Boolean = false,
        val preRttMs: Float = -1f,
        val preQuality: String = "UNKNOWN",
        val postRttMs: Long = -1L
    ) {
        // The heal moved the process onto a live link only when the
        // rebind branch ran and succeeded. A rescan alone heals nothing.
        val healed: Boolean get() = rebind == HealBranch.OK
    }

    // Batch booster: the registered callback + manager are kept so
    // stop() can unregister them. Before this fix stop() only cleared
    // `running`, so the callback could still fire tryHeal() after the
    // service was destroyed (the poll thread exits on its own sleep, but
    // the callback had no teardown at all — unlike NetworkStateEngine,
    // whose stop() unregisters).
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start(ctx: Context) {
        if (running) return; running = true
        // Task 5 (gate): D18 double-start fix, R-1/R-3 shape (GcStall T-14).
        // stop() used to be bare `running = false` with no stored thread
        // and no interrupt: a restart inside the poll sleep left the old
        // poller alive beside the new one (both looping forever, since the
        // old thread wakes to running == true again). Join the old thread
        // 500 ms and give up - with running left true the old poller keeps
        // the engine alive on its own, so start() is a safe no-op.
        val old = pollThread
        if (old != null && old.isAlive) {
            try { old.join(500L) } catch (_: Throwable) {}
            if (old.isAlive) return
        }
        val appCtx = ctx.applicationContext
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    nethealLog("ConnectionHeal: network LOST — healing")
                    healAsync(appCtx)
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.linkDownstreamBandwidthKbps in 1..500) {
                        nethealLog("ConnectionHeal: bandwidth critical — healing")
                        healAsync(appCtx)
                    }
                }
            }
            cm.registerNetworkCallback(req, cb)
            connectivityManager = cm
            networkCallback = cb
        } catch (t: Throwable) {
            nethealLog("ConnectionHeal: callback failed: ${t.message}")
        }
        val t = Thread {
            while (running) {
                try { if (ActionWindowEngine.verdict == "HOLD") healAsync(appCtx) } catch (_: Throwable) {}
                try { Thread.sleep(8_000L) } catch (_: Throwable) { return@Thread }
            }
        }
        t.isDaemon = true; t.name = "net-heal"; t.start()
        pollThread = t
        nethealLog("ConnectionHealEngine started")
    }

    fun stop() {
        running = false
        pollThread?.interrupt()
        val cm = connectivityManager
        val cb = networkCallback
        connectivityManager = null
        networkCallback = null
        if (cm != null && cb != null) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
        }
    }

    // Item 16 Letter C (B1): first live reader for the heal count —
    // GameplayRoomActivity displays it on the diagnostics screen.
    // Before this it was read only by this file's own log lines.
    fun diagnostics(): Map<String, Any> = mapOf(
        "healCount" to healCount,
        "healSuccessCount" to healSuccessCount,
        "running" to running
    )

    // Phase 3 seam: heals run on a worker thread, never on the
    // ConnectivityManager callback thread. tryHeal() below can block —
    // the privileged rescan is a shell round-trip (up to 10 s per
    // command) and the probe hook opens sockets (up to ~3.6 s) — so the
    // three in-file call sites dispatch here and discard the result;
    // the result is already logged inside tryHeal(). A future authority
    // calls tryHeal() directly, off the main thread, and reads the
    // returned HealResult.
    private fun healAsync(ctx: Context) {
        val t = Thread {
            try { tryHeal(ctx) } catch (t: Throwable) {
                nethealLog("ConnectionHeal: heal thread failed: ${t.message}")
            }
        }
        t.isDaemon = true; t.name = "net-heal-work"; t.start()
    }

    // Phase 3 seam: a heal REPORTS its outcome instead of returning
    // Unit and swallowing its failures. Call off the main thread and
    // off the ConnectivityManager callback thread (see healAsync).
    // @Synchronized serialises concurrent heals: two worker threads
    // racing the cooldown check could otherwise both pass it and both
    // count as attempts. A serialised second caller re-checks the
    // cooldown after the first finishes and reports SKIPPED_COOLDOWN.
    @Synchronized
    fun tryHeal(ctx: Context): HealResult {
        val preRtt = NetProbeEngine.rtt
        val preQuality = NetProbeEngine.quality
        val now = System.currentTimeMillis()
        if (now - lastHealMs < COOLDOWN_MS) {
            nethealLog(
                "ConnectionHeal: heal SKIPPED_COOLDOWN (${now - lastHealMs}ms since last, cooldown ${COOLDOWN_MS}ms)")
            return HealResult(HealBranch.SKIPPED, HealBranch.SKIPPED,
                skippedCooldown = true, preRttMs = preRtt, preQuality = preQuality)
        }
        lastHealMs = now; healCount++

        // Branch 1 — rescan, privileged option (b): the old
        // wm.isWifiEnabled + wm.startScan() branch was dead on this
        // device (isWifiEnabled needs ACCESS_WIFI_STATE, which the
        // manifest lacks, so it died before startScan and the catch
        // swallowed it). The manifest is NOT touched. `cmd wifi
        // start-scan` runs as shell (uid 2000) with no location grant
        // and is not throttled by the app's 4-scans-per-2-minutes
        // limit; `list-scan-results` proves the scan actually ran and
        // returned access points. A failure here is REPORTED, never
        // swallowed — the next on-device log must prove whether cmd
        // wifi works on HyperOS. Only the AP count is logged, never
        // the scan output itself.
        val rescan: HealBranch = try {
            val scan = ShizukuShellExecutor.runCommand(arrayOf("cmd", "wifi", "start-scan"))
            if (!scan.ok) {
                nethealLog(
                    "ConnectionHeal: rescan FAILED start-scan exit=${scan.exitCode} err=${scan.error ?: scan.stderr}")
                HealBranch.FAILED
            } else {
                val list = ShizukuShellExecutor.runCommand(arrayOf("cmd", "wifi", "list-scan-results"))
                if (!list.ok) {
                    nethealLog(
                        "ConnectionHeal: rescan FAILED list-scan-results exit=${list.exitCode} err=${list.error ?: list.stderr}")
                    HealBranch.FAILED
                } else {
                    val apLines = list.stdout.lines().count { it.isNotBlank() }
                    nethealLog("ConnectionHeal: rescan OK start-scan + list-scan-results lines=$apLines")
                    HealBranch.OK
                }
            }
        } catch (t: Throwable) {
            nethealLog("ConnectionHeal: rescan FAILED throw ${t.message}")
            HealBranch.FAILED
        }

        // Branch 2 — rebind to the best network. The old code logged
        // "rebound" even when activeNetwork was null (nothing rebound);
        // a null active network is a FAILED rebind, logged as one. A
        // bindProcessToNetwork() that returns false is likewise FAILED:
        // the process was not actually bound, so counting it as a
        // success would be the same dishonest-success class.
        val rebind: HealBranch = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            if (net == null) {
                nethealLog("ConnectionHeal: rebind FAILED no active network")
                HealBranch.FAILED
            } else {
                val bound = cm.bindProcessToNetwork(net)
                if (!bound) {
                    nethealLog("ConnectionHeal: rebind FAILED bindProcessToNetwork returned false")
                    HealBranch.FAILED
                } else {
                    nethealLog("ConnectionHeal: rebind OK active network rebound")
                    HealBranch.OK
                }
            }
        } catch (t: Throwable) {
            nethealLog("ConnectionHeal: rebind FAILED throw ${t.message}")
            HealBranch.FAILED
        }

        if (rebind == HealBranch.OK) healSuccessCount++
        // Outcome, not attempts: the counts are labelled as counters,
        // never printed as a success claim.
        nethealLog(
            "ConnectionHeal: heal outcome rescan=$rescan rebind=$rebind attempts=$healCount successes=$healSuccessCount preRtt=${preRtt}ms preQuality=$preQuality")

        // Probe hook — no new probe code. One post-heal round on this
        // worker thread (never the ConnectivityManager callback thread):
        // rawSample() is one synchronous TCP-connect round (bounded
        // ~3x1200ms worst case); onLinkChanged() wipes the stale history
        // and wakes the probe thread, whose next probeOnce() publishes
        // the fresh verdict through the existing publishNet /
        // publishPing paths within one 2 s probe cycle. Success signal
        // is a live post-heal RTT (>= 0) and/or quality != BAD against
        // the pre-heal values above.
        val postRtt = try { NetProbeEngine.rawSample() } catch (_: Throwable) { -1L }
        nethealLog(
            "ConnectionHeal: post-heal probe rtt=${postRtt}ms pre=${preRtt}ms live=${postRtt >= 0}")
        try { NetProbeEngine.onLinkChanged() } catch (_: Throwable) { }

        return HealResult(rescan, rebind,
            preRttMs = preRtt, preQuality = preQuality, postRttMs = postRtt)
    }
}

/* ========
DnsWarmupEngine
======== */
// V3 INSTANT-REFLEX

/**
 * V3: warmNow() lets the network-state engine force an immediate re-warm the
 * second the link changes - server addresses are hot on the NEW network
 * within a second instead of waiting out the rewarm interval.
 */
