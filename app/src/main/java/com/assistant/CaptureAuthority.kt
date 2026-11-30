package com.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.assistant.diagnostic.RuntimeLogger
import java.io.File
import java.nio.ByteBuffer

// Phase 2, piece 2 — CaptureAuthority (the capture seam is NormalizedFrame:
// every backend must produce one; FrameNormalizer.normalize() wraps the raw
// buffer, so nothing downstream knows or cares which backend produced it).
//
// Backend 1 — MediaProjection as today (full 20-30 fps, the whole recovery
// machinery). Backend 2 — the middle branch, Ed's decision (a): the EXISTING
// resilience layer (token reuse + ImageReader replacement + keepalive +
// deferred reauth), wired as the fallback layer, not invented here — the
// authority calls the existing silent heal and reads its verdict.
// Backend 3 — Shizuku screencap polling: `screencap -p` through the shell
// executor, PNG decoded to RGBA, fed to the SAME vision coroutine as
// backend 1 via OverlayService.submitScreencapFrame(). Realistic rate
// ~0.5-2 fps. It is the one path that fills the batch-8 hole (token absent
// from the start — no consent dialog needed), but it needs the Shizuku
// server running. (b) degraded MediaProjection is NOT this piece — Ed chose
// (a); (b) stays a possible later survival mode.
//
// The executor is the ONLY shell path: every screencap goes through
// ShizukuShellExecutor.runCommand. stdout is a String, so a binary PNG must
// NEVER come through stdout — screencap writes to a file and the app reads
// the file bytes. The file lives in /sdcard/Splendor-Assist/ (the same dir
// the TFLite side-load already reads; the manifest holds
// MANAGE_EXTERNAL_STORAGE).
//
// What breaks at ~1 fps, and how this piece handles it:
//  - Staleness: per-backend thresholds (5 s MediaProjection, 15 s screencap).
//    The 5 s detector is RuntimeSelfHealEngine's `staleMs < 5000L` branch —
//    it now reads staleThresholdMs() for the active backend.
//  - Velocity: BallTelemetryBridge is ALREADY time-aware (dtMs scaling with
//    a 2 s trust cap); the authority resets it on every backend switch so
//    no velocity sample straddles two eras (same precedent as the rotation
//    reset in OverlayService.recreateCaptureSurfaces).
//  - Dedup: a duplicate frame skips VisionCore/onFrame AND the post-assemble
//    heartbeat publish — at 1 fps a static screen would read as a dead
//    capture. The dedup-skip branch in OverlayService now stamps the
//    heartbeat: a dedup-skip is a liveness heartbeat, not a dead frame.
//  - Readers' state between frames: the authority resets what it can (the
//    bridge + the previous-frame buffers, so no dedup/variance sample
//    straddles backends). Whether every cross-frame reader survives 1 fps
//    is UNVERIFIED on-device — the bridge's 2 s cap makes a >2 s gap read
//    as velocity 0 (safe, never false), and a full per-reader audit at
//    1 fps is beyond this piece.
// The fallback announces itself: a RuntimeLogger line + a registry line
// (perf_capture_backend.txt) on every switch, and a notification suffix so
// a screencap-fed session is visibly different from a MediaProjection one.
// No popup, ever — a dead token defers reauth; the match keeps running.
object CaptureAuthority {

    enum class CaptureBackend { MEDIA_PROJECTION, SCREENCAP, NONE }

    // Per-backend staleness thresholds. 5 s is the existing detector's line
    // (RuntimeSelfHealEngine); 15 s is the plan's 10-15 s screencap line —
    // one number, documented, not a range.
    const val MEDIA_PROJECTION_STALE_MS = 5_000L
    const val SCREENCAP_STALE_MS = 15_000L

