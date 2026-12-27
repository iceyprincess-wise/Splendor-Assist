package com.assistant.diagnostic

/**
 * ENGINE STATE CLASSIFIER — pure JVM, zero Android imports.
 *
 * Decides, from what the logger itself observes, whether an engine is
 * ACTIVE / IDLE / UNKNOWN. It never claims an engine ran: an engine is
 * ACTIVE only when its observed contribution changed (or a registry
 * timestamp, when one exists, is fresh). An engine that never
 * contributed is UNKNOWN — never ACTIVE. An engine whose contribution
 * is unchanged since the last poll is IDLE, with its last-act time kept.
 *
 * Known limitation (PROVEN by trace, live HEAD 3bebb7ce): EngineContribution
 * carries NO timestamp and GameplayEngineRegistry keeps per-engine counts
 * (`contributed`) and failures in private maps with no per-engine reader.
 * So two identical consecutive contributions look IDLE even if the engine
 * contributed twice, and per-engine counts/failures read UNKNOWN.
 * The `registryLastActMs` / `registryCount` parameters are the forward-
 * compatible slot for the minimal registry unblocker (see
 * ENGINE_LOGGER_REPORT.md): when the registry stamps last-act time and
 * exposes per-engine counts, the classifier uses them and the limitation
 * goes away — no redesign, no new log line in any engine.
 */
enum class EngineState { ACTIVE, IDLE, UNKNOWN }

/** Minimal observed shape of a contribution — plain values, no Android types.
 *
 * DETAIL LOCK (Ed, 2026-11-30 ~23:25 WAT — skeletal detail per event):
 * every field of EngineContribution (RuntimeFrame.kt, live HEAD 3bebb7ce)
 * is carried verbatim, so a row shows the engine's own truth: action,
 * target point, authority, confidence, duration hint, control slot, aim
 * origin, aim/receiver entity ids, pass mode, barge, defence mode.
 * mode/defenseMode are carried as Strings (PassMode/DefenseMode names)
 * so this file stays pure JVM with zero imports — the harness compiles
 * it standalone. New fields have defaults so older construction sites
 * keep compiling; EngineLogger always sets all of them from the live
 * contribution, so a default never masks live detail in production.
 *
 * DELIBERATELY ABSENT — cross angle: NO field holds it anywhere in the
 * contribution path. EngineContribution has no angle field;
 * CrossPrecisionResult is (crossX, crossY, confidence) only;
 * TrueCrossResult is (targetX, targetY, confidence, mode) only;
 * NativePorts.cross returns 3 floats (x, y, confidence). The angle is
 * derivable only from an origin (frame ballX/ballY) + the target point,
 * and the registry snapshot carries no frame. The smallest source is a
 * defaulted `angleDeg: Float? = null` on EngineContribution, set by
 * Cross/TrueCross contributors via atan2(target - ball) — a contract
 * change needing Ed's word, NOT built here. This file must never
 * fabricate an angle value.
 */
data class ObservedContribution(
    val engine: String,
    val action: String,
    val authority: Float,
    val confidence: Float,
    // Full skeletal detail, verbatim from EngineContribution. Defaults
    // keep older construction sites compiling; EngineLogger sets them all.
    val targetX: Float = 0f,
    val targetY: Float = 0f,
    val durationHintMs: Long = 0L,
    val controlSlot: Int = 0,
    val aimOriginX: Float? = null,
    val aimOriginY: Float? = null,
    val aimEntityId: Int? = null,
    val targetEntityId: Int? = null,
    val mode: String = "DIRECT_TO_TARGET",
    val barge: Boolean = false,
    val defenseMode: String = "HOLD"
) {
    // Same formula as EngineContribution.weight (RuntimeFrame.kt).
    val weight: Float get() = authority.coerceIn(0f, 1f) * confidence.coerceIn(0f, 1f)
}

