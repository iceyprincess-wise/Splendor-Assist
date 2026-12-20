package com.assistant

/**
 * D7 — Button Mapping Engine (batch 6a).
 *
 * The earlier screenshot-based button-mapping engine from Ed's
 * button-config screenshot was VERIFIED ABSENT from the repo (batch 1); this engine is built fresh
 * from Ed's measured screenshots instead. It is the single source of
 * measured button geometry for the app.
 *
 * MEASURED GROUND TRUTH (parent-measured 2026-11-19 from Ed's 13
 * screenshots, PLAN.md D7 section — do NOT re-measure, do NOT guess):
 * every control agrees within ~2 px between the attacking and defending
 * layouts, so ONE geometry serves both sides — only the labels change.
 * Centres below are NORMALIZED on the source frame (1600x720).
 *
 *   Joystick            (0.1806, 0.7208)  radius ~58 source px
 *   Tackle / Shoot      (0.9150, 0.5472)  radius ~68 source px
 *   Match-up / Through  (0.8025, 0.6153)  radius ~68 source px
 *   Dash (LARGE)        (0.9044, 0.8292)  radius ~79 source px
 *   Switch / Pass       (0.7825, 0.8764)  radius ~68 source px
 *
 * SPACES: the source frame is landscape 1600x720. The in-play capture is
 * landscape 640x288 (x0.4 — same aspect, so the normalized centres above
 * apply unchanged). A portrait capture is 288x640 with the landscape
 * content rotated: CW (288-y, x) or CCW (y, 640-x) in landscape-capture
 * px, i.e. normalized CW (1-ny, nx) and CCW (ny, 1-nx). Which portrait
 * rotation is live is NOT known in-repo — nothing records it — so the
 * engine takes the orientation as an input and never guesses it.
 *
 * ANCHOR CROSS-CHECK (CLOSED — RC1 fix 2026-11-24): the app's trained
 * joystick anchor (0.182w, 0.648h) matches the measured joystick x
 * exactly (0.1806 vs 0.182) but its y sits on the joystick's TOP EDGE:
 * anchor y = 466.6 source px vs measured centre 519 — 52 source px /
 * 21 landscape-capture px low. Dispatching from the anchor made
 * down-field movement ~9% of intended deflection (one full radius of
 * bias). The live dispatch now defaults to the MEASURED centre in
 * landscape (see resolvedJoystickCenter); the Q-N6-1 probe hook below
 * (probeCandidates / recordProbeOutcome / resolvedJoystickCenter)
 * remains as the confirmation/revert path — an explicit ANCHOR verdict
 * still restores the anchor, and the probe runs after the re-anchor
 * as confirmation on Ed's device.
 *
 * TRAINER NOTE: ControlMappingTrainer.SLOTS are the same buttons with
 * stale centres (slots 3/4 probe OUTSIDE their measured discs in
 * landscape capture, so Pass/Dash could never train; slots 1/2 probe
 * inside but off-centre). The trainer resolves slot centres through
 * this engine when the live capture is landscape. The trainer's
 * DEFEND labels for slots 1 and 3 are also swapped vs the measured
 * layout (slot 1 says Switch, measured Match-up; slot 3 says
 * Match-up, measured Switch) — the engine carries the correct labels
 * here; the trainer keeps its legacy label strings until the
 * rotation/probe work lands (labels only feed move-classification
 * strings, not dispatch).
 *
 * TRACE: CALLER ControlMappingTrainer (slot probes / press candidates /
 * slotCenter) + RuntimeDecisionLoop (via the trainer) → ENGINE this
 * geometry + probe state → CALLEE none (pure math) → DATA FLOW measured
 * centres + live capture orientation → DECISION centre per button per
 * orientation; joystick stays anchored until the probe decides →
 * MUTATION slot probe points + (after the probe) the joystick point →
 * CONSUMER the trainer's UiMode / slot-training / through-press /
 * dash-hold state and the dispatch joystick origin → LIVE EFFECT slot
 * training can succeed on the true buttons (Pass/Dash unblocked) and
 * UiMode detects IN_MATCH from real button pixels. UNVERIFIED
 * on-device until Ed's session log shows UiMode=IN_MATCH with the new
 * centres and the Q-N6-1 probe verdict.
 *
 * Pure Kotlin, no Android dependency — directly unit-testable.
 */
object ButtonMappingEngine {

    enum class Button {
        JOYSTICK,
        TACKLE_SHOOT,
        MATCHUP_THROUGH,
        DASH,
        SWITCH_PASS
    }

