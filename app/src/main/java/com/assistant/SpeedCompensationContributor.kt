package com.assistant

import com.assistant.runtime.*
import com.assistant.runtime.ActionClass
import com.assistant.runtime.EngineCapability
import com.assistant.runtime.EngineContribution
import com.assistant.runtime.GameplayContributor
import com.assistant.runtime.RuntimeFrame
import kotlin.math.*
import kotlin.math.atan2

object SpeedCompensationContributor : GameplayContributor {
    override val engineName = "SpeedCompensation"
    override val capabilities = setOf(EngineCapability.MOVEMENT, EngineCapability.DEFENSE)

    override fun contribute(frame: RuntimeFrame): EngineContribution? {
        if (!frame.trusted) return null

        // distance: proxy from defenderDensity — high density = close threats
        val distance = ((1f - frame.defenderDensity) * 800f).coerceIn(0f, 1000f)
        // strength: how much pressure — scaled to 0..100
        val strength = (frame.defenderDensity * 100f).toInt().coerceIn(0, 100)
        // angle: derive from ball-to-pass-target vector; 0 when no lane
        val angle = if (frame.passTargetX > 0f || frame.passTargetY > 0f) {
            val dx = frame.passTargetX - frame.ballX
            val dy = frame.passTargetY - frame.ballY
            Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
        } else 0f

        val result = SpeedCompensationEngine.compensate(distance, angle, strength)

        // authority from executionBoost — max is 35.0 in engine
        val authority = (result.executionBoost / 35f).coerceIn(0f, 1f)

        // Target: toward pass lane when open, toward ball when defending
        val targetX = if (frame.hasBall && frame.passTargetX > 0f)
            frame.passTargetX else frame.ballX.coerceAtLeast(0f)
        val targetY = if (frame.hasBall && frame.passTargetY > 0f)
            frame.passTargetY else frame.ballY.coerceAtLeast(0f)

        return EngineContribution(
            engine = engineName,
            actionClass = if (frame.hasBall) ActionClass.MOVE else ActionClass.DEFEND,
            targetX = targetX,
            targetY = targetY,
            authority = authority,
            confidence = frame.confidence,
            durationHintMs = run {
                // LIGHTWEIGHT-2D: PerformanceTelemetryRegistry deleted —
                // the cross-process aggression channel died with it.
                // FilterEngine runs in the main process, SpeedComp in
                // :survival, and a direct field read is impossible
                // (FilterEngine.start refuses non-main processes).
                // Fixed 1.0f: the gameplay push is inert at 1.0x until a
                // gameplay-side signal drives it. The registry's own
                // no-file default was also 1.0f.
                val aggro = 1.0f
                val p = when {
                    // #138: the verdict/tier shortening branches are deleted
                    // the same way as the brake (#119). Thermal, battery,
                    // CHOKING/memory, input-lagging, SEIZURE and
                    // JITTERY/PRESSURE are all strain signals, not gameplay
                    // signals — shortening the gesture for them buys
                    // smoothness by weakening a gameplay engine (Ed's
                    // standing rule). Under strain alone the window now
                    // falls through to full strength (1.0x, or the 1.2x
                    // extremist branch). The shed sheds capture rate
                    // (#116), vision work (#115) and OCR/analytics (#118)
                    // instead. The bus snapshot + its seven local vals are
                    // deleted with the branches (now dead).
                    // #119 (gap 6): the shed brake is deliberately NOT read
                    // here. A live brake must never shorten a gesture (Ed's
                    // standing rule: never buy smoothness by weakening a
                    // gameplay engine). The brake's old shortening branches
                    // are deleted; under brake alone the window now falls
                    // through to full strength (1.0x, or the 1.2x extremist
                    // branch). The shed sheds capture rate (#116), vision
                    // work (#115) and OCR/analytics (#118) instead.
                    aggro > 1.5f -> 1.2f // EXTREMIST OVERRIDE: Force longer holds for guaranteed execution
                    else -> 1.0f
                }
                (30L * p).toLong().coerceIn(12L, if (aggro > 1.5f) 90L else 60L)
            }
        )
    }
}
