package com.assistant









import android.content.Context

import android.content.SharedPreferences
import androidx.core.content.edit
















import com.assistant.diagnostic.RuntimeLogger









import com.assistant.runtime.*





import com.assistant.runtime.RuntimeFrame


















import java.util.concurrent.atomic.AtomicLong

import kotlin.math.*
























import kotlinx.coroutines.isActive



object CaptaincySkillEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "CaptaincySkillEngine")

    // Fatigue proxy: below this floor, fatigue is negligible, skip
    private const val FATIGUE_ACTIVATION_FLOOR = 0.20f

    // Team lift range
    private const val MIN_TEAM_LIFT   = 1.00f
    private const val MAX_TEAM_LIFT   = 1.15f


    // Composure gesture bonus range (ms)
    private const val MIN_COMPOSURE_MS = 0L
    private const val MAX_COMPOSURE_MS = 8L

    // Fatigue proxy component weights (sum = 1.0)
    private const val DENSITY_WEIGHT = 0.50f   // sustained defensive pressure
    private const val PANIC_WEIGHT   = 0.30f   // team at breaking point
    private const val VISION_WEIGHT  = 0.20f   // degraded decision quality

    private val activations = AtomicLong(0L)

    @Volatile private var lastFatigueProxy  = 0f
    @Volatile private var lastTeamLift      = MIN_TEAM_LIFT
    @Volatile private var lastComposureMs   = MIN_COMPOSURE_MS
    @Volatile private var captainDesignated = false
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var active            = false
    @Volatile private var lastUpdatedMs     = 0L

    // Item 16 Letter C (B1): the result used to carry two more fields.
    // Both are deleted, not wired: RuntimeDecisionLoop reads only
    // active / teamLiftFactor / composureBoostMs, and the same values
    // already reach the diagnostics screen via diagnostics() —
    // lastFatigueProxy is displayed there and the inspired flag is
    // derivable from lastTeamLift (>= 1.10). The locals are still
    // computed (the log line below uses them).
    data class CaptaincyResult(
        val active: Boolean,

        /**
         * Local gesture-duration scale [1.00, 1.15], applied by RuntimeDecisionLoop.
         * This policy does not measure or modify the game's fatigue attribute.
         */
        val teamLiftFactor: Float,

        /**
         * Additional gesture duration [0, 8] ms.
         * Captain-inspired teams make more deliberate, composed inputs.
         */
        val composureBoostMs: Long
    )

    fun evaluate(frame: RuntimeFrame): CaptaincyResult {
        if (!captainDesignated) return inert()
        if (!frame.trusted) {
            active         = false
            lastFatigueProxy = 0f
            lastTeamLift   = MIN_TEAM_LIFT
            lastComposureMs = MIN_COMPOSURE_MS
            return inert()
        }

        // ── Fatigue proxy ─────────────────────────────────────────────────
        // High defender density: team under sustained press → faster drain
        // Panic: team at breaking point → peak fatigue symptom
        // Low confidence: vision/decision quality degrading → fatigue indicator
        val densityComponent = frame.defenderDensity.coerceIn(0f, 1f) * DENSITY_WEIGHT
        val panicComponent   = if (frame.panic) PANIC_WEIGHT else 0f
        val visionComponent  = (1f - frame.confidence.coerceIn(0f, 1f)) * VISION_WEIGHT

        val fatigueProxy = (densityComponent + panicComponent + visionComponent)
            .coerceIn(0f, 1f)

        lastFatigueProxy = fatigueProxy

        if (fatigueProxy < FATIGUE_ACTIVATION_FLOOR) {
            active          = false
            lastTeamLift    = MIN_TEAM_LIFT
            lastComposureMs = MIN_COMPOSURE_MS
            return inert()
        }

        // ── Team lift ─────────────────────────────────────────────────────
        // Panic → fixed peak lift (captain most vocal in a crisis).
        // Otherwise → linear scale with fatigue above activation floor.
        val teamLiftFactor: Float = when {
            frame.panic -> MAX_TEAM_LIFT // SPLENDOR_P12_T2_LIFT: panic used to exceed the documented lift range (1.20 > MAX 1.15); capped.
            else -> {
                val normalized = ((fatigueProxy - FATIGUE_ACTIVATION_FLOOR) /
                    (1f - FATIGUE_ACTIVATION_FLOOR)).coerceIn(0f, 1f)
                (MIN_TEAM_LIFT + normalized * (MAX_TEAM_LIFT - MIN_TEAM_LIFT))
                    .coerceIn(MIN_TEAM_LIFT, MAX_TEAM_LIFT)
            }
        }

        // ── Composure bonus ───────────────────────────────────────────────
        // Tired teams rush; captain steadies them → more deliberate inputs.
        // Scales with fatigue proxy so the bonus grows as fatigue grows.
        val composureNorm  = ((fatigueProxy - FATIGUE_ACTIVATION_FLOOR) /
            (1f - FATIGUE_ACTIVATION_FLOOR)).coerceIn(0f, 1f)
        val composureBoostMs = (composureNorm * MAX_COMPOSURE_MS)
            .toLong().coerceIn(MIN_COMPOSURE_MS, MAX_COMPOSURE_MS)

        val squadInspired = teamLiftFactor >= 1.10f

        lastTeamLift    = teamLiftFactor
        lastComposureMs = composureBoostMs
        lastUpdatedMs   = System.currentTimeMillis()
        active          = true

        val count = activations.incrementAndGet()
        if (count % 30L == 0L) {
            RuntimeLogger.log(
                "CAPTAINCY ACTIVE: fatigue=%.2f lift=%.3f composure=+%dms inspired=%b #%d"
                    .format(fatigueProxy, teamLiftFactor, composureBoostMs, squadInspired, count),
                "CAPTAINCY"
            )
        }

        return CaptaincyResult(
            active           = true,
            teamLiftFactor   = teamLiftFactor,
            composureBoostMs = composureBoostMs
        )
    }

    fun setCaptainDesignated(enabled: Boolean) {
        captainDesignated = enabled
        try { prefs?.edit { putBoolean("captaincy_designated", enabled) } } catch (_: Throwable) {}
    }

    // V6 FIX (field bug: switch showed OFF while engine stayed ON).
    fun isDesignated(): Boolean = captainDesignated

    fun init(context: android.content.Context) {
        try {
            val p = context.applicationContext.getSharedPreferences("splendor_engine_toggles", 0)
            prefs = p
            captainDesignated = p.getBoolean("captaincy_designated", captainDesignated)
        } catch (_: Throwable) {}
    }

    // Item 16 Letter C (B1): isActive() deleted — zero callers, and its
    // value is already live via diagnostics()["active"], read by
    // GameplayRoomActivity, and via evaluate()'s CaptaincyResult.active,
    // read by RuntimeDecisionLoop. No live consumer needed a third copy.
    fun diagnostics(): Map<String, Any> = mapOf(
        "captainDesignated" to captainDesignated,
        "active"           to active,
        "activations"      to activations.get(),
        "lastFatigueProxy" to lastFatigueProxy,
        "lastTeamLift"     to lastTeamLift,
        "lastComposureMs"  to lastComposureMs,
        "lastUpdatedMs"    to lastUpdatedMs
    )

    private fun inert() = CaptaincyResult(
        active           = false,
        teamLiftFactor   = MIN_TEAM_LIFT,
        composureBoostMs = MIN_COMPOSURE_MS
    )

    fun reset() {
        activations.set(0L)
        lastFatigueProxy  = 0f
        lastTeamLift      = MIN_TEAM_LIFT
        lastComposureMs   = MIN_COMPOSURE_MS
        active            = false
        lastUpdatedMs     = 0L
    }
}

/* ========
CentralOverloadDetectionEngine
======== */