    private const val MONITOR_INTERVAL_MS = 2_000L
    private const val SCREENCAP_POLL_MS = 900L
    private const val STARTUP_GRACE_MS = 30_000L
    private const val HEAL_RETRY_MS = 30_000L
    // #162 token-absent observability: the never-started check is
    // silent unless it fires, so an on-device test cannot prove the
    // check ran at all. Log the check's inputs at most every 30 s
    // while no frame has arrived (the monitor ticks every 2 s — an
    // unthrottled line would spam the log 30x/min).
    private const val TOKEN_CHECK_LOG_MS = 30_000L
    private const val SCREENCAP_TIMEOUT_MS = 8_000L
    private const val SCREENCAP_PATH = "/sdcard/Splendor-Assist/screencap.png"
    // Switch-back discriminator: backend 1 flows at ~20 fps (~40 frames per
    // 2 s monitor tick); the screencap poll can submit at most ~3 per tick.
    // 10 frames in one tick is backend 1 alive again, never screencap.
    private const val SWITCH_BACK_MIN_FRAMES_PER_TICK = 10L
    private const val BIND_WAIT_MS = 250L

    @Volatile var currentBackend: CaptureBackend = CaptureBackend.MEDIA_PROJECTION
        private set

    @Volatile private var running = false
    @Volatile private var startedMs = 0L
    @Volatile private var appContext: Context? = null
    @Volatile private var lastTickFrameId = -1L
    @Volatile private var framesSeen = false
    @Volatile private var lastScreencapSubmitMs = 0L
    @Volatile private var screencapSinceMs = 0L
    @Volatile private var lastHealRetryMs = 0L
    @Volatile private var lastScreencapLogMs = 0L
    @Volatile private var lastTokenCheckLogMs = 0L
    @Volatile private var screencapFailures = 0L
    private var monitorThread: Thread? = null
    private var pollThread: Thread? = null

    // Reusable screencap decode scratch (pixel/byte arrays only — they are
    // consumed during conversion, before submit). The RGBA ByteBuffer itself
    // is allocated FRESH per submitted frame: the vision coroutine reads it
    // asynchronously, so reusing one buffer would let the next poll
    // overwrite bytes a live coroutine is still reading (the same hazard
    // the listener's N4 generation guards close for backend 1). At ~1 fps
    // one 737 KB allocation per frame is trivial. Two poll threads (a stale
    // one exiting after a switch, a fresh one starting) serialize on
    // pollLock, so the shared scratch is never written concurrently.
    private val pollLock = Any()
    private var rgbaBytes: ByteArray? = null
    private var rgbaPixels: IntArray? = null
    private var rgbaScratchGeometry: Pair<Int, Int>? = null

    /** True once at least one frame has arrived from the active backend. */
    @JvmStatic
    fun hasFrames(): Boolean = framesSeen

    /** Per-backend staleness threshold for the ACTIVE backend. */
    @JvmStatic
    fun staleThresholdMs(): Long = when (currentBackend) {
        CaptureBackend.SCREENCAP -> SCREENCAP_STALE_MS
        else -> MEDIA_PROJECTION_STALE_MS
    }

    /** One-line state for the heal log / control room. Never throws. */
    @JvmStatic
    fun statusLine(): String = try {
        "capture backend=" + currentBackend.name +
            " thresholdMs=" + staleThresholdMs() +
            " screencapFailures=" + screencapFailures
    } catch (_: Throwable) { "capture backend=?" }

    /** Appended to the runtime notification's fallback text; "" on backend 1. */
    @JvmStatic
    fun notificationSuffix(): String = when (currentBackend) {
        CaptureBackend.SCREENCAP -> " • SCREENCAP ~1fps"
        CaptureBackend.NONE -> " • NO CAPTURE"
        else -> ""
    }

    /** Start the monitor. Called once from OverlayService.onCreate. Never throws. */
    @JvmStatic
    fun start(context: Context) {
        try {
            if (running) return
            running = true
            startedMs = System.currentTimeMillis()
            appContext = context.applicationContext
            val t = Thread({ monitorLoop() }, "CaptureAuthority-Monitor")
            t.isDaemon = true
            t.priority = Thread.MIN_PRIORITY
            monitorThread = t
            t.start()
            log("CAPTURE_BACKEND start backend=MEDIA_PROJECTION (monitor 2s)")
        } catch (_: Throwable) { }
    }

