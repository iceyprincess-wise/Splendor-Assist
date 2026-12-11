package com.assistant

/**
 * G1 — the ONE "finger is down" signal. Tri-state on purpose: a boolean
 * cannot distinguish "no finger" from "we have no idea", and that
 * confusion is the root cause this patch fixes.
 *
 * Sources, in authority order (first healthy source that speaks wins for
 * its direction; no source may invent the opposite direction):
 *  1. getevent (PhysicalTouchGeteventPoller) — AUTHORITATIVE, UP-capable:
 *     BTN_TOUCH / MT evdev DOWN/UP from the touchscreen device. UP trusted
 *     only while the poller thread is alive (geteventAlive).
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
 *
 * Explicit transition state (touch-gate permanent fix): state() and
 * lastLiftMs() previously inferred DOWN vs UP from strict wall-clock
 * inequalities (lastDownMs > lastUpMs vs lastUpMs > lastDownMs). When a
 * batch replay or fast tap delivered DOWN and UP inside the same wall-clock
 * millisecond, lastDownMs == lastUpMs fell through both branches to
 * Touch.UNKNOWN and lastLiftMs() returned 0L — destroying Leg 3
 * ("post-lift") authorization in PerSourceTouchPolicy. Tracking the latest
 * event explicitly under this object's monitor eliminates same-millisecond
 * ties and cross-field torn reads while preserving all pairing and
 * staleness invariants.
 */
object PhysicalTouchState {

    enum class Touch { DOWN, UP, UNKNOWN }

    private const val STALE_DOWN_MS = 10_000L

    @Volatile private var lastDownMs: Long = 0L
    @Volatile private var lastUpMs: Long = 0L
    @Volatile private var lastDownSource: String = "none"
    @Volatile private var lastUpSource: String = "none"
    @Volatile private var a11yDownActive: Boolean = false
    @Volatile private var lastEvent: Touch = Touch.UNKNOWN
    @Volatile private var geteventAlive: Boolean = false

    /** getevent poller only. */
    @Synchronized
    fun onGeteventDown(now: Long = System.currentTimeMillis()) {
        lastDownMs = now
        lastDownSource = "getevent"
        geteventAlive = true
        lastEvent = Touch.DOWN
        try { UserTouchState.onPhysicalTouch(true, now) } catch (_: Throwable) { }
    }

    /** getevent poller only. Paired only: an UP with no preceding DOWN
     * (e.g. poller started mid-touch) is ignored — it must not open a
     * post-lift authorisation window for a lift that never happened. */
    @Synchronized
    fun onGeteventUp(now: Long = System.currentTimeMillis()) {
        geteventAlive = true
        if (lastEvent == Touch.DOWN) {
            lastUpMs = now
            lastUpSource = "getevent"
            a11yDownActive = false
            lastEvent = Touch.UP
            try { UserTouchState.onPhysicalTouch(false, now) } catch (_: Throwable) { }
        }
    }

    /** getevent poller heartbeat: false when the poller thread died / stopped. */
    @Synchronized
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
    @Synchronized
    fun onAccessibilityTouch(down: Boolean, now: Long = System.currentTimeMillis()) {
        if (down) {
            lastDownMs = now
            lastDownSource = "a11y"
            a11yDownActive = true
            lastEvent = Touch.DOWN
        } else if (a11yDownActive) {
            a11yDownActive = false
            lastUpMs = now
            lastUpSource = "a11y"
            lastEvent = Touch.UP
        }
    }

    /** Overlay outside-touch fallback — DOWN ONLY, never asserts UP. */
    @Synchronized
    fun onOutsideTouchDown(now: Long = System.currentTimeMillis()) {
        lastDownMs = now
        lastDownSource = "overlay-outside"
        lastEvent = Touch.DOWN
    }

    @Synchronized
    fun state(now: Long = System.currentTimeMillis()): Touch {
        return when (lastEvent) {
            Touch.DOWN -> if (now - lastDownMs in 0..STALE_DOWN_MS) Touch.DOWN else Touch.UNKNOWN
            Touch.UP -> {
                // UP is believed only from a source that can report UP and is
                // currently healthy. getevent: poller alive. a11y: the UP came
                // from a paired START->END, which by construction means the
                // stream delivered both halves. Anything else: UNKNOWN.
                if ((lastUpSource == "getevent" && geteventAlive) || lastUpSource == "a11y") Touch.UP
                else Touch.UNKNOWN
            }
            Touch.UNKNOWN -> Touch.UNKNOWN
        }
    }

    fun isDown(now: Long = System.currentTimeMillis()): Boolean = state(now) == Touch.DOWN

    /** ms of the most recent lift (UP), or 0 when none ever seen or source unhealthy. G2 hold-off and G3 post-lift read this. */
    @Synchronized
    fun lastLiftMs(): Long =
        if (lastEvent == Touch.UP && ((lastUpSource == "getevent" && geteventAlive) || lastUpSource == "a11y")) lastUpMs
        else 0L

    @Synchronized
    fun snapshot(now: Long = System.currentTimeMillis()): String =
        "physical=${state(now)} downSrc=$lastDownSource upSrc=$lastUpSource geteventAlive=$geteventAlive"

    @Synchronized
    fun reset() {
        lastDownMs = 0L
        lastUpMs = 0L
        lastDownSource = "none"
        lastUpSource = "none"
        a11yDownActive = false
        lastEvent = Touch.UNKNOWN
        geteventAlive = false
    }
}
