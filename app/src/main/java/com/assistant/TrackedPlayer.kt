package com.assistant

data class TrackedPlayer(

    val id:Int,

    var x:Float,

    var y:Float,

    var velocityX:Float,

    var velocityY:Float,

    var headingRadians:Float = 0f,

    var confidence:Float,

    val isUserTeam:Boolean,

    val isGoalkeeper:Boolean = false,

    var lastSeenFrame:Long,

    // B6: per-player velocity in px/s (PlayerMotionProducer, from the
    // measured inter-update dt). velocityX/Y above stay the EMA-smoothed
    // PER-FRAME displacement — the two spaces must never be mixed.
    // These fields sit LAST (after lastSeenFrame) on purpose: older
    // positional constructors (repo + harness) pass heading/confidence/
    // team/keeper/frame in order, and an insertion before them would
    // silently shift every positional argument.
    var velocityXPerSecond:Float = 0f,

    var velocityYPerSecond:Float = 0f,

    // CURSOR-ID (Phase 5, step 1): true when the detection this track
    // matched THIS frame carried the indicator ring (PlayerDetector).
    // Set fresh every association pass — a coasting track (no match)
    // clears it, so a stale ring can never claim the cursor. Appended
    // LAST, per the B6 note above: positional constructors must not
    // shift. Default false: every existing track starts unmarked.
    var isControlled:Boolean = false,

    // LIGHTWEIGHT-2E (4): identity confidence 0..1 — how stable this
    // track is (consecutive sightings x confidence). Stops the
    // keeper/pass engine switching targets on flickering tracks.
    // Maintained by SceneTracker.update; default 0 = unproven track.
    var consecutiveSeen:Int = 0,
    var identityConfidence:Float = 0f,

    // LIGHTWEIGHT-2E (5): stamina PROXY — measures work done, not
    // physiology (no ground truth exists; honest limit, see
    // SceneTracker). distanceCoveredPx accumulates per-frame
    // displacement; sprintSeconds accumulates time above the sprint
    // threshold; staminaEstimate 1 = fresh, decays with work,
    // recovers slowly at rest, floored at 0.2. Maintained by
    // SceneTracker.update; default 1 = fresh.
    var distanceCoveredPx:Float = 0f,
    var sprintSeconds:Float = 0f,
    var staminaEstimate:Float = 1f

)
