package com.assistant.diagnostic

import java.io.File
import java.util.Calendar
import java.util.PriorityQueue

/**
 * Ghost Logger core — pure logic, no android.* imports, so it can be
 * proven on the JVM. Round #151.
 *
 * The gap it closes (proven 2026-11-30): the system logcat carries the
 * ghost storm (InputDispatcher "dropping inconsistent event" lines, an
 * inconsistent DOWN/MOVE/UP stream stuck at (503,1551), a 1,106-line
 * InputDispatcher state dump) but ZERO of the app's own lines — the
 * app's BUS_DISPATCH / keeper / SHIZUKU_BIND lines never reach the
 * system logcat. The v335 field log has the app side (688 dispatches,
 * 66% no effect) and no system side. No single file had both.
 * GhostLogger merged both streams into one timestamp-ordered file.
 * P2-DEDUP (2026-11-30): that merge is ENDED by Ed's rule — Ghost
 * logs SYSTEM side only. The v342 session proved the app tail was a
 * duplicate, not a second source (3,726 APP lines vs 1,214 SYS in
 * ghost.log, every APP line already in Splendor_Field_Logs.txt or
 * stroke_log.txt). The app side stays in the field log, where it
 * belongs; ghost.log keeps the system stream + gate/toggle
 * transitions only.
 *
 * Every line written is a real event from one of the two streams or a
 * real gate transition — nothing is synthesised, nothing is guessed.
 * (Ed's logs-truth rule, 2026-11-29.)
 */
object GhostLogCore {

    /** Ring: live ghost.log + 6 rotated files = 7 files total.
     * Ed's decision (2026-11-30): SEVEN files, because one file has
     * a limit. ghost.log, ghost.log.1 .. ghost.log.6. */
    const val MAX_FILES = 7

    /** Per-file cap. 2 MB/file x 7 = 14 MB worst case. The LADB
     * ghost-on capture was 4,852 lines in 59 s unfiltered; the ghost
     * filters below keep only ghost-relevant lines, so one file holds
     * several ghost sessions. 2 MB is big enough to hold a full session
     * and small enough to be safe on a 4 GB phone. */
    const val MAX_BYTES_PER_FILE = 2L * 1024L * 1024L

    /** Merge window: lines are held this long so a late line from the
     * other stream still lands in timestamp order. Both streams are
     * live, so 500 ms is ample (#152: was 1,000 ms — the wider window
     * held the last ~1 s of app lines in the buffer on process death,
     * which is how v336 lost 2 of 39 gate lines); the ghost analysis
     * needs second-level correlation, not microsecond order. */
    const val MERGE_WINDOW_MS = 500L

    /** Gate poll cadence. Block durations are 1,000–5,000 ms
     * (UiExecutionGate.block default 1,500 ms), so a 250 ms poll cannot
     * miss a transition, and a volatile read + nanoTime costs nothing. */
    const val GATE_POLL_MS = 250L

    const val LIVE_NAME = "ghost.log"

    fun rotatedName(index: Int): String = "$LIVE_NAME.$index"

    /** System-logcat lines worth keeping. The ghost evidence is all in
     * InputDispatcher / InputReader / MIUI input / focus / process
     * death / runtime crashes. Everything else (power HAL, sensors,
     * MTK app lists) is noise at this volume and is dropped. */
    private val SYSTEM_TAGS = arrayOf(
        "InputDispatcher", "InputReader", "MIUIInput", "WindowManager",
        "ActivityManager", "AndroidRuntime", "system_server"
    )
    private val SYSTEM_SUBSTRINGS = arrayOf(
        "Inconsistent event", "dropping inconsistent",
        "Gesture Monitor", "PointerEventDispatcher"
    )
    // P2-DEDUP (2026-11-30): "com.assistant.overlay" was in this list,
    // so the app's OWN logcat lines passed the system filter and landed
    // in ghost.log as SYS lines — app side smuggled into the system
    // stream. Ghost is system-only now (Ed's rule); the app side lives
    // in Splendor_Field_Logs.txt and nowhere else.

    fun isGhostSystemLine(line: String): Boolean {
        if (line.isBlank()) return false
        for (tag in SYSTEM_TAGS) if (line.contains(tag)) return true
        for (s in SYSTEM_SUBSTRINGS) if (line.contains(s)) return true
        return false
    }