    /** Stop the monitor and the screencap poll. Called from OverlayService.onDestroy. */
    @JvmStatic
    fun stop() {
        try {
            running = false
            setBackend(CaptureBackend.NONE, "service destroyed")
        } catch (_: Throwable) { }
    }

    private fun log(msg: String) {
        try { RuntimeLogger.log(msg, "CAPTURE") } catch (_: Throwable) { }
    }

    private fun publish(summary: String) {
        try {
            com.assistant.diagnostic.registry.PerformanceTelemetryRegistry.publishCaptureBackend(summary)
        } catch (_: Throwable) { }
    }

    private fun setBackend(next: CaptureBackend, reason: String) {
        val prev = currentBackend
        if (prev == next) return
        currentBackend = next
        if (next == CaptureBackend.SCREENCAP) screencapSinceMs = System.currentTimeMillis()
        // A switch is a new capture era: no velocity sample, no dedup or
        // variance sample may straddle it (same precedent as the rotation
        // reset in OverlayService.recreateCaptureSurfaces).
        try { BallTelemetryBridge.reset() } catch (_: Throwable) { }
        try { OverlayService.instance?.resetFrameHistory() } catch (_: Throwable) { }
        log("CAPTURE_BACKEND $prev -> $next ($reason)")
        publish("backend=" + next.name + " reason=" + reason)
    }

    private fun monitorLoop() {
        while (running) {
            try { monitorTick() } catch (_: Throwable) { }
            try { Thread.sleep(MONITOR_INTERVAL_MS) } catch (_: Throwable) { return }
        }
    }