/**
 * ENGINE LOG ROW — the locked row format, pure JVM so the harness tests
 * the exact bytes the logger writes.
 *
 * FORMAT LOCK (Ed, 2026-11-30 ~23:25 WAT): plain `.log` TXT, append-only,
 * one line per event, fixed fields in fixed order, grep-able like ADB
 * logcat output (`grep ENGINE engine.log`, `grep ' Cross ' engine.log`).
 * Markdown is REJECTED for this logger: a hot logger must not pay
 * render/parse cost, heading/bold markers per line, or escaping — plain
 * `key=value` fields are O(1) string appends, parseable with cut/awk,
 * and readable with no renderer. No `#`, no `**`, no backticks, no
 * table pipes anywhere in a row. A row never contains an angle field:
 * no source holds one (see ObservedContribution KDoc) — fabricating
 * it would be a lie, not detail.
 *
 * Row: ENGINE <HH:mm:ss.SSS> <name> <STATE> lastAct=<age|never>
 *   action=<ACTION> tgt=<x>,<y> auth=<a> conf=<c> dur=<ms>ms
 *   mode=<MODE> recv=<id|-> aim=<x>,<y>|-> aimEnt=<id|-> slot=<n> barge=<bool>
 *   def=<MODE> weight=<w> [credit=<v>] count=UNKNOWN failures=UNKNOWN
 * UNKNOWN rows (no contribution yet) carry no action fields.
 */
object EngineLogRow {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "EngineLogRow")
    fun format(
        ts: String,
        name: String,
        state: EngineState,
        lastActAgeMs: Long?,
        c: ObservedContribution?,
        credit: String?,
        count: Long? = null,
        failures: Long? = null,
        funnel: com.assistant.runtime.EngineFunnelSnapshot? = null
    ): String {
        val sb = StringBuilder()
        sb.append("ENGINE ").append(ts).append(' ').append(name).append(' ').append(state)
            .append(" lastAct=").append(if (lastActAgeMs == null || lastActAgeMs < 0L) "never" else "${lastActAgeMs}ms")
        if (c != null) {
            sb.append(" action=").append(c.action)
                .append(" tgt=").append(c.targetX).append(',').append(c.targetY)
                .append(" auth=").append(c.authority)
                .append(" conf=").append(c.confidence)
                .append(" dur=").append(c.durationHintMs).append("ms")
                .append(" mode=").append(c.mode)
                .append(" recv=").append(c.targetEntityId?.toString() ?: "-")
                .append(" aim=").append(
                    if (c.aimOriginX != null && c.aimOriginY != null) "${c.aimOriginX},${c.aimOriginY}" else "-,-"
                )
                .append(" aimEnt=").append(c.aimEntityId?.toString() ?: "-")
                .append(" slot=").append(c.controlSlot)
                .append(" barge=").append(c.barge)
                .append(" def=").append(c.defenseMode)
                .append(" weight=").append(c.weight)
            if (credit != null) sb.append(" credit=").append(credit)
        }
        sb.append(" count=").append(count?.toString() ?: "UNKNOWN")
            .append(" failures=").append(failures?.toString() ?: "UNKNOWN")
        if (funnel != null) {
            sb.append(" arb=").append(funnel.arbitrated)
                .append(" auth=").append(funnel.authorized)
                .append(" disp=").append(funnel.dispatched)
                .append(" blk=").append(funnel.blocked)
                .append(" eff=").append(funnel.effectConfirmed)
            if (funnel.blocked > 0L) {
                sb.append(" blkReason=").append(funnel.lastBlockedReason)
            }
        }
        return sb.toString()
    }
}

object EngineStateClassifier {

    /** An engine is ACTIVE only if it acted within this window. */
    const val ACTIVE_WINDOW_MS = 10_000L

    /**
     * @param prev contribution seen at the previous poll, null if never seen.
     * @param cur contribution seen at this poll, null if the engine never contributed.
     * @param nowMs poll wall time (System.currentTimeMillis()).
     * @param lastActMs last time THIS logger saw the engine act (0 = never).
     * @param registryLastActMs registry-stamped last-act time, null when the
     *        registry does not stamp one (today: always null).
     * @return (state, newLastActMs). newLastActMs is lastActMs unless the
     *         engine is observed acting now.
     */
    fun classify(
        prev: ObservedContribution?,
        cur: ObservedContribution?,
        nowMs: Long,
        lastActMs: Long,
        registryLastActMs: Long? = null
    ): Pair<EngineState, Long> {
        if (cur == null) return EngineState.UNKNOWN to lastActMs
        if (registryLastActMs != null) {
            return if (nowMs - registryLastActMs <= ACTIVE_WINDOW_MS) {
                EngineState.ACTIVE to registryLastActMs
            } else {
                EngineState.IDLE to registryLastActMs
            }
        }
        if (prev == null) return EngineState.ACTIVE to nowMs
        if (cur != prev) return EngineState.ACTIVE to nowMs
        return EngineState.IDLE to lastActMs
    }
}
