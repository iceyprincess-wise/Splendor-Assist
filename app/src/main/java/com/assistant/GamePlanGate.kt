package com.assistant

import com.assistant.diagnostic.RuntimeLogger

/**
 * OCR page-gate (Ed, 2026-12-06): the game plan page is the ONLY trusted
 * match-start signal. "We can't just trust FULLTIME, can't trust match
 * starts, can't trust anything else than that particular page."
 *
 * The gate works on the text blocks ML Kit ALREADY produced for the tick
 * (no second OCR pass, no crop, no per-frame work — the same zero-added-load
 * discipline as MatchStateEngine). [HARNESS STUB: this file is the staged
 * apply-piece file; it is compiled standalone in the harness with stub
 * RuntimeLogger / MatchStateEngine — see harness/]
 *
 * Signals (measured from the 1600x720 fixtures; regions are frame fractions):
 *  1. PRIMARY — text "To Match" inside the bottom-right button region
 *     (x 0.744-0.914, y 0.869-0.951). Exists only on this page. The full-time
 *     page has a blue "Next" button in the SAME region — text, not
 *     colour/position, is the discriminator.
 *  2. SUPPORT — phrase "Collective Strength" (anywhere; the 3168 number is
 *     NOT matched — squads change it).
 *  3. SUPPORT — "Long Ball Counter" (top-right).
 *  4. SUPPORT — formation "4-3-1-2" (top-left).
 * Rule (v1): PRIMARY + at least ONE supporting signal + NOT vetoed.
 * Veto: any tick whose text contains "full time" can never confirm.
 *
 * Latch: TWO consecutive confirming ticks (~3.0 s at the 1.5 s cadence).
 * A failed tick resets the streak; a skipped tick is NEUTRAL (the gate is
 * simply not called on a skipped tick, so the streak holds).
 *
 * The gate is an ARMING signal with memory: it closes when the page leaves,
 * leaving armedAtMs behind. isLiveMatchPlay admits iff
 * armedSince(lastFulltimeMs) — armedAtMs after the last FULLTIME flip.
 * Closing with a HUD following keeps the arming; closing with no HUD in
 * 60 s (user pressed Back) clears it.
 */
