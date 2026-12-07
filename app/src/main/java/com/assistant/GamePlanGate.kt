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

    @Volatile private var state: GateState = GateState.IDLE
    @Volatile private var streak: Int = 0
    @Volatile private var armedAtMs: Long = 0L
    @Volatile private var closedAtMs: Long = 0L
    @Volatile private var closeDetermined: Boolean = true

    fun currentState(): GateState = state
    fun armedAtMs(): Long = armedAtMs

    /** True iff a game plan page armed the gate after the last FULLTIME flip. */
    fun armedSince(lastFulltimeMs: Long): Boolean =
        armedAtMs > 0L && armedAtMs > lastFulltimeMs

    /** Null when armed; the deny reason otherwise (for the G4 reject line). */
    fun denyReason(lastFulltimeMs: Long): String? =
        if (armedSince(lastFulltimeMs)) null
        else if (armedAtMs == 0L) "not-armed" else "stale-arm"

    /** Called from App.onCreate beside MatchStateEngine.reset(). */
    fun reset() {
        state = GateState.IDLE
        streak = 0
        armedAtMs = 0L
        closedAtMs = 0L
        closeDetermined = true
    }

    /**
     * One OCR tick. [nowMs] defaults to the wall clock; the harness passes
     * a fake clock. A skipped tick never calls this, so a skip is neutral
     * (the streak holds).
     */
    fun observe(text: String, blocks: List<GateBlock>, nowMs: Long = System.currentTimeMillis()) {
        val veto = containsFullTime(text)
        val primary = hasPrimary(blocks)
        val support = supportLeg(blocks)
        val confirmed = !veto && primary && support != null
        when (state) {
            GateState.IDLE, GateState.CLOSED -> {
                if (confirmed) {
                    streak = 1
                    state = GateState.ARMING
                    log("GATE_EVAL primary=true support=$support veto=false streak=1")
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
                        // EXEC fix (Ed 2026-12-07): the page carries no
                        // clock/score, so the match would never become
                        // known and isLiveMatchPlay would die at its first
                        // check. The arm itself is the match proof.
                        try { MatchStateEngine.markKnownFromGamePlan(nowMs) } catch (_: Throwable) { }
                        log("GATE_ARM streak=$streak armedAtMs=$armedAtMs")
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
                    closeDetermined = false
                }
            }
        }
        // A close is determined on the ticks that follow it: the gate
        // watches for MatchStateEngine latching known (HUD followed the
        // page) or 60 s passing with no known (user pressed Back).
        if (state == GateState.CLOSED && !closeDetermined) watchClose(nowMs)
    }

    private fun watchClose(nowMs: Long) {
        if (closeDetermined) return
        val known = try { MatchStateEngine.current().known } catch (_: Throwable) { false }
        if (known) {
            closeDetermined = true
            log("GATE_CLOSE reason=hud armedAtMs=$armedAtMs")
        } else if (nowMs - closedAtMs > CLOSE_WATCH_MS) {
            closeDetermined = true
            armedAtMs = 0L
            log("GATE_CLOSE reason=backout armedAtMs=0")
        }
    }

    private fun hasPrimary(blocks: List<GateBlock>): Boolean =
        blocks.any { b ->
            b.cx in BUTTON_LEFT..BUTTON_RIGHT && b.cy in BUTTON_TOP..BUTTON_BOTTOM &&
                lettersOnly(b.text).contains("tomatch")
        }

    /** Returns the matching supporting leg, or null. OR-based by design. */
    private fun supportLeg(blocks: List<GateBlock>): String? {
        if (blocks.any { lettersOnly(it.text).contains("collectivestrength") }) return "collective-strength"
        if (blocks.any { lettersOnly(it.text).contains("longballcounter") }) return "long-ball-counter"
        if (blocks.any { it.text.replace("\\s".toRegex(), "").contains("4-3-1-2") }) return "formation"
        return null
    }

    private fun hasSupport(blocks: List<GateBlock>): Boolean = supportLeg(blocks) != null

    private fun containsFullTime(text: String): Boolean =
        lettersOnly(text).contains("fulltime")

    /** Lowercase, letters only ("To Match >" -> "tomatch"; "Full Time" -> "fulltime"). */
    private fun lettersOnly(s: String): String =
        s.lowercase(java.util.Locale.ROOT).filter { it in 'a'..'z' }

    private fun log(msg: String) {
        try { RuntimeLogger.log(msg, "GATE") } catch (_: Throwable) { }
    }
}
