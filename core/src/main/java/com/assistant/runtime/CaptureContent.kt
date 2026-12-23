package com.assistant.runtime

import java.nio.ByteBuffer

object CaptureContent {
    fun same(a: ByteBuffer, b: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int,
        ignored: (Int, Int) -> Boolean): Boolean {
        if (width <= 0 || height <= 0 || pixelStride < 3 || rowStride.toLong() < width.toLong() * pixelStride) return false
        val required = (height - 1L) * rowStride + (width - 1L) * pixelStride + 3
        if (required > a.limit() || required > b.limit()) return false
        // CC-D1: the old `compared` flag was dead logic — the guard above
        // guarantees width >= 1 and height >= 1, so the loop always runs at
        // least once and `return compared` was always `return true`.
        // Compares the first 3 bytes (RGB) of each pixel; the alpha byte at
        // pixelStride 4 (RGBA_8888 capture) is deliberately ignored — a frame
        // differing only in alpha is visibly identical.
        // Index arithmetic cannot overflow: every index is at most
        // required - 3 (see the required check above), so y * rowStride,
        // x * pixelStride and index + 2 all stay inside Int range and
        // inside both buffers' limits.
        // FIX 1 (GC audit): subsample first — compare every 4th pixel.
        // A differing sampled pixel proves the frames differ, so return
        // false immediately (the common case: a live game changes almost
        // every frame, and the first difference is found ~4x sooner than
        // a full scan when it sits deep in the frame). The subsample can
        // NEVER return true on its own: a match here only means "suspects
        // a duplicate", and the full compare below decides. By
        // construction no differing pixel can slip through: a sampled
        // difference returns false here, an unsampled one is found by the
        // full loop. Alpha stays ignored in both passes, exactly as
        // before. No JNI: a native memcmp would also speed the identical
        // case, but that case is rare (static screens) and the frame then
        // skips a ~50 ms vision pass, so a new JNI surface is not worth
        // it — the audit's headline is "JNI is not the bottleneck".
        for (y in 0 until height) for (x in 0 until width step 4) {
            val index = y * rowStride + x * pixelStride
            if (a[index] != b[index] || a[index+1] != b[index+1] || a[index+2] != b[index+2]) {
                if (!ignored(x, y)) return false
            }
        }
        // Full compare — only reached when the subsample suspects a
        // duplicate. Skips the sampled pixels ((x and 3) == 0), which the
        // subsample already proved equal, so an identical frame costs
        // exactly the same number of pixel visits as before (no 25%
        // overhead): every pixel is visited exactly once across the two
        // passes. The single `return true` of this function is here —
        // the subsample has no path to true, so a false "duplicate"
        // verdict is impossible by construction.
        for (y in 0 until height) for (x in 0 until width) {
            if ((x and 3) == 0) continue
            val index = y * rowStride + x * pixelStride
            if (a[index] != b[index] || a[index+1] != b[index+1] || a[index+2] != b[index+2]) {
                if (!ignored(x, y)) return false
            }
        }
        return true
    }
}
