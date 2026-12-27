package com.assistant.diagnostic

import com.assistant.EngineCreditStore
import com.assistant.runtime.GameplayEngineRegistry
import com.assistant.storage.SplendorStorageRoot
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ENGINE LOGGER — the step Phase 2 lacked.
 *
 * Answers, from live in-process state (NOT from log lines): for each
 * registered engine, is it ACTIVE or IDLE, what did it last do, and when
 * did the logger last see it act.
 *
 * PROVEN SOURCE OF TRUTH:
 * - 34 contributors registered in AppContributorRegistration
 *   (EXPECTED_CONTRIBUTOR_COUNT = 34); GameplayEngineRegistry.collect()
 *   runs them once per assembled frame from RuntimeDecisionLoop.onFrame().
 * - GameplayEngineRegistry exposes lastContributionSnapshot(), contributedSnapshot(),
 *   lastContributedMsSnapshot(), and failuresSnapshot().
 * - EngineExecutionTelemetry exposes per-engine 5-stage execution funnel snapshots.
 * - EngineCreditStore.diagnostics() = per-engine credit (outcome memory).
 *
 * HARD CONSTRAINTS (Ed, 2026-11-30):
 * 1. NOT the same pattern as the other logs. Distinct file (engine.log),
 *    distinct ENGINE format, distinct source (registry counters, never
 *    log lines). Zero RuntimeLogger.log() calls in this file — nothing
 *    written here can ever land in Splendor_Field_Logs.txt, Truth, or
 *    Ghost. No tailing of any other log file.
 * 2. NOT heavy work. ONE daemon thread, MIN_PRIORITY, one poll every
 *    2,000 ms. No OCR, no per-frame work, no thread per engine, no
 *    per-line file open/write/close (one held BufferedWriter, flush
 *    once per poll). Writes are change-only per engine + one summary
 *    line per poll: steady state floor is
 *    1 line / poll.
 * 3. Observes only. It never decides, never dispatches, never gates.
 *
 * FORMAT LOCK (Ed, 2026-11-30 ~23:25 WAT): plain `.log` TXT,
 * append-only, one line per event, fixed `key=value` fields in fixed
 * order — grep-able like ADB logcat output. Markdown is REJECTED for
 * this logger: a hot logger must not pay render/parse cost, heading
 * or bold markers per line, or escaping. Rows are built by the pure
 * EngineLogRow.format() (EngineStateClassifier.kt) so the harness
 * tests the exact bytes written. Cost unchanged by the detail lock:
 * rows are still change-only, 1 poll / 2 s, 1 thread, 0 RuntimeLogger
 * calls — longer rows, same row count, ~1 MB/session floor, more during live play.
 *
 * SKELETAL DETAIL (Ed, 2026-11-30 ~23:25 WAT): every row carries all
 * EngineContribution fields verbatim (action, target point, authority,
 * confidence, duration hint, slot, aim origin, aim entity id, receiver id, mode,
 * barge, defence mode, weight). Example — a Cross row reads:
 * `ENGINE 22:14:03.123 Cross ACTIVE lastAct=0ms action=CROSS
 * tgt=512.0,201.0 auth=0.87 conf=0.93 dur=45ms mode=DIRECT_TO_TARGET
 * recv=- aim=-,- aimEnt=- slot=0 barge=false def=HOLD weight=0.81 ...`
 * CROSS ANGLE IS NOT IN ANY ROW, and must never be invented: no field
 * holds it anywhere in the contribution path (EngineContribution,
 * CrossPrecisionResult (x, y, confidence), TrueCrossResult
 * (x, y, confidence, mode), NativePorts.cross out[3]). The smallest
 * source is a defaulted `angleDeg` on EngineContribution set by the
 * cross contributors from the frame ball position — a contract change
 * needing Ed's word, NOT built here.
 *
 * SURROUNDINGS CHECK: App.kt wiring point is `GhostLogger.start()` inside
 * `if (isMainProcess)`. Registry readers verified present
 * (getRegisteredNames, lastContributionSnapshot, collectCycleCount,
 * contributedSnapshot, failuresSnapshot, lastContributedMsSnapshot) alongside
 * EngineExecutionTelemetry 5-stage funnel snapshots. `engine.log` filename is
 * unused repo-wide. Rotation target engine.log.1 is written by no other logger.
 *
 * HONEST LIMITS (see ENGINE_LOGGER_REPORT.md for the full map):
 * - Last-act timestamps now come from GameplayEngineRegistry.lastContributedMsSnapshot()
 *   when present, with logger-observed change detection as fallback.
 * - Non-contributor engines have NO observable state and are NOT listed
 *   as ACTIVE/IDLE here: MagneticDashAnchor (pure static math, carried
 *   by DashAnchorContributor), MarkingEngine (private state, carried by
 *   MarkingContributor), LongBallCounterEngine (12-line pure predicate,
 *   carried by GK_DECISION lines already in Field logs — NOT re-emitted
 *   here), the ~50 keeper interceptor engines (pure functions on the GK
 *   decision path), and "troopers" (no file of that name exists in the
 *   repo). Listing any of them ACTIVE would be fabrication, so the logger
 *   reports only what the registry proves.
 *
 * WIRING (not done in this piece — one line, parent push decides):
 *   EngineLogger.start() next to GhostLogger.start() in App.onCreate
 *   (main process only). stop() on process teardown.
 */
object EngineLogger {

    val antiLatency = com.assistant.latency.EngineAntiLatency(
        engineName = "EngineLogger",
        maxFrameAgeMs = 5000L,
        maxComputeBudgetMs = 10f
    )

