package com.assistant

import com.assistant.diagnostic.RuntimeLogger
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * VisionBench — Phase 0 piece 3 (Rust vision migration).
 *
 * Measures the C baseline (p50/p99 per-call ms) for all 25 native JNI
 * functions on REAL 288x640 frames from the live capture path, and records
 * a per-function output fingerprint (FNV-1a) as the differential baseline
 * the Rust ports are compared against.
 *
 * PLAN.md §5 rules this implements:
 * - C baseline FIRST, on the SAME frame data the ports will run on.
 * - Swap rule: a Rust file goes in ONLY if Rust <= C x 1.10 on p99.
 * - Differential: integer outputs bit-for-bit, floats within 1 ULP
 *   (fingerprints are compared exactly; a mismatch is investigated, not
 *   waved through).
 * - 50 ms budget is for the WHOLE frame pipeline — per-function budgets
 *   are apportioned below (preprocessor 15 / ring 8 / post 8 / shot 8 /
 *   blob 6 / variance 5 = 50). Math fns are not per-frame hot: their p99
 *   is reported with no budget.
 *
 * HOW IT RUNS (no UI, no new permissions, no Context needed):
 * - VisionPreprocessor.process() calls [maybeRunOnFrame] once per process
 *   (first real frame). The frame bytes are copied synchronously (one
 *   memcpy, ~0.5 ms, once per process) so the bench thread never touches
 *   the live buffer; the timed loop runs on a MIN_PRIORITY background
 *   thread on the copy. MIN_PRIORITY schedules CPU, not mutex acquisition:
 *   the blob loop yields 2 ms between calls ([yieldForLive]) so the live
 *   vision pass can win the shared blob mutex (see the benchBlobs note) —
 *   the old "zero interference" claim was wrong for the mutex, fixed
 *   2026-12-08 (Gemini report 3).
 * - Results go to the existing log files via RuntimeLogger (tag BENCH) —
 *   the same files Ed already sends. No new file plumbing.
 * - Every native call is wrapped in try/catch: a bench failure is logged
 *   and skipped, NEVER a crash, NEVER a disturbance to the frame loop.
 *
 * FRAME SOURCE: the first live NormalizedFrame (real game pixels, real
 * dims — dims are read from the frame and printed, never assumed).
 * The optical-variance "previous" frame is the same frame with rows
 * rotated by one (a realistic small-motion previous frame).
 * Math fns take no frame: they run on representative full-path inputs
 * (documented constants below — mid-screen coords, 288x640 screen,
 * confidence 0.8, booleans on the active path). Pure float math timing
 * does not depend on these values; the inputs are recorded in the log.
 *
 * PORT HOOK: at each port, the port piece re-runs this same harness with
 * the Rust fn on the same frame copy and compares fingerprints + p99
 * against the C baseline printed here. The C fingerprint IS the baseline.
 *
 * KNOWN UNVERIFIED INPUTS (representative values, documented, not live):
 * - nativePreprocessFrame inputSize=96 (model input dim; dst sized
 *   96*96*3*4 bytes exactly per the C contract) and cameraProfileId=0
 *   (the C explicitly ignores it). LIVE CALLER: nativePreprocessFrame has
 *   ZERO Kotlin callers in the clone at e8fc53f (grep over app/ + core/) —
 *   the FILE_TABLE "PROVEN by name + grep" caller claim is WRONG. The
 *   first port piece must confirm the caller at HEAD before porting it;
 *   per the dead-code precedent a zero-caller fn is deleted, not ported.
 * - nativeShotScan gaugeModel: 1 rule [r0-80, g100-255, b0-80, score 1.0],
 *   scanStride=8 (the live stride per the C comment "Kotlin: x += 8").
 * - nativeExtractBlobs threshold 0.5f (the FrameScanner default).
 * - All math out buffers are FloatArray(128): oversized on purpose — the
 *   C result vectors are small (a handful of floats) and a 128-float
 *   buffer cannot overrun. Only the written prefix is fingerprinted
 *   (see [fnvFloats]: the harness hashes the full buffer, zeros
 *   included, so C and Rust are compared on identical layouts).
 */
object VisionBench {

    private val TAG = "BENCH"

    // Per-function p99 budgets (ms), apportioned from the 50 ms frame budget.
    private const val BUDGET_PREPROCESS_MS = 15.0
    private const val BUDGET_RING_MS = 8.0
    private const val BUDGET_POST_MS = 8.0
    private const val BUDGET_SHOT_MS = 8.0
    private const val BUDGET_BLOB_MS = 6.0
    private const val BUDGET_VARIANCE_MS = 5.0

