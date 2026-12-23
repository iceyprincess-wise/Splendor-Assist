package com.assistant.runtime

import com.assistant.diagnostic.CrashBundleAssembler
import org.junit.Assert.*
import org.junit.Test

/**
 * AGENT PROMOTION (piece 2): crash-bundle assembly. Pure-JVM tests —
 * they touch no Android API: the assembler parses plain strings and
 * reads plain files, so every branch below is behaviour-verified here
 * and the policy/verifier branches are compile-verified here and
 * behaviour-verified by CI (their decide() path reads the
 * RuntimeDecisionLoop / GEA / DeathWatch snapshots, which are not
 * JVM-test-safe).
 */
class AgentPromotionPiece2Test {

    private fun sampleBlock(
        verdict: String,
        detected: String = "2026-12-10 02:04:39"
    ): String = """
===== ABNORMAL PROCESS DEATH =====
Detected at   : $detected
Dead process  : com.assistant.overlay  (pid 651)
Session began : 2026-12-10 01:53:51
Last heartbeat: 2026-12-10 02:04:24
Survived      : at least 641s (last beat) / at most 648s (at detection)
Memory then   : avail=134MB threshold=216MB lowMemory=true
Java crash    : NO
VERDICT       : $verdict
==================================
""".trimIndent()

    @Test fun extractLastDeathBlockReturnsNullWhenNone() {
        assertNull(CrashBundleAssembler.extractLastDeathBlock("no death here"))
    }

    @Test fun extractLastDeathBlockReturnsLastOfTwo() {
        val report = sampleBlock("EARLY DEATH - died 4s after start (x)") +
            "\n" + sampleBlock("LOW MEMORY KILL - 134MB free vs 216MB threshold (y)")
        val block = CrashBundleAssembler.extractLastDeathBlock(report)
        assertNotNull(block)
        assertTrue(block!!.contains("LOW MEMORY KILL"))
        assertFalse(block.contains("EARLY DEATH"))
    }

    @Test fun signatureStripsDetail() {
        assertEquals(
            "LOW MEMORY KILL",
            CrashBundleAssembler.signatureOf("LOW MEMORY KILL - 134MB free vs 216MB threshold (REASON_LOW_MEMORY)")
        )
        assertEquals(
            "NATIVE CRASH",
            CrashBundleAssembler.signatureOf("NATIVE CRASH - native crash (SIGSEGV/SIGABRT) [status=11] (REASON_CRASH_NATIVE)")
        )
        assertEquals("UNKNOWN", CrashBundleAssembler.signatureOf(""))
    }

    @Test fun extractDetectedMsParses() {
        val ms = CrashBundleAssembler.extractDetectedMs(sampleBlock("EARLY DEATH - died 4s after start (x)"))
        assertTrue(ms > 0L)
        // Only the ordering is asserted, not exact millis (the parse
        // uses the device default time zone, so the absolute value
        // shifts with the zone).
        val earlier = CrashBundleAssembler.extractDetectedMs(sampleBlock("x", "2026-12-10 01:00:00"))
        assertTrue(earlier in 1 until ms)
    }

    @Test fun countSameSignatureCountsOnlyMatching() {
        val report = sampleBlock("LOW MEMORY KILL - 134MB free (a)") +
            "\n" + sampleBlock("EARLY DEATH - died 4s (b)") +
            "\n" + sampleBlock("LOW MEMORY KILL - 150MB free (c)")
        assertEquals(2, CrashBundleAssembler.countSameSignature(report, "LOW MEMORY KILL"))
        assertEquals(1, CrashBundleAssembler.countSameSignature(report, "EARLY DEATH"))
        assertEquals(0, CrashBundleAssembler.countSameSignature(report, "NATIVE CRASH"))
    }

    @Test fun parseLastDeathBundlesFields() {
        val report = sampleBlock("LOW MEMORY KILL - 134MB free (a)") +
            "\n" + sampleBlock("LOW MEMORY KILL - 150MB free (c)")
        val death = CrashBundleAssembler.parseLastDeath(report)
        assertNotNull(death)
        assertEquals("LOW MEMORY KILL", death!!.signature)
        assertEquals(2, death.sameSignatureCount)
        assertTrue(death.detectedMs > 0L)
        assertTrue(death.block.contains("VERDICT"))
    }

    @Test fun extractLastPulseLineFindsLast() {
        val tail = "[PULSE] PULSE_LATENCY queueEmaMs=10 visionEmaMs=20\n" +
            "[PULSE] PULSE_REGIME NOMINAL -> LOCAL_MEMORY memoryTier=0->1\n" +
            "[PULSE] PULSE_LATENCY queueEmaMs=12 visionEmaMs=25\n"
        assertTrue(CrashBundleAssembler.extractLastPulseLine(tail, "PULSE_LATENCY").contains("queueEmaMs=12"))
        assertTrue(CrashBundleAssembler.extractLastPulseLine(tail, "PULSE_REGIME").contains("LOCAL_MEMORY"))
        assertEquals(
            "none found in field-log tail",
            CrashBundleAssembler.extractLastPulseLine(tail, "PULSE_FOO")
        )
    }