    private const val FILE_NAME = "engine.log"
    private const val POLL_MS = 5_000L
    private const val POLL_PRESSURE_MS = 15_000L
    private const val POLL_CRITICAL_MS = 30_000L
    private const val MAX_BYTES = 2L * 1024L * 1024L
    private const val ROTATE_CHECK_POLLS = 20

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var file: File? = null
    @Volatile private var thread: Thread? = null
    private var pollsSinceRotateCheck = 0

    // Logger-observed state: last contribution seen per engine + last-act ms.
    private val prevSeen = ConcurrentHashMap<String, ObservedContribution>()
    private val lastActMs = ConcurrentHashMap<String, Long>()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun ts(nowMs: Long): String = synchronized(timeFmt) { timeFmt.format(Date(nowMs)) }

    private fun currentPollMs(): Long = when (com.assistant.latency.AntiLatencyHub.current().memoryTier) {
        2 -> POLL_CRITICAL_MS
        1 -> POLL_PRESSURE_MS
        else -> POLL_MS
    }

    private fun createLoggerThread(): Thread = Thread({
        while (running.get()) {
            try {
                pollOnce()
            } catch (_: Throwable) {
                // Logger must never kill the app: swallow, keep polling.
            }
            try {
                Thread.sleep(currentPollMs())
            } catch (_: InterruptedException) {
                break
            }
        }
        try { writer?.flush(); writer?.close() } catch (_: Throwable) { }
        writer = null
    }, "Splendor-EngineLogger").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }

    fun isRunning(): Boolean = running.get()

    /** Idempotent. Safe to call twice or after stop(). */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        return try {
            val f = SplendorStorageRoot.file(FILE_NAME)
            file = f
            rotateIfNeeded(f)
            writer = BufferedWriter(FileWriter(f, true), 8192)
            pollsSinceRotateCheck = 0
            running.set(true)
            val t = createLoggerThread()
            thread = t
            t.start()
            true
        } catch (_: Throwable) {
            running.set(false)
            started.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
        started.set(false)
    }

    private fun rotateIfNeeded(f: File): Boolean {
        return try {
            if (f.exists() && f.length() > MAX_BYTES) {
                val old = File(f.parent, "$FILE_NAME.1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun pollOnce() {
        val f = file
        if (f != null && ++pollsSinceRotateCheck >= ROTATE_CHECK_POLLS) {
            pollsSinceRotateCheck = 0
            if (f.exists() && f.length() > MAX_BYTES) {
                try { writer?.flush(); writer?.close() } catch (_: Throwable) { }
                rotateIfNeeded(f)
                writer = try { BufferedWriter(FileWriter(f, true), 8192) } catch (_: Throwable) { null }
            }
        }
        val w = writer ?: return
        val nowMs = System.currentTimeMillis()
        val names = GameplayEngineRegistry.getRegisteredNames()
        val snapshot = GameplayEngineRegistry.lastContributionSnapshot()
        val contributedCounts = GameplayEngineRegistry.contributedSnapshot()
        val failureCounts = GameplayEngineRegistry.failuresSnapshot()
        val lastContributedMs = GameplayEngineRegistry.lastContributedMsSnapshot()
        val credit = try { EngineCreditStore.diagnostics() } catch (_: Throwable) { emptyMap() }
        var active = 0
        var idle = 0
        var unknown = 0
        val sb = StringBuilder()
        for (name in names.sorted()) {
            val c = snapshot[name]
            val cur = c?.let {
                ObservedContribution(
                    engine = it.engine,
                    action = it.actionClass.name,
                    authority = it.authority,
                    confidence = it.confidence,
                    targetX = it.targetX,
                    targetY = it.targetY,
                    durationHintMs = it.durationHintMs,
                    controlSlot = it.controlSlot,
                    aimOriginX = it.aimOriginX,
                    aimOriginY = it.aimOriginY,
                    aimEntityId = it.aimEntityId,
                    targetEntityId = it.targetEntityId,
                    mode = it.mode.name,
                    barge = it.barge,
                    defenseMode = it.defenseMode.name
                )
            }
            val prev = prevSeen[name]
            val last = lastActMs[name] ?: 0L
            val regLastAct = lastContributedMs[name]?.takeIf { it > 0L }
            val (state, newLast) = EngineStateClassifier.classify(prev, cur, nowMs, last, regLastAct)
            if (cur != null) prevSeen[name] = cur
            if (newLast != last) lastActMs[name] = newLast
            when (state) {
                EngineState.ACTIVE -> active++
                EngineState.IDLE -> idle++
                EngineState.UNKNOWN -> unknown++
            }
            val changed = cur != null && (prev == null || cur != prev)
            if (changed || state == EngineState.UNKNOWN && prev == null && cur == null) {
                if (cur == null && lastActMs.putIfAbsent(name, -1L) != null) {
                    // already reported UNKNOWN once; skip.
                } else {
                    val creditVal = credit[name]?.get("effective")?.toString()
                    val ageMs = if (newLast > 0L) nowMs - newLast else null
                    val funnel = com.assistant.runtime.EngineExecutionTelemetry.snapshotFor(name)
                    sb.append(
                        EngineLogRow.format(
                            ts = ts(nowMs),
                            name = name,
                            state = state,
                            lastActAgeMs = ageMs,
                            c = cur,
                            credit = creditVal,
                            count = contributedCounts[name] ?: 0L,
                            failures = failureCounts[name] ?: 0L,
                            funnel = funnel
                        )
                    ).append('\n')
                }
            }
        }
        val cycles = GameplayEngineRegistry.collectCycleCount()
        sb.append("ENGINE SUMMARY ").append(ts(nowMs))
            .append(" cycles=").append(cycles)
            .append(" active=").append(active)
            .append(" idle=").append(idle)
            .append(" unknown=").append(unknown)
            .append(" registered=").append(names.size).append('\n')
        w.write(sb.toString())
        w.flush()
    }
}
