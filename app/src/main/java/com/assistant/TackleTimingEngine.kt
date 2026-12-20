package com.assistant

import com.assistant.runtime.RuntimeFrame
import kotlin.math.hypot

/**
 * G-K — Tackle Timing (engine-ideas §4).
 *
 * Gap (absence PROVEN, repo map G5): no tackle timing — the press had
 * no tackle moment. "tackl": 4 files, mentions only.
 *
 * Per the standing rule (wire rather than delete): ShieldAssistEngine
 * was traced first. It holds shield/body-positioning logic only
 * (shieldAngle, shouldEngageShield, shieldHoldDuration) — NO tackle
 * trigger, NO tackle moment. So a new engine is built, as the spec
 * allows ("only build new if it does not [hold the tackle logic]").
 *
 * Window (pure, from the frame): the nearest teammate to the ball
 * (the presser) is inside the tackle radius of the carrier AND the
 * ball is carrier-paced (not a struck ball — a ball moving faster
 * than the struck-ball floor cannot be tackled, only chased) AND the
 * presser is closing (velocity toward the ball > 0). Quality in
 * [0, 1] rises as the presser gets closer. Caller: BallPressContributor
 * (per the spec) — an open window lifts its authority toward 0.9 and
 * shortens its duration hint, so the press becomes a tackle at the
 * right moment instead of a jog at the carrier.
 */
data class TackleWindow(
    val open: Boolean,
    /** 0..1, 1 = on top of the carrier. */
    val quality: Float,
    val presserId: Int?,
    /**
     * D2/D14 — BEATEN: true when this presser lost the duel vs this
     * carrier and is inside the cooldown. The window is closed AND the
     * contributor must NOT fall back to a base press — it must return
     * null so the frame falls through to the cover/recovery path.
     */
    val beaten: Boolean = false
)

/**
 * D2/D14 — shared beaten-state tracker for every presser in this
 * slice (TackleTiming, Beast, Barge — and BodyWeight via Beast).
 * One duel = one presser vs one carrier (ownerId). An attempt is
 * recorded when a window is open (the contributor offers — the only
 * callers of these windows are the contributors, so an open window
 * IS the press being driven at the ball). The duel is LOST when the
 * ball is not won AND the presser stops closing (stall) or the duel
 * drags on (max frames): the carrier still has it, the presser is
 * beaten. While beaten the presser must NOT re-offer through ANY
 * window in this slice — the map is keyed by (presserId, ownerId),
 * so a new carrier (owner change) is a new duel, and winning the
 * ball (hasBall) wipes everything.
 *
 * Numbers (20 fps processed rate, 1 frame = 50 ms):
 * - STALL_FRAMES = 3 (150 ms without closing > 1 px -> beaten)
 * - MAX_DUEL_FRAMES = 8 (400 ms in the window without winning -> beaten)
 * - COOLDOWN_FRAMES = 4 (200 ms of no re-offer for that presser vs that carrier)
 *
 * Contract for the marking builder's PRESSURE_CALL actuation: call
 * [noteAttempt] on every frame a pressure burst is live for a
 * presser (same call the windows make) — the same stall/max rules
 * then judge the burst by owner continuity, and a beaten presser
 * cannot re-offer a tackle either. Idempotent per frameId: several
 * windows may note the same frame (Beast is called twice via
 * BodyWeight) and it counts once.
 */
object BeatenPresserTracker {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "BeatenPresserTracker")
    const val STALL_FRAMES = 3
    const val MAX_DUEL_FRAMES = 8
    const val COOLDOWN_FRAMES = 4
    const val CLOSE_EPSILON_PX = 1f

    private data class Duel(
        val presserId: Int, val ownerId: Int?,
        var frames: Int, var stallFrames: Int,
        var lastDist: Float, var lastFrameId: Long
    )
    private data class Beaten(val presserId: Int, val ownerId: Int?, val untilFrameId: Long)

    @Volatile private var duel: Duel? = null
    @Volatile private var beaten: Beaten? = null

    fun reset() {
        duel = null
        beaten = null
    }

    /** True while this presser is beaten vs this frame's carrier. */
    fun isBeaten(frame: RuntimeFrame, presserId: Int): Boolean {
        if (frame.hasBall) {
            reset()
            return false
        }
        val b = beaten ?: return false
        if (b.presserId != presserId || b.ownerId != frame.ownerId) return false
        if (frame.frameId >= b.untilFrameId) {
            beaten = null
            return false
        }
        return true
    }

    /** Record one frame of a live duel. Call only when the window/burst is open. */
    fun noteAttempt(frame: RuntimeFrame, presserId: Int, dist: Float) {
        if (frame.hasBall) {
            reset()
            return
        }
        val cur = duel
        if (cur != null && cur.presserId == presserId && cur.ownerId == frame.ownerId) {
            if (frame.frameId == cur.lastFrameId) return // same frame, already noted
            if (frame.frameId < cur.lastFrameId) {
                reset()
                return
            }
            cur.frames++
            if (dist < cur.lastDist - CLOSE_EPSILON_PX) cur.stallFrames = 0
            else cur.stallFrames++
            cur.lastDist = dist
            cur.lastFrameId = frame.frameId
        } else {
            duel = Duel(presserId, frame.ownerId, 1, 0, dist, frame.frameId)
            return
        }
        val d = duel ?: return
        if (d.stallFrames >= STALL_FRAMES || d.frames >= MAX_DUEL_FRAMES) {
            beaten = Beaten(presserId, frame.ownerId, frame.frameId + COOLDOWN_FRAMES)
            duel = null
        }
    }
}

