package com.assistant

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2

/**
 * UserIntentVision (Tier 2) — per-slot user-intent inference from
 * on-screen control pixels.
 *
 * GAP (verified at 7bf1c686): UserTouchState is a single global
 * AtomicBoolean — it says THAT the user touches, never WHICH control
 * they hold. The trainer already infers two holds this way (slot 1
 * Through, slot 4 Dash: centre pixel leaving its at-rest green while
 * touching, 2 consecutive frames = a press/hold CANDIDATE). Slots 2
 * (Shoot/Tackle) and 3 (Pass/Switch) had no hold probe, and the
 * joystick had none — so the assist could not tell "user holds Shoot"
 * from "user holds the joystick" from "user holds nothing".
 *
 * SIGNAL (same proven pattern, extended): a control is HELD when its
 * centre pixel leaves its at-rest colour while the user is touching,
 * for 2 consecutive in-match frames. Buttons are green at rest
 * (trainer's isGreen); the joystick disc is grey-or-green at rest
 * (trainer's measureMaxDrag test). A hold is a CANDIDATE — an
 * inference, never a confirmed hardware press — fresh for 250 ms,
 * exactly like the Through/Dash candidates.
 *
 * SLOTS: 0 = joystick, 1 = Through, 2 = Shoot, 3 = Pass, 4 = Dash
 * (the trainer's slot ids; RDL requiredControlSlot's map). The mask
 * is bit 0 = joystick, bits 1-4 = slots 1-4. Slots 1 and 4 reuse the
 * trainer's existing candidates (no duplicate state); slots 2, 3 and
 * the joystick are probed here.
 *
 * GEOMETRY: no hardcoded coordinates. Slot centres resolve through
 * ControlMappingTrainer.slotCenter() (D7 ButtonMappingEngine in
 * landscape, trained arrays in portrait). The joystick READ point is
 * the ButtonMappingEngine MEASURED centre in landscape — the true disc
 * centre — while DISPATCH keeps the trainer anchor until the Q-N6-1
 * probe decides (this engine never re-anchors dispatch; it only
 * chooses where to look).
 *
 * KNOB DEFLECTION: a LIVE reading since JoystickKnobReader
 * (interceptor package) landed with the measured knob colour. The
 * old claim in this paragraph — "the finger occludes the knob, so
 * the knob's position is not pixel-readable" — is resolved WRONG for
 * this capture: MediaProjection records the RENDERED frame, so a
 * physical finger never appears in it; the game renders the knob at
 * the deflected position, and this engine's own joystick-hold
 * inference already depends on that (the centre pixel leaves
 * grey-or-green while touching only because the knob MOVED
 * off-centre). The reader segments the grey disc in the joystick
 * window and publishes angle + magnitude; the deflected rendering is
 * now MEASURED — rest centre (207,207,207), deflected centre ~241-245,
 * body/ring ~217; reader worst case 11.5 vs tolerance 14, ~85% of
 * pixels pass vs the 40% gate (measured 2026-11-24). The reader still
 * fails open to this hold inference whenever the knob cannot be
 * segmented with confidence. See JoystickKnobReader for the full answer.
 *
 * FAIL-OPEN: a failed pixel read (out of bounds / short buffer) is
 * "unknown", never "held" — the occlusion counter resets. Mask 0
 * means "no hold detected" and suppresses nothing downstream.
 * (Deliberately stricter than the trainer's D13 pattern, which treats
 * a failed probe as not-green; this engine must never hallucinate a
 * hold on a misread.)
 *
 * CALLER: ControlMappingTrainer.observe()'s IN_MATCH branch, on the
 * same capture buffer, right after recordDashHoldState. Pixels are
 * read via ControlMappingTrainer.probePixel (the trainer's own probe
 * path, so probesRead telemetry stays accurate).
 * CONSUMER: FrameAssembler copies heldSlotMask() onto
 * RuntimeFrame.userIntentMask and currentDirection() onto
 * RuntimeFrame.userIntentDirection; RuntimeDecisionLoop's
 * never-fight-the-user gate holds a request whose slot is in the
 * mask, and its direction gate holds a joystick-driven request that
 * OPPOSES the held direction.
 */
