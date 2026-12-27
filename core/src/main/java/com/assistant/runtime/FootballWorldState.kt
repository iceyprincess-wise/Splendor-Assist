package com.assistant.runtime

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Externally inferred observable football action phase.
 *
 * IMPORTANT: Splendor-Assist operates strictly outside eFootball's process via
 * standard Android APIs. These phases are inferred from visual tracking,
 * possession transitions, user input signals, and confirmed dispatch timestamps.
 * They are NEVER private eFootball or Unreal Engine animation-state variables.
 */
enum class ActionPhase {
    UNKNOWN,
    READY,
    APPROACH,
    PREPARATION,
    CONTACT_WINDOW,
    EXECUTION,
    FOLLOW_THROUGH,
    RECOVERY,
    COOLDOWN
}

/**
 * Standardized lifecycle state for registered engines and contributors.
 */
enum class EngineLifecycleState {
    INIT,
    READY,
    ACTIVE,
    DEGRADED,
    SUSPENDED,
    STOPPED,
    FAILED
}

/**
 * Unified external action-intent taxonomy shared by gameplay contributors
 * beneath the common FootballWorldState -> ActionIntent -> EngineContribution flow.
 */
enum class ActionIntentType {
    NONE,
    MOVE,
    RECEIVE,
    FIRST_TOUCH,
    DRIBBLE,
    PROTECT_BALL,
    TURN,
    POSTURE_OPEN,
    PASS,
    THROUGH_PASS,
    CROSS,
    SHOT,
    CLEAR,
    PRESS,
    TRACK,
    INTERCEPT,
    TACKLE,
    BLOCK,
    SWITCH_PLAYER,
    GK_ACTION,
    RECOVER
}

/** Canonical externally observed ball kinematics. */
data class BallWorldState(
    val x: Float,
    val y: Float,
    val vxPerSec: Float,
    val vyPerSec: Float,
    val speedPxPerSec: Float,
    val axPerSecSq: Float,
    val ayPerSecSq: Float,
    val visible: Boolean,
    val confidence: Float
)

/** Canonical externally estimated state for the controlled ball-carrier or defender. */
data class ControlledPlayerState(
    val id: Int?,
    val x: Float,
    val y: Float,
    val vxPerSec: Float,
    val vyPerSec: Float,
    val speedPxPerSec: Float,
    val axPerSecSq: Float,
    val ayPerSecSq: Float,
    val headingRad: Float,
    val hasReliableHeading: Boolean,
    val ballDistancePx: Float,
    val ballClosingSpeedPxPerSec: Float,
    val possessionConfidence: Float,
    val pressure: Float,
    val nearestOpponentDistPx: Float,
    val nearestOpponentId: Int?,
    val nearestTeammateDistPx: Float,
    val nearestTeammateId: Int?,
    val actionPhase: ActionPhase,
    val actionPhaseConfidence: Float
)

/** Canonical goal geometry and goalkeeper sighting derived from the current frame. */
data class GoalWorldState(
    val detected: Boolean,
    val leftX: Float,
    val rightX: Float,
    val topY: Float,
    val bottomY: Float,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val confidence: Float,
    val goalkeeperVisible: Boolean,
    val goalkeeperX: Float,
    val goalkeeperY: Float,
    val inAttackDirection: Boolean
)

/** Atomic pass-target validity contract (eliminates independent X/Y fallback bugs). */
data class PassTargetWorldState(
    val valid: Boolean,
    val targetX: Float,
    val targetY: Float,
    val receiverId: Int?,
    val viableLaneCount: Int,
    val bestLaneConfidence: Float
)

/** External Smart Assist interaction context for the current frame. */
data class SmartAssistContext(
    val enabled: Boolean,
    val assistModeName: String,
    val touchAuthorized: Boolean,
    val authorizationLeg: String,
    val physicalFingerDown: Boolean,
    val userIntentMask: Int,
    val userIntentDirection: UserIntentDirection?,
    val userPressingPass: Boolean,
    val userPressingShoot: Boolean,
    val passJustRequested: Boolean,
    val shootJustRequested: Boolean,
    val preferredMinimumInput: Boolean = true
)

/** Explicit separation of timing domains (capture vs measured delta vs game tick vs display). */
data class TimingDomainSnapshot(
    val capturedAtNanos: Long,
    val assembledAtMs: Long,
    val frameAgeMs: Long,
    val measuredDeltaMs: Long,
    val captureTargetFps: Int,
    val estimatedGameTickMs: Float,
    val displayRefreshHz: Float
)

/**
 * Unified canonical external football world state assembled once per frame
 * as the single source of truth for gameplay contributors.
 */
