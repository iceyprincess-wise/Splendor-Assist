package com.assistant

object VisionPreprocessor {
    // Pre-allocate output buffer for zero-alloc JNI crossing: 8 ints per blob, max 10000 blobs
    private val nativeBlobBuffer = IntArray(80000)
    private val blobPool = Array(10000) { ConnectedComponentEngine.Blob(0, 0, 0, 0, 0, 0f, 0f, 0f) }

    // No68-H-D43: native-failure transition flag — the fallback used to be
    // silent, so a dead native path was invisible. Log once on failure
    // onset and once on recovery, never per frame.
    @Volatile private var nativeFailed = false

    // Verifier catch (2026-12-08): the onset log fired only on the
    // failed->recovered transition, so a NEW cause arriving while already
    // failed (e.g. OOM after an ordinary -3) was invisible. Track the
    // cause identity and log on cause change, not only on transition.
    // A repeated identical failure still logs once.
    @Volatile private var nativeFailureCause: String? = null

    // Vision-fix (Gemini vision report, 2026-12-08): the native call used
    // to catch Throwable and return -1 with no record of the cause, so a
    // JNI throw (e.g. UnsatisfiedLinkError) looked exactly like an
    // ordinary native -1 and the fallback ran silently forever. The cause
    // is now recorded on the failure-onset line and the native code is
    // named (native_vision_blob.c table). The fallback itself is KEPT: it
    // is the documented degraded path ("retained until native path is
    // 100% live-proven") and killing all vision when the .so is missing
    // would be worse than degraded blobs. One exception: OutOfMemoryError
    // — the Kotlin fallback allocates (FrameScanner copy +
    // ConnectedComponentEngine lookup table), so running it under OOM only
    // adds pressure; OOM returns emptyList() for this frame instead.
    // The telemetry guard is KEPT (a logging failure must never break the
    // frame path) but a failed log now also goes to logcat, which survives
    // a wedged field log — so the failure is observable, not hidden.
    private fun logVision(message: String) {
        try {
            com.assistant.diagnostic.RuntimeLogger.log(message, "VISION")
        } catch (t: Throwable) {
            try { android.util.Log.w("VisionPreprocessor", "field log failed; $message ($t)") } catch (_: Throwable) {}
        }
    }

    private fun nativeCodeName(code: Int): String = when (code) {
        -1 -> "null-arg"
        -2 -> "not-direct-buffer"
        -3 -> "bad-geometry"
        -4 -> "short-buffer"
        -5 -> "no-output-room"
        else -> "code-$code"
    }

    // The returned list is the BlobListResult singleton bound to blobPool:
    // single-frame lifetime only. NoiseFilter compacts it in place and every
    // consumer reads it inside VisionCore.process(); nobody may retain it
    // across frames (the next frame rebinds the same pool).
    fun process(frame: FrameNormalizer.NormalizedFrame): List<ConnectedComponentEngine.Blob> {
        // No68-H-D44: the `enabled` flag had zero readers — the tuning
        // panel's vision kill-switch did nothing. Gate the pipeline here
        // (default true, so default behaviour is unchanged).
        val config = VisionConfigurationEngine.current()
        if (!config.enabled) return emptyList()
        // Phase 0 piece 3 (Rust bench harness): run the C baseline once per
        // process on the first real frame. Returns immediately; the timed
        // loop runs on a background thread on a copy of the frame.
        VisionBench.maybeRunOnFrame(frame)
        var nativeFailure: Throwable? = null
        val blobCount = try {
            com.assistant.NativeBridge.nativeExtractBlobs(
                frame.buffer, frame.width, frame.height, frame.rowStride, frame.pixelStride, config.blobThreshold, nativeBlobBuffer
            )
        } catch (t: Throwable) {
            nativeFailure = t
            -1
        }

        // OOM: do not run the allocating Kotlin fallback under memory pressure.
        if (nativeFailure is OutOfMemoryError) {
            if (nativeFailureCause != "OutOfMemoryError") {
                nativeFailureCause = "OutOfMemoryError"
                nativeFailed = true
                logVision("VisionPreprocessor native path failed with OutOfMemoryError — fallback SKIPPED (would allocate under OOM); this frame returns no blobs")
                try { android.util.Log.e("VisionPreprocessor", "native path failed with OutOfMemoryError", nativeFailure) } catch (_: Throwable) {}
            }
            return emptyList()
        }

        if (blobCount >= 0) {
            if (nativeFailed) {
                nativeFailed = false
                nativeFailureCause = null
                logVision("VisionPreprocessor native path recovered")
            }
            var actualCount = 0
            val limit = minOf(blobCount, blobPool.size)
            for (i in 0 until limit) {
                val offset = i * 8
                val count = nativeBlobBuffer[offset + 4]
                if (count > 0) {
                    val b = blobPool[actualCount]
                    b.minX = nativeBlobBuffer[offset]
                    b.minY = nativeBlobBuffer[offset + 1]
                    b.maxX = nativeBlobBuffer[offset + 2]
                    b.maxY = nativeBlobBuffer[offset + 3]
                    b.pixelCount = count
                    b.averageRed = nativeBlobBuffer[offset + 5].toFloat() / count
                    b.averageGreen = nativeBlobBuffer[offset + 6].toFloat() / count
                    b.averageBlue = nativeBlobBuffer[offset + 7].toFloat() / count
                    actualCount++
                }
            }
            BlobListResult.bind(blobPool, actualCount)
            return BlobListResult
        }

        // Log on cause change, not only on the failed->recovered
        // transition (see the nativeFailureCause note above).
        val causeKey = nativeFailure?.javaClass?.simpleName ?: "native-code-$blobCount"
        if (nativeFailureCause != causeKey) {
            nativeFailureCause = causeKey
            nativeFailed = true
            val cause = nativeFailure?.let { " thrown=${it.javaClass.simpleName}: ${it.message}" } ?: ""
            logVision("VisionPreprocessor native path failed (blobCount=$blobCount code=${nativeCodeName(blobCount)}$cause) — Kotlin fallback active")
            // Gemini fix-1 adoption: full stack trace, but ONCE per onset
            // (the pasted block logged it on EVERY frame while native was
            // broken — logcat spam at 20 fps). The field-log line above
            // carries the cause; this carries the trace.
            nativeFailure?.let { t ->
                try { android.util.Log.e("VisionPreprocessor", "native path failed: $t", t) } catch (_: Throwable) {}
            }
        }

        // Fallback retained until native path is 100% live-proven across all device states
        // No68-H-D42: the fallback used to ignore the configured threshold
        // (FrameScanner.scan's 0.50f default) while the native path used
        // config.blobThreshold — both paths take the same value now.
        return fallback(frame, config.blobThreshold)
    }

    private fun fallback(frame: FrameNormalizer.NormalizedFrame, threshold: Float): List<ConnectedComponentEngine.Blob> {
        val samples = FrameScanner.scan(frame, threshold)
        return ConnectedComponentEngine.extract(samples)
    }
}
