package com.assistant.diagnostic

import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// AGENT PROMOTION (piece 2): crash-bundle assembly for the in-app
// agent's InvestigateLastDeath action. Pure JVM — no Android API,
// no file writes, no threads: every function takes plain inputs and
// returns plain data, so the whole object is unit-testable on the JVM
// (see AgentPromotionPiece2Test). The agent (app module) reads the
// files and hands their contents here; this object only parses and
// formats. It never touches onFrame/collect()/route()/execute() and
// never writes an engine parameter.
object CrashBundleAssembler {
    val antiLatency = com.assistant.latency.EngineAntiLatency(engineName = "CrashBundleAssembler")

    const val BUNDLE_CATEGORY = "AGENT_CRASH_INVESTIGATION"
    const val DEATH_BLOCK_MARKER = "===== ABNORMAL PROCESS DEATH ====="
    const val VERDICT_PREFIX = "VERDICT       : "
    const val DETECTED_PREFIX = "Detected at   : "
    const val MAX_DEATH_BLOCK_CHARS = 12_000
    const val MAX_CRASH_FILE_CHARS = 4_000
    const val MAX_FIELD_LOG_TAIL_BYTES = 131_072L
    const val MAX_HEAL_LOG_TAIL_BYTES = 65_536L
    const val MAX_AGENT_HEAL_BLOCK_CHARS = 1_500

    data class LastDeath(
        val block: String,
        val verdict: String,
        val signature: String,
        val detectedMs: Long,
        val sameSignatureCount: Int
    )

    data class CrashBundle(
        val signature: String,
        val recurrenceCount: Int,
        val detectedMs: Long,
        val summary: String,
        val text: String
    )

    data class BundleInputs(
        val death: LastDeath,
        val javaCrashMarkerPresent: Boolean,
        // null = unreadable (no appContext yet); "" = file absent; else head.
        val nativeCrashHead: String?,
        // name to head of the newest crash_log_<millis>.txt, or null.
        val newestCrashLog: Pair<String, String>?,
        val lastPulseLatency: String,
        val lastPulseRegime: String,
        val pulseSnapshotLine: String,
        val agentSnapshotLine: String,
        val lastAgentHealBlock: String,
        val registryEmpty: Boolean,
        val captureWedged: Boolean
    )

    // ---- pure parsing ----

    fun extractLastDeathBlock(reportText: String): String? {
        val idx = reportText.lastIndexOf(DEATH_BLOCK_MARKER)
        if (idx < 0) return null
        return reportText.substring(idx).take(MAX_DEATH_BLOCK_CHARS)
    }

    fun extractVerdict(block: String): String {
        val line = block.lines().firstOrNull { it.startsWith(VERDICT_PREFIX) } ?: return ""
        return line.removePrefix(VERDICT_PREFIX).trim()
    }

    // Signature = the verdict's leading class ("LOW MEMORY KILL",
    // "NATIVE CRASH", "JAVA EXCEPTION", "EARLY DEATH", "SIGNAL KILL",
    // "UNKNOWN..."). The detail after " - " (memory numbers, OS reason)
    // varies per death and must not split the recurrence count.
    fun signatureOf(verdict: String): String {
        if (verdict.isBlank()) return "UNKNOWN"
        return verdict.substringBefore(" - ").substringBefore(" (").trim().take(80)
    }

