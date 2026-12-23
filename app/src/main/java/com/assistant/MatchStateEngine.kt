package com.assistant

import com.assistant.runtime.MatchPhase

/**
 * G-C — Match-State Engine (engine-ideas §4, Ed D12: approved ONLY at
 * near-zero added load; if it adds load, it is out).
 *
 * Gap (absence PROVEN, repo map G10): OverlayService.processBitmapForOCR
 * -> UiStateObserver.observeText() had no consumer for score/clock text,
 * and RuntimeFrame carried no score/clock/phase field — the app played
 * 0-0 minute 1 the same as 0-1 minute 89.
 *
 * Zero-added-load design: this engine parses the OCR text that is
 * ALREADY produced once per ~1.5 s tick. No new capture, no new OCR
 * pass, no per-frame work — observeText() hands it the same string it
 * already received, and FrameAssembler copies the last parsed state
 * (a volatile read) into the frame. Per-frame cost: one volatile read
 * in FrameAssembler + the contributors reading frame fields they
 * already read. That is the D12 condition, met by construction.
 *
 * Parsing discipline (false positives are worse than no state): the
 * minute is the match-only evidence. An apostrophe minute ("67'") is
 * self-authenticating and is accepted alone (a score in the same tick
 * is recorded when present, otherwise the previous scoreline is kept).
 * A colon clock ("67:23" — eFootball's scoreboard format, and the
 * reason the old score+apostrophe conjunction never fired in two whole
 * v341 matches) shares its shape with the status-bar wall clock, so it
 * counts only with a score in the same text. The clock
 * span is never read as a score, and among several MM:SS spans the one
 * closest to the score span wins (the scoreboard clock sits next to the
 * score; the status-bar wall clock sits far from it). A lone score never marks a match.
 * "FT" / "full time" marks FULLTIME. State only ever moves forward in
 * minute (a parsed minute below the stored one is ignored unless the
 * score also changed — a new half can re-show an early minute after a
 * goal). MatchPhase lives in com.assistant.runtime (RuntimeFrame.kt) —
 * the frame carries it, so the engine uses the same enum, not a copy.
 */
data class MatchState(
    val minute: Int = 0,
    val scoreFor: Int = 0,
    val scoreAgainst: Int = 0,
    val phase: MatchPhase = MatchPhase.UNKNOWN,
    val known: Boolean = false,
    // LIGHTWEIGHT-2E5 (7): cards/fouls, parsed from the same OCR text.
    // No team attribution: the OCR text carries no team signal for the
    // carded player (TrackedPlayer has no name), so kind + minute only
    // — lastCardTeam is deliberately NOT a field.
    val lastCardKind: String = "",
    val lastCardMinute: Int = 0,
    val lastFoulMinute: Int = 0
)