    /** Capture orientation the centres are expressed in. */
    enum class Orientation {
        LANDSCAPE,
        PORTRAIT_CW,
        PORTRAIT_CCW
    }

    /** Measured centre, normalized on the source frame (1600x720). */
    data class MeasuredButton(
        val button: Button,
        val nx: Float,
        val ny: Float,
        /** Radius in source px (~68 small, ~79 Dash, ~58 joystick). */
        val radiusSourcePx: Float,
        val attackLabel: String,
        val defendLabel: String
    )

    val BUTTONS: List<MeasuredButton> = listOf(
        MeasuredButton(Button.JOYSTICK, 0.1806f, 0.7208f, 58f, "Joystick", "Joystick"),
        MeasuredButton(Button.TACKLE_SHOOT, 0.9150f, 0.5472f, 68f, "Shoot (Clear)", "Tackle"),
        MeasuredButton(Button.MATCHUP_THROUGH, 0.8025f, 0.6153f, 68f, "Through", "Match-up"),
        MeasuredButton(Button.DASH, 0.9044f, 0.8292f, 79f, "Dash", "Dash & Pressure"),
        MeasuredButton(Button.SWITCH_PASS, 0.7825f, 0.8764f, 68f, "Pass", "Switch")
    )

    /** The app's trained joystick anchor (ControlMappingTrainer JOY_NX/Y). */
    const val TRAINED_JOY_NX = 0.182f
    const val TRAINED_JOY_NY = 0.648f

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "ButtonMappingEngine",
        maxFrameAgeMs = 150L,
        maxComputeBudgetMs = 1f
    )

    /** Live dynamically detected button/joystick geometry (normalized landscape coords). */
    data class DynamicControlGeometry(
        val nx: Float,
        val ny: Float,
        val radiusNorm: Float = 0f,
        val outerHaloNorm: Float = 0f,
        val confidence: Float = 0f,
        val updatedAtMs: Long = 0L
    )

    private const val DYNAMIC_MIN_CONFIDENCE = 0.55f
    private val dynamicControls = java.util.concurrent.ConcurrentHashMap<Button, DynamicControlGeometry>()

    fun updateDynamicButton(
        button: Button,
        nx: Float,
        ny: Float,
        radiusNorm: Float = 0f,
        confidence: Float = 0.85f,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!nx.isFinite() || !ny.isFinite() || nx !in 0.50f..0.98f || ny !in 0.30f..0.97f) return
        val prev = dynamicControls[button]
        // Smooth EMA update when close to previous detection; snap immediately on confirmed relocation.
        val jump = if (prev != null) kotlin.math.hypot((nx - prev.nx).toDouble(), (ny - prev.ny).toDouble()).toFloat() else 1f
        val alpha = if (prev == null || jump > 0.045f) 1.0f else 0.35f
        val nextNx = if (prev == null) nx else prev.nx * (1f - alpha) + nx * alpha
        val nextNy = if (prev == null) ny else prev.ny * (1f - alpha) + ny * alpha
        val nextR = if (radiusNorm > 0f && radiusNorm.isFinite()) {
            if (prev == null || prev.radiusNorm <= 0f) radiusNorm else prev.radiusNorm * 0.7f + radiusNorm * 0.3f
        } else prev?.radiusNorm ?: 0f
        dynamicControls[button] = DynamicControlGeometry(
            nx = nextNx.coerceIn(0.50f, 0.98f),
            ny = nextNy.coerceIn(0.30f, 0.97f),
            radiusNorm = nextR,
            outerHaloNorm = prev?.outerHaloNorm ?: 0f,
            confidence = confidence.coerceIn(0f, 1f),
            updatedAtMs = nowMs
        )
    }

    fun updateDynamicJoystick(
        nx: Float,
        ny: Float,
        radiusNorm: Float = 0f,
        outerHaloNorm: Float = 0f,
        confidence: Float = 0.85f,
        nowMs: Long = System.currentTimeMillis()
    ) {
        // Strict lower-left ergonomic control quadrant: never allow upper-left pitch/banners (y < 0.46) to hijack joystick.
        if (!nx.isFinite() || !ny.isFinite() || nx !in 0.06f..0.44f || ny !in 0.46f..0.95f) return
        val prev = dynamicControls[Button.JOYSTICK]
        val jump = if (prev != null) kotlin.math.hypot((nx - prev.nx).toDouble(), (ny - prev.ny).toDouble()).toFloat() else 1f
        val alpha = if (prev == null || jump > 0.05f) 1.0f else 0.30f
        val nextNx = if (prev == null) nx else prev.nx * (1f - alpha) + nx * alpha
        val nextNy = if (prev == null) ny else prev.ny * (1f - alpha) + ny * alpha
        val nextR = if (radiusNorm > 0f && radiusNorm.isFinite()) radiusNorm else prev?.radiusNorm ?: 0f
        val nextHalo = if (outerHaloNorm > 0f && outerHaloNorm.isFinite()) {
            if (prev == null || prev.outerHaloNorm <= 0f) outerHaloNorm else prev.outerHaloNorm * 0.65f + outerHaloNorm * 0.35f
        } else prev?.outerHaloNorm ?: 0f
        dynamicControls[Button.JOYSTICK] = DynamicControlGeometry(
            nx = nextNx.coerceIn(0.06f, 0.44f),
            ny = nextNy.coerceIn(0.46f, 0.95f),
            radiusNorm = nextR,
            outerHaloNorm = nextHalo,
            confidence = confidence.coerceIn(0f, 1f),
            updatedAtMs = nowMs
        )
    }

    fun dynamicState(button: Button): DynamicControlGeometry? = dynamicControls[button]

    fun clearDynamic() {
        dynamicControls.clear()
    }

    fun measured(button: Button): MeasuredButton =
        BUTTONS.first { it.button == button }

    /**
     * Centre of [button] in capture-normalized coords for [orientation].
     * Consults live dynamically detected geometry first so user button relocations
     * and Narrow/Medium/Wide joystick adjustments apply automatically across the app.
     */
    fun center(button: Button, orientation: Orientation): Pair<Float, Float> {
        val dyn = dynamicControls[button]
        val nx: Float
        val ny: Float
        if (dyn != null && dyn.confidence >= DYNAMIC_MIN_CONFIDENCE) {
            nx = dyn.nx
            ny = dyn.ny
        } else {
            val m = measured(button)
            nx = m.nx
            ny = m.ny
        }
        return when (orientation) {
            Orientation.LANDSCAPE -> Pair(nx, ny)
            Orientation.PORTRAIT_CW -> Pair(1f - ny, nx)
            Orientation.PORTRAIT_CCW -> Pair(ny, 1f - nx)
        }
    }

    // ---- Q-N6-1 joystick probe hook ----

    enum class JoystickProbeOutcome { UNDECIDED, ANCHOR, MEASURED }

    @Volatile
    private var probeOutcome: JoystickProbeOutcome = JoystickProbeOutcome.UNDECIDED

    /** Test hook / probe reset: clears recorded verdict and dynamic geometry. */
    fun resetProbe() {
        probeOutcome = JoystickProbeOutcome.UNDECIDED
        dynamicControls.clear()
    }

    fun probeOutcome(): JoystickProbeOutcome = probeOutcome

    fun anchorCenter(orientation: Orientation): Pair<Float, Float> = when (orientation) {
        Orientation.LANDSCAPE -> Pair(TRAINED_JOY_NX, TRAINED_JOY_NY)
        Orientation.PORTRAIT_CW -> Pair(1f - TRAINED_JOY_NY, TRAINED_JOY_NX)
        Orientation.PORTRAIT_CCW -> Pair(TRAINED_JOY_NY, 1f - TRAINED_JOY_NX)
    }

    fun probeCandidates(orientation: Orientation): Pair<Pair<Float, Float>, Pair<Float, Float>> =
        Pair(anchorCenter(orientation), center(Button.JOYSTICK, orientation))

    fun recordProbeOutcome(useMeasured: Boolean) {
        probeOutcome = if (useMeasured) JoystickProbeOutcome.MEASURED else JoystickProbeOutcome.ANCHOR
    }

    fun resolvedJoystickCenter(orientation: Orientation): Pair<Float, Float> =
        when (probeOutcome) {
            JoystickProbeOutcome.ANCHOR -> anchorCenter(orientation)
            JoystickProbeOutcome.MEASURED -> center(Button.JOYSTICK, orientation)
            JoystickProbeOutcome.UNDECIDED ->
                if (orientation == Orientation.LANDSCAPE || dynamicControls[Button.JOYSTICK]?.confidence?.let { it >= DYNAMIC_MIN_CONFIDENCE } == true) {
                    center(Button.JOYSTICK, orientation)
                } else anchorCenter(orientation)
        }
}
