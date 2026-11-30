package com.assistant

import java.util.concurrent.atomic.AtomicLong

/**
 * G1 — the ONE "finger is down" signal. Tri-state on purpose: a boolean
 * cannot distinguish "no finger" from "we have no idea", and that
 * confusion is the root cause this patch fixes.
 *
 * Sources, in authority order (first healthy source that speaks wins for
 * its direction; no source may invent the opposite direction):
 *  1. getevent (PhysicalTouchGeteventPoller) — AUTHORITATIVE, UP-capable:
 *     BTN_TOUCH DOWN/UP from the touchscreen device. UP trusted only
 *     while the poller thread is alive (geteventAlive).
 *  2. Accessibility (SmartAssistAccessibilityEngine) — UP-capable but
 *     STARVED on this device (touchEventAgeMs=-1, fx0x): a START/END pair
 *     is believed when it arrives (paired only — an END with no preceding
 *     START is ignored, it cannot clear a real finger), but absence of
 *     events proves nothing, so A11Y alone can never move UNKNOWN -> UP
 *     unless a paired START was seen first.
 *  3. Overlay FLAG_WATCH_OUTSIDE_TOUCH (fallback, NOT in this patch —
 *     needs a separate tiny window; see G1e) — DOWN-ONLY: ACTION_OUTSIDE
 *     asserts DOWN, never UP.
 *
 * Stale-DOWN decay: a DOWN with no confirming event for > STALE_DOWN_MS
 * decays to UNKNOWN, never to UP (a lost UP event must not become a
 * false "finger up"). 10 s is longer than any real hold that matters
 * here and shorter than a stuck-forever leak; device-unproven.
 */
object PhysicalTouchState {

    enum class Touch { DOWN, UP, UNKNOWN }

    private const val STALE_DOWN_MS = 10_000L

    @Volatile private var lastDownMs: Long = 0L
    @Volatile private var lastUpMs: Long = 0L
    @Volatile private var lastDownSource: String = "none"
    @Volatile private var lastUpSource: String = "none"
    @Volatile private var lastA11yStartMs: Long = 0L
    @Volatile private var geteventAlive: Boolean = false

    /** getevent poller only. */
    fun onGeteventDown(now: Long = System.currentTimeMillis()) {
        lastDownMs = now; lastDownSource = "getevent"; geteventAlive = true
    }

    /** getevent poller only. Paired only: an UP with no preceding DOWN
     * (e.g. poller started mid-touch) is ignored — it must not open a
     * post-lift authorisation window for a lift that never happened. */
    fun onGeteventUp(now: Long = System.currentTimeMillis()) {
        geteventAlive = true
        if (lastDownMs > lastUpMs) { lastUpMs = now; lastUpSource = "getevent" }
    }

    /** getevent poller heartbeat: false when the poller thread died / stopped. */
    fun setGeteventAlive(alive: Boolean) { geteventAlive = alive }

    fun isGeteventAlive(): Boolean = geteventAlive

    /**
     * Accessibility feed — call from SmartAssistAccessibilityEngine
     * inside the SAME TouchSourceDiscriminator guard as setTouching().
     * DOWN: any START. UP: only a PAIRED END (a START was seen since the
     * last UP); an unpaired END is ignored — it cannot clear a finger
     * that may still be down (our own gesture's END is already filtered
     * upstream by the discriminator guard).
     */
    fun onAccessibilityTouch(down: Boolean, now: Long = System.currentTimeMillis()) {
        if (down) {
            lastDownMs = now; lastDownSource = "a11y"; lastA11yStartMs = now
        } else if (lastA11yStartMs > lastUpMs) {
            lastUpMs = now; lastUpSource = "a11y"
        }
    }

    /** Overlay outside-touch fallback — DOWN ONLY, never asserts UP. */
    fun onOutsideTouchDown(now: Long = System.currentTimeMillis()) {
        lastDownMs = now; lastDownSource = "overlay-outside"
    }

    fun state(now: Long = System.currentTimeMillis()): Touch {
        if (lastDownMs > lastUpMs) {
            return if (now - lastDownMs in 0..STALE_DOWN_MS) Touch.DOWN else Touch.UNKNOWN
        }
        if (lastUpMs > lastDownMs) {
            // UP is believed only from a source that can report UP and is
            // currently healthy. getevent: poller alive. a11y: the UP came
            // from a paired START->END, which by construction means the
            // stream delivered both halves. Anything else: UNKNOWN.
            return if (lastUpSource == "getevent" && geteventAlive) Touch.UP
            else if (lastUpSource == "a11y") Touch.UP
            else Touch.UNKNOWN
        }
        return Touch.UNKNOWN
    }

    fun isDown(now: Long = System.currentTimeMillis()): Boolean = state(now) == Touch.DOWN

    /** ms of the most recent lift (UP), or 0 when none ever seen. G2 hold-off reads this. */
    fun lastLiftMs(): Long = if (lastUpMs > lastDownMs) lastUpMs else 0L

    fun snapshot(now: Long = System.currentTimeMillis()): String =
        "physical=${state(now)} downSrc=$lastDownSource upSrc=$lastUpSource geteventAlive=$geteventAlive"

    fun reset() {
        lastDownMs = 0L; lastUpMs = 0L; lastDownSource = "none"; lastUpSource = "none"
        lastA11yStartMs = 0L; geteventAlive = false
    }
}
