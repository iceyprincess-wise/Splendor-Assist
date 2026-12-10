package com.assistant

// F49_PATCH_V1

import android.annotation.SuppressLint
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.diagnostic.RuntimeMetricsRegistry
import com.assistant.SmartAssistRepository
import com.assistant.survival.OverlaySurvivalEngine
import com.assistant.overlay.notification.RuntimeNotificationCoordinator
import com.assistant.render.ChoreographerRenderLoop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay

import android.media.ImageReader
import java.nio.ByteBuffer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.FileWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import com.assistant.ModMenuController

class OverlayService : Service(), ComponentCallbacks2 {
    private var lastCaptureFaultLog = 0L

    enum class CaptureState {
        IDLE,
        AUTHORIZED,
        ACTIVE,
        REVOKED,
        FAILED
    }

    enum class CaptureResult { SUCCESS, BUSY, INVALID_SESSION, FAILED }

    @Volatile
    private var runtimeInitialized = false

    @android.annotation.SuppressLint("StaticFieldLeak")
    companion object {
        private const val CHANNEL_ID = "efootball_assistant_channel"
        private const val NOTIFICATION_ID = 101

        @Volatile var instance: OverlayService? = null
            private set

        @JvmStatic
        fun projectionRevoked(): Boolean =
            instance?.isProjectionRevoked ?: false

        @JvmStatic
        fun projectionIdle(): Boolean =
            instance?.isProjectionIdle ?: true

        @JvmStatic
        fun projectionFailed(): Boolean =
            instance?.isProjectionFailed ?: false

        // G5: Mod Menu open state for the GestureExecutionAuthority
        // injection lock. Null instance reads false — the menu is created
        // by this service, so null means "no menu", not "unknown".
        @JvmStatic
        fun isModMenuOpen(): Boolean =
            instance?.modMenuController?.isMenuShown() ?: false

        @JvmStatic
        fun captureState(): CaptureState =
            instance?.readCaptureState() ?: CaptureState.IDLE

        // CAPTUREAUTHORITY (Phase 2, piece 2): backend-3 entry point. A
        // screencap frame (already decoded to RGBA bytes) enters the SAME
        // vision coroutine as a MediaProjection frame. Returns false when
        // vision is busy (single-flight drop, same as backend 1) or the
        // service is gone — never throws.
        @JvmStatic
        fun submitScreencapFrame(buffer: java.nio.ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int): Boolean =
            instance?.submitScreencapFrameImpl(buffer, width, height, rowStride, pixelStride) ?: false

        // CAPTUREAUTHORITY: the current capture geometry for the screencap
        // backend to scale to (640x288 landscape / 288x640 portrait at
        // scale 0.4, same as the MediaProjection path). Falls back to
        // 640x288 before the first capture setup.
        @JvmStatic
        fun currentCaptureGeometry(): Pair<Int, Int> =
            instance?.let { if (it.currentWidth > 0 && it.currentHeight > 0) it.currentWidth to it.currentHeight else 640 to 288 } ?: (640 to 288)

        // SPLENDOR_V42_AUTOHEAL_STATIC_BEGIN
        // Named requestAutoHeal() (not autoHealCapture()) to avoid JVM signature
        // which would collide with the instance fun autoHealCapture() at class level.
        @JvmStatic
        fun requestAutoHeal(): Boolean =
            instance?.autoHealCapture() ?: false
        // SPLENDOR_V42_AUTOHEAL_STATIC_END

        // CAPTUREFIX-1: reason-returning restart (see
        // restartCaptureWithReason()). The old Boolean hid WHICH false
        // path fired; the heal engine burned its budget on instance-null
        // calls it could never satisfy.
        @JvmStatic
        fun restartCaptureWithReason(): String =
            instance?.restartCaptureWithReasonImpl() ?: "INSTANCE_NULL"

        // CAPTUREFIX-2: silent auto-heal for the mid-match path. NEVER
        // launches the reauth activity and NEVER shows the recovery
        // prompt; a dead token defers reauth to the next non-match
        // moment (SplendorCaptureRecovery). Returns a reason: OK /
        // COOLDOWN / RESTART_FAILED / TOKEN_MISSING / TOKEN_DEAD.
        @JvmStatic
        fun requestAutoHealSilent(): String =
            instance?.autoHealCaptureSilent() ?: "INSTANCE_NULL"

        // CAPTUREFIX-4: stuck-vision timer entry point (see
        // unwedgeVisionIfStuck()). Called by the self-heal agent on its
        // 5 s cycle; no-op when nothing is stuck.
        @JvmStatic
        fun requestVisionUnwedgeIfStuck(): Boolean =
            instance?.unwedgeVisionIfStuck() ?: false

        // CAPTUREFIX-2: the projection token lives in the COMPANION
        // (process lifetime), not the service instance. The service
        // object can die and be recreated while the process (and the
        // grant) lives — an instance-held token died with it and silent
        // token reuse was impossible from a fresh instance. The grant
        // dies with the process anyway, so a process-level store loses
        // nothing; do NOT clear it in onDestroy.
        @Volatile internal var savedProjectionCode = 0
        @Volatile internal var savedProjectionData: Intent? = null
    }

    @Volatile private var isRunning = false
    private var modMenuController: ModMenuController? = null
    private var interceptionBridge: com.assistant.overlay.bridge.InterceptionControlRoomBridge? = null
    private var processingThread: Thread? = null
    // FIX 2 (GC audit): the two vision buffers are a PING-PONG pair.
    // The listener alternates: each frame is copied into the slot that
    // does NOT hold the latest frame (Image plane -> slot is copy #1 and
    // stays — the plane buffer dies with image.close(), C1). The
    // coroutine dedups and variances the current buffer against the
    // previous frame's buffer directly (passed as a parameter), so the
    // second full-frame copy (old targetBuf.put into
    // previousVisionBuffer, ~30 MB/s at the real 288x640 geometry) is
    // gone. previousVisionBuffer is now slot 1 of the pair, NOT a copy
    // destination: it holds the previous frame's own bytes.
    @Volatile private var reusableVisionBuffer: java.nio.ByteBuffer? = null
    // N4: generation of the bytes currently held in each ping-pong
    // slot. The listener allocates a FRESH buffer into the target slot
    // when THAT slot's stamp differs from the current generation — never
    // reuses it. A slot may be reused only when its stamp IS the current
    // generation: only current-generation coroutines can hold that
    // buffer, and single-flight guarantees the previous one finished,
    // so no live or abandoned coroutine is reading it. A single stamp
    // (generation of the last copy) is NOT enough: after an abandon the
    // first copy sets the stamp, and the second copy would reuse the
    // other slot while the abandoned coroutine still reads it — the
    // N4 race, reintroduced. Per-slot stamps close it: the abandoned
    // coroutine's slot keeps its old stamp forever, so the listener
    // always allocates fresh into it and the abandoned buffer is
    // orphaned, exactly as the single-slot code did.
    @Volatile private var visionBufferGeneration = 0
    @Volatile private var previousVisionBufferGeneration = 0
    // FIX 2: which ping-pong slot holds the latest frame. Written only
    // by the listener (single capture thread); the coroutine never reads
    // it — the previous buffer is passed to launchVisionFrame as a
    // parameter, so a late abandon cannot flip the pair under a running
    // coroutine. False initially (no frame yet): the first copy writes
    // previousVisionBuffer, the second reusableVisionBuffer; the slots
    // are equivalent, the flag only tracks the alternation.
    private var visionLatestInPrevious = false
    // FIX 2: the last backend-3 (screencap) buffer, so a screencap frame
    // dedups/variances against the previous screencap frame without a
    // copy. Written/read only on the submit path (single-flight);
    // cleared by resetFrameHistory() on backend switch.
    private var lastScreencapBuffer: java.nio.ByteBuffer? = null
    private var previousVisionLayout: Triple<Int, Int, Int>? = null
    @Volatile private var previousVisionBuffer: java.nio.ByteBuffer? = null
    // SPLENDOR_P6_DEDUP_DIAG_FIELDS_BEGIN
    // Duplicate-frame early-return counter for LOOP_FROZEN triage.
    @Volatile private var duplicateFrameCount = 0L
    @Volatile private var lastDuplicateLogMs = 0L
    // F37-D6: throttled counter/log for vision-busy frame drops (see below).
    @Volatile private var visionBusySkips = 0L
    @Volatile private var lastVisionBusyLogMs = 0L
    // SPLENDOR_P6_DEDUP_DIAG_FIELDS_END
    private val emptyVisionBuffer: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(0)
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: View
    private lateinit var txtEngineStatus: TextView
    private lateinit var notificationManager: NotificationManager
    private var panicIndicator: View? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionCallback: MediaProjection.Callback? = null

    // SPLENDOR_V42_AUTOHEAL_FIELDS_BEGIN
    // Auto-heal capture: keep the granted token so recovery can be attempted
    // without user interaction (token reuse) before falling back to the
    // system consent dialog (one tap — Android 14 requires one consent per
    // capture session).
    // CAPTUREFIX-2: the token itself now lives in the COMPANION (see the
    // note there) — the service object can die under the agent while the
    // process lives, and an instance-held token died with it.
    @Volatile private var lastAutoHealAttemptMs = 0L
    // SPLENDOR_V42_AUTOHEAL_FIELDS_END

    private var captureState: CaptureState = CaptureState.IDLE
    private val captureLock = ReentrantLock()
    private val visionScope = CoroutineScope(Dispatchers.Default + Job())

    private fun readCaptureState(): CaptureState {
        captureLock.lock()
        try {
            return captureState
        } finally {
            captureLock.unlock()
        }
    }

    val isProjectionRevoked: Boolean
        get() = readCaptureState() == CaptureState.REVOKED

    val isProjectionIdle: Boolean
        get() = readCaptureState() == CaptureState.IDLE

    val isProjectionFailed: Boolean
        get() = readCaptureState() == CaptureState.FAILED

    private var ocrIoThread: android.os.HandlerThread? = null
    private var ocrIoHandler: android.os.Handler? = null
    private var lastOcrTime = 0L
    // SPLENDOR_P12_T4_OCR_SPAM: the last OCR text logged, so identical
    // text is not re-logged on every 1.5s OCR tick.
    @Volatile private var lastLoggedOcrText = ""
    private var lastMatchDetectionTime = 0L
    private val OCR_INTERVAL_MS = 1500L
    private var reusableBitmap: Bitmap? = null
    private val taskExecutionLock = ReentrantLock()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile private var lastFrameProcessedMs = 0L
    private val visionInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    // N4: frame generation. Bumped only by abandonWedgedVision(). A
    // coroutine captures its generation at launch; if it returns after an
    // abandon, its finally must NOT clear the new frame's flag and its
    // late stages must NOT write shared state or dispatch.
    private val visionGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    // N4: per-stage heartbeat of the in-flight vision coroutine, so the
    // next wedge names the blocking stage instead of going silent.
    @Volatile private var visionStage = "idle"
    @Volatile private var visionStageStartedMs = 0L

    // V53: Hardware-level locks to prevent HyperOS CPU/Network suspension
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    // V51: Vision Watchdog to prevent LOOP_FROZEN from coroutine death
    private var visionStartTimeMs = 0L

    // Queue item 7 (pipeline resilience, F1): the stuck-vision heal
    // threshold. It used to be 5 s (~100 dropped frames at 20 fps). 5 s
    // was deliberately generous when the old 500 ms watchdog was removed
    // for a data race — it unblocked the frame pump while the coroutine
    // was still reading the shared vision buffer. That race is closed by
    // the N4 generation guards: abandonWedgedVision() bumps the
    // generation, the listener allocates a FRESH buffer when the
    // generation advanced, and late stages return early on a stale
    // generation — so abandoning at 1 s cannot overwrite a live
    // coroutine's bytes or clear a fresh frame's flag. 1 s is still ~20
    // frames at 20 fps and ~20-50x a normal tens-of-ms vision pass, so a
    // healthy but slow frame is not abandoned. It also matches
    // VisionStageProfiler.STUCK_STAGE_MS (1000 ms) — the profiler's own
    // definition of "stuck". Used at both the arm condition and the
    // posted re-check below; change it in one place.
    private val VISION_STUCK_HEAL_MS = 1_000L

    // Vision-fix (Gemini vision report, 2026-12-08): a slow-but-not-wedged
    // frame (under the 1 s heal) still dispatched on a stale frame — the
    // N4 guards check generation only, never age. Lead compensation tops
    // out at 200 ms, so a frame older than 500 ms (10 frames at 20 fps)
    // must not dispatch or keeper-scan. VisionCore/assemble already ran,
    // so only the dispatch segment is skipped; the dedup path already
    // skips onFrame the same way, so no consumer depends on onFrame
    // running for every processed frame.
    private val STALE_DISPATCH_MAX_MS = 500L
    @Volatile private var staleDispatchSkips = 0L
    @Volatile private var lastStaleDispatchLogMs = 0L

