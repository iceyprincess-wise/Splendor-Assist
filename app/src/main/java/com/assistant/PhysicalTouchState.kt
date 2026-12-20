package com.assistant

import com.assistant.runtime.UserIntentDirection
import kotlin.math.hypot

/**
 * G1 — the ONE "finger is down" signal. Tri-state on purpose: a boolean
 * cannot distinguish "no finger" from "we have no idea", and that
 * confusion is the root cause this patch fixes.
 *
 * Sources, in authority order (first healthy source that speaks wins for
 * its direction; no source may invent the opposite direction):
 *  1. getevent (PhysicalTouchGeteventPoller) — AUTHORITATIVE, UP-capable:
 *     BTN_TOUCH / MT evdev DOWN/UP + live multi-touch (X, Y) coordinates
 *     from the touchscreen device. UP trusted only while the poller thread
 *     is alive (geteventAlive).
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
 * HARDWARE SLOT & JOYSTICK INTENT (instant zero-frame input awareness):
 * When the in-process evdev reader supplies normalized multi-touch points,
 * each active finger is classified in O(1) (zero heap allocation) against
 * [ButtonMappingEngine]'s measured attacking/defending button geometry:
 *   slot 0 = Joystick (live deflection vector [hardwareJoystickDirection])
 *   slot 1 = Through / Match-up
 *   slot 2 = Shoot (Clear) / Tackle
 *   slot 3 = Pass / Switch
 *   slot 4 = Dash / Dash & Pressure
 * This gives the app <2 ms knowledge of both left-thumb joystick direction
 * and right-thumb button taps (even simultaneously during multi-touch),
 * instead of waiting 66-133 ms for 2-frame pixel occlusion.
 */
object PhysicalTouchState {

    enum class Touch { DOWN, UP, UNKNOWN }

    private const val STALE_DOWN_MS = 10_000L
    private const val HARDWARE_JOY_FRESH_MS = 140L

    // Source-frame (1600x720) reference dimensions matching ButtonMappingEngine.BUTTONS.
    private const val REF_SRC_W = 1600f
    private const val REF_SRC_H = 720f
    private const val JOY_HIT_RADIUS_SRC_PX = 195f
    private const val JOY_DEADZONE_SRC_PX = 10f
    private const val JOY_MAX_DEFLECT_SRC_PX = 95f
    private const val SMALL_BTN_HIT_RADIUS_SRC_PX = 92f
    private const val DASH_BTN_HIT_RADIUS_SRC_PX = 104f

    @Volatile private var lastDownMs: Long = 0L
    @Volatile private var lastUpMs: Long = 0L
    @Volatile private var lastDownSource: String = "none"
    @Volatile private var lastUpSource: String = "none"
    @Volatile private var a11yDownActive: Boolean = false
    @Volatile private var lastEvent: Touch = Touch.UNKNOWN
    @Volatile private var geteventAlive: Boolean = false