    private fun monitorTick() {
        if (OverlayService.instance == null) return
        // Ungated shell bind (repair #114, 2026-11-29): this tick runs
        // every 2 s for the whole session whether or not any gesture
        // passes the GEA gate, so it is the one path that can bind after
        // the server starts mid-session. Bounded inside (5 s cooldown,
        // one in-flight attempt, ≤250 ms wait, no-op once bound).
        try { ShizukuShellExecutor.ensureShellBound() } catch (_: Throwable) { }
        val now = System.currentTimeMillis()
        val frame = try { FrameAssembler.current() } catch (_: Throwable) { null }
        if (frame != null) framesSeen = true
        val frameId = frame?.frameId ?: -1L
        val framesThisTick = if (lastTickFrameId < 0L || frameId < 0L) 0L else frameId - lastTickFrameId
        lastTickFrameId = frameId
        when (currentBackend) {
            CaptureBackend.MEDIA_PROJECTION -> {
                if (frame == null) {
                    // The batch-8 hole: never started, no token, game may
                    // already be foreground. The 30 s grace mirrors the
                    // self-heal agent's startup grace (slowest start 23 s).
                    // #162: log the check's inputs (throttled 30 s) so an
                    // on-device test can prove the check ran and say why
                    // it did or did not fire — capture state, saved code,
                    // grace elapsed. The escalation itself is logged by
                    // setBackend() when it fires.
                    val graceElapsedMs = now - startedMs
                    val capState = try { OverlayService.captureState() } catch (_: Throwable) { null }
                    val savedCode = try { OverlayService.savedProjectionCode } catch (_: Throwable) { -1 }
                    val graceOk = graceElapsedMs > STARTUP_GRACE_MS
                    val idleOk = capState == OverlayService.CaptureState.IDLE
                    val noTokenOk = savedCode == 0
                    if (now - lastTokenCheckLogMs > TOKEN_CHECK_LOG_MS) {
                        lastTokenCheckLogMs = now
                        log("CAPTURE_TOKEN_CHECK frame=null graceElapsedMs=$graceElapsedMs/30000 captureState=$capState savedCode=$savedCode escalate=${graceOk && idleOk && noTokenOk}")
                    }
                    if (graceOk && idleOk && noTokenOk) {
                        tryEscalateToScreencap("never-started, no token")
                    }
                } else if (now - frame.timestampMs > MEDIA_PROJECTION_STALE_MS) {
                    // Stale on backend 1: backend 2 (the existing resilience
                    // layer) goes first — the self-heal agent also drives
                    // it; the authority reads the verdict. Only a dead
                    // token escalates to screencap.
                    val verdict = try { OverlayService.requestAutoHealSilent() } catch (_: Throwable) { "EXCEPTION" }
                    when (verdict) {
                        "OK" -> log("CAPTURE_BACKEND backend 1 healed by silent auto-heal (token reuse / reader replace)")
                        "TOKEN_MISSING", "TOKEN_DEAD" -> tryEscalateToScreencap("silent heal $verdict")
                        else -> { /* COOLDOWN / RESTART_FAILED / EXCEPTION: backend 2 still working */ }
                    }
                }
            }
            CaptureBackend.SCREENCAP -> {
                if (lastScreencapSubmitMs == 0L && now - screencapSinceMs > 60_000L) {
                    // The shell took the bind but never delivered a frame
                    // (screencap blocked or failing on this ROM). Give up
                    // to NONE instead of polling forever; the NONE branch
                    // keeps retrying the silent heal and re-escalates on
                    // a dead token, so this is a bounded, logged cycle.
                    stopScreencapPoll()
                    setBackend(CaptureBackend.NONE, "screencap never delivered a frame in 60s")
                } else if (now - lastScreencapSubmitMs > SCREENCAP_STALE_MS && lastScreencapSubmitMs > 0L) {
                    stopScreencapPoll()
                    setBackend(CaptureBackend.NONE, "no screencap frame for ${SCREENCAP_STALE_MS / 1000}s")
                } else if (framesThisTick >= SWITCH_BACK_MIN_FRAMES_PER_TICK) {
                    // Backend 1 is flowing again at full rate (the deferred
                    // reauth flush restored the token at a break, or the
                    // projection came back). Screencap can never produce
                    // this many frames per tick.
                    stopScreencapPoll()
                    setBackend(CaptureBackend.MEDIA_PROJECTION, "backend 1 flowing again ($framesThisTick frames/tick)")
                } else if (now - lastHealRetryMs > HEAL_RETRY_MS) {
                    lastHealRetryMs = now
                    try { OverlayService.requestAutoHealSilent() } catch (_: Throwable) { }
                }
            }
            CaptureBackend.NONE -> {
                if (now - lastHealRetryMs > HEAL_RETRY_MS) {
                    lastHealRetryMs = now
                    val verdict = try { OverlayService.requestAutoHealSilent() } catch (_: Throwable) { "EXCEPTION" }
                    if (verdict == "TOKEN_MISSING" || verdict == "TOKEN_DEAD") {
                        tryEscalateToScreencap("retry after $verdict")
                    }
                }
            }
        }
    }

    private fun tryEscalateToScreencap(reason: String) {
        if (currentBackend == CaptureBackend.SCREENCAP) return
        if (!ShizukuShellExecutor.isShellServiceBound()) {
            // One bounded bind attempt, same shape as ShellInputBackend's
            // bounded bind wait. No bind, no screencap — fail open, stay
            // degraded, never popup.
            val ctx = appContext
            if (ctx != null) {
                try { ShizukuShellExecutor.bindShellService(ctx) } catch (_: Throwable) { }
                try { Thread.sleep(BIND_WAIT_MS) } catch (_: Throwable) { }
            }
            if (!ShizukuShellExecutor.isShellServiceBound()) {
                log("CAPTURE_BACKEND screencap unavailable: shell service not bound ($reason)")
                return
            }
        }
        try { ShizukuShellExecutor.runCommand(arrayOf("mkdir", "-p", "/sdcard/Splendor-Assist")) } catch (_: Throwable) { }
        setBackend(CaptureBackend.SCREENCAP, reason)
        startScreencapPoll()
    }

    private fun startScreencapPoll() {
        if (pollThread?.isAlive == true) return
        lastScreencapSubmitMs = 0L
        screencapFailures = 0L
        val t = Thread({ screencapPollLoop() }, "CaptureAuthority-Screencap")
        t.isDaemon = true
        t.priority = Thread.MIN_PRIORITY
        pollThread = t
        t.start()
    }

    private fun stopScreencapPoll() {
        pollThread = null
    }

