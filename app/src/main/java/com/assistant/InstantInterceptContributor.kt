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

        // Fix 11 (#143): reused field buffer, zeroed before the call (see
        // the field comment — the zeroing is what keeps No68-I-D16 closed).
        nativeBuffer.fill(0f)
        NativeBridge.nativeInstantInterceptCompute(
            frame.hasBall,
            frame.trusted,
            frame.confidence,
            ownership.hasOwner,
            owner?.x ?: 0f,
            owner?.y ?: 0f,
            owner?.velocityX ?: 0f,
            owner?.velocityY ?: 0f,
            owner?.isUserTeam ?: false,
            frame.ballX,
            frame.ballY,
            // No68-I-D20: the C code used to guess the screen size from the
            // coordinate magnitude (1650x720 vs 288x640). Pass the real
            // capture dimensions instead.
            com.assistant.vision.CameraProfile.captureWidthOrFallback(),
            com.assistant.vision.CameraProfile.captureHeightOrFallback(),
            nativeBuffer
        )

        if (nativeBuffer[0] <= 0.5f) return null
        // No68-I-D21: finite check (see BuildUpPressContributor).
        if (!nativeBuffer[1].isFinite() || !nativeBuffer[2].isFinite() || !nativeBuffer[3].isFinite()) return null

        // Queue item 11 (F2): buffer[4] (predicted distance) is READ now
        // — No68-I-D19 resolved. The gate is the repo's own possession
        // rule (BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE = 60f, reused
        // by item 10 for exactly this purpose): dist <= 60 means the
        // owner HAS the ball, so press his predicted position (today's
        // behaviour below). Dist > 60 means the ball is IN FLIGHT to
        // him — cut the ball's path instead of chasing the man. The
        // predictor must be valid (a deflection frame mixes pre- and
        // post-bounce motion) and the cut point must lie on the known
        // [current, predicted] segment; otherwise fall back to pressing
        // the owner — never offer on a mixed line.
        val predictedDist = nativeBuffer[4]
        if (predictedDist.isFinite() && predictedDist > BallOwnershipEngine.MAX_OWNERSHIP_DISTANCE) {
            val pred = BallTrajectoryPredictor.current()
            if (pred.valid) {
                val defender = frame.entities.firstOrNull { it.id == frame.defenderId && it.teammate }
                val myX = defender?.x ?: (frame.ballX - 80f).coerceAtLeast(0f)
                val myY = defender?.y ?: frame.ballY
                val cut = BallPathInterceptEngine.interceptPoint(
                    pred.currentX, pred.currentY, pred.velocityX, pred.velocityY, myX, myY
                )
                if (cut != null) {
                    return EngineContribution(engineName, ActionClass.DEFEND,
                        cut.first, cut.second, nativeBuffer[3], frame.confidence, 16L)
                }
            }
        }

        return EngineContribution(engineName, ActionClass.DEFEND,
            nativeBuffer[1], nativeBuffer[2], nativeBuffer[3], frame.confidence, 16L)
    }
}

/* ========
InterceptMatrixContributor
======== */