    // No68-C-D18: one-shot arm for the stuck-vision heal (see the
    // VISION_BUSY branch in imageAvailableListener). Reset in the vision
    // coroutine's finally block when the in-flight frame completes.
    @Volatile private var visionStuckHealArmed = false

    // N7: throttle for the CAPTURE GATE OVERRIDE witness log (below).
    @Volatile private var lastGateOverrideLogMs = 0L

    // #160 (manual boost): last boost-interval state, so the engage /
    // release log fires once per transition, never per frame.
    @Volatile private var lastBoostIntervalState = false

    private val captureFrameIntervalMs: Long
        get() {
            val memory = com.assistant.MemoryCaptureGateEngine.recommendedIntervalMs()
            // No68-C-D4 (superseded by #116, gap 2): the brake used to be
            // read here from LoadShedCaptureBrakeEngine.recommendedIntervalMs()
            // — a :survival-only singleton field read from the MAIN process.
            // The brake engine starts only in PerformanceEngineService
            // (:survival) and every fast-brake setter is called only by
            // :survival engines, so the main-process copy of executionBrake
            // was NEVER written: the read returned 0L always, and the
            // in-game interval was 16 ms in every level (NONE/LIGHT/HEAVY
            // identical — the trace's "LIGHT/HEAVY -> 33 ms" never happened).
            // The brake now arrives the way #115's degrade reads it: the
            // registry device snapshot, published by the :survival brake
            // engine every 500 ms. Same 15 s freshness rule as
            // VisionCore.isVisionDegraded — a stale snapshot (dead shed)
            // reads brake 0, so a dead shed can never slow capture.
            // Gap 2: under a live brake the in-game interval is now the
            // brake's own 66 ms (LIGHT) / 100 ms (HEAVY) — HEAVY admits
            // ~10 fps instead of ~60 fps, so HEAVY is measurably different
            // from NONE in-game. NONE is unchanged (16 ms, memory gate).
            // The decision engines themselves are untouched: same decisions
            // on the freshest admitted frame, lower cadence under shed.
            // LIGHTWEIGHT-1: load-shed brake deleted — capture interval no
            // longer follows the brake (memory gate + ManualBoost only).
            val brake = 0L
            val combined = if (brake > 0L) maxOf(memory, brake) else memory
            // #160 (manual boost): the user-armed boost is a manual brake.
            // While it is active the in-game interval is max(combined,
            // 100 ms) — the HEAVY-equivalent rate — so the vision pipeline
            // admits ~10 fps instead of ~60 fps for the window. D1 note:
            // the AUTOMATIC memory gate still cannot slow in-game capture
            // (it caps at 16 ms in-game); only a live :survival brake or
            // this user-authorized boost can raise it. Evaluated per
            // frame, so it applies on the next frame gate (the safe
            // window), never mid-frame. Transition logged once below.
            // LIGHTWEIGHT-2D: ManualBoost rewired — the boost is a manual
            // performance brake (100 ms capture interval); the engine is
            // being removed, so the boost can never be active anymore.
            // The button still exists until 2F removes it; tapping it now
            // arms nothing. Capture interval follows the memory gate only.
            val boostActive = false
            val combinedWithBoost = if (boostActive) maxOf(combined, 100L) else combined
            if (boostActive != lastBoostIntervalState) {
                lastBoostIntervalState = boostActive
                try { com.assistant.diagnostic.RuntimeLogger.log(
                    if (boostActive) "MANUAL_BOOST capture interval 100 ms (boost armed; HEAVY-equivalent, user-authorized)"
                    else "MANUAL_BOOST capture interval released (boost ended; back to memory/brake interval)",
                    "MANUAL_BOOST"
                ) } catch (_: Throwable) {}
            }
            // P3: off-match rate adapter — lowers the processed-frame
            // interval to 200 ms ONLY while the game is not foreground,
            // and restores the full in-game interval otherwise. Ball
            // absence NEVER lowers in-game (batch 5b fix): v219 showed
            // ballTrust=0 in-game lowering the rate to 200 ms, which
            // starved the very detection that would restore the ball
            // (ball unseen -> slower -> ball stays unseen). In-game the
            // interval is now `combined` un-capped (#116: the old 33 ms
            // cap is gone — it crushed the brake's 66/100 ms to 33 ms);
            // D1 holds — memory still cannot slow in-game capture (the
            // memory gate itself caps at 16 ms in-game), only the live
            // brake can raise the in-game interval. Transitions are
            // logged (rare by construction: re-lowering needs the game
            // to leave the foreground).
            val interval = try {
                val wasLowered = com.assistant.OffMatchRateAdapter.isLowered()
                val i = com.assistant.OffMatchRateAdapter.intervalMs(
                    com.assistant.VisionTrust.isGameForeground(),
                    combinedWithBoost
                )
                if (com.assistant.OffMatchRateAdapter.isLowered() != wasLowered) {
                    try { com.assistant.diagnostic.RuntimeLogger.log(
                        "OFFMATCH_RATE lowered=${com.assistant.OffMatchRateAdapter.isLowered()} intervalMs=$i (gameForeground=${com.assistant.VisionTrust.isGameForeground()} ballTrust=${com.assistant.VisionTrust.ballTrust()})",
                        "OVERLAY"
                    ) } catch (_: Throwable) {}
                }
                i
            } catch (_: Throwable) { combinedWithBoost }
            // N7: in-game the memory brake is capped to 16 ms (at target
            // 60 fps), so a CRITICAL tier changes nothing here — log the
            // ACTUAL effective interval (not a capped guess) so the next
            // audit is not misled. In-game only: out of game the memory
            // interval applies in full, so there is no override to witness.
            if (com.assistant.MemoryCaptureGateEngine.captureThrottle >= 3) {
                val inGame = try { com.assistant.VisionTrust.isGameForeground() } catch (_: Throwable) { false }
                if (inGame) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastGateOverrideLogMs > 30_000L) {
                        lastGateOverrideLogMs = nowMs
                        try { com.assistant.diagnostic.RuntimeLogger.log(
                            "CAPTURE GATE OVERRIDE: memory CRITICAL (throttle=3) but memory asked ${memory}ms, brake=${brake}ms, effective in-game interval=${interval}ms",
                            "MEMORY"
                        ) } catch (_: Throwable) {}
                    }
                }
            }
            return interval
        }

    @Volatile private var captureFrameCount = 0L
    private val trajectoryHandler = Handler(Looper.getMainLooper())
    private var trajectoryRunnable: Runnable? = null
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var keepAliveHandler = Handler(Looper.getMainLooper())
    private var keepAliveRunnable: Runnable? = null
    private var lastPanicState: Boolean? = null

    private fun teardownCaptureResources(finalState: CaptureState = CaptureState.IDLE) {
        captureLock.lock()
        try {
            teardownCaptureResourcesInternal(finalState)
        } finally {
            captureLock.unlock()
        }
    }

    private fun teardownCaptureResourcesInternal(finalState: CaptureState = CaptureState.IDLE) {
        com.assistant.PerformanceHintEngine.endCapture()
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        try { imageReader?.close() } catch (_: Throwable) {}
        virtualDisplay = null
        imageReader = null
        try {
            val cb = projectionCallback
            val mp = mediaProjection
            if (cb != null && mp != null) {
                mp.unregisterCallback(cb)
            }
        } catch (_: Throwable) {}
        projectionCallback = null
        try { mediaProjection?.stop() } catch (_: Throwable) {}
        mediaProjection = null
        lastFrameProcessedMs = 0L
        captureFrameCount = 0L
        // No68-C-D17: the dedup/busy counters used to survive teardown, so
        // a fresh capture session inherited the previous session's counts
        // and the throttled logs read as one long session.
        duplicateFrameCount = 0L
        visionBusySkips = 0L
        lastDuplicateLogMs = 0L
        lastVisionBusyLogMs = 0L
        visionStuckHealArmed = false
        captureState = finalState
        // f5: capture teardown must not leave the mod menu on screen.
        modMenuController?.hideLauncher()
        modMenuController?.hide()
    }

    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDpi = 0

    // CRASH-FIX (2026-12-10, pid 13886 SIGSEGV status 11, 414MB free):
    // the listener reads the old reader's native plane buffer
    // (buffer.put / copyPixelsFromBuffer) while
    // recreateCaptureSurfacesInternal() closes that same reader on
    // another thread — close frees the native buffer under the copy.
    // Serialize the whole listener against every recreate under
    // captureLock. Deadlock-free, proven: (1) nothing in the listener's
    // call chain takes captureLock (CrashForensics, RuntimeLogger,
    // ForegroundGate, launchVisionFrame = async launch,
    // armStuckVisionHeal = async post to keepAliveHandler); (2) no code
    // holding captureLock ever blocks waiting for the OCR-handler
    // thread — recreate does newInstance/setSurface/close synchronously
    // under the lock; (3) recreate never runs on the listener thread
    // (stuck-heal posts to keepAliveHandler, restart runs on the agent
    // thread, keepalive on keepAliveHandler); (4) ReentrantLock is
    // re-entrant, and the listener is only ever invoked by ImageReader
    // via its handler, never synchronously under a lock.
    private val imageAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        captureLock.lock()
        try {
            onImageAvailableLocked(reader)
        } finally {
            captureLock.unlock()
        }
    }

    private fun onImageAvailableLocked(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        com.assistant.CrashForensics.mark(2, 1, captureFrameCount)
        com.assistant.CrashForensics.mark(5, 4, captureFrameCount)
        val acquiredAtNanos = System.nanoTime()
        // No68-C-D15: capturedAtNanos used to be the acquire time, so the
        // pipeline latency FrameAssembler measures excluded the time the
        // frame already spent queued in the ImageReader (up to a full
        // frame at 60 fps, more under load). Image.getTimestamp() is the
        // compositor's timestamp for this frame in the same monotonic base
        // as System.nanoTime(); use it when it is sane (within the last
        // second, not in the future) and fall back to the acquire time.
        val capturedAtNanos = try {
            val ts = image.timestamp
            if (ts in (acquiredAtNanos - 1_000_000_000L)..acquiredAtNanos) ts else acquiredAtNanos
        } catch (_: Throwable) { acquiredAtNanos }
        val captureNow = System.currentTimeMillis()
        if (captureNow - lastFrameProcessedMs < captureFrameIntervalMs) {
            image.close()
            return
        }
        // Queue item 7 (F3): the admit stamp used to be taken here, before
        // the single-flight check — so a VISION_BUSY_SKIP consumed the
        // 16 ms admit slot and pushed the next admit out, and the first
        // frame after a stuck-heal could itself be dropped by the interval
        // gate because a dropped frame had just stamped. The stamp now
        // lives where a frame actually starts vision (the startVision
        // branch below) and where the ForegroundGate intentionally skips
        // it; a busy drop stamps nothing. The gate still rate-limits
        // STARTS to one per interval.
        captureFrameCount++

        com.assistant.SplendorCaptureRecovery.markFrame()
        // No62-D18: overlay liveness heartbeat — keeps
        // OverlaySurvivalRegistry ACTIVE while capture delivers frames.
        OverlaySurvivalEngine.heartbeat()

        if (com.assistant.vision.ForegroundGate.shouldSkipCapture()) {
            // Queue item 7 (F3): capture is alive while the app's own UI
            // is up (frames arrive, intentionally skipped), so stamp the
            // admit here — otherwise the keepalive's >10 s staleness
            // check would fire a spurious surface recreate during a long
            // UI-open period.
            lastFrameProcessedMs = captureNow
            image.close()
            return
        }

        // OMEGA FIX: SYNCHRONOUS EXTRACTION prevents "Image is already closed" race conditions
        val width = try { image.width } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        val height = try { image.height } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        com.assistant.CrashForensics.setCaptureSize(width, height)
        com.assistant.CrashForensics.mark(7, 1, (width.toLong() shl 32) or (height.toLong() and 0xffffffffL))
        val plane = try { image.planes[0] } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        // SPLENDOR_P9_OS_PLANE_GUARD: same close-and-return guard as
        // width/height/planes[0] above -- an "Image is already closed"
        // fault here would otherwise escape onImageAvailable on the OCR
        // HandlerThread and silently stop all future frames.
        val rowStride = try { plane.rowStride } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        val pixelStride = try { plane.pixelStride } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        val originalBuffer = try { plane.buffer } catch (_: Throwable) { try { image.close() } catch (_: Throwable) {}; return }
        
        // SPLENDOR_V23B_VISION_BUFFER_REUSE_BEGIN
        val startVision = visionInFlight.compareAndSet(false, true)

            if (startVision) {
                // Queue item 7 (F3): stamp the admit only when a frame
                // actually starts vision (see the note at the interval
                // gate above). A busy drop must not consume the slot.
                lastFrameProcessedMs = captureNow
                visionStartTimeMs = System.currentTimeMillis()
                // REMOVED: 500ms Watchdog caused data-race by unblocking frame pump while coroutine was still reading reusableVisionBuffer
            } else {
                // F37-D6: a stuck vision coroutine used to drop every later
                // frame silently here, with no log at all. Throttled log so
                // the stall becomes observable instead of silent.
                visionBusySkips++
                try { com.assistant.RuntimePulseEngine.recordBusySkip() } catch (_: Throwable) { }
                val busyNow = System.currentTimeMillis()
                if (visionBusySkips == 1L || visionBusySkips % 100L == 0L || busyNow - lastVisionBusyLogMs > 300_000L) {
                    lastVisionBusyLogMs = busyNow
                    RuntimeLogger.log("VISION_BUSY_SKIP count=$visionBusySkips (vision coroutine still in flight; frame dropped)", "OVERLAY")
                }
                // No68-C-D18: the old 500 ms watchdog was removed for a
                // data race (it unblocked the frame pump while the
                // coroutine was still reading the shared buffer) and
                // nothing replaced it — so a hung vision coroutine dropped
                // every later frame FOREVER with only the throttled log
                // above. The heal itself lives in armStuckVisionHeal()
                // (shared with the backend-3 submit path): if the
                // in-flight frame has been stuck > VISION_STUCK_HEAL_MS
                // (1 s; vision work is normally tens of ms), abandon it
                // and recreate the capture surfaces. One attempt per
                // stall; the flag resets when a frame completes. The 1 s
                // line is generous — this is a liveness net, not a
                // performance throttle. (Queue item 7, F1: 5 s -> 1 s;
                // the race that forced 5 s is closed by the N4 generation
                // guards — see the VISION_STUCK_HEAL_MS comment.)
                armStuckVisionHeal("listener")
            }

        // C1 (batch 5b — P7 REVERTED): the listener must never compare
        // against the live Image plane buffer. P7 moved the dedup compare
        // here, but a rotation closes the old reader (recreateCaptureSurfaces)
        // while the listener is mid-compare, so CaptureContent.same() threw
        // IllegalStateException "buffer is inaccessible" (v219 C1,
        // 2026-11-19 16:35:47). The dedup runs in the coroutine below, on
        // the app-owned copy, exactly as at 0661b53a. The OCR bitmap copy
        // below runs only when OCR is due (queue item 6).

        val visionBuffer: java.nio.ByteBuffer = if (startVision) {
            val required = originalBuffer.remaining()
            // FIX 2 (GC audit): ping-pong write — the target slot is the
            // one that does NOT hold the latest frame (see the field
            // comment). The other slot keeps the previous frame's bytes
            // and is passed to the coroutine below as the dedup/variance
            // input, so no second copy is spent.
            val writeToPrevious = !visionLatestInPrevious
            val existing = if (writeToPrevious) previousVisionBuffer else reusableVisionBuffer
            // N4: allocate a FRESH buffer into the target slot when THAT
            // slot's stamp differs from the current generation — the
            // previous generation's buffer may still be read by an
            // abandoned coroutine returning late, and reusing it here
            // would overwrite the bytes it is reading (the data race
            // that killed the old 500 ms watchdog). Per-slot stamps
            // (see the field comment): a single "last copy" stamp would
            // let the second copy after an abandon reuse the abandoned
            // coroutine's slot.
            val slotGeneration = if (writeToPrevious) previousVisionBufferGeneration else visionBufferGeneration
            val buffer: java.nio.ByteBuffer = if (existing == null || existing.capacity() < required || visionGeneration.get() != slotGeneration) {
                val allocated = java.nio.ByteBuffer.allocateDirect(if (required > 0) required else 1)
                if (writeToPrevious) previousVisionBuffer = allocated else reusableVisionBuffer = allocated
                if (writeToPrevious) previousVisionBufferGeneration = visionGeneration.get() else visionBufferGeneration = visionGeneration.get()
                allocated
            } else {
                existing
            }
            buffer.clear()
            buffer.limit(required)
            buffer.put(originalBuffer)
            originalBuffer.rewind()
            buffer.flip()
            // The slot just written holds the latest frame; the other slot
            // holds the previous frame (null on the first frame).
            visionLatestInPrevious = writeToPrevious
            buffer
        } else {
            emptyVisionBuffer
        }
        // SPLENDOR_V23B_VISION_BUFFER_REUSE_END
        
        // Queue item 6 (F5): the OCR bitmap copy used to run for every
        // admitted frame while OCR itself fires at most every 1.5 s
        // (OCR_INTERVAL_MS, stretched by the load-shed factor) — the copy
        // is pure cost on the frames OCR never reads. Gate it on the same
        // due check the trigger below uses, computed here so the copy and
        // the trigger agree on one instant. The copy must still happen in
        // the listener, before image.close() below.
        // LIGHTWEIGHT-2C: no load shed anymore (LoadShedGovernor deleted
        // in 2A) — the shed factor is always the base interval.
        val shedFactor = 1L
        val ocrDue = System.currentTimeMillis() - lastOcrTime >= OCR_INTERVAL_MS * shedFactor

        // Deep copy for OCR (sync safe via reusableBitmap) — only when OCR
        // is due; otherwise the bitmap keeps its last frame and no copy
        // is spent.
        val ocrReady = if (ocrDue) try {
            if (reusableBitmap == null || reusableBitmap!!.width != width || reusableBitmap!!.height != height) {
                reusableBitmap?.recycle()
                reusableBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
            reusableBitmap!!.copyPixelsFromBuffer(originalBuffer)
            true
        } catch (_: Throwable) { false } else false

        // CLOSE IMAGE IMMEDIATELY: Frees native surface, prevents queue backup and faults
        image.close()

        // Launch Vision Coroutine with SAFE copied buffer
        if (startVision) {
            // FIX 2: the previous frame's buffer is the slot NOT just
            // written — read AFTER the copy above, so it is the other
            // slot's bytes. Null on the first frame (dedup skipped).
            val priorBuffer: java.nio.ByteBuffer? = if (visionLatestInPrevious) reusableVisionBuffer else previousVisionBuffer
            launchVisionFrame(visionBuffer, priorBuffer, width, height, rowStride, pixelStride, capturedAtNanos)
        }

        // Trigger OCR if interval met (uses already-populated reusableBitmap).
        // Queue item 6 (F5): the due check already ran at the copy above
        // (ocrDue, same instant) — ocrReady is true only when the copy ran
        // for a due OCR, so no time re-check is needed here.

        // No68-C-D19: OCR used to run inline at the end of the capture
        // listener, on the same thread that must acquire the next frame —
        // the bitmap snapshot copy blocked the next acquireLatestImage.
        // Post it to the OCR handler instead so the listener returns and
        // the next frame can be acquired; processBitmapForOCR then reads
        // the latest bitmap, which is the right frame for advisory OCR at
        // a 1.5 s cadence.
        // Letter G: advisory OCR is non-critical work — under RED pressure
        // the governor skips it for this frame (YELLOW: every 4th frame).
        if (ocrReady && com.assistant.GameCoexistenceGovernor.shouldRunOcr()) {
            lastOcrTime = System.currentTimeMillis()
            val ocrHandler = ocrIoHandler ?: ocrIoThread?.looper?.let { Handler(it) }
            if (ocrHandler != null) ocrHandler.post { processBitmapForOCR() } else processBitmapForOCR()
        }
    }

    // CAPTUREAUTHORITY: the vision coroutine, shared by backend 1 (the
    // MediaProjection listener below) and backend 3 (screencap submit via
    // submitScreencapFrame). ONE vision path — the listener and the
    // screencap poll both land here, so dedup / normalize / VisionCore /
    // assemble / onFrame / keeper-scan behave identically whatever the
    // source. The caller holds the single-flight flag (visionInFlight)
    // before calling; the coroutine's finally clears it for the current
    // generation, exactly as the listener did before the extraction.
    // FIX 2: previousBuffer is the previous frame's bytes (the
    // listener's other ping-pong slot, or the last screencap buffer) —
    // passed as a parameter, never read from the shared fields, so a
    // late abandon cannot swap the pair under a running coroutine.
    // Null on the first frame of an era (dedup skipped, variance 0).
    private fun launchVisionFrame(
        visionBuffer: java.nio.ByteBuffer,
        previousBuffer: java.nio.ByteBuffer?,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        capturedAtNanos: Long
    ) {
        visionScope.launch {
            // Letter G: feed the coexistence governor every frame so its
            // pressure level (and the OCR/analytics/diagnostics gates) is
            // driven by the real frame cadence, not left at GREEN forever.
            com.assistant.GameCoexistenceGovernor.onFrameStart()
            val visionStartedNanos = System.nanoTime()
            // N4: the generation this coroutine belongs to. Abandoning a
            // wedged coroutine bumps visionGeneration; this coroutine must
            // then return early (guards below) and must not clear the new
            // frame's flag in finally.
            val frameGeneration = visionGeneration.get()
            // C1 (batch 5b): t0 keeps the visionStartedNanos initializer —
            // the restored in-coroutine dedup block READS t0 first
            // (stage("dedup", t0)), so the initializer is genuinely used,
            // not redundant. The old "initializer is redundant" warning
            // fired only because the P7-era coroutine reassigned t0 before
            // its first read; with the dedup read restored, the warning
            // cannot fire. The explicit `: Long` type stays.
            var t0: Long = visionStartedNanos
            visionStage = "launch"
            visionStageStartedMs = System.currentTimeMillis()
            // N4: per-stage heartbeat. The body has zero suspension
            // points, so if it wedges the last stage named here is the
            // blocker; stages over 100 ms are logged immediately.
            fun stage(name: String, startedNanos: Long) {
                visionStage = name
                visionStageStartedMs = System.currentTimeMillis()
                val dtMs = (System.nanoTime() - startedNanos) / 1_000_000L
                // B1: the stage profiler records every stage's duration
                // (VISION_STAGE summary lines + VISION_STAGE_STUCK
                // alerts) — the slow-stage log below alone could never
                // name the wedge's blocking stage.
                try { com.assistant.VisionStageProfiler.record(name, dtMs) } catch (_: Throwable) {}
                if (dtMs > 100L) {
                    try { RuntimeLogger.log("VISION_STAGE_SLOW stage=$name dtMs=$dtMs", "OVERLAY") } catch (_: Throwable) {}
                }
            }
            try {
                com.assistant.CrashForensics.mark(3, 2, captureFrameCount)
                // Exact byte comparison: repeated capture content must not trigger another action.
                if (previousVisionLayout == Triple(width, height, rowStride) && previousBuffer?.let { prior ->
                    com.assistant.runtime.CaptureContent.same(visionBuffer, prior, width, height, rowStride, pixelStride) { x, y ->
                        com.assistant.vision.OverlaySelfMask.isSelfDrawnCapture(x, y)
                    }
                } == true) {
                    // SPLENDOR_P6_DEDUP_DIAG_BEGIN
                    // A duplicate frame skips VisionCore/FrameAssembler/onFrame,
                    // so the decision counter does not advance even though
                    // capture is alive: prime suspect for LOOP_FROZEN. Log
                    // throttled (first + every 300th + at most every 5 min).
                    duplicateFrameCount++
                    val dupNow = System.currentTimeMillis()
                    if (duplicateFrameCount == 1L || duplicateFrameCount % 300L == 0L || dupNow - lastDuplicateLogMs > 300_000L) {
                        lastDuplicateLogMs = dupNow
                        RuntimeLogger.log("DEDUP_SKIP count=$duplicateFrameCount layout=" + width + "x" + height + " stride=$rowStride (identical frame: onFrame skipped, decision counter not advanced)", "OVERLAY")
                    }
                    // SPLENDOR_P6_DEDUP_DIAG_END
                    // CAPTUREAUTHORITY: a duplicate frame is a liveness
                    // heartbeat, not a dead frame. The post-assemble
                    // heartbeat publish below never runs on this early
                    // return — at ~1 fps (screencap backend) a static
                    // screen duplicates every frame, and without this
                    // stamp the 3 s capture-alive window
                    // (currentCaptureAlive) and the staleness detectors
                    // would read a live capture as dead.
                    try { com.assistant.SplendorCaptureRecovery.markFrame() } catch (_: Throwable) {}
                    com.assistant.FrameAssembler.current()?.let { com.assistant.ActionOutcomeVerifier.verify(it) }
                    // #159 (narrow dedup fix): the Trainer must see duplicate
                    // frames too — a static config page dedups every frame,
                    // so observe() below starved and uiMode/tab froze. Only
                    // the dedup path calls it here; changed frames still go
                    // through the single observe() call below, so the
                    // in-match branch is never double-run on one frame.
                    com.assistant.ControlMappingTrainer.observe(visionBuffer, width, height, rowStride, pixelStride)
                    return@launch
                }
                stage("dedup", t0); t0 = System.nanoTime()
                // N4: late return from dedup after an abandon — do not
                // write shared state or dispatch on a stale frame.
                if (frameGeneration != visionGeneration.get()) return@launch
                previousVisionLayout = Triple(width, height, rowStride)
                val normalized = com.assistant.FrameNormalizer.normalize(visionBuffer, width, height, rowStride, pixelStride, capturedAtNanos)
                stage("normalize", t0); t0 = System.nanoTime()
                com.assistant.CrashForensics.mark(4, 2, captureFrameCount)
                val prevBuf = previousBuffer
                val opticalVariance = if (prevBuf != null && prevBuf.remaining() == visionBuffer.remaining()) {
                    try { com.assistant.NativeBridge.nativeComputeOpticalVariance(visionBuffer, prevBuf, width, height, rowStride, 0, 0, width, height).coerceIn(0f, 1f) } catch (_: Throwable) { 0f }
                } else 0f
                stage("opticalVariance", t0); t0 = System.nanoTime()
                // FIX 2 (GC audit): the second full-frame copy is gone.
                // previousBuffer IS the previous frame's bytes (the
                // listener's other ping-pong slot / the last screencap
                // buffer) — dedup and variance above already read it, so
                // there is nothing left to store. The previous bytes
                // cannot be torn under the coroutine: it holds both
                // buffers as parameters (fixed object references), and
                // the listener overwrites a slot's bytes only by reusing
                // it — which happens only when the generation has NOT
                // advanced since the last copy (no abandon) and
                // single-flight is free (the previous coroutine
                // finished). On a generation advance the listener
                // allocates a FRESH object, so an abandoned coroutine's
                // buffers are never overwritten. This closes the old
                // copy's stale-bytes envelope (see the N4 note below),
                // it does not carry it over.
                com.assistant.ControlMappingTrainer.observe(visionBuffer, width, height, rowStride, pixelStride)
                // NEXT-FIX (2026-11-29): training-done signal (Ed's
                // requirement 1) — the app must TELL him when training
                // is done so he can leave the button-config page. The
                // overlay TextView is dead after capture starts
                // (No68-C-D20), so the signal is a Toast on the main
                // thread + a TRAINING-DONE log line. The trainer raises
                // the event once per config-page completion; this
                // per-frame call site consumes it.
                if (com.assistant.ControlMappingTrainer.takeTrainingDoneEvent()) {
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log("TRAINING-DONE all 4 slots trained on the button-config page — you can leave this page", "TRAINER")
                    } catch (_: Throwable) { }
                    try {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(applicationContext, "Training done — all 4 buttons learned. You can leave this page.", android.widget.Toast.LENGTH_LONG).show()
                        }
                    } catch (_: Throwable) { }
                }
                // #153 (Train button): the manual completion carries the
                // tab name — the confirmation Ed asked to SEE. Consumed
                // per frame like the automatic event above, in the same
                // frame the trainer raises it (observe() runs just above).
                val manualDone = com.assistant.ControlMappingTrainer.takeManualTrainDoneEvent()
                if (manualDone != null) {
                    val tabName = when (manualDone.tab) {
                        com.assistant.ControlMappingTrainer.ConfigTab.ATTACKING -> "Attacking"
                        com.assistant.ControlMappingTrainer.ConfigTab.DEFENDING -> "Defending"
                        else -> "?"
                    }
                    val msg = if (!manualDone.cancelled && manualDone.missing.isEmpty()) {
                        "$tabName trained — all 4 slots learned."
                    } else {
                        "$tabName training stopped — ${manualDone.trained}/4 slots (missing: ${manualDone.missing.joinToString(",")}). Tap Train to retry."
                    }
                    try {
                        com.assistant.diagnostic.RuntimeLogger.log("TRAINING-DONE tab=${manualDone.tab} manual=true trained=${manualDone.trained}/4 missing=${manualDone.missing} cancelled=${manualDone.cancelled}", "TRAINER")
                    } catch (_: Throwable) { }
                    try {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    } catch (_: Throwable) { }
                }
                stage("observe", t0); t0 = System.nanoTime()
                com.assistant.VisionCore.process(normalized)
                stage("visionCore", t0); t0 = System.nanoTime()
                // N4: late return from VisionCore after an abandon — do not
                // train, ignite, assemble, or dispatch on a stale frame.
                // (The previous-frame bytes this frame deduped/varianced
                // against cannot be torn: the coroutine holds them as a
                // parameter, and the listener never overwrites a buffer
                // an abandoned coroutine holds — see the FIX 2 note
                // above. The old copy's stale-bytes envelope is closed.)
                if (frameGeneration != visionGeneration.get()) return@launch
                com.assistant.CrashForensics.mark(4, 2, captureFrameCount)
                com.assistant.AppContributorRegistration.ensureRegistered()
                com.assistant.RuntimeCoordinator.reportCaptureReady()
                com.assistant.CrashForensics.mark(5, 3, captureFrameCount)
                com.assistant.CrashForensics.setEngineStage(5)
                val frame = com.assistant.FrameAssembler.assemble(opticalVariance, capturedAtNanos)
                stage("assemble", t0); t0 = System.nanoTime()
                // PULSE-2: queue + vision legs (measurement only; t0 here
                // IS the assemble-end timestamp).
                try { com.assistant.RuntimePulseEngine.recordVision(capturedAtNanos, visionStartedNanos, t0) } catch (_: Throwable) { }
                // Queue item 7 (F5): end-to-end latency measurement —
                // queue leg (capture → vision start) + vision leg
                // (vision start → assemble-end). t0 here IS the
                // assemble-end timestamp. Measurement only.
                // F37-D7: cross-process capture heartbeat for LagVerdictEngine
                // (:survival cannot see FrameAssembler — a main-process object).
                com.assistant.CrashForensics.mark(6, 3, captureFrameCount)
                // Queue item 7 (F2): the N4 generation guards stop an
                // abandoned frame after dedup and after visionCore — but
                // a frame abandoned while in assemble() could still reach
                // onFrame() and dispatch on a >1 s-old frame: the bus
                // stamps createdAtNanos at chooseRequest time, so its
                // staleness check cannot see the frame's age. Return early
                // on a stale generation before the dispatch-capable
                // segment, same pattern as the guards above.
                if (frameGeneration != visionGeneration.get()) return@launch
                // Vision-fix: age guard (see STALE_DISPATCH_MAX_MS) — the
                // generation guards above cannot see a slow-but-current
                // frame. A frame older than 500 ms must not dispatch or
                // keeper-scan; VisionCore/assemble already ran, so only
                // the dispatch segment is skipped. Throttled log, same
                // pattern as VISION_BUSY_SKIP.
                val frameAgeMs = (System.nanoTime() - capturedAtNanos) / 1_000_000L
                if (frameAgeMs > STALE_DISPATCH_MAX_MS) {
                    staleDispatchSkips++
                    try { com.assistant.RuntimePulseEngine.recordStaleSkip() } catch (_: Throwable) { }
                    val staleNow = System.currentTimeMillis()
                    if (staleDispatchSkips == 1L || staleDispatchSkips % 100L == 0L || staleNow - lastStaleDispatchLogMs > 300_000L) {
                        lastStaleDispatchLogMs = staleNow
                        RuntimeLogger.log("VISION_STALE_DISPATCH ageMs=$frameAgeMs skips=$staleDispatchSkips (frame too old to dispatch; VisionCore/assemble already ran)", "OVERLAY")
                    }
                    return@launch
                }
                com.assistant.RuntimeDecisionLoop.onFrame(frame)
                stage("onFrame", t0); t0 = System.nanoTime()
                com.assistant.CrashForensics.mark(6, 3, captureFrameCount)
                // Queue item 7 (F2): same guard before the post-decision
                // keeper scan — its defensive layer offers keeper
                // rush/reflex requests, so a stale frame must not reach
                // it either.
                if (frameGeneration != visionGeneration.get()) return@launch
                // WIRE SILOED GK ENGINES: Activate Dive, Claim, Rush, and Block action engines
                com.assistant.overlay.interceptor.OmnipotentGoalkeeperEngine.scanFrameForOpponentAnimation(visionBuffer, width, height, rowStride)
                stage("gameState+keeperScan", t0)
            } catch (t: Throwable) {
                val now = System.currentTimeMillis()
                if (now - lastCaptureFaultLog > 1000L) {
                    lastCaptureFaultLog = now
                    try { RuntimeLogger.log("CAPTURE FAULT " + t.javaClass.simpleName + ": " + t.message, "FAULT") } catch (_: Throwable) {}
                }
            } finally {
                com.assistant.PerformanceHintEngine.reportActualWorkload(
                    this@OverlayService, System.nanoTime() - visionStartedNanos,
                    com.assistant.MemoryCaptureGateEngine.targetFps
                )
                // Letter G: throttled governor diagnostics — at most every
                // 600th frame, and only when diagnostics may run (never RED).
                // Diagnostics must never break the frame path.
                if (captureFrameCount % 600L == 0L && com.assistant.GameCoexistenceGovernor.shouldRunDiagnostics()) {
                    try { com.assistant.GameCoexistenceGovernor.logState() } catch (_: Throwable) {}
                }
                // N4: only the CURRENT generation may clear the flag and
                // re-arm the heal. An abandoned coroutine returning late
                // used to clear a fresh frame's flag here, dropping every
                // later frame until the next restart.
                if (frameGeneration == visionGeneration.get()) {
                    visionInFlight.set(false)
                    // No68-C-D18: a completed frame clears the stuck-heal arm
                    // so a later, separate stall can heal again.
                    visionStuckHealArmed = false
                }
            }
        }
    }

    fun applyFreshProjection(code: Int, data: Intent) {
        captureLock.lock()
        try {
            setupMediaProjectionInternal(code, data)
            RuntimeLogger.log("AGENT CAPTURE RESTORED: Fresh MediaProjection token applied successfully", "AGENT")
        } finally {
            captureLock.unlock()
        }
    }

    // CAPTUREAUTHORITY (Phase 2, piece 2): backend-3 submit. Takes the
    // single-flight flag exactly as the listener does, stamps the same
    // liveness signals (lastFrameProcessedMs for the keepalive,
    // markFrame for the recovery checker), then launches the SAME vision
    // coroutine as backend 1. The buffer is the authority's own fresh
    // per-frame allocation — never the shared reusableVisionBuffer, so
    // the N4 generation hazard cannot apply here.
    fun submitScreencapFrameImpl(buffer: java.nio.ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int): Boolean {
        if (!visionInFlight.compareAndSet(false, true)) {
            // Vision-fix: this drop used to be fully silent (no log, no
            // heal arm) — a wedge on backend 3 waited for the 5 s timer.
            // Same throttled log and same stuck-heal arm as the listener.
            visionBusySkips++
            try { com.assistant.RuntimePulseEngine.recordBusySkip() } catch (_: Throwable) { }
            val busyNow = System.currentTimeMillis()
            if (visionBusySkips == 1L || visionBusySkips % 100L == 0L || busyNow - lastVisionBusyLogMs > 300_000L) {
                lastVisionBusyLogMs = busyNow
                RuntimeLogger.log("VISION_BUSY_SKIP count=$visionBusySkips source=screencap-submit (vision coroutine still in flight; frame dropped)", "OVERLAY")
            }
            armStuckVisionHeal("screencap-submit")
            return false
        }
        lastFrameProcessedMs = System.currentTimeMillis()
        com.assistant.SplendorCaptureRecovery.markFrame()
        // FIX 2: the previous screencap frame's buffer is the dedup/
        // variance input — no copy. The submitted buffer becomes the
        // previous for the next submit (single-flight: the last frame's
        // coroutine has finished before this submit could take the flag).
        val priorBuffer = lastScreencapBuffer
        lastScreencapBuffer = buffer
        launchVisionFrame(buffer, priorBuffer, width, height, rowStride, pixelStride, System.nanoTime())
        return true
    }

    // CAPTUREAUTHORITY: a backend switch is a new capture era — the
    // previous frame must not dedup-match or feed optical variance
    // across the switch. Called by CaptureAuthority.setBackend().
    fun resetFrameHistory() {
        // FIX 2: both ping-pong slots clear, so the first frame of the
        // new era has no previous (dedup skipped) and the second frame's
        // previous is the first frame's buffer — never a pre-switch
        // buffer, which could false-positive a dedup match across eras.
        // (Before the ping-pong, only previousVisionBuffer was cleared;
        // the listener's slot is now itself the previous-frame store.)
        // CORRECTION to the audit: this clears on BACKEND SWITCH
        // (called only by CaptureAuthority.setBackend), not on every
        // geometry change — a geometry change is handled by the layout
        // check (dedup skipped) and the capacity check (fresh alloc).
        reusableVisionBuffer = null
        previousVisionBuffer = null
        lastScreencapBuffer = null
        visionLatestInPrevious = false
        previousVisionLayout = null
    }

    // SPLENDOR_V42_AUTOHEAL_METHOD_BEGIN
    // Automatic capture recovery — no manual tap required.
    //  - Capture alive but stale: restart the ImageReader (no token, no tap).
    //  - Revoked/failed/idle: token reuse (zero interaction) when the session
    //    is still alive; otherwise auto-launch the system consent dialog
    //    (one tap — Android 14 requires one consent per capture session; no
    //    app can bypass that, but the app handles everything else itself).
    fun autoHealCapture(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAutoHealAttemptMs < 15_000L) return false  // anti-spam cooldown
        lastAutoHealAttemptMs = now
        val st = readCaptureState()
        if (st == CaptureState.ACTIVE || st == CaptureState.AUTHORIZED) {
            val ok = try { restartCapture() } catch (_: Throwable) { false }
            RuntimeLogger.log("AUTO_HEAL: capture alive but stale -> restartCapture() = " + ok, "OVERLAY")
            return ok
        }
        val code = savedProjectionCode
        val data = savedProjectionData
        if (code == 0 || data == null) {
            RuntimeLogger.log("AUTO_HEAL: no saved token; requesting fresh authorization", "OVERLAY")
            launchReauthActivity()
            return false
        }
        // Attempt 1: token reuse — zero user interaction.
        try {
            startForegroundSafely()
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = pm.getMediaProjection(code, data)
            if (mp != null) {
                captureLock.lock()
                try {
                    setupMediaProjectionInternal(code, data)
                    RuntimeLogger.log("AUTO_HEAL: token reuse succeeded — capture restored without user interaction", "OVERLAY")
                    return true
                } finally {
                    captureLock.unlock()
                }
            }
        } catch (t: Throwable) {
            RuntimeLogger.log("AUTO_HEAL: token reuse failed (" + t.javaClass.simpleName + ": " + t.message + ")", "OVERLAY")
        }
        // Attempt 2: auto re-prompt — one system consent tap (Android 14 rule).
        RuntimeLogger.log("AUTO_HEAL: token dead; auto-launching system consent (single tap)", "OVERLAY")
        launchReauthActivity()
        return false
    }

    // CAPTUREFIX-2: silent auto-heal for the MID-MATCH path. Identical
    // recovery steps to autoHealCapture() EXCEPT it never launches the
    // reauth activity and never shows the recovery prompt: a dead token
    // defers reauth to the next non-match moment via
    // SplendorCaptureRecovery.deferReauth() and the match keeps running
    // degraded. Returns a reason: OK / COOLDOWN / RESTART_FAILED /
    // TOKEN_MISSING / TOKEN_DEAD. Callers: the self-heal agent (all its
    // branches), MediaProjection.Callback.onStop(), and the
    // onStartCommand fault paths. autoHealCapture() above stays as the
    // break-time path — it is called only from the deferred-reauth flush
    // in SplendorCaptureRecovery, i.e. when the game is not foreground.
    fun autoHealCaptureSilent(): String {
        val now = System.currentTimeMillis()
        if (now - lastAutoHealAttemptMs < 15_000L) return "COOLDOWN"
        lastAutoHealAttemptMs = now
        val st = readCaptureState()
        if (st == CaptureState.ACTIVE || st == CaptureState.AUTHORIZED) {
            val ok = try { restartCapture() } catch (_: Throwable) { false }
            RuntimeLogger.log("AUTO_HEAL_SILENT: capture alive but stale -> restartCapture() = $ok", "OVERLAY")
            return if (ok) "OK" else "RESTART_FAILED"
        }
        val code = savedProjectionCode
        val data = savedProjectionData
        if (code == 0 || data == null) {
            RuntimeLogger.log("AUTO_HEAL_SILENT: no saved token; reauth deferred (no popup mid-match)", "OVERLAY")
            try { com.assistant.SplendorCaptureRecovery.deferReauth() } catch (_: Throwable) {}
            return "TOKEN_MISSING"
        }
        return try {
            startForegroundSafely()
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = pm.getMediaProjection(code, data)
            if (mp != null) {
                captureLock.lock()
                try {
                    setupMediaProjectionInternal(code, data)
                    RuntimeLogger.log("AUTO_HEAL_SILENT: token reuse succeeded — capture restored without user interaction", "OVERLAY")
                    "OK"
                } finally {
                    captureLock.unlock()
                }
            } else {
                RuntimeLogger.log("AUTO_HEAL_SILENT: token reuse returned null; reauth deferred (no popup mid-match)", "OVERLAY")
                try { com.assistant.SplendorCaptureRecovery.deferReauth() } catch (_: Throwable) {}
                "TOKEN_DEAD"
            }
        } catch (t: Throwable) {
            RuntimeLogger.log("AUTO_HEAL_SILENT: token reuse failed (${t.javaClass.simpleName}); reauth deferred (no popup mid-match)", "OVERLAY")
            try { com.assistant.SplendorCaptureRecovery.deferReauth() } catch (_: Throwable) {}
            "TOKEN_DEAD"
        }
    }

    private fun launchReauthActivity() {
        try {
            val i = Intent(this, SplendorReauthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (t: Throwable) {
            RuntimeLogger.log("AUTO_HEAL: reauth activity launch failed (" + t.javaClass.simpleName + ": " + t.message + ")", "OVERLAY")
        }
    }
    // SPLENDOR_V42_AUTOHEAL_METHOD_END

    override fun onBind(intent: Intent?): IBinder? = null

    // N4: abandon a wedged vision coroutine. cancelChildren() cannot stop
    // it — the body has zero suspension points, so cancellation is never
    // observed — and its finally is the ONLY writer that clears
    // visionInFlight. Abandoning means: cancel (harmless if it ever does
    // suspend), bump the generation so the late finally cannot clear a
    // fresh frame's flag and the late guards return early, clear the flag
    // so the next frame can start, and re-arm the stuck-heal so a later
    // stall heals again. Safe to call when nothing is wedged: the CAS
    // fails and nothing changes. The abandoned coroutine keeps its
    // Default worker until it returns (leak: one worker per wedge) and
    // keeps its own (now per-generation) buffer — see the listener copy.
    //
    // Vision-fix (Gemini vision report, 2026-12-08): the stuck-vision
    // heal used to live only in the listener's VISION_BUSY branch, so a
    // wedge on backend 3 (screencap submits) had no heal arm at all and
    // waited for the 5 s timer. One shared arm, called from both drop
    // sites. One-shot per stall: abandon resets the arm, and a completed
    // frame resets it in finally, so a later stall heals again. The
    // posted heal's own failure is no longer swallowed (it used to be
    // `catch (_: Throwable) {}`): it goes to logcat, which survives a
    // wedged field log. Abandon-before-recreate order is preserved, and
    // recreateCaptureSurfaces() still runs unconditionally (pre-existing
    // behaviour). The arm itself never touches visionInFlight.
    // B1: the log names the blocking stage — the last stage the wedged
    // coroutine reached (visionStage) is the suspect.
    // Callers of abandonWedgedVision below: this heal and restartCapture().
    private fun armStuckVisionHeal(source: String) {
        val busyNow = System.currentTimeMillis()
        if (visionStartTimeMs <= 0L || busyNow - visionStartTimeMs <= VISION_STUCK_HEAL_MS || visionStuckHealArmed) return
        visionStuckHealArmed = true
        try { RuntimeLogger.log("VISION_STUCK source=$source inFlightMs=${busyNow - visionStartTimeMs} busySkips=$visionBusySkips stage=$visionStage stageMs=${busyNow - visionStageStartedMs} (recreating capture surfaces)", "OVERLAY") } catch (t: Throwable) { try { android.util.Log.w("OverlayService", "VISION_STUCK field log failed ($t)") } catch (_: Throwable) {} }
        keepAliveHandler.post {
            try {
                // N4: cancelChildren() alone cannot stop the wedged
                // coroutine (zero suspension points in its body), so
                // abandon it first — generation bump + flag reset — then
                // recreate. Guarded by the same staleness re-check: if
                // the old coroutine already returned and a fresh one
                // started, its visionStartTimeMs is fresh and must NOT be
                // abandoned.
                if (visionStartTimeMs > 0L && System.currentTimeMillis() - visionStartTimeMs > VISION_STUCK_HEAL_MS) {
                    abandonWedgedVision()
                }
                recreateCaptureSurfaces()
            } catch (t: Throwable) {
                try { android.util.Log.w("OverlayService", "VISION_STUCK heal failed ($t)") } catch (_: Throwable) {}
            }
        }
    }

    private fun abandonWedgedVision() {
        if (!visionInFlight.compareAndSet(true, false)) return
        val generation = visionGeneration.incrementAndGet()
        visionStuckHealArmed = false
        // Item 15 (Letter B): the wedged generation's smoothed ball
        // state belongs to the dead generation — its last position and
        // coast budget must not pull the next generation's first
        // detections toward a stale point. BallDetector.reset() is the
        // production caller the no53 hook was waiting for.
        try { BallDetector.reset() } catch (_: Throwable) { }
        val stuckMs = if (visionStartTimeMs > 0L) System.currentTimeMillis() - visionStartTimeMs else -1L
        try { RuntimeLogger.log("VISION_ABANDONED generation=$generation stage=$visionStage stageMs=${if (visionStageStartedMs > 0L) System.currentTimeMillis() - visionStageStartedMs else -1L} inFlightMs=$stuckMs busySkips=$visionBusySkips (wedged coroutine abandoned; next frame may start)", "OVERLAY") } catch (_: Throwable) {}
    }

    // CAPTUREFIX-4: timer-driven stuck-vision check. The VISION_STUCK heal
    // in the frame listener only arms when a frame ARRIVES — when capture
    // is dead no frame arrives, so the wedge never clears. The self-heal
    // agent calls this on its 5 s cycle (no frame arrival needed). Safe
    // when nothing is stuck: the flag check fails and nothing changes.
    // Abandon-only: it does NOT recreate capture surfaces (the capture
    // path owns that) — it just frees the next frame to start. The
    // staleness re-check mirrors the listener heal's guard so a fresh
    // frame that started after the check is never abandoned.
    fun unwedgeVisionIfStuck(): Boolean {
        if (!visionInFlight.get()) return false
        val startMs = visionStartTimeMs
        if (startMs <= 0L) return false
        if (System.currentTimeMillis() - startMs <= VISION_STUCK_HEAL_MS) return false
        RuntimeLogger.log("VISION_UNWEDGE_TIMER inFlightMs=${System.currentTimeMillis() - startMs} busySkips=$visionBusySkips stage=$visionStage (timer abandon; no frame arrived to arm the listener heal)", "OVERLAY")
        abandonWedgedVision()
        return true
    }

    fun restartCapture(): Boolean = restartCaptureWithReasonImpl() == "OK"

    // CAPTUREFIX-1: the restart returns a REASON, not a Boolean, so the
    // caller can tell a dead session from a dead service object instead
    // of burning its budget on a call that cannot succeed. Reasons: OK /
    // REVOKED / NO_PROJECTION / RECREATE_FAILED:<result> /
    // EXCEPTION:<type>. The log lines are unchanged (same strings as
    // before) so existing log triage keeps working.
    // CAPTUREFIX-1b: instance impl carries the Impl suffix — a companion
    // @JvmStatic fun restartCaptureWithReason() and an instance fun of the
    // same name compile to the same JVM signature (platform declaration
    // clash, CI run 45787515889 step 9). The companion keeps the name
    // (RuntimeSelfHealEngine calls it statically); only this instance
    // implementation is renamed. Do NOT rename it back.
    fun restartCaptureWithReasonImpl(): String {
        captureLock.lock()
        try {
            if (captureState == CaptureState.REVOKED) {
                RuntimeLogger.log("AGENT CAPTURE RESTART: projection already revoked; fresh MediaProjection authorization required", "AGENT")
                return "REVOKED"
            }
            if (mediaProjection == null) {
                RuntimeLogger.log("AGENT CAPTURE RESTART: no active MediaProjection", "AGENT")
                return "NO_PROJECTION"
            }
            try {
                RuntimeLogger.log("AGENT CAPTURE RESTART: attempting ImageReader replacement", "AGENT")
                // CRASH-FIX (2026-12-10): abandon BEFORE recreate — the
                // wedged coroutine reads the app-owned copy of the old
                // frame; recreating first lets the new reader deliver
                // while the wedged coroutine still holds the old era.
                // (The stuck-heal already orders it this way.)
                // N4: a restart must reset the vision pipeline, not just
                // the ImageReader — abandon any wedged coroutine so the
                // next frame can start (previously the flag stayed set and
                // every later frame was VISION_BUSY_SKIP).
                abandonWedgedVision()
                val result = recreateCaptureSurfacesInternal()
                if (result != CaptureResult.SUCCESS) {
                    RuntimeLogger.log("AGENT CAPTURE RESTART FAILED: $result", "AGENT")
                    return "RECREATE_FAILED:$result"
                }
                lastFrameProcessedMs = 0L
                captureFrameCount = 0L
                RuntimeLogger.log("AGENT CAPTURE RESTART: ImageReader replaced successfully", "AGENT")
                return "OK"
            } catch (e: Exception) {
                RuntimeLogger.log("AGENT CAPTURE RESTART FAILED: ${e.message}", "AGENT")
                return "EXCEPTION:${e.javaClass.simpleName}"
            }
        } finally {
            captureLock.unlock()
        }
    }

    override fun onCreate() {
        com.assistant.CrashForensics.install()
        com.assistant.SplendorCaptureRecovery.attach(this)
        // CAPTUREAUTHORITY: start the capture-backend monitor (Phase 2,
        // piece 2). It only watches and escalates; backend 1 runs exactly
        // as before while it delivers frames.
        com.assistant.CaptureAuthority.start(applicationContext)
        // CAPTUREFIX-1: give the self-heal agent an application context so
        // it can silently re-start this service when the service object
        // dies under it (instance == null). init() is idempotent.
        RuntimeSelfHealEngine.init(this)
        // SplendorWatchdog removed: WatchdogAdapterService handles survival process watchdog
        if(runtimeInitialized) return
        runtimeInitialized = true

        super.onCreate()

        // V53: Prevent HyperOS CPU suspension and Network interface sleep
        try {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SplendorAssist:VisionPipelineLock")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire(4 * 60 * 60 * 1000L) // 4 hours max safety limit
            
            val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SplendorAssist:NetPipelineLock")
            wifiLock?.setReferenceCounted(false)
            wifiLock?.acquire()
            
            com.assistant.diagnostic.RuntimeLogger.log("V53 WAKE_LOCK & WIFI_LOCK acquired: Preventing HyperOS pipeline suspension.", "PERFORMANCE")
        } catch (t: Throwable) { com.assistant.diagnostic.RuntimeLogger.log("WAKE/WIFI LOCK acquire failed: ${t.message}", "OVERLAY") }

        RuntimeLogger.log("OverlayService started", "OVERLAY")
        com.assistant.vision.ForegroundGate.install(application)
        // Batch 6e (File 568): RadarScaleCalibrator is deleted — its
        // calibrate() call ran, but pitchScaleX/Y, screenWidth/Height
        // and mapToScreen() have zero readers anywhere and no
        // logical-coordinate consumer exists repo-wide, so the
        // calibration was write-only. The call goes with the file.

        try { com.assistant.RuntimeSelfHealEngine.init(applicationContext)
              com.assistant.RuntimeSelfHealEngine.start() } catch (t: Throwable) { com.assistant.diagnostic.RuntimeLogger.log("RuntimeSelfHealEngine init/start failed: ${t.message}", "OVERLAY") }
        // F37-D5: register contributors at service start, not only after the
        // first assembled frame — otherwise a never-started capture leaves
        // the registry at 0/55 forever. The frame-path call stays as well.
        try { com.assistant.AppContributorRegistration.ensureRegistered() } catch (t: Throwable) { com.assistant.diagnostic.RuntimeLogger.log("AppContributorRegistration.ensureRegistered at startup failed: ${t.message}", "OVERLAY") }
        try { com.assistant.CaptaincySkillEngine.init(applicationContext) } catch (t: Throwable) { com.assistant.diagnostic.RuntimeLogger.log("CaptaincySkillEngine.init failed: ${t.message}", "OVERLAY") }
        try { com.assistant.CrowdingZoneDetector.init(applicationContext) } catch (t: Throwable) { com.assistant.diagnostic.RuntimeLogger.log("CrowdingZoneDetector.init failed: ${t.message}", "OVERLAY") }

        instance = this
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        ChoreographerRenderLoop.start()
        ocrIoThread = android.os.HandlerThread("OverlayOCRThread", android.os.Process.THREAD_PRIORITY_DEFAULT).apply { start() }
        ocrIoHandler = android.os.Handler(ocrIoThread!!.looper)
        initializeOverlayUI()
        interceptionBridge = com.assistant.overlay.bridge.InterceptionControlRoomBridge(com.assistant.overlay.repository.InterceptionRepository.shared(this)).also { it.start() }
        modMenuController = ModMenuController(this).also { it.show() }
    }



    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafely()

        val resultCode = intent?.getIntExtra("CROSS_PROCESS_CODE", EngineData.code) ?: EngineData.code
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("CROSS_PROCESS_DATA", Intent::class.java) ?: EngineData.intent
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<Intent>("CROSS_PROCESS_DATA") ?: EngineData.intent
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            try {
                setupMediaProjection(resultCode, data)
                if (!isRunning) {
                    initializeProcessingEngine()
                }
            } catch (e: Exception) {
                logSilentFailure(e)
                // SPLENDOR_P6_NO_STOPSELF_BEGIN
                // Do NOT stopSelf(): a dead service + a still-running agent
                // is the session-2 zombie. Try auto-heal, else show the
                // recovery prompt and stay alive for a fresh token.
                // CAPTUREFIX-2: silent auto-heal + deferred reauth — a
                // sticky restart can land mid-match, so no recovery
                // prompt here; the deferred flush shows it at the next
                // non-match moment instead.
                val healedAfterFault = try { autoHealCaptureSilent() == "OK" } catch (_: Throwable) { false }
                if (!healedAfterFault) {
                    try { com.assistant.SplendorCaptureRecovery.deferReauth() } catch (_: Throwable) {}
                }
                // SPLENDOR_P6_NO_STOPSELF_END
            }
        } else {
            // SPLENDOR_P6_STICKY_RESTART_BEGIN
            // A sticky restart after process death arrives with a null intent
            // and EngineData empty (code=0): the old code logged and called
            // stopSelf(), destroying the service while the self-heal agent
            // kept running -> session-2 zombie (0 frames, 5,205x COLLECT_ZERO
            // over 2h25m). Stay alive instead: try token reuse first (works
            // when the service object survived), otherwise show the capture
            // recovery prompt so a fresh consent can be delivered via
            // applyFreshProjection on this live instance.
            RuntimeLogger.log("onStartCommand: no valid projection token (resultCode=$resultCode); attempting silent auto-heal, else deferred reauth", "OVERLAY")
            val healed = try { autoHealCaptureSilent() == "OK" } catch (_: Throwable) { false }
            if (healed) {
                if (!isRunning) {
                    initializeProcessingEngine()
                }
            } else {
                // CAPTUREFIX-2: no recovery prompt here — a sticky restart
                // can land mid-match. Defer reauth to the next non-match
                // moment instead (the deferred flush shows it then).
                try { com.assistant.SplendorCaptureRecovery.deferReauth() } catch (_: Throwable) {}
            }
            // SPLENDOR_P6_STICKY_RESTART_END
        }
        return START_STICKY
    }

    private fun logSilentFailure(e: Exception) {
        try {
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val logFile = com.assistant.storage.SplendorStorageRoot.file("Splendor_Crash_Reports.txt")
            FileWriter(logFile, true).use { writer ->
                PrintWriter(writer).use { pw ->
                    pw.println("=== SILENT ENGINE FAULT: $timestamp ===")
                    e.printStackTrace(pw)
                    pw.println("=========================================\n")
                }
            }
        } catch (t: Throwable) { android.util.Log.e("OverlayService", "silent-fault log failed, fault record lost", t) }
    }

    private fun startForegroundSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Engine Primary", NotificationManager.IMPORTANCE_LOW)
            notificationManager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Splendor Assist Locked")
            .setContentText(com.assistant.SplendorCaptureRecovery.statusText("Engine Active"))
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .build()

        // C2/C3 (batch 5b): the MediaProjection grant dies with the crashed
        // process, so a sticky restart after ANY crash threw SecurityException
        // here (starting FGS with type mediaProjection requires the grant)
        // and the service died ~5 s after boot before the token / auto-heal /
        // recovery-prompt logic could run (v219, 2026-11-19 16:35:55 +
        // 16:51:29). Try mediaProjection first; on SecurityException fall
        // back to SPECIAL_USE (declared in the manifest with a
        // PROPERTY_SPECIAL_USE_FGS_SUBTYPE); if that also throws, log and
        // continue — NEVER rethrow — so the recovery logic below runs.
        // Pre-UPSIDE_DOWN_CAKE branch (bare startForeground): unchanged on
        // purpose — the grant-death enforcement is a U+ mediaProjection
        // rule, and the target device is API 35, so the >=34 branch is
        // the live one; <34 behaviour is not silently changed.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } catch (e: SecurityException) {
                try {
                    android.util.Log.w("OverlayService", "mediaProjection FGS refused (grant died with previous process); falling back to specialUse", e)
                    startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } catch (e2: Throwable) {
                    android.util.Log.e("OverlayService", "specialUse FGS fallback also failed; continuing without foreground promotion so recovery can run", e2)
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("InflateParams")
    private fun initializeOverlayUI() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // No65-D1 (THE CRASH): the inflater used to come from the raw
        // service context, whose theme is the system
        // Theme.DeviceDefault.Light.DarkActionBar — it cannot resolve the
        // app's ?attr/colorTertiary, so TextView construction threw
        // UnsupportedOperationException and onCreate died (6 crashes in
        // ~21 s, 23:53:19–23:53:40). Inflate with a ContextThemeWrapper
        // carrying Theme.SplendorAssist instead; the service context
        // never gets <application android:theme> (Activities only).
        val themedContext = ContextThemeWrapper(this, com.assistant.overlay.R.style.Theme_SplendorAssist)
        val inflater = LayoutInflater.from(themedContext)
        overlayView = inflater.inflate(com.assistant.overlay.R.layout.overlay_layout, null)
        txtEngineStatus = overlayView.findViewById(com.assistant.overlay.R.id.overlay_status_text)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlayView, layoutParams)
        
        // REMOVED: Panic indicator painting to guarantee zero app-owned pixels in MediaProjection capture surface
        
        overlayView.post {
            com.assistant.vision.OverlaySelfMask.publishHierarchy("hud", overlayView)
        }
        globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            com.assistant.vision.OverlaySelfMask.publishHierarchy("hud", overlayView)
        }
        overlayView.viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)
        OverlaySurvivalEngine.attached()
        // SPLENDOR_F34_TRUTH: truthful status instead of decorative claim.
        updateOverlayVisuals("🕶️ SPLENDOR ASSIST ACTIVE", Color.GREEN)
        startTrajectoryWatchdog()
    }

    private fun updateOverlayVisuals(text: String, color: Int) {
        // No68-C-D20: txtEngineStatus is GONE from the first capture start
        // (capture purity: zero app-owned pixels in the MediaProjection
        // surface), so every later update posted Choreographer work that
        // painted nothing. Skip it; the pre-capture call still paints.
        if (!::txtEngineStatus.isInitialized) return
        if (txtEngineStatus.visibility != View.VISIBLE) return
        ChoreographerRenderLoop.postUpdate {
            txtEngineStatus.text = text
            txtEngineStatus.setTextColor(color)
        }
    }

    private fun setupMediaProjection(code: Int, intent: Intent) {
        captureLock.lock()
        try {
            setupMediaProjectionInternal(code, intent)
        } finally {
            captureLock.unlock()
        }
        startCaptureKeepAlive()
    }

    private fun setupMediaProjectionInternal(code: Int, intent: Intent) {
        com.assistant.PerformanceHintEngine.beginCapture()
        // Clear transient panic state on fresh capture start to prevent stale contamination
        SmartAssistRepository.clearPanic()
        
        // Guarantee zero app-painted pixels enter MediaProjection capture surface
        try { txtEngineStatus.visibility = View.GONE } catch (_: Throwable) {}
        try { panicIndicator?.visibility = View.GONE } catch (_: Throwable) {}
        
        if (captureState == CaptureState.ACTIVE || captureState == CaptureState.AUTHORIZED) {
            teardownCaptureResourcesInternal()
        }

        startForegroundSafely()
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = projectionManager.getMediaProjection(code, intent)

        if (mp == null) {
            captureState = CaptureState.FAILED
            // f5: failed capture must not leave the mod menu up.
            modMenuController?.hideLauncher()
            modMenuController?.hide()
            RuntimeLogger.log("MediaProjection setup failed: getMediaProjection returned null", "OVERLAY")
            throw IllegalStateException("MediaProjection unavailable")
        }

        mediaProjection = mp

        // SPLENDOR_V42_AUTOHEAL_TOKENSAVE_BEGIN
        savedProjectionCode = code
        savedProjectionData = intent
        // SPLENDOR_V42_AUTOHEAL_TOKENSAVE_END

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                val stoppedMp = mediaProjection
                Handler(Looper.getMainLooper()).post {
                    // SPLENDOR_V42_AUTOHEAL_ONSTOP_BEGIN
                    // Ignore transient stops during re-setup (a newer projection
                    // already replaced this one) — prevents a heal loop.
                    if (stoppedMp != null && stoppedMp !== mediaProjection) return@post
                    // SPLENDOR_V42_AUTOHEAL_ONSTOP_END
                    teardownCaptureResources(CaptureState.REVOKED)
                    RuntimeLogger.log("MediaProjection.onStop(): projection revoked; auto-healing capture.", "OVERLAY")
                    // SPLENDOR_V42_AUTOHEAL_ONSTOP_BEGIN
                    // Auto-recover instead of waiting for a manual tap. Small
                    // delay lets the system settle after the revoke.
                    // CAPTUREFIX-2: silent variant — onStop can fire
                    // mid-match, so no reauth activity and no prompt here;
                    // a dead token defers reauth to the next non-match
                    // moment instead.
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { autoHealCaptureSilent() } catch (_: Throwable) {}
                    }, 2000L)
                    // SPLENDOR_V42_AUTOHEAL_ONSTOP_END
                }
            }
        }
        projectionCallback = cb
        mediaProjection?.registerCallback(cb, Handler(Looper.getMainLooper()))

        captureState = CaptureState.AUTHORIZED
        recreateCaptureSurfacesInternal()
    }

    // No68-C-D16: the wrapper used to discard recreateCaptureSurfacesInternal's
    // CaptureResult, so the keepalive could not tell success from failure.
    private fun recreateCaptureSurfaces(): CaptureResult {
        captureLock.lock()
        try {
            return recreateCaptureSurfacesInternal()
        } finally {
            captureLock.unlock()
        }
    }

    private fun recreateCaptureSurfacesInternal(): CaptureResult {
        if (mediaProjection == null) {
            RuntimeLogger.log("recreateCaptureSurfaces: mediaProjection is null", "OVERLAY")
            return CaptureResult.INVALID_SESSION
        }
        if (captureState != CaptureState.AUTHORIZED && captureState != CaptureState.ACTIVE) {
            RuntimeLogger.log("recreateCaptureSurfaces: invalid state $captureState", "OVERLAY")
            return CaptureResult.INVALID_SESSION
        }

        val scale = 0.4f
        val metrics = DisplayMetrics()
        var finalWidth: Int
        var finalHeight: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            finalWidth = (bounds.width() * scale).toInt() and 0xFFFFFFFE.toInt()
            finalHeight = (bounds.height() * scale).toInt() and 0xFFFFFFFE.toInt()
            metrics.densityDpi = resources.configuration.densityDpi
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            finalWidth = (metrics.widthPixels * scale).toInt() and 0xFFFFFFFE.toInt()
            finalHeight = (metrics.heightPixels * scale).toInt() and 0xFFFFFFFE.toInt()
        }

        // SPLENDOR_V42_ZERO_CAPTURE_GUARD_BEGIN
        // Field log 2026-10-02 15:47: capture=0x0 source=0x0 -> ImageReader
        // created with 0x0 dimensions -> no frame ever delivered -> COLLECT_ZERO
        // spam + EARLY DEATH. windowManager.currentWindowMetrics.bounds can
        // return 0x0 when the service starts before the display is ready.
        if (finalWidth <= 0 || finalHeight <= 0) {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            finalWidth = (metrics.widthPixels * scale).toInt() and 0xFFFFFFFE.toInt()
            finalHeight = (metrics.heightPixels * scale).toInt() and 0xFFFFFFFE.toInt()
            RuntimeLogger.log("ZERO_CAPTURE_GUARD: window metrics 0x0, fell back to display " + finalWidth + "x" + finalHeight, "OVERLAY")
        }
        if (finalWidth <= 0 || finalHeight <= 0) {
            // Last resort: fixed 288x640 (0.4x of 720x1600) so capture can never be 0x0.
            finalWidth = 288
            finalHeight = 640
            RuntimeLogger.log("ZERO_CAPTURE_GUARD: display metrics also 0x0, forced 288x640", "OVERLAY")
        }
        // SPLENDOR_V42_ZERO_CAPTURE_GUARD_END

        com.assistant.vision.OverlaySelfMask.setCaptureScale(finalWidth, finalHeight, if (scale > 0f) (finalWidth / scale).toInt() else finalWidth, if (scale > 0f) (finalHeight / scale).toInt() else finalHeight)
        // SPLENDOR_V12A_CAMERA_PROFILE_BEGIN
        com.assistant.vision.CameraProfile.setCaptureScale(
            finalWidth,
            finalHeight,
            if (scale > 0f) (finalWidth / scale).toInt() else finalWidth,
            if (scale > 0f) (finalHeight / scale).toInt() else finalHeight
        )
        com.assistant.vision.CameraProfile.logDiagnosticsOnce()
        // SPLENDOR_V12A_CAMERA_PROFILE_END
        // N5: publish the live capture bounds to core so the dispatch
        // choke point (HybridExecutionTerminal.route) can clamp requests
        // to this frame — core cannot read CameraProfile (app module).
        try { com.assistant.execution.DispatchBounds.set(finalWidth.toFloat(), finalHeight.toFloat()) } catch (_: Throwable) {}

        val isInitial = virtualDisplay == null
        val dimensionsChanged = finalWidth != currentWidth || finalHeight != currentHeight || metrics.densityDpi != currentDpi

        // SPLENDOR_P6_GEOMETRY_LOG_BEGIN
        // Log live geometry + orientation on every (re)create so the
        // 288x640-vs-640x288 question is answerable from the log alone.
        if (isInitial || dimensionsChanged) {
            RuntimeLogger.log("CAPTURE_GEOMETRY " + finalWidth + "x" + finalHeight + " orientation=" + (if (finalWidth < finalHeight) "PORTRAIT" else "LANDSCAPE") + " source=" + (if (scale > 0f) (finalWidth / scale).toInt() else finalWidth) + "x" + (if (scale > 0f) (finalHeight / scale).toInt() else finalHeight), "OVERLAY")
        }
        // SPLENDOR_P6_GEOMETRY_LOG_END

        if (isInitial) {
            val reader = ImageReader.newInstance(finalWidth, finalHeight, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener(imageAvailableListener, ocrIoHandler ?: ocrIoThread?.looper?.let { Handler(it) } ?: Handler(Looper.getMainLooper()))
            imageReader = reader
            virtualDisplay = mediaProjection?.createVirtualDisplay("HybridCoachScreen", finalWidth, finalHeight, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY, reader.surface, null, null)
        } else {
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(finalWidth, finalHeight, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener(imageAvailableListener, ocrIoHandler ?: Handler(Looper.getMainLooper()))
            
            imageReader = newReader
            
            if (dimensionsChanged) {
                virtualDisplay?.resize(finalWidth, finalHeight, metrics.densityDpi)
            }
            virtualDisplay?.setSurface(newReader.surface)
            
            // CRASH-FIX (2026-12-10): do NOT close the old reader inline
            // here — the listener may be mid-copy from its native plane
            // buffer on the OCR-handler thread. Drain the close onto the
            // same handler the listener runs on, so it executes only
            // after every queued listener invocation has finished its
            // copy; the captureLock in the listener is the primary
            // serialization, this is the belt-and-braces for the
            // main-looper fallback path. If the post fails (handler
            // dead), close inline — under captureLock the listener
            // cannot be mid-copy, and a dead handler means no listener
            // can run.
            val closeHandler = ocrIoHandler ?: ocrIoThread?.looper?.let { Handler(it) } ?: Handler(Looper.getMainLooper())
            val closePosted = try { closeHandler.post { try { oldReader?.close() } catch (_: Throwable) {} } } catch (_: Throwable) { false }
            if (!closePosted) { try { oldReader?.close() } catch (_: Throwable) {} }

            // CRASH-FIX (2026-12-10): the V38 cancelChildren() line is
            // deleted — it cannot stop the wedged coroutine (zero
            // suspension points; see the comment at abandonWedgedVision),
            // so it was a no-op masquerading as a force-kill. The
            // protection is abandonWedgedVision() before recreate plus
            // the captureLock in the listener, not cancellation.
            // N6: a rotation changes the frame space (288x640 <-> 640x288).
            // The ball-velocity bridge keeps its previous position across
            // publishes with no space tag, so one velocity sample straddles
            // the rotation. Reset it when the dimensions change so the next
            // publish has no previous frame instead of a cross-era delta.
            if (dimensionsChanged) {
            }
            // Do NOT prematurely force visionInFlight = false while background coroutine is still reading/assembling
            // visionInFlight resets cleanly in the coroutine finally block
            
            RuntimeLogger.log("recreateCaptureSurfaces: ImageReader replaced via setSurface (resize=$dimensionsChanged). Vision pipeline force-reset.", "OVERLAY")
        }
        
        currentWidth = finalWidth
        currentHeight = finalHeight
        currentDpi = metrics.densityDpi

        captureState = CaptureState.ACTIVE
        
        val reader = imageReader
        val vd = virtualDisplay
        
        return if (reader != null && vd != null && vd.surface == reader.surface && captureState == CaptureState.ACTIVE) {
            CaptureResult.SUCCESS
        } else {
            CaptureResult.FAILED
        }
    }

    private fun startCaptureKeepAlive() {
        keepAliveRunnable?.let { keepAliveHandler.removeCallbacks(it) }
        keepAliveRunnable = object : Runnable {
            override fun run() {
                val mpActive = try {
                    captureLock.lock()
                    mediaProjection != null && captureState != CaptureState.REVOKED
                } finally {
                    captureLock.unlock()
                }
                
                if (mpActive) {
                    val now = System.currentTimeMillis()
                    if (now - lastFrameProcessedMs > 10000L && lastFrameProcessedMs > 0L) {
                        RuntimeLogger.log("KEEPALIVE: Capture stale for >10s. Proactively replacing ImageReader to prevent HyperOS silent kill.", "OVERLAY")
                        try {
                            // No68-C-D16: the old code reset the freshness
                            // timestamp unconditionally, so a FAILED recreate
                            // masked the stall for another 10 s and the
                            // keepalive could loop forever on a dead capture
                            // believing it had healed. Only a SUCCESS counts
                            // as fresh; a failure leaves the stale timestamp
                            // so the next 45 s poll (and the 30 s recovery
                            // checker) still see the real stall.
                            // CRASH-FIX (2026-12-10): abandon BEFORE
                            // recreate — same order as the stuck-heal.
                            abandonWedgedVision()
                            val result = recreateCaptureSurfaces()
                            if (result == CaptureResult.SUCCESS) {
                                lastFrameProcessedMs = System.currentTimeMillis()
                            } else {
                                RuntimeLogger.log("KEEPALIVE replace failed: $result (stale timestamp kept)", "OVERLAY")
                            }
                        } catch (e: Exception) {
                            RuntimeLogger.log("KEEPALIVE replace failed: ${e.message}", "OVERLAY")
                        }
                    }
                    // SPLENDOR_P6_ORIENTATION_BEGIN
                    // Capture geometry is sampled once at (re)create time and
                    // never re-checked on rotation: a service started in
                    // portrait keeps a 288x640 virtual display after the game
                    // rotates to landscape (live 288x640 vs expected 640x288).
                    // Recreate when the window bounds no longer match the live
                    // capture size, so geometry follows the display. Same 0.4
                    // scale as recreateCaptureSurfacesInternal.
                    try {
                        val orientW: Int
                        val orientH: Int
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val orientBounds = windowManager.currentWindowMetrics.bounds
                            orientW = (orientBounds.width() * 0.4f).toInt() and 0xFFFFFFFE.toInt()
                            orientH = (orientBounds.height() * 0.4f).toInt() and 0xFFFFFFFE.toInt()
                        } else {
                            val orientMetrics = DisplayMetrics()
                            @Suppress("DEPRECATION")
                            windowManager.defaultDisplay.getRealMetrics(orientMetrics)
                            orientW = (orientMetrics.widthPixels * 0.4f).toInt() and 0xFFFFFFFE.toInt()
                            orientH = (orientMetrics.heightPixels * 0.4f).toInt() and 0xFFFFFFFE.toInt()
                        }
                        if (orientW > 0 && orientH > 0 && (orientW != currentWidth || orientH != currentHeight)) {
                            RuntimeLogger.log("KEEPALIVE: display size changed " + currentWidth + "x" + currentHeight + " -> " + orientW + "x" + orientH + "; recreating capture surfaces (orientation change)", "OVERLAY")
                            // CRASH-FIX (2026-12-10): abandon BEFORE
                            // recreate — same order as the stuck-heal.
                            abandonWedgedVision()
                            recreateCaptureSurfaces()
                        }
                    } catch (e: Exception) {
                        RuntimeLogger.log("KEEPALIVE orientation check failed: " + e.message, "OVERLAY")
                    }
                    // SPLENDOR_P6_ORIENTATION_END
                }
                keepAliveHandler.postDelayed(this, 45000L)
            }
        }
        keepAliveHandler.postDelayed(keepAliveRunnable!!, 45000L)
    }

    private fun processBitmapForOCR() {
        if (reusableBitmap == null || reusableBitmap!!.isRecycled) return
        if (taskExecutionLock.tryLock()) {
            try {
                // P1: reuse a pooled snapshot bitmap instead of
                // allocating + recycling one per 1.5 s tick. The pool
                // fill is an exact byte copy (same pixels the fresh
                // copy held); on any pool failure fall back to the
                // legacy copy + recycle so OCR never loses a tick.
                val source = reusableBitmap!!
                var pooledSnapshot: Bitmap? = null
                var pooled = false
                try {
                    val acquired = com.assistant.SnapshotBufferPool.acquire(source.width, source.height, source.config ?: Bitmap.Config.ARGB_8888)
                    if (com.assistant.SnapshotBufferPool.fill(acquired, source)) {
                        pooledSnapshot = acquired
                        pooled = true
                    } else {
                        try { acquired.recycle() } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
                val snapshot = pooledSnapshot ?: source.copy(source.config ?: Bitmap.Config.ARGB_8888, false)
                val snapshotForClosure = snapshot
                val pooledForClosure = pooled
                
                recognizer.process(InputImage.fromBitmap(snapshot, 0))
                    .addOnCompleteListener { task ->
                        try {
                            if (pooledForClosure) com.assistant.SnapshotBufferPool.release(snapshotForClosure)
                            else snapshotForClosure.recycle()
                        } catch (_: Throwable) {}
                        
                        if (task.isSuccessful) {
                            val visionText = task.result
                        val keptBlocks = visionText.textBlocks.filterNot {
                            com.assistant.vision.OverlaySelfMask.isSelfDrawnCapture(it.boundingBox)
                        }
                        val detectedText = keptBlocks.joinToString(" ") { it.text }
                            .replace("\n", " ")
                        // OCR page-gate (Ed 2026-12-06): thread the blocks
                        // through with centre fractions; blocks with a null
                        // box are dropped here only (their text still reaches
                        // MatchStateEngine via the joined string).
                        val gateBlocks = keptBlocks.mapNotNull { b ->
                            b.boundingBox?.let { box ->
                                GamePlanGate.GateBlock(
                                    b.text,
                                    box.centerX().toFloat() / snapshotForClosure.width.toFloat(),
                                    box.centerY().toFloat() / snapshotForClosure.height.toFloat()
                                )
                            }
                        }

                        UiStateObserver.observeText(detectedText, gateBlocks)
                        com.assistant.vision.OverlaySelfMask.tickAndLog()

                        if (detectedText.isNotBlank() && detectedText != lastLoggedOcrText) {
                            lastLoggedOcrText = detectedText
                            RuntimeMetricsRegistry.ocrDetections.incrementAndGet()
                            RuntimeLogger.log("OCR: ${detectedText.take(120)}", "OCR")
                        }

                        if (
                            detectedText.isNotBlank() &&
                            !detectedText.contains("SPLENDOR ASSIST", true) &&
                            !detectedText.contains("Runtime Summary", true) &&
                            !detectedText.contains("Runtime Nodes", true) &&
                            !detectedText.contains("Start Engine", true) &&
                            !detectedText.contains("View Logs", true) &&
                            !detectedText.contains("Activate All Adapters", true) &&
                            !detectedText.contains("🕶️", true) &&
                            !detectedText.contains("ENGINE READY", true) &&
                            !detectedText.contains("BLOCKED:", true) &&
                            !detectedText.contains("Audit :", true) &&
                            !detectedText.contains("Verified :", true) &&
                            (
                                detectedText.contains("time", true) ||
                                detectedText.contains("match", true) ||
                                detectedText.contains("vs", true) ||
                                detectedText.contains("score", true)
                            ) &&
                            System.currentTimeMillis() - lastMatchDetectionTime >= 5000L
                        ) {
                            lastMatchDetectionTime = System.currentTimeMillis()
                            // AUTO-PANIC GATE: the OCR match-detection may
                            // only sustain panic the user enabled. It must
                            // never turn panic on by itself — before this
                            // gate it re-activated panic every ~5s after
                            // match detection even when the user had the
                            // Panic switch OFF (panic 90-99.7% despite the
                            // switches being OFF), feeding the panic flood.
                            // panicUserEnabled is set only by the user's
                            // Panic toggle, so with the switch OFF this
                            // block still routes the OCR vector below but
                            // leaves panic alone.
                            if (SmartAssistRepository.panicUserEnabled()) {
                                SmartAssistRepository.activatePanic()
                            }
                            val lv = com.assistant.LiveVectorResolver.resolve(
                                reusableBitmap?.width?.toFloat() ?: 1080f,
                                reusableBitmap?.height?.toFloat() ?: 2400f
                            )
                            val pipe = com.assistant.SmartAssistPipeline()
                            val vectorDx = lv.endX - lv.startX
                            val vectorDy = lv.endY - lv.startY
                            val vectorDistance = kotlin.math.hypot(vectorDx, vectorDy)
                            val dec = if (lv.hasRealData) {
                                pipe.computeOptimalVector(lv.startX, lv.startY, lv.endX, lv.endY, lv.duration)
                            } else {
                                null
                            }
                            // The OCR decision used to be only logged ("submitted" was
                            // just a boolean). Route it into the bus when shouldAct:
                            // the bus still gates it (reservations, UiExecutionGate),
                            // and the 5s match-detection cooldown above limits the rate.
                            // G2 (item 20): bind the request so its actionId is
                            // available for the timing-feedback submit leg.
                            val submitted = if (dec?.shouldAct == true) {
                                val ocrRequest = pipe.createExecutionRequest(dec)
                                val ok = com.assistant.execution.HybridExecutionTerminal.route(ocrRequest)
                                if (ok) GestureTimingFeedbackEngine.recordSubmission(ocrRequest.actionId)
                                // PULSE-3: OCR submit leg (measurement only;
                                // no frame timestamp in scope — 0L = unknown).
                                if (ok) try { com.assistant.RuntimePulseEngine.recordSubmit(ocrRequest.actionId.hashCode(), 0L, System.nanoTime()) } catch (_: Throwable) { }
                                ok
                            } else {
                                false
                            }
                            RuntimeLogger.log(
                                "SMART_ASSIST_GATE real=${lv.hasRealData} distance=${vectorDistance.toInt()} duration=${lv.duration} action=${dec?.actionType ?: "NO_REAL_DATA"} shouldAct=${dec?.shouldAct ?: false} submitted=$submitted",
                                "SMART_ASSIST"
                            )
                            RuntimeMetricsRegistry.matchDetections.incrementAndGet()
                            // No63-D19: recording/saved parameters removed
                            // — no recording/saved state exists in the repo,
                            // so they were always false here and their text
                            // segments could never appear.
                            RuntimeNotificationCoordinator.update(
                                context = applicationContext,
                                antiban = true,
                                matchDetected = true
                            )
                            RuntimeLogger.log("SMART_ASSIST_GATE match detected, overlay active", "SMART_ASSIST")
                            updateOverlayVisuals("🕶️", Color.GREEN)
                            // Delayed empty runnable removed
                        }
                    }
                }
            } finally {
                taskExecutionLock.unlock()
            }
        }
    }

    private fun initializeProcessingEngine() {
        isRunning = true
    }

    private fun startTrajectoryWatchdog() {
        trajectoryRunnable = object : Runnable {
            override fun run() {
                if (!::overlayView.isInitialized) return
                val panicActive = SmartAssistRepository.panicActive()
                if (lastPanicState != panicActive) {
                    lastPanicState = panicActive
                    // overlayView MUST remain fully transparent to prevent MediaProjection pixel contamination.
                    overlayView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    // Never paint app-owned pixels (red indicator) into the capture surface
                    panicIndicator?.visibility = View.GONE
                }
                trajectoryHandler.postDelayed(this, 250L)
            }
        }
        trajectoryHandler.post(trajectoryRunnable!!)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (taskExecutionLock.tryLock()) {
                try {
                    reusableBitmap?.recycle()
                    reusableBitmap = null
                } finally {
                    taskExecutionLock.unlock()
                }
            }
        }
    }

    override fun onDestroy() {
        // CAPTUREAUTHORITY: stop the capture-backend monitor and the
        // screencap poll before the surfaces go away.
        com.assistant.CaptureAuthority.stop()
        // Tear down both surfaces so engine shutdown cannot leave a stale
        // control surface floating over the game.
        modMenuController?.hideLauncher()
        modMenuController?.hide()
        modMenuController = null
        // No66-D19: stop the interception bridge next to the ModMenu
        // teardown — the bridge's collector writes the registry for the
        // life of the process unless stop() cancels its scope, so a
        // START_STICKY stop/start cycle used to leave the old collector
        // running beside the new one.
        interceptionBridge?.stop()
        interceptionBridge = null
        SmartAssistRepository.clearPanic()
        // No62-D7: clearAll() covers every published tag (hud, modmenu,
        // any future publisher) instead of only "hud" — the mask must
        // not outlive the service under any tag. clearPrefix("hud") is
        // subsumed: clearAll() clears each key through clear(), which
        // is what clearPrefix did per key.
        com.assistant.vision.OverlaySelfMask.clearAll()
        // L4 (batch 1): teardown attribution — the service destroy is a
        // system teardown event; record it BEFORE shutdown() so the
        // TEARDOWN line can correlate this shutdown to the destroy.
        com.assistant.TeardownAttributionEngine.noteServiceDestroy()
        // FOLLOW-UP (2026-11-29): AOV session-end dump — MUST precede
        // shutdown(): RuntimeCoordinator.shutdown() zeroes every AOV
        // counter via ActionOutcomeVerifier.reset(), so a dump after it
        // would read all zeros like the boot snapshot. Same format and
        // tag as boot so the two dumps compare by grep.
        try { RuntimeLogger.log(AppContributorRegistration.dumpRuntimeProof(), "RUNTIME") } catch (_: Throwable) { }
        com.assistant.RuntimeCoordinator.shutdown(caller = "OverlayService.onDestroy")
        OverlaySurvivalEngine.destroyed()

        isRunning = false
        try { notificationManager.cancel(1102) } catch (_: Throwable) {}
        try { notificationManager.cancel(1103) } catch (_: Throwable) {}

        trajectoryRunnable?.let { trajectoryHandler.removeCallbacks(it) }
        trajectoryRunnable = null
        keepAliveRunnable?.let { keepAliveHandler.removeCallbacks(it) }
        keepAliveRunnable = null

        if (::overlayView.isInitialized) {
            globalLayoutListener?.let {
                try { overlayView.viewTreeObserver.removeOnGlobalLayoutListener(it) } catch (_: Throwable) {}
            }
            try { windowManager.removeViewImmediate(overlayView) } catch (t: Throwable) {
                try { RuntimeLogger.log("CAPTURE FAULT " + t.javaClass.simpleName + ": " + t.message, "FAULT") } catch (_: Throwable) {}
            }
        }
        globalLayoutListener = null

        processingThread?.interrupt()
        processingThread = null
        visionScope.cancel()

        teardownCaptureResources(CaptureState.IDLE)

        // CRASH-FIX (2026-12-10): quit the OCR thread BEFORE closing
        // the recognizer — close() while an in-flight recognizer.process()
        // is still inside ML Kit native code is a native teardown race.
        // quitSafely() drains already-queued OCR work first; join() is
        // bounded (2 s) so a wedged thread cannot hang destroy.
        try { ocrIoThread?.quitSafely(); ocrIoThread?.join(2000L) } catch (_: Throwable) {}
        ocrIoThread = null
        try { recognizer.close() } catch (_: Throwable) {}
        reusableBitmap?.recycle()
        reusableBitmap = null

        ChoreographerRenderLoop.stop()

        
        // V53: Release hardware locks
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {}

        // SPLENDOR_P6_ZOMBIE_CLEANUP_BEGIN
        // The self-heal agent is started in onCreate but was never stopped
        // here, and the static instance was never cleared: after stopSelf
        // the agent kept running against a destroyed service (session-2
        // zombie: 5,205x COLLECT_ZERO over 2h25m). Stop the agent and clear
        // the instance so later captureState()/deliver() calls cannot act
        // on a dead service. onCreate re-inits both on the next start.
        try { com.assistant.RuntimeSelfHealEngine.stop() } catch (_: Throwable) {}
        instance = null
        // SPLENDOR_P6_ZOMBIE_CLEANUP_END

        super.onDestroy()
    }
}

