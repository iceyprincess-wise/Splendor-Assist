package com.assistant.overlay.interceptor

object GoalkeeperExecutionEngine {

    // Letter G (G3): the DIVE_LEFT / DIVE_RIGHT branches below are
    // exhaustive-mapping entries for enum values the router currently
    // never emits (its post arms were deleted as proven-unreachable
    // shadowing; Q65-5 reorder, Ed's call, would revive them). They are
    // kept deliberately: both `when`s must be exhaustive over
    // GoalkeeperAction, so deleting a branch would need an else/throw.
    // The RECOVER *action* is live — OmnipotentGoalkeeperEngine produces
    // RECOVER (item 12 A9) — but its live vector is RecoveryVectorEngine's,
    // not vectorFor(RECOVER): the fallback at the offer site never fires
    // (finalAction==RECOVER implies recoveryVector != null, and the router
    // never emits RECOVER). The RECOVER and TRACK arms below are
    // exhaustive-mapping entries only, same status as DIVE_LEFT/DIVE_RIGHT:
    // TRACK is "do nothing" (the offer is skipped at the Omnipotent
    // engine), and both arms are kept so the `when`s stay exhaustive.
    // No64-D32: the producing action engine's name, for the dispatch log.
    // GK save offers used to carry engine="OmnipotentGoalkeeperEngine" (the
    // offerer), so a dispatch line could never say which action engine
    // fired — and actionClass is null on GK offers, so the line printed
    // action=? as well. The Omnipotent offer site sets
    // engine = engineNameFor(finalAction), so dispatch lines now read
    // engine=<ActionEngineName>. Pure (no Android, no I/O) — pinned.
    fun engineNameFor(action: GoalkeeperAction): String {
        return when (action) {
            GoalkeeperAction.DIVE_LEFT -> "DiveLeftActionEngine"
            GoalkeeperAction.DIVE_RIGHT -> "DiveRightActionEngine"
            GoalkeeperAction.DIVE_BOTTOM_LEFT -> "BottomLeftActionEngine"
            GoalkeeperAction.DIVE_BOTTOM_RIGHT -> "BottomRightActionEngine"
            GoalkeeperAction.BLOCK_LEFT -> "BlockLeftActionEngine"
            GoalkeeperAction.BLOCK_RIGHT -> "BlockRightActionEngine"
            GoalkeeperAction.RUSH_OUT -> "RushOutActionEngine"
            GoalkeeperAction.CLAIM_CROSS -> "CrossClaimActionEngine"
            GoalkeeperAction.PUNCH_CROSS -> "CrossPunchActionEngine"
            GoalkeeperAction.RECOVER -> "HoldPositionActionEngine"
            GoalkeeperAction.TRACK -> "HoldPositionActionEngine"
            GoalkeeperAction.JUMP_TOP_CENTER -> "JumpTopCenterActionEngine"
            GoalkeeperAction.JUMP_TOP_LEFT -> "JumpTopLeftActionEngine"
            GoalkeeperAction.JUMP_TOP_RIGHT -> "JumpTopRightActionEngine"
            GoalkeeperAction.REACH_LEFT_CENTER -> "ReachLeftCenterActionEngine"
            GoalkeeperAction.REACH_RIGHT_CENTER -> "ReachRightCenterActionEngine"
            GoalkeeperAction.CATCH_CENTER -> "CatchCenterActionEngine"
            GoalkeeperAction.REFLEX_CENTER -> "ReflexCenterActionEngine"
            GoalkeeperAction.PARRY_BOTTOM_CENTER -> "ParryBottomCenterActionEngine"
            GoalkeeperAction.AERIAL_CLAIM -> "AerialClaimActionEngine"
            GoalkeeperAction.REBOUND_SAVE -> "ReboundSaveActionEngine"
        }
    }

