package com.assistant





































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*




























object DefenseContributor : GameplayContributor {
    override val engineName = "Defense"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "Defense",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 3f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && frame.defenderDensity > 0f

    private val outStopper = FloatArray(4)

    // DEFECT 4 (beaten presser) — previous-TRUSTED-frame continuity, the
    // only sensor: ball/owner continuity, no invented signal. Updated at
    // the top of every trusted contribute() call, read before the store.
    // lastNearestId = teammate nearest the ball last frame.
    @Volatile private var lastOwnerId: Int? = null
    @Volatile private var lastBallX: Float = 0f
    @Volatile private var lastBallY: Float = 0f
    @Volatile private var lastDefX: Float = 0f
    @Volatile private var lastDefY: Float = 0f
    @Volatile private var lastNearestId: Int? = null
    @Volatile private var lastFrameId: Long = -1L
    @Volatile private var lastTimestampMs: Long = 0L
    // Beaten bars: the ball must have moved this far since last frame and
    // the presser must have been the nearest teammate to it. 40 px ≈ a
    // beaten duel, not a dribble touch; 500 ms bounds the frame gap so a
    // stale pair cannot claim a beating.
    private const val BEATEN_BALL_MOVE_PX = 40f
    private const val BEATEN_MAX_GAP_MS = 500L

    // DEFECT 16 — goalside projection. slot = a line-slot point,
    // attacker = the ball. When the goal IS detected, the target is the
    // point on the ball->goal line at the slot's distance from the goal:
    // between attacker and goal, at the slot's depth (clamped to 95% of
    // the ball-goal distance so it can never land ball-side of the
    // carrier). When the goal is NOT detected the slot is returned
    // unchanged — no goal position is invented, the line slot stands.
    private fun goalsidePoint(slotX: Float, slotY: Float, frame: RuntimeFrame): Pair<Float, Float> {
        if (!frame.goalDetected) return slotX to slotY
        val gx = frame.goalCenterX
        val gy = frame.goalCenterY
        val dx = frame.ballX - gx
        val dy = frame.ballY - gy
        val ballDist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (ballDist <= 1f) return slotX to slotY
        val slotDist = hypot((slotX - gx).toDouble(), (slotY - gy).toDouble()).toFloat()
        val depth = slotDist.coerceAtMost(ballDist * 0.95f)
        return (gx + dx / ballDist * depth) to (gy + dy / ballDist * depth)
    }

    // DEFECT 4 (beaten): the presser was beaten iff, on consecutive
    // trusted frames, the ball changed from one opponent owner to a
    // DIFFERENT opponent owner while the controlled defender was the
    // teammate nearest the ball, the ball moved BEATEN_BALL_MOVE_PX,
    // and (goal known) it advanced toward our goal. An owner change
    // alone is a normal pass; the nearest-man + advance legs are what
    // name it a beaten presser.
    private fun isBeaten(frame: RuntimeFrame): Boolean {
        val prevOwner = lastOwnerId ?: return false
        val curOwner = frame.ownerId ?: return false
        if (prevOwner == curOwner) return false
        if (frame.frameId <= lastFrameId) return false
        if (frame.timestampMs - lastTimestampMs > BEATEN_MAX_GAP_MS) return false
        if (lastNearestId != frame.defenderId) return false
        val prevOwnerEntity = frame.entities.firstOrNull { it.id == prevOwner } ?: return false
        val curOwnerEntity = frame.entities.firstOrNull { it.id == curOwner } ?: return false
        if (prevOwnerEntity.teammate || curOwnerEntity.teammate) return false
        val moved = hypot(
            (frame.ballX - lastBallX).toDouble(),
            (frame.ballY - lastBallY).toDouble()
        ).toFloat()
        if (moved <= BEATEN_BALL_MOVE_PX) return false
        if (frame.goalDetected) {
            val prevDist = hypot(
                (lastBallX - frame.goalCenterX).toDouble(),
                (lastBallY - frame.goalCenterY).toDouble()
            ).toFloat()
            val curDist = hypot(
                (frame.ballX - frame.goalCenterX).toDouble(),
                (frame.ballY - frame.goalCenterY).toDouble()
            ).toFloat()
            if (curDist >= prevDist) return false
        }
        return true
    }

    private fun storeFrame(frame: RuntimeFrame, defX: Float, defY: Float) {
        lastOwnerId = frame.ownerId
        lastBallX = frame.ballX
        lastBallY = frame.ballY
        lastDefX = defX
        lastDefY = defY
        lastNearestId = frame.entities.filter { it.teammate }.minByOrNull { e ->
            (e.x - frame.ballX) * (e.x - frame.ballX) +
                (e.y - frame.ballY) * (e.y - frame.ballY)
        }?.id
        lastFrameId = frame.frameId
        lastTimestampMs = frame.timestampMs
    }

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // Continuity first: read the beaten verdict off the previous
        // trusted frame before this frame is stored (storeFrame runs
        // below, once the defender is resolved). The gates below may
        // return null; the store still happens on trusted frames.
        val beaten = if (frame.trusted) isBeaten(frame) else false
        // Snapshot the beaten slot BEFORE storeFrame() overwrites it:
        // the vacated slot is where the presser was beaten LAST frame.
        val beatenSlotX = lastDefX
        val beatenSlotY = lastDefY
        // No68-D-D1: gated like every other DEFEND contributor. The old
        // "UNCONDITIONAL AGGRESSIVE EXECUTION - NO GATES" fired a DEFEND
        // drag while WE had the ball (ConAI hasBall arm, bar 0.30), on
        // untrusted frames, and with no opponent visible at all
        // (defenderDensity == 0). A defensive claim with nothing to
        // defend against is noise that can outrank a real attack.
        if (!frame.trusted || frame.hasBall) return null
        if (frame.defenderDensity <= 0f) return null