    private fun screencapPollLoop() {
        while (running && currentBackend == CaptureBackend.SCREENCAP) {
            try {
                val ok = captureOneScreencapFrame()
                if (!ok) {
                    screencapFailures++
                    val now = System.currentTimeMillis()
                    if (screencapFailures == 1L || now - lastScreencapLogMs > 60_000L) {
                        lastScreencapLogMs = now
                        log("CAPTURE_BACKEND screencap frame failed failures=$screencapFailures (see shell result; poll continues)")
                    }
                }
            } catch (t: Throwable) {
                screencapFailures++
            }
            try { Thread.sleep(SCREENCAP_POLL_MS) } catch (_: Throwable) { return }
        }
    }

    /**
     * One screencap round-trip: shell `screencap -p <file>` (binary PNG
     * must go to a FILE — executor stdout is a String), decode, scale to
     * the current capture geometry, convert ARGB to the RGBA byte order
     * the vision pipeline reads, and submit through the same vision
     * coroutine as backend 1. Returns true only when the frame was
     * admitted (vision busy returns false — single-flight drop, same as
     * backend 1 — and is NOT a failure).
     */
    private fun captureOneScreencapFrame(): Boolean {
        // Two poll threads (stale one exiting after a switch, fresh one
        // starting) serialize here so the shared decode scratch is never
        // written concurrently.
        synchronized(pollLock) { return captureOneScreencapFrameLocked() }
    }

    private fun captureOneScreencapFrameLocked(): Boolean {
        val result = ShizukuShellExecutor.runCommand(arrayOf("screencap", "-p", SCREENCAP_PATH), SCREENCAP_TIMEOUT_MS)
        if (!result.ok) return false
        val png = File(SCREENCAP_PATH)
        if (!png.exists() || png.length() <= 0L) return false
        val opts = BitmapFactory.Options()
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888
        val decoded = BitmapFactory.decodeFile(SCREENCAP_PATH, opts) ?: return false
        try {
            val (gw, gh) = try { OverlayService.currentCaptureGeometry() } catch (_: Throwable) { 640 to 288 }
            // Orientation follows the decoded bitmap, not the last
            // geometry: a portrait screencap against a landscape target
            // (or vice versa) swaps the target, exactly as the
            // MediaProjection path's rotation handling does.
            val tw = if ((decoded.width > decoded.height) != (gw > gh)) gh else gw
            val th = if ((decoded.width > decoded.height) != (gw > gh)) gw else gh
            val scaled = if (decoded.width == tw && decoded.height == th) decoded
                else Bitmap.createScaledBitmap(decoded, tw, th, true)
            try {
                val count = tw * th
                if (rgbaScratchGeometry != (tw to th) || rgbaBytes == null) {
                    rgbaBytes = ByteArray(count * 4)
                    rgbaPixels = IntArray(count)
                    rgbaScratchGeometry = tw to th
                }
                val pixels = rgbaPixels!!
                scaled.getPixels(pixels, 0, tw, 0, 0, tw, th)
                val bytes = rgbaBytes!!
                var bi = 0
                for (p in pixels) {
                    bytes[bi++] = ((p shr 16) and 0xFF).toByte()
                    bytes[bi++] = ((p shr 8) and 0xFF).toByte()
                    bytes[bi++] = (p and 0xFF).toByte()
                    bytes[bi++] = 0xFF.toByte()
                }
                // Fresh buffer per frame (see the scratch comment above):
                // the vision coroutine reads it asynchronously.
                val buf = ByteBuffer.allocateDirect(count * 4)
                buf.put(bytes)
                buf.flip()
                val submitted = try {
                    OverlayService.submitScreencapFrame(buf, tw, th, tw * 4, 4)
                } catch (_: Throwable) { false }
                if (submitted) lastScreencapSubmitMs = System.currentTimeMillis()
                return submitted
            } finally {
                if (scaled !== decoded) try { scaled.recycle() } catch (_: Throwable) { }
            }
        } finally {
            try { decoded.recycle() } catch (_: Throwable) { }
        }
    }
}