object MatchStateEngine {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "MatchStateEngine")

    // GRACE STALE-SCORE FIX (log 2026-12-01 00:34-00:48, v345): there is NO
    // colon-score pattern any more. The old SCORE_REGEX ("[-:]") matched
    // the menu date "Phase 4: 05/11/2026 03:00" as score 4-5 ("4: 05")
    // with clock 03:00 in the same tick, so a Game Plan / Match History
    // screen acquired a bogus 4-5 at minute 3. A real eFootball scoreboard
    // score is dash-separated ("4 - 5"); a colon is always a clock.
    // Dash-only scores: the colon fallback is deleted, not deprecated.
    private val SCORE_DASH_REGEX = Regex("(\\d{1,2})\\s*-\\s*(\\d{1,2})")
    // eFootball v6.2.0 scoreboard OCR formats:
    //   "BVB O o FUL 3:29" / "BVB 0 0 FUL" (space-separated, 0 often OCR'd as O/o)
    //   "BVB 00 FUL 7:48" (two single-digit scores joined between team codes)
    private val SCORE_EF6_SPACE_REGEX = Regex("\\b[A-Z]{2,4}\\s+([0-9Oo])\\s+([0-9Oo])\\s+[A-Z]{2,4}\\b")
    private val SCORE_EF6_JOINED_REGEX = Regex("\\b[A-Z]{2,4}\\s+([0-9Oo])([0-9Oo])\\s+[A-Z]{2,4}\\b")
    // Stoppage-time safe: matches "67'", "45+2'", "90+3'" and captures the base
    // minute (67/45/90) in group 1 so stoppage time never reads as minute 2 or 3
    // and halftime 45+2' never advances past 45 before 2nd-half kickoff at 45:00.
    private val MINUTE_REGEX = Regex("(\\d{1,3})(?:\\s*\\+\\s*(\\d{1,2}))?\\s*['’]")
    // EXEC-0 FIX (piece #159): eFootball's scoreboard clock is MM:SS
    // ("67:23"), never "67'" — the old conjunction could never fire.
    private val CLOCK_REGEX = Regex("(\\d{1,3}):([0-5]\\d)")
    private val FULLTIME_REGEX = Regex("(?i)\\bft\\b|full[- ]?time")
    // eFootball v6.2.0 live-match on-screen action controls (appear ONLY during live play,
    // never on menus/Game Plan/Full Time). Requiring >= 2 distinct tokens alongside MM:SS
    // enables safe post-LMK / mid-match live re-acquisition.
    private val LIVE_HUD_PATTERNS = arrayOf(
        Regex("(?i)through\\s*pass"),
        Regex("(?i)dash\\s*&\\s*pressure"),
        Regex("(?i)match[- ]?up"),
        Regex("(?i)\\btackle\\b"),
        Regex("(?i)\\bclear\\b"),
        Regex("(?i)\\bswitch\\b"),
        Regex("(?i)\\bsh[o0][oa]t\\b")
    )
    private val MENU_VETO_REGEX = Regex("(?i)to\\s*match|collective\\s*strength|game\\s*plan|match\\s*history|full[- ]?time")
    // LIGHTWEIGHT-2E5 (7): card/foul keywords. Parse-only — the same
    // OCR text observe() already receives; a 1.5 s tick can miss a
    // short banner, and a card/foul is recorded only with a minute.
    private val CARD_REGEX = Regex("(?i)\\b(yellow|red)\\s+card\\b")
    private val FOUL_REGEX = Regex("(?i)\\bfoul\\b")

    // LIGHTWEIGHT-2E5 (7): caution weight for decisions after a card.
    // DECLARED, NO CONSUMER YET — without team attribution a card
    // cannot tell our caution from the opponent's, so no consumer
    // reads it until attribution exists. 0f = today's behaviour.
    @Volatile var cardCautionWeight: Float = 0f

    // FULLTIME-EARLY FIX (HOS4 round, Dec 2026): a single OCR tick
    // containing a standalone "FT" / "full time" flipped phase to
    // FULLTIME, and the parser then starved (60 s score latch expired,
    // no new score+clock conjunction), freezing FULLTIME at minute
    // 51-62 for the rest of the match (matchAgeMs grew to 249-311 s).
    // A real full-time screen persists across ticks; a transient
    // misread / menu flash does not. The text trigger now needs TWO
    // CONSECUTIVE ticks with fulltime text.
    // Stoppage-time fix: minute >= 90 stays LATE until explicit FT/Full Time
    // streak confirms FULLTIME, so 90+1'..90+6' live play is never locked out.
    @Volatile private var fulltimeStreak = 0
    private const val FULLTIME_TEXT_MIN_STREAK = 2

    @Volatile private var state = MatchState()

    // G4: wall time of the last ACCEPTED parse. FrameAssembler copies the
    // last parsed state into every frame, so matchStateKnown on a frame
    // cannot prove live play — only recency of a parse can. 0 = never parsed.
    @Volatile private var lastUpdatedMs = 0L

    // OCR page-gate (Ed 2026-12-06): wall time of the last FULLTIME flip.
    // Process-lifetime on purpose — reset() does NOT clear it: match 2 in
    // the same process needs it to compare against the fresh armedAtMs.
    // A fresh process re-initialises it to 0.
    @Volatile private var lastFulltimeMs = 0L

    fun lastFulltimeMs(): Long = lastFulltimeMs

    // EXEC FIX (v342): latch a valid score across ticks (60 s) so a
    // clock-only tick can move the minute.
    @Volatile private var lastScoreFor = 0
    @Volatile private var lastScoreAgainst = 0
    @Volatile private var lastScoreMs = 0L
    private const val SCORE_LATCH_MAX_AGE_MS = 60_000L
    private const val LATCHED_CLOCK_MAX_JUMP_MIN = 2

    fun current(): MatchState = state

    fun lastUpdateMs(): Long = lastUpdatedMs

    /** OCR page-gate arm (Ed 2026-12-07, EXEC fix + Match 2 FULLTIME fix):
     * transitions UNKNOWN OR stale FULLTIME from Match 1 into a fresh EARLY
     * 0-0 state when the Game Plan page transitions into a live match. Never
     * clobbers an already-live EARLY/MID/LATE match (e.g. halftime tactics). */
    fun markKnownFromGamePlan(nowMs: Long) {
        if (state.known && state.phase != MatchPhase.FULLTIME) return
        state = MatchState(minute = 0, scoreFor = 0, scoreAgainst = 0, phase = MatchPhase.EARLY, known = true)
        lastUpdatedMs = nowMs
        lastScoreFor = 0
        lastScoreAgainst = 0
        lastScoreMs = 0L
        fulltimeStreak = 0
    }

    private fun parseDigitOrO(token: String): Int? = when (token) {
        "O", "o" -> 0
        else -> token.toIntOrNull()
    }

    private data class ParsedScore(val forGoals: Int, val againstGoals: Int, val range: IntRange)

    private fun findScore(text: String, clocks: List<MatchResult>): ParsedScore? {
        val dash = SCORE_DASH_REGEX.findAll(text).firstOrNull { m -> scoreOk(text, m, clocks) }
        if (dash != null) {
            val f = dash.groupValues[1].toIntOrNull()
            val a = dash.groupValues[2].toIntOrNull()
            if (f != null && a != null) return ParsedScore(f, a, dash.range)
        }
        val efSpace = SCORE_EF6_SPACE_REGEX.findAll(text).firstOrNull { m ->
            clocks.none { c -> m.range.first <= c.range.last && c.range.first <= m.range.last }
        }
        if (efSpace != null) {
            val f = parseDigitOrO(efSpace.groupValues[1])
            val a = parseDigitOrO(efSpace.groupValues[2])
            if (f != null && a != null && f <= 15 && a <= 15) return ParsedScore(f, a, efSpace.range)
        }
        val efJoined = SCORE_EF6_JOINED_REGEX.findAll(text).firstOrNull { m ->
            clocks.none { c -> m.range.first <= c.range.last && c.range.first <= m.range.last }
        }
        if (efJoined != null) {
            val f = parseDigitOrO(efJoined.groupValues[1])
            val a = parseDigitOrO(efJoined.groupValues[2])
            if (f != null && a != null && f <= 15 && a <= 15) return ParsedScore(f, a, efJoined.range)
        }
        return null
    }

    private fun liveHudControlCount(text: String): Int {
        var count = 0
        for (p in LIVE_HUD_PATTERNS) {
            if (p.containsMatchIn(text)) count++
        }
        return count
    }

    private fun logWarn(msg: String) {
        try { android.util.Log.w("MatchState", msg) } catch (_: Throwable) { }
    }

    /** Parse already-OCR'd text. Pure regex over the given string; no I/O. */
    fun observe(text: String, nowMs: Long = System.currentTimeMillis()): MatchState {
        if (text.isBlank()) return state
        // LIGHTWEIGHT-2E5 (7): card/foul keywords in this tick's text.
        val cardKind = CARD_REGEX.find(text)?.groupValues?.get(1)?.uppercase() ?: ""
        val foulSeen = FOUL_REGEX.containsMatchIn(text)
        val fulltime = FULLTIME_REGEX.containsMatchIn(text)
        fulltimeStreak = if (fulltime) fulltimeStreak + 1 else 0
        val fulltimeConfirmed = fulltimeStreak >= FULLTIME_TEXT_MIN_STREAK
        val minuteMatch = MINUTE_REGEX.find(text)
        val clockMatches = CLOCK_REGEX.findAll(text).toList()
        val scoreMatch = findScore(text, clockMatches)
        val menuVeto = MENU_VETO_REGEX.containsMatchIn(text)
        val hudControls = if (menuVeto) 0 else liveHudControlCount(text)

        // Latch a valid score for the clock-only ticks that follow it.
        if (scoreMatch != null) {
            lastScoreFor = scoreMatch.forGoals
            lastScoreAgainst = scoreMatch.againstGoals
            lastScoreMs = nowMs
        }
        // Clock: pick the clock span closest to the score span, not the first MM:SS.
        val clockMatch = scoreMatch?.let { s ->
            clockMatches.minByOrNull { c ->
                val d = if (c.range.last < s.range.first) s.range.first - c.range.last
                else if (s.range.last < c.range.first) c.range.first - s.range.last
                else 0
                d * 2 + if (c.range.last < s.range.first) 1 else 0
            }
        } ?: clockMatches.firstOrNull()

        // Strong live-HUD evidence: either scoreboard + clock, OR >= 2 live gameplay
        // HUD button labels (Through Pass / Match-up / Dash & Pressure / Tackle / Clear)
        // alongside a valid MM:SS clock with no menu/FT veto.
        val strongLiveHud = !fulltime && !menuVeto && (
            (scoreMatch != null && clockMatch != null) ||
            (hudControls >= 2 && clockMatch != null)
        )

        val minute = minuteMatch?.groupValues?.get(1)?.toIntOrNull()
            ?: if (strongLiveHud) {
                clockMatch.groupValues[1].toIntOrNull()
            } else if (state.known && state.phase != MatchPhase.FULLTIME && clockMatch != null &&
                lastScoreMs > 0L && nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS
            ) {
                clockMatch.groupValues[1].toIntOrNull()?.takeIf {
                    it in state.minute..state.minute + LATCHED_CLOCK_MAX_JUMP_MIN
                }
            } else null

        if (minute == null) {
            if (fulltimeConfirmed && state.known) {
                val wasFulltime = state.phase == MatchPhase.FULLTIME
                val done = state.copy(phase = MatchPhase.FULLTIME)
                state = done
                lastUpdatedMs = nowMs
                if (!wasFulltime) {
                    logWarn("FULLTIME via text streak=$fulltimeStreak text=${text.take(200)}")
                    lastFulltimeMs = nowMs
                }
                return done
            }
            if ((cardKind.isNotEmpty() || foulSeen) && state.known) {
                state = state.copy(
                    lastCardKind = if (cardKind.isNotEmpty()) cardKind else state.lastCardKind,
                    lastCardMinute = if (cardKind.isNotEmpty()) state.minute else state.lastCardMinute,
                    lastFoulMinute = if (foulSeen) state.minute else state.lastFoulMinute
                )
                lastUpdatedMs = nowMs
            }
            return state
        }
        if (minute < 0 || minute > 120) return state

        val forGoals = scoreMatch?.forGoals
            ?: if (lastScoreMs > 0L && nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS) lastScoreFor else state.scoreFor
        val againstGoals = scoreMatch?.againstGoals
            ?: if (lastScoreMs > 0L && nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS) lastScoreAgainst else state.scoreAgainst
        val prev = state

        // New match transition out of stale FULLTIME: if the prior match ended in
        // FULLTIME and OCR now sees a live scoreboard/HUD at minute < 85 (without FT text),
        // allow the clock to restart for Match 2 even if the score is 0-0 again.
        val restartingFromFulltime =
            prev.phase == MatchPhase.FULLTIME && !fulltimeConfirmed && strongLiveHud && minute < 85

        // Minute must not run backwards within the same live match and scoreline.
        if (prev.known && !restartingFromFulltime && minute < prev.minute &&
            forGoals == prev.scoreFor && againstGoals == prev.scoreAgainst
        ) return prev

        val phase = when {
            fulltimeConfirmed -> MatchPhase.FULLTIME
            minute >= 61 -> MatchPhase.LATE
            minute >= 31 -> MatchPhase.MID
            else -> MatchPhase.EARLY
        }
        val next = MatchState(
            minute = minute,
            scoreFor = if (restartingFromFulltime && scoreMatch == null) 0 else forGoals,
            scoreAgainst = if (restartingFromFulltime && scoreMatch == null) 0 else againstGoals,
            phase = phase,
            known = true,
            lastCardKind = if (cardKind.isNotEmpty()) cardKind else if (restartingFromFulltime) "" else prev.lastCardKind,
            lastCardMinute = if (cardKind.isNotEmpty()) minute else if (restartingFromFulltime) 0 else prev.lastCardMinute,
            lastFoulMinute = if (foulSeen) minute else if (restartingFromFulltime) 0 else prev.lastFoulMinute
        )
        if (next.phase == MatchPhase.FULLTIME && prev.phase != MatchPhase.FULLTIME) {
            logWarn("FULLTIME via text streak=$fulltimeStreak minute=$minute text=${text.take(200)}")
            lastFulltimeMs = nowMs
        }
        state = next
        lastUpdatedMs = nowMs
        // Post-LMK / mid-match recovery: strong live-HUD evidence (scoreboard+clock or
        // >=2 live control buttons+clock) arms GamePlanGate cleanly in CLOSED state if
        // not already armed since the last FULLTIME.
        if (strongLiveHud && next.phase != MatchPhase.FULLTIME) {
            try { GamePlanGate.armFromLiveHud(nowMs) } catch (_: Throwable) { }
        }
        return next
    }

    /** A score candidate is usable when it does not overlap any clock span,
     * is not a formation fragment, and both goal counts pass the >15 guard. */
    private fun scoreOk(text: String, m: MatchResult, clocks: List<MatchResult>): Boolean {
        val after = m.range.last + 1
        if (after + 1 < text.length && text[after] == '-' && text[after + 1].isDigit()) return false
        if (clocks.any { c ->
                m.range.first <= c.range.last && c.range.first <= m.range.last
            }
        ) return false
        val f = m.groupValues[1].toIntOrNull() ?: return false
        val a = m.groupValues[2].toIntOrNull() ?: return false
        return f <= 15 && a <= 15
    }

    fun reset() {
        state = MatchState()
        lastUpdatedMs = 0L
        lastScoreFor = 0
        lastScoreAgainst = 0
        lastScoreMs = 0L
        fulltimeStreak = 0
    }

    internal fun resetForTest() {
        reset()
        lastFulltimeMs = 0L
    }
}
