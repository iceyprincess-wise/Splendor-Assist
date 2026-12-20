package com.assistant

import com.assistant.runtime.RuntimeEntity
import kotlin.math.*

/*
 * Opponent pass-lane interception (queue item 11, F3) — pure.
 *
 * The mirror of DefenderInterceptionPredictionEngine with the teams
 * swapped: THAT engine scores OPPONENT interceptors on OUR passing
 * lanes (offensive risk — which of our passes the opponent cuts). This
 * one scores OUR controlled defender on the OPPONENT's lanes (carrier
 * -> each opponent receiver at his predicted position), so the
 * defender pre-moves to where the opponent's pass is GOING before it
 * is played — the don't-wait anticipation, including through-pass
 * lanes: a receiver running into space behind our line has a predicted
 * position there, and his lane IS the through lane. No separate
 * through-lane analysis is needed.
 *
 * The geometry is the existing engine's, reused exactly (projection
 * onto the lane, closest point, ball time vs defender time, risk
 * mapping); only the teams and the inputs change. Two deliberate
 * differences, both documented here, not hidden:
 *   - NO lane.pressure blend: no measured pressure signal exists for
 *     opponent lanes, so the risk is the raw time-difference risk
 *     (the existing engine blends risk x 0.75 + lane.pressure x 0.25).
 *   - NO +0.25f velocity nudge on the intercept point: that nudge is
 *     0.25 px/frame (a quarter-frame, sub-pixel per frame at 20 fps);
 *     omitting it changes nothing measurable.
 *
 * The controlled defender is the gate: the engine evaluates reachability
 * FOR HIM (the app drives one player; sending him on another man's run
 * is a worse run). The contributor additionally requires him to be the
 * nearest user player to the intercept point — "the nearest player
 * intercepts it".
 */
