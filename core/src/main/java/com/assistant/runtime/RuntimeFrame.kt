package com.assistant.runtime

// SWITCH (Phase 5, step 2): the cursor-switch flick, pressed on slot 3
// (Switch/Pass). Appended LAST — never insert a value mid-enum: the
// ordinals are phases (ExecutionRequest.phase) and duration buckets
// (ControlMappingTrainer recordDispatch/personalDuration), so a shift
// would renumber every existing class. The switch direction is the
// contribution's target point; the game picks the target player.
enum class ActionClass { PASS, SHOT, CROSS, DEFEND, EVADE, KEEPER, MOVE, NONE, THROUGH, SWITCH,
    /*
     * TACKLE / PRESSURE_CALL (defence actuations, 2026-11-29): appended
     * LAST — never insert mid-enum (ordinals are ExecutionRequest.phase).
     * TACKLE = tap the Tackle button (slot 2, the Shoot button in attack
     * — ControlMappingTrainer SlotDef 2 defend label "Tackle",
     * ButtonMappingEngine TACKLE_SHOOT). PRESSURE_CALL = Call for
     * Pressure: flick the Pressure button UP (slot 4 — the Dash &
     * Pressure button, ButtonMappingEngine DASH defend label
     * "Dash & Pressure"; the game drives the arrow-marked second
     * man while the joystick steers the controlled man). Both route
     * through requiredControlSlot
     * (TACKLE -> 2, PRESSURE_CALL -> 4) and are gated on the slot
     * being trained, like SHOT/THROUGH. NOTE the SLOTS defend labels
     * disagree with ButtonMappingEngine on slots 1/3 (SLOTS says slot
     * 1 defend = "Switch"); the measured engine + d7SlotButton win
     * for centres — on-device dispatch-log check still open.
     */
    TACKLE, PRESSURE_CALL }
enum class EngineCapability { ATTACK, DEFENSE, MOVEMENT, PASSING, KEEPER, SUPPORT }

/**
 * D8 (Ed, §5): the four cross types the frame must distinguish, each with
 * its own target. PASS = cross as a pass to a receiver;
 * SHOT = cross to a shooter; HEAD = cross to a header in the box;
 * OPPONENT_PUNCH = a cross from the opponent, which the keeper punches
 * (target = the goal centre). NONE = no cross is on. The old frame
 * carried one crossing-lane target for every case; that conflation is
 * what D8 ends.
 */
enum class CrossType { NONE, PASS, SHOT, HEAD, OPPONENT_PUNCH }

/**
 * Hybrid PassMode (slice A): how the ball is delivered.
 * DIRECT_TO_TARGET = ball to the named receiver's predicted point;
 * INTO_SPACE = ball into space ahead of / blended away from the receiver;
 * THROUGH_SPACE = through ball into space for a runner.
 */
enum class PassMode { DIRECT_TO_TARGET, INTO_SPACE, THROUGH_SPACE }

/**
 * Shared frame contract: the defensive mode a contribution is issued
 * under. PRESS = step to the ball; HOLD = hold the stance slot;
 * DROP = drop toward our goal; COVER = cover the vacated gap.
 * Default HOLD keeps every existing contributor compiling unchanged.
 */
enum class DefenseMode { PRESS, HOLD, DROP, COVER }

/* Immutable per-capture snapshot. The only frame input a gameplay engine may read; engines may also consult world state and device buses. */
/* Per-zone body count. Owned by FrameAssembler; read-only to engines. */
data class ZoneDistribution(
    val leftOurs: Int = 0,  val leftTheirs: Int = 0,
    val midOurs: Int = 0,   val midTheirs: Int = 0,
    val rightOurs: Int = 0, val rightTheirs: Int = 0
) {
    // RF-D5: the old else-branch mapped ANY z outside {0, 1} to the right
    // zone. No caller passes out-of-range today (OverloadPlaystyleContributor
    // and PressEvadeContributor only pass 0..2), so this is a no-op for live
    // data - but a stray zone must read as empty, not as the right zone.
    fun oursIn(z: Int) = when (z) { 0 -> leftOurs; 1 -> midOurs; 2 -> rightOurs; else -> 0 }
    fun theirsIn(z: Int) = when (z) { 0 -> leftTheirs; 1 -> midTheirs; 2 -> rightTheirs; else -> 0 }
    fun balanceIn(z: Int): Float {
        val o = oursIn(z); val x = theirsIn(z); val tot = o + x
        return if (tot > 0) ((o - x).toFloat() / tot).coerceIn(-1f, 1f) else 0f
    }
}