object TackleTimingEngine {

    /** Inside this, the presser can reach the ball. */
    const val TACKLE_RADIUS_FRACTION_OF_HEIGHT = 0.09f
    /** Above this ball speed the ball is struck, not carried. */
    const val STRUCK_BALL_SPEED_PX_PER_S = 150f
    /** NEXT-FIX (2026-11-29): closing epsilon (px/s). A stationary
     * presser next to a stationary ball scores closing exactly 0.0 —
     * the old gate (closing <= 0) blocked it. closing >= -epsilon
     * counts as closing; only a presser genuinely moving away
     * (closing < -0.5) closes the window. */
    const val CLOSING_EPSILON_PX_PER_S = 0.5f

    // FOLLOW-UP (2026-11-29): same as Beast — the close reason was
    // discarded. Throttled log, one line per 5 s. No gate changed.
    // Only the two gates Beast cannot already measure are logged
    // here (ball-struck, not-closing); radius/beaten share Beast's
    // inputs on the same frame, so Beast's log covers them.
    @Volatile private var lastClosedLogMs = 0L

    private fun logClosedThrottled(reason: String, ballSpeed: Float, dist: Float, closing: Float) {
        val now = System.currentTimeMillis()
        if (now - lastClosedLogMs >= 5_000L) {
            lastClosedLogMs = now
            try {
                com.assistant.diagnostic.RuntimeLogger.log(
                    "TACKLE-CLOSED reason=$reason ballSpeed=$ballSpeed dist=$dist closing=$closing",
                    "TACKLE"
                )
            } catch (_: Throwable) { }
        }
    }

    fun window(frame: RuntimeFrame): TackleWindow {
        val closed = TackleWindow(false, 0f, null)
        if (!frame.trusted || frame.hasBall) return closed
        if (frame.captureWidth <= 0f || frame.captureHeight <= 0f) return closed
        val ballSpeed = hypot(frame.ballVelocityXPerSecond, frame.ballVelocityYPerSecond)
        if (!ballSpeed.isFinite() || ballSpeed > STRUCK_BALL_SPEED_PX_PER_S) {
            logClosedThrottled("ball-struck", ballSpeed, Float.NaN, Float.NaN)
            return closed
        }
        val teammates = frame.entities.filter { it.teammate }
        if (teammates.isEmpty()) return closed
        val radius = TACKLE_RADIUS_FRACTION_OF_HEIGHT * frame.captureHeight
        val presser = teammates.minByOrNull { t -> hypot(t.x - frame.ballX, t.y - frame.ballY) }
            ?: return closed
        val dist = hypot(presser.x - frame.ballX, presser.y - frame.ballY)
        // D2/D14: a beaten presser does not re-offer — not even as a
        // tackle-lift. The contributor reads .beaten and returns null.
        if (BeatenPresserTracker.isBeaten(frame, presser.id)) {
            return TackleWindow(false, 0f, presser.id, beaten = true)
        }
        if (dist > radius) return closed
        // Closing: the presser's velocity has a component toward the ball.
        val dx = frame.ballX - presser.x
        val dy = frame.ballY - presser.y
        val d = hypot(dx, dy).coerceAtLeast(1f)
        val closing = (presser.velocityXPerSecond * dx / d +
            presser.velocityYPerSecond * dy / d)
        // NEXT-FIX (2026-11-29): see CLOSING_EPSILON_PX_PER_S — a
        // stationary presser next to a stationary ball (closing 0.0)
        // is in position; only a presser moving away closes it.
        if (closing < -CLOSING_EPSILON_PX_PER_S) {
            logClosedThrottled("not-closing", ballSpeed, dist, closing)
            return closed
        }
        val quality = (1f - dist / radius).coerceIn(0f, 1f)
        // D2/D14: the window is open, so the contributor will offer —
        // record this frame of the duel (win/loss judged by owner
        // continuity on the following frames).
        BeatenPresserTracker.noteAttempt(frame, presser.id, dist)
        return TackleWindow(true, quality, presser.id)
    }
}
