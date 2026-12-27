package com.assistant.runtime

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class EngineExecutionTelemetryTest {

    @Before
    fun setUp() {
        EngineExecutionTelemetry.reset()
    }

    @After
    fun tearDown() {
        GameplayEngineRegistry.resetAll()
        EngineExecutionTelemetry.reset()
    }

    @Test
    fun lifecycleTransitionsFromReadyToDegradedToActive() {
        val empty = EngineExecutionTelemetry.snapshotFor("KickingPosture")
        assertEquals(EngineLifecycleState.READY, empty.lifecycleState)
        assertEquals(0L, empty.contributed)
        assertEquals(0L, empty.dispatched)

        EngineExecutionTelemetry.recordContributed("KickingPosture", nowMs = 1_000L)
        EngineExecutionTelemetry.recordArbitrated("KickingPosture")
        EngineExecutionTelemetry.recordBlocked("KickingPosture", "no-touch-move")

        val degraded = EngineExecutionTelemetry.snapshotFor("KickingPosture")
        assertEquals(EngineLifecycleState.DEGRADED, degraded.lifecycleState)
        assertEquals(1L, degraded.contributed)
        assertEquals(1L, degraded.arbitrated)
        assertEquals(0L, degraded.authorized)
        assertEquals(0L, degraded.dispatched)
        assertEquals(1L, degraded.blocked)
        assertEquals(1L, degraded.blockedNoTouch)
        assertEquals("no-touch-move", degraded.lastBlockedReason)
        assertEquals(1_000L, degraded.lastContributedMs)

        EngineExecutionTelemetry.recordAuthorized("KickingPosture")
        EngineExecutionTelemetry.recordRouted("KickingPosture")
        EngineExecutionTelemetry.recordDispatched("KickingPosture", nowMs = 1_050L)
        EngineExecutionTelemetry.recordOutcome("KickingPosture", confirmed = true)

        val active = EngineExecutionTelemetry.snapshotFor("KickingPosture")
        assertEquals(EngineLifecycleState.ACTIVE, active.lifecycleState)
        assertEquals(1L, active.authorized)
        assertEquals(1L, active.routed)
        assertEquals(1L, active.dispatched)
        assertEquals(1_050L, active.lastDispatchedMs)
        assertEquals(1L, active.effectConfirmed)
        assertEquals(0L, active.effectFailed)
    }

    @Test
    fun blockedReasonBucketsAreCountedAccurately() {
        val engine = "TestEngine"
        EngineExecutionTelemetry.recordBlocked(engine, "no-touch-move")
        EngineExecutionTelemetry.recordBlocked(engine, "intent-held")
        EngineExecutionTelemetry.recordBlocked(engine, "user-pass-channel")
        EngineExecutionTelemetry.recordBlocked(engine, "intent-opposed")
        EngineExecutionTelemetry.recordBlocked(engine, "reactive-cooldown")
        EngineExecutionTelemetry.recordBlocked(engine, "choose-null")
        EngineExecutionTelemetry.recordBlocked(engine, "budget-deferred")
        EngineExecutionTelemetry.recordBlocked(engine, "bus-or-budget-rejected")
        EngineExecutionTelemetry.recordBlocked(engine, "dispatch:over-finger")

        val snap = EngineExecutionTelemetry.snapshotFor(engine)
        assertEquals(9L, snap.blocked)
        assertEquals(1L, snap.blockedNoTouch)
        assertEquals(2L, snap.blockedIntentHeld)
        assertEquals(1L, snap.blockedIntentOpposed)
        assertEquals(1L, snap.blockedCooldown)
        assertEquals(1L, snap.blockedChooseNull)
        assertEquals(2L, snap.blockedBusOrBudget)
        assertEquals(1L, snap.blockedDispatch)
        assertEquals("dispatch:over-finger", snap.lastBlockedReason)
    }

    @Test
    fun actionIntentConvertsToContributionFaithfully() {
        val intent = ActionIntent(
            intent = ActionIntentType.POSTURE_OPEN,
            actionClass = ActionClass.MOVE,
            sourceEngine = "KickingPosture",
            confidence = 0.88f,
            urgency = 0.60f,
            authority = 0.58f,
            targetX = 240f,
            targetY = 160f,
            durationHintMs = 64L,
            aimOriginX = 200f,
            aimOriginY = 144f,
            aimEntityId = 7,
            targetEntityId = 7,
            actionPhase = ActionPhase.PREPARATION,
            expectedEffect = "carrier-posture-open"
        )
        val c = intent.toContribution()
        assertEquals("KickingPosture", c.engine)
        assertEquals(ActionClass.MOVE, c.actionClass)
        assertEquals(240f, c.targetX, 0.001f)
        assertEquals(160f, c.targetY, 0.001f)
        assertEquals(0.58f, c.authority, 0.001f)
        assertEquals(0.88f, c.confidence, 0.001f)
        assertEquals(64L, c.durationHintMs)
        assertEquals(200f, c.aimOriginX ?: -1f, 0.001f)
        assertEquals(144f, c.aimOriginY ?: -1f, 0.001f)
        assertEquals(7, c.aimEntityId)
        assertEquals(7, c.targetEntityId)
    }

    @Test
    fun resetClearsAllStateAndSummarySnapshotReflectsCounters() {
        EngineExecutionTelemetry.recordContributed("EngineA")
        EngineExecutionTelemetry.recordOutcome("EngineA", confirmed = false)
        assertTrue(EngineExecutionTelemetry.summarySnapshot()["EngineA"]!!.contains("eff=0/1"))
        assertEquals(1, EngineExecutionTelemetry.allSnapshots().size)

        EngineExecutionTelemetry.reset()
        assertTrue(EngineExecutionTelemetry.allSnapshots().isEmpty())
        assertTrue(EngineExecutionTelemetry.summarySnapshot().isEmpty())
        assertEquals(EngineLifecycleState.READY, EngineExecutionTelemetry.snapshotFor("EngineA").lifecycleState)
    }

    @Test
    fun registryCollectAndResetPopulateAndClearTelemetry() {
        val name = "DummyTelemetryContributor"
        val contributor = object : GameplayContributor {
            override val engineName: String = name
            override val capabilities: Set<EngineCapability> = setOf(EngineCapability.MOVEMENT)
            override fun fastGate(frame: RuntimeFrame): Boolean = frame.trusted
            override fun contribute(frame: RuntimeFrame): EngineContribution = EngineContribution(
                engine = name,
                actionClass = ActionClass.MOVE,
                targetX = 240f,
                targetY = 144f,
                authority = 0.6f,
                confidence = 0.9f,
                durationHintMs = 64L
            )
        }
        val frame = RuntimeFrame(
            frameId = 1L,
            timestampMs = 1_000L,
            hasBall = true,
            ballX = 200f,
            ballY = 144f,
            playerCount = 1,
            opponentCount = 0,
            laneCount = 0,
            viableLaneCount = 0,
            passTargetX = 0f,
            passTargetY = 0f,
            bestLaneConfidence = 0f,
            defenderDensity = 0f,
            zones = ZoneDistribution(),
            confidence = 0.9f,
            enabled = true,
            panic = false,
            captureWidth = 640f,
            captureHeight = 288f
        )
        GameplayEngineRegistry.resetAll()
        assertTrue(GameplayEngineRegistry.register(contributor))

        assertEquals(1, GameplayEngineRegistry.collect(frame).size)
        assertEquals(1L, EngineExecutionTelemetry.snapshotFor(name).contributed)
        assertTrue((GameplayEngineRegistry.lastContributedMsSnapshot()[name] ?: 0L) > 0L)

        assertEquals(1, GameplayEngineRegistry.collectForEngines(frame, setOf(name)).size)
        assertEquals(2L, EngineExecutionTelemetry.snapshotFor(name).contributed)
        assertEquals(2L, GameplayEngineRegistry.contributedSnapshot()[name])

        GameplayEngineRegistry.resetAll()
        assertTrue(GameplayEngineRegistry.lastContributedMsSnapshot().isEmpty())
        assertTrue(EngineExecutionTelemetry.allSnapshots().isEmpty())
        assertEquals(0L, EngineExecutionTelemetry.snapshotFor(name).contributed)
    }
}
