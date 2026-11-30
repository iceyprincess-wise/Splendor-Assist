package com.assistant

/**
 * MANUAL MATCH SWITCH (v343, Ed 2026-11-30 ~23:13 WAT).
 *
 * The user asserted what OCR could not prove: "I am playing a match
 * now." OCR is heavy work and the score/clock at the top of the
 * screen is often not visible to the app — in the v342 90-min match
 * the score+clock conjunction fired twice (minute 3, then 53) and
 * the EXEC gate rejected 1,897 dispatches for "no fresh known match
 * state" while the frame stayed fresh and trusted.
 *
 * SINGLE OWNER of the manual live-match flag. The Mod Menu inner
 * panel switch toggles it; GestureExecutionAuthority reads it. Same
 * object on both sides — no copy, no second flag, no persistence.
 *
 * Default OFF. In-memory only, deliberately NOT persisted: a stale
 * ON must never survive a process restart. The user turns it ON when
 * a match starts and OFF when the 90 minutes are done.
 *
 * acceptsLivePlay() is the whole manual decision, kept pure so it
 * can be unit-tested on a plain JVM: ON + trusted frame + fresh
 * frame (<= 10 s) admits. It bypasses ONLY the OCR match-state
 * proof (known/phase). Every other gate in execute() — package,
 * foreground, injection lock, UiExecutionGate, touch/desync —
 * runs unchanged, before and after G4.
 */
object ManualMatchState {
    private const val FRAME_MAX_AGE_MS = 10_000L

    @Volatile
    private var matchLive: Boolean = false

    fun isMatchLive(): Boolean = matchLive

    fun setMatchLive(on: Boolean) {
        matchLive = on
    }

    /** Pure manual-live decision: flag ON, frame trusted, frame fresh. */
    fun acceptsLivePlay(frameTrusted: Boolean, frameAgeMs: Long): Boolean =
        matchLive && frameTrusted && frameAgeMs >= 0 && frameAgeMs <= FRAME_MAX_AGE_MS
}