    private const val WARMUP = 10
    private const val TIMED = 100

    // Representative model input dim for nativePreprocessFrame (see KDoc).
    private const val BENCH_INPUT_SIZE = 96

    private val ran = AtomicBoolean(false)

    /** One-line trigger from VisionPreprocessor.process(). Returns immediately. */
    fun maybeRunOnFrame(frame: FrameNormalizer.NormalizedFrame) {
        if (ran.getAndSet(true)) return
        if (!NativeBridge.isNativeReady()) {
            log("BENCH SKIP native not ready")
            return
        }
        // Copy the frame synchronously (one memcpy, once per process) so the
        // bench thread never races the capture pipeline's buffer reuse.
        val copy: ByteBuffer = try {
            val src = frame.buffer.duplicate()
            src.rewind()
            val dst = ByteBuffer.allocateDirect(src.remaining())
            dst.put(src)
            dst.flip()
            dst
        } catch (t: Throwable) {
            log("BENCH SKIP frame copy failed: $t")
            return
        }
        val w = frame.width
        val h = frame.height
        val rowStride = frame.rowStride
        val pixelStride = frame.pixelStride
        val t = Thread({ runBench(copy, w, h, rowStride, pixelStride) }, "VisionBench")
        t.priority = Thread.MIN_PRIORITY
        t.isDaemon = true
        t.start()
    }

    private fun runBench(frame: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int) {
        try {
            log("BENCH START frame=${w}x${h} rowStride=$rowStride pixelStride=$pixelStride iterations=$TIMED frameFingerprint=${fnvBytes(frame)} impl=C")
            val results = ArrayList<BenchResult>(25)
            // --- Pixel 6 (frame fns, on the real frame copy) ---
            benchPreprocess(frame, w, h, rowStride)?.let { results.add(it) }
            benchPostMask(frame, w, h, rowStride, pixelStride)?.let { results.add(it) }
            benchRingScan(frame, w, h, rowStride, pixelStride)?.let { results.add(it) }
            benchShotScan(frame, w, h, rowStride, pixelStride)?.let { results.add(it) }
            benchBlobs(frame, w, h, rowStride, pixelStride)?.let { results.add(it) }
            benchVariance(frame, w, h)?.let { results.add(it) }
            // --- Math 10 + hook (representative full-path inputs) ---
            benchArbitration()?.let { results.add(it) }
            benchBallRetention()?.let { results.add(it) }
            benchInstantIntercept()?.let { results.add(it) }
            benchBuildUpPress()?.let { results.add(it) }
            benchKickingPosture()?.let { results.add(it) }
            benchAgilityPhysics()?.let { results.add(it) }
            benchSACorrectPass()?.let { results.add(it) }
            benchSACorrectShot()?.let { results.add(it) }
            benchSACorrectCross()?.let { results.add(it) }
            benchSACorrectKeeper()?.let { results.add(it) }
            benchTrueShot()?.let { results.add(it) }
            benchStopperMatrix()?.let { results.add(it) }
            benchCriticalScoringVector()?.let { results.add(it) }
            benchCriticalTrueTargetPass()?.let { results.add(it) }
            benchTacticalAnalytics()?.let { results.add(it) }
            benchTacticalBehavior()?.let { results.add(it) }
            benchRuntimeConfidenceCalibration()?.let { results.add(it) }
            benchDefensiveCompactness()?.let { results.add(it) }
            benchDirectInputHook()?.let { results.add(it) }
            // --- Report ---
            var pixelP99Sum = 0.0
            for (r in results) {
                log("BENCH ${r.name} p50=${fmt(r.p50Ms)}ms p99=${fmt(r.p99Ms)}ms ret=${r.ret} fp=${r.fingerprint}${if (r.budgetMs != null) " budget=${fmt(r.budgetMs)}ms ${if (r.p99Ms <= r.budgetMs) "PASS" else "OVER"}" else ""}")
                if (r.budgetMs != null) pixelP99Sum += r.p99Ms
            }
            log("BENCH END pixelP99Sum=${fmt(pixelP99Sum)}ms frameBudget=50.0ms ${if (pixelP99Sum <= 50.0) "PASS" else "OVER"} fns=${results.size}")
        } catch (t: Throwable) {
            log("BENCH ERROR bench aborted: $t")
        }
    }