data class FootballWorldState(
    val frameId: Long,
    val trusted: Boolean,
    val hasBall: Boolean,
    val attackDirection: Int,
    val captureWidth: Float,
    val captureHeight: Float,
    val ball: BallWorldState,
    val controlledPlayer: ControlledPlayerState?,
    val goal: GoalWorldState,
    val passTarget: PassTargetWorldState,
    val smartAssist: SmartAssistContext,
    val timing: TimingDomainSnapshot,
    val confidence: Float,
    val defenderDensity: Float,
    val isDashing: Boolean
)

/**
 * Common semantic intent output emitted by upgraded gameplay engines before
 * bridging onto the existing ConAIEngine / EngineContribution execution contract.
 */
data class ActionIntent(
    val intent: ActionIntentType,
    val actionClass: ActionClass,
    val sourceEngine: String,
    val confidence: Float,
    val urgency: Float,
    val authority: Float,
    val targetX: Float,
    val targetY: Float,
    val durationHintMs: Long,
    val controlSlot: Int = 0,
    val aimOriginX: Float? = null,
    val aimOriginY: Float? = null,
    val aimEntityId: Int? = null,
    val targetEntityId: Int? = null,
    val mode: PassMode = PassMode.DIRECT_TO_TARGET,
    val barge: Boolean = false,
    val defenseMode: DefenseMode = DefenseMode.HOLD,
    val latencyCompensated: Boolean = false,
    val actionPhase: ActionPhase = ActionPhase.UNKNOWN,
    val expectedEffect: String = ""
) {
    fun toContribution(): EngineContribution = EngineContribution(
        engine = sourceEngine,
        actionClass = actionClass,
        targetX = targetX,
        targetY = targetY,
        authority = authority,
        confidence = confidence,
        durationHintMs = durationHintMs,
        controlSlot = controlSlot,
        aimOriginX = aimOriginX,
        aimOriginY = aimOriginY,
        aimEntityId = aimEntityId,
        targetEntityId = targetEntityId,
        mode = mode,
        barge = barge,
        defenseMode = defenseMode,
        latencyCompensated = latencyCompensated
    )
}

/** Immutable snapshot of one engine's 5-stage execution telemetry funnel. */
data class EngineFunnelSnapshot(
    val engine: String,
    val contributed: Long = 0L,
    val arbitrated: Long = 0L,
    val authorized: Long = 0L,
    val routed: Long = 0L,
    val dispatched: Long = 0L,
    val blocked: Long = 0L,
    val blockedNoTouch: Long = 0L,
    val blockedIntentHeld: Long = 0L,
    val blockedIntentOpposed: Long = 0L,
    val blockedCooldown: Long = 0L,
    val blockedChooseNull: Long = 0L,
    val blockedBusOrBudget: Long = 0L,
    val blockedDispatch: Long = 0L,
    val effectConfirmed: Long = 0L,
    val effectFailed: Long = 0L,
    val lastBlockedReason: String = "none",
    val lastContributedMs: Long = 0L,
    val lastDispatchedMs: Long = 0L,
    val lifecycleState: EngineLifecycleState = EngineLifecycleState.READY
)

/**
 * Thread-safe per-engine 5-stage execution telemetry funnel:
 *   contributed -> arbitrated -> authorized -> routed/dispatched | blocked(reason) -> outcome
 *
 * Strictly distinguishes calculation ("contributed") from physical Android dispatch
 * ("dispatched") and observed visual effect ("effectConfirmed").
 */
object EngineExecutionTelemetry {
    private class FunnelCounters {
        val contributed = AtomicLong(0L)
        val arbitrated = AtomicLong(0L)
        val authorized = AtomicLong(0L)
        val routed = AtomicLong(0L)
        val dispatched = AtomicLong(0L)
        val blocked = AtomicLong(0L)
        val blockedNoTouch = AtomicLong(0L)
        val blockedIntentHeld = AtomicLong(0L)
        val blockedIntentOpposed = AtomicLong(0L)
        val blockedCooldown = AtomicLong(0L)
        val blockedChooseNull = AtomicLong(0L)
        val blockedBusOrBudget = AtomicLong(0L)
        val blockedDispatch = AtomicLong(0L)
        val effectConfirmed = AtomicLong(0L)
        val effectFailed = AtomicLong(0L)
        @Volatile var lastBlockedReason: String = "none"
        @Volatile var lastContributedMs: Long = 0L
        @Volatile var lastDispatchedMs: Long = 0L
    }

    private val perEngine = ConcurrentHashMap<String, FunnelCounters>()

    private fun countersFor(engine: String): FunnelCounters? {
        if (engine.isBlank()) return null
        return perEngine.computeIfAbsent(engine) { FunnelCounters() }
    }

