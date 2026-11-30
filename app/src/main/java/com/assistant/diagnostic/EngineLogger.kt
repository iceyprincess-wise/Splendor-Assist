package com.assistant.diagnostic

import com.assistant.EngineCreditStore
import com.assistant.diagnostic.registry.AdapterHealthRegistry
import com.assistant.diagnostic.registry.PerformanceTelemetryRegistry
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
 * did the logger last see it act. Plus adapter health (performance
 * engines) from AdapterHealthRegistry heartbeats.
 *
 * PROVEN SOURCE OF TRUTH (live HEAD 3bebb7ce, traced, not assumed):
 * - 65 contributors registered in AppContributorRegistration
 *   (EXPECTED_CONTRIBUTOR_COUNT = 65); GameplayEngineRegistry.collect()
 *   runs them once per assembled frame from RuntimeDecisionLoop.onFrame().
 * - GameplayEngineRegistry.lastContributionSnapshot() = the latest
 *   accepted contribution per engine (WHAT it last did, no timestamp).
 * - AdapterHealthRegistry.getAllLive() = per-adapter status +
 *   lastHeartbeat + error/recovery counts (performance engines).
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
 *    line per poll, plus 3 adapter rows per poll: steady state floor is
 *    4 lines / poll, ~1 MB per 90-minute session (corrected per verifier
 *    Richard; the earlier <100 KB figure was wrong by ~10x).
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
 * SURROUNDINGS CHECK (Ed's rule, 2026-11-30 ~23:25 WAT — verified
 * this piece, live HEAD 3bebb7ce): App.kt wiring point is :162
 * `GhostLogger.start()` inside `if (isMainProcess)` (:159), storage
 * ready since :97, so the 1-line `EngineLogger.start()` after :162
 * cannot disturb the lines around it and cannot run before storage.
 * Registry readers verified present (getRegisteredNames,
 * lastContributionSnapshot, collectCycleCount); per-engine
 * contributed/failures/lastAct snapshots are still ABSENT (the
 * unblocker is unbuilt). `engine.log` filename is unused repo-wide
 * (only the word "Engine.log" inside a MemoryMonitorEngine log line).
 * EngineStateClassifier has zero live callers besides this file.
 * Rotation target engine.log.1 is written by no other logger.
 *
 * HONEST LIMITS (see ENGINE_LOGGER_REPORT.md for the full map):
 * - "When did engine X last act" is logger-observed (change seen at a
 *   poll), not registry-stamped: EngineContribution has no timestamp
 *   and per-engine counts/failures are private in the registry. Until
 *   the minimal registry unblocker lands (needs Ed's word), per-engine
 *   counts/failures read UNKNOWN and an engine contributing the
 *   identical value twice in a row reads IDLE.
 * - Non-contributor engines have NO observable state and are NOT listed
 *   as ACTIVE/IDLE here: MagneticDashAnchor (pure static math, carried
 *   by DashAnchorContributor), MarkingEngine (private state, carried by
 *   MarkingContributor), LongBallCounterEngine (12-line pure predicate,
 *   carried by GK_DECISION lines already in Field logs — NOT re-emitted
 *   here), the ~50 keeper interceptor engines (pure functions on the GK
 *   decision path), and "troopers" (no file of that name exists in the
 *   repo — Ed must name the class). Listing any of them ACTIVE would be
 *   fabrication, so the logger reports only what the registry proves.
 *
 * WIRING (not done in this piece — one line, parent push decides):
 *   EngineLogger.start() next to GhostLogger.start() in App.onCreate
 *   (main process only). stop() on process teardown.
 */
object EngineLogger {

    private const val FILE_NAME = "engine.log"
    private const val POLL_MS = 2_000L
    private const val MAX_BYTES = 2L * 1024L * 1024L

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var file: File? = null

    // Logger-observed state: last contribution seen per engine + last-act ms.
    private val prevSeen = ConcurrentHashMap<String, ObservedContribution>()
    private val lastActMs = ConcurrentHashMap<String, Long>()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun ts(nowMs: Long): String = synchronized(timeFmt) { timeFmt.format(Date(nowMs)) }

    private val thread = Thread({
        while (running.get()) {
            try {
                pollOnce()
            } catch (_: Throwable) {
                // Logger must never kill the app: swallow, keep polling.
            }
            try {
                Thread.sleep(POLL_MS)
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

    /** Idempotent. Safe to call twice; second call is a no-op. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        return try {
            val f = SplendorStorageRoot.file(FILE_NAME)
            file = f
            rotateIfNeeded(f)
            writer = BufferedWriter(FileWriter(f, true), 8192)
            running.set(true)
            thread.start()
            true
        } catch (_: Throwable) {
            started.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        thread.interrupt()
        started.set(false)
    }

    private fun rotateIfNeeded(f: File) {
        try {
            if (f.exists() && f.length() > MAX_BYTES) {
                val old = File(f.parent, "$FILE_NAME.1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
        } catch (_: Throwable) { }
    }

    private fun pollOnce() {
        val w = writer ?: return
        val nowMs = System.currentTimeMillis()
        val names = GameplayEngineRegistry.getRegisteredNames()
        val snapshot = GameplayEngineRegistry.lastContributionSnapshot()
        val credit = try { EngineCreditStore.diagnostics() } catch (_: Throwable) { emptyMap() }
        var active = 0
        var idle = 0
        var unknown = 0
        val sb = StringBuilder()
        for (name in names.sorted()) {
            val c = snapshot[name]
            // DETAIL LOCK: every EngineContribution field, verbatim — the
            // row shows the engine's own truth (see EngineLogRow). A
            // contribution that changes ONLY its target point now counts
            // as a change (data-class equality covers all fields), so a
            // new cross target writes a new row.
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
            // registryLastActMs = null today: the registry stamps no time
            // (see class KDoc + report). Classifier then uses change-seen.
            val (state, newLast) = EngineStateClassifier.classify(prev, cur, nowMs, last, null)
            if (cur != null) prevSeen[name] = cur
            if (newLast != last) lastActMs[name] = newLast
            when (state) {
                EngineState.ACTIVE -> active++
                EngineState.IDLE -> idle++
                EngineState.UNKNOWN -> unknown++
            }
            // Change-only rows: an IDLE engine that did not change writes
            // nothing. A first sighting and every change writes one row.
            val changed = cur != null && (prev == null || cur != prev)
            if (changed || state == EngineState.UNKNOWN && prev == null && cur == null) {
                // UNKNOWN rows are written once per engine (first poll only):
                // after the first UNKNOWN row, prevSeen stays absent but we
                // must not spam one per poll — guard with lastActMs marker.
                if (cur == null && lastActMs.putIfAbsent(name, -1L) != null) {
                    // already reported UNKNOWN once; skip.
                } else {
                    val creditVal = credit[name]?.get("effective")?.toString()
                    val ageMs = if (newLast > 0L) nowMs - newLast else null
                    sb.append(
                        EngineLogRow.format(ts(nowMs), name, state, ageMs, cur, creditVal)
                    ).append('\n')
                }
            }
        }
        // Adapter health (performance engines): heartbeat truth, one row
        // per adapter per poll is 3 rows — cheap, and heartbeats change.
        try {
            for (snap in AdapterHealthRegistry.getAllLive()) {
                val st = EngineStateClassifier.classifyAdapter(snap.lastHeartbeat, nowMs)
                sb.append("ENGINE ").append(ts(nowMs)).append(" ADAPTER:")
                    .append(snap.adapterName).append(' ').append(st)
                    .append(" lastBeat=").append(if (snap.lastHeartbeat > 0L) "${nowMs - snap.lastHeartbeat}ms" else "never")
                    .append(" errors=").append(snap.errorCount)
                    .append(" recoveries=").append(snap.recoveryCount).append('\n')
            }
        } catch (_: Throwable) { }
        // One summary line per poll: the whole fleet in one row.
        val cycles = GameplayEngineRegistry.collectCycleCount()
        val loadShed = try { PerformanceTelemetryRegistry.currentLoadShed() } catch (_: Throwable) { "?" }
        val fps = try { PerformanceTelemetryRegistry.currentFrameRate() } catch (_: Throwable) { 0f }
        sb.append("ENGINE SUMMARY ").append(ts(nowMs))
            .append(" cycles=").append(cycles)
            .append(" active=").append(active)
            .append(" idle=").append(idle)
            .append(" unknown=").append(unknown)
            .append(" registered=").append(names.size)
            .append(" loadShed=").append(loadShed)
            .append(" fps=").append(fps).append('\n')
        w.write(sb.toString())
        w.flush()
    }
}