    fun extractDetectedMs(block: String): Long {
        val line = block.lines().firstOrNull { it.startsWith(DETECTED_PREFIX) } ?: return 0L
        val ts = line.removePrefix(DETECTED_PREFIX).trim()
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(ts)?.time ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun countSameSignature(reportText: String, signature: String): Int {
        if (signature.isBlank()) return 0
        return reportText.lines().count { line ->
            line.startsWith(VERDICT_PREFIX) && signatureOf(line.removePrefix(VERDICT_PREFIX).trim()) == signature
        }
    }

    fun parseLastDeath(reportText: String): LastDeath? {
        val block = extractLastDeathBlock(reportText) ?: return null
        val verdict = extractVerdict(block)
        val signature = signatureOf(verdict)
        return LastDeath(
            block = block,
            verdict = verdict,
            signature = signature,
            detectedMs = extractDetectedMs(block),
            sameSignatureCount = countSameSignature(reportText, signature)
        )
    }

    // Last line containing the kind token in a log tail. The field log
    // is NOT per-line timestamped (the Grouper prints the timestamp
    // header only when the caller location changes), so no 60 s cut
    // can be proven from the tail alone — the caller labels the lines
    // as "latest in tail at investigation" instead.
    fun extractLastPulseLine(fieldLogTail: String, kind: String): String {
        return fieldLogTail.lines().lastOrNull { kind in it }?.trim()
            ?: "none found in field-log tail"
    }

    // Last agent-heal event in a HealLog tail: the block from the last
    // AGENT_REPAIR / EXEC_AUDIT / AGENT_CRASH_INVESTIGATION header line
    // to the end of its FIX lines, capped. Empty when the agent recorded
    // no repair/audit before the death.
    fun lastAgentHealBlock(healLogTail: String): String {
        val lines = healLogTail.lines()
        val idx = lines.indexOfLast { "AGENT_REPAIR" in it || "EXEC_AUDIT" in it || BUNDLE_CATEGORY in it }
        if (idx < 0) return "none recorded — no agent repair/audit in the HealLog tail before the death"
        return lines.subList(idx, lines.size).joinToString("\n").take(MAX_AGENT_HEAL_BLOCK_CHARS).trim()
    }

    fun newestCrashLog(files: List<Pair<String, Long>>): String? {
        return files.filter { (name, _) ->
            name.startsWith("crash_log_") && name.endsWith(".txt")
        }.maxByOrNull { (_, lastModified) -> lastModified }?.first
    }

    // One-line death summary from the block's own lines (dead process,
    // survived, memory then) for the CODE_FIX_NEEDED block.
    fun extractDeathSummary(block: String): String {
        val wanted = listOf("Dead process", "Survived", "Memory then")
        return block.lines()
            .filter { line -> wanted.any { line.trimStart().startsWith(it) } }
            .joinToString("; ") { it.trim() }
            .ifBlank { "no summary lines in death block" }
    }

    fun permanentFixLead(signature: String): String = when {
        signature.startsWith("NATIVE CRASH") ->
            "Native fault — see native_sig_crash.txt / tombstone in the bundle; fix the faulting native path (do not paper over with a restart)."
        signature.startsWith("JAVA EXCEPTION") ->
            "Java crash — see the newest crash_log file in the bundle; fix the throwing call site."
        signature.startsWith("LOW MEMORY KILL") || signature.startsWith("LIKELY LMK") ->
            "Low-memory kill — app + game exceeded device RAM; reduce steady-state footprint. No safe in-app temp mitigation exists for an LMK."
        signature.startsWith("EARLY DEATH") ->
            "Died within 10 s of start — undetermined from post-mortem files; reproduce from the logged state (DeathWatch block + system view in the bundle)."
        signature.startsWith("SIGNAL KILL") ->
            "Killed by an OS signal — see the signal number in the verdict; reproduce from the logged state."
        else ->
            "Undetermined from post-mortem files — see the DeathWatch block + system view in the bundle; reproduce from the logged state."
    }

    // ---- bounded file reads (pure JVM, no Android API) ----

    fun readTail(file: File, maxBytes: Long): String {
        if (!file.exists() || maxBytes <= 0L) return ""
        return try {
            val len = file.length()
            val skip = maxOf(0L, len - maxBytes)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(skip)
                val size = (len - skip).toInt()
                val bytes = ByteArray(size)
                var read = 0
                while (read < size) {
                    val n = raf.read(bytes, read, size - read)
                    if (n < 0) break
                    read += n
                }
                val text = String(bytes, 0, read, Charsets.UTF_8)
                if (skip > 0L) text.substringAfter('\n', "") else text
            }
        } catch (_: Throwable) {
            ""
        }
    }

    fun readHead(file: File, maxChars: Int): String {
        if (!file.exists() || maxChars <= 0) return ""
        return try {
            file.readText().take(maxChars)
        } catch (_: Throwable) {
            ""
        }
    }

    // ---- bundle assembly ----