    // Zero-allocation hardware multi-touch slot classification state.
    @Volatile private var hardwareCoordsLive: Boolean = false
    @Volatile private var hardwareHeldMask: Int = 0
    @Volatile private var hardwareTouchUpdateMs: Long = 0L
    @Volatile private var activeFingerCount: Int = 0
    private val slotDownMs = LongArray(5)
    private val slotUpMs = LongArray(5)
    @Volatile private var slot4StartSrcX: Float = 0f
    @Volatile private var slot4StartSrcY: Float = 0f
    @Volatile private var slot4CurSrcX: Float = 0f
    @Volatile private var slot4CurSrcY: Float = 0f
    @Volatile private var lastSlot4DxSrc: Float = 0f
    @Volatile private var lastSlot4DySrc: Float = 0f
    @Volatile private var lastSlot4HoldMs: Long = 0L
    @Volatile private var joyDirX: Float = 0f
    @Volatile private var joyDirY: Float = 0f
    @Volatile private var joyDirMag: Float = 0f
    @Volatile private var joyDirActive: Boolean = false
    @Volatile private var joyDirMs: Long = 0L
    // Dynamic movable-stick touchdown anchor (allows Narrow/Medium/Wide or any custom position).
    @Volatile private var joyAnchorSrcX: Float = -1f
    @Volatile private var joyAnchorSrcY: Float = -1f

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
            val prevMask = hardwareHeldMask
            if (prevMask != 0) {
                for (slot in 0 until 5) {
                    if ((prevMask and (1 shl slot)) != 0) {
                        slotUpMs[slot] = now
                        if (slot == 4) {
                            lastSlot4HoldMs = (now - slotDownMs[4]).coerceAtLeast(0L)
                            lastSlot4DxSrc = slot4CurSrcX - slot4StartSrcX
                            lastSlot4DySrc = slot4CurSrcY - slot4StartSrcY
                        }
                    }
                }
            }
            hardwareHeldMask = 0
            activeFingerCount = 0
            joyDirActive = false
            joyAnchorSrcX = -1f
            joyAnchorSrcY = -1f
            try { UserTouchState.onPhysicalTouch(false, now) } catch (_: Throwable) { }
            // Immediately wake the execution bus so any retained high-value post-lift intent fires crisply.
            try { com.assistant.execution.CentralExecutionBus.onSubmitWake?.invoke() } catch (_: Throwable) { }
        }
    }

    /**
     * Classify a live evdev multi-touch snapshot in normalized landscape screen
     * coordinates `[0..1] x [0..1]` against [ButtonMappingEngine]'s dynamic centers.
     */
    @Synchronized
    fun onHardwareTouchSnapshot(
        normXs: FloatArray,
        normYs: FloatArray,
        count: Int,
        hasLastEvent: Boolean = false,
        lastNx: Float = 0f,
        lastNy: Float = 0f,
        isDown: Boolean = count > 0,
        now: Long = System.currentTimeMillis()
    ) {
        hardwareCoordsLive = true
        hardwareTouchUpdateMs = now
        val safeCount = count.coerceIn(0, minOf(normXs.size, normYs.size))
        val prevFingerCount = activeFingerCount
        activeFingerCount = if (isDown) safeCount else 0

        val prevMask = hardwareHeldMask
        var newMask = 0
        var sawJoyFinger = false
        var bestJoyDx = 0f
        var bestJoyDy = 0f
        var bestJoyDist = 0f

        val joyCenter = ButtonMappingEngine.resolvedJoystickCenter(ButtonMappingEngine.Orientation.LANDSCAPE)
        val defaultJoySrcX = joyCenter.first * REF_SRC_W
        val defaultJoySrcY = joyCenter.second * REF_SRC_H

        if (isDown) {
            for (i in 0 until safeCount) {
                val nx = normXs[i]
                val ny = normYs[i]
                if (!nx.isFinite() || !ny.isFinite()) continue
                val slot = classifyNormalizedPoint(nx, ny, defaultJoySrcX, defaultJoySrcY)
                if (slot in 0..4) {
                    newMask = newMask or (1 shl slot)
                    if (slot == 0) {
                        val sx = nx * REF_SRC_W
                        val sy = ny * REF_SRC_H
                        // Movable-stick / custom-position support: touches within the active stick's
                        // outer halo snap to the detected stick center for instant frame-0 deflection;
                        // touches elsewhere in the left play zone latch as a movable-stick anchor.
                        if (joyAnchorSrcX < 0f || (prevMask and 1) == 0) {
                            val distFromDefault = hypot((sx - defaultJoySrcX).toDouble(), (sy - defaultJoySrcY).toDouble()).toFloat()
                            val stickSnapRadius = (com.assistant.execution.DispatchBounds.maxDragPx?.let { it * 2.8f } ?: 145f)
                                .coerceIn(135f, 185f)
                            if (distFromDefault <= stickSnapRadius) {
                                joyAnchorSrcX = defaultJoySrcX
                                joyAnchorSrcY = defaultJoySrcY
                            } else {
                                joyAnchorSrcX = sx
                                joyAnchorSrcY = sy
                            }
                        }
                        val dx = sx - joyAnchorSrcX
                        val dy = sy - joyAnchorSrcY
                        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (!sawJoyFinger || dist > bestJoyDist) {
                            sawJoyFinger = true
                            bestJoyDx = dx
                            bestJoyDy = dy
                            bestJoyDist = dist
                        }
                    }
                }
            }
        }
        if (!sawJoyFinger) {
            joyAnchorSrcX = -1f
            joyAnchorSrcY = -1f
        }

        // Update slot DOWN / UP edge timestamps and Slot 4 (Dash / Dash & Pressure) drag vector.
        for (slot in 0 until 5) {
            val bit = 1 shl slot
            val wasHeld = (prevMask and bit) != 0
            val nowHeld = (newMask and bit) != 0
            if (nowHeld && !wasHeld) {
                slotDownMs[slot] = now
            } else if (!nowHeld && wasHeld) {
                slotUpMs[slot] = now
                if (slot == 4) {
                    lastSlot4HoldMs = (now - slotDownMs[4]).coerceAtLeast(0L)
                    lastSlot4DxSrc = slot4CurSrcX - slot4StartSrcX
                    lastSlot4DySrc = slot4CurSrcY - slot4StartSrcY
                }
            }
        }
        if (isDown && (newMask and (1 shl 4)) != 0) {
            for (i in 0 until safeCount) {
                val nx = normXs[i]; val ny = normYs[i]
                if (!nx.isFinite() || !ny.isFinite()) continue
                if (classifyNormalizedPoint(nx, ny, defaultJoySrcX, defaultJoySrcY) == 4) {
                    val sx = nx * REF_SRC_W
                    val sy = ny * REF_SRC_H
                    if ((prevMask and (1 shl 4)) == 0) {
                        slot4StartSrcX = sx
                        slot4StartSrcY = sy
                    }
                    slot4CurSrcX = sx
                    slot4CurSrcY = sy
                    break
                }
            }
        }

        // Sub-frame fast-tap catch: if a finger pressed and lifted between two polls
        // on a button slot (1..4), lastEvent still holds its coordinates so the tap is never missed.
        if (hasLastEvent && lastNx.isFinite() && lastNy.isFinite()) {
            val lastSlot = classifyNormalizedPoint(lastNx, lastNy, defaultJoySrcX, defaultJoySrcY)
            if (lastSlot in 1..4) {
                val bit = 1 shl lastSlot
                val nowHeld = (newMask and bit) != 0
                val wasHeld = (prevMask and bit) != 0
                if (!nowHeld && !wasHeld && (!isDown || safeCount < prevFingerCount)) {
                    slotDownMs[lastSlot] = now
                    slotUpMs[lastSlot] = now
                    if (lastSlot == 4) {
                        lastSlot4HoldMs = 45L
                        lastSlot4DxSrc = 0f
                        lastSlot4DySrc = 0f
                    }
                }
            }
        }

        hardwareHeldMask = newMask
        if (sawJoyFinger && bestJoyDist >= JOY_DEADZONE_SRC_PX && bestJoyDist.isFinite()) {
            joyDirX = bestJoyDx / bestJoyDist
            joyDirY = bestJoyDy / bestJoyDist
            val maxDeflect = com.assistant.execution.DispatchBounds.maxDragPx?.let { it * 2.5f }
                ?.coerceIn(45f, 160f) ?: JOY_MAX_DEFLECT_SRC_PX
            joyDirMag = (bestJoyDist / maxDeflect).coerceIn(0f, 1f)
            joyDirActive = true
            joyDirMs = now
        } else if (!sawJoyFinger) {
            joyDirActive = false
        }
    }

    /**
     * Pure normalized landscape `[0..1] x [0..1]` point -> slot id (`0..4`), or `-1` outside all controls.
     * Position-free: uses dynamic [ButtonMappingEngine.center] (which tracks user-moved buttons)
     * and treats any lower-left touch (`nx < 0.45 && ny > 0.30`) as movable joystick slot 0.
     */
    internal fun classifyNormalizedPoint(
        nx: Float,
        ny: Float,
        joySrcX: Float = ButtonMappingEngine.resolvedJoystickCenter(ButtonMappingEngine.Orientation.LANDSCAPE).first * REF_SRC_W,
        joySrcY: Float = ButtonMappingEngine.resolvedJoystickCenter(ButtonMappingEngine.Orientation.LANDSCAPE).second * REF_SRC_H
    ): Int {
        val sx = nx * REF_SRC_W
        val sy = ny * REF_SRC_H

        // Left half: Joystick drag zone (supports both fixed and movable stick anywhere in left play zone).
        val jDist = hypot((sx - joySrcX).toDouble(), (sy - joySrcY).toDouble()).toFloat()
        if (jDist <= JOY_HIT_RADIUS_SRC_PX || (nx in 0.02f..0.44f && ny in 0.32f..0.98f)) return 0

        // Right half: nearest of the 4 dynamically located action buttons within ergonomic hit radius.
        var bestSlot = -1
        var bestDist = Float.MAX_VALUE
        val dynBtns = arrayOf(
            ButtonMappingEngine.Button.MATCHUP_THROUGH to 1,
            ButtonMappingEngine.Button.TACKLE_SHOOT to 2,
            ButtonMappingEngine.Button.SWITCH_PASS to 3,
            ButtonMappingEngine.Button.DASH to 4
        )
        for (pair in dynBtns) {
            val btn = pair.first
            val slot = pair.second
            val (bnx, bny) = ButtonMappingEngine.center(btn, ButtonMappingEngine.Orientation.LANDSCAPE)
            val bx = bnx * REF_SRC_W
            val by = bny * REF_SRC_H
            val hitR = if (btn == ButtonMappingEngine.Button.DASH) DASH_BTN_HIT_RADIUS_SRC_PX else SMALL_BTN_HIT_RADIUS_SRC_PX
            val d = hypot((sx - bx).toDouble(), (sy - by).toDouble()).toFloat()
            if (d <= hitR && d < bestDist) {
                bestDist = d
                bestSlot = slot
            }
        }
        return bestSlot
    }

    /** Live bitmask of hardware-held slots (bit 0=joystick, bits 1..4=Through/Shoot/Pass/Dash). */
    @Synchronized
    fun hardwareHeldSlotMask(now: Long = System.currentTimeMillis()): Int {
        if (!hardwareCoordsLive) return 0
        if (state(now) != Touch.DOWN) return 0
        if (now - hardwareTouchUpdateMs !in 0L..STALE_DOWN_MS) return 0
        return hardwareHeldMask
    }

    fun isHardwareSlotHeld(slot: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (slot !in 0..4) return false
        return (hardwareHeldSlotMask(now) and (1 shl slot)) != 0
    }

    /** True while [slot] is held OR was pressed/released within [windowMs] (catches quick <30 ms Pass taps). */
    @Synchronized
    fun wasSlotRecentlyTapped(slot: Int, windowMs: Long = 180L, now: Long = System.currentTimeMillis()): Boolean {
        if (slot !in 0..4) return false
        if ((hardwareHeldSlotMask(now) and (1 shl slot)) != 0) return true
        val downAge = now - slotDownMs[slot]
        val upAge = now - slotUpMs[slot]
        return (slotDownMs[slot] > 0L && downAge in 0L..windowMs) ||
            (slotUpMs[slot] > 0L && upAge in 0L..windowMs)
    }

    @Synchronized
    fun lastSlotTapMs(slot: Int): Long {
        if (slot !in 0..4) return 0L
        return maxOf(slotDownMs[slot], slotUpMs[slot])
    }

    @Synchronized
    fun slotUpTimestampMs(slot: Int): Long {
        if (slot !in 0..4) return 0L
        return slotUpMs[slot]
    }

    /** Returns `(dxSrcPx, dySrcPx, holdMs)` of the most recently completed Slot 4 (Dash / Dash & Pressure) touch. */
    @Synchronized
    fun lastSlot4GestureMetrics(): Triple<Float, Float, Long> =
        Triple(lastSlot4DxSrc, lastSlot4DySrc, lastSlot4HoldMs)

    /** Instant hardware joystick direction while held (null immediately after joystick finger lifts). */
    @Synchronized
    fun hardwareJoystickDirection(now: Long = System.currentTimeMillis()): UserIntentDirection? {
        if (!hardwareCoordsLive || !joyDirActive) return null
        if (state(now) != Touch.DOWN) return null
        if ((hardwareHeldMask and 1) == 0) return null
        if (now - joyDirMs !in 0L..HARDWARE_JOY_FRESH_MS) return null
        return UserIntentDirection(
            dirX = joyDirX,
            dirY = joyDirY,
            magnitude = joyDirMag,
            confidence = 1.0f
        )
    }

    fun isHardwareTouchCoordsLive(): Boolean = hardwareCoordsLive

    /**
     * True when the Shizuku evdev poller is alive and actively delivering verified
     * multi-touch coordinates (refreshed on every touch event and 2s heartbeat).
     * When true, pixel-occlusion button guesses cannot hallucinate phantom holds.
     */
    @Synchronized
    fun hasAuthoritativeHardwareSlots(now: Long = System.currentTimeMillis()): Boolean =
        hardwareCoordsLive && geteventAlive && (now - hardwareTouchUpdateMs in 0L..5_000L)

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
        "physical=${state(now)} downSrc=$lastDownSource upSrc=$lastUpSource geteventAlive=$geteventAlive hwMask=${hardwareHeldSlotMask(now)} fingers=$activeFingerCount"

    @Synchronized
    fun reset() {
        lastDownMs = 0L
        lastUpMs = 0L
        lastDownSource = "none"
        lastUpSource = "none"
        a11yDownActive = false
        lastEvent = Touch.UNKNOWN
        geteventAlive = false
        hardwareCoordsLive = false
        hardwareHeldMask = 0
        hardwareTouchUpdateMs = 0L
        activeFingerCount = 0
        for (i in 0 until 5) {
            slotDownMs[i] = 0L
            slotUpMs[i] = 0L
        }
        slot4StartSrcX = 0f
        slot4StartSrcY = 0f
        slot4CurSrcX = 0f
        slot4CurSrcY = 0f
        lastSlot4DxSrc = 0f
        lastSlot4DySrc = 0f
        lastSlot4HoldMs = 0L
        joyDirX = 0f
        joyDirY = 0f
        joyDirMag = 0f
        joyDirActive = false
        joyDirMs = 0L
        joyAnchorSrcX = -1f
        joyAnchorSrcY = -1f
    }
}
