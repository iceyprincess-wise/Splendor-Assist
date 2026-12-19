package com.assistant






































import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor

import com.assistant.runtime.RuntimeFrame




















import kotlin.math.*




























object BuildUpPressContributor : GameplayContributor {
    override val engineName   = "BuildUpPress"
    override val capabilities = setOf(EngineCapability.DEFENSE)
    override val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "BuildUpPress",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f,
        allowDurationStretch = true
    )

    override fun fastGate(frame: RuntimeFrame): Boolean =
        frame.trusted && !frame.hasBall && NativeBridge.isNativeReady()

    // Fix 11 (#143): the per-call FloatArray(4) is a reused field buffer.
    // Safe on both counts: contribute() runs only inside
    // RuntimeDecisionLoop.onFrame(), which is @Synchronized with a single
    // caller (OverlayService:853), so no two threads can share the buffer;
    // and fill(0f) before the native call preserves the No68-I-D16
    // stale-hole closure — the C code can early-return without writing
    // (native_gameplay_compute.c), and a fresh zeroed buffer read [0] = 0.
    // (No68-I-D16 made it a per-call local for exactly that stale hole;
    // the zeroing below keeps the closure without the allocation.)
    private val nativeBuffer = FloatArray(4)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        // No68-I-D15: `nativeLoaded` can be false while the native library is
        // loaded (preprocess can be marked unavailable without
        // clearing `nativeReady`), which used to silence this contributor
        // while KickingPosture (isNativeReady-gated) kept working.
        if (!NativeBridge.isNativeReady()) return null

        // No68-I-D17 / No68-I-D18: this contributor was strictly dominated by
        // InstantIntercept — identical native firing gates, authority 1.0,
        // same action/confidence, later registration — so it could never win
        // arbitration, and it never read its namesake detector. It now fires
        // ONLY on frames where a build-up is actually recognised; the
        // detector is the router, and InstantIntercept defers on those same
        // frames, so exactly one press owns each frame. If the world store
        // is unreadable the press is left to InstantIntercept (safe side).
        val buildUp = try { Phase3WorldStateStore.current().buildUpRecognitionResult } catch (_: Throwable) { null }
        if (buildUp?.detected != true) return null

        val ownership = try { Phase3WorldStateStore.current().ownership } catch(_:Throwable) { com.assistant.BallOwnershipResult(false) }
        val owner = ownership.owner

        // Fix 11 (#143): reused field buffer, zeroed before the call (see
        // the field comment — the zeroing is what keeps No68-I-D16 closed).
        nativeBuffer.fill(0f)
        NativeBridge.nativeBuildUpPressCompute(
            frame.hasBall,
            frame.trusted,
            frame.confidence,
            ownership.hasOwner,
            owner?.x ?: 0f,
            owner?.y ?: 0f,
            owner?.isUserTeam ?: false,
            frame.ballX,
            frame.ballY,
            // No68-I-D20: the C code used to clamp to a hardcoded 1650x720.
            // Pass the real capture dimensions instead.
            com.assistant.vision.CameraProfile.captureWidthOrFallback(),
            com.assistant.vision.CameraProfile.captureHeightOrFallback(),
            nativeBuffer
        )

        if (nativeBuffer[0] <= 0.5f) return null
        // No68-I-D21: native_gameplay_compute.c does no finite-input check
        // (contrast native_kicking_posture.c's splendor_finite). A NaN target
        // would only be dropped later by the registry; reject it here.
        if (!nativeBuffer[1].isFinite() || !nativeBuffer[2].isFinite() || !nativeBuffer[3].isFinite()) return null

        return EngineContribution(engineName, ActionClass.DEFEND,
            nativeBuffer[1], nativeBuffer[2], nativeBuffer[3], frame.confidence, 20L)
    }
}

/* ========
CrossContributor
======== */
