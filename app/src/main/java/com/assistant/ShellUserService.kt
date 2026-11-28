package com.assistant

import java.io.ByteArrayOutputStream

/**
 * Phase 1 foundation: the Shizuku UserService that runs shell commands.
 *
 * This class runs in the Shizuku UserService process as shell (uid 2000),
 * NOT in the app process. That is the whole point: the app process never
 * shells out (zero Runtime.exec / ProcessBuilder in the app process), and
 * the shell-privileged process is a separate process that survives the
 * app process being frozen or killed.
 *
 * This is the ONLY file in the repo allowed to call ProcessBuilder.
 * Every other file must go through [ShizukuShellExecutor.runCommand].
 *
 * Shizuku v13 tries the (Context) constructor first; the Context it
 * passes is NOT a working app Context (most Context APIs do not work in
 * a UserService process) — it is accepted and ignored here on purpose.
 */
class ShellUserService : IShellService.Stub {

    constructor() : super()

    @Suppress("UNUSED_PARAMETER")
    constructor(context: android.content.Context) : super()

    companion object {
        private const val MAX_OUTPUT_BYTES = 64 * 1024
        private const val EXIT_SERVICE_FAILURE = -1
        private const val EXIT_TIMED_OUT = -2
    }

    override fun runCommand(
        argv: Array<String>?,
        timeoutMs: Long,
        stdout: Array<String>?,
        stderr: Array<String>?
    ): Int {
        if (argv == null || argv.isEmpty()) {
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = "empty argv"
            return EXIT_SERVICE_FAILURE
        }
        val safeTimeoutMs = timeoutMs.coerceIn(100L, 120_000L)
        var process: Process? = null
        return try {
            process = ProcessBuilder(argv.toList()).start()
            val proc = process
            val outBytes = ByteArrayOutputStream()
            val errBytes = ByteArrayOutputStream()
            val outThread = Thread { copyCapped(proc.inputStream, outBytes) }
            val errThread = Thread { copyCapped(proc.errorStream, errBytes) }
            outThread.start()
            errThread.start()
            val finished = proc.waitFor(safeTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                outThread.join(1000)
                errThread.join(1000)
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = "TIMEOUT after ${safeTimeoutMs}ms"
                if (stdout != null && stdout.isNotEmpty()) stdout[0] = ""
                return EXIT_TIMED_OUT
            }
            outThread.join(2000)
            errThread.join(2000)
            if (stdout != null && stdout.isNotEmpty()) stdout[0] = outBytes.toString(Charsets.UTF_8.name())
            if (stderr != null && stderr.isNotEmpty()) stderr[0] = errBytes.toString(Charsets.UTF_8.name())
            proc.exitValue()
        } catch (e: Throwable) {
            try {
                if (stderr != null && stderr.isNotEmpty()) stderr[0] = (e.toString())
            } catch (_: Throwable) {
            }
            EXIT_SERVICE_FAILURE
        } finally {
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun copyCapped(input: java.io.InputStream, out: ByteArrayOutputStream) {
        try {
            val buf = ByteArray(8192)
            var remaining = MAX_OUTPUT_BYTES
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read < 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        } catch (_: Throwable) {
        } finally {
            try {
                input.close()
            } catch (_: Throwable) {
            }
        }
    }
}