object UserIntentVision {

    /** Slot ids: 0 = joystick, 1..4 = trainer button slots. */
    const val SLOT_JOYSTICK = 0
    const val SLOT_THROUGH = 1
    const val SLOT_SHOOT = 2
    const val SLOT_PASS = 3
    const val SLOT_DASH = 4

    /** Bit for a slot id in the mask. */
    fun slotBit(slot: Int): Int = 1 shl slot

    private const val OCCLUDED_FRAMES_TO_CONFIRM = 2
    private const val CANDIDATE_FRESH_MS = 95L
    private const val LOG_MIN_INTERVAL_MS = 60_000L
    /** KNOB log throttle: 1 Hz, the CURSOR-log precedent. */
    private const val DIRECTION_LOG_MIN_INTERVAL_MS = 1_000L

    private class HoldState(val label: String) {
        var occludedFrames: Int = 0
        @Volatile var active: Boolean = false
        @Volatile var lastMs: Long = 0L
        var lastLogMs: Long = 0L
    }

    private val shootHold = HoldState("SHOOT")
    private val passHold = HoldState("PASS")
    private val joystickHold = HoldState("JOYSTICK")

    /** Latest knob deflection + when it was read (observe thread only). */
    @Volatile private var lastDirection: com.assistant.runtime.UserIntentDirection? = null
    @Volatile private var lastDirectionMs: Long = 0L
    private var lastDirectionLogMs: Long = 0L

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "UserIntentVision",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 2f
    )

    private fun isGreenRgb(rgb: IntArray): Boolean {
        val r = rgb[0]; val g = rgb[1]; val b = rgb[2]
        // Standard green button OR translucent sage-glass in-match button (B>=88, G>R+5, G>B+3)
        return (g > r + 8 && g > b + 8) ||
            (b >= 88 && abs(r - b) <= 42 && g > r + 5 && g > b + 3)
    }
    private fun isGrayRgb(rgb: IntArray) =
        abs(rgb[0] - rgb[1]) <= 18 && abs(rgb[1] - rgb[2]) <= 18 && rgb[0] in 110..240
    private fun isJoystickRgb(rgb: IntArray) = isGreenRgb(rgb) || isGrayRgb(rgb)

    private fun joystickReadCenter(w: Int, h: Int): Pair<Float, Float> =
        if (w > h) ButtonMappingEngine.resolvedJoystickCenter(
            ButtonMappingEngine.Orientation.LANDSCAPE
        ) else Pair(
            ControlMappingTrainer.joystickCenterX(),
            ControlMappingTrainer.joystickCenterY()
        )

    /** One hold update: 2 consecutive occluded frames confirm, 95 ms freshness, instant clear on hardware lift. */
    private fun updateHold(state: HoldState, occluded: Boolean, now: Long) {
        if (occluded) state.occludedFrames++ else state.occludedFrames = 0
        if (state.occludedFrames >= OCCLUDED_FRAMES_TO_CONFIRM) {
            state.active = true
            state.lastMs = now
            if (now - state.lastLogMs >= LOG_MIN_INTERVAL_MS) {
                state.lastLogMs = now
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "USER_INTENT_HOLD slot=${state.label} occludedFrames=${state.occludedFrames} (inferred: finger occludes the control while touching; NOT a confirmed hardware press)",
                        "USERINTENT"
                    )
                } catch (_: Throwable) { }
            }
        } else if (now - state.lastMs > CANDIDATE_FRESH_MS || isClearedByHardwareLift(state.lastMs, now)) {
            state.active = false
        }
    }

    private fun isClearedByHardwareLift(lastConfirmMs: Long, now: Long): Boolean {
        if (PhysicalTouchState.state(now) != PhysicalTouchState.Touch.UP) return false
        val liftMs = PhysicalTouchState.lastLiftMs()
        return liftMs > 0L && liftMs >= lastConfirmMs
    }

    private var lastProxLogMs = 0L

    private fun logProx(slot: Int, vote: Float, now: Long) {
        if (now - lastProxLogMs < ControlMappingTrainer.PROXIMITY_LOG_MIN_INTERVAL_MS) return
        lastProxLogMs = now
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "PROX slot=$slot vote=$vote confirmMs=${now - UserTouchState.lastTouchStartMs()}",
                "PROX"
            )
        } catch (_: Throwable) { }
    }

    private fun HoldState.fresh(now: Long): Boolean {
        if (!active) return false
        if (isClearedByHardwareLift(lastMs, now)) {
            active = false
            return false
        }
        return now - lastMs <= CANDIDATE_FRESH_MS
    }

    /** Per-frame pixel observation. Called only from the trainer's IN_MATCH branch. */
    fun observeFrame(b: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int) {
        if (w <= 0 || h <= 0) return
        val t0 = System.nanoTime()
        val now = System.currentTimeMillis()
        if (TouchSourceDiscriminator.isAppGestureActive(now)) return
        val touching = UserTouchState.isTouching() || PhysicalTouchState.isDown(now)
        for ((slot, state) in arrayOf(
            SLOT_SHOOT to shootHold,
            SLOT_PASS to passHold
        )) {
            val (cx, cy) = ControlMappingTrainer.slotCenter(slot)
            val rgb = ControlMappingTrainer.probePixel(b, w, h, stride, cx, cy, pixelStride)
            val occluded = rgb != null && !isGreenRgb(rgb) && touching
            updateHold(state, occluded, now)
            if (touching && state.occludedFrames < OCCLUDED_FRAMES_TO_CONFIRM) {
                val vote = ControlMappingTrainer.probeWindow(b, w, h, stride, cx, cy, pixelStride)
                if (vote >= ControlMappingTrainer.PROXIMITY_VOTE_THRESHOLD) {
                    state.occludedFrames = OCCLUDED_FRAMES_TO_CONFIRM
                    state.active = true
                    state.lastMs = now
                    logProx(slot, vote, now)
                }
            }
        }
        val (jx, jy) = joystickReadCenter(w, h)
        val jrgb = ControlMappingTrainer.probePixel(b, w, h, stride, jx, jy, pixelStride)
        val joyOccluded = jrgb != null && !isJoystickRgb(jrgb) && touching
        updateHold(joystickHold, joyOccluded, now)
        val knob = com.assistant.overlay.interceptor.JoystickKnobReader.read(
            b, w, h, stride, pixelStride, jx * w, jy * h
        )
        if (knob != null) {
            lastDirection = knob
            lastDirectionMs = now
            if (now - lastDirectionLogMs >= DIRECTION_LOG_MIN_INTERVAL_MS) {
                lastDirectionLogMs = now
                try {
                    val angleDeg = Math.toDegrees(atan2(knob.dirY.toDouble(), knob.dirX.toDouble())).toFloat()
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "KNOB dirX=${knob.dirX} dirY=${knob.dirY} angleDeg=$angleDeg mag=${knob.magnitude} conf=${knob.confidence}",
                        "KNOB"
                    )
                } catch (_: Throwable) { }
            }
        }
        antiLatency.recordWork(System.nanoTime() - t0)
    }

    /** True while a Shoot-hold candidate is active (hardware evdev authoritative when live, else pixel fallback). */
    fun shootHoldCandidateFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_SHOOT, nowMs)
        } else {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_SHOOT, nowMs) || shootHold.fresh(nowMs)
        }

    /** True while a Pass-hold candidate is active (hardware evdev authoritative when live, else pixel fallback). */
    fun passHoldCandidateFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_PASS, nowMs)
        } else {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_PASS, nowMs) || passHold.fresh(nowMs)
        }

    /** True while a joystick-hold candidate is active (hardware evdev authoritative when live, else pixel fallback). */
    fun joystickHoldCandidateFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_JOYSTICK, nowMs)
        } else {
            PhysicalTouchState.isHardwareSlotHeld(SLOT_JOYSTICK, nowMs) || joystickHold.fresh(nowMs)
        }

    /** True when the user is holding OR just tapped Pass (Slot 3) within [windowMs]. */
    fun isPassJustRequested(windowMs: Long = 160L, nowMs: Long = System.currentTimeMillis()): Boolean =
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            PhysicalTouchState.wasSlotRecentlyTapped(SLOT_PASS, windowMs, nowMs)
        } else {
            PhysicalTouchState.wasSlotRecentlyTapped(SLOT_PASS, windowMs, nowMs) || passHold.fresh(nowMs)
        }

    /** True when the user is holding OR just tapped Shoot (Slot 2) within [windowMs]. */
    fun isShootJustRequested(windowMs: Long = 160L, nowMs: Long = System.currentTimeMillis()): Boolean =
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            PhysicalTouchState.wasSlotRecentlyTapped(SLOT_SHOOT, windowMs, nowMs)
        } else {
            PhysicalTouchState.wasSlotRecentlyTapped(SLOT_SHOOT, windowMs, nowMs) || shootHold.fresh(nowMs)
        }

    /**
     * The latest joystick deflection: prefers instant hardware evdev (<2 ms)
     * when live, falling back to pixel-read [JoystickKnobReader] within 95 ms
     * (cleared immediately on verified hardware lift or when hardware confirms
     * no finger is on the joystick zone).
     */
    fun currentDirection(nowMs: Long = System.currentTimeMillis()): com.assistant.runtime.UserIntentDirection? {
        PhysicalTouchState.hardwareJoystickDirection(nowMs)?.let { return it }
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs) &&
            !PhysicalTouchState.isHardwareSlotHeld(SLOT_JOYSTICK, nowMs)
        ) {
            return null
        }
        val d = lastDirection
        if (d == null || isClearedByHardwareLift(lastDirectionMs, nowMs)) return null
        return if (nowMs - lastDirectionMs <= CANDIDATE_FRESH_MS) d else null
    }

    /**
     * Bitmask of currently-held slots: bit 0 = joystick, bits 1-4 = buttons 1-4.
     * Uses authoritative hardware evdev slots when live (eliminating false pixel
     * holds from moving kits behind translucent buttons), with pixel fallback otherwise.
     */
    fun heldSlotMask(nowMs: Long = System.currentTimeMillis()): Int {
        if (PhysicalTouchState.hasAuthoritativeHardwareSlots(nowMs)) {
            return PhysicalTouchState.hardwareHeldSlotMask(nowMs)
        }
        var mask = PhysicalTouchState.hardwareHeldSlotMask(nowMs)
        if (joystickHold.fresh(nowMs)) mask = mask or slotBit(SLOT_JOYSTICK)
        if (ControlMappingTrainer.throughPressCandidateFresh(nowMs)) mask = mask or slotBit(SLOT_THROUGH)
        if (shootHold.fresh(nowMs)) mask = mask or slotBit(SLOT_SHOOT)
        if (passHold.fresh(nowMs)) mask = mask or slotBit(SLOT_PASS)
        if (ControlMappingTrainer.dashHoldCandidateFresh(nowMs)) mask = mask or slotBit(SLOT_DASH)
        return mask
    }

    fun reset() {
        shootHold.occludedFrames = 0; shootHold.active = false; shootHold.lastMs = 0L
        passHold.occludedFrames = 0; passHold.active = false; passHold.lastMs = 0L
        joystickHold.occludedFrames = 0; joystickHold.active = false; joystickHold.lastMs = 0L
        lastDirection = null
        lastDirectionMs = 0L
        lastDirectionLogMs = 0L
        lastProxLogMs = 0L
    }
}