    // P2-DEDUP (2026-11-30): the app-line filter (APP_SUBSTRINGS /
    // isGhostAppLine) is DELETED with GhostLogger's AppTail thread.
    // Ghost logs system side ONLY (Ed's rule). The app side lives in
    // Splendor_Field_Logs.txt; the v342 ghost.log proved the tail was
    // a copy, not evidence: 3,726 APP lines vs 1,214 SYS in one file.

    /**
     * Parse a logcat threadtime timestamp ("MM-DD HH:MM:SS.mmm") to
     * epoch ms, using the current year. Returns null when the line has
     * no parseable timestamp (field-log lines carry their own format
     * and are parsed by the same rule when possible; unparseable lines
     * are stamped with the arrival time by the caller).
     */
    fun parseLogcatTimestamp(line: String): Long? {
        return try {
            if (line.length < 18) return null
            val month = line.substring(0, 2).toInt()
            val day = line.substring(3, 5).toInt()
            val hour = line.substring(6, 8).toInt()
            val minute = line.substring(9, 11).toInt()
            val second = line.substring(12, 14).toInt()
            val millis = line.substring(15, 18).toInt()
            if (month !in 1..12 || day !in 1..31 || hour !in 0..23 ||
                minute !in 0..59 || second !in 0..59 || millis !in 0..999
            ) return null
            val cal = Calendar.getInstance()
            cal.set(Calendar.MONTH, month - 1)
            cal.set(Calendar.DAY_OF_MONTH, day)
            cal.set(Calendar.HOUR_OF_DAY, hour)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, second)
            cal.set(Calendar.MILLISECOND, millis)
            cal.timeInMillis
        } catch (_: Throwable) {
            null
        }
    }

    /** One merged entry. Ordered by (timestampMs, seq) — seq breaks
     * ties in arrival order so the merge is deterministic. */
    data class Entry(val timestampMs: Long, val seq: Long, val source: String, val line: String) :
        Comparable<Entry> {
        override fun compareTo(other: Entry): Int {
            val byTime = timestampMs.compareTo(other.timestampMs)
            return if (byTime != 0) byTime else seq.compareTo(other.seq)
        }
    }

    /**
     * Timestamp-ordered merge buffer. Sources offer entries as they
     * arrive; drainReady returns every entry older than the merge
     * window, in timestamp order. A line is never held longer than
     * MERGE_WINDOW_MS.
     */
    class Merger {
        private val queue = PriorityQueue<Entry>()
        private var seq = 0L

        @Synchronized
        fun offer(timestampMs: Long, source: String, line: String) {
            queue.add(Entry(timestampMs, seq++, source, line))
        }

        @Synchronized
        fun drainReady(nowMs: Long): List<Entry> {
            val out = ArrayList<Entry>()
            while (true) {
                val head = queue.peek() ?: break
                if (head.timestampMs > nowMs - MERGE_WINDOW_MS) break
                out.add(queue.poll())
            }
            return out
        }

        @Synchronized
        fun drainAll(): List<Entry> {
            val out = ArrayList<Entry>()
            while (true) out.add(queue.poll() ?: break)
            return out
        }

        @Synchronized fun size(): Int = queue.size
    }

    /**
     * Ring rotation over ghost.log + ghost.log.1 .. ghost.log.6.
     * write() appends; when the live file passes MAX_BYTES_PER_FILE
     * it rotates (.6 is dropped, .5 -> .6, ..., .1 -> .2, live -> .1)
     * and starts a fresh live file. Rotation is checked on every
     * write, like RuntimeLogger's FIELD_LOG_MAX_BYTES pattern.
     */
    class Rotator(private val dir: File) {
        fun liveFile(): File = File(dir, LIVE_NAME)

        @Synchronized
        fun write(line: String) {
            val live = liveFile()
            try {
                if (!live.exists()) live.createNewFile()
                if (live.length() > MAX_BYTES_PER_FILE) rotate()
            } catch (_: Throwable) {
            }
            try {
                live.appendText(line + "\n", Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }

        @Synchronized
        fun rotate() {
            try {
                File(dir, rotatedName(MAX_FILES - 1)).delete()
                for (i in MAX_FILES - 2 downTo 1) {
                    val src = File(dir, rotatedName(i))
                    if (src.exists()) src.renameTo(File(dir, rotatedName(i + 1)))
                }
                val live = liveFile()
                if (live.exists()) live.renameTo(File(dir, rotatedName(1)))
            } catch (_: Throwable) {
            }
        }

        fun listFiles(): List<File> {
            val out = ArrayList<File>()
            val live = liveFile()
            if (live.exists()) out.add(live)
            for (i in 1 until MAX_FILES) {
                val f = File(dir, rotatedName(i))
                if (f.exists()) out.add(f)
            }
            return out
        }
    }

    /**
     * UiExecutionGate transition detector. The gate blocks with a log
     * line (UiExecutionGate.block logs "UiExecutionGate blocked: ...")
     * but UNBLOCKS SILENTLY — in production the gate only ever
     * unblocks by timeout expiry (reset() has no production callers),
     * and the expiry writes nothing. Ed's hypothesis is that ghost
     * swipes happen when the gate unblocks, so the unblock must be
     * timestamped. This detector polls blocked()/reason and emits one
     * line per transition; repeated polls while the state is unchanged
     * emit nothing.
     */
    class GateTransitionDetector {
        private var lastBlocked: Boolean? = null
        private var lastReason: String = "none"
        private var blockedSinceMs: Long = 0L

        /**
         * Poll once. Returns the transition line, or null when the
         * state is unchanged. [blocked] and [reason] are read from
         * UiExecutionGate by the caller.
         */
        @Synchronized
        fun poll(blocked: Boolean, reason: String, nowMs: Long): String? {
            val prev = lastBlocked
            if (prev == null) {
                lastBlocked = blocked
                lastReason = reason
                if (blocked) blockedSinceMs = nowMs
                return null
            }
            if (blocked == prev) {
                lastReason = reason
                return null
            }
            lastBlocked = blocked
            return if (blocked) {
                blockedSinceMs = nowMs
                lastReason = reason
                "GHOST_UI_GATE BLOCKED reason=$reason"
            } else {
                // Unblock: report the reason of the block that just
                // ended (the stored reason), not the current one —
                // reset() clears reason to "none", which would erase
                // which block ended.
                val endedReason = lastReason
                val heldMs = nowMs - blockedSinceMs
                lastReason = reason
                "GHOST_UI_GATE UNBLOCKED reason=$endedReason blockedMs=$heldMs"
            }
        }
    }

    /**
     * Keeper/INT toggle transition detector. Ed's first test is ONE
     * session: keeper/INT ON as the game is about to open, then OFF
     * when he starts to play the match. The reader must be able to
     * split that single session into the ON period and the OFF period
     * by time, so every toggle is its own timestamped event line.
     * GK = GoalkeeperRuntimeState.enabled, INT =
     * InterceptionRuntimeRegistry.enabled (the two ModMenu switches).
     * SPLIT (2026-12-01): KPR = keeper no-touch autonomy
     * (InterceptionRuntimeRegistry.keeperAutonomyEnabled), IPR = INT
     * no-touch autonomy (interceptionAutonomyEnabled) — the two halves
     * of the old shared "Keeper/INT dispatch without touch" switch.
     * A session now splits by autonomy state too, so the log can tell
     * which source's autonomy was ON when a ghost touch happened.
     * The first poll emits the baseline state so the session's
     * starting state is on record; every later change emits one line
     * naming what changed. Repeated polls while nothing changes emit
     * nothing.
     */
    class ToggleTransitionDetector {
        private var lastGk: Boolean? = null
        private var lastInt: Boolean? = null
        private var lastKpr: Boolean? = null
        private var lastIpr: Boolean? = null
        private var baselineSuppressed = false

        /** #152 defect 3: the v336 session has TWO baselines 6 s apart
         * (the logger started twice — process restart / second
         * main-process start). When the caller finds a baseline
         * already in the live file from the last 120 s, it calls this
         * and the first poll records the state silently instead of
         * emitting a duplicate baseline line. */
        @Synchronized
        fun suppressBaseline() {
            baselineSuppressed = true
        }

        @Synchronized
        fun poll(gkEnabled: Boolean, intEnabled: Boolean, nowMs: Long, keeperAutonomy: Boolean, interceptionAutonomy: Boolean): String? {
            val prevGk = lastGk
            val prevInt = lastInt
            val prevKpr = lastKpr
            val prevIpr = lastIpr
            if (prevGk == null || prevInt == null || prevKpr == null || prevIpr == null) {
                lastGk = gkEnabled
                lastInt = intEnabled
                lastKpr = keeperAutonomy
                lastIpr = interceptionAutonomy
                return if (baselineSuppressed) null
                else "GHOST_KEEPER_INT GK=${onOff(gkEnabled)} INT=${onOff(intEnabled)} KPR=${onOff(keeperAutonomy)} IPR=${onOff(interceptionAutonomy)} (baseline)"
            }
            if (gkEnabled == prevGk && intEnabled == prevInt && keeperAutonomy == prevKpr && interceptionAutonomy == prevIpr) return null
            val changed = ArrayList<String>()
            if (gkEnabled != prevGk) changed.add("GK")
            if (intEnabled != prevInt) changed.add("INT")
            if (keeperAutonomy != prevKpr) changed.add("KPR")
            if (interceptionAutonomy != prevIpr) changed.add("IPR")
            lastGk = gkEnabled
            lastInt = intEnabled
            lastKpr = keeperAutonomy
            lastIpr = interceptionAutonomy
            return "GHOST_KEEPER_INT GK=${onOff(gkEnabled)} INT=${onOff(intEnabled)} KPR=${onOff(keeperAutonomy)} IPR=${onOff(interceptionAutonomy)} (changed: ${changed.joinToString(",")})"
        }

        private fun onOff(v: Boolean): String = if (v) "ON" else "OFF"
    }

    /**
     * Dispatch linkage registry. A storm is only understandable if
     * every dispatch carries what produced it and every system event
     * can be matched to the dispatch behind it. The raw lines already
     * carry part of this (BUS_DISPATCH has actionId, source, phase,
     * start/end coordinates, dispatched, reason), and the rest is
     * resolved from lines the logger has already merged:
     *  - backend: the GEA "dispatchGesture result=... actionId=..."
     *    boundary line means backend 1 (accessibility); a
     *    "BACKEND_FALLBACK backend=SHELL_BINDER|SHELL_INPUT
     *    actionId=..." line means backend 3 / 2. Keyed by actionId,
     *    so it is exact, never guessed. Unseen actionIds stay UNKNOWN.
     *  - decision: GK_SAVE / GK_DECISION / INTERCEPT lines carry NO
     *    actionId (proven from the v335 log), so no exact link exists.
     *    The registry keeps the most recent decision (type + action +
     *    timestamp) and attaches it as the NEAREST-PRECEDING decision
     *    — a real, timestamped fact, labelled as nearest, never
     *    presented as the cause.
     * Bounded to the last 200 dispatches; older entries are dropped.
     */
    class DispatchRegistry {
        data class Dispatch(
            val actionId: String, val source: String, val phase: String,
            val start: String, val end: String, val dispatched: Boolean,
            val reason: String, val timestampMs: Long,
            var backend: String = "UNKNOWN", var decision: String = "NONE"
        )

        private val byId = LinkedHashMap<String, Dispatch>()
        private val decisions = ArrayList<Triple<Long, String, String>>() // (ts, type, action)

        @Synchronized
        fun recordDispatch(
            actionId: String, source: String, phase: String, start: String,
            end: String, dispatched: Boolean, reason: String, timestampMs: Long
        ) {
            byId[actionId] = Dispatch(actionId, source, phase, start, end, dispatched, reason, timestampMs)
            while (byId.size > 200) byId.remove(byId.keys.first())
        }

        @Synchronized
        fun recordBackend(actionId: String, backend: String) {
            byId[actionId]?.backend = backend
        }

        @Synchronized
        fun recordDecision(type: String, action: String, timestampMs: Long) {
            decisions.add(Triple(timestampMs, type, action))
            while (decisions.size > 200) decisions.removeAt(0)
        }

        /** Nearest decision at or before [timestampMs], as
         * "TYPE:action@HH:MM:SS.mmm", or "NONE". */
        @Synchronized
        fun nearestDecisionAt(timestampMs: Long): String {
            var best: Triple<Long, String, String>? = null
            for (d in decisions) {
                if (d.first <= timestampMs && (best == null || d.first >= best.first)) best = d
            }
            return best?.let { "${it.second}:${it.third}@${formatTime(it.first)}" } ?: "NONE"
        }

        /**
         * Enrich a BUS_DISPATCH line with its linkage, from lines
         * already merged. Returns the line with " | LINK
         * backend=... decision=..." appended, or the line unchanged
         * when its actionId is unknown to the registry (a dispatch
         * that arrived before its registry entry — never fabricated).
         */
        @Synchronized
        fun enrichBusDispatch(line: String, timestampMs: Long): String {
            val id = Regex("actionId=(\\S+)").find(line)?.groupValues?.get(1) ?: return line
            val d = byId[id] ?: return line
            val decision = nearestDecisionAt(timestampMs)
            return "$line | LINK backend=${d.backend} decision=$decision"
        }

        @Synchronized
        fun dispatchIdsInWindow(startMs: Long, endMs: Long): List<String> {
            return byId.values.filter { it.timestampMs in startMs..endMs }.map { it.actionId }
        }
    }

    /**
     * Storm detector. A system-side storm is a burst of
     * InputDispatcher "dropping inconsistent event" / "Inconsistent
     * event" lines. The LADB capture proved the shape: 12 dropping
     * lines (4 events x 3 channels) plus an inconsistent DOWN/MOVE/UP
     * stream stuck at (503,1551). Raw lines alone could not be
     * attributed, so the detector writes a summary when a burst opens
     * and when it closes: the count, the time window, the channels,
     * and the actionIds dispatched inside that window (from the
     * registry) — the trace back to the app decisions behind the
     * storm. The summary states what happened in the window; it does
     * not claim which dispatch caused it.
     */
    class StormDetector {
        private val events = ArrayList<Triple<Long, String, String>>() // (ts, kind, channel)
        private var openSinceMs: Long? = null
        private var openCount: Int = 0
        // #152: prune against the MAX timestamp seen, not the incoming
        // line's timestamp. The v336 END summary spanned 01:47:29–
        // 01:56:10 (count=87) because storm lines arrive out of order
        // (ring-dump lines carry old timestamps); pruning against a
        // line older than the ones already held pruned nothing and the
        // window never closed. Max-seen pruning keeps the burst window
        // honest even when lines arrive late.
        private var maxSeenMs: Long = 0L

        /** A storm line is a "dropping inconsistent" or "Inconsistent
         * event" line. Returns a GHOST_STORM START line when a burst
         * opens (3rd storm line within 2 s), else null. */
        @Synchronized
        fun onStormLine(line: String, timestampMs: Long): String? {
            val kind = when {
                line.contains("dropping inconsistent") -> "dropping"
                line.contains("Inconsistent event") -> "inconsistent"
                else -> return null
            }
            val channel = Regex("channel ([^~]+)~").find(line)?.groupValues?.get(1)?.trim()
                ?: Regex("channel (\\S+)").find(line)?.groupValues?.get(1) ?: "unknown"
            events.add(Triple(timestampMs, kind, channel))
            if (timestampMs > maxSeenMs) maxSeenMs = timestampMs
            while (events.isNotEmpty() && events.first().first < maxSeenMs - 2000L) events.removeAt(0)
            if (openSinceMs == null && events.size >= 3) {
                openSinceMs = events.first().first
                openCount = events.size
                return "GHOST_STORM START kind=$kind channel=$channel windowMs=2000"
            }
            if (openSinceMs != null) openCount = events.size
            return null
        }

        /**
         * Called on every writer drain. When a storm is open and no
         * storm line has arrived for 2 s, closes it and returns the
         * END summary (count, window, channels, actionIds dispatched
         * in the window). Else null.
         */
        @Synchronized
        fun checkClose(nowMs: Long, dispatchIdsInWindow: (Long, Long) -> List<String>): String? {
            val start = openSinceMs ?: return null
            val last = events.lastOrNull()?.first ?: start
            if (nowMs - last < 2000L) return null
            val end = last
            val channels = events.map { it.third }.distinct().joinToString(",")
            val ids = dispatchIdsInWindow(start, end)
            openSinceMs = null
            val count = openCount
            openCount = 0
            return "GHOST_STORM END count=$count window=${formatTime(start)}-${formatTime(end)} channels=$channels dispatchesInWindow=${ids.size} actionIds=${ids.take(10).joinToString(",")}"
        }
    }

    /** Normalised wall-clock timestamp printed directly on every
     * merged line: "[HH:MM:SS.mmm]". The original line keeps its own
     * timestamp too; the prefix makes every line uniformly readable
     * and matchable. */
    fun formatTime(epochMs: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = epochMs
        return String.format(
            "%02d:%02d:%02d.%03d",
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND), cal.get(Calendar.MILLISECOND)
        )
    }

    /** #152: logcat "-T" time ("MM-DD HH:MM:SS.mmm") for the shell
     * fallback's since-last-seen fetch. Round-trips with
     * [parseLogcatTimestamp] (same format, same current-year rule). */
    fun formatLogcatTime(epochMs: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = epochMs
        return String.format(
            "%02d-%02d %02d:%02d:%02d.%03d",
            cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND), cal.get(Calendar.MILLISECOND)
        )
    }
}
