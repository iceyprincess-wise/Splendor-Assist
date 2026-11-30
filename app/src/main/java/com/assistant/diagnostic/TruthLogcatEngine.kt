package com.assistant.diagnostic

import com.assistant.storage.SplendorStorageRoot
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object TruthLogcatEngine {
    private val running = AtomicBoolean(false)

    // No66-D36: the truth file was a `by lazy` val that cached null FOREVER
    // when SplendorStorageRoot was not ready at first access (isReady() is
    // a pure check; the lazy never retried). A tailer started before the
    // All Files grant therefore never wrote a line for the whole process.
    // Resolve it on every write instead: directory() retries initialize()
    // at the point of use (S17-D1), so a later grant heals the writer.
    private fun resolveTruthFile(): File? {
        return try {
            File(SplendorStorageRoot.directory(), "Truth_logcat.txt").also {
                if (!it.exists()) it.createNewFile()
            }
        } catch (_: Throwable) { null }
    }

    /**
     * P2-DEDUP (2026-11-30, v342 session proof): the old start() ran a
     * TruthLogcat-Tail-Thread that tailed Splendor_Field_Logs.txt every
     * 500 ms and copied every matching line VERBATIM into
     * Truth_logcat.txt. The v342 session proved it: 5,167 of 5,204
     * Truth lines (99.3%) were already in the field log, including
     * all 5,133 GK_DECISION lines — the filter (GK_DECISION, GESTURE,
     * CRITICAL, FATAL, ...) selects exactly the lines the field log
     * already holds. Truth was a copy of Field, not a second truth.
     *
     * The tail is DELETED. Truth_logcat.txt now holds only what the
     * field log does NOT have: SYSLOG system lines via
     * [writeSystemLine] (DiagnosticsAuthority, capped at 10 lines per
     * collection). start() stays callable (App.onCreate calls it) and
     * stays idempotent; it just starts no thread any more.
     */
    fun start() {
        running.set(true)
    }

    /**
     * Phase 2 (DiagnosticsAuthority): append one system-log line to
     * Truth_logcat.txt, prefixed SYSLOG. Same file and same fail-open
     * write as the old tailer; the caller caps the volume (max 10 lines
     * per collection) so the 256-deep RuntimeLogger queue is never
     * touched by the system tail.
     */
    fun writeSystemLine(line: String) {
        try {
            resolveTruthFile()?.let {
                java.io.FileOutputStream(it, true).use { fos ->
                    fos.write(("SYSLOG " + line + "\n").toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Throwable) {}
    }
}
