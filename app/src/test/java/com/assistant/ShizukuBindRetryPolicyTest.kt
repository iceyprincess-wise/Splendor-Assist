package com.assistant

import org.junit.Assert.*
import org.junit.Test

/**
 * Fix 4 (2026-12-06) — Shizuku retry storm harness.
 *
 * Fault reproduced from the v347 round (hos4-5): 493 SHIZUKU_BIND_ATTEMPT
 * lines against a dead server in one session — 338 in the current log +
 * 155 in the .old file — one every 5 s for the whole ~41 min
 * session — the old code had a 5 s cooldown but no attempt budget, no
 * park and no give-up. Post-fix a dead-server session is bounded:
 * 12 attempts at 5 s (~60 s), then PARKED with one quiet probe every
 * 5 min — 12 + 7 = 19 attempts over 41 min instead of 493 — until the
 * binder comes back (unpark) or a bind succeeds.
 *
 * The policy is pure Kotlin, so the budget/park/unpark behaviour is
 * tested here on the JVM; ShizukuShellExecutor wires it into
 * tryBindNow (the single choke point), onServiceConnected (success)
 * and the binder-received listener (unpark).
 */
class ShizukuBindRetryPolicyTest {

    @Test fun freshPolicyTriesAtFiveSecondCooldown() {
        val policy = ShizukuBindRetryPolicy()
        assertFalse(policy.parked)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(5_000L, policy.cooldownMs())
    }

    @Test fun eleventhFailureStillTrying() {
        val policy = ShizukuBindRetryPolicy()
        repeat(11) { assertFalse(policy.recordFailure()) }
        assertFalse(policy.parked)
        assertEquals(5_000L, policy.cooldownMs())
    }

    @Test fun twelfthFailureParksExactlyOnce() {
        val policy = ShizukuBindRetryPolicy()
        repeat(11) { policy.recordFailure() }
        assertTrue(policy.recordFailure())
        assertTrue(policy.parked)
        assertEquals(12, policy.consecutiveFailures)
        assertEquals(300_000L, policy.cooldownMs())
    }

    @Test fun furtherFailuresWhileParkedDoNotReLogPark() {
        val policy = ShizukuBindRetryPolicy()
        repeat(12) { policy.recordFailure() }
        assertTrue(policy.parked)
        // recordFailure returns false while already parked: the caller
        // logs SHIZUKU_BIND_PARKED once, on the transition only.
        repeat(5) { assertFalse(policy.recordFailure()) }
        assertTrue(policy.parked)
        assertEquals(300_000L, policy.cooldownMs())
    }

    @Test fun deadSessionAttemptCountIsBounded() {
        // hos4-5 arithmetic: a 41 min dead-server session drew 493
        // attempts pre-fix (one per 5 s). Post-fix the policy allows
        // 12 tries, then one probe per 5 min: 12 + 7 probes over the
        // remaining 40 min = 19 attempts. Simulate the clock: an
        // attempt may fire only when now - lastAttempt >= cooldown.
        val policy = ShizukuBindRetryPolicy()
        var attempts = 0
        var nowMs = 0L
        var lastAttemptMs = -1_000_000L
        val sessionEndMs = 41 * 60 * 1_000L
        while (nowMs <= sessionEndMs) {
            if (nowMs - lastAttemptMs >= policy.cooldownMs()) {
                lastAttemptMs = nowMs
                attempts++
                policy.recordFailure()
            }
            nowMs += 2_000L // CaptureAuthority monitor tick cadence
        }
        assertEquals(19, attempts)
        assertTrue(policy.parked)
    }

    @Test fun bindSuccessResetsBudgetAndClearsPark() {
        val policy = ShizukuBindRetryPolicy()
        repeat(12) { policy.recordFailure() }
        assertTrue(policy.parked)
        policy.recordSuccess()
        assertFalse(policy.parked)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(5_000L, policy.cooldownMs())
    }

    @Test fun binderReceivedUnparksOnlyWhenParked() {
        val policy = ShizukuBindRetryPolicy()
        assertFalse(policy.unpark())
        repeat(12) { policy.recordFailure() }
        assertTrue(policy.parked)
        assertTrue(policy.unpark())
        assertFalse(policy.parked)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(5_000L, policy.cooldownMs())
        // Second unpark is a no-op: no duplicate SHIZUKU_BIND_UNPARKED line.
        assertFalse(policy.unpark())
    }

    @Test fun liveServerNeverParks() {
        // A flapping server that fails 5 times then binds: no park.
        val policy = ShizukuBindRetryPolicy()
        repeat(5) { policy.recordFailure() }
        policy.recordSuccess()
        assertFalse(policy.parked)
        assertEquals(0, policy.consecutiveFailures)
    }
}