        // No68-H-D32: the dominance-matrix call is deleted — its outputs
        // were 100% discarded (outDominance never read), so the JNI call
        // burned a crossing + math every frame for zero live effect. The
        // strobe/tackle concept has no tap consumer to wire to (QH-4).
        //
        // No68-D-D4: nativeComputeDominanceVectors REMOVED (proven dead,
        // confirmed unwireable — see defects.md No68-D-D4). Its outputs
        // were computed every frame and never read: the strobe joystick
        // target conflicts with the stopper target (only one drag can
        // win), the tackle tap has no EngineContribution channel, and
        // its duration duplicates the stopper's. Removing the call also
        // removes one JNI round-trip per frame.
        //
        // No68-D-D3: the stopper matrix takes the DEFENDER's position, not
        // a hardcoded 50 px offset from the ball. Use the tracked defender
        // entity (the same id chooseRequest() uses as the drag origin);
        // fall back to the historical ball-50 position when no defender
        // is tracked.
        // MERGE (no68): D's "Velocities stay 0" sentences in No68-D-D3 are
        // SUPERSEDED by the synthesis ruling — H wins: real per-second
        // velocities below (No68-H-D39).
        //
        // No68-H-D39: defender position/velocity and ball velocity are the
        // frame's real values now — defX was ballX-50 fabricated and every
        // velocity was 0f (so the native lead was always dead).
        val defender = frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
        val defX = defender?.x ?: (frame.ballX - 50.0f)
        val defY = defender?.y ?: frame.ballY
        val defVx = defender?.velocityXPerSecond ?: 0f
        val defVy = defender?.velocityYPerSecond ?: 0f
        if (frame.trusted) storeFrame(frame, defX, defY)
        val screenW = com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val screenH = com.assistant.vision.CameraProfile.captureHeightOrFallback()
        // No68-H-D33: the native stick rest is the trained joystick centre.
        val restX = screenW * ControlMappingTrainer.joystickCenterX()
        val restY = screenH * ControlMappingTrainer.joystickCenterY()

        // No68-H-D38: isHoldingPressure was frame.hasBall — inverted
        // (pressure applied while attacking, absent while defending). The
        // real signal is the user's touch, same as DashPressureContributor.
        val holdingPressure = (UserIntentVision.heldSlotMask() and UserIntentVision.slotBit(UserIntentVision.SLOT_DASH)) != 0

