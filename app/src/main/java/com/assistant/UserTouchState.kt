package com.assistant

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object UserTouchState {
    private val touching = AtomicBoolean(false)
    private val lastTouchTimeMs = AtomicLong(0L)
    // Dynamic window for active touch retention (ms)
    private const val TOUCH_RETENTION_WINDOW_MS = 2500L

    // Phase 0 #2 — authorization windows for isUserTouchAuthorizing().
    // These do NOT change isTouching() (stall evidence keeps the 2500 ms
    // retention). They bound the AUTHORIZING signal only.
    //
    // MAX_CONTINUOUS_AUTHORIZATION_MS (5000): the longest the touching
    // flag may stay continuously true without a fresh START event before
    // authorization is withdrawn. A genuine hold re-raises START
    // periodically (new interaction / re-grip), so a live hold refreshes
    // lastTouchStartMs; a stuck flag (lost END event, A1) never does.
    // 5 s is long enough to cover any genuine continuous hold between
    // START re-raises and short enough that a stuck-true leak stops
    // authorizing within 5 s instead of forever.
    private const val MAX_CONTINUOUS_AUTHORIZATION_MS = 5000L
    //
    // AUTHORIZATION_RETENTION_MS (500): after lift, authorization
    // expires within 500 ms — long enough to cover the frame gap
    // between the END event and the next gate check (~50 ms at the
    // 20 fps processed rate), short enough to kill the 2.5 s ghost
    // window (GHOST-2) for authorization. This is the window that is
    // shorter than the 2500 ms retention; the 5000 ms cap above bounds
    // a continuously-true flag instead. The 2500 ms retention stays
    // for TouchQualityEngine stall evidence only.
    private const val AUTHORIZATION_RETENTION_MS = 1_500L

    // Timestamp of the most recent TYPE_TOUCH_INTERACTION_START, set
    // in setTouching(true) alongside lastTouchTimeMs. Kept separate so
    // the authorization guard does not silently depend on the retention
    // field's semantics if they ever change.
    private val lastTouchStartMs = AtomicLong(0L)

    // ProximityHold PROX log: wall time of the most recent
    // TYPE_TOUCH_INTERACTION_START, or 0 when none. Read-only
    // accessor — the field and its write path are unchanged.
    fun lastTouchStartMs(): Long = lastTouchStartMs.get()

    fun setTouching(value: Boolean) {
        touching.set(value)
        if (value) {
            val now = System.currentTimeMillis()
            lastTouchTimeMs.set(now)
            lastTouchStartMs.set(now)
        }
    }

    /**
     * Bridges verified hardware touchscreen DOWN/UP from [PhysicalTouchState]
     * (evdev getevent) into [UserTouchState] for devices like Redmi 15C HyperOS 4
     * where Accessibility TYPE_TOUCH_INTERACTION_START/END events are starved
     * (touchEventAgeMs=-1). Guarded by [TouchSourceDiscriminator] on DOWN so an
     * injected gesture can never self-authorize; paired UP refreshes
     * [lastTouchTimeMs] so the short post-lift window works even after a long hold.
     */
    fun onPhysicalTouch(down: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (down) {
            if (TouchSourceDiscriminator.isAppGestureActive(nowMs)) return
            val wasDown = touching.getAndSet(true)
            lastTouchTimeMs.set(nowMs)
            lastTouchStartMs.set(nowMs)
            if (!wasDown) {
                try { RuntimeDecisionLoop.invalidateGestureEnvelopeOnManualTouch() } catch (_: Throwable) { }
            }
        } else {
            val wasDown = touching.getAndSet(false)
            if (wasDown) {
                lastTouchTimeMs.set(nowMs)
            }
        }
    }

    fun isTouching(): Boolean {
        if (touching.get()) return true
        val elapsed = System.currentTimeMillis() - lastTouchTimeMs.get()
        return elapsed in 0..TOUCH_RETENTION_WINDOW_MS
    }

    fun isUserTouchAuthorizing(now: Long = System.currentTimeMillis()): Boolean {
        // (1) Source discrimination: our own injected gesture is not a
        // user touch. While our gesture is live, no authorization.
        if (TouchSourceDiscriminator.isAppGestureActive(now)) return false
        // (1b) Recover a real physical finger that landed during our previous stroke's
        // guard window: evdev only sees physical glass touches (never injected strokes),
        // so once our stroke window closes, a still-down physical finger re-syncs
        // immediately instead of waiting for the 2 s evdev heartbeat.
        if (!touching.get() && PhysicalTouchState.isDown(now)) {
            touching.set(true)
            lastTouchTimeMs.set(now)
            lastTouchStartMs.set(now)
        }
        // (2) Stuck-true guard: the flag may be continuously true for at
        // most MAX_CONTINUOUS_AUTHORIZATION_MS without a fresh START.
        // Past that, the END event was lost — stop authorizing.
        if (touching.get()) {
            return (now - lastTouchStartMs.get()) in 0..MAX_CONTINUOUS_AUTHORIZATION_MS
        }
        // (3) Active-play post-lift window: expires cleanly after AUTHORIZATION_RETENTION_MS
        // and is cleared immediately when leaving live gameplay (menus/pause/settings).
        val elapsed = now - lastTouchTimeMs.get()
        return elapsed in 0..AUTHORIZATION_RETENTION_MS
    }

    /** Immediately clears post-lift touch authorization on menu / pause / settings entry. */
    fun clearAuthorization() {
        touching.set(false)
        lastTouchTimeMs.set(0L)
        lastTouchStartMs.set(0L)
    }

    fun resetForTest() {
        clearAuthorization()
    }
}
