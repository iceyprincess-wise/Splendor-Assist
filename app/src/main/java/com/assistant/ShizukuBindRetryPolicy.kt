package com.assistant

/**
 * Fix 4 (2026-12-06) — Shizuku retry storm: bounded bind retries with a PARK.
 *
 * Fault (PROVEN from the v347 HyperOS 3 vs 4 round, hos4-5): 493
 * SHIZUKU_BIND_ATTEMPT lines against a dead Shizuku server in one
 * session — 338 in the current log + 155 in the .old file — one every
 * 5 s for the whole ~41 min (493 x 5 s); 65 more in hos3-2. Root cause: [ShizukuShellExecutor.tryBindNow]
 * had a 5 s cooldown but NO attempt budget, NO backoff escalation and
 * NO give-up, while TWO ungated periodic triggers call
 * ensureShellBound() forever — the CaptureAuthority monitor tick every
 * 2 s (whole session) and the WatchdogAdapterService scan every 15 s
 * (main + :survival processes). Every tick past the cooldown logged an
 * attempt and pinged a binder that was already known dead, and the
 * attempt could never succeed: tryBindNow returns false before calling
 * bindUserService whenever the binder is dead, so the 493 lines were
 * pure log + binder-IPC spam with zero chance of success while the
 * server is down. Only the user restarting the Shizuku server (or a
 * reboot) can revive it — retrying cannot.
 *
 * Correct behaviour, implemented here and wired into
 * ShizukuShellExecutor.tryBindNow (the single choke point every bind
 * path funnels through): try for a bounded run (12 attempts at the
 * 5 s cooldown, ~60 s — enough for a slow server start), then PARK:
 * at most one quiet probe every 5 min, with the parked state logged
 * ONCE. Unpark triggers: the Shizuku binder-received listener (the
 * server really came back) or a bind success; the 5 min probe is the
 * backstop if the listener transition is missed (a server dead at
 * process start produces no binder-dead transition, so the listener
 * alone cannot be trusted — hos4-5/hos3-2 logged zero
 * SHIZUKU_BINDER_DEAD lines).
 *
 * What this fix does NOT do: it cannot resurrect a dead Shizuku
 * server, and it does not claim the storm caused the :survival
 * REASON_OTHER evictions — the storm runs in our processes while the
 * server is a separate process; HyperOS evicting background processes
 * is the LIKELY common cause of both, UNVERIFIED as a causal link.
 * getevent needs no change: the poller only starts from
 * onServiceConnected, so it never retries while unbound.
 *
 * Pure Kotlin, no Android imports — unit-testable on the JVM.
 */
class ShizukuBindRetryPolicy(
    private val maxAttemptsBeforePark: Int = DEFAULT_MAX_ATTEMPTS_BEFORE_PARK,
    private val attemptCooldownMs: Long = DEFAULT_ATTEMPT_COOLDOWN_MS,
    private val parkProbeIntervalMs: Long = DEFAULT_PARK_PROBE_INTERVAL_MS
) {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "ShizukuBindRetryPolicy")
    companion object {
        /** Attempts at the 5 s cooldown before parking (~60 s of trying). */
        const val DEFAULT_MAX_ATTEMPTS_BEFORE_PARK = 12

        /** Gap between attempts while still trying (unchanged from v347). */
        const val DEFAULT_ATTEMPT_COOLDOWN_MS = 5_000L

        /** Gap between quiet probes once parked (was: an attempt every 5 s forever). */
        const val DEFAULT_PARK_PROBE_INTERVAL_MS = 300_000L
    }

    /** Consecutive failed bind attempts since the last success / unpark. */
    var consecutiveFailures: Int = 0
        private set

    /** True once the budget is spent: attempts are throttled to one probe per [parkProbeIntervalMs]. */
    var parked: Boolean = false
        private set

    /** Minimum gap (ms) before the next bind attempt may fire. */
    fun cooldownMs(): Long = if (parked) parkProbeIntervalMs else attemptCooldownMs

    /**
     * Record one failed bind attempt. Returns true exactly on the
     * transition into PARKED (the caller logs SHIZUKU_BIND_PARKED once);
     * further failures while already parked return false.
     */
    fun recordFailure(): Boolean {
        consecutiveFailures++
        if (!parked && consecutiveFailures >= maxAttemptsBeforePark) {
            parked = true
            return true
        }
        return false
    }

    /** A bind succeeded: the budget resets and any park clears. */
    fun recordSuccess() {
        consecutiveFailures = 0
        parked = false
    }

    /**
     * The Shizuku server came back (binder-received): clear the park so
     * the next tryBindNow binds immediately. Returns true only when this
     * call actually unparked (the caller logs SHIZUKU_BIND_UNPARKED once).
     */
    fun unpark(): Boolean {
        if (!parked) return false
        parked = false
        consecutiveFailures = 0
        return true
    }
}