    // ---------- Pixel 6 ----------

    private fun benchPreprocess(frame: ByteBuffer, w: Int, h: Int, rowStride: Int): BenchResult? {
        // dst: inputSize^2 * 3 floats (C contract; -8 if too small).
        val dst = ByteBuffer.allocateDirect(BENCH_INPUT_SIZE * BENCH_INPUT_SIZE * 3 * 4)
        var ret = 0
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativePreprocessFrame(frame, dst, w, h, rowStride, BENCH_INPUT_SIZE, 0) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativePreprocessFrame(frame, dst, w, h, rowStride, BENCH_INPUT_SIZE, 0)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativePreprocessFrame", p50(times), p99(times), ret.toLong(), fnvBytes(dst), BUDGET_PREPROCESS_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativePreprocessFrame: $t"); null
        }
    }

    private fun benchPostMask(frame: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int): BenchResult? {
        // C requires out >= width*height.
        val out = BooleanArray(w * h)
        var ret = 0
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativePostMask(frame, w, h, rowStride, pixelStride, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativePostMask(frame, w, h, rowStride, pixelStride, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativePostMask", p50(times), p99(times), ret.toLong(), fnvBooleans(out), BUDGET_POST_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativePostMask: $t"); null
        }
    }

    private fun benchRingScan(frame: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int): BenchResult? {
        // Row arrays sized to height (safe upper bound for the C rowCount).
        val rowMinX = IntArray(h)
        val rowMaxX = IntArray(h)
        val rowCyan = IntArray(h)
        val rowPale = IntArray(h)
        val rowCounting = BooleanArray(h)
        var ret = 0
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeRingScan(frame, w, h, rowStride, pixelStride, rowMinX, rowMaxX, rowCyan, rowPale, rowCounting) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativeRingScan(frame, w, h, rowStride, pixelStride, rowMinX, rowMaxX, rowCyan, rowPale, rowCounting)
                times[i] = System.nanoTime() - t0
            }
            var fp = fnvInts(rowMinX)
            fp = mix(fp, fnvInts(rowMaxX)); fp = mix(fp, fnvInts(rowCyan))
            fp = mix(fp, fnvInts(rowPale)); fp = mix(fp, fnvBooleans(rowCounting))
            BenchResult("nativeRingScan", p50(times), p99(times), ret.toLong(), fp, BUDGET_RING_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeRingScan: $t"); null
        }
    }

    private fun benchShotScan(frame: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int): BenchResult? {
        // 1 rule: [rLo, rHi, gLo, gHi, bLo, bHi, score]; scanStride 8 = live.
        val gaugeModel = floatArrayOf(0f, 80f, 100f, 255f, 0f, 80f, 1f)
        val out = FloatArray(6)
        var ret = 0
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeShotScan(frame, w, h, rowStride, pixelStride, gaugeModel, 8, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativeShotScan(frame, w, h, rowStride, pixelStride, gaugeModel, 8, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeShotScan", p50(times), p99(times), ret.toLong(), fnvFloats(out), BUDGET_SHOT_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeShotScan: $t"); null
        }
    }

    // Bench-contention fix (Gemini report 3, 2026-12-08): nativeExtractBlobs
    // is the ONLY bench fn that shares state with the live path — its
    // globals (g_labels etc.) sit behind g_vision_mutex in
    // native_vision_blob.c, and the live vision pass takes the same lock
    // once per frame. A tight 110-call loop re-locks immediately after
    // each unlock, and a pthread mutex has no fairness, so the live waiter
    // can starve for the whole loop (~660 ms at the 6 ms budget — the
    // 838 ms vision tail). MIN_PRIORITY does not help: it schedules CPU,
    // not mutex acquisition. A 2 ms sleep between calls gives the waiter
    // time to acquire; it costs nothing in measurement because timing
    // wraps single calls only, and ~220 ms wall time once per process.
    // The other pixel fns share no state with the live path (stack locals
    // + caller buffers only; the post/ring NEON flags are one-time
    // idempotent checks), so they need no yield. Returns false if the
    // bench thread is interrupted, and the caller aborts that fn's bench.
    private fun yieldForLive(): Boolean {
        return try {
            Thread.sleep(2)
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun benchBlobs(frame: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int): BenchResult? {
        // Live size: IntArray(80000) = 8 ints per blob, max 10000 blobs.
        val out = IntArray(80000)
        var ret = 0
        val times = LongArray(TIMED)
        return try {
            for (wi in 0 until WARMUP) {
                NativeBridge.nativeExtractBlobs(frame, w, h, rowStride, pixelStride, 0.5f, out)
                if (!yieldForLive()) { log("BENCH ERROR nativeExtractBlobs interrupted in warmup"); return null }
            }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativeExtractBlobs(frame, w, h, rowStride, pixelStride, 0.5f, out)
                times[i] = System.nanoTime() - t0
                if (i + 1 < TIMED && !yieldForLive()) { log("BENCH ERROR nativeExtractBlobs interrupted"); return null }
            }
            // Fingerprint only the blobs actually written (ret blobs x 8 ints).
            val n = if (ret > 0) min(ret, 10000) * 8 else 0
            BenchResult("nativeExtractBlobs", p50(times), p99(times), ret.toLong(), fnvInts(out, n), BUDGET_BLOB_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeExtractBlobs: $t"); null
        }
    }

    private fun benchVariance(frame: ByteBuffer, w: Int, h: Int): BenchResult? {
        // Previous frame: same pixels, rows rotated by one (small-motion stand-in).
        val prev = ByteBuffer.allocateDirect(frame.capacity())
        val rowBytes = w * 4
        val dup = frame.duplicate()
        dup.rewind()
        val bytes = ByteArray(frame.capacity())
        dup.get(bytes)
        for (y in 0 until h) {
            val srcRow = (y + 1) % h
            prev.put(bytes, srcRow * rowBytes, rowBytes)
        }
        prev.flip()
        var ret = 0f
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeComputeOpticalVariance(frame, prev, w, h, w * 4, 0, 0, w, h) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativeComputeOpticalVariance(frame, prev, w, h, w * 4, 0, 0, w, h)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeComputeOpticalVariance", p50(times), p99(times), ret.toBits().toLong(), fnvFloatBits(ret.toBits()), BUDGET_VARIANCE_MS)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeComputeOpticalVariance: $t"); null
        }
    }

    // ---------- Math 10 + hook (representative full-path inputs) ----------

    private fun outBuf() = FloatArray(128) // oversized on purpose (see KDoc)

    private fun benchArbitration(): BenchResult? {
        var ret = 0L
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeAuthorityArbitrate(1, 144f, 320f, 100f, 200f, 160f, 300f, 0.8f, 0.7f, 0.6f, 0.5f, 0.9f) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                ret = NativeBridge.nativeAuthorityArbitrate(1, 144f, 320f, 100f, 200f, 160f, 300f, 0.8f, 0.7f, 0.6f, 0.5f, 0.9f)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeAuthorityArbitrate", p50(times), p99(times), ret, fnvLong(ret), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeAuthorityArbitrate: $t"); null
        }
    }

    private fun benchBallRetention(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeBallRetentionShieldCompute(true, true, 0.8f, 144f, 320f, 3, 200f, 200f, 1, 2, 1, 0.3f, 5, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeBallRetentionShieldCompute(true, true, 0.8f, 144f, 320f, 3, 200f, 200f, 1, 2, 1, 0.3f, 5, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeBallRetentionShieldCompute", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeBallRetentionShieldCompute: $t"); null
        }
    }

    private fun benchInstantIntercept(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeInstantInterceptCompute(true, true, 0.8f, true, 120f, 300f, 5f, 2f, true, 144f, 320f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeInstantInterceptCompute(true, true, 0.8f, true, 120f, 300f, 5f, 2f, true, 144f, 320f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeInstantInterceptCompute", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeInstantInterceptCompute: $t"); null
        }
    }

    private fun benchBuildUpPress(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeBuildUpPressCompute(true, true, 0.8f, true, 120f, 300f, true, 144f, 320f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeBuildUpPressCompute(true, true, 0.8f, true, 120f, 300f, true, 144f, 320f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeBuildUpPressCompute", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeBuildUpPressCompute: $t"); null
        }
    }

    private fun benchKickingPosture(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeKickingPosture(144f, 320f, 3f, 1f, 144f, 60f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeKickingPosture(144f, 320f, 3f, 1f, 144f, 60f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeKickingPosture", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeKickingPosture: $t"); null
        }
    }

    private fun benchAgilityPhysics(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeAgilityPhysics(5f, 20f, 45f, 0.8f, 0.5f, 144f, 320f, 160f, 300f, 2f, 1f, 0.3f, 0.6f, out, 10f, 20f, 30f, 50f, 12f, 1f, 0.5f, 0.5f, 0.8f, 1f, 0.5f, 5f) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeAgilityPhysics(5f, 20f, 45f, 0.8f, 0.5f, 144f, 320f, 160f, 300f, 2f, 1f, 0.3f, 0.6f, out, 10f, 20f, 30f, 50f, 12f, 1f, 0.5f, 0.5f, 0.8f, 1f, 0.5f, 5f)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeAgilityPhysics", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeAgilityPhysics: $t"); null
        }
    }

    private fun benchSACorrectPass(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeSACorrectPass(144f, 320f, 200f, 200f, 3f, 1f, 160f, 300f, 0.4f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeSACorrectPass(144f, 320f, 200f, 200f, 3f, 1f, 160f, 300f, 0.4f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeSACorrectPass", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeSACorrectPass: $t"); null
        }
    }

    private fun benchSACorrectShot(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeSACorrectShot(144f, 320f, 100f, 188f, 40f, 80f, 144f, true, true, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeSACorrectShot(144f, 320f, 100f, 188f, 40f, 80f, 144f, true, true, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeSACorrectShot", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeSACorrectShot: $t"); null
        }
    }

    private fun benchSACorrectCross(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeSACorrectCross(144f, 320f, 200f, 200f, 3f, 1f, 220f, 180f, 0.7f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeSACorrectCross(144f, 320f, 200f, 200f, 3f, 1f, 220f, 180f, 0.7f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeSACorrectCross", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeSACorrectCross: $t"); null
        }
    }

    private fun benchSACorrectKeeper(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeSACorrectKeeper(144f, 320f, 100f, 188f, 40f, 80f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeSACorrectKeeper(144f, 320f, 100f, 188f, 40f, 80f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeSACorrectKeeper", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeSACorrectKeeper: $t"); null
        }
    }

    private fun benchTrueShot(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeTrueShotCompute(144f, 320f, 100f, 188f, 40f, 80f, 144f, true, true, 0.3f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeTrueShotCompute(144f, 320f, 100f, 188f, 40f, 80f, 144f, true, true, 0.3f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeTrueShotCompute", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeTrueShotCompute: $t"); null
        }
    }

    private fun benchStopperMatrix(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeExecuteStopperMatrix(144f, 320f, 2f, 1f, 144f, 500f, 160f, 300f, 2f, 1f, false, 288f, 640f, 144f, 320f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeExecuteStopperMatrix(144f, 320f, 2f, 1f, 144f, 500f, 160f, 300f, 2f, 1f, false, 288f, 640f, 144f, 320f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeExecuteStopperMatrix", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeExecuteStopperMatrix: $t"); null
        }
    }

    private fun benchCriticalScoringVector(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeCriticalScoringVector(144f, 320f, 144f, 60f, 100f, 40f, 188f, 40f, 144f, 320f, 50f, 60f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeCriticalScoringVector(144f, 320f, 144f, 60f, 100f, 40f, 188f, 40f, 144f, 320f, 50f, 60f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeCriticalScoringVector", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeCriticalScoringVector: $t"); null
        }
    }

    private fun benchCriticalTrueTargetPass(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeCriticalTrueTargetPass(200f, 400f, 144f, 320f, 3f, 1f, false, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeCriticalTrueTargetPass(200f, 400f, 144f, 320f, 3f, 1f, false, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeCriticalTrueTargetPass", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeCriticalTrueTargetPass: $t"); null
        }
    }

    private fun benchTacticalAnalytics(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeTacticalAnalytics(0.8f, 0.7f, 0.6f, 0.5f, false, 0.6f, false, 0.7f, true, 0.5f, false, 0.6f, false, 0.8f, true, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeTacticalAnalytics(0.8f, 0.7f, 0.6f, 0.5f, false, 0.6f, false, 0.7f, true, 0.5f, false, 0.6f, false, 0.8f, true, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeTacticalAnalytics", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeTacticalAnalytics: $t"); null
        }
    }

    private fun benchTacticalBehavior(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeTacticalBehavior(0.8f, 0.7f, true, 0.6f, 0.5f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeTacticalBehavior(0.8f, 0.7f, true, 0.6f, 0.5f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeTacticalBehavior", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeTacticalBehavior: $t"); null
        }
    }

    private fun benchRuntimeConfidenceCalibration(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeRuntimeConfidenceCalibration(0.8f, 0.7f, 0.6f, 0.5f, 0.75f, 0.7f, 0.65f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeRuntimeConfidenceCalibration(0.8f, 0.7f, 0.6f, 0.5f, 0.75f, 0.7f, 0.65f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeRuntimeConfidenceCalibration", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeRuntimeConfidenceCalibration: $t"); null
        }
    }

    private fun benchDefensiveCompactness(): BenchResult? {
        val out = outBuf()
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeDefensiveCompactness(0.8f, 0.7f, 0.6f, 200f, 150f, 0.5f, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeDefensiveCompactness(0.8f, 0.7f, 0.6f, 200f, 150f, 0.5f, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeDefensiveCompactness", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeDefensiveCompactness: $t"); null
        }
    }

    private fun benchDirectInputHook(): BenchResult? {
        val xs = floatArrayOf(100f, 110f, 120f, 130f, 140f, 150f, 160f, 170f)
        val ys = floatArrayOf(300f, 310f, 320f, 330f, 340f, 350f, 360f, 370f)
        val ts = floatArrayOf(0f, 10f, 20f, 30f, 40f, 50f, 60f, 70f)
        val out = FloatArray(64 * 3)
        val times = LongArray(TIMED)
        return try {
            repeat(WARMUP) { NativeBridge.nativeDirectInputHookPrepare(xs, ys, ts, 8, 288f, 640f, out) }
            for (i in 0 until TIMED) {
                val t0 = System.nanoTime()
                NativeBridge.nativeDirectInputHookPrepare(xs, ys, ts, 8, 288f, 640f, out)
                times[i] = System.nanoTime() - t0
            }
            BenchResult("nativeDirectInputHook", p50(times), p99(times), 0, fnvFloats(out), null)
        } catch (t: Throwable) {
            log("BENCH ERROR nativeDirectInputHook: $t"); null
        }
    }

    // ---------- Stats + fingerprints ----------

    private data class BenchResult(
        val name: String,
        val p50Ms: Double,
        val p99Ms: Double,
        val ret: Long,
        val fingerprint: Long,
        val budgetMs: Double?
    )

    private fun p50(sorted: LongArray): Double {
        val s = sorted.sortedArray()
        return s[(s.size * 50) / 100] / 1_000_000.0
    }

    private fun p99(sorted: LongArray): Double {
        val s = sorted.sortedArray()
        return s[(s.size * 99) / 100] / 1_000_000.0
    }

    private fun fmt(ms: Double): String = "%.3f".format(ms)

    private fun log(msg: String) {
        try { RuntimeLogger.log(msg, TAG) } catch (_: Throwable) {}
        try { android.util.Log.i(TAG, msg) } catch (_: Throwable) {}
    }

    // FNV-1a 64-bit. One hash per output set; identical bytes => identical
    // fingerprint. Used for the C-vs-Rust differential (exact match required
    // for integer outputs; float outputs must match bit-for-bit here — the
    // 1-ULP allowance is applied by the port piece when it compares, not
    // by weakening this hash).
    private fun mix(h: Long, v: Long): Long = (h xor v) * 1099511628211L

    private fun fnvBytes(buf: ByteBuffer): Long {
        var h = -3750763034362895579L // FNV offset basis
        val d = buf.duplicate()
        d.rewind()
        while (d.hasRemaining()) h = mix(h, (d.get().toLong() and 0xFF))
        return h
    }

    private fun fnvFloats(a: FloatArray): Long {
        var h = -3750763034362895579L
        for (f in a) h = mix(h, f.toBits().toLong() and 0xFFFFFFFFL)
        return h
    }

    private fun fnvInts(a: IntArray, n: Int = a.size): Long {
        var h = -3750763034362895579L
        val m = min(n, a.size)
        for (i in 0 until m) h = mix(h, a[i].toLong() and 0xFFFFFFFFL)
        return h
    }

    private fun fnvBooleans(a: BooleanArray): Long {
        var h = -3750763034362895579L
        for (b in a) h = mix(h, if (b) 1L else 0L)
        return h
    }

    private fun fnvLong(v: Long): Long = mix(-3750763034362895579L, v)

    private fun fnvFloatBits(bits: Int): Long = mix(-3750763034362895579L, bits.toLong() and 0xFFFFFFFFL)
}