    fun recordContributed(engine: String, nowMs: Long = System.currentTimeMillis()) {
        val c = countersFor(engine) ?: return
        c.contributed.incrementAndGet()
        c.lastContributedMs = nowMs
    }

    fun recordArbitrated(engine: String) {
        val c = countersFor(engine) ?: return
        c.arbitrated.incrementAndGet()
    }

    fun recordAuthorized(engine: String) {
        val c = countersFor(engine) ?: return
        c.authorized.incrementAndGet()
    }

    fun recordRouted(engine: String) {
        val c = countersFor(engine) ?: return
        c.routed.incrementAndGet()
    }

    fun recordDispatched(engine: String, nowMs: Long = System.currentTimeMillis()) {
        val c = countersFor(engine) ?: return
        c.dispatched.incrementAndGet()
        c.lastDispatchedMs = nowMs
    }

    fun recordBlocked(engine: String, reason: String) {
        val c = countersFor(engine) ?: return
        c.blocked.incrementAndGet()
        c.lastBlockedReason = reason.ifBlank { "unknown" }
        when {
            reason == "no-touch-move" || reason == "no-touch-auth" -> c.blockedNoTouch.incrementAndGet()
            reason == "intent-held" || reason == "user-pass-channel" -> c.blockedIntentHeld.incrementAndGet()
            reason == "intent-opposed" -> c.blockedIntentOpposed.incrementAndGet()
            reason == "reactive-cooldown" -> c.blockedCooldown.incrementAndGet()
            reason == "choose-null" -> c.blockedChooseNull.incrementAndGet()
            reason == "budget-deferred" ||
                reason == "budget-finger-down" ||
                reason == "budget-paced" ||
                reason == "dedup-drop" ||
                reason == "bus-rejected" ||
                reason == "bus-or-budget-rejected" -> c.blockedBusOrBudget.incrementAndGet()
            reason.startsWith("dispatch:") -> c.blockedDispatch.incrementAndGet()
        }
    }

    fun recordOutcome(engine: String, confirmed: Boolean) {
        val c = countersFor(engine) ?: return
        if (confirmed) c.effectConfirmed.incrementAndGet() else c.effectFailed.incrementAndGet()
    }

    private fun toSnapshot(engine: String, c: FunnelCounters?): EngineFunnelSnapshot {
        if (c == null) return EngineFunnelSnapshot(engine = engine)
        val contrib = c.contributed.get()
        val disp = c.dispatched.get()
        val blk = c.blocked.get()
        val lifecycle = when {
            disp > 0L || (contrib > 0L && blk == 0L) -> EngineLifecycleState.ACTIVE
            contrib > 0L && disp == 0L && blk > 0L -> EngineLifecycleState.DEGRADED
            else -> EngineLifecycleState.READY
        }
        return EngineFunnelSnapshot(
            engine = engine,
            contributed = contrib,
            arbitrated = c.arbitrated.get(),
            authorized = c.authorized.get(),
            routed = c.routed.get(),
            dispatched = disp,
            blocked = blk,
            blockedNoTouch = c.blockedNoTouch.get(),
            blockedIntentHeld = c.blockedIntentHeld.get(),
            blockedIntentOpposed = c.blockedIntentOpposed.get(),
            blockedCooldown = c.blockedCooldown.get(),
            blockedChooseNull = c.blockedChooseNull.get(),
            blockedBusOrBudget = c.blockedBusOrBudget.get(),
            blockedDispatch = c.blockedDispatch.get(),
            effectConfirmed = c.effectConfirmed.get(),
            effectFailed = c.effectFailed.get(),
            lastBlockedReason = c.lastBlockedReason,
            lastContributedMs = c.lastContributedMs,
            lastDispatchedMs = c.lastDispatchedMs,
            lifecycleState = lifecycle
        )
    }

    fun snapshotFor(engine: String): EngineFunnelSnapshot =
        toSnapshot(engine, perEngine[engine])

    fun allSnapshots(): Map<String, EngineFunnelSnapshot> {
        val out = HashMap<String, EngineFunnelSnapshot>(perEngine.size)
        for ((k, v) in perEngine) {
            out[k] = toSnapshot(k, v)
        }
        return out
    }

    fun summarySnapshot(): Map<String, String> {
        val out = HashMap<String, String>(perEngine.size)
        for ((k, v) in perEngine) {
            val s = toSnapshot(k, v)
            out[k] = "state=${s.lifecycleState} c=${s.contributed} a=${s.arbitrated} auth=${s.authorized} " +
                "r=${s.routed} d=${s.dispatched} blk=${s.blocked}(${s.lastBlockedReason}) " +
                "eff=${s.effectConfirmed}/${s.effectFailed}"
        }
        return out
    }

    fun reset() {
        perEngine.clear()
    }
}
