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

    // GRACE STALE-SCORE FIX (log 2026-12-01 00:34-00:48, v345): there is NO
    // colon-score pattern any more. The old SCORE_REGEX ("[-:]") matched
    // the menu date "Phase 4: 05/11/2026 03:00" as score 4-5 ("4: 05")
    // with clock 03:00 in the same tick, so a Game Plan / Match History
    // screen acquired a bogus 4-5 at minute 3. A real eFootball scoreboard
    // score is dash-separated ("4 - 5"); a colon is always a clock.
    // Dash-only scores: the colon fallback is deleted, not deprecated.
    private val SCORE_DASH_REGEX = Regex("(\\d{1,2})\\s*-\\s*(\\d{1,2})")
    private val MINUTE_REGEX = Regex("(\\d{1,3})\\s*['’]")
    // EXEC-0 FIX (piece #159): eFootball's scoreboard clock is MM:SS
    // ("67:23"), never "67'" — the old conjunction could never fire.
    private val CLOCK_REGEX = Regex("(\\d{1,3}):([0-5]\\d)")
    private val FULLTIME_REGEX = Regex("(?i)\\bft\\b|full[- ]?time")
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
    // CONSECUTIVE ticks with fulltime text. The minute>=90 branch is
    // unchanged (genuine end of regulation still flips immediately).
    // The flip is also logged with the triggering text — observe()
    // previously logged nothing, which is why the trigger text was
    // unverifiable from the logs.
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

    // EXEC FIX (v342: score+clock fired 2x in a 90-min match, all 1312
    // known-state gate rejects stale >10 s, median 173 s): the score and
    // the clock almost never share one OCR tick — the HUD clock DOES reach
    // OCR ("0:12") but without a score beside it, so the old per-tick
    // conjunction starved the gate. Latch a valid dash-score across ticks
    // (60 s) so a clock-only tick can move the minute. The latch is
    // score-only (dash-separated, <=15, never overlapping a clock span —
    // the same scoreOk discipline); the clock is never latched, so a bare
    // wall clock can never acquire a match on its own. Initial acquisition
    // is unchanged: same-tick score+clock, or an apostrophe minute alone.
    @Volatile private var lastScoreFor = 0
    @Volatile private var lastScoreAgainst = 0
    @Volatile private var lastScoreMs = 0L
    private const val SCORE_LATCH_MAX_AGE_MS = 60_000L
    // Latched-clock minute may only creep: clock ticks arrive ~1.5 s
    // apart, so a genuine advance is +1. +2 admits one OCR misread.
    // A wall clock (22:08) can only slip in when the stored minute is
    // 20-22; it then freezes the minute for <=2 min and never changes
    // the phase — documented residual, gate stays open either way.
    private const val LATCHED_CLOCK_MAX_JUMP_MIN = 2

    fun current(): MatchState = state

    fun lastUpdateMs(): Long = lastUpdatedMs

    /** OCR page-gate arm (Ed 2026-12-07, EXEC fix): the game plan page
     * proves a match is live, but it carries no clock/score, so observe()
     * can never mark the match known from it — isLiveMatchPlay then dies
     * at its first check (state.known) before the gate is even consulted
     * (v363: 802 samples, minute 0, phase UNKNOWN, 418 authority rejects
     * with gateArmed=true). Arming the gate therefore marks the match
     * known: minute 0 / EARLY when nothing is known yet, never clobbering
     * a parsed minute/score. FULLTIME protection stays with the gate:
     * armedSince(lastFulltimeMs) still denies after a FULLTIME flip, and
     * observe() still overwrites minute/phase when real clock text
     * arrives. This also resolves the gate's own close-watch: watchClose
     * waits for known (HUD followed the page) and otherwise clears the
     * arm as a backout after 60 s. */
    fun markKnownFromGamePlan(nowMs: Long) {
        if (state.known) return
        state = MatchState(minute = 0, scoreFor = 0, scoreAgainst = 0, phase = MatchPhase.EARLY, known = true)
        lastUpdatedMs = nowMs
    }

    /** Parse already-OCR'd text. Pure regex over the given string; no I/O. */
    fun observe(text: String): MatchState {
        if (text.isBlank()) return state
        val nowMs = System.currentTimeMillis()
        // LIGHTWEIGHT-2E5 (7): card/foul keywords in this tick's text.
        val cardKind = CARD_REGEX.find(text)?.groupValues?.get(1)?.uppercase() ?: ""
        val foulSeen = FOUL_REGEX.containsMatchIn(text)
        val fulltime = FULLTIME_REGEX.containsMatchIn(text)
        fulltimeStreak = if (fulltime) fulltimeStreak + 1 else 0
        val fulltimeConfirmed = fulltimeStreak >= FULLTIME_TEXT_MIN_STREAK
        val minuteMatch = MINUTE_REGEX.find(text)
        val clockMatches = CLOCK_REGEX.findAll(text).toList()
        // Score: prefer a dash-separated score ("0 - 0"). The general
        // pattern also matches a clock ("67:23" reads as 67-23), so any
        // candidate overlapping a clock span is skipped, and the >15
        // guard still applies. A bare wall clock ("17:19") can therefore
        // never pose as a score.
        val scoreMatch = SCORE_DASH_REGEX.findAll(text).firstOrNull { m ->
            scoreOk(text, m, clockMatches)
        }
        // Latch a valid score for the clock-only ticks that follow it.
        if (scoreMatch != null) {
            lastScoreFor = scoreMatch.groupValues[1].toIntOrNull() ?: lastScoreFor
            lastScoreAgainst = scoreMatch.groupValues[2].toIntOrNull() ?: lastScoreAgainst
            lastScoreMs = nowMs
        }
        // Clock: the scoreboard clock sits next to the score; the
        // status-bar wall clock sits far from it — pick the clock span
        // closest to the score span, not the first MM:SS in the text.
        val clockMatch = scoreMatch?.let { s ->
            clockMatches.minByOrNull { c ->
                // Distance to the score span, doubled so the tie-break
                // below cannot reorder it; on a tie prefer the clock
                // AFTER the score — the scoreboard clock follows the score
                // in OCR text order, the status-bar wall clock precedes it.
                val d = if (c.range.last < s.range.first) s.range.first - c.range.last
                else if (s.range.last < c.range.first) c.range.first - s.range.last
                else 0
                d * 2 + if (c.range.last < s.range.first) 1 else 0
            }
        } ?: clockMatches.firstOrNull()
        // Minute: an apostrophe minute ("67'") is self-authenticating and
        // is accepted alone. A colon clock ("67:23") shares its shape with
        // the status-bar wall clock, so it counts only with a score in the
        // same text (second factor).
        val minute = minuteMatch?.groupValues?.get(1)?.toIntOrNull()
            ?: if (clockMatch != null && scoreMatch != null) {
                clockMatch.groupValues[1].toIntOrNull()
            } else if (state.known && clockMatch != null && lastScoreMs > 0L &&
                nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS
            ) {
                // Latched-score clock tick (see latch comment above):
                // the minute may only creep forward from the stored one.
                clockMatch.groupValues[1].toIntOrNull()?.takeIf {
                    it in state.minute..state.minute + LATCHED_CLOCK_MAX_JUMP_MIN
                }
            } else null
        if (minute == null) {
            if (fulltimeConfirmed && state.known) {
                val wasFulltime = state.phase == MatchPhase.FULLTIME
                val done = state.copy(phase = MatchPhase.FULLTIME)
                state = done
                lastUpdatedMs = System.currentTimeMillis()
                if (!wasFulltime) {
                    android.util.Log.w("MatchState",
                        "FULLTIME via text streak=$fulltimeStreak text=${text.take(200)}")
                    lastFulltimeMs = System.currentTimeMillis()
                }
                return done
            }
            // LIGHTWEIGHT-2E5 (7): no minute this tick, but a card/foul
            // was seen and the match is known — record it against the
            // stored minute; a card without a minute is not recorded.
            if ((cardKind.isNotEmpty() || foulSeen) && state.known) {
                state = state.copy(
                    lastCardKind = if (cardKind.isNotEmpty()) cardKind else state.lastCardKind,
                    lastCardMinute = if (cardKind.isNotEmpty()) state.minute else state.lastCardMinute,
                    lastFoulMinute = if (foulSeen) state.minute else state.lastFoulMinute
                )
                lastUpdatedMs = System.currentTimeMillis()
            }
            return state
        }
        if (minute < 0 || minute > 120) return state
        // No score in this tick: keep the previous scoreline (an
        // apostrophe minute alone still proves live play) — or the
        // latched score when it is fresh (a goal seen in a score-only
        // tick is recorded when the next clock tick moves the minute).
        val forGoals = scoreMatch?.groupValues?.get(1)?.toIntOrNull()
            ?: if (lastScoreMs > 0L && nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS) lastScoreFor else state.scoreFor
        val againstGoals = scoreMatch?.groupValues?.get(2)?.toIntOrNull()
            ?: if (lastScoreMs > 0L && nowMs - lastScoreMs <= SCORE_LATCH_MAX_AGE_MS) lastScoreAgainst else state.scoreAgainst
        val prev = state
        // Minute must not run backwards within the same scoreline —
        // OCR misreads a digit far more often than the clock rewinds.
        if (prev.known && minute < prev.minute &&
            forGoals == prev.scoreFor && againstGoals == prev.scoreAgainst
        ) return prev
        val phase = when {
            fulltimeConfirmed || minute >= 90 -> MatchPhase.FULLTIME
            minute >= 61 -> MatchPhase.LATE
            minute >= 31 -> MatchPhase.MID
            else -> MatchPhase.EARLY
        }
        val next = MatchState(
            minute = minute,
            scoreFor = forGoals,
            scoreAgainst = againstGoals,
            phase = phase,
            known = true,
            // LIGHTWEIGHT-2E5 (7): card/foul recorded against this
            // tick's minute; otherwise the previous values are kept.
            lastCardKind = if (cardKind.isNotEmpty()) cardKind else prev.lastCardKind,
            lastCardMinute = if (cardKind.isNotEmpty()) minute else prev.lastCardMinute,
            lastFoulMinute = if (foulSeen) minute else prev.lastFoulMinute
        )
        if (next.phase == MatchPhase.FULLTIME && prev.phase != MatchPhase.FULLTIME && minute < 90) {
            android.util.Log.w("MatchState",
                "FULLTIME via text streak=$fulltimeStreak minute=$minute text=${text.take(200)}")
            lastFulltimeMs = System.currentTimeMillis()
        }
        state = next
        lastUpdatedMs = System.currentTimeMillis()
        return next
    }

    /** A score candidate is usable when it does not overlap any clock span,
     * is not a formation fragment, and both goal counts pass the >15 guard.
     * GRACE STALE-SCORE FIX: "5-2-3" (formation, log line 7423 "Player to
     * Watch 104 5-2-3") used to latch as score 5-2, and the next clock-only
     * tick ("3:43") then applied the latched 5-2 at minute 3. A dash-score
     * immediately followed by "-<digit>" is a formation chain, never a
     * scoreline, so it is rejected here — before it can reach the latch. */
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

    // GRACE STALE-SCORE FIX: reset() previously had ZERO callers in the
    // whole tree, so a latched score/minute lived in this process singleton
    // until the next acquisition overwrote it. App.onCreate now calls it
    // before RuntimeLogger.initialize() writes SESSION START: a new session
    // starts unknown / 0-0 until OCR proves otherwise. The 60 s in-session
    // latch itself is unchanged.
    fun reset() {
        state = MatchState()
        lastUpdatedMs = 0L
        lastScoreFor = 0
        lastScoreAgainst = 0
        lastScoreMs = 0L
        fulltimeStreak = 0
    }
}