data class RuntimeEntity(
    val id: Int, val x: Float, val y: Float,
    val velocityX: Float, val velocityY: Float,
    val confidence: Float, val teammate: Boolean,
    val velocityXPerSecond: Float = 0f, val velocityYPerSecond: Float = 0f,
    // Item 12 (F13): the keeper's own entity — set by FrameAssembler
    // from TrackedPlayer.isGoalkeeper. Consumers that pick "a teammate"
    // (distribution) must exclude him, or the keeper passes to himself.
    val isGoalkeeper: Boolean = false,
    // CURSOR-ID (Phase 5, step 1): true when this entity is the
    // indicator-ring player this frame (TrackedPlayer.isControlled,
    // via FrameAssembler). Appended LAST with a default so every
    // existing positional construction keeps working — the flag is
    // set only by the assembler, never by contributors.
    val isControlled: Boolean = false
)

/** B4: one low-block movement target, addressed to a defender by id. */
data class LowBlockMovement(
    val defenderId: Int,
    val targetX: Float,
    val targetY: Float
)

/**
 * G-C match state (batch 4, Ed D12): the match clock/score phase the
 * OCR already produced, copied into the frame by FrameAssembler.
 * UNKNOWN = no score+minute pair has ever been parsed.
 */
enum class MatchPhase { UNKNOWN, EARLY, MID, LATE, FULLTIME }

/**
 * G-F marking assignment (batch 4): one defender marking one
 * opponent, at a goal-side point next to the man. The G-O 2v1 second
 * marker is named by overloadSecondaryId on the frame (published, not
 * driven — no second-player control exists; see OverloadMarkingEngine).
 */
data class MarkingAssignment(
    val defenderId: Int,
    val opponentId: Int,
    val targetX: Float,
    val targetY: Float
)