    fun assemble(inputs: BundleInputs): CrashBundle {
        val death = inputs.death
        val ts = try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(death.detectedMs))
        } catch (_: Throwable) {
            "?"
        }
        val mitigation = buildString {
            if (inputs.registryEmpty) {
                appendLine("Registry empty at investigation: RepairContributor level 2 (full reset + ensureRegistered) — standing policy branch; re-applies whenever the registry reads empty on a later cycle.")
            }
            if (inputs.captureWedged) {
                appendLine("Capture wedged at investigation (frameAlive=false or decisionAlive=false): RunSelfHealCheck capture restart (checkCaptureThread) — standing policy branch; re-applies whenever capture reads wedged on a later cycle.")
            }
            if (!inputs.registryEmpty && !inputs.captureWedged) {
                appendLine("No trigger condition present at investigation time. No new mitigation invented: the standing branches above re-apply automatically if their condition recurs. LMK / native deaths have no safe in-app temp mitigation — the permanent fix is Muse's (see CODE_FIX_NEEDED).")
            }
        }.trimEnd()
        val summary = "Previous process death: ${death.signature} (recurrence #${death.sameSignatureCount}, detected $ts); verdict: ${death.verdict}"
        val issueId = "AGENT_CRASH_" + death.signature.replace(' ', '_').replace(':', '_').take(60)
        val text = buildString {
            appendLine("AGENT CRASH INVESTIGATION — ${death.signature} (recurrence #${death.sameSignatureCount}, detected $ts)")
            appendLine()
            appendLine("WHAT HAPPENED (DeathWatch, previous session):")
            append(inputs.death.block.trimEnd())
            appendLine()
            appendLine()
            appendLine("JAVA-CRASH MARKER LEFTOVER: ${if (inputs.javaCrashMarkerPresent) "YES — deathwatch java-crash marker still present at investigation" else "no"}")
            appendLine()
            appendLine("NATIVE CRASH FILE (filesDir/native_sig_crash.txt):")
            when (val head = inputs.nativeCrashHead) {
                null -> appendLine("unavailable — no appContext yet (OverlayService not started); the native logger path is set in App.onCreate, the file itself could not be read this cycle")
                "" -> appendLine("absent — no native crash was recorded by the in-process signal handler")
                else -> appendLine(head.trimEnd())
            }
            appendLine()
            appendLine("NEWEST PER-CRASH FILE:")
            val newest = inputs.newestCrashLog
            if (newest == null) {
                appendLine("none — no crash_log_<millis>.txt under /sdcard/Splendor-Assist")
            } else {
                appendLine("${newest.first}:")
                appendLine(newest.second.trimEnd().ifBlank { "(empty)" })
            }
            appendLine()
            appendLine("LAST PULSE LINES (latest in the field-log tail at investigation; the tail is not per-line timestamped, so these are the last lines written before the death plus any written since restart):")
            appendLine("  PULSE_LATENCY: ${inputs.lastPulseLatency}")
            appendLine("  PULSE_REGIME: ${inputs.lastPulseRegime}")
            appendLine("LIVE PULSE SNAPSHOT AT INVESTIGATION: ${inputs.pulseSnapshotLine}")
            appendLine()
            appendLine("AGENT STATE AT INVESTIGATION: ${inputs.agentSnapshotLine}")
            appendLine()
            appendLine("LAST TEMP FIXES BEFORE DEATH (HealLog tail):")
            appendLine(inputs.lastAgentHealBlock)
            appendLine()
            appendLine("TRIGGER CONDITIONS AT INVESTIGATION / RECURRENCE MITIGATION:")
            appendLine(mitigation)
            appendLine()
            appendLine("=".repeat(60))
            appendLine("CODE FIX NEEDED [${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())}] — $issueId")
            appendLine("=".repeat(60))
            appendLine("  Death signature : ${death.signature} (recurrence #${death.sameSignatureCount})")
            appendLine("  Verdict         : ${death.verdict}")
            appendLine("  Detected at     : $ts")
            appendLine("  What happened   : ${extractDeathSummary(death.block)}")
            appendLine("  Temp mitigation : ${mitigation.replace("\n", " ")}")
            appendLine("  Permanent fix   : ${permanentFixLead(death.signature)}")
            appendLine("=".repeat(60))
        }
        return CrashBundle(
            signature = death.signature,
            recurrenceCount = death.sameSignatureCount,
            detectedMs = death.detectedMs,
            summary = summary,
            text = text
        )
    }
}