    @Test fun lastAgentHealBlockFindsLastEvent() {
        val tail = "[10:00:00.000] [WARNING] [AGENT_REPAIR]\n" +
            "  DETECTED: Contributor X dead\n" +
            "  FIX:      Level 1 reset\n" +
            "[10:05:00.000] [INFO] [SOMETHING_ELSE]\n" +
            "  DETECTED: unrelated\n"
        val block = CrashBundleAssembler.lastAgentHealBlock(tail)
        assertTrue(block.contains("AGENT_REPAIR"))
        assertTrue(block.contains("Contributor X dead"))
        assertEquals(
            "none recorded — no agent repair/audit in the HealLog tail before the death",
            CrashBundleAssembler.lastAgentHealBlock("nothing agent here")
        )
    }

    @Test fun newestCrashLogPicksMaxModified() {
        val files = listOf(
            "crash_log_1000.txt" to 1000L,
            "crash_log_3000.txt" to 3000L,
            "crash_log_2000.txt" to 2000L,
            "SplendorHealLog.txt" to 9999L
        )
        assertEquals("crash_log_3000.txt", CrashBundleAssembler.newestCrashLog(files))
        assertNull(CrashBundleAssembler.newestCrashLog(listOf("other.txt" to 1L)))
    }

    @Test fun assembleContainsSignatureRecurrenceAndCodeFix() {
        val death = CrashBundleAssembler.parseLastDeath(
            sampleBlock("LOW MEMORY KILL - 134MB free (a)") +
                "\n" + sampleBlock("LOW MEMORY KILL - 150MB free (c)")
        )!!
        val bundle = CrashBundleAssembler.assemble(
            CrashBundleAssembler.BundleInputs(
                death = death,
                javaCrashMarkerPresent = false,
                nativeCrashHead = "",
                newestCrashLog = null,
                lastPulseLatency = "PULSE_LATENCY queueEmaMs=12",
                lastPulseRegime = "none found in field-log tail",
                pulseSnapshotLine = "congestionFactor=0.0 shedNonGameplay=false forwardLeadMs=0 localDispatchMs=0",
                agentSnapshotLine = "running=true cycles=2 lastAction=NONE lastReason=No decision yet. lastVerification=No verification yet. lastVerified=false",
                lastAgentHealBlock = "none recorded — no agent repair/audit in the HealLog tail before the death",
                registryEmpty = false,
                captureWedged = true
            )
        )
        assertEquals("LOW MEMORY KILL", bundle.signature)
        assertEquals(2, bundle.recurrenceCount)
        assertTrue(bundle.text.contains("AGENT CRASH INVESTIGATION — LOW MEMORY KILL"))
        assertTrue(bundle.text.contains("recurrence #2"))
        assertTrue(bundle.text.contains("CODE FIX NEEDED"))
        assertTrue(bundle.text.contains("AGENT_CRASH_LOW_MEMORY_KILL"))
        assertTrue(bundle.text.contains("RunSelfHealCheck capture restart"))
        assertTrue(bundle.text.contains("reduce steady-state footprint"))
        assertTrue(bundle.text.contains("PULSE_LATENCY queueEmaMs=12"))
        assertTrue(bundle.summary.contains("LOW MEMORY KILL"))
    }

    @Test fun assembleWithNoTriggerNamesNoMitigation() {
        val death = CrashBundleAssembler.parseLastDeath(sampleBlock("NATIVE CRASH - native crash (SIGSEGV) [status=11] (x)"))!!
        val bundle = CrashBundleAssembler.assemble(
            CrashBundleAssembler.BundleInputs(
                death = death,
                javaCrashMarkerPresent = true,
                nativeCrashHead = "signal 11 fault addr 0x0",
                newestCrashLog = "crash_log_123.txt" to "===== SPLENDOR ASSIST CRASH REPORT =====",
                lastPulseLatency = "none found in field-log tail",
                lastPulseRegime = "none found in field-log tail",
                pulseSnapshotLine = "unavailable",
                agentSnapshotLine = "unavailable",
                lastAgentHealBlock = "none recorded — no agent repair/audit in the HealLog tail before the death",
                registryEmpty = false,
                captureWedged = false
            )
        )
        assertTrue(bundle.text.contains("No trigger condition present at investigation time"))
        assertTrue(bundle.text.contains("JAVA-CRASH MARKER LEFTOVER: YES"))
        assertTrue(bundle.text.contains("signal 11 fault addr 0x0"))
        assertTrue(bundle.text.contains("crash_log_123.txt"))
        assertTrue(bundle.text.contains("fix the faulting native path"))
    }
}