data class RuntimeFrame(
    val frameId: Long,
    val timestampMs: Long,
    val hasBall: Boolean,
    val ballX: Float,
    val ballY: Float,
    val ballVelocityX: Float = 0f,
    val ballVelocityY: Float = 0f,
    val playerCount: Int,
    val opponentCount: Int,
    val laneCount: Int,
    val viableLaneCount: Int,
    val passTargetX: Float,
    val passTargetY: Float,
    val bestLaneConfidence: Float,
    val defenderDensity: Float,
    val zones: ZoneDistribution,
    val confidence: Float,
    val enabled: Boolean,
    val panic: Boolean,
    /*
     * Task C item (d): REAL goal-frame data from the goal detector, carried
     * through the frame so SHOT/CROSS contributors never have to fabricate
     * a target. Coords may be NON-ZERO when goalDetected=false: GoalDetector
     * returns the best blob's box even below MIN_GOAL_PIXELS, and
     * FrameAssembler copies the coords unconditionally - contributors must
     * gate on goalDetected, never on the coordinates. (RF-D3: the old
     * "All zeros + goalDetected=false" comment was false.)
     */
    val goalDetected: Boolean = false,
    val goalLeftX: Float = 0f,
    val goalRightX: Float = 0f,
    val goalTopY: Float = 0f,
    val goalBottomY: Float = 0f,
    val goalConfidence: Float = 0f,
    val goalkeeperVisible: Boolean = false,
    val goalkeeperX: Float = 0f,
    val goalkeeperY: Float = 0f,
    val opticalVariance: Float = 0f,
    val entities: List<RuntimeEntity> = emptyList(),
    val ownerId: Int? = null,
    val defenderId: Int? = null,
    val attackDirection: Int = 0,
    val captureWidth: Float = 0f,
    val captureHeight: Float = 0f,
    val capturedAtNanos: Long = 0L,
    val predictedAtNanos: Long = 0L,
    val ballVelocityXPerSecond: Float = 0f,
    val ballVelocityYPerSecond: Float = 0f,
    val passTargetId: Int? = null,
    // L10 (batch 1): the learning-chain readout — the first read of
    // the learning/tactical results into the frame (repo map G2: the
    // assembler used to read only crossingLaneAnalysis + possession).
    // Letter F (item 19): 13 learning-mirror fields deleted here —
    // playerPass/Dribble/ShootBias, playerTendencyConfidence,
    // shootingHabitConfidence, formationAdaptationScore/Stable/
    // Confidence, offsideSafeLanes, counterattackConfidence,
    // preferredPassingConfidence, onlineAdaptationGain,
    // tickSyncMultiplier — PROVEN zero frame readers (only the
    // LearningReadout source + this copy); the world-state results
    // remain the live source. Survivors above have live readers or
    // reach frameRuntimeSnapshot (display).
    val opponentAggression: Float = 0f,
    val opponentPressFrequency: Float = 0f,
    val opponentBehaviourConfidence: Float = 0f,
    val offsideRisk: Float = 0f,
    // LIGHTWEIGHT-2E (3): the offside line X (last defender X) as a
    // first-class frame field. 0f = unset — no gate fires. Plumbing
    // VisionCore -> FrameAssembler is a 2E-second-stage item: VisionCore
    // computes lastDefender.x (VisionCore.kt:639) but the frame is built
    // in FrameAssembler, which has no line value today.
    val offsideLineX: Float = 0f,
    // LIGHTWEIGHT-2E (6): carrier heading at release, radians (from
    // TrackedPlayer.headingRadians). 0f = unset. Lets the passing
    // engine prefer passes played with the carrier's facing.
    val carrierHeadingAtRelease: Float = 0f,
    val counterattackDetected: Boolean = false,
    val temporalConfidence: Float = 0f,
    /*
     * D8 four cross types: the cross kind on this frame + its own target.
     * passTarget (crossing-lane target) is unchanged; crossTarget is the
     * type's target (for OPPONENT_PUNCH: the goal centre, the punch target).
     */
    val crossType: CrossType = CrossType.NONE,
    /*
     * L13 Defensive Stance Producer: the tight line/midfield stance
     * VisionCore computed from computeUserLine. dragOutHeld names a
     * drag-out the stance refused to follow (D14).
     */
    val defensiveLineX: Float = 0f,
    val defensiveLineSpread: Float = 0f,
    val stanceTight: Boolean = false,
    val dragOutHeld: Boolean = false,
    /*
     * Queue item 9 (L1): the vacated slot on the tight line when
     * dragOutHeld is true (DefensiveStanceProducer.dragOutGapX) — the
     * X the controlled defender recovers to / covers. 0f when no
     * drag-out is held. Read live by DefenseContributor.
     */
    val dragOutGapX: Float = 0f,
    /*
     * RecoveryTurnPush (defender turn/push/long-ball hold): the
     * long-ball signal + the keeper's threat priority, published by
     * FrameAssembler from GoalkeeperDecisionRegistry.latestDecision
     * (written every keeper evaluation). longBall=true means a long
     * ball is on — the defender holds his stance slot instead of
     * chasing (Ed's "hand in hand" rule). threatPriority is the
     * keeper decision's priority (0 when none); PANIC_PRIORITY_
     * THRESHOLD (150) is the repo's shared panic line. Defaults keep
     * old frames behaving exactly as before (no long ball, no
     * threat). Staleness: if the keeper stops evaluating, the last
     * decision lingers — stale-high fails safe (no wander), and the
     * keeper re-evaluates whenever a threat exists.
     */
    val longBall: Boolean = false,
    val threatPriority: Int = 0,
    /*
     * L14 Home Position Producer: the tracked defender's home on the
     * tight line. homeFound=false means "no line — use the historical
     * screen-centre fallback" (DefenseContributor).
     */
    val homeX: Float = 0f,
    val homeY: Float = 0f,
    val homeFound: Boolean = false,
    // B5 User-Line Publisher: DELETED Letter F (item 19) — the raw
    // user line (userLineX/Spread/Found) had zero frame readers; the
    // stance derived from it (defensiveLineX/Spread, dragOutHeld)
    // remains live above, and the world-store userLine remains the
    // source for any future reader.
    /*
     * Midfield (queue item 5, batch midfield): the MEASURED midfield
     * line (MidfieldLineEngine — middle band of user players) + its
     * compactness (MidfieldCompactnessEngine — band players only) +
     * the STANCE-derived midfield (DefensiveStanceProducer — the D14
     * tight-midfield numbers, dead until this batch). Readers:
     * the hold contributor — the measured line is primary; the
     * stance values are the fallback when no measured line was found
     * this frame (midfieldFound=false). midfieldConfidence gates the
     * compactness half of the hold: a spread-out reading with zero
     * confidence must not hold the player. stanceMidfieldFound=false
     * means "no stance — no fallback".
     */
    val midfieldLineX: Float = 0f,
    val midfieldMinX: Float = 0f,
    val midfieldMaxX: Float = 0f,
    val midfieldSpread: Float = 0f,
    val midfieldFound: Boolean = false,
    val midfieldCompactness: Float = 0f,
    val midfieldConfidence: Float = 0f,
    val stanceMidfieldX: Float = 0f,
    val stanceMidfieldSpread: Float = 0f,
    val stanceMidfieldFound: Boolean = false,
    /*
     * B4 Low-Block Wiring: the low-block movement list, one target per
     * defender (by defender id). Queue item 9 (L2) resolved QD-3
     * (Q68-27, Y→X axis rework): lowBlockActive is true only when the
     * engine reports the block engaged (ball deep on the X axis, own
     * goal known) — the movements are published regardless, but no
     * consumer applies them while the block is inactive.
     */
    val lowBlockMovements: List<LowBlockMovement> = emptyList(),
    val lowBlockActive: Boolean = false,
    /*
     * D13 Through-Pass Sanitizer wiring: the user's through-press
     * state on this frame. throughPressed is a CANDIDATE (trainer
     * pixel-occlusion + touch signal), not a confirmed hardware press
     * — see ControlMappingTrainer / ThroughPassSanitizerGateway.
     * throughReceiver/throughLead are the B9 direction-aware lead's
     * target; throughLaneViable names a real viable through lane.
     */
    val throughPressed: Boolean = false,
    val throughReceiverX: Float = 0f,
    val throughReceiverY: Float = 0f,
    val throughLeadX: Float = 0f,
    val throughLeadY: Float = 0f,
    val throughLaneViable: Boolean = false,
    /*
     * G-C Match-State Engine (batch 4, D12 zero-added-load): the
     * score/clock the OCR already produced, parsed by
     * MatchStateEngine and copied here by FrameAssembler. All default
     * to "unknown" (minute 0, UNKNOWN phase, known=false) — an
     * unparsed frame behaves exactly as before; consumers gate on
     * matchStateKnown. ShotContributor reads these for the chase /
     * protect-lead posture.
     */
    val matchMinute: Int = 0,
    val matchScoreFor: Int = 0,
    val matchScoreAgainst: Int = 0,
    val matchPhase: MatchPhase = MatchPhase.UNKNOWN,
    val matchStateKnown: Boolean = false,
    /*
     * G-F Marking Engine + G-O Overload plan (batch 4): the marking
     * assignments FrameAssembler computed from the tracked entities.
     * overloadOpponentId names the 2v1 target when one exists;
     * overloadSecondaryId names its second marker — PUBLISHED ONLY.
     * No second-player control mechanism exists in the repo, so the
     * secondary marker is planned and observable, never driven
     * (OverloadMarkingEngine documents the blocker).
     */
    val markingAssignments: List<MarkingAssignment> = emptyList(),
    val overloadOpponentId: Int? = null,
    val overloadSecondaryId: Int? = null,
    /*
     * Q68-80 (batch 5b): the overload-balance fields the overload engines
     * already compute — centralControl (CentralOverloadDetectionResult),
     * left/rightWingAdvantage (WingOverloadDetectionResult) — had ZERO
     * production readers (only a test read the wing advantages). They are
     * copied here by FrameAssembler and exposed in frameRuntimeSnapshot(),
     * so the live frame state names which side the overload favours.
     * Defaults 0f = no measured advantage, exactly as before.
     */
    val centralControl: Float = 0f,
    val leftWingAdvantage: Float = 0f,
    val rightWingAdvantage: Float = 0f,
    /*
     * UserIntentVision (Tier 2): the per-slot user-hold mask on this
     * frame — bit 0 = joystick, bits 1-4 = buttons 1-4 (Through, Shoot,
     * Pass, Dash). A set bit is a HOLD CANDIDATE (centre-pixel
     * occlusion + touch, 2 frames, 250 ms fresh), never a confirmed
     * hardware press. 0 = no hold detected (fail-open: consumers must
     * treat 0 as "nothing to suppress on"). Copied by FrameAssembler
     * from UserIntentVision.heldSlotMask(); read by
     * RuntimeDecisionLoop's never-fight-the-user gate. Appended last
     * so positional RuntimeFrame construction in tests keeps working.
     */
    val userIntentMask: Int = 0,
    /*
     * CURSOR-ID (Phase 5, step 1): the indicator-ring player's entity
     * id on this frame — the game cursor player, from the ring sensor
     * (PlayerDetector) via TrackedPlayer.isControlled. Null = no ring
     * seen this frame (fail-open: every consumer reads exactly what
     * it read before, defenderId included). When several ring-marked
     * tracks exist, FrameAssembler keeps the highest-confidence one;
     * a tie at the top is ambiguous, so it publishes null — a wrong
     * cursor claim is worse than no claim. Appended last, like
     * userIntentMask above, so positional RuntimeFrame construction
     * in tests keeps working. First consumer hook is the CURSOR log
     * in FrameAssembler (identity vs defenderId); no consumer
     * behaviour changes in this piece (PlayerSwitchEngine owns that).
     */
    val cursorId: Int? = null,
    /*
     * KNOB DIRECTION (JoystickKnobReader): the user's held joystick
     * direction on this frame — unit vector (x right, y down) +
     * magnitude 0..1 + confidence 0..1. Null = no direction known
     * (at rest, occluded, unsegmentable); consumers must treat null
     * as "nothing to suppress on". Copied by FrameAssembler from
     * UserIntentVision.currentDirection(); read by
     * RuntimeDecisionLoop's direction gate, which holds a
     * joystick-driven request that OPPOSES the held direction.
     * Appended last, like cursorId above, so positional
     * RuntimeFrame construction in tests keeps working.
     */
    val userIntentDirection: UserIntentDirection? = null,
    /*
     * RING STATE -> DASH PROXY (ring-reader build, 2026-11-25;
     * plumbing #45): the controlled-player ring's colour state on
     * this frame — CYAN = dashing/in possession, PALE = not dashing /
     * off the ball (Ed's Dash correction + the 2024/2027 footage; the
     * two triggers are not yet separated on-device, so this is a
     * dash/possession PROXY, never "Dash pressed" as fact). Null ring
     * -> false (fail-open). Published by VisionCore via the world
     * store and copied here by FrameAssembler. Read by
     * DribbleContributor (the D11 cut) in place of the dash-hold
     * candidate, which had zero live evidence. Appended last, like
     * cursorId above, so positional RuntimeFrame construction in
     * tests keeps working.
     */
    val isDashing: Boolean = false,
    /*
     * Shared frame contract (defence batch): all defaulted, appended
     * last so positional RuntimeFrame construction in tests keeps
     * working. draggedOutDefenderId/dragOutGapY are computed by
     * DefensiveStanceProducer.identifyDraggedOut and published by
     * FrameAssembler (DEFECT 5): the dragged-out defender's id
     * (-1 = undetermined, never a guess) and his signed Y displacement
     * from his line slot. unmarkedOpponentIds are the opponents with
     * no marking assignment this frame (FrameAssembler, from the
     * marking plan). defenseMode is the frame-level defensive mode
     * (default HOLD; no producer sets it in this slice — the mode
     * contributors own it). midfieldDragOutGapX/Id are the midfield
     * analogue of the drag-out pair, measured against the midfield
     * line the same way (-1/0f when no midfield drag-out).
     * Readers: draggedOutDefenderId — PlayerSwitchContributor (D23,
     * never switches onto him); dragOutGapY — DefenseContributor
     * (sibling, owns the gap cover); unmarkedOpponentIds —
     * DefenseContributor/MarkingEngine (siblings, marking coverage);
     * defenseMode — sibling defence contributors per the shared
     * contract; midfieldDragOut* — MidfieldHoldContributor (sibling).
     */
    val draggedOutDefenderId: Int = -1,
    val dragOutGapY: Float = 0f,
    val unmarkedOpponentIds: List<Int> = emptyList(),
    val defenseMode: DefenseMode = DefenseMode.HOLD,
    val midfieldDragOutGapX: Float = 0f,
    val midfieldDragOutDefenderId: Int = -1,
    /*
     * Ed's 2v1 correction (2026-11-29 ~15:20 WAT): the second man in a
     * 2v1 is the player showing the BROWN ARROW marker — the
     * next-switch candidate (a switch lands on the arrow-marked
     * player). Konami calls it the "Next Player Indicator".
     * BLOCKED, default -1, NOT wired: no such signal exists
     * anywhere in this tree (zero hits for arrow / switchCandidate /
     * nextSwitch / brown across app/ + core/; the only related signal
     * is the BLUE indicator ring — PlayerDetector → cursorId — which
     * names the CURRENT player, not the next-switch one). Nothing is
     * faked here. What is needed: a reader for the INTERNAL switch
     * candidate — the arrow is only a display toggle (Extras > Game
     * Settings > Play Settings > Match Screen > Next Player
     * Indicator), so if the user turns it off the arrow disappears
     * while the candidate still exists internally; a vision read of
     * the drawn arrow alone is toggle-fragile. The robust route is
     * internal-candidate tracking (predict the game's next-switch
     * target, e.g. from cursor + nearest-to-ball), with a
     * PlayerDetector-style arrow-blob read as the fallback when the
     * indicator is on (carried as a TrackedPlayer flag through
     * SceneTracker → FrameAssembler like isControlled/cursorId).
     * Until that reader exists, the marking builder's 2v1 marking builder's 2v1
     * alternation cannot identify the arrow man from the frame.
     * Reader (once live): PlayerSwitchContributor / marking 2v1 logic.
     */
    val switchCandidateId: Int = -1,
    /** Live lock-free latency snapshot published by AntiLatencyHub for every engine consuming this frame. */
    val latency: com.assistant.latency.LatencySnapshot = com.assistant.latency.AntiLatencyHub.current(),
    /** Canonical externally inferred football world state assembled once per frame (null in legacy synthetic fixtures). */
    val worldState: FootballWorldState? = null
) {
    // RF-D1/RF-D2: computed ONCE at frame construction (was a getter recomputed ~105x/frame across
    // all contributors and loops). Every field here is immutable, so caching eliminates thousands of
    // entity-list scans per second with identical semantics.
    val trusted: Boolean = enabled && confidence.isFinite() && confidence > 0f && confidence <= 1f &&
        ballX.isFinite() && ballY.isFinite() && ballVelocityX.isFinite() &&
        ballVelocityY.isFinite() && opticalVariance.isFinite() &&
        captureWidth.isFinite() && captureWidth > 0f &&
        captureHeight.isFinite() && captureHeight > 0f &&
        entities.all { it.x.isFinite() && it.y.isFinite() && it.velocityX.isFinite() &&
            it.velocityY.isFinite() && it.velocityXPerSecond.isFinite() &&
            it.velocityYPerSecond.isFinite() && it.confidence.isFinite() } &&
        (!goalDetected || (goalLeftX.isFinite() && goalRightX.isFinite() &&
            goalTopY.isFinite() && goalBottomY.isFinite() && goalConfidence.isFinite()))
    val goalCenterX: Float get() = (goalLeftX + goalRightX) * 0.5f
    val goalCenterY: Float get() = (goalTopY + goalBottomY) * 0.5f
    // RF-D4: width 0 means "no usable box" (inverted or empty box fails safe).
    val goalWidth: Float get() = (goalRightX - goalLeftX).coerceAtLeast(0f)
}

