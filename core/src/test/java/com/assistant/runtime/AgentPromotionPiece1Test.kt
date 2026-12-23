package com.assistant.runtime

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * AGENT PROMOTION (piece 1): per-name registry diagnostics + repair.
 * Pure-JVM tests — they touch no Android API and no file I/O:
 * reset() on an unknown name returns before any logging, the snapshot
 * accessors are plain map copies, and resetAll() on an empty registry
 * is silent. The policy/verifier branches are compile-verified here
 * and behaviour-verified by CI (their decide() path reads the
 * RuntimeDecisionLoop / GEA snapshots, which are not JVM-test-safe).
 */
class AgentPromotionPiece1Test {

    @Before fun clearRegistry() {
        GameplayEngineRegistry.resetAll()
    }

    @Test fun resetUnknownNameReturnsFalse() {
        assertFalse(GameplayEngineRegistry.reset("NoSuchContributor"))
    }

    @Test fun snapshotsAreEmptyOnFreshRegistry() {
        assertTrue(GameplayEngineRegistry.contributedSnapshot().isEmpty())
        assertTrue(GameplayEngineRegistry.failuresSnapshot().isEmpty())
    }

    @Test fun snapshotsAreCopies() {
        val contributed = GameplayEngineRegistry.contributedSnapshot()
        val failures = GameplayEngineRegistry.failuresSnapshot()
        // Mutating the returned maps must not affect the live registry.
        (contributed as MutableMap)["injected"] = 1L
        (failures as MutableMap)["injected"] = 1L
        assertFalse(GameplayEngineRegistry.contributedSnapshot().containsKey("injected"))
        assertFalse(GameplayEngineRegistry.failuresSnapshot().containsKey("injected"))
    }
}