    fun vectorFor(
        action: GoalkeeperAction,
        width: Float,
        height: Float
    ): FloatArray {

        val vector = when (action) {

            GoalkeeperAction.DIVE_LEFT ->
                DiveLeftActionEngine.vector(width, height)

            GoalkeeperAction.DIVE_RIGHT ->
                DiveRightActionEngine.vector(width, height)

            GoalkeeperAction.DIVE_BOTTOM_LEFT ->
                BottomLeftActionEngine.vector(width, height)

            GoalkeeperAction.DIVE_BOTTOM_RIGHT ->
                BottomRightActionEngine.vector(width, height)

            GoalkeeperAction.BLOCK_LEFT ->
                BlockLeftActionEngine.vector(width, height)

            GoalkeeperAction.BLOCK_RIGHT ->
                BlockRightActionEngine.vector(width, height)

            GoalkeeperAction.RUSH_OUT ->
                RushOutActionEngine.vector(width, height)

            GoalkeeperAction.CLAIM_CROSS ->
                CrossClaimActionEngine.vector(width, height)

            GoalkeeperAction.PUNCH_CROSS ->
                CrossPunchActionEngine.vector(width, height)

            GoalkeeperAction.RECOVER ->
                HoldPositionActionEngine.vector(width, height)

            GoalkeeperAction.TRACK ->
                HoldPositionActionEngine.vector(width, height)

            GoalkeeperAction.JUMP_TOP_CENTER ->
                JumpTopCenterActionEngine.vector(width, height)

            GoalkeeperAction.JUMP_TOP_LEFT ->
                JumpTopLeftActionEngine.vector(width, height)

            GoalkeeperAction.JUMP_TOP_RIGHT ->
                JumpTopRightActionEngine.vector(width, height)

            GoalkeeperAction.REACH_LEFT_CENTER ->
                ReachLeftCenterActionEngine.vector(width, height)

            GoalkeeperAction.REACH_RIGHT_CENTER ->
                ReachRightCenterActionEngine.vector(width, height)

            GoalkeeperAction.CATCH_CENTER ->
                CatchCenterActionEngine.vector(width, height)

            GoalkeeperAction.REFLEX_CENTER ->
                ReflexCenterActionEngine.vector(width, height)

            GoalkeeperAction.PARRY_BOTTOM_CENTER ->
                ParryBottomCenterActionEngine.vector(width, height)

            GoalkeeperAction.AERIAL_CLAIM ->
                AerialClaimActionEngine.vector(width, height)

            GoalkeeperAction.REBOUND_SAVE ->
                ReboundSaveActionEngine.vector(width, height)
        }

        // No64-D25 (F5): joystick-driven actions start on the trained
        // joystick centre, not on the fixed (0.50w, 0.72h) point — the old
        // start touched no control. Only the zero-length HOLD/TRACK/RECOVER
        // vectors keep their (no-op) starts now — item 12 (C6) re-anchored
        // JUMP_TOP_*, RUSH_OUT, CLAIM/PUNCH/AERIAL and REBOUND_SAVE too.
        // ControlMappingTrainer.joystickCenterX/Y() are the probed
        // constants (0.182, 0.648); a zero/unset centre falls back to the
        // engine's own start (the vector is left untouched).
        //
        // Item 12 (C6): that exclusion was the same defect in the other
        // half — JUMP_TOP_* (the top-corner save, the stunning-shot
        // family), RUSH_OUT, CLAIM/PUNCH/AERIAL and REBOUND_SAVE all
        // start at the same off-control (0.50w, 0.72–0.82h) point, so
        // their swipes could be dispatched yet touch no control. They
        // are re-anchored here too. Ends are unchanged everywhere (the
        // direction/height each action encodes). RushOutActionEngine's
        // bias/adaptive start scaling is superseded by the anchor — it
        // scaled a start that touched no control, so nothing live is
        // lost; the rush END (0.20h) is untouched.
        return when (action) {
            GoalkeeperAction.DIVE_LEFT,
            GoalkeeperAction.DIVE_RIGHT,
            GoalkeeperAction.DIVE_BOTTOM_LEFT,
            GoalkeeperAction.DIVE_BOTTOM_RIGHT,
            GoalkeeperAction.BLOCK_LEFT,
            GoalkeeperAction.BLOCK_RIGHT,
            GoalkeeperAction.REACH_LEFT_CENTER,
            GoalkeeperAction.REACH_RIGHT_CENTER,
            GoalkeeperAction.CATCH_CENTER,
            GoalkeeperAction.REFLEX_CENTER,
            GoalkeeperAction.PARRY_BOTTOM_CENTER,
            GoalkeeperAction.JUMP_TOP_LEFT,
            GoalkeeperAction.JUMP_TOP_RIGHT,
            GoalkeeperAction.JUMP_TOP_CENTER,
            GoalkeeperAction.RUSH_OUT,
            GoalkeeperAction.CLAIM_CROSS,
            GoalkeeperAction.PUNCH_CROSS,
            GoalkeeperAction.AERIAL_CLAIM,
            GoalkeeperAction.REBOUND_SAVE -> {
                val joyX = com.assistant.ControlMappingTrainer.joystickCenterX()
                val joyY = com.assistant.ControlMappingTrainer.joystickCenterY()
                if (joyX > 0f && joyY > 0f && width > 0f && height > 0f) {
                    val oldStartX = vector[0]
                    val oldStartY = vector[1]
                    val newStartX = (width * joyX).coerceIn(0f, width - 1f)
                    val newStartY = (height * joyY).coerceIn(0f, height - 1f)
                    val dx = vector[2] - oldStartX
                    val dy = vector[3] - oldStartY
                    vector[0] = newStartX
                    vector[1] = newStartY
                    vector[2] = (newStartX + dx).coerceIn(0f, width - 1f)
                    vector[3] = (newStartY + dy).coerceIn(0f, height - 1f)
                }
                vector
            }

            else -> vector
        }
    }
}