data class EngineContribution(
    val engine: String,
    val actionClass: ActionClass,
    val targetX: Float,
    val targetY: Float,
    val authority: Float,
    val confidence: Float,
    val durationHintMs: Long,
    // Slot 0 preserves legacy routing. Explicit intents require a trained slot.
    val controlSlot: Int = 0,
    val aimOriginX: Float? = null,
    val aimOriginY: Float? = null,
    val aimEntityId: Int? = null,
    val targetEntityId: Int? = null,
    // Hybrid PassMode (slice A): default DIRECT_TO_TARGET keeps all 57
    // existing contributors compiling unchanged.
    val mode: PassMode = PassMode.DIRECT_TO_TARGET,
    /*
     * G-M Physical Barge (batch 4, Q68-31): a physical barge request.
     * Default false — all 57 pre-existing contributors are unaffected.
     * RuntimeDecisionLoop.chooseRequest renders barge=true as a short,
     * hard swipe (duration clamped to <= 20 ms); that clamp IS the
     * terminal support — the terminal dispatches swipes, and a barge is
     * a short hard swipe, distinguished from an ordinary DEFEND drag
     * by this flag.
     */
    val barge: Boolean = false,
    /*
     * Shared frame contract: the defensive mode this contribution is
     * issued under (PRESS/HOLD/DROP/COVER). Default HOLD — every
     * existing constructor call compiles unchanged. NOTE: the
     * parameter is named `defenseMode`, NOT `mode` — `mode` is
     * already taken on this class by PassMode (the hybrid pass
     * mode); a second `mode` parameter would not compile.
     */
    val defenseMode: DefenseMode = DefenseMode.HOLD,
    /** True when the producing engine already applied latency compensation so RDL/terminal skips double-stretching. */
    val latencyCompensated: Boolean = false
) {
    val weight: Float
        get() = authority.coerceIn(0f, 1f) * confidence.coerceIn(0f, 1f)
}

/* Uniform contract. Upgrade an engine's internals freely; this never changes. */
interface GameplayContributor {
    // SPLENDOR_V43_FAST_GATE: O(1) early culling to prevent heavy math on discarded frames
    fun fastGate(frame: RuntimeFrame): Boolean = true
    /** Per-engine AntiLatency cleansing configuration wired automatically into AntiLatencyHub. */
    val antiLatency: com.assistant.latency.EngineAntiLatency
        get() = com.assistant.latency.AntiLatencyHub.forEngine(engineName)
    val engineName: String
    val capabilities: Set<EngineCapability>
    fun initialize() {}
    fun warmUp() {}
    fun update(frame: RuntimeFrame) {}
    fun contribute(frame: RuntimeFrame): EngineContribution?
    fun reset() {}
    // RF-D7 (batch 5): the shutdown() hook is removed — it had no caller
    // and no override in any of the 57 contributors. Teardown is reset()
    // via GameplayEngineRegistry.resetAll(), wired through
    // RuntimeCoordinator.shutdown() (MainActivity Stop tap and
    // OverlayService.onDestroy).
}