object OpponentPassLaneEngine {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "OpponentPassLaneEngine",
        maxFrameAgeMs = 120L,
        maxComputeBudgetMs = 2f
    )

    // The same physical estimates DefenderInterceptionPredictionEngine
    // uses. Its constants are ESTIMATES, accuracy UNVERIFIED (6d note)
    // — reused here, never re-tuned: average pass velocity, defender
    // sprint velocity, reaction latency, safe pass buffer.
    const val ESTIMATED_BALL_SPEED_PX_PER_SEC = 1450f
    const val DEFENDER_MAX_SPEED_PX_PER_SEC = 420f
    const val DEFENDER_REACTION_LATENCY_SEC = 0.12f
    const val SAFE_PASS_BUFFER_SEC = 0.08f

    // Receiver prediction horizon: 0.3 s = 6 frames at the 20 fps
    // processed rate — the repo's prediction horizon (MotionTracker's
    // LOOK_AHEAD_FRAMES = 6f), expressed in seconds because the receiver
    // velocity is per-second.
    const val RECEIVER_PREDICTION_SEC = 0.3f

    // Risk threshold — the existing engine's predictedIntercept bar.
    const val INTERCEPT_RISK_THRESHOLD = 0.50f

    // LIGHTWEIGHT-2E (vision upgrade 2): opponent-intent weight.
    // 0f = today's behaviour (intent scored but never changes a
    // decision). Set > 0 only from on-device evidence. The intent
    // score itself is always computed (cheap, pure) so the
    // DefenderInterceptionPredictionEngine can read it whenever.
    // Opponent-intent blend weight: actively prioritizes lanes matching
    // carrier heading and receiver run direction alongside intercept risk.
    @Volatile var intentWeight: Float = 0.25f

    // The alignment bonus applies only when the defender is really
    // moving: scaled proportionally with captureWidth inside analyze().
    const val MOVING_SPEED_PX_PER_SEC = 200f

    const val REACHABLE_RISK_THRESHOLD = 0.78f

    data class LaneIntercept(
        val receiverId: Int,
        val interceptX: Float,
        val interceptY: Float,
        val risk: Float,
        val predictedIntercept: Boolean,
        val reachable: Boolean,
        val defenderTimeSec: Float,
        val ballTimeSec: Float,
        val intentScore: Float = 0f
    )

    fun predictTarget(lanes: List<LaneIntercept>): Pair<Int, Float>? {
        val best = lanes.maxByOrNull { it.intentScore } ?: return null
        if (best.intentScore <= 0f) return null
        return Pair(best.receiverId, best.intentScore)
    }

    fun analyze(
        carrierX: Float, carrierY: Float,
        receivers: List<RuntimeEntity>,
        defender: RuntimeEntity,
        carrierHeadingRadians: Float? = null,
        captureWidth: Float = 1600f
    ): List<LaneIntercept> {
        if (receivers.isEmpty()) return emptyList()
        // Speeds were calibrated in 1600px screen space; scale proportionally to
        // captureWidth (e.g. 640px -> 0.4x) so 640x288 capture coordinates are
        // evaluated in physical pitch time rather than 2.5x inflated speeds.
        val speedScale = (if (captureWidth.isFinite() && captureWidth > 0f) captureWidth / 1600f else 1f)
            .coerceIn(0.25f, 1.5f)
        val ballSpeed = ESTIMATED_BALL_SPEED_PX_PER_SEC * speedScale
        val defSpeed = DEFENDER_MAX_SPEED_PX_PER_SEC * speedScale
        val movingSpeed = MOVING_SPEED_PX_PER_SEC * speedScale
        // Single-budget de-stacked lead via AntiLatencyHub (never double-leads FrameAssembler).
        val pulseLeadSec = antiLatency.computeLeadSeconds()
        val predictionSec = RECEIVER_PREDICTION_SEC + pulseLeadSec

        val result = ArrayList<LaneIntercept>(receivers.size)
        for (receiver in receivers) {
            val predX = receiver.x + receiver.velocityXPerSecond * predictionSec
            val predY = receiver.y + receiver.velocityYPerSecond * predictionSec
            val laneDx = predX - carrierX
            val laneDy = predY - carrierY
            val laneDistance = hypot(laneDx.toDouble(), laneDy.toDouble()).toFloat()
            if (laneDistance <= 0f) continue

            val pdX = defender.x - carrierX
            val pdY = defender.y - carrierY
            val dotProduct = (pdX * laneDx) + (pdY * laneDy)
            val projectionFactor = (dotProduct / (laneDistance * laneDistance)).coerceIn(0f, 1f)
            val closestPointX = carrierX + (projectionFactor * laneDx)
            val closestPointY = carrierY + (projectionFactor * laneDy)
            val ballTravelDistance = projectionFactor * laneDistance
            val distToIntercept = hypot(
                (closestPointX - defender.x).toDouble(),
                (closestPointY - defender.y).toDouble()
            ).toFloat()

            val timeForBallToReachC = ballTravelDistance / ballSpeed

            var directionAlignmentBonus = 0f
            if (distToIntercept > 0f) {
                val velMagnitude = hypot(
                    defender.velocityXPerSecond.toDouble(),
                    defender.velocityYPerSecond.toDouble()
                ).toFloat()
                if (velMagnitude > movingSpeed) {
                    val alignment = ((defender.velocityXPerSecond * (closestPointX - defender.x)) +
                        (defender.velocityYPerSecond * (closestPointY - defender.y))) /
                        (velMagnitude * distToIntercept)
                    directionAlignmentBonus = (alignment * 0.15f).coerceIn(-0.1f, 0.2f)
                }
            }

            val defenderTimeToC = (distToIntercept / defSpeed) +
                DEFENDER_REACTION_LATENCY_SEC - directionAlignmentBonus
            val timeDifference = timeForBallToReachC - defenderTimeToC
            val risk = when {
                timeDifference >= SAFE_PASS_BUFFER_SEC -> 1.0f
                timeDifference < -0.8f -> 0.0f
                else -> ((timeDifference + 0.8f) / (SAFE_PASS_BUFFER_SEC + 0.8f)).coerceIn(0.0f, 1.0f)
            }

            val laneUx = laneDx / laneDistance
            val laneUy = laneDy / laneDistance
            val headingTerm = if (carrierHeadingRadians != null) {
                val hDot = (kotlin.math.cos(carrierHeadingRadians.toDouble()).toFloat() * laneUx +
                    kotlin.math.sin(carrierHeadingRadians.toDouble()).toFloat() * laneUy)
                ((hDot + 1f) / 2f).coerceIn(0f, 1f)
            } else 0.5f
            val recvSpeed = hypot(receiver.velocityXPerSecond.toDouble(), receiver.velocityYPerSecond.toDouble()).toFloat()
            val runTerm = if (recvSpeed > 1f) {
                val rDot = ((receiver.velocityXPerSecond * laneUx + receiver.velocityYPerSecond * laneUy) / recvSpeed)
                ((rDot + 1f) / 2f).coerceIn(0f, 1f)
            } else 0f
            val intentScore = (0.5f * headingTerm + 0.3f * runTerm + 0.2f * (1f - risk)).coerceIn(0f, 1f)

            result.add(
                LaneIntercept(
                    receiverId = receiver.id,
                    interceptX = closestPointX,
                    interceptY = closestPointY,
                    risk = risk,
                    predictedIntercept = risk >= INTERCEPT_RISK_THRESHOLD,
                    reachable = risk >= REACHABLE_RISK_THRESHOLD,
                    defenderTimeSec = defenderTimeToC,
                    ballTimeSec = timeForBallToReachC,
                    intentScore = intentScore
                )
            )
        }
        val w = intentWeight.coerceIn(0f, 0.5f)
        result.sortWith(
            compareByDescending<LaneIntercept> { it.risk * (1f - w) + it.intentScore * w }
                .thenBy { it.defenderTimeSec }
        )
        return result
    }
}