        // DEFECT 4 — cover rotation, sequenced inside the one-joystick
        // limit. frame.draggedOutDefenderId names the dragged-out man
        // (-1 = undetermined, never a guess); the cover assignment names
        // the filler as the controlled defender's id (frame.defenderId,
        // targetEntityId) + the gap slot. If the controlled man IS the
        // dragged man this is his recovery to the line; if another man
        // was dragged out, this is the cover rotation filling his slot —
        // one target, one joystick, either way. Re-evaluated from fresh
        // frame fields on the NEXT frame (no sticky state): when the
        // line re-forms dragOutHeld clears and this branch stops firing.
        // The SECOND man is NOT driven here: the 2v1 second man is the
        // marking builder's Call for Pressure decision (Konami drives
        // the arrow-marked man); this branch steers only the controlled
        // man. DEFECT 16 — the target is GOALSIDE (goalsidePoint), not
        // a line-slot X at the defender's current Y: slot Y is the
        // dragged man's line-slot Y (his current Y minus his signed Y
        // displacement, frame.dragOutGapY); when the dragged man is
        // undetermined the fallback is the controlled defender's Y.
        // When the goal is not detected goalsidePoint returns the line
        // slot unchanged — no goal position is invented.
        if (frame.dragOutHeld && frame.dragOutGapX.isFinite()) {
            val draggedOutId = frame.draggedOutDefenderId
            val dragged = if (draggedOutId >= 0) {
                frame.entities.firstOrNull { it.id == draggedOutId }
            } else null
            val slotY = if (dragged != null && frame.dragOutGapY.isFinite()) {
                dragged.y - frame.dragOutGapY
            } else defY
            val (coverX, coverY) = goalsidePoint(frame.dragOutGapX, slotY, frame)
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = coverX.coerceIn(0f, screenW),
                targetY = coverY.coerceIn(0f, screenH),
                authority = frame.defenderDensity.coerceIn(0f, 1f),
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = frame.defenderId,
                defenseMode = DefenseMode.COVER
            )
        }

        // DEFECT 4 — beaten presser: the controlled defender was beaten
        // (isBeaten: owner continuity above) and the line is whole, so
        // the drag-out branch did not fire. He sequences to the vacated
        // slot — where he was beaten (lastDefX/lastDefY) — projected
        // GOALSIDE the same way, mode DROP (a recovery, not a cover).
        // One frame of sequencing; the NEXT frame re-evaluates (owner
        // stable => beaten clears => the stopper owns the frame again).
        if (beaten) {
            val (recX, recY) = goalsidePoint(beatenSlotX, beatenSlotY, frame)
            return EngineContribution(
                engine = engineName,
                actionClass = ActionClass.DEFEND,
                targetX = recX.coerceIn(0f, screenW),
                targetY = recY.coerceIn(0f, screenH),
                authority = frame.defenderDensity.coerceIn(0f, 1f),
                confidence = frame.confidence,
                durationHintMs = 40L,
                targetEntityId = frame.defenderId,
                defenseMode = DefenseMode.DROP
            )
        }

        // B4: the low-block movement for THIS defender is the home
        // anchor while the low block is active (frame.lowBlockActive —
        // true while the ball is deep and the goal is known, QD-3
        // resolved by queue item 9). A movement addressed to another
        // defender must never move this one.
        val lowBlockMove = if (frame.lowBlockActive) {
            frame.lowBlockMovements.firstOrNull { it.defenderId == frame.defenderId }
        } else null
        val homeAnchorX = lowBlockMove?.targetX
            ?: if (frame.homeFound) frame.homeX else screenW * 0.5f
        val homeAnchorY = lowBlockMove?.targetY
            ?: if (frame.homeFound) frame.homeY else screenH * 0.5f

        // No68-H-D40: the bare external gives no success signal — a C
        // contract rejection throws at the call, and a failed critical
        // array leaves the previous frame's values in the buffer (the
        // F1/F2 pattern). Guard readiness, zero the outputs first, and
        // verify finite results before trusting them.
        outStopper.fill(0f)
        val ok = try {
            if (!com.assistant.NativeBridge.isNativeReady()) false
            else {
                com.assistant.NativeBridge.nativeExecuteStopperMatrix(
                    defX, defY, defVx, defVy,
                    // L14 (batch 1): the home anchor is the producer's
                    // home (frame.homeX/homeY, HomePositionProducer via
                    // VisionCore + FrameAssembler) when the frame carries
                    // one; screen centre is the fallback when no line was
                    // found (homeFound=false). QH-6 closed.
                    // B4: while the low block is active the anchor is the
                    // low-block movement for this defender (homeAnchorX/Y
                    // above); the L14 home is the fallback otherwise.
                    homeAnchorX,
                    homeAnchorY,
                    frame.ballX, frame.ballY, frame.ballVelocityXPerSecond, frame.ballVelocityYPerSecond,
                    holdingPressure, screenW, screenH,
                    restX, restY,
                    outStopper
                )
                true
            }
        } catch (_: Throwable) {
            false
        }
        if (!ok || !outStopper[0].isFinite() || !outStopper[1].isFinite()) return null

        val finalX = outStopper[0].coerceAtLeast(0f)
        val finalY = outStopper[1].coerceAtLeast(0f)

        return EngineContribution(
            engine = engineName,
            actionClass = ActionClass.DEFEND,
            targetX = finalX,
            targetY = finalY,
            authority = frame.defenderDensity.coerceIn(0f, 1f),
            confidence = frame.confidence,
            // D1-F04 (Letter D): the native pacing duration (12–40ms; 12ms in
            // close combat) was discarded for a hardcoded 30L. Wire it —
            // chooseRequest clamps the final duration to 15–85ms anyway.
            // The native barge flag (outStopper[2], closeMask in
            // native_stopper_matrix.c, 0 = no barge, >0 = barge) is wired
            // to the contribution's barge channel: EngineContribution.barge
            // is rendered by RuntimeDecisionLoop.chooseRequest as a short
            // hard swipe (duration clamped to <= 20 ms). NaN is falsy
            // (> 0f is false), so no extra finiteness guard is needed.
            durationHintMs = antiLatency.cleanseDuration(
                if (outStopper[3].isFinite()) outStopper[3].toLong().coerceIn(16L, 54L) else 28L,
                isDiscreteTap = false
            ),
            barge = outStopper[2] > 0f,
            // DEFECT 15: the stopper is a press — PRESS, honestly.
            // targetEntityId names the defender so ActionOutcomeVerifier
            // can observe DEFEND arrival on this offer too. DEFECT 16:
            // the native point is NOT goalside-shifted here — the
            // stopper matrix owns its geometry (lead + home anchor);
            // a post-hoc shift onto the ball-goal line would break
            // its lead. Goalside applies to the cover/recovery targets
            // above, which this file computes itself.
            targetEntityId = defender?.id,
            defenseMode = DefenseMode.PRESS
        )
    }
}

/* ========
EvadeContributor
======== */