object GamePlanGate {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "GamePlanGate")

    /**
     * One OCR text block, reduced to what the gate needs: text + centre as
     * frame fractions. Built by the caller (OverlayService) from the ML Kit
     * block's boundingBox + the frame size; blocks with a null box are
     * dropped there (their text still reaches MatchStateEngine via the
     * joined string — only the gate's region match needs a box).
     */
    data class GateBlock(val text: String, val cx: Float, val cy: Float)

    enum class GateState { IDLE, ARMING, ARMED, CLOSED }

    // PRIMARY button region (fractions; px 1190-1462, 626-685 @1600x720).
    private const val BUTTON_LEFT = 0.744f
    private const val BUTTON_RIGHT = 0.914f
    private const val BUTTON_TOP = 0.869f
    private const val BUTTON_BOTTOM = 0.951f

    private const val ARM_STREAK_REQUIRED = 2
    private const val CLOSE_WATCH_MS = 60_000L

    private val FORMATION_REGEX = Regex("\\b[3-5]-[1-5]-[1-4](?:-[1-3])?\\b")
    private val BACKOUT_MENU_REGEX = Regex(
        "(?i)efootball\\s*world|match\\s*pass|\\bmissions\\b|\\bshop\\b|\\bcontract\\b|\\bmy\\s*team\\b"
    )

    @Volatile private var state: GateState = GateState.IDLE
    @Volatile private var streak: Int = 0
    @Volatile private var armedAtMs: Long = 0L
    @Volatile private var closedAtMs: Long = 0L
    @Volatile private var closeDetermined: Boolean = true

    fun currentState(): GateState = state
    fun armedAtMs(): Long = armedAtMs

    /** True iff a game plan page (or verified live HUD) armed the gate after the last FULLTIME flip. */
    fun armedSince(lastFulltimeMs: Long): Boolean =
        armedAtMs > 0L && armedAtMs > lastFulltimeMs

    /** Null when armed and NOT currently sitting on the Game Plan menu; deny reason otherwise. */
    fun denyReason(lastFulltimeMs: Long): String? = when {
        state == GateState.ARMED -> "on-game-plan"
        armedSince(lastFulltimeMs) -> null
        armedAtMs == 0L -> "not-armed"
        else -> "stale-arm"
    }

    /** Called from App.onCreate beside MatchStateEngine.reset(). */
    fun reset() {
        state = GateState.IDLE
        streak = 0
        armedAtMs = 0L
        closedAtMs = 0L
        closeDetermined = true
    }

    /**
     * Post-LMK / mid-match recovery: called ONLY by MatchStateEngine when strong
     * live-match HUD evidence (scoreboard + clock, or >=2 live control buttons + clock)
     * proves the user is already in live play. Never overrides an active Game Plan screen.
     */
    fun armFromLiveHud(nowMs: Long = System.currentTimeMillis()) {
        if (state == GateState.ARMED) return
        val lastFt = try { MatchStateEngine.lastFulltimeMs() } catch (_: Throwable) { 0L }
        if (armedSince(lastFt)) return
        armedAtMs = nowMs
        state = GateState.CLOSED
        closedAtMs = nowMs
        closeDetermined = true
        log("GATE_ARM_LIVE_HUD armedAtMs=$armedAtMs")
    }

    /**
     * One OCR tick. [nowMs] defaults to the wall clock; tests pass a fake clock.
     * A skipped tick never calls this, so a skip is neutral (the streak holds).
     */
    fun observe(text: String, blocks: List<GateBlock>, nowMs: Long = System.currentTimeMillis()) {
        val veto = containsFullTime(text)
        val primary = hasPrimary(blocks)
        val legs = supportLegs(blocks)
        val confirmed = !veto && primary && legs.isNotEmpty()
        val strongConfirm = confirmed && legs.size >= 2
        when (state) {
            GateState.IDLE, GateState.CLOSED -> {
                if (strongConfirm) {
                    // Unmistakable Game Plan page (To Match + >=2 distinct support legs):
                    // arm in 1 tick so fast taps (<3 s) never miss arming.
                    streak = ARM_STREAK_REQUIRED
                    state = GateState.ARMED
                    armedAtMs = nowMs
                    log("GATE_ARM fast=true legs=${legs.joinToString(",")} armedAtMs=$armedAtMs")
                } else if (confirmed) {
                    streak = 1
                    state = GateState.ARMING
                    log("GATE_EVAL primary=true support=${legs.first()} veto=false streak=1")
                } else {
                    streak = 0
                }
            }
            GateState.ARMING -> {
                if (confirmed) {
                    streak += 1
                    if (streak >= ARM_STREAK_REQUIRED) {
                        state = GateState.ARMED
                        armedAtMs = nowMs
                        log("GATE_ARM streak=$streak legs=${legs.joinToString(",")} armedAtMs=$armedAtMs")
                    }
                } else {
                    streak = 0
                    state = GateState.IDLE
                }
            }
            GateState.ARMED -> {
                if (!confirmed) {
                    state = GateState.CLOSED
                    closedAtMs = nowMs
                    if (veto || BACKOUT_MENU_REGEX.containsMatchIn(text)) {
                        // User backed out to main menu or hit Full Time — do NOT arm match.
                        armedAtMs = 0L
                        closeDetermined = true
                        log("GATE_CLOSE reason=backout-menu armedAtMs=0")
                    } else {
                        // User left Game Plan into the match: reset any stale Match 1
                        // FULLTIME state into fresh EARLY 0-0 right now.
                        closeDetermined = false
                        try { MatchStateEngine.markKnownFromGamePlan(nowMs) } catch (_: Throwable) { }
                        log("GATE_CLOSE reason=to-match armedAtMs=$armedAtMs")
                    }
                }
            }
        }
        if (state == GateState.CLOSED && !closeDetermined) watchClose(text, nowMs)
    }

    private fun watchClose(text: String, nowMs: Long) {
        if (closeDetermined) return
        if (BACKOUT_MENU_REGEX.containsMatchIn(text)) {
            closeDetermined = true
            armedAtMs = 0L
            log("GATE_CLOSE reason=backout armedAtMs=0")
            return
        }
        val ms = try { MatchStateEngine.current() } catch (_: Throwable) { MatchState() }
        if (ms.known && ms.phase != com.assistant.runtime.MatchPhase.FULLTIME && ms.minute > 0) {
            closeDetermined = true
            log("GATE_CLOSE reason=hud armedAtMs=$armedAtMs minute=${ms.minute}")
        } else if (nowMs - closedAtMs > CLOSE_WATCH_MS) {
            closeDetermined = true
            // Keep arming only if match is known (not backout); clear if never confirmed.
            if (!ms.known || ms.phase == com.assistant.runtime.MatchPhase.FULLTIME) {
                armedAtMs = 0L
                log("GATE_CLOSE reason=timeout-backout armedAtMs=0")
            } else {
                log("GATE_CLOSE reason=known-hold armedAtMs=$armedAtMs")
            }
        }
    }

    private fun hasPrimary(blocks: List<GateBlock>): Boolean =
        blocks.any { b ->
            b.cx in BUTTON_LEFT..BUTTON_RIGHT && b.cy in BUTTON_TOP..BUTTON_BOTTOM &&
                lettersOnly(b.text).contains("tomatch")
        }

    /** Returns all distinct eFootball v6.2.0 supporting legs present in this tick. */
    private fun supportLegs(blocks: List<GateBlock>): List<String> {
        val found = ArrayList<String>(4)
        var hasCollective = false
        var hasGamePlan = false
        var hasPlaystyle = false
        var hasFormation = false
        var hasSquadUi = false
        for (b in blocks) {
            val letters = lettersOnly(b.text)
            if (!hasCollective && letters.contains("collectivestrength")) {
                hasCollective = true; found.add("collective-strength")
            }
            if (!hasGamePlan && letters.contains("gameplan")) {
                hasGamePlan = true; found.add("game-plan")
            }
            if (!hasPlaystyle && (
                    letters.contains("teamplaystyle") ||
                    letters.contains("longballcounter") ||
                    letters.contains("quickcounter") ||
                    letters.contains("possessiongame") ||
                    letters.contains("outwide") ||
                    letters.contains("longball")
                )
            ) {
                hasPlaystyle = true; found.add("playstyle")
            }
            if (!hasFormation && FORMATION_REGEX.containsMatchIn(b.text)) {
                hasFormation = true; found.add("formation")
            }
            if (!hasSquadUi && (
                    letters.contains("substitutes") ||
                    letters.contains("autopick") ||
                    letters.contains("tactics") ||
                    letters.contains("manager")
                )
            ) {
                hasSquadUi = true; found.add("squad-ui")
            }
        }
        return found
    }

    private fun containsFullTime(text: String): Boolean =
        lettersOnly(text).contains("fulltime")

    /** Lowercase, letters only ("To Match >" -> "tomatch"; "Full Time" -> "fulltime"). */
    private fun lettersOnly(s: String): String =
        s.lowercase(java.util.Locale.ROOT).filter { it in 'a'..'z' }

    private fun log(msg: String) {
        try { RuntimeLogger.log(msg, "GATE") } catch (_: Throwable) { }
    }
}
