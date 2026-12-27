package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass




import com.assistant.runtime.RuntimeFrame






import java.nio.ByteBuffer











import java.util.concurrent.atomic.AtomicLong

import kotlin.math.*

import kotlin.math.abs



import kotlin.math.hypot






















object ControlMappingTrainer {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ControlMappingTrainer",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 2.5f
    )

    enum class UiMode { UNKNOWN, SETTINGS, IN_MATCH }

    data class SlotDef(
        val id: Int,
        val nx: Float, val ny: Float,
        val attackLabel: String, val defendLabel: String,
        val dirAttack: Boolean, val dirDefend: Boolean
    )

    val SLOTS = listOf(
        SlotDef(1, 0.785f, 0.540f, "Through", "Match-up", true, true),
        SlotDef(2, 0.892f, 0.504f, "Shoot (Clear)", "Tackle", true, false),
        SlotDef(3, 0.760f, 0.740f, "Pass", "Switch", true, true),
        SlotDef(4, 0.879f, 0.704f, "Dash", "Dash & Pressure", false, true)
    )
    private const val JOY_NX = 0.182f
    private const val JOY_NY = 0.648f
    private const val TAB_NX = 0.500f
    private const val TAB_NY = 0.131f
    private const val BACK_NX = 0.157f
    private const val BACK_NY = 0.819f

    @Volatile var uiMode: UiMode = UiMode.UNKNOWN; private set
    val matchActive: Boolean get() = uiMode == UiMode.IN_MATCH

    private val slotX = FloatArray(5)
    private val slotY = FloatArray(5)
    private val slotHits = IntArray(5)
    init { for (s in SLOTS) { slotX[s.id] = s.nx; slotY[s.id] = s.ny } }

    // D7 (batch 6a): slot centres resolve through ButtonMappingEngine
    // when the live capture is LANDSCAPE (w > h) — the SLOTS constants
    // above are stale vs the measured layout (slots 3/4 probe OUTSIDE
    // their measured discs, so Pass/Dash could never train; slots 1/2
    // probe inside but off-centre). In PORTRAIT the rotation (CW vs
    // CCW) is not recorded anywhere, so the engine cannot pick a
    // mapping — the trained slotX/slotY arrays stay the fallback there.
    // The JOYSTICK is NOT resolved here: its y is the probe-gated
    // resolved centre — MEASURED in landscape since the RC1 fix
    // 2026-11-24 (an explicit ANCHOR verdict still restores the
    // anchor) — see d7JoystickCenter() below.
    private fun d7SlotButton(id: Int): ButtonMappingEngine.Button? = when (id) {
        1 -> ButtonMappingEngine.Button.MATCHUP_THROUGH
        2 -> ButtonMappingEngine.Button.TACKLE_SHOOT
        3 -> ButtonMappingEngine.Button.SWITCH_PASS
        4 -> ButtonMappingEngine.Button.DASH
        else -> null
    }

    private fun d7SlotCenter(id: Int, w: Int, h: Int): Pair<Float, Float> {
        val button = if (w > h) d7SlotButton(id) else null
        return if (button != null) ButtonMappingEngine.center(button, ButtonMappingEngine.Orientation.LANDSCAPE)
        else Pair(slotX[id], slotY[id])
    }

    // D7 joystick origin: the probe-gated centre. LANDSCAPE returns the
    // ButtonMappingEngine resolved centre (the MEASURED centre since
    // the RC1 fix 2026-11-24 — the anchor was proven 52 source px
    // above centre; an explicit ANCHOR probe verdict still restores
    // it); anything else returns the legacy anchor (JOY_NX/Y)
    // unchanged — portrait rotation is unknown, so the measured
    // centre cannot be trusted there.
    private fun d7JoystickCenter(w: Int, h: Int): Pair<Float, Float> {
        if (w > h) return ButtonMappingEngine.resolvedJoystickCenter(ButtonMappingEngine.Orientation.LANDSCAPE)
        return Pair(JOY_NX, JOY_NY)
    }

    private val observed = AtomicLong(0)
    private val settingsFrames = AtomicLong(0)
    private val matchFrames = AtomicLong(0)
    private val probesRead = AtomicLong(0)
    @Volatile private var lastMove = "none"

    // L11 (batch 1): maxDrag trainer probe mode (D9 delegated — the VALUE
    // can only be measured on Ed's device, so it is recorded as
    // measured-later: DispatchBounds.maxDragPx stays null until a probe
    // completes on-device; no number is invented here). The probe is
    // auto-armed: while armed it measures the joystick-base radius once
    // per second in-match (8 directions from the joystick centre, last
    // joystick-coloured pixel per direction; the minimum across
    // directions is the conservative radius), then disarms on the first
    // good measurement. After 10 failed attempts it gives up for the
    // session and the value stays unmeasured. Read-only pixel probing:
    // decision-neutral, no dispatch. setMaxDragProbeActive(false)
    // disables it (a future ModMenu toggle can call the same setter).
    @Volatile var maxDragProbeActive: Boolean = true; private set
    @Volatile private var measuredMaxDragPx: Float? = null
    private val maxDragProbeSamples = AtomicLong(0)
    private var maxDragProbeAttempts = 0
    private var lastMaxDragMeasureMs: Long = 0L
    // Option A (probe fix): out-of-band rejections this session. A
    // rejected lock never disarms the probe (see measureMaxDrag);
    // after MAXDRAG_MAX_REJECTED_LOCKS the probe gives up for the
    // session so a persistently bad frame cannot spin it forever.
    // Cleared by reset() alongside maxDragProbeAttempts.
    private var maxDragRejectedLocks = 0

    fun setMaxDragProbeActive(active: Boolean) {
        maxDragProbeActive = active
    }

    /** The measured joystick drag radius in px, or null when unmeasured. */
    fun measuredMaxDragPx(): Float? = measuredMaxDragPx

    // Plausibility band for a locked drag radius: covers Narrow (~18-24px),
    // Medium (~26-36px), and Wide (~38-58px) joystick ranges at 640x288.
    private const val MAXDRAG_MIN_PX = 12f
    private const val MAXDRAG_MAX_PX = 64f
    // Out-of-band rejections before the probe gives up for the session.
    private const val MAXDRAG_MAX_REJECTED_LOCKS = 5

    private fun measureMaxDrag(b: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int) {
        // D7: probe from the resolved joystick centre — the MEASURED
        // centre in landscape since the RC1 fix 2026-11-24. The
        // min-of-valid-directions selection is what made the old
        // anchor-origin probe survive the 21px top-edge offset: the
        // upward rays from the edge return radius 0 and are dropped
        // (radius > 0f filter), so the min comes from the in-disc rays.
        val (joyX, joyY) = d7JoystickCenter(w, h)
        val cx = joyX * w
        val cy = joyY * h
        // OPTION A REST GATE: measure only when the knob is known at
        // rest. Two signals, both read from THIS frame before any ray
        // walks: no finger down (isTouching false — includes the 2.5 s
        // retention, so a just-lifted finger still closes the gate)
        // AND the knob reader sees no deflection (null = magnitude
        // < 0.15, i.e. < ~3.5 px at the 23.04 px fallback scale).
        // The read is on the live pixels, so it catches a deflection
        // from any source — the user's finger, our own dispatched
        // gesture, or a drifting knob. While the probe is armed
        // DispatchBounds.maxDragPx is null (both re-arm paths clear
        // it), so the reader always uses the fallback scale here and
        // null really means "at rest". A non-rest frame returns
        // silently: no throttle consumed, no attempt counted, no log —
        // the probe simply waits for a rest frame.
        if (UserTouchState.isTouching()) return
        val knob = com.assistant.overlay.interceptor.JoystickKnobReader.read(
            b, w, h, stride, pixelStride, cx, cy
        )
        if (knob != null) return
        val now = System.currentTimeMillis()
        if (now - lastMaxDragMeasureMs < 1000L) return
        lastMaxDragMeasureMs = now
        val radii = FloatArray(8)
        var valid = 0
        for (d in 0 until 8) {
            val angle = d * Math.PI / 4.0
            val dx = kotlin.math.cos(angle).toFloat()
            val dy = kotlin.math.sin(angle).toFloat()
            var radius = 0f
            var step = 4f
            while (step <= 260f) {
                val nx = (cx + dx * step) / w
                val ny = (cy + dy * step) / h
                if (nx !in 0f..1f || ny !in 0f..1f) break
                if (!probe(b, w, h, stride, nx, ny, pixelStride)) break
                if (!(isGray() || isGreen())) break
                radius = step
                step += 4f
            }
            if (radius > 0f) radii[valid++] = radius
        }
        val measured = MaxDragProbe.selectRadius(radii.copyOf(valid))
        if (measured != null) {
            // OPTION A PLAUSIBILITY BAND: accept only 12-40 px. A 4 px
            // highlight/socket stop or a 64-80 px grass run is a fluke,
            // never a lock: do NOT write it, do NOT disarm — stay armed
            // and retry. After 3 rejected locks the probe gives up for
            // the session (a persistently bad frame must not spin the
            // probe forever). The 10-attempt give-up below is unchanged
            // and still applies to null (no-measurement) attempts.
            if (measured in MAXDRAG_MIN_PX..MAXDRAG_MAX_PX) {
                measuredMaxDragPx = measured
                com.assistant.execution.DispatchBounds.setMaxDrag(measured)
                maxDragProbeSamples.incrementAndGet()
                maxDragProbeActive = false
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "MAXDRAG_PROBE measured=${measured.toInt()}px directions=$valid samples=${maxDragProbeSamples.get()} radii=${radii.copyOf(valid).joinToString(",") { it.toInt().toString() }} origin=(${cx.toInt()},${cy.toInt()}) frame=${w}x$h touching=false knobAtRest=true — probe disarmed, value in DispatchBounds.maxDragPx",
                        "TRAINER"
                    )
                } catch (_: Throwable) { }
            } else {
                maxDragRejectedLocks++
                if (maxDragRejectedLocks >= MAXDRAG_MAX_REJECTED_LOCKS) {
                    maxDragProbeActive = false
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log(
                            "MAXDRAG_PROBE giving up after $maxDragRejectedLocks out-of-band measurements (last measured=${measured.toInt()}px directions=$valid radii=${radii.copyOf(valid).joinToString(",") { it.toInt().toString() }} origin=(${cx.toInt()},${cy.toInt()}) frame=${w}x$h touching=false knobAtRest=true) — value stays unmeasured",
                            "TRAINER"
                        )
                    } catch (_: Throwable) { }
                } else {
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log(
                            "MAXDRAG_PROBE rejected out-of-band measured=${measured.toInt()}px directions=$valid rejected=$maxDragRejectedLocks/$MAXDRAG_MAX_REJECTED_LOCKS radii=${radii.copyOf(valid).joinToString(",") { it.toInt().toString() }} origin=(${cx.toInt()},${cy.toInt()}) frame=${w}x$h touching=false knobAtRest=true — value not locked, probe stays armed",
                            "TRAINER"
                        )
                    } catch (_: Throwable) { }
                }
            }
        } else {
            maxDragProbeAttempts++
            if (maxDragProbeAttempts >= 10) {
                maxDragProbeActive = false
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "MAXDRAG_PROBE giving up after 10 attempts — joystick edge not found, value stays unmeasured (last radii=${radii.copyOf(valid).joinToString(",") { it.toInt().toString() }} origin=(${cx.toInt()},${cy.toInt()}) frame=${w}x$h touching=false knobAtRest=true)",
                        "TRAINER"
                    )
                } catch (_: Throwable) { }
            }
        }
    }

    private val emaMs = FloatArray(8)
    private val emaN = IntArray(8)
    // 20-FPS baselines matching ActionClass ordinals (0=PASS,1=SHOT,2=CROSS,3=DEFEND,4=EVADE,5=KEEPER,6=MOVE,7=NONE).
    // Previously hardcoded to 30f, which saturated emaMs/baseMs at 1.25f after 4 real 20-FPS dispatches.
    private val baseMs = floatArrayOf(64f, 68f, 70f, 68f, 74f, 130f, 64f, 64f)

    // D13: through-press STATE recording. The app cannot see a hardware
    // press (no touch coordinates reach it), so the observable signal
    // is the slot-1 centre pixel leaving its at-rest green while the
    // user is touching: the finger occludes the Through button (or the
    // game highlights it while held). Two consecutive occluded
    // in-match frames = a press CANDIDATE — an inference, logged as
    // such, never a confirmed press. Read by FrameAssembler
    // (frame.throughPressed) and the sanitizer gateway.
    @Volatile private var lastThroughPressMs = 0L
    @Volatile private var throughPressCandidateActive = false
    private var slot1OccludedFrames = 0
    private var lastThroughCandidateLogMs = 0L

    /** Wall time of the last through-press candidate (hardware evdev or pixel), or 0 when none. */
    fun lastThroughPressMs(): Long = maxOf(lastThroughPressMs, PhysicalTouchState.lastSlotTapMs(1))

    /** True while a press candidate is fresh (hardware evdev slot 1 or within 120 ms pixel tail). */
    fun throughPressCandidateFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        PhysicalTouchState.wasSlotRecentlyTapped(1, 140L, nowMs) ||
            (throughPressCandidateActive && nowMs - lastThroughPressMs <= 120L)

    private fun recordThroughPressState(
        b: java.nio.ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int
    ) {
        val now = System.currentTimeMillis()
        // D7: probe the resolved slot-1 centre (measured Through).
        val (c1x, c1y) = d7SlotCenter(1, w, h)
        val slot1Green = probe(b, w, h, stride, c1x, c1y, pixelStride) && isGreen()
        val touching = UserTouchState.isTouching() || PhysicalTouchState.isDown(now)
        if (!slot1Green && touching) slot1OccludedFrames++ else slot1OccludedFrames = 0
        if (touching && slot1OccludedFrames < 2) {
            val vote = probeWindow(b, w, h, stride, c1x, c1y, pixelStride)
            if (vote >= PROXIMITY_VOTE_THRESHOLD) {
                slot1OccludedFrames = 2
                logProx(1, vote)
            }
        }
        if (slot1OccludedFrames >= 2) {
            throughPressCandidateActive = true
            lastThroughPressMs = now
            if (now - lastThroughCandidateLogMs >= 60_000L) {
                lastThroughCandidateLogMs = now
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "THROUGH_PRESS_CANDIDATE slot=1 occludedFrames=$slot1OccludedFrames (inferred: finger occludes the Through button while touching; NOT a confirmed hardware press)",
                        "TRAINER"
                    )
                } catch (_: Throwable) { }
            }
        } else if (now - lastThroughPressMs > 120L || PhysicalTouchState.state(now) == PhysicalTouchState.Touch.UP) {
            throughPressCandidateActive = false
        }
    }
    @Volatile private var lastDashHoldMs = 0L
    @Volatile private var dashHoldCandidateActive = false
    private var slot4OccludedFrames = 0
    private var lastDashHoldCandidateLogMs = 0L

    /** True while a dash-hold candidate is active (hardware evdev slot 4 or within 120 ms pixel tail). */
    fun dashHoldCandidateFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        PhysicalTouchState.isHardwareSlotHeld(4, nowMs) ||
            (dashHoldCandidateActive && nowMs - lastDashHoldMs <= 120L)

    private fun recordDashHoldState(
        b: java.nio.ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int
    ) {
        val now = System.currentTimeMillis()
        // D7: probe the resolved slot-4 centre (measured Dash).
        val (c4x, c4y) = d7SlotCenter(4, w, h)
        val slot4Green = probe(b, w, h, stride, c4x, c4y, pixelStride) && isGreen()
        if (!slot4Green && UserTouchState.isTouching()) slot4OccludedFrames++ else slot4OccludedFrames = 0
        // ProximityHold (button half): same fast-confirm as slot 1.
        if (UserTouchState.isTouching() && slot4OccludedFrames < 2) {
            val vote = probeWindow(b, w, h, stride, c4x, c4y, pixelStride)
            if (vote >= PROXIMITY_VOTE_THRESHOLD) {
                slot4OccludedFrames = 2
                logProx(4, vote)
            }
        }
        if (slot4OccludedFrames >= 2) {
            dashHoldCandidateActive = true
            lastDashHoldMs = now
            if (now - lastDashHoldCandidateLogMs >= 60_000L) {
                lastDashHoldCandidateLogMs = now
                try {
                    com.assistant.diagnostic.RuntimeLogger.log(
                        "DASH_HOLD_CANDIDATE slot=4 occludedFrames=$slot4OccludedFrames (inferred: finger occludes the Dash button while touching; NOT a confirmed hardware press)",
                        "TRAINER"
                    )
                } catch (_: Throwable) { }
            }
        } else if (now - lastDashHoldMs > 250L) {
            dashHoldCandidateActive = false
        }
    }

    @Volatile private var pendingClass = -1
    @Volatile private var pendingMs = 0L
    @Volatile private var pendingAt = 0L
    @Volatile private var baseSpeed = 0f

    fun trainedSlots(): Int = SLOTS.count { slotHits[it.id] >= 3 }

    fun isSlotTrained(id: Int): Boolean = id in 1..4 && slotHits[id] >= 3

    // NEXT-FIX (2026-11-29): ONE-TIME training (item 2). slotHits
    // lived only in memory (a process singleton, zero persistence) —
    // any service / process restart wiped it, so Ed would have
    // re-trained every session. Trained hits + positions now persist
    // in SharedPreferences (EngineCreditStore / OverrideStore pattern:
    // nullable prefs, fail-safe in-memory-only when never
    // initialized). Learned training survives restarts AND reset() —
    // like engine credit, it is a learned device fact, not session
    // state. Landscape centres always resolve from
    // ButtonMappingEngine; the persisted positions are the portrait
    // fallback. Call initialize() once from App.onCreate.
    private const val TRAINING_PREFS = "splendor_slot_training"
    @Volatile private var trainingPrefs: android.content.SharedPreferences? = null
    private val lastTrainingPersistMs = LongArray(5)
    private val trainingPersisted = BooleanArray(5)

    @JvmStatic fun initialize(context: android.content.Context) {
        try {
            trainingPrefs = context.applicationContext.getSharedPreferences(TRAINING_PREFS, android.content.Context.MODE_PRIVATE)
            loadTrainingFromPrefs()
        } catch (_: Throwable) { }
    }

    private fun loadTrainingFromPrefs() {
        val p = trainingPrefs ?: return
        try {
            for (s in SLOTS) {
                val hits = p.getInt("hits:" + s.id, 0)
                if (hits > 0) {
                    slotHits[s.id] = hits.coerceAtMost(1_000)
                    val px = p.getFloat("posX:" + s.id, Float.NaN)
                    val py = p.getFloat("posY:" + s.id, Float.NaN)
                    if (px.isFinite() && py.isFinite()) { slotX[s.id] = px; slotY[s.id] = py }
                    if (slotHits[s.id] >= 3) trainingPersisted[s.id] = true
                }
            }
            val editor = p.edit()
            var purgedAny = false
            for (btn in ButtonMappingEngine.Button.values()) {
                val dx = p.getFloat("dynX:" + btn.name, Float.NaN)
                val dy = p.getFloat("dynY:" + btn.name, Float.NaN)
                val dr = p.getFloat("dynR:" + btn.name, 0f)
                val dh = p.getFloat("dynHalo:" + btn.name, 0f)
                if (dx.isFinite() && dy.isFinite()) {
                    val valid = if (btn == ButtonMappingEngine.Button.JOYSTICK) {
                        dx in 0.06f..0.44f && dy in 0.46f..0.95f
                    } else {
                        dx in 0.50f..0.98f && dy in 0.30f..0.97f
                    }
                    if (!valid) {
                        editor.remove("dynX:" + btn.name)
                            .remove("dynY:" + btn.name)
                            .remove("dynR:" + btn.name)
                            .remove("dynHalo:" + btn.name)
                        purgedAny = true
                    } else if (btn == ButtonMappingEngine.Button.JOYSTICK) {
                        ButtonMappingEngine.updateDynamicJoystick(dx, dy, dr, dh, 0.75f)
                    } else {
                        ButtonMappingEngine.updateDynamicButton(btn, dx, dy, dr, 0.75f)
                    }
                }
            }
            if (purgedAny) editor.apply()
        } catch (_: Throwable) { }
    }

    private fun persistDynamicControl(
        button: ButtonMappingEngine.Button,
        nx: Float,
        ny: Float,
        radiusNorm: Float,
        outerHaloNorm: Float = 0f
    ) {
        val p = trainingPrefs ?: return
        try {
            p.edit()
                .putFloat("dynX:" + button.name, nx)
                .putFloat("dynY:" + button.name, ny)
                .putFloat("dynR:" + button.name, radiusNorm)
                .putFloat("dynHalo:" + button.name, outerHaloNorm)
                .apply()
        } catch (_: Throwable) { }
    }

    private fun persistTrainingSlot(id: Int) {
        val p = trainingPrefs ?: return
        if (slotHits[id] >= 3 && trainingPersisted[id]) return
        val now = System.currentTimeMillis()
        if (slotHits[id] < 3 && now - lastTrainingPersistMs[id] < 1_000L) return
        lastTrainingPersistMs[id] = now
        try {
            p.edit().putInt("hits:" + id, slotHits[id])
                .putFloat("posX:" + id, slotX[id]).putFloat("posY:" + id, slotY[id]).apply()
            if (slotHits[id] >= 3) trainingPersisted[id] = true
        } catch (_: Throwable) { }
    }

    // NEXT-FIX (2026-11-29): button-config page + done signal
    // (items 7-8, Ed's requirements). His flow is Settings → Play
    // Settings → button configuration, Attacking tab then Defending
    // tab. Page signature: the settings markers (tabGray + backBlue)
    // AND all four slot discs green at once — a generic settings
    // page never shows four green button discs at the slot centres.
    // UNVERIFIED (stated, not hidden): the trainer cannot
    // pixel-distinguish the Attacking tab from the Defending tab —
    // both tabs show the same four discs at the same centres and
    // only the labels differ, and no OCR is wired into this
    // per-frame probe (ML Kit OCR exists in OverlayService but is not
    // plumbed here). The signal therefore means "all four buttons
    // seen on the button-config page", which is the truthful
    // authority for leaving: the positions are identical across
    // tabs, so training on either tab trains the slot. Ed's
    // attacking-then-defending flow still verifies both label sets.
    // TRAINING-PAGE log lines carry the raw probes so the next
    // session can verify the page was recognised.
    private val configPageHits = IntArray(5)
    private var configPageSessions = 0
    private var configPageActive = false
    @Volatile private var trainingDonePending = false
    @Volatile private var trainingSignalled = false
    @Volatile private var lastTrainingPageLogMs = 0L

    // #153 (Train button, Ed 2026-11-30): which button-config tab is on
    // screen. The four slot discs sit in the SAME positions on both tabs
    // (that is why the per-frame probe cannot tell them apart), but the
    // tab pills do not: the active pill is light gray (lum ~175) and the
    // inactive pill is dark gray (lum ~110) on the 1600x720 reference
    // screenshots (~/workspace/defence-training-screens/). The gap is
    // ~65, so a 30-point gap is decisive with 2x margin. Both pills
    // must also read grayish and inside [70, 230] — a Mod Menu panel
    // dragged over a pill reads dark background (~10-20) and must yield
    // UNKNOWN, never a wrong tab. The tab is re-detected on every
    // SETTINGS frame; the Train button reads the last detection.
    enum class ConfigTab { UNKNOWN, ATTACKING, DEFENDING }

    private const val TAB_ATTACK_NX = 0.372f
    private const val TAB_ATTACK_NY = 0.139f
    private const val TAB_DEFEND_NX = 0.647f
    private const val TAB_DEFEND_NY = 0.139f
    // #155: gap 30 -> 15. The reference stills measure ~65, but Ed's
    // LIVE screen reads 32 then 18 across two frames 66 ms apart
    // (v337 stroke 02:53:57.698/.764: attackLum 181/172, defendLum
    // 149/154) — the live inactive pill reads far brighter than the
    // stills, so a 30-point gap sits inside the noise and one frame
    // flips the tab to UNKNOWN while it is visibly on screen. 15
    // clears both live readings (32 and 18); the vote below is what
    // stops a single noisy frame from deciding anything.
    private const val TAB_BRIGHTNESS_GAP = 15
    // #155: stabilise the tab over frames. A single frame's reading
    // flickers (see above); the STABLE tab is the majority of the
    // last TAB_VOTE_WINDOW per-frame readings (>= TAB_VOTE_MAJORITY).
    // A real tab switch flips after 3 frames of the new tab; covered
    // pills flip to UNKNOWN after 3 UNKNOWN frames; a split vote
    // keeps the previous stable tab (hysteresis — never flip on a
    // tie). First confirmation needs 3 frames (~200 ms at the
    // observed ~15 Hz SETTINGS rate).
    private const val TAB_VOTE_WINDOW = 5
    private const val TAB_VOTE_MAJORITY = 3
    private const val TAB_PILL_LUM_MIN = 70
    private const val TAB_PILL_LUM_MAX = 230
    private const val TAB_STALE_MS = 2000L
    private const val MANUAL_TRAIN_TIMEOUT_MS = 10_000L

    @Volatile var currentConfigTab: ConfigTab = ConfigTab.UNKNOWN; private set
    @Volatile private var lastTabProbeMs = 0L
    @Volatile private var lastObserveMs = 0L
    @Volatile private var lastAttackLum = -1
    @Volatile private var lastDefendLum = -1
    private var lastTabLogged = ConfigTab.UNKNOWN
    // #155: rolling window of the last per-frame tab readings (see
    // detectConfigTab). Only the stable majority reaches
    // currentConfigTab; a single flicker frame never flips it.
    private val tabVotes = ArrayDeque<ConfigTab>()

    // #153: manual training session (Mod Menu Train button). The button
    // ARMS the session for the tab on screen; the per-frame SETTINGS
    // probe does the work over the next frames (same green-disc hit
    // signal as the automatic path — a pressed/occluded button is not
    // green, so it cannot count a hit; that IS the no-touch gate, and a
    // separate isTouching() refusal at tap time would make the button
    // unusable because the tap itself is a touch). Completion raises a
    // take-once event naming the tab (consumed by OverlayService, which
    // shows the tab-naming Toast). The automatic done event is
    // suppressed while a manual session is active so Ed never gets two
    // Toasts for one training.
    enum class ManualTrainRequest { OK, NOT_ON_CONFIG_PAGE, TAB_UNKNOWN, TAB_STALE, ALREADY_TRAINED }

    data class ManualTrainResult(val tab: ConfigTab, val trained: Int, val missing: List<Int>, val cancelled: Boolean)

    @Volatile private var manualTrainTab: ConfigTab = ConfigTab.UNKNOWN
    @Volatile private var manualTrainStartedMs = 0L
    private val manualTrainHits = IntArray(5)
    @Volatile private var manualTrainDone: ManualTrainResult? = null

    /** The Train button's entry point: arm a manual session for the tab on screen, or refuse visibly. */
    fun requestManualTrain(): ManualTrainRequest {
        // #159: every refusal is decision-logged (was: only OK logged).
        val decision = requestManualTrainInner()
        logTrainDecision(source = "button", result = decision, overrideTab = null)
        return decision
    }

    private fun requestManualTrainInner(): ManualTrainRequest {
        if (uiMode != UiMode.SETTINGS) return ManualTrainRequest.NOT_ON_CONFIG_PAGE
        val tab = currentConfigTab
        if (tab == ConfigTab.UNKNOWN) return ManualTrainRequest.TAB_UNKNOWN
        if (System.currentTimeMillis() - lastTabProbeMs > TAB_STALE_MS) return ManualTrainRequest.TAB_STALE
        if (trainedSlots() >= 4) return ManualTrainRequest.ALREADY_TRAINED
        manualTrainTab = tab
        manualTrainStartedMs = System.currentTimeMillis()
        for (s in SLOTS) manualTrainHits[s.id] = 0
        return ManualTrainRequest.OK
    }

    // #159 (manual override): "I'm on Attacking / Defending" buttons.
    // The user asserts the page, so the uiMode gate and the tab vote are
    // bypassed — but NOTHING else is: the session still needs green-disc
    // hits on live frames, still times out after MANUAL_TRAIN_TIMEOUT_MS,
    // and still blocks dispatch via the G5 injection lock while armed.
    @Volatile private var manualTrainOverride = false
    fun isManualTrainArmed(): Boolean = manualTrainTab != ConfigTab.UNKNOWN

    fun requestManualTrainOverride(tab: ConfigTab): ManualTrainRequest {
        if (tab == ConfigTab.UNKNOWN) return ManualTrainRequest.TAB_UNKNOWN
        if (trainedSlots() >= 4) {
            logTrainDecision(source = "override", result = ManualTrainRequest.ALREADY_TRAINED, overrideTab = tab)
            return ManualTrainRequest.ALREADY_TRAINED
        }
        manualTrainTab = tab
        manualTrainOverride = true
        manualTrainStartedMs = System.currentTimeMillis()
        for (s in SLOTS) manualTrainHits[s.id] = 0
        logTrainDecision(source = "override", result = ManualTrainRequest.OK, overrideTab = tab)
        return ManualTrainRequest.OK
    }

    // #159: one decision line per Train tap (button AND override), on
    // EVERY outcome including refusals. Fields are all read from existing
    // state — no new infrastructure. Foreground package: no
    // package-string getter was verified, so the log carries
    // VisionTrust.isGameForeground() (boolean) plus uiMode; the package
    // name itself is a next-piece item, not invented here. Self-mask
    // rects are already logged per frame under the SELFMASK tag and
    // correlate via this line's wall timestamp. No downscaled
    // failure-capture path was verified, so none is added — next piece.
    private fun logTrainDecision(source: String, result: ManualTrainRequest, overrideTab: ConfigTab?) {
        val now = System.currentTimeMillis()
        val gameFg = try { com.assistant.VisionTrust.isGameForeground() } catch (_: Throwable) { false }
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "TRAINING-DECISION source=$source result=$result overrideTab=${overrideTab?.name ?: "-"} " +
                "uiMode=$uiMode tab=$currentConfigTab frameAgeMs=${now - lastObserveMs} " +
                "observed=${observed.get()} settingsFrames=${settingsFrames.get()} matchFrames=${matchFrames.get()} " +
                "tabProbeAgeMs=${if (lastTabProbeMs == 0L) -1 else now - lastTabProbeMs} " +
                "votes=${tabVotes.toList()} attackLum=$lastAttackLum defendLum=$lastDefendLum " +
                "gameForeground=$gameFg trainedSlots=${trainedSlots()}",
                "TRAINER"
            )
        } catch (_: Throwable) { }
    }

    /** Take-once manual-training completion (tab + count + missing). Consumed by OverlayService. */
    fun takeManualTrainDoneEvent(): ManualTrainResult? {
        val r = manualTrainDone
        manualTrainDone = null
        return r
    }

    private fun finishManualTrain(cancelled: Boolean) {
        val tab = manualTrainTab
        manualTrainTab = ConfigTab.UNKNOWN
        manualTrainOverride = false
        val missing = SLOTS.filter { slotHits[it.id] < 3 }.map { it.id }
        val trained = 4 - missing.size
        if (!cancelled) trainingSignalled = true
        manualTrainDone = ManualTrainResult(tab, trained, missing, cancelled)
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "TRAINING-DONE tab=$tab manual=true trained=$trained/4 missing=${missing.joinToString(",")} cancelled=$cancelled hits=${SLOTS.joinToString(",") { "${it.id}:${manualTrainHits[it.id]}" }}",
                "TRAINER"
            )
        } catch (_: Throwable) { }
    }

    /** Take-once event: true once when training completes on the button-config page. Consumed by OverlayService. */
    fun takeTrainingDoneEvent(): Boolean {
        if (!trainingDonePending) return false
        trainingDonePending = false
        return true
    }

    /** True once all four slots are trained (any path) and the done signal has fired. */
    fun isTrainingDone(): Boolean = trainingSignalled

    fun slotCenter(id: Int): Pair<Float, Float> {
        // D7: resolve through the engine on the live capture dims;
        // portrait falls back to the trained arrays (see d7SlotCenter).
        val w = try { com.assistant.vision.CameraProfile.captureWidth } catch (_: Throwable) { 0 }
        val h = try { com.assistant.vision.CameraProfile.captureHeight } catch (_: Throwable) { 0 }
        return d7SlotCenter(id, w, h)
    }

    // SPLENDOR_CONTROL_MAP_V1 - the joystick origin was hard-coded at
    // (250,550) in RuntimeDecisionLoop.chooseRequest and as the GK default. The
    // trainer already probes the real joystick at (JOY_NX,JOY_NY); expose it so
    // dispatch uses the measured point.
    // D7 (6a): probe-gated — the MEASURED centre in landscape since
    // the RC1 fix 2026-11-24 (ButtonMappingEngine.resolvedJoystickCenter);
    // an explicit ANCHOR probe verdict still restores the anchor.
    // Portrait returns the legacy anchor (rotation unknown).
    fun joystickCenterX(): Float {
        val w = try { com.assistant.vision.CameraProfile.captureWidth } catch (_: Throwable) { 0 }
        val h = try { com.assistant.vision.CameraProfile.captureHeight } catch (_: Throwable) { 0 }
        return d7JoystickCenter(w, h).first
    }
    fun joystickCenterY(): Float {
        val w = try { com.assistant.vision.CameraProfile.captureWidth } catch (_: Throwable) { 0 }
        val h = try { com.assistant.vision.CameraProfile.captureHeight } catch (_: Throwable) { 0 }
        return d7JoystickCenter(w, h).second
    }

    // B2 (item 16): labelFor() is DELETED — zero callers anywhere in
    // the tree (grep-proven). Old through-pass label lookup with no live
    // reader; the SLOTS attack/defend labels stay as the in-file source
    // of truth for observe()/slot training.

    // B2 (item 16): resolveMove() is DELETED — zero callers anywhere in
    // the tree (grep-proven). Dead path from the old through-pass design
    // (flick/hold label mapping: POWER_SHOT / LOFTED_PASS /
    // LOFTED_THROUGH / PRESSURE_DASH_HOLD / MATCH_UP_HOLD); it was the
    // sole producer of those strings and nothing consumed them. Its 5
    // params die with it. The live through path is the slot-1 press
    // candidate + ThroughPassSanitizerGateway.

    private fun px(b: ByteBuffer, idx: Int): Int = b.get(idx).toInt() and 0xFF

    private val probeBuffer = IntArray(3)
    private fun probe(b: ByteBuffer, w: Int, h: Int, stride: Int, nx: Float, ny: Float, pixelStride: Int): Boolean {
        val x = (nx * w).toInt(); val y = (ny * h).toInt()
        val idx = y.toLong() * stride + x.toLong() * pixelStride
        if (pixelStride < 3 || x !in 0 until w || y !in 0 until h || idx < 0 || idx + 2 >= b.limit()) return false
        val offset = idx.toInt()
        probesRead.incrementAndGet()
        probeBuffer[0] = px(b, offset); probeBuffer[1] = px(b, offset + 1); probeBuffer[2] = px(b, offset + 2)
        return true
    }

    private fun isGreen(): Boolean {
        val r = probeBuffer[0]
        val g = probeBuffer[1]
        val bl = probeBuffer[2]
        if (g > r + 8 && g > bl + 8) return true
        return g >= 118 && g > r + 5 && g > bl + 3 && bl >= 88 && kotlin.math.abs(r - bl) <= 42
    }
    private fun isGray() = kotlin.math.abs(probeBuffer[0] - probeBuffer[1]) <= 18 && kotlin.math.abs(probeBuffer[1] - probeBuffer[2]) <= 18 && probeBuffer[0] in 110..240
    private fun isBlue() = probeBuffer[2] > probeBuffer[0] + 50 && probeBuffer[2] > 140

    private val PATCH_DX = floatArrayOf(0f, 0.015f, -0.015f, 0f, 0f)
    private val PATCH_DY = floatArrayOf(0f, 0f, 0f, 0.015f, -0.015f)
    private val patchRgbA = IntArray(3)
    private val patchRgbB = IntArray(3)

    private fun probePatchRgb(b: ByteBuffer, w: Int, h: Int, stride: Int, nx: Float, ny: Float, pixelStride: Int, out: IntArray): Boolean {
        var r = 0; var g = 0; var bl = 0; var n = 0
        for (i in PATCH_DX.indices) {
            if (probe(b, w, h, stride, nx + PATCH_DX[i], ny + PATCH_DY[i], pixelStride)) {
                r += probeBuffer[0]; g += probeBuffer[1]; bl += probeBuffer[2]; n++
            }
        }
        if (n == 0) return false
        out[0] = r / n
        out[1] = g / n
        out[2] = bl / n
        return true
    }

    private fun detectConfigTab(b: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int) {
        val now = System.currentTimeMillis()
        val hasA = probePatchRgb(b, w, h, stride, TAB_ATTACK_NX, TAB_ATTACK_NY, pixelStride, patchRgbA)
        val hasD = probePatchRgb(b, w, h, stride, TAB_DEFEND_NX, TAB_DEFEND_NY, pixelStride, patchRgbB)
        val next: ConfigTab = if (!hasA || !hasD) {
            ConfigTab.UNKNOWN
        } else {
            val aLum = (patchRgbA[0] + patchRgbA[1] + patchRgbA[2]) / 3
            val dLum = (patchRgbB[0] + patchRgbB[1] + patchRgbB[2]) / 3
            lastAttackLum = aLum
            lastDefendLum = dLum
            val aGray = kotlin.math.abs(patchRgbA[0] - patchRgbA[1]) <= 20 && kotlin.math.abs(patchRgbA[1] - patchRgbA[2]) <= 20
            val dGray = kotlin.math.abs(patchRgbB[0] - patchRgbB[1]) <= 20 && kotlin.math.abs(patchRgbB[1] - patchRgbB[2]) <= 20
            when {
                !aGray || !dGray -> ConfigTab.UNKNOWN
                aLum !in TAB_PILL_LUM_MIN..TAB_PILL_LUM_MAX || dLum !in TAB_PILL_LUM_MIN..TAB_PILL_LUM_MAX -> ConfigTab.UNKNOWN
                aLum - dLum > TAB_BRIGHTNESS_GAP -> ConfigTab.ATTACKING
                dLum - aLum > TAB_BRIGHTNESS_GAP -> ConfigTab.DEFENDING
                else -> ConfigTab.UNKNOWN
            }
        }
        // #155: the per-frame reading is a VOTE, not the tab. It is
        // appended to the rolling window and the STABLE tab is the
        // majority (>= TAB_VOTE_MAJORITY of the last TAB_VOTE_WINDOW
        // readings); a split vote keeps the previous stable tab. So
        // the v337 flicker (ATTACKING gap 32, then UNKNOWN gap 18,
        // 66 ms apart) can no longer flip a visible tab to UNKNOWN
        // — with gap 15 both frames vote ATTACKING, and even a frame
        // that votes UNKNOWN is outvoted. A genuinely covered pill
        // votes UNKNOWN every frame and flips the stable tab after
        // 3 frames, so the TAB_UNKNOWN refusal still works — it just
        // needs a real absence, not one noisy frame.
        tabVotes.addLast(next)
        while (tabVotes.size > TAB_VOTE_WINDOW) tabVotes.removeFirst()
        val aVotes = tabVotes.count { it == ConfigTab.ATTACKING }
        val dVotes = tabVotes.count { it == ConfigTab.DEFENDING }
        val uVotes = tabVotes.count { it == ConfigTab.UNKNOWN }
        val stable: ConfigTab = when {
            aVotes >= TAB_VOTE_MAJORITY -> ConfigTab.ATTACKING
            dVotes >= TAB_VOTE_MAJORITY -> ConfigTab.DEFENDING
            uVotes >= TAB_VOTE_MAJORITY -> ConfigTab.UNKNOWN
            else -> currentConfigTab
        }
        currentConfigTab = stable
        lastTabProbeMs = now
        if (stable != lastTabLogged) {
            lastTabLogged = stable
            try {
                com.assistant.diagnostic.RuntimeLogger.log(
                    "TRAINING-TAB tab=$stable attackLum=${if (!hasA) "?" else (patchRgbA[0] + patchRgbA[1] + patchRgbA[2]) / 3} defendLum=${if (!hasD) "?" else (patchRgbB[0] + patchRgbB[1] + patchRgbB[2]) / 3}",
                    "TRAINER"
                )
            } catch (_: Throwable) { }
        }
    }

    /**
     * UserIntentVision pixel read: the RGB at normalized coords, or
     * null when the probe is out of bounds / the buffer is too short.
     * Wraps probe() so the engine shares the trainer's pixel path (and
     * its probesRead telemetry); the copy protects probeBuffer from
     * clobbering the trainer's own isGreen()/isGray() checks — the
     * engine calls this only after the trainer's per-frame probes,
     * from observe()'s IN_MATCH branch.
     */
    fun probePixel(b: ByteBuffer, w: Int, h: Int, stride: Int, nx: Float, ny: Float, pixelStride: Int): IntArray? {
        if (!probe(b, w, h, stride, nx, ny, pixelStride)) return null
        return intArrayOf(probeBuffer[0], probeBuffer[1], probeBuffer[2])
    }
    /**
     * ProximityHold window vote (button half): the fraction of a 5x5
     * window around normalized centre (cx, cy) whose pixels have left
     * the at-rest green. Step is 4 px at capture scale, window ±8 px —
     * inside every button (radius 27.2 px) and far from any neighbour
     * (nearest centres 46.3 px apart; 8+8=16 < 46.3, zones cannot
     * overlap). Reuses probe() + probeBuffer (no allocation per call);
     * each sample's isGreen() is read immediately after its probe(),
     * the same shape as the SETTINGS training window above. A failed
     * probe is an invalid sample, never a changed one; fewer than
     * PROXIMITY_MIN_SAMPLES valid samples votes 0 (cannot confirm).
     * Public so UserIntentVision (slots 2/3) shares the trainer's
     * pixel path, like probePixel.
     */
    const val PROXIMITY_VOTE_THRESHOLD = 0.6f
    const val PROXIMITY_LOG_MIN_INTERVAL_MS = 1000L
    private const val PROXIMITY_WINDOW_RADIUS_PX = 8f
    private const val PROXIMITY_WINDOW_STEP_PX = 4f
    private const val PROXIMITY_MIN_SAMPLES = 13

    fun probeWindow(b: ByteBuffer, w: Int, h: Int, stride: Int, cx: Float, cy: Float, pixelStride: Int): Float {
        val halfSteps = (PROXIMITY_WINDOW_RADIUS_PX / PROXIMITY_WINDOW_STEP_PX).toInt()
        val stepNx = PROXIMITY_WINDOW_STEP_PX / w
        val stepNy = PROXIMITY_WINDOW_STEP_PX / h
        var changed = 0
        var sampled = 0
        for (oy in -halfSteps..halfSteps) for (ox in -halfSteps..halfSteps) {
            if (probe(b, w, h, stride, cx + ox * stepNx, cy + oy * stepNy, pixelStride)) {
                sampled++
                if (!isGreen()) changed++
            }
        }
        return if (sampled >= PROXIMITY_MIN_SAMPLES) changed.toFloat() / sampled else 0f
    }

    // ProximityHold PROX log: one line per confirm at most, 1 Hz
    // throttle shared by slots 1/4 (the diagnostic is "a fast
    // confirm happened", not a per-slot counter). confirmMs is the
    // ms from the START event to this frame's confirm.
    private var lastProxLogMs = 0L

    private fun logProx(slot: Int, vote: Float) {
        val now = System.currentTimeMillis()
        if (now - lastProxLogMs < PROXIMITY_LOG_MIN_INTERVAL_MS) return
        lastProxLogMs = now
        try {
            com.assistant.diagnostic.RuntimeLogger.log(
                "PROX slot=$slot vote=$vote confirmMs=${now - UserTouchState.lastTouchStartMs()}",
                "PROX"
            )
        } catch (_: Throwable) { }
    }

    // #159 (root cause, fx0x 2026-11-30): the old SETTINGS signature
    // (tabGray && backBlue) can never fire on the button-config page —
    // the reference stills read (29,30,35) at (TAB_NX,TAB_NY) and (0,0,0)
    // at (BACK_NX,BACK_NY), so uiMode fell through to IN_MATCH on the
    // config page. The tab pills ARE the config-page marker: both pills
    // grayish and inside [TAB_PILL_LUM_MIN, TAB_PILL_LUM_MAX] (same test
    // detectConfigTab already uses) plus >=2 green slot discs. The old
    // signature is kept as an OR so the generic Play Settings list page
    // still counts as SETTINGS; the pill test only ADDS the config page.
    // UNVERIFIED: an in-match frame must still classify NOT SETTINGS —
    // no in-match reference frame was available (acceptance check).
    private fun pillPairPresent(b: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int): Boolean {
        // Real eFootball button-config settings screen has a dark backdrop, NEVER a live green pitch!
        // Rejecting pitch frames eliminates false mid-match UiMode.SETTINGS triggers that blocked execution.
        val pitch = com.assistant.vision.PitchColorModel.current()
        if (pitch.isPitchFrame || pitch.grassFraction >= 0.18f) return false
        if (!probePatchRgb(b, w, h, stride, TAB_ATTACK_NX, TAB_ATTACK_NY, pixelStride, patchRgbA)) return false
        if (!probePatchRgb(b, w, h, stride, TAB_DEFEND_NX, TAB_DEFEND_NY, pixelStride, patchRgbB)) return false
        val aLum = (patchRgbA[0] + patchRgbA[1] + patchRgbA[2]) / 3
        val dLum = (patchRgbB[0] + patchRgbB[1] + patchRgbB[2]) / 3
        val aGray = kotlin.math.abs(patchRgbA[0] - patchRgbA[1]) <= 20 && kotlin.math.abs(patchRgbA[1] - patchRgbA[2]) <= 20
        val dGray = kotlin.math.abs(patchRgbB[0] - patchRgbB[1]) <= 20 && kotlin.math.abs(patchRgbB[1] - patchRgbB[2]) <= 20
        return aGray && dGray && aLum in TAB_PILL_LUM_MIN..TAB_PILL_LUM_MAX && dLum in TAB_PILL_LUM_MIN..TAB_PILL_LUM_MAX
    }

    private data class ButtonDisc(
        val cx: Float,
        val cy: Float,
        val radiusPx: Float,
        val areaPx: Float,
        val confidence: Float
    )

    private val dynamicScanLock = Any()
    private var btnGrid = ByteArray(0)
    private var btnQueue = IntArray(0)
    @Volatile private var lastDynamicButtonScanMs = 0L
    @Volatile private var lastDynamicJoystickScanMs = 0L
    @Volatile private var lastDynamicLogMs = 0L
    @Volatile private var pendingJoyNx = Float.NaN
    @Volatile private var pendingJoyNy = Float.NaN
    @Volatile private var pendingJoyStreak = 0

    private fun isDynamicButtonPixel(
        r: Int,
        g: Int,
        bl: Int,
        isSettings: Boolean,
        pitch: com.assistant.vision.PitchColorModel.PitchModel
    ): Boolean {
        if (isSettings) {
            return g >= 95 && g > r + 8 && g > bl + 6 && (r + g + bl) > 150
        }
        if (pitch.isPitchFrame) {
            if (pitch.isGrass(r, g, bl)) return false
            val blueFloor = maxOf(86, pitch.medianB + 22)
            return g in 115..242 && g > r + 5 && g > bl + 3 && bl >= blueFloor && kotlin.math.abs(r - bl) <= 42
        }
        return (g in 115..242 && g > r + 5 && g > bl + 3 && bl >= 86 && kotlin.math.abs(r - bl) <= 42) ||
            (g >= 150 && g > r + 35 && g > bl + 35)
    }

    /**
     * Position-free 4-button detector for custom layouts: scans the right control half
     * without assuming fixed coordinates, clusters circular sage-glass / green button discs,
     * and labels them purely by relative topology & area (Dash = largest disc; of the remaining
     * 3, rightmost = Shoot/Tackle; upper-left = Through/Match-up; lower-left = Pass/Switch).
     * Returns true when all 4 buttons are located and published to [ButtonMappingEngine].
     */
    fun scanButtonsPositionFree(
        b: ByteBuffer,
        w: Int,
        h: Int,
        stride: Int,
        pixelStride: Int,
        isSettings: Boolean = false
    ): Boolean {
        if (w < 320 || h < 160 || w <= h || stride < w * pixelStride || pixelStride < 3) return false
        val limit = b.limit()
        val t0 = System.nanoTime()
        val x0 = (w * 0.52f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.99f).toInt().coerceIn(x0 + 1, w - 1)
        val y0 = (h * 0.30f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.99f).toInt().coerceIn(y0 + 1, h - 1)
        val step = (minOf(w, h) / 96).coerceIn(2, 4)
        val cols = ((x1 - x0) / step + 1).coerceAtLeast(1)
        val rows = ((y1 - y0) / step + 1).coerceAtLeast(1)
        val cellTotal = cols * rows
        val pitch = com.assistant.vision.PitchColorModel.current()

        val foundDiscs = ArrayList<ButtonDisc>(8)
        synchronized(dynamicScanLock) {
            if (btnGrid.size < cellTotal) {
                btnGrid = ByteArray(cellTotal)
                btnQueue = IntArray(cellTotal)
            }
            val grid = btnGrid
            val queue = btnQueue
            java.util.Arrays.fill(grid, 0, cellTotal, 0.toByte())

            for (gy in 0 until rows) {
                val py = y0 + gy * step
                val rowBase = py.toLong() * stride
                val gRow = gy * cols
                for (gx in 0 until cols) {
                    val pxCoord = x0 + gx * step
                    val idx = rowBase + pxCoord.toLong() * pixelStride
                    if (idx >= 0L && idx + 2L < limit) {
                        val off = idx.toInt()
                        val r = px(b, off)
                        val g = px(b, off + 1)
                        val bl = px(b, off + 2)
                        if (isDynamicButtonPixel(r, g, bl, isSettings, pitch)) {
                            grid[gRow + gx] = 1
                        }
                    }
                }
            }

            val minDiam = h * 0.10f
            val maxDiam = h * 0.36f
            for (i in 0 until cellTotal) {
                if (grid[i] != 1.toByte()) continue
                var head = 0
                var tail = 0
                queue[tail++] = i
                grid[i] = 2
                var count = 0
                var minGx = cols; var maxGx = -1
                var minGy = rows; var maxGy = -1
                var sumGx = 0L; var sumGy = 0L
                while (head < tail) {
                    val cur = queue[head++]
                    val cxG = cur % cols
                    val cyG = cur / cols
                    count++
                    sumGx += cxG; sumGy += cyG
                    if (cxG < minGx) minGx = cxG
                    if (cxG > maxGx) maxGx = cxG
                    if (cyG < minGy) minGy = cyG
                    if (cyG > maxGy) maxGy = cyG

                    if (cxG > 0 && grid[cur - 1] == 1.toByte()) { grid[cur - 1] = 2; queue[tail++] = cur - 1 }
                    if (cxG + 1 < cols && grid[cur + 1] == 1.toByte()) { grid[cur + 1] = 2; queue[tail++] = cur + 1 }
                    if (cyG > 0 && grid[cur - cols] == 1.toByte()) { grid[cur - cols] = 2; queue[tail++] = cur - cols }
                    if (cyG + 1 < rows && grid[cur + cols] == 1.toByte()) { grid[cur + cols] = 2; queue[tail++] = cur + cols }
                }
                if (count < 12) continue
                val gSpanX = maxGx - minGx + 1
                val gSpanY = maxGy - minGy + 1
                val bw = gSpanX * step.toFloat()
                val bh = gSpanY * step.toFloat()
                if (bw !in minDiam..maxDiam || bh !in minDiam..maxDiam) continue
                val aspect = minOf(bw, bh) / maxOf(bw, bh)
                val fill = count.toFloat() / (gSpanX * gSpanY).toFloat()
                if (aspect < 0.65f || fill < 0.32f) continue
                val cx = x0 + (sumGx.toFloat() / count) * step
                val cy = y0 + (sumGy.toFloat() / count) * step
                val radiusPx = (bw + bh) * 0.25f
                val areaPx = count.toFloat() * step * step
                val conf = (aspect * 0.5f + (fill / 0.78f).coerceIn(0f, 1f) * 0.5f).coerceIn(0.55f, 0.98f)
                foundDiscs.add(ButtonDisc(cx, cy, radiusPx, areaPx, conf))
            }
        }

        if (foundDiscs.size < 4) {
            antiLatency.recordWork(System.nanoTime() - t0)
            return false
        }

        foundDiscs.sortByDescending { it.areaPx }
        val minSep = minOf(w, h) * 0.07f
        val distinct = ArrayList<ButtonDisc>(4)
        for (d in foundDiscs) {
            var tooClose = false
            for (k in distinct) {
                if (hypot((d.cx - k.cx).toDouble(), (d.cy - k.cy).toDouble()).toFloat() < minSep) {
                    tooClose = true
                    break
                }
            }
            if (!tooClose) {
                distinct.add(d)
                if (distinct.size == 4) break
            }
        }
        if (distinct.size < 4) {
            antiLatency.recordWork(System.nanoTime() - t0)
            return false
        }

        // Topological labeling independent of absolute screen position:
        // 1. Largest disc is DASH (rendered ~1.35x area); tie-break bottom-rightmost.
        val dash = if (distinct[0].areaPx >= distinct[1].areaPx * 1.10f) {
            distinct[0]
        } else {
            distinct.maxByOrNull { it.cx + it.cy }!!
        }
        val rem3 = distinct.filter { it !== dash }
        // 2. Of remaining 3, rightmost is TACKLE_SHOOT (slot 2).
        val tackleShoot = rem3.maxByOrNull { it.cx }!!
        val rem2 = rem3.filter { it !== tackleShoot }
        // 3. Of remaining 2, upper (smaller y) is MATCHUP_THROUGH (slot 1), lower is SWITCH_PASS (slot 3).
        val matchupThrough = if (rem2[0].cy <= rem2[1].cy) rem2[0] else rem2[1]
        val switchPass = if (rem2[0].cy <= rem2[1].cy) rem2[1] else rem2[0]

        // Structural sanity: Dash always sits below Shoot/Tackle, and all 4 buttons form a compact cluster
        // (prevents a stray stadium/HUD blob at y=47% from hijacking Dash or Shoot).
        if (dash.cy < tackleShoot.cy + h * 0.04f || switchPass.cy <= matchupThrough.cy + h * 0.04f) {
            antiLatency.recordWork(System.nanoTime() - t0)
            return false
        }
        val clusterSpanX = maxOf(dash.cx, tackleShoot.cx, matchupThrough.cx, switchPass.cx) -
            minOf(dash.cx, tackleShoot.cx, matchupThrough.cx, switchPass.cx)
        val clusterSpanY = maxOf(dash.cy, tackleShoot.cy, matchupThrough.cy, switchPass.cy) -
            minOf(dash.cy, tackleShoot.cy, matchupThrough.cy, switchPass.cy)
        if (clusterSpanX > w * 0.42f || clusterSpanY > h * 0.62f) {
            antiLatency.recordWork(System.nanoTime() - t0)
            return false
        }

        val now = System.currentTimeMillis()
        val minDim = minOf(w, h).toFloat()
        val mapped = listOf(
            Triple(1, ButtonMappingEngine.Button.MATCHUP_THROUGH, matchupThrough),
            Triple(2, ButtonMappingEngine.Button.TACKLE_SHOOT, tackleShoot),
            Triple(3, ButtonMappingEngine.Button.SWITCH_PASS, switchPass),
            Triple(4, ButtonMappingEngine.Button.DASH, dash)
        )
        for ((slotId, button, disc) in mapped) {
            val nx = (disc.cx / w).coerceIn(0.50f, 0.98f)
            val ny = (disc.cy / h).coerceIn(0.30f, 0.97f)
            val rNorm = (disc.radiusPx / minDim).coerceIn(0.04f, 0.20f)
            ButtonMappingEngine.updateDynamicButton(button, nx, ny, rNorm, disc.confidence, now)
            persistDynamicControl(button, nx, ny, rNorm)
            slotX[slotId] = nx
            slotY[slotId] = ny
            if (slotHits[slotId] < 3) {
                slotHits[slotId]++
                persistTrainingSlot(slotId)
            }
        }
        if (now - lastDynamicLogMs >= 10_000L) {
            lastDynamicLogMs = now
            try {
                com.assistant.diagnostic.RuntimeLogger.log(
                    "DYNAMIC_BUTTONS locked s1=(${(matchupThrough.cx/w*100).toInt()}%,${(matchupThrough.cy/h*100).toInt()}%) " +
                        "s2=(${(tackleShoot.cx/w*100).toInt()}%,${(tackleShoot.cy/h*100).toInt()}%) " +
                        "s3=(${(switchPass.cx/w*100).toInt()}%,${(switchPass.cy/h*100).toInt()}%) " +
                        "s4=(${(dash.cx/w*100).toInt()}%,${(dash.cy/h*100).toInt()}%) settings=$isSettings",
                    "TRAINER"
                )
            } catch (_: Throwable) { }
        }
        antiLatency.recordWork(System.nanoTime() - t0)
        return true
    }

    /**
     * Continuously tracks live joystick centre and outer halo radius (Narrow / Medium / Wide)
     * whenever the user is not touching the screen, updating [ButtonMappingEngine] and
     * [com.assistant.execution.DispatchBounds.maxDragPx] dynamically.
     */
    private fun refreshDynamicJoystickGeometry(
        buffer: ByteBuffer,
        w: Int,
        h: Int,
        rowStride: Int,
        pixelStride: Int,
        nowMs: Long
    ) {
        if (w < 320 || h < 160 || w <= h) return
        if (UserTouchState.isTouching() || PhysicalTouchState.isDown(nowMs)) return
        if (nowMs - lastDynamicJoystickScanMs < 1_000L) return
        lastDynamicJoystickScanMs = nowMs
        val geom = try {
            com.assistant.overlay.interceptor.JoystickKnobReader.detectJoystickGeometry(
                buffer, w, h, rowStride, pixelStride
            )
        } catch (_: Throwable) { null } ?: return
        if (geom.confidence < 0.62f) return

        val nx = geom.centerX / w
        val ny = geom.centerY / h
        if (nx !in 0.06f..0.44f || ny !in 0.46f..0.95f) return

        // 2-frame agreement guard before moving joystick > 0.05 normalized from current center.
        val currentJoy = ButtonMappingEngine.center(ButtonMappingEngine.Button.JOYSTICK, ButtonMappingEngine.Orientation.LANDSCAPE)
        val deltaFromCurrent = hypot((nx - currentJoy.first).toDouble(), (ny - currentJoy.second).toDouble()).toFloat()
        if (deltaFromCurrent > 0.05f) {
            val agreePrev = pendingJoyNx.isFinite() && pendingJoyNy.isFinite() &&
                hypot((nx - pendingJoyNx).toDouble(), (ny - pendingJoyNy).toDouble()).toFloat() <= 0.035f
            if (agreePrev) {
                pendingJoyStreak++
            } else {
                pendingJoyNx = nx
                pendingJoyNy = ny
                pendingJoyStreak = 1
            }
            if (pendingJoyStreak < 2) return
            pendingJoyStreak = 0
        } else {
            pendingJoyStreak = 0
        }

        val minDim = minOf(w, h).toFloat()
        val rNorm = (geom.innerRadiusPx / minDim).coerceIn(0.04f, 0.20f)
        val haloNorm = (geom.outerHaloRadiusPx / minDim).coerceIn(rNorm, 0.30f)
        ButtonMappingEngine.updateDynamicJoystick(nx, ny, rNorm, haloNorm, geom.confidence, nowMs)
        persistDynamicControl(ButtonMappingEngine.Button.JOYSTICK, nx, ny, rNorm, haloNorm)

        // Range-agnostic max drag: adapts seamlessly across Narrow, Medium, and Wide knob ranges.
        val liveMaxDrag = (geom.outerHaloRadiusPx * 0.88f)
            .coerceIn(MAXDRAG_MIN_PX, (minDim * 0.22f).coerceAtLeast(MAXDRAG_MAX_PX))
        val prevDrag = measuredMaxDragPx
        val blendedDrag = if (prevDrag != null && kotlin.math.abs(liveMaxDrag - prevDrag) < 10f) {
            prevDrag * 0.65f + liveMaxDrag * 0.35f
        } else {
            liveMaxDrag
        }
        measuredMaxDragPx = blendedDrag
        com.assistant.execution.DispatchBounds.setMaxDrag(blendedDrag)
        maxDragProbeSamples.incrementAndGet()
    }

    fun observe(buffer: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int = 4) {
        if (w <= 0 || h <= 0) return
        val observeNowMs = System.currentTimeMillis()
        observed.incrementAndGet()
        lastObserveMs = observeNowMs
        val tabGray = probe(buffer, w, h, rowStride, TAB_NX, TAB_NY, pixelStride) && isGray()
        val backBlue = probe(buffer, w, h, rowStride, BACK_NX, BACK_NY, pixelStride) && isBlue()
        var green = 0
        for (s in SLOTS) {
            val (cx, cy) = d7SlotCenter(s.id, w, h)
            if (probe(buffer, w, h, rowStride, cx, cy, pixelStride) && isGreen()) green++
        }
        // Position-free auto-discovery: if buttons were relocated (green < 4) or periodic refresh
        // elapsed on a real landscape frame while not touching, scan the right control region
        // and update ButtonMappingEngine dynamically before finalizing UiMode.
        val isSettingsHint = tabGray && backBlue
        val scanInterval = if (isSettingsHint) 300L else if (green < 2) 600L else 1_500L
        if (w >= 320 && h >= 160 && w > h &&
            !UserTouchState.isTouching() && !PhysicalTouchState.isDown(observeNowMs) &&
            observeNowMs - lastDynamicButtonScanMs >= scanInterval
        ) {
            lastDynamicButtonScanMs = observeNowMs
            if (scanButtonsPositionFree(buffer, w, h, rowStride, pixelStride, isSettings = isSettingsHint)) {
                green = 0
                for (s in SLOTS) {
                    val (cx, cy) = d7SlotCenter(s.id, w, h)
                    if (probe(buffer, w, h, rowStride, cx, cy, pixelStride) && isGreen()) green++
                }
            }
        }
        val (joyReadX, joyReadY) = d7JoystickCenter(w, h)
        val joyGray = probe(buffer, w, h, rowStride, joyReadX, joyReadY, pixelStride) && (isGray() || isGreen())
        val pillsPresent = if (green >= 2 && !(tabGray && backBlue)) {
            pillPairPresent(buffer, w, h, rowStride, pixelStride)
        } else false
        // Dragging the joystick knob off-centre clears the rest grey pixel at the
        // centre; if 2+ green action buttons are still on screen while touching
        // (and not on the Settings config page), stay IN_MATCH so UserIntentVision
        // and slot probes never go blind mid-dribble.
        val next = when {
            tabGray && backBlue || pillsPresent && green >= 2 -> UiMode.SETTINGS
            green >= 2 && (joyGray || UserTouchState.isTouching() || PhysicalTouchState.isDown()) -> UiMode.IN_MATCH
            else -> UiMode.UNKNOWN
        }
        uiMode = next
        // NEXT-FIX (2026-11-29): leaving settings ends the
        // button-config page session (a missed frame inside settings
        // does NOT — the page is still up, only a non-config frame).
        if (next != UiMode.SETTINGS) configPageActive = false
        // #153: leaving the settings page cancels an armed manual
        // session (visible cancel, not a silent drop). #159: an override
        // session is NOT cancelled by one misclassified frame — the user
        // asserted the page; it ends by timeout, completion, or reset.
        if (next != UiMode.SETTINGS && !manualTrainOverride && manualTrainTab != ConfigTab.UNKNOWN) finishManualTrain(cancelled = true)
        if (next == UiMode.SETTINGS || manualTrainOverride) {
            settingsFrames.incrementAndGet()
            // #153: re-detect the tab pill highlight on every settings frame.
            detectConfigTab(buffer, w, h, rowStride, pixelStride)
            val hitThisFrame = BooleanArray(5)
            for (s in SLOTS) {
                // D7: search around the RESOLVED centre, not the stale
                // SLOTS constants — the old ±0.02 window around (0.760,
                // 0.740) / (0.879, 0.704) could never reach the true
                // Pass/Dash buttons (off by 0.13 in ny). In landscape the
                // engine is the source, so a hit only counts the training
                // (no array to nudge); in portrait the arrays are nudged
                // as before.
                val (baseX, baseY) = d7SlotCenter(s.id, w, h)
                var bestNx = baseX; var bestNy = baseY; var bestScore = -1; var hit = false
                for (oy in -2..2 step 2) for (ox in -2..2 step 2) {
                    val nx = baseX + ox * 0.01f; val ny = baseY + oy * 0.01f
                    if (probe(buffer, w, h, rowStride, nx, ny, pixelStride) && isGreen()) {
                        val score = probeBuffer[1] - (probeBuffer[0] + probeBuffer[2]) / 2
                        if (score > bestScore) { bestScore = score; bestNx = nx; bestNy = ny; hit = true }
                    }
                }
                if (hit) {
                    if (w > h) {
                        slotHits[s.id]++
                    } else {
                        slotX[s.id] = slotX[s.id] * 0.7f + bestNx * 0.3f
                        slotY[s.id] = slotY[s.id] * 0.7f + bestNy * 0.3f
                        slotHits[s.id]++
                    }
                    persistTrainingSlot(s.id)
                    hitThisFrame[s.id] = true
                }
            }
            // NEXT-FIX (2026-11-29): button-config page session + done
            // signal (items 7-8). All four discs green on one frame =
            // the button-config page (see the page-signature note at
            // the configPage fields). Hits accumulate per session; a
            // non-config frame inside settings does not reset them.
            if (hitThisFrame.count { it } >= 4) {
                if (!configPageActive) {
                    configPageActive = true
                    configPageSessions++
                    for (s in SLOTS) configPageHits[s.id] = 0
                }
                for (s in SLOTS) if (hitThisFrame[s.id]) configPageHits[s.id]++
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastTrainingPageLogMs >= 5_000L) {
                    lastTrainingPageLogMs = nowMs
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log(
                            "TRAINING-PAGE session=$configPageSessions tabGray=$tabGray backBlue=$backBlue green=$green hits=${SLOTS.joinToString(",") { "${it.id}:${configPageHits[it.id]}" }} trainedSlots=${trainedSlots()}",
                            "TRAINER"
                        )
                    } catch (_: Throwable) { }
                }
                // #153: the automatic done event is suppressed while a
                // manual session is active — the manual event (which
                // names the tab) is the confirmation for that session,
                // so Ed never gets two Toasts for one training.
                if (!trainingSignalled && manualTrainTab == ConfigTab.UNKNOWN && SLOTS.all { configPageHits[it.id] >= 3 }) {
                    trainingSignalled = true
                    trainingDonePending = true
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log(
                            "TRAINING-DONE session=$configPageSessions all 4 slots trained on the button-config page (hits=${SLOTS.joinToString(",") { "${it.id}:${configPageHits[it.id]}" }}) — you can leave this page",
                            "TRAINER"
                        )
                    } catch (_: Throwable) { }
                }
            }
            // #153: manual Train-button session. Reuses this frame's
            // hitThisFrame (same green-disc signal as the automatic
            // path — a pressed/occluded button is not green and cannot
            // count). Completes when all 4 slots are trained; times out
            // after MANUAL_TRAIN_TIMEOUT_MS with a visible partial result.
            if (manualTrainTab != ConfigTab.UNKNOWN) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - manualTrainStartedMs > MANUAL_TRAIN_TIMEOUT_MS) {
                    finishManualTrain(cancelled = true)
                } else {
                    for (s in SLOTS) if (hitThisFrame[s.id]) manualTrainHits[s.id]++
                    if (SLOTS.all { slotHits[it.id] >= 3 }) finishManualTrain(cancelled = false)
                }
            }
            refreshDynamicJoystickGeometry(buffer, w, h, rowStride, pixelStride, observeNowMs)
            lastMove = "settings-training"
        } else if (next == UiMode.IN_MATCH) {
            matchFrames.incrementAndGet()
            // UserIntentVision (Tier 2): per-slot hold intent (Shoot /
            // Pass + joystick) on the same buffer, same in-match branch.
            // Runs BEFORE the probe (Option A rest gate): the intent
            // knob read sees the pre-probe scale, and the probe's own
            // rest gate re-reads the same frame before its rays walk.
            UserIntentVision.observeFrame(buffer, w, h, rowStride, pixelStride)
            // Range-agnostic continuous joystick centre + outer halo tracker (Narrow/Medium/Wide).
            refreshDynamicJoystickGeometry(buffer, w, h, rowStride, pixelStride, observeNowMs)
            // L11 (batch 1): the maxDrag probe runs here as secondary confirmation while armed.
            if (maxDragProbeActive) measureMaxDrag(buffer, w, h, rowStride, pixelStride)
            // D13: record the through-press state every in-match frame
            // (slot-1 pixel + touch signal → press candidate).
            recordThroughPressState(buffer, w, h, rowStride, pixelStride)
            // G-P (batch 4, D11): record the dash-hold state the same way
            // (slot-4 pixel + touch signal → hold candidate).
            recordDashHoldState(buffer, w, h, rowStride, pixelStride)
            // NEXT-FIX (2026-11-29): in-match learning (item 3) — the
            // buttons are on screen for the whole match, not just on
            // the settings page. See learnSlotsInMatch below.
            learnSlotsInMatch(buffer, w, h, rowStride, pixelStride)
        }
    }

    private val lastInMatchLearnMs = LongArray(5)
    private val inMatchHits = IntArray(5)

    // NEXT-FIX (2026-11-29): in-match learning (item 3). A slot's
    // POSITION is phase-invariant (slot 2 is Shoot attacking / Tackle
    // defending — the same physical button), so a rest-state green
    // sighting in-match trains the slot exactly like a settings
    // sighting. Gated on no touch (a pressed / occluded button is not
    // green) and throttled to one sighting per slot per second, so 3
    // sightings take ~3 s of rest frames, never 3 frames of one
    // glance. The probe only ever flips the TRAINED flag — the
    // position comes from ButtonMappingEngine's measured centres, so
    // a stray green pixel can never move a button. In-match hits count
    // toward the same slotHits / trained gate and persist the same
    // way; they do NOT count toward the settings-page signal, which
    // is the explicit settings flow Ed asked for.
    private fun learnSlotsInMatch(b: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int) {
        if (UserTouchState.isTouching()) return
        val now = System.currentTimeMillis()
        for (s in SLOTS) {
            if (slotHits[s.id] >= 3) continue
            if (now - lastInMatchLearnMs[s.id] < 1_000L) continue
            val (cx, cy) = d7SlotCenter(s.id, w, h)
            if (probe(b, w, h, stride, cx, cy, pixelStride) && isGreen()) {
                lastInMatchLearnMs[s.id] = now
                inMatchHits[s.id]++
                slotHits[s.id]++
                persistTrainingSlot(s.id)
                if (slotHits[s.id] >= 3) {
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log(
                            "TRAINER in-match slot ${s.id} trained (inMatchHits=${inMatchHits[s.id]})",
                            "TRAINER"
                        )
                    } catch (_: Throwable) { }
                }
            }
        }
    }

    fun recordDispatch(phaseOrdinal: Int, durationMs: Long) {
        // D13: a THROUGH phase (ordinal 8) is the user's own press
        // sanitized by the gateway at a fixed 75 ms stroke — its
        // duration is not outcome-learned. Without this guard it would
        // coerce into bucket 7 (NONE) and train that bucket.
        // SWITCH (Phase 5, step 2): same guard — ordinal 9 would
        // otherwise coerce into bucket 7 and train NONE's bucket
        // with switch durations.
        if (phaseOrdinal == ActionClass.THROUGH.ordinal || phaseOrdinal == ActionClass.SWITCH.ordinal) {
            pendingClass = -1
            return
        }
        // TACKLE / PRESSURE_CALL (2026-11-29): discrete 20 ms taps —
        // their duration is the tap, not a learned outcome. Same guard
        // as THROUGH: without it they would coerce into bucket 7 and
        // train (and be trained by) the NONE/SWITCH bucket.
        if (phaseOrdinal == ActionClass.TACKLE.ordinal ||
            phaseOrdinal == ActionClass.PRESSURE_CALL.ordinal
        ) {
            pendingClass = -1
            return
        }
        pendingClass = phaseOrdinal.coerceIn(0, 7)
        pendingMs = durationMs
        pendingAt = System.currentTimeMillis()
    }

    fun observeOutcome(frame: RuntimeFrame) {
        val mag = hypot(frame.ballVelocityX.toDouble(), frame.ballVelocityY.toDouble()).toFloat()
        baseSpeed = baseSpeed * 0.95f + mag * 0.05f
        if (pendingClass < 0) return
        val age = System.currentTimeMillis() - pendingAt
        if (age > 700L) { pendingClass = -1; return }
        val spike = frame.trusted && mag > baseSpeed * 2.5f + 2f
        if (spike) {
            val i = pendingClass
            emaMs[i] = if (emaN[i] == 0) pendingMs.toFloat() else emaMs[i] * 0.8f + pendingMs * 0.2f
            emaN[i]++
            lastMove = "trained:" + (ActionClass.values().getOrNull(i)?.name ?: i.toString()) + ":n=" + emaN[i] + ":ema=" + emaMs[i].toInt() + "ms"
            pendingClass = -1
        }
    }

    fun personalDuration(actionClass: ActionClass, hint: Long): Long {
        // D13: THROUGH has no outcome-learned bucket (see
        // recordDispatch) — the hint passes through unchanged.
        // SWITCH (Phase 5, step 2, live): same — a switch has no
        // outcome-learned bucket, and its ordinal (9) would
        // otherwise read NONE's bucket (7) via the coerce below.
        // TACKLE / PRESSURE_CALL (2026-11-29): discrete 20 ms taps,
        // same rule as THROUGH — no learned bucket, hint unchanged.
        if (actionClass == ActionClass.THROUGH || actionClass == ActionClass.SWITCH ||
            actionClass == ActionClass.TACKLE || actionClass == ActionClass.PRESSURE_CALL
        ) return hint
        val i = actionClass.ordinal.coerceIn(0, 7)
        if (emaN[i] < 4) return hint
        val scale = (emaMs[i] / baseMs[i]).coerceIn(0.8f, 1.25f)
        return (hint * scale).toLong()
    }

    fun mappingRuntimeSnapshot(): Map<String, Any> = mapOf(
        "uiMode" to uiMode.name,
        "matchActive" to matchActive,
        "observedFrames" to observed.get(),
        "settingsFrames" to settingsFrames.get(),
        "matchFrames" to matchFrames.get(),
        "probesRead" to probesRead.get(),
        "trainedSlots" to trainedSlots(),
        // NEXT-FIX (2026-11-29): training state in the snapshot.
        "trainingDone" to trainingSignalled,
        "configPageSessions" to configPageSessions,
        "inMatchHits" to inMatchHits.toList(),
        // L11 (batch 1): the probe state — "unmeasured" until a probe
        // completes on-device; the value itself is measured-later.
        "maxDragPx" to (measuredMaxDragPx?.toString() ?: "unmeasured"),
        "maxDragProbeActive" to maxDragProbeActive,
        "maxDragProbeSamples" to maxDragProbeSamples.get(),
        // D13: the through-press candidate state.
        "throughPressCandidateActive" to throughPressCandidateActive,
        "lastThroughPressMs" to lastThroughPressMs,
        "lastMove" to lastMove
    )

    fun reset() {
        uiMode = UiMode.UNKNOWN
        // #153: a reset clears the manual session and the last tab
        // reading (a stale tab must not arm a training after reset).
        manualTrainTab = ConfigTab.UNKNOWN
        manualTrainOverride = false
        manualTrainDone = null
        currentConfigTab = ConfigTab.UNKNOWN
        // #155: a reset clears the vote window too, so a stale
        // majority cannot arm a training after reset.
        tabVotes.clear()
        lastTabProbeMs = 0L
        lastTabLogged = ConfigTab.UNKNOWN
        // NEXT-FIX (2026-11-29): training is a learned device fact
        // (persisted) and survives reset() — like engine credit. The
        // old line zeroed slotHits / slotX / slotY here, which wiped
        // one-time training on every reset. Only the config-page
        // session state resets (a fresh page visit re-observes).
        for (s in SLOTS) { configPageHits[s.id] = 0 }
        configPageActive = false
        trainingSignalled = false
        trainingDonePending = false
        observed.set(0); settingsFrames.set(0); matchFrames.set(0); probesRead.set(0)
        for (i in 0..7) { emaMs[i] = 0f; emaN[i] = 0 }
        pendingClass = -1; lastMove = "none"; baseSpeed = 0f
        // L11: a reset re-arms the probe and clears the measurement (the
        // probe must re-measure; a stale radius must not survive a reset).
        measuredMaxDragPx = null
        maxDragProbeSamples.set(0)
        maxDragProbeAttempts = 0
        maxDragRejectedLocks = 0
        lastMaxDragMeasureMs = 0L
        maxDragProbeActive = true
        // D13: a reset clears the press candidate (a stale candidate
        // must not survive a reset and sanitize a later press).
        lastThroughPressMs = 0L
        throughPressCandidateActive = false
        slot1OccludedFrames = 0
        lastThroughCandidateLogMs = 0L
        // G-P (B2, item 16): a reset clears the dash-hold candidate the
        // same way — the D13 block above cleared the through press but
        // the dash-hold state (added later, batch 4) was never added
        // here, so a stale candidate survived reset() and kept gating
        // DribbleContributor's SKILL_MOVE after a reset.
        lastDashHoldMs = 0L
        dashHoldCandidateActive = false
        slot4OccludedFrames = 0
        lastDashHoldCandidateLogMs = 0L
        lastProxLogMs = 0L
        lastDynamicButtonScanMs = 0L
        lastDynamicJoystickScanMs = 0L
        lastDynamicLogMs = 0L
        pendingJoyNx = Float.NaN
        pendingJoyNy = Float.NaN
        pendingJoyStreak = 0
        ButtonMappingEngine.clearDynamic()
        com.assistant.execution.DispatchBounds.setMaxDrag(null)
    }
}

/**
 * L11 (batch 1): the pure radius selection for the maxDrag probe.
 * The measured radius is the MINIMUM across valid directions — the
 * tightest direction binds the drag. Fewer than 4 valid directions is
 * not a measurement (null), never a guess from one ray.
 */
object MaxDragProbe {
    const val MIN_DIRECTIONS = 4

    fun selectRadius(directionRadii: FloatArray): Float? {
        val valid = directionRadii.filter { it > 0f && it.isFinite() }
        if (valid.size < MIN_DIRECTIONS) return null
        return valid.minOrNull()
    }
}

/* ========
Phase3WorldState
======== */
