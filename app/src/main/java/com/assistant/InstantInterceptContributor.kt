package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*




























object InstantInterceptContributor : GameplayContributor {
    override val engineName   = "InstantIntercept"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "InstantIntercept",
        maxFrameAgeMs = 110L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && NativeBridge.isNativeReady()

    // Fix 11 (#143): the per-call FloatArray(5) is a reused field buffer.
    // Safe on both counts: contribute() runs only inside
    // RuntimeDecisionLoop.onFrame(), which is @Synchronized with a single
    // caller (OverlayService:853), so no two threads can share the buffer;
    // and fill(0f) before the native call preserves the No68-I-D16
    // stale-hole closure — the C code can early-return without writing
    // (native_gameplay_compute.c), and a fresh zeroed buffer read [0] = 0.
    private val nativeBuffer = FloatArray(5)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // No68-I-D15: see BuildUpPressContributor — `nativeLoaded` can be
        // false while the native library is loaded; isNativeReady is the
        // correct gate.
        if (!NativeBridge.isNativeReady()) return null

        // No68-I-D17: router half — on build-up frames the press belongs to
        // BuildUpPress (which fires only there). InstantIntercept owns every
        // other !hasBall frame, so the two no longer tie at authority 1.0
        // with InstantIntercept winning by registration order.
        val buildUp = try { Phase3WorldStateStore.current().buildUpRecognitionResult } catch (_: Throwable) { null }
        if (buildUp?.detected == true) return null

        val ownership = try { Phase3WorldStateStore.current().ownership } catch(_:Throwable) { com.assistant.BallOwnershipResult(false) }
        val owner = ownership.owner

        val world = frame.worldState ?: ActionPhaseEstimator.deriveStateless(frame)
        val capW = if (world.captureWidth > 0f) world.captureWidth else com.assistant.vision.CameraProfile.captureWidthOrFallback()
        val capH = if (world.captureHeight > 0f) world.captureHeight else com.assistant.vision.CameraProfile.captureHeightOrFallback()
        // Fix 11 (#143): reused field buffer, zeroed before the call (see
        // the field comment — the zeroing is what keeps No68-I-D16 closed).
        nativeBuffer.fill(0f)
        NativeBridge.nativeInstantInterceptCompute(
            frame.hasBall,
            frame.trusted,
            world.confidence,
            ownership.hasOwner,
            owner?.x ?: 0f,
            owner?.y ?: 0f,
            owner?.velocityX ?: 0f,
            owner?.velocityY ?: 0f,
            owner?.isUserTeam ?: false,
            world.ball.x,
            world.ball.y,
            capW,
            capH,
            nativeBuffer
        )

        if (nativeBuffer[0] <= 0.5f) return null
        if (!nativeBuffer[1].isFinite() || !nativeBuffer[2].isFinite() || !nativeBuffer[3].isFinite()) return null

        val defender = frame.defenderId?.let { id -> frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper } }
            ?: frame.cursorId?.let { id -> frame.entities.firstOrNull { it.id == id && it.teammate && !it.isGoalkeeper } }
            ?: frame.entities.filter { it.teammate && !it.isGoalkeeper }
                .minByOrNull { hypot((it.x - world.ball.x).toDouble(), (it.y - world.ball.y).toDouble()) }

        val predictedDist = nativeBuffer[4]
        val phase = world.controlledPlayer?.actionPhase ?: ActionPhase.UNKNOWN
        if (predictedDist.isFinite() && predictedDist > BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE) {
            val pred = BallTrajectoryPredictor.current()
            if (pred.valid) {
                val myX = defender?.x ?: (world.ball.x - 80f).coerceAtLeast(0f)
                val myY = defender?.y ?: world.ball.y
                val cut = BallPathInterceptEngine.interceptPoint(
                    pred.currentX, pred.currentY, pred.velocityX, pred.velocityY, myX, myY
                )
                if (cut != null) {
                    if (defender != null && hypot((cut.first - defender.x).toDouble(), (cut.second - defender.y).toDouble()) < 3.0) {
                        return null
                    }
                    return ActionIntent(
                        intent = ActionIntentType.INTERCEPT,
                        actionClass = ActionClass.DEFEND,
                        sourceEngine = engineName,
                        confidence = world.confidence,
                        urgency = nativeBuffer[3],
                        authority = nativeBuffer[3],
                        targetX = cut.first,
                        targetY = cut.second,
                        durationHintMs = 68L,
                        aimOriginX = defender?.x,
                        aimOriginY = defender?.y,
                        aimEntityId = defender?.id,
                        targetEntityId = defender?.id,
                        actionPhase = phase,
                        expectedEffect = "instant-intercept-cut-ball-path"
                    ).toContribution()
                }
            }
        }

        if (defender != null && hypot((nativeBuffer[1] - defender.x).toDouble(), (nativeBuffer[2] - defender.y).toDouble()) < 3.0) {
            return null
        }
        return ActionIntent(
            intent = ActionIntentType.INTERCEPT,
            actionClass = ActionClass.DEFEND,
            sourceEngine = engineName,
            confidence = world.confidence,
            urgency = nativeBuffer[3],
            authority = nativeBuffer[3],
            targetX = nativeBuffer[1],
            targetY = nativeBuffer[2],
            durationHintMs = 68L,
            aimOriginX = defender?.x,
            aimOriginY = defender?.y,
            aimEntityId = defender?.id,
            targetEntityId = defender?.id,
            actionPhase = phase,
            expectedEffect = "instant-intercept-press-carrier"
        ).toContribution()
    }
}

/* ========
InterceptMatrixContributor
======== */
